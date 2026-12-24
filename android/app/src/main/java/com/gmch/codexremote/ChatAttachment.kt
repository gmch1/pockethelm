package com.gmch.codexremote

/**
 * In-memory image attachment used by the chat composer.
 * Bytes are always processed JPEG output — never the source file. Only encrypted, time-limited drafts are persisted; the
 * stable [id] keys uploads, remote temp paths and retry reuse across one scope.
 */
data class ChatAttachment(
    val id: String,
    val data: ByteArray,
    val displayName: String,
    val mime: String = "image/jpeg"
) {
    val bytes get() = data.size
    val fileName get() = ImagePolicy.outputFileName(id)
    fun summary() = "$displayName (${bytes / 1024}KB)"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChatAttachment) return false
        return id == other.id && displayName == other.displayName && mime == other.mime && data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + mime.hashCode()
        return result
    }

    companion object {
        fun new(processed: ByteArray, sourceName: String): ChatAttachment {
            val id = java.util.UUID.randomUUID().toString().replace("-", "").take(20)
            return ChatAttachment(id, processed, ImagePolicy.cleanDisplayName(sourceName))
        }
    }
}

/**
 * Pure, JVM-testable decisions of the image pipeline: sampling, quality steps, name
 * normalization and source limits. Android decode/EXIF work
 * lives in ImageProcessor; nothing here touches android.*.
 */
object ImagePolicy {
    const val SOURCE_MAX_BYTES = 32L * 1024 * 1024
    const val SOURCE_MAX_SIDE = 32768
    const val SOURCE_MAX_PIXELS = 100_000_000L
    const val OUTPUT_MAX_DIMENSION = 2048
    const val OUTPUT_MAX_BYTES = 8L * 1024 * 1024
    const val MESSAGE_MAX = 4
    val ALLOWED_SOURCE_MIME = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    const val OUTPUT_MIME = "image/jpeg"

    /** Quality ladder: bounded, no endless re-encode loop. Null ends the loop as failure. */
    val QUALITY_STEPS = intArrayOf(85, 75, 65, 55, 50)
    fun qualityAt(attempt: Int): Int? = QUALITY_STEPS.getOrNull(attempt)

    /** Validates decoded source bounds; null means "reject" with the given reason. */
    fun checkSource(width: Int, height: Int, sourceBytes: Long): String? = when {
        width <= 0 || height <= 0 -> "无法识别的图片"
        width > SOURCE_MAX_SIDE || height > SOURCE_MAX_SIDE -> "图片尺寸过大"
        width.toLong() * height > SOURCE_MAX_PIXELS -> "图片像素过多"
        sourceBytes > SOURCE_MAX_BYTES -> "图片文件过大"
        else -> null
    }

    /** Largest power-of-two inSampleSize whose result still covers the target dimension;
     *  the exact scale-down happens after decode, so sampling only bounds memory. */
    fun sampleSize(width: Int, height: Int, maxDimension: Int = OUTPUT_MAX_DIMENSION): Int {
        var size = 1
        while (size < 64 && maxOf(width, height) / (size * 2) >= maxDimension) size *= 2
        return size
    }

    fun outputFileName(id: String) = "pockethelm-$id.jpg"

    /** Display name for chips: strip paths/control chars, cap length, always .jpg. */
    fun cleanDisplayName(source: String): String {
        val base = source.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\x00-\\x1f\\x7f]"), "").trim()
        val stem = base.substringBeforeLast('.').ifBlank { "图片" }
        return stem.take(48).ifBlank { "图片" }
    }

    private val uploadId = Regex("[a-f0-9]{20}")
    fun isUploadId(id: String) = uploadId.matches(id)
    fun idFromPath(path: String): String? {
        val id = path.removePrefix("/tmp/pockethelm-img-").removeSuffix(".jpg")
        return id.takeIf { isUploadId(it) && codexPath(it) == path }
    }

    /** Codex remote temp path: App-generated only, never from user input or server data. */
    fun codexPath(id: String) = "/tmp/pockethelm-img-$id.jpg"
}
