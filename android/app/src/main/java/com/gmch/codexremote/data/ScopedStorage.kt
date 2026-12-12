package com.gmch.codexremote.data

import java.security.MessageDigest

internal fun digestParts(vararg values: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    for (value in values) {
        val bytes = value.toByteArray()
        md.update("${bytes.size}:".toByteArray())
        md.update(bytes)
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
