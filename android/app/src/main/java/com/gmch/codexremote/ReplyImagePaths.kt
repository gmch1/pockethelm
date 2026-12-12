package com.gmch.codexremote

import java.net.URI

/** Resolve paths on the paired development machine. Never feed file: links to Android. */
internal class ReplyImagePaths(root: String, cwd: String) {
    private val project = cwd.trimEnd('/').takeIf { dir ->
        val base = root.trimEnd('/')
        base.isNotBlank() && (dir == base || dir.startsWith("$base/")) && validAbsolute(dir) &&
            dir.removePrefix(base).split('/').none { it.startsWith('.') }
    }
    private val home = Regex("^/(?:home|Users)/[^/]+").find(root)?.value
    // Keep pairing exports and other private state outside the preview roots.
    // Older releases linked to these three screenshot folders directly.
    private val folders = buildList {
        project?.let { add(it) }
        add("/mnt/data")
        home?.let { base ->
            for (name in listOf("screenshots", "latest-tables", "refresh-images", "steer-followups"))
                add("$base/.local/state/pockethelm/$name")
        }
    }

    fun resolve(destination: String): String? {
        val value = destination.trim()
        if (value.length !in 1..1024 || !extension.containsMatchIn(value)) return null
        val uri = runCatching { URI(value.replace(" ", "%20")) }.getOrNull() ?: return null
        if (uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null || uri.isOpaque) return null
        val path = uri.path ?: return null
        when (uri.scheme?.lowercase()) {
            null -> Unit
            "file" -> if (!path.startsWith('/')) return null
            "sandbox" -> if (!path.startsWith("/mnt/data/")) return null
            else -> return null
        }
        val absolute = when {
            path.startsWith('/') -> path
            path.startsWith("~/") -> (home ?: return null) + path.drop(1)
            else -> (project ?: return null) + "/" + path.removePrefix("./")
        }
        return absolute.takeIf(::allows)
    }

    fun allows(path: String): Boolean {
        if (!validAbsolute(path) || !extension.containsMatchIn(path)) return false
        if (ImagePolicy.idFromPath(path) != null) return true
        val folder = folders.firstOrNull { path.startsWith("$it/") }
            ?: return false
        return path.removePrefix("$folder/").split('/').none { it.startsWith('.') }
    }

    private fun validAbsolute(path: String): Boolean {
        if (!path.startsWith('/') || path.length > 1536 || path.any { it.isISOControl() || it == '\\' }) return false
        val parts = path.drop(1).split('/')
        return parts.size <= 16 && parts.none { it.isBlank() || it == "." || it == ".." }
    }

    companion object {
        val extension = Regex("""\.(?:png|jpe?g|webp|gif)$""", RegexOption.IGNORE_CASE)
    }
}
