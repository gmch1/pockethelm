package com.gmch.codexremote.transport

import org.json.JSONObject

/** Native adapter transport seam. onResult runs in receive order before the next event.
 * onDispatched (dsh ACP) fires synchronously once the request frame has been fully
 * written — before it, a failure means the request never left this device. */
interface RpcEndpoint {
    suspend fun call(method: String, params: JSONObject = JSONObject(), timeout: Long = 45_000,
        onResult: (suspend (JSONObject) -> Unit)? = null,
        onDispatched: (() -> Unit)? = null): JSONObject
}
