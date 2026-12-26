package com.gmch.codexremote

import androidx.test.platform.app.InstrumentationRegistry
import com.gmch.codexremote.data.PreviewCache
import com.gmch.codexremote.data.digestParts
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class MediaCacheDeviceTest {
    @Test fun sharedReadsAndLastSubscriberCancellation() = runBlocking {
        val cache = PhotoCache()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var requests = 0
        suspend fun load() = cache.read("image") {
            requests++
            started.complete(Unit)
            finish.await()
            byteArrayOf(7)
        }
        val first = async { load() }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { load() }
        first.cancelAndJoin()
        finish.complete(Unit)
        assertArrayEquals(byteArrayOf(7), second.await())
        assertEquals(1, requests)
        assertArrayEquals(byteArrayOf(7), load())
        assertEquals(1, requests)

        for (leave in listOf(false, true)) {
            val reading = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val job = async {
                cache.read("not-cached") {
                    reading.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }
            }
            reading.await()
            if (leave) cache.cancelPending() else job.cancel()
            withTimeout(3000) { stopped.await(); job.join() }
            assertTrue(job.isCancelled)
        }
    }

    @Test fun diskPreviewIsEncryptedAndVersionScoped() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(context) }
        val directory = File(app.noBackupFilesDir, "previews")
        try {
            val bytes = "private-picture".repeat(4000).toByteArray()
            val key = digestParts("machine", "version", "768")
            PreviewCache(directory, Vault(app)).put(key, bytes)
            val cache = PreviewCache(directory, Vault(app))
            assertArrayEquals(bytes, cache.read(key))
            assertFalse(File(directory, key).readBytes().contentEquals(bytes))
            assertNull(cache.read(digestParts("machine", "next", "768")))
            assertNull(cache.read(digestParts("other", "version", "768")))
            assertNull(cache.read(digestParts("machine", "version", "1600")))
            File(directory, key).writeBytes(byteArrayOf(1))
            assertNull(cache.read(key))
        } finally {
            app.noBackupFilesDir.deleteRecursively()
            context.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
    }
}
