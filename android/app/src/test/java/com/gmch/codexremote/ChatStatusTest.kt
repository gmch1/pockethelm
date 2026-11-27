package com.gmch.codexremote

import org.junit.Assert.*
import org.junit.Test

class ChatStatusTest {
    @Test fun loadingSessionIsNotPresentedAsNewThreadEmptyState() {
        // Opening an existing session clears items first; the loading view must not read as "开始这次工作".
        assertEquals(TimelineView.Loading, timelineView(0, loading = true, error = null))
        assertEquals(TimelineView.Empty, timelineView(0, loading = false, error = null))
    }
    @Test fun loadFailureShowsRetryInsteadOfEmptyState() {
        assertEquals(TimelineView.Error, timelineView(0, loading = true, error = "SSH 通道已关闭"))
        assertEquals(TimelineView.Error, timelineView(0, loading = false, error = "连接已断开"))
        assertEquals(TimelineView.Empty, timelineView(0, loading = false, error = ""))
    }
    @Test fun refreshKeepsExistingMessagesEvenWhileReloadingOrFailed() {
        assertEquals(TimelineView.Content, timelineView(5, loading = true, error = null))
        assertEquals(TimelineView.Content, timelineView(5, loading = false, error = "超时"))
    }
    @Test fun disconnectStopsPretendingAgentIsStillRunning() {
        assertEquals(AgentRun.Offline, codexAgentRun(connected = false, runtime = "active"))
        assertEquals(AgentRun.Running, codexAgentRun(connected = true, runtime = "active"))
        assertEquals(AgentRun.Idle, codexAgentRun(connected = true, runtime = "idle"))
    }
    @Test fun waitingStatesNeverClaimToBeGenerating() {
        // Waiting for the user's interaction is not generation: static label, no spinner state.
        assertEquals("等待交互", agentRunLabel(AgentRun.WaitingInteraction, ""))
        // Codex approvals take the same interaction state, overriding an active runtime.
        assertEquals(AgentRun.WaitingInteraction, codexAgentRun(connected = true, runtime = "active", pendingApprovals = 1))
        assertEquals(AgentRun.Running, codexAgentRun(connected = true, runtime = "active"))
        assertEquals("准备中", agentRunLabel(AgentRun.Idle, "准备中"))
    }
    @Test fun inFlightSendDoesNotTriggerUncertainProtection() {
        // The receipt is persisted before dispatch, so pending=true alone would false-alarm
        // during every ordinary request.
        assertFalse(pendingProtectionVisible(pending = true, inFlight = true))
        assertFalse(pendingProtectionVisible(pending = false, inFlight = true))
    }
    @Test fun protectionReturnsOnceRequestSettlesWithoutDefiniteResult() {
        // One request over time: persisted → in flight (hidden) → settled unknown (protected again).
        val oneRequest = listOf(
            pendingProtectionVisible(pending = true, inFlight = true),
            pendingProtectionVisible(pending = true, inFlight = false))
        assertEquals(listOf(false, true), oneRequest)
        assertTrue(pendingProtectionVisible(pending = true, inFlight = false))
    }
    @Test fun definiteRejectionClearsPendingSoNoProtectionRemains() {
        assertFalse(pendingProtectionVisible(pending = false, inFlight = false))
    }

    // --- RequestScope: simulate real async lifecycles against the guard the ViewModels use ---

    private class FakeChat {
        var epoch = 0; var selection = 0; var selected: String? = null
        var historyLoading = false; var historyError: String? = null; var sending = false
        fun startFirstLoad(id: String): Boolean {
            if (selected != id) return false
            historyLoading = true; historyError = null
            return true
        }
        fun failFirstLoad(scope: RequestScope, message: String) {
            val applies = scope.appliesTo(epoch, selection, selected)
            if (!applies) return
            historyLoading = false; historyError = message
        }
        fun endPagination(scope: RequestScope) {
            val applies = scope.appliesTo(epoch, selection, selected)
            if (applies) historyLoading = false
        }
    }

    @Test fun lateFailureFromOldSessionNeverClearsNewSessionsLoading() {
        val chat = FakeChat()
        // Open session A and start its first history load, capturing its scope.
        chat.selected = "A"; assertTrue(chat.startFirstLoad("A"))
        val scope = RequestScope(chat.epoch, chat.selection, "A")
        // User opens session B before A's history returns: B owns the loading state now.
        chat.selection++; chat.selected = "B"; assertTrue(chat.startFirstLoad("B"))
        // A's failure finally arrives — it must not clear or error B's view.
        chat.failFirstLoad(scope, "加载失败")
        assertTrue(chat.historyLoading)
        assertNull(chat.historyError)
    }

    @Test fun lateResultAfterDisconnectReconnectIsDiscarded() {
        val chat = FakeChat()
        chat.selected = "A"; assertTrue(chat.startFirstLoad("A"))
        val scope = RequestScope(chat.epoch, chat.selection, "A")
        // Disconnect + reconnect bumps the connection generation.
        chat.epoch++
        chat.failFirstLoad(scope, "SSH 通道已关闭")
        assertTrue(chat.historyLoading)
        assertNull(chat.historyError)
    }

    @Test fun failureForTheCurrentSessionEndsLoadingWithError() {
        val chat = FakeChat()
        chat.selected = "A"; assertTrue(chat.startFirstLoad("A"))
        chat.failFirstLoad(RequestScope(chat.epoch, chat.selection, "A"), "连接已关闭")
        assertFalse(chat.historyLoading)
        assertEquals("连接已关闭", chat.historyError)
    }

    @Test fun latePaginationCleanupCannotClearAnotherSessionsLoading() {
        val chat = FakeChat()
        chat.selected = "A"; chat.historyLoading = true
        val scope = RequestScope(chat.epoch, chat.selection, "A")
        chat.selection++; chat.selected = "B"; chat.historyLoading = true
        chat.endPagination(scope)
        assertTrue(chat.historyLoading)
        // Same-scope completion does clear it.
        chat.selected = "A"; chat.selection--
        chat.endPagination(scope)
        assertFalse(chat.historyLoading)
    }

    @Test fun inFlightSendClearsOnlyItsOwnSessionAndKeepsUncertainOwnership() {
        val chat = FakeChat()
        chat.selected = "A"; chat.sending = true
        val scope = RequestScope(chat.epoch, chat.selection, "A")
        // Switched away mid-send: finally must not touch B, and B's open already reset sending.
        chat.selection++; chat.selected = "B"; chat.sending = false
        val guardClears = scope.appliesTo(chat.epoch, chat.selection, chat.selected)
        assertFalse(guardClears)
        assertFalse(chat.sending)
        // Same session: the guarded finally does clear the sending display state.
        assertTrue(scope.appliesTo(scope.epoch, scope.selection, "A"))
    }

    @Test fun offlineOpenShowsReconnectHintInsteadOfSpinner() {
        // openThread sets loading=connected; offline must show an error/hint, never a spinner.
        val connected = false
        val historyLoading = connected
        val historyError = if (connected) null else "离线缓存 · 重连后加载会话内容"
        assertFalse(historyLoading)
        assertEquals(TimelineView.Error, timelineView(0, historyLoading, historyError))
        assertEquals(TimelineView.Loading, timelineView(0, true, null))
    }

    // ---- 2026-11-04-connection-error-leaks: connection failure messaging ----

    @Test fun unknownHostBecomesActionableMessageKeepingHost() {
        val message = connectionFailureMessage(java.net.UnknownHostException("jump.901200.xyz"))
        assertTrue(message.contains("jump.901200.xyz"))
        assertTrue(message.contains("网络可能尚未就绪"))
        assertTrue(message.contains("重连"))
        assertFalse(message.contains("UnknownHostException"))
        // Host name is clipped to keep the banner single-line friendly.
        val long = connectionFailureMessage(java.net.UnknownHostException("x".repeat(500)))
        assertTrue(long.length < 300)
    }

    @Test fun otherConnectionFailuresKeepOriginalMessage() {
        assertEquals("SSH 通道已关闭", connectionFailureMessage(java.io.IOException("SSH 通道已关闭")))
        assertEquals("SomeFailure", connectionFailureMessage(object : Exception("SomeFailure") {}))
        assertEquals("RuntimeException", connectionFailureMessage(RuntimeException()))
    }

    // ---- R10: JSch wraps UnknownHostException in JSchException ----

    @Test fun jschWrappedDnsFailureIsUnwrappedWithJumpLabel() {
        // JSch 2.28.8 wraps connect-time DNS failure as JSchException("Session.connect: "
        // + e.message, cause = UnknownHostException) — format verified against the
        // cached 2.28.8 jar by the implementation review.
        val cause = java.net.UnknownHostException("dns-probe.invalid")
        val thrown = com.jcraft.jsch.JSchException("Session.connect: " + cause.message, cause)
        val message = connectionFailureMessage(thrown, "跳板机")
        assertTrue(message.contains("dns-probe.invalid"))
        assertTrue(message.contains("跳板机"))
        assertTrue(message.contains("网络可能尚未就绪"))
        assertFalse(message.contains("JSchException"))
        assertFalse(message.contains("Session.connect"))
        assertFalse(message.contains("UnknownHostException"))
    }

    @Test fun deeperWrappingStillFindsTheDnsCause() {
        val inner = java.net.UnknownHostException("jump.901200.xyz")
        val wrapped = java.io.IOException("outer", com.jcraft.jsch.JSchException("Session.connect: java.net.UnknownHostException: jump.901200.xyz", inner))
        val message = connectionFailureMessage(wrapped, "开发机")
        assertTrue(message.contains("jump.901200.xyz"))
        assertTrue(message.contains("开发机"))
        assertFalse(message.contains("IOException"))
    }

    @Test fun blankHostFallsBackWithoutNull() {
        val message = connectionFailureMessage(java.net.UnknownHostException("  "), "跳板机")
        assertTrue(message.contains("无法解析跳板机地址："))
        assertFalse(message.contains("null"))
    }
}
