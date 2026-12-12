package com.gmch.codexremote

import java.net.URI

/** All paths refer to the paired development machine. Never open file: URIs on Android. */
internal class ReplyImagePaths(root: String, cwd: String) {
    private val project = cwd.trimEnd('/').takeIf { dir ->
        val base = root.trimEnd('/')
        base.isNotBlank() && (dir == base || dir.startsWith("$base/")) && validAbsolute(dir) &&
            dir.removePrefix(base).split('/').none { it.startsWith('.') }
    }
    private val home = Regex("^/(?:home|Users)/[^/]+").find(root)?.value
    private val folders = listOfNotNull(project, "/mnt/data", home?.let { "$it/.local/state/pockethelm/screenshots" })
    private val imageFolders = buildList {
        home?.let { base ->
            for (name in listOf("latest-tables", "refresh-images", "steer-followups"))
                add("$base/.local/state/pockethelm/$name")
            add("$base/.codex/generated_images")
        }
    }

    fun resolve(destination: String): String? = absolute(destination)?.takeIf(::allows)
    // Engine fields are filesystem paths. In particular, #, ? and % are literal filename characters.
    fun nativeImage(value: String): String? {
        val path = when {
            value.startsWith('/') -> value
            value.startsWith("~/") -> (home ?: return null) + value.drop(1)
            value.substringBefore('/').contains(':') -> return resolve(value)
            else -> (project ?: return null) + "/" + value.removePrefix("./")
        }
        return path.takeIf(::allows)
    }

    // Only the explicit content-addressed export directory uses immutable names.
    fun exportDigest(absolute: String): String? {
        val base = home ?: return null
        if (absolute.substringBeforeLast('/') != "$base/.local/state/pockethelm/screenshots") return null
        return exportName.matchEntire(absolute.substringAfterLast('/'))?.groupValues?.get(1)
    }

    fun document(destination: String): String? = absolute(destination)?.takeIf(::allowsFile)

    private fun absolute(destination: String): String? {
        val value = destination.trim()
        if (value.length !in 1..1024) return null
        val uri = runCatching { URI(value.replace(" ", "%20")) }.getOrNull() ?: return null
        if (uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null || uri.isOpaque) return null
        val path = uri.path ?: return null
        when (uri.scheme?.lowercase()) {
            null -> Unit
            "file" -> if (!path.startsWith('/')) return null
            "sandbox" -> if (!path.startsWith("/mnt/data/")) return null
            else -> return null
        }
        return when {
            path.startsWith('/') -> path
            path.startsWith("~/") -> (home ?: return null) + path.drop(1)
            else -> (project ?: return null) + "/" + path.removePrefix("./")
        }
    }

    private fun inside(path: String, roots: List<String>) = roots.any { base ->
        path.startsWith("$base/") && path.removePrefix("$base/").split('/').none { it.startsWith('.') }
    }

    fun allows(path: String): Boolean {
        if (!validAbsolute(path) || !extension.containsMatchIn(path)) return false
        if (ImagePolicy.idFromPath(path) != null || inside(path, imageFolders + folders)) return true
        // Evidence exported by any task has a dedicated screenshots/ subdirectory.
        val sub = home?.let { "$it/.local/state/pockethelm/" } ?: return false
        if (!path.startsWith(sub)) return false
        val segments = path.removePrefix(sub).split('/')
        return segments.size >= 3 && segments[0] != "connect" && segments[1] == "screenshots" &&
            segments.none { it.startsWith('.') }
    }

    fun allowsFile(path: String) = validAbsolute(path) && inside(path, folders) &&
        path.substringAfterLast('.').lowercase() in (textTypes + binaryTypes)

    private fun validAbsolute(path: String): Boolean {
        if (!path.startsWith('/') || path.length > 1536 || path.any { it.isISOControl() || it == '\\' }) return false
        val parts = path.drop(1).split('/')
        return parts.size <= 16 && parts.none { it.isBlank() || it == "." || it == ".." }
    }

    companion object {
        private val exportName = Regex("""([a-f0-9]{64})[.](?:png|jpeg|gif|webp)""")
        val extension = Regex("""\.(?:png|jpe?g|webp|gif)$""", RegexOption.IGNORE_CASE)
        val textTypes = setOf("txt","md","kt","java","py","js","ts","css","html","log","csv","xml","diff","patch","rs","go","cpp","c","h","swift","dart")
        val binaryTypes = setOf("apk","pdf","zip","docx","xlsx","pptx")
    }
}
