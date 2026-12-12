package com.gmch.codexremote.engines.dsh

import com.gmch.codexremote.RpcException
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.obj
import com.gmch.codexremote.objects
import com.gmch.codexremote.string
import com.gmch.codexremote.textArray
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

/**
 * dsh ACP adapter (one instance per live connection; owns the per-session prompt
 * bookkeeping). Send is two-phase by design (review R1): session/prompt is a
 * turn-length request, so [send] returns as soon as the request frame is written —
 * the turn settles asynchronously through [onTurnOutcome] and never blocks interrupt
 * or the next dispatch.
 */
internal class DshEngineClient(
    override val origin: EngineOrigin,
    private val rpc: RpcEndpoint,
    private val scope: CoroutineScope,
    private val onTurnOutcome: (session: EngineSessionRef, commandId: String, result: DshTurnResult) -> Unit,
) : EngineClient {
    init { require(origin.engine == "dsh") }
    override val capabilities = EngineReadCapabilities(SessionCatalogMode.Paged, false)
    override val operations = setOf(EngineOperation.Create, EngineOperation.Send, EngineOperation.Interrupt)
    private class PromptHandle(val commandId: String) {
        val wireId = CompletableDeferred<String>()
    }
    private val prompts = ConcurrentHashMap<String, PromptHandle>() // sessionId -> in-flight prompt

    fun session(sessionId: String, cwd: String) = EngineSessionRef(origin, sessionId, cwd)

    /** ACP handshake; protocolVersion must match the locked v1 surface. */
    suspend fun handshake(): DshInitializeResult {
        val result = rpc.call("initialize", obj("protocolVersion" to 1, "clientCapabilities" to obj()), timeout = 45_000)
        val parsed = DshInitializeResult.parse(result)
        check(parsed.protocolVersion == 1) { "dsh 协议版本不兼容：${parsed.protocolVersion}（需 1）" }
        // agentInfo.version identifies the ACP implementation (0.0.1), not the CLI release.
        val sessions = result.optJSONObject("agentCapabilities")?.optJSONObject("sessionCapabilities")
        check(listOf("list", "resume", "close").all { sessions?.optJSONObject(it) != null }) {
            "DeepSeek ACP 缺少会话列表、恢复或关闭能力，请检查开发机的 dsh 配置"
        }
        return parsed
    }

    override suspend fun sessions(query: SessionQuery): SessionPage<DshSession> {
        validate(query)
        // ACP has no limit parameter; page size is a server-side profile setting.
        val params = obj().apply { query.cursor?.let { put("cursor", it.token) } }
        val data = rpc.call("session/list", params, timeout = 90_000)
        val items = data.optJSONArray("sessions").objects().map {
            DshSession(session(it.string("sessionId"), it.string("cwd")), it.string("cwd"))
        }
        val next = data.string("nextCursor").takeIf { it.isNotBlank() }?.let { SessionCursor(origin, it) }
        return SessionPage(items, next, SessionCatalogMode.Paged)
    }

    /** dsh has no project surface; an empty catalog keeps the flat list honest. */
    override suspend fun projects(): ProjectCatalog<EngineProject, EngineSession> = ProjectCatalog(emptyList())

    override suspend fun create(request: EngineCreateRequest, beforeDispatch: suspend () -> Unit): DshCreatedSession {
        require(request.title.isBlank()) { "dsh 引擎不支持自定义标题" }
        require(request.workspacePath.startsWith('/')) { "请输入开发机上的绝对路径" }
        val params = obj("cwd" to request.workspacePath, "mcpServers" to JSONArray())
        beforeDispatch()
        val result = rpc.call("session/new", params, timeout = 90_000)
        val id = result.string("sessionId")
        check(id.isNotBlank()) { "创建结果缺少会话 ID，请核对目录；不要重复创建" }
        return DshCreatedSession(DshSession(session(id, request.workspacePath), request.workspacePath),
            DshConfigOptions.parse(result.optJSONArray("configOptions")))
    }

    /**
     * Dispatches one prompt. Persists through [beforeDispatch] strictly before the
     * request frame is written (review R3); awaits only the write — a failure before
     * that point means nothing was sent and propagates out of this call (review R12).
     * Everything after the write settles via [onTurnOutcome].
     */
    override suspend fun send(message: EngineMessage, beforeDispatch: suspend () -> Unit): EngineReceipt {
        validate(message.session, null)
        require(message.commandId.isNotBlank() && message.text.isNotBlank()) { "请输入消息" }
        check(message.attachments.isEmpty()) { "dsh 引擎一期不支持图片发送" }
        val sessionId = message.session.nativeId
        val handle = PromptHandle(message.commandId)
        check(prompts.putIfAbsent(sessionId, handle) == null) { "该会话已有在途任务" }
        val written = CompletableDeferred<Unit>()
        try {
            beforeDispatch()
        } catch (t: Throwable) { prompts.remove(sessionId, handle); throw t }
        scope.launch {
            try {
                val response = rpc.call("session/prompt",
                    obj("sessionId" to sessionId, "prompt" to textArray(message.text)),
                    timeout = PROMPT_TIMEOUT, onDispatched = { wireId ->
                        handle.wireId.complete(wireId)
                        written.complete(Unit)
                    })
                prompts.remove(sessionId, handle)
                onTurnOutcome(message.session, message.commandId, DshTurnResult.Responded(response.string("stopReason")))
            } catch (t: Throwable) {
                // R18: on disconnect the scope is cancelled first, so this Lost branch is
                // reached only for transport faults on a live connection (e.g. the prompt
                // timeout); the disconnect path itself marks UNCERTAIN in the ViewModel.
                val dispatched = written.isCompleted
                handle.wireId.completeExceptionally(t)
                written.completeExceptionally(t)
                prompts.remove(sessionId, handle)
                val result = when {
                    !dispatched -> DshTurnResult.WriteIncomplete(t.message ?: t.javaClass.simpleName)
                    // After admission, dsh 0.3 can fail a turn or output delivery with the
                    // input still queued. Only invalid parameters prove rejection here.
                    t is RpcException && t.code == -32602 -> DshTurnResult.Rejected(t.code, t.message.orEmpty())
                    else -> DshTurnResult.Lost(t.message ?: t.javaClass.simpleName)
                }
                onTurnOutcome(message.session, message.commandId, result)
            }
        }
        written.await()
        return EngineReceipt(message.commandId, ReceiptDelivery.Accepted, message.session)
    }

    // Both cancel notifications exist in dsh 0.3. Target the exact request: a late
    // session/cancel could cancel a newer prompt or unrelated autonomous activity.
    override suspend fun interrupt(session: EngineSessionRef, runId: String, commandId: String) {
        validate(session, null)
        val handle = prompts[session.nativeId] ?: return
        val wireId = handle.wireId.await()
        if (prompts[session.nativeId] !== handle) return
        rpc.writeNotification("$/cancel_request", obj("requestId" to wireId))
    }

    override suspend fun rename(session: EngineSessionRef, title: String) =
        throw UnsupportedEngineQuery("dsh 引擎不支持重命名")

    override suspend fun choices(): List<EngineChoice> =
        throw UnsupportedEngineQuery("dsh 的模型配置是会话级，请打开会话后切换")

    /** dsh ACP never replays history; the empty page is the honest answer. */
    override suspend fun history(session: EngineSessionRef, cursor: HistoryCursor?,
        onPage: (suspend (HistoryPage) -> Unit)?): HistoryPage {
        validate(session, cursor)
        if (cursor != null) throw UnsupportedEngineQuery("dsh 会话历史不支持分页回放")
        return HistoryPage(session, emptyList(), null)
    }

    /** Reattaches a listed session; cwd must match the persisted header (server-checked). */
    suspend fun resume(session: EngineSessionRef): List<DshConfigOption> {
        validate(session, null)
        require(session.workspacePath.startsWith('/')) { "会话工作区路径无效" }
        val result = rpc.call("session/resume",
            obj("sessionId" to session.nativeId, "cwd" to session.workspacePath, "mcpServers" to JSONArray()),
            timeout = 90_000)
        return DshConfigOptions.parse(result.optJSONArray("configOptions"))
    }

    /**
     * Applies one config selection and returns the server's full option state. The
     * currentValue assertion is deliberate: a silent no-op switch was the v3.2 incident
     * (probe review R2) and must fail loudly instead of persisting a dead model.
     */
    suspend fun setConfigOption(session: EngineSessionRef, configId: String, value: String): List<DshConfigOption> {
        validate(session, null)
        val result = rpc.call("session/set_config_option",
            obj("sessionId" to session.nativeId, "configId" to configId, "value" to value), timeout = 90_000)
        val options = DshConfigOptions.parse(result.optJSONArray("configOptions"))
        val after = options.find { it.id == configId } ?: error("配置返回缺少 $configId，请刷新会话")
        check(after.currentValue == value) { "切换未生效：当前仍为 ${after.currentValue}" }
        return options
    }

    /** Unloads the session from the dsh process; the on-disk session is not deleted. */
    suspend fun closeSession(session: EngineSessionRef) {
        validate(session, null)
        rpc.call("session/close", obj("sessionId" to session.nativeId), timeout = CLOSE_TIMEOUT)
    }

    companion object {
        // Backstop only (design review D14/D17): long agent turns are legitimate, so this
        // must sit far above realistic task length. Hitting it only settles the client
        // side as UNCERTAIN — it neither interrupts the server-side turn nor closes the
        // connection (the frame was already written); real loss detection is onClosed.
        val PROMPT_TIMEOUT = 4 * 60 * 60_000L
        val CLOSE_TIMEOUT = 30_000L
    }
}
