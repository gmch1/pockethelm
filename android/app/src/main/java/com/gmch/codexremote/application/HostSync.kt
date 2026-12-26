package com.gmch.codexremote.application

import com.gmch.codexremote.*
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** One connection's read-only host subscriptions. Confine calls to the UI dispatcher. */
internal class HostSync(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<UiState>,
    private val transport: () -> RpcEndpoint?,
    private val quietMillis: Long = 8000,
    private val reload: () -> Unit,
) {
    var supportsSummary = false
    private val followError = "暂时收不到新消息，正在重新订阅。"
    private var requested: String? = null
    private var confirmed: String? = null
    private var followJob: Job? = null
    private var summaryJob: Job? = null
    private var catchUp: Job? = null
    private var dirty = false
    private var lastLive = 0L
    private var sequence = 0L
    private var generation = 0

    fun reset() {
        generation++
        supportsSummary = false
        summaryJob?.cancel()
        followJob?.cancel()
        catchUp?.cancel()
        requested = null
        confirmed = null
        dirty = false
        sequence = 0L
        lastLive = 0L
    }

    fun follow(id: String) {
        if (!state.value.useHost || !state.value.connected) return
        val rpc = transport() ?: return
        val token = ++generation
        followJob?.cancel()
        catchUp?.cancel()
        requested = id
        confirmed = null
        dirty = false
        lastLive = 0L
        sequence = 0L
        followJob = scope.launch {
            var backoff = 1000L
            while (isActive && token == generation && rpc === transport()) {
                try {
                    val result = rpc.call("session.follow", obj("threadId" to id), timeout = 8000)
                    ensureActive()
                    check(result.getString("watching") == id)
                    if (generation != token || rpc !== transport()) return@launch
                    confirmed = id
                    state.update { if (it.error == followError) it.copy(error = null) else it }
                    if (backoff > 1000 && id.isNotBlank()) {
                        dirty = true
                        scheduleRead()
                    }
                    return@launch
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (token != generation || rpc !== transport()) return@launch
                    if (id.isNotBlank() && state.value.selected?.id == id)
                        state.update { if (it.error == null) it.copy(error = followError) else it }
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(15000)
                }
            }
        }
    }

    fun refresh(force: Boolean = false) {
        val id = state.value.selected?.id.orEmpty()
        if (force || confirmed != id && (requested != id || followJob?.isActive != true)) follow(id)
        summary()
        if (dirty) scheduleRead()
    }

    fun summary() {
        if (!supportsSummary || !state.value.connected) return
        val rpc = transport() ?: return
        summaryJob?.cancel()
        summaryJob = scope.launch {
            delay(150)
            repeat(3) { attempt ->
                try {
                    val ids = rpc.call("host/blockedQueues", obj()).optJSONArray("threads").strings().toSet()
                    ensureActive()
                    if (rpc === transport()) state.update { it.copy(blockedQueues = ids) }
                    return@launch
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (attempt < 2) delay(1000L shl attempt) }
            }
        }
    }

    fun event(method: String, id: String, seq: Long) {
        if (method == "thread/queue/changed") summary()
        if (id.isBlank() || id != state.value.selected?.id || !state.value.useHost) return
        if (method.startsWith("item/") || method.startsWith("turn/")) lastLive = System.nanoTime()
        if (method != "host/changed" || seq > 0 && seq <= sequence) return
        sequence = maxOf(sequence, seq)
        dirty = true
        scheduleRead()
    }

    private fun scheduleRead() {
        val id = requested ?: return
        if (id.isEmpty() || catchUp?.isActive == true || !state.value.foreground) return
        val token = generation
        catchUp = scope.launch {
            while (dirty && token == generation && state.value.selected?.id == id && state.value.foreground) {
                val remaining = quietMillis - (System.nanoTime() - lastLive) / 1_000_000
                if (lastLive != 0L && remaining > 0 && state.value.selected?.runtime == "active") {
                    delay(remaining)
                    continue
                }
                dirty = false
                reload()
            }
        }
    }
}
