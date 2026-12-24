package com.gmch.codexremote

import android.content.Context
import com.gmch.codexremote.data.*
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Private preferences contain ciphertext only; the non-exportable AES key stays in Android Keystore. */
fun interface SecretReader { fun get(name: String): String? }

class Vault(context: Context) : SecretReader {
    private val prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE)
    private val prefsLock = Any()
    // Maps key -> (encodedCiphertext, plaintext) so cross-instance writes to the same
    // SharedPreferences file are always detected while avoiding repeat Keystore IPC/decryption.
    private val cache = object : LinkedHashMap<String, Pair<String, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, String>>?) = size > 256
    }
    private val cacheLock = Any()
    private val key: SecretKey by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("codex-remote-v1", null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("codex-remote-v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun put(name: String, value: String?) = commitValues(mapOf(name to value))

    internal fun commitValues(values: Map<String, String?>) {
        // Encrypt outside prefsLock so heavy blob/draft encryption never stalls prefs reads.
        val encoded = LinkedHashMap<String, String?>(values.size)
        for ((name, value) in values) {
            encoded[name] = value?.let { Base64.encodeToString(encrypt(name, it.toByteArray()), Base64.NO_WRAP) }
        }
        synchronized(prefsLock) {
            val editor = prefs.edit()
            for ((name, cipherText) in encoded) {
                if (cipherText == null) editor.remove(name)
                else editor.putString(name, cipherText)
            }
            check(editor.commit()) { "无法保存本地数据" }
            synchronized(cacheLock) {
                for ((name, value) in values) {
                    val cipherText = encoded[name]
                    if (value == null || cipherText == null) cache.remove(name)
                    else cache[name] = cipherText to value
                }
            }
        }
    }

    internal fun encrypt(name: String, value: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(name.toByteArray()) }
        return cipher.iv + cipher.doFinal(value)
    }

    override fun get(name: String): String? {
        val encoded = synchronized(prefsLock) { prefs.getString(name, null) }
        if (encoded == null) {
            synchronized(cacheLock) { cache.remove(name) }
            return null
        }
        synchronized(cacheLock) {
            cache[name]?.takeIf { it.first == encoded }?.let { return it.second }
        }
        val plain = decrypt(name, Base64.decode(encoded, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        synchronized(cacheLock) { cache[name] = encoded to plain }
        return plain
    }

    internal fun decrypt(name: String, bytes: ByteArray): ByteArray {
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            updateAAD(name.toByteArray())
        }
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size))
    }
}

data class ConnectionProfile(
    val name: String = "尚未配对", val useJump: Boolean = true,
    val jumpHost: String = "", val jumpPort: Int = 22, val jumpUser: String = "",
    val host: String = "", val port: Int = 22, val user: String = "",
    val root: String = "", val binary: String = "codex", val socket: String = "",
    val useDeviceKey: Boolean = true, val environmentId: String = "", val configVersion: Int = 0
) {
    val identity: String by lazy { "scope3-" + digestParts(
        if (useJump) jumpHost else "", if (useJump) jumpUser else "", if (useJump) jumpPort.toString() else "",
        host, port.toString(), user, socket, environmentId, root, binary
    ) }
    fun validate() {
        if (useDeviceKey) {
            require(configVersion == 2 && environmentId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "请使用新版连接码重新配对" }
            require(useJump && jumpUser != "root" && user != "root") { "配对设备必须使用无特权连接账号" }
        }
        require(host.isNotBlank() && user.isNotBlank()) { "请填写目标主机与用户名" }
        require(port in 1..65535 && jumpPort in 1..65535) { "端口范围为 1–65535" }
        require(!useJump || (jumpHost.isNotBlank() && jumpUser.isNotBlank())) { "请填写跳板主机与用户名" }
        require(root.startsWith('/')) { "项目根目录需要使用绝对路径" }
        require(binary.isNotBlank()) { "请填写 Codex 命令或绝对路径" }
        require(socket.isBlank() || socket.startsWith('/')) { "自定义 socket 需要使用绝对路径" }
    }
    fun json() = obj("name" to name, "useJump" to useJump, "jumpHost" to jumpHost, "jumpPort" to jumpPort,
        "jumpUser" to jumpUser, "host" to host, "port" to port, "user" to user, "root" to root, "binary" to binary, "socket" to socket, "useDeviceKey" to useDeviceKey, "environmentId" to environmentId, "configVersion" to configVersion)
    companion object {
        fun from(j: JSONObject) = ConnectionProfile(j.string("name", "尚未配对"), j.optBoolean("useJump", true),
            j.string("jumpHost"), j.optInt("jumpPort", 22), j.string("jumpUser"),
            j.string("host"), j.optInt("port", 22), j.string("user"),
            j.string("root"), j.string("binary", "codex"), j.string("socket"), j.optBoolean("useDeviceKey", false), j.string("environmentId"), j.optInt("configVersion", 0))
    }
}
