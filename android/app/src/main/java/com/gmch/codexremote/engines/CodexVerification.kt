package com.gmch.codexremote.engines

import com.gmch.codexremote.*

internal suspend fun verifyCodexEnvironment(profile: ConnectionProfile, secrets: SecretReader) {
    val candidate = SshTransport()
    var rpc: RpcClient? = null
    try {
        candidate.connect(profile, secrets, "", "", BuiltinEndpoints.Codex)
        val client = RpcClient(candidate.input, candidate.output, {}, {}); rpc = client
        client.initialize()
    } finally { rpc?.close(); candidate.close() }
}
