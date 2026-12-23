package com.gmch.codexremote

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DshWebProxyTest {
    @Test
    fun burstConnectionsBeyondSlotLimitQueueInsteadOfDropping() {
        val proxy = DshWebProxy(0) { socket ->
            val line = socket.getInputStream().bufferedReader().readLine() ?: return@DshWebProxy
            Thread.sleep(60)
            socket.getOutputStream().write("echo:$line\n".toByteArray())
            socket.getOutputStream().flush()
        }
        val port = proxy.origin.substringAfterLast(':').toInt()
        val pool = Executors.newFixedThreadPool(16)
        try {
            val tasks = (1..16).map { id ->
                Callable {
                    Socket("127.0.0.1", port).use { client ->
                        client.soTimeout = 5_000
                        client.getOutputStream().write("req-$id\n".toByteArray())
                        client.getOutputStream().flush()
                        client.getInputStream().bufferedReader().readLine()
                    }
                }
            }
            val results = pool.invokeAll(tasks).map { it.get(10, TimeUnit.SECONDS) }
            assertEquals((1..16).map { "echo:req-$it" }, results)
        } finally {
            pool.shutdownNow()
            proxy.close()
        }
    }
}
