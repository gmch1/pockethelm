package com.gmch.codexremote

import java.net.URI

/** All paths refer to the paired development machine. Never open file: URIs on Android. */
internal class ReplyImagePaths(root: String, cwd: String) {
    private val project = cwd.trimEnd('/').ifEmpty { if (cwd.startsWith('/')) "/" else "" }.takeIf { dir ->
        val raw = root.trimEnd('/')
        val base = if (raw.isEmpty() && root.startsWith('/')) "/" else raw
        base.isNotBlank() && validAbsolute(dir) && when (base) {
            "/" -> dir == "/" || dir.drop(1).split('/').none { isBlockedDotSegment(it) }
            else -> (dir == base || dir.startsWith("$base/")) &&
                dir.removePrefix(base).split('/').none { isBlockedDotSegment(it) }
        }
    }
    private val home = Regex("^/(?:home|Users)/[^/]+").find(root)?.value
        ?: Regex("^/(?:home|Users)/[^/]+").find(cwd)?.value
    private val folders = listOfNotNull(project, "/mnt/data", home?.let { "$it/.local/state/pockethelm/screenshots" })
    private val imageFolders = buildList {
        home?.let { base ->
            for (name in listOf("latest-tables", "refresh-images", "steer-followups"))
                add("$base/.local/state/pockethelm/$name")
            add("$base/.codex/generated_images")
        }
    }

    fun resolve(destination: String): String? = absolute(destination, allowLineFragment = false)?.takeIf(::allows)
    // Engine fields are filesystem paths. In particular, #, ? and % are literal filename characters.
    fun nativeImage(value: String): String? {
        val path = when {
            value.startsWith('/') -> value
            value.startsWith("~/") -> (home ?: return null) + value.drop(1)
            value.substringBefore('/').contains(':') -> return resolve(value)
            else -> (project ?: return null).trimEnd('/') + "/" + value.removePrefix("./")
        }
        return path.takeIf(::allows)
    }

    // Only the explicit content-addressed export directory uses immutable names.
    fun exportDigest(absolute: String): String? {
        val base = home ?: return null
        if (absolute.substringBeforeLast('/') != "$base/.local/state/pockethelm/screenshots") return null
        return exportName.matchEntire(absolute.substringAfterLast('/'))?.groupValues?.get(1)
    }

    fun document(destination: String): String? = absolute(destination, allowLineFragment = true)?.takeIf(::allowsFile)

    /** Returns the most specific configured root directory containing [absolute], for scoped symlink checks. */
    fun rootOf(absolute: String, image: Boolean): String? {
        val candidates = buildList {
            if (image) addAll(imageFolders)
            addAll(folders)
            if (image) {
                if (ImagePolicy.idFromPath(absolute) != null) add("/tmp")
                val sub = home?.let { "$it/.local/state/pockethelm/" }
                if (sub != null && absolute.startsWith(sub)) {
                    val segs = absolute.removePrefix(sub).split('/')
                    if (segs.size >= 3 && segs[0] != "connect" && segs[1] == "screenshots") {
                        add("$sub${segs[0]}/screenshots")
                    }
                }
            }
        }
        return candidates
            .filter { base ->
                val prefix = if (base == "/") "/" else "$base/"
                absolute.startsWith(prefix)
            }
            .maxByOrNull { it.length }
    }

    fun allowedRoots(image: Boolean): List<String> = buildList {
        if (image) {
            addAll(imageFolders)
            add("/tmp")
        }
        addAll(folders)
    }.distinct()

    private fun absolute(destination: String, allowLineFragment: Boolean): String? {
        val value = destination.trim()
        if (value.length !in 1..1536) return null
        val escaped = escapeForUri(value)
        val uri = runCatching { URI(escaped) }.getOrNull() ?: return null
        if (uri.rawAuthority != null || uri.rawQuery != null || uri.isOpaque) return null
        val fragment = uri.rawFragment
        if (fragment != null && (!allowLineFragment || !lineFragment.matches(fragment))) return null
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
            else -> (project ?: return null).trimEnd('/') + "/" + path.removePrefix("./")
        }
    }

    private fun inside(path: String, roots: List<String>) = roots.any { base ->
        val prefix = if (base == "/") "/" else "$base/"
        path.startsWith(prefix) && path.removePrefix(prefix).split('/').none { isBlockedDotSegment(it) }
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

    fun allowsFile(path: String): Boolean {
        if (!validAbsolute(path) || !inside(path, folders)) return false
        val name = path.substringAfterLast('/')
        if (name.startsWith('.')) return false
        val lower = name.lowercase()
        if (lower in namedTextFiles) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext.isNotEmpty() && ext in (textTypes + binaryTypes)
    }

    private fun validAbsolute(path: String): Boolean {
        if (!path.startsWith('/') || path.length > 1536 || path.any { it.isISOControl() || it == '\\' }) return false
        if (path == "/") return true
        val parts = path.drop(1).split('/')
        return parts.size <= 48 && parts.none { it.isBlank() || it == "." || it == ".." }
    }

    companion object {
        private val exportName = Regex("""([a-f0-9]{64})[.](?:png|jpeg|gif|webp)""")
        private val lineFragment = Regex("""^L\d+(?:C\d+)?(?:-L?\d+(?:C\d+)?)?$""")
        private val safeDotDirs = setOf(".github", ".worktrees", ".gitlab", ".circleci")
        val extension = Regex("""\.(?:png|jpe?g|webp|gif)$""", RegexOption.IGNORE_CASE)
        val textTypes = setOf(
            "txt", "md", "markdown", "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx",
            "css", "html", "htm", "log", "csv", "tsv", "xml", "svg", "diff", "patch",
            "rs", "go", "cpp", "hpp", "cc", "c", "h", "swift", "dart", "cs", "rb", "php",
            "json", "yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "gradle",
            "sh", "bash", "zsh", "sql", "vue", "svelte", "lua", "scala"
        )
        val binaryTypes = setOf(
            "apk", "aab", "pdf", "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "docx", "xlsx", "pptx", "epub", "wasm", "jar", "aar", "so", "bin", "db", "sqlite",
            "mp3", "mp4", "wav", "m4a", "ogg", "webm", "mov",
            "png", "jpg", "jpeg", "webp", "gif"
        )
        val namedTextFiles = setOf(
            "makefile", "dockerfile", "gradlew", "gemfile", "rakefile",
            "procfile", "justfile", "cmakelists.txt", "license", "readme", "changelog"
        )

        fun isTextFile(name: String): Boolean {
            val lower = name.lowercase()
            if (lower in namedTextFiles) return true
            val ext = lower.substringAfterLast('.', "")
            return ext.isNotEmpty() && ext in textTypes
        }

        private fun isBlockedDotSegment(segment: String): Boolean =
            segment.startsWith('.') && segment !in safeDotDirs

        private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun escapeForUri(value: String): String {
            val sb = StringBuilder(value.length + 16)
            var i = 0
            while (i < value.length) {
                val c = value[i]
                when {
                    c == ' ' -> sb.append("%20")
                    c == '[' -> sb.append("%5B")
                    c == ']' -> sb.append("%5D")
                    c == '{' -> sb.append("%7B")
                    c == '}' -> sb.append("%7D")
                    c == '^' -> sb.append("%5E")
                    c == '|' -> sb.append("%7C")
                    c == '%' && !(i + 2 < value.length && isHex(value[i + 1]) && isHex(value[i + 2])) -> sb.append("%25")
                    else -> sb.append(c)
                }
                i++
            }
            return sb.toString()
        }
    }
}
