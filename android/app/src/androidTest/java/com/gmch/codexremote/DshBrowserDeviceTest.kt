package com.gmch.codexremote

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import java.util.concurrent.atomic.AtomicBoolean
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Socket
import java.util.UUID

class DshBrowserDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Test fun isolateWebLogin() = runBlocking {
        assumeTrue(inst.targetContext.packageName.endsWith(".preview"))
        val app = TestPrefsApp(UUID.randomUUID().toString()).apply { attach(inst.targetContext) }
        try {
            withContext(Dispatchers.Main) {
                val vault = Vault(app)
                val address = "http://127.0.0.1:42333/"
                val cookies = CookieManager.getInstance()
                prepareWebCookies(vault, "one")
                cookies.setCookie(address, "fixture=one")
                prepareWebCookies(vault, "one")
                assertTrue(cookies.getCookie(address).contains("fixture=one"))
                prepareWebCookies(vault, "two")
                assertNull(cookies.getCookie(address))
            }
        } finally {
            inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
    }

    private fun browser(v: View): WebView? {
        if (v is WebView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) browser(v.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun hostLoginPage() {
        val port = InstrumentationRegistry.getArguments().getString("fixturePort")?.toIntOrNull()
        assumeTrue(port != null)
        requireCleanReleaseBrowser()
        DshWebProxy(0) { client ->
            Socket("127.0.0.1", port!!).use { remote ->
                val input = Thread { runCatching { client.getInputStream().copyTo(remote.getOutputStream()) } }
                input.start()
                remote.getInputStream().copyTo(client.getOutputStream())
            }
        }.use { proxy ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { PocketHelmTheme { DshBrowser(proxy.origin) {} } } }
                val loaded = AtomicBoolean()
                repeat(100) {
                    scenario.onActivity {
                        val web = browser(it.window.decorView)
                        if (web?.url == proxy.origin + "/") {
                            web.evaluateJavascript("!!document.querySelector('#auth-card #title')") { value ->
                                if (value == "true") loaded.set(true)
                            }
                        }
                    }
                    if (loaded.get()) return
                    Thread.sleep(150)
                }
                fail("WebView did not load the Host login page")
            }
        }
    }
    private fun requireCleanReleaseBrowser() {
        // A release fixture must never forward an existing WebView login.
        if (!inst.targetContext.packageName.endsWith(".preview")) {
            var clean = false
            inst.runOnMainSync { clean = !CookieManager.getInstance().hasCookies() }
            assumeTrue("Release WebView already has cookies", clean)
        }
    }

    private fun fixture(html: String, verify: (ActivityScenario<MainActivity>, AtomicBoolean) -> Unit) {
        requireCleanReleaseBrowser()
        val reload = AtomicBoolean()
        DshWebProxy(0) { client ->
            val request = client.getInputStream().bufferedReader()
            while (!request.readLine().isNullOrBlank()) Unit
            client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n" + html).toByteArray())
        }.use { proxy ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        PocketHelmTheme { Column { DshBrowser(proxy.origin) { reload.set(true) } } }
                    }
                }
                verify(scenario, reload)
            }
        }
    }

    @Test fun compatibilityRunsBeforeInlineScript() = fixture("""
        <!doctype html><title>starting</title><script>
        const p = Promise.withResolvers();
        const a = new AbortController(), b = new AbortController();
        const signal = AbortSignal.any([a.signal, b.signal]);
        b.abort('second');
        a.abort('first');
        p.promise.then(value => {
            if (value === 42 && signal.reason === 'second' && AbortSignal.any([a.signal]).aborted)
                document.title = 'ready';
        });
        p.resolve(42);
        </script><body>DSH</body>
    """) { scenario, _ ->
        repeat(60) {
            var ready = false
            scenario.onActivity { ready = browser(it.window.decorView)?.title == "ready" }
            if (ready) return@fixture
            Thread.sleep(150)
        }
        fail("Inline script did not finish")
    }

    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && if (text == "重新加载") node.text?.toString() == text else node.text?.contains(text) == true) return node
        for (i in 0 until node.childCount) find(node.getChild(i), text)?.let { return it }
        return null
    }

    @Test fun fullHeightRootRendersNonZeroHeight() = fixture("""
        <!doctype html><style>html,body,#root{height:100%;margin:0}#app{height:100%;overflow:hidden}</style>
        <body><div id='root'><div id='app'><button>ready</button></div></div></body>
    """) { scenario, _ ->
        val ok = AtomicBoolean()
        var last = "none"
        repeat(60) {
            scenario.onActivity { activity ->
                browser(activity.window.decorView)?.evaluateJavascript(
                    "JSON.stringify([document.documentElement.getBoundingClientRect().height," +
                        "document.body.getBoundingClientRect().height," +
                        "document.getElementById('root')?.getBoundingClientRect().height])"
                ) { value ->
                    last = value ?: "null"
                    val nums = Regex("[0-9]+(?:\\.[0-9]+)?").findAll(last).map { it.value.toDouble() }.toList()
                    if (nums.size == 3 && nums.all { it > 100.0 }) ok.set(true)
                }
            }
            if (ok.get()) return@fixture
            Thread.sleep(150)
        }
        fail("Percentage-height root collapsed inside WebView: $last")
    }

    @Test fun blankPageOffersReload() = fixture("<!doctype html><body><div id='root'></div>") { _, reload ->
        repeat(40) {
            Thread.sleep(500)
            val root = inst.uiAutomation.rootInActiveWindow ?: return@repeat
            val button = find(root, "重新加载") ?: return@repeat
            assertNotNull(find(root, "暂时没有显示内容"))
            assertFalse(reload.get())
            var target = button
            while (!target.isClickable) target = target.parent ?: error("Missing clickable ancestor")
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            inst.waitForIdleSync()
            assertTrue(reload.get())
            return@fixture
        }
        fail("Missing reload action")
    }
}
