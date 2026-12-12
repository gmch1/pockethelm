package com.gmch.codexremote

import java.net.URI

/** Do not put raw ACP details (which may include file paths) on the screen. */
enum class DshOpenProblem(val explanation: String) {
    InUse("这个会话正在别处使用。你可以在网页版继续，或稍后再试。"),
    Workspace("项目目录和创建会话时不一致。请在电脑上检查项目位置。"),
    Missing("找不到这个会话。请返回列表刷新，或去网页版查看。"),
    Connection("暂时连不上开发机，请检查连接后重试。"),
    Other("暂时打不开这个会话。可以再试一次，或去网页版查看。");

    companion object {
        fun from(e: Exception): DshOpenProblem {
            val reason = listOfNotNull(e.message, (e as? RpcException)?.details).joinToString(" ").lowercase()
            return when {
                "already owned by an active write handle" in reason || "session is already active" in reason -> InUse
                "session cwd does not match" in reason || "cwd must be an absolute path" in reason ||
                    "is not a directory" in reason || "cwd" in reason && "does not resolve" in reason -> Workspace
                "session is not resumable" in reason || "session not found" in reason -> Missing
                e is java.io.IOException -> Connection
                else -> Other
            }
        }
    }
}

/** Only keep a bare Web origin. Login, credentials and session selection stay in the browser. */
internal fun dshWebOrigin(raw: String): String? {
    val url = raw.trim()
    if (url.length !in 1..512 || url.any { it.isWhitespace() || it.isISOControl() }) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() ||
        uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        uri.rawPath !in setOf("", "/") || (uri.port != -1 && uri.port !in 1..65535) ||
        uri.rawAuthority.endsWith(':')) return null
    return "${uri.scheme.lowercase()}://${uri.rawAuthority}/"
}
