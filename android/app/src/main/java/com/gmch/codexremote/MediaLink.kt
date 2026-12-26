package com.gmch.codexremote

import com.gmch.codexremote.engines.BuiltinEndpoints
import com.gmch.codexremote.transport.EngineEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Same forced command and pinned keys, separate SSH sessions on both hops. */
internal class MediaLink(
    private val profile: ConnectionProfile,
    private val vault: SecretReader,
    private val passes: () -> Pair<String, String>,
) : Closeable {
    private val gate = Mutex()
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transport = AtomicReference<SshTransport?>()
    private var input: DataInputStream? = null
    private var idle: Job? = null

    private object Endpoint : EngineEndpoint by BuiltinEndpoints.Host {
        override val id = "host-media"
    }

    private suspend fun connect(): SshTransport {
        lifetime.coroutineContext.ensureActive()
        transport.get()?.let { return it }
        val ssh = SshTransport()
        transport.set(ssh)
        try {
            lifetime.coroutineContext.ensureActive()
            val (target, jump) = passes()
            ssh.connect(profile, vault, target, jump, Endpoint)
            input = DataInputStream(ssh.input.buffered())
            return ssh
        } catch (e: Throwable) {
            transport.compareAndSet(ssh, null)
            ssh.close()
            throw e
        }
    }

    // A cancelled read can drain only the current frame. Never interrupt a partially
    // consumed frame and then let another request read its tail as a new header.
    private suspend fun exchange(header: JSONObject, upload: ByteArray? = null): ByteArray =
        withContext(Dispatchers.IO) {
            gate.withLock {
                idle?.cancel()
                val fresh = transport.get() == null
                val ssh = connect()
                val finished = AtomicBoolean(false)
                val watchdog = lifetime.launch {
                    delay(if (upload == null) 30_000 else 90_000)
                    if (finished.compareAndSet(false, true)) ssh.close()
                }
                try {
                    val stream = checkNotNull(input)
                    val out = ssh.output
                    if (fresh) {
                        out.write("{\"method\":\"media.open\"}\n".toByteArray())
                        out.flush()
                        val greeting = ByteArray(5)
                        stream.readFully(greeting)
                        check(greeting.contentEquals("PHM1\n".toByteArray())) { "媒体服务版本不匹配" }
                    }
                    currentCoroutineContext().ensureActive()
                    out.write((header.toString() + "\n").toByteArray())
                    if (upload != null) out.write(upload)
                    out.flush()
                    val size = stream.readInt()
                    check(size in 0..CHUNK && (upload == null || header.string("op") == "document" || size == 0)) { "文件已变化或无法读取，请重试" }
                    ByteArray(size).also { stream.readFully(it) }
                } catch (e: Throwable) {
                    transport.compareAndSet(ssh, null)
                    ssh.close()
                    throw e
                } finally {
                    finished.set(true)
                    watchdog.cancel()
                    idle = lifetime.launch {
                        delay(90_000)
                        gate.withLock { if (transport.compareAndSet(ssh, null)) ssh.close() }
                    }
                }
            }
        }

    suspend fun uploadDocument(name: String, bytes: ByteArray): String {
        require(bytes.size in 1..DOCUMENT_LIMIT)
        val reply = exchange(obj("op" to "document", "path" to name, "size" to bytes.size), bytes)
        val path = reply.decodeToString()
        check(path.startsWith("/") && path.endsWith("_$name") && path.none { it.isISOControl() }) { "文件上传未确认" }
        return path
    }

    suspend fun upload(image: ChatAttachment, path: String) {
        require(image.bytes.toLong() in 1..ImagePolicy.OUTPUT_MAX_BYTES)
        exchange(obj("op" to "upload", "path" to path, "size" to image.bytes), image.data)
    }

    suspend fun bytes(file: RemoteFile, root: String, side: Int, digest: String?, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        read(file, root, side, digest, limit, out)
        return out.toByteArray()
    }

    suspend fun read(file: RemoteFile, root: String, side: Int, digest: String?, limit: Long, out: OutputStream) {
        require(root.isNotBlank() && root != "/" && file.size in 0..RemoteFile.MAX_FILE)
        if (side == 0) require(file.size <= limit)
        val header = obj("op" to "read", "path" to file.path, "root" to root, "size" to file.size,
            "modified" to file.modified, "stamp" to file.stamp, "side" to side, "digest" to digest.orEmpty())
        var offset = 0L
        var resumed = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val bytes = try {
                exchange(header.put("offset", offset))
            } catch (e: IOException) {
                // Retry a broken read once at the last confirmed offset. The host
                // revalidates size and modification time. Uploads never enter here.
                if (resumed || (side != 0 && offset > 0)) throw e
                currentCoroutineContext().ensureActive()
                resumed = true
                continue
            }
            offset += bytes.size
            check(offset <= limit) { "文件超过大小限制" }
            out.write(bytes)
            if (bytes.size < CHUNK || (side == 0 && offset == file.size)) break
        }
        check(if (side == 0) offset == file.size else offset > 0) { "文件传输不完整" }
    }

    override fun close() {
        lifetime.cancel()
        transport.getAndSet(null)?.close()
    }

    companion object { const val CHUNK = 32 * 1024 }
}
