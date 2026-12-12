package com.gmch.codexremote.engines.dsh

import com.gmch.codexremote.engines.contract.EngineSession
import com.gmch.codexremote.engines.contract.EngineSessionRef
import com.gmch.codexremote.objects
import com.gmch.codexremote.string
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wire-facing models for the dsh ACP profile (dsh 0.3.0-rc.1, ACP v1).
 * The session/list summary carries only sessionId/cwd — the title is synthesized
 * client-side and there is no time field to derive, so updatedAt stays 0 and the
 * UI must not imply a last-activity time (task 2026-11-11 acceptance).
 */
internal data class DshSession(override val ref: EngineSessionRef, val cwd: String) : EngineSession {
    override val title get() = dshTitle(cwd, ref.nativeId)
    override val path get() = cwd
    override val updatedAtMillis get() = 0L
}

public fun dshTitle(cwd: String, sessionId: String): String =
    cwd.trimEnd('/').substringAfterLast('/').ifBlank { sessionId.take(8) }

/** A session opened in the chat view; cwd is the identity the server checks on resume. */
data class DshOpenSession(val id: String, val cwd: String) {
    val title get() = dshTitle(cwd, id)
}

internal data class DshCreatedSession(override val session: DshSession, val configOptions: List<DshConfigOption>) :
    com.gmch.codexremote.engines.contract.EngineCreatedSession

/** One selectable value. Model values are opaque `["provider","model"]` JSON strings. */
public data class DshConfigChoice(val value: String, val label: String)

/**
 * Per-session config option from session/new, session/resume or session/set_config_option.
 * Grouped options (model: one group per provider) keep their group label; flat option
 * lists (reasoning_effort) land in a single unnamed group.
 */
public data class DshConfigGroup(val name: String, val choices: List<DshConfigChoice>)
public data class DshConfigOption(val id: String, val currentValue: String, val groups: List<DshConfigGroup>) {
    fun find(value: String): DshConfigChoice? = groups.flatMap { it.choices }.find { it.value == value }
}

public object DshConfigOptions {
    fun parse(items: JSONArray?): List<DshConfigOption> = items.objects().mapNotNull { option ->
        val id = option.string("id")
        if (id.isBlank()) return@mapNotNull null
        val groups = mutableListOf<DshConfigGroup>()
        option.optJSONArray("options").objects().forEach { entry ->
            val nested = entry.optJSONArray("options")
            if (nested != null) groups += DshConfigGroup(entry.string("group").ifBlank { entry.string("name") },
                nested.objects().map { DshConfigChoice(it.string("value"), it.string("name").ifBlank { it.string("value") }) })
            else if (entry.has("value")) groups += DshConfigGroup("",
                listOf(DshConfigChoice(entry.string("value"), entry.string("name").ifBlank { entry.string("value") })))
        }
        DshConfigOption(id, option.string("currentValue"), groups)
    }

    /** dsh sends the whole catalog, including removals. An empty catalog is valid. */
    fun snapshot(update: JSONObject): List<DshConfigOption>? {
        if (update.string("sessionUpdate") != "config_option_update") return null
        val options = update.optJSONArray("configOptions") ?: return null
        return parse(options).takeIf { it.size == options.length() && it.distinctBy { o -> o.id }.size == it.size }
    }
}

/** initialize result — the only capability surface dsh ACP advertises. */
public data class DshInitializeResult(val protocolVersion: Int, val agentVersion: String, val imagePrompt: Boolean) {
    companion object {
        fun parse(result: JSONObject): DshInitializeResult = DshInitializeResult(
            result.optInt("protocolVersion", -1),
            result.optJSONObject("agentInfo")?.string("version").orEmpty(),
            result.optJSONObject("agentCapabilities")?.optJSONObject("promptCapabilities")?.optBoolean("image") == true)
    }
}

/** A server→client session/request_permission awaiting this client's answer. */
public data class DshPermissionOption(val optionId: String, val name: String, val kind: String)
public data class DshPermissionRequest(val rawId: Any, val sessionId: String, val options: List<DshPermissionOption>) {
    companion object {
        fun parse(message: JSONObject): DshPermissionRequest? {
            if (message.string("method") != "session/request_permission" || !message.has("id")) return null
            val params = message.optJSONObject("params") ?: return null
            val options = params.optJSONArray("options").objects().map {
                DshPermissionOption(it.string("optionId"), it.string("name"), it.string("kind"))
            }
            if (options.isEmpty()) return null
            return DshPermissionRequest(message.opt("id")!!, params.string("sessionId"), options)
        }
    }
}

/** Wire shapes for the answer: outcome cancelled is a neutral disposition, never a denial. */
public fun permissionSelected(optionId: String) = JSONObject().put("outcome",
    JSONObject().put("outcome", "selected").put("optionId", optionId))
public fun permissionCancelled() = JSONObject().put("outcome", JSONObject().put("outcome", "cancelled"))
