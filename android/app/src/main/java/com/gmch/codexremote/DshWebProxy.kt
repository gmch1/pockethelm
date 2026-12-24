package com.gmch.codexremote

import com.gmch.codexremote.engines.BuiltinEndpoints
import kotlinx.coroutines.*
import java.io.Closeable
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One exec channel per browser TCP connection, including WebSocket upgrades. */
internal class DshWebProxy(
    port: Int,
    private val forward: (Socket) -> Unit
) : Closeable {
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress("127.0.0.1", port), 32)
    }
    val origin = "http://127.0.0.1:${server.localPort}"
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Java Semaphore.tryAcquire avoids coroutine cancellation races between acquire and flag assignment.
    private val slots = Semaphore(12)

    init {
        scope.launch {
            while (isActive) {
                val socket = try { server.accept() } catch (_: SocketException) { break }
                clients.add(socket)
                if (server.isClosed) { clients.remove(socket); runCatching { socket.close() }; break }
                launch {
                    val acquired = try {
                        runInterruptible(Dispatchers.IO) { slots.tryAcquire(15, TimeUnit.SECONDS) }
                    } catch (_: CancellationException) {
                        false
                    } catch (_: InterruptedException) {
                        false
                    }
                    try {
                        if (acquired && !server.isClosed) socket.use(forward)
                    } catch (_: Exception) { /* Browser closes speculative requests and retries reads. */ }
                    finally {
                        clients.remove(socket)
                        runCatching { socket.close() }
                        if (acquired) slots.release()
                    }
                }
            }
        }
    }

    override fun close() {
        server.close()
        clients.forEach { runCatching { it.close() } }
        scope.cancel()
    }
}

internal fun SshTransport.forwardDshWeb(profile: ConnectionProfile, socket: Socket, onBroken: (() -> Unit)? = null) {
    val exec = try {
        webChannel()
    } catch (e: Exception) {
        if (!isWebSessionAlive()) onBroken?.invoke()
        throw e
    }
    try {
        exec.setCommand(BuiltinEndpoints.DshWeb.command(profile))
        exec.setPty(false)
        exec.setInputStream(socket.getInputStream())
        val fromHost = exec.inputStream
        exec.connect(15_000)
        fromHost.copyTo(socket.getOutputStream(), 32768)
        runCatching { socket.shutdownOutput() }
    } catch (e: Exception) {
        if (!isWebSessionAlive()) onBroken?.invoke()
        throw e
    } finally {
        exec.disconnect()
    }
}
