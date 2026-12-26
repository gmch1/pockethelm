package com.gmch.codexremote.engines.codex

import com.gmch.codexremote.*
import com.gmch.codexremote.transport.RpcEndpoint
import org.json.JSONArray
import org.json.JSONObject

data class ThreadGoal(val objective: String, val status: String, val tokens: Long, val budget: Long?) {
    companion object {
        fun parse(raw: JSONObject) = ThreadGoal(raw.getString("objective"), raw.getString("status"),
            raw.optLong("tokensUsed"), raw.optLong("tokenBudget", -1).takeIf { it > 0 })
    }
}

internal enum class AccessMode(val label: String, val type: String, val approval: String) {
    Read("只读", "readOnly", "on-request"),
    Project("工作区写入", "workspaceWrite", "on-request"),
    Full("完全访问 · 免审批", "dangerFullAccess", "never")
}

internal class ThreadOperations(private val rpc: RpcEndpoint, private val thread: SessionInfo,
    private val current: () -> Boolean) {
    private suspend fun request(method: String, params: JSONObject): JSONObject {
        check(current()) { "会话已切换" }
        val reply = try { rpc.call(method, params) }
        catch (e: RpcException) {
            if (e.code == -32601) error("此开发机暂不支持该功能")
            throw e
        }
        check(current()) { "会话已切换，请重新核对结果" }
        return reply
    }
    private fun ref() = obj("threadId" to thread.id)
    suspend fun entries(root: String, folders: List<String>): List<Pair<String, Boolean>> {
        val base = checkNotNull(ReplyImagePaths(root, thread.cwd).project) { "会话不在项目目录内" }
        require(base != "/" && folders.all(::referenceName))
        var path = base
        for (part in listOf("") + folders) {
            if (part.isNotEmpty()) path += "/$part"
            val metadata = request("fs/getMetadata", obj("path" to path))
            check(metadata.optBoolean("isDirectory") && !metadata.optBoolean("isSymlink", true)) { "目录不可用" }
        }
        return request("fs/readDirectory", obj("path" to path)).optJSONArray("entries").objects()
            .filter { !it.optBoolean("isSymlink") && referenceName(it.string("fileName")) }
            .map { it.string("fileName") to it.optBoolean("isDirectory") }
            .sortedWith(compareBy({ !it.second }, { it.first }))
    }

    suspend fun readGoal() = request("thread/goal/get", ref()).optJSONObject("goal")?.let(ThreadGoal::parse)
    suspend fun setGoal(objective: String?, status: String?, budget: Long?): ThreadGoal {
        require(objective == null || objective.isNotBlank())
        require(status == null || status in setOf("paused", "active"))
        require(budget == null || budget > 0)
        val params = ref().put("origin", "user")
        objective?.let { params.put("objective", it).put("tokenBudget", budget ?: JSONObject.NULL) }
        status?.let { params.put("status", it) }
        return ThreadGoal.parse(request("thread/goal/set", params).getJSONObject("goal"))
    }
    suspend fun clearGoal() {
        request("thread/goal/clear", ref().put("origin", "user"))
    }
    suspend fun skills(): List<Pair<String, String>> =
        request("skills/list", obj("cwds" to JSONArray().put(thread.cwd))).getJSONArray("data").objects()
            .filter { it.string("cwd") == thread.cwd }.flatMap { it.optJSONArray("skills").objects() }
            .filter { it.optBoolean("enabled") && it.string("name").matches(Regex("[a-zA-Z0-9_.-]{1,128}")) }
            .distinctBy { it.string("name") }.map { it.string("name") to it.string("description").take(160) }

    suspend fun fork(directory: String, root: String): SessionInfo {
        if (directory != thread.cwd) {
            require(directory.startsWith(root.trimEnd('/') + "/") && directory.split('/').none { it == ".." || it == "." })
            val git = request("fs/getMetadata", obj("path" to directory.trimEnd('/') + "/.git"))
            require(git.optBoolean("isFile") && !git.optBoolean("isSymlink", true)) { "请选择已有的 Git 工作树目录" }
        }
        val raw = request("thread/fork", ref().put("cwd", directory).put("excludeTurns", true)
            .put("deferGoalContinuation", true)).getJSONObject("thread")
        val created = SessionInfo.parse(raw)
        check(created.id.isNotEmpty() && created.id != thread.id && created.cwd == directory) { "分叉结果待核对，请刷新目录" }
        return created
    }

    suspend fun mode(mode: AccessMode?, plan: Boolean?, settings: ModelSettings): ModelSettings {
        require((mode != null) != (plan != null))
        val params = ref()
        if (mode != null) params.put("sandboxPolicy", obj("type" to mode.type)).put("approvalPolicy", mode.approval)
        if (plan != null) {
            require(settings.model.isNotBlank())
            params.put("collaborationMode", obj("mode" to if (plan) "plan" else "default",
                "settings" to obj("model" to settings.model, "reasoning_effort" to settings.effort,
                    "developer_instructions" to JSONObject.NULL)))
        }
        request("thread/settings/update", params)
        val reply = request("thread/resume", ref().put("excludeTurns", true))
        check(reply.getJSONObject("thread").string("id") == thread.id)
        val actual = ModelSettings.parse(reply)
        if (mode != null) check(actual.sandbox == mode.type && reply.string("approvalPolicy") == mode.approval) {
            "开发机返回的权限与选择不一致，请刷新核对"
        }
        if (plan != null) check(reply.optJSONObject("collaborationMode")?.string("mode") ==
            (if (plan) "plan" else "default")) { "模式切换结果待核对" }
        return actual
    }
}
