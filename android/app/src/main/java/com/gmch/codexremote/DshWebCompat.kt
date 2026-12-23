package com.gmch.codexremote

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

// DSH calls Promise.withResolvers inline in the initial HTML, before its modules run.
// The exact origin includes the local proxy port. Never expose a native JS bridge.
internal fun WebView.installDshCompatibility(origin: String): Boolean {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return false
    WebViewCompat.addDocumentStartJavaScript(this, DSH_BOOT_SCRIPT, setOf(origin))
    return true
}

private const val DSH_BOOT_SCRIPT = """
(function () {
    if (window !== window.top) return;
    if (typeof Promise.withResolvers !== 'function') {
        Object.defineProperty(Promise, 'withResolvers', {
            configurable: true, writable: true,
            value: function withResolvers() {
                let resolve, reject;
                const promise = new this((yes, no) => { resolve = yes; reject = no; });
                return { promise, resolve, reject };
            }
        });
    }
    if (typeof AbortSignal.any !== 'function') {
        Object.defineProperty(AbortSignal, 'any', {
            configurable: true, writable: true,
            value: function any(signals) {
                const sources = new Set(signals);
                const controller = new AbortController();
                for (const signal of sources) {
                    if (!(signal instanceof AbortSignal)) throw new TypeError('Expected AbortSignal');
                    if (signal.aborted) {
                        controller.abort(signal.reason);
                        return controller.signal;
                    }
                }
                for (const signal of sources) {
                    signal.addEventListener('abort', () => controller.abort(signal.reason),
                        { once: true, signal: controller.signal });
                }
                return controller.signal;
            }
        });
    }
})();
"""
