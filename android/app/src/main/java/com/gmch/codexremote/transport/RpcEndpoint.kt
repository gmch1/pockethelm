package com.gmch.codexremote.transport

import org.json.JSONObject

/** Native adapter transport seam. onResult runs in receive order before the next event.
 * onDispatched (dsh ACP) fires synchronously with the request id once the frame has
 * been fully written — before it, a failure means the request never left this device.
 * writeNotification sends a JSON-RPC notification with no response (dsh: $/cancel_request). */
interface RpcEndpoint {
    suspend fun call(method: String, params: JSONObject = JSONObject(), timeout: Long = 45_000,
        onResult: (suspend (JSONObject) -> Unit)? = null,
        onDispatched: ((requestId: String) -> Unit)? = null): JSONObject
    suspend fun writeNotification(method: String, params: JSONObject = JSONObject())
}
