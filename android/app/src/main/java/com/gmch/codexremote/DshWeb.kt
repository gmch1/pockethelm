package com.gmch.codexremote

import android.content.Intent
import androidx.core.net.toUri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A browser owns its own login. Opening Web must never send or migrate a draft. */
@Composable
internal fun rememberDshWeb(vm: DshViewModel, environment: String): (Boolean) -> Unit {
    val context = LocalContext.current
    var address by remember(vm, environment) { mutableStateOf(vm.webAddress(environment)) }
    var edit by remember(environment) { mutableStateOf<String?>(null) }
    fun open(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(context, "打不开网页，请检查浏览器和地址。", Toast.LENGTH_LONG).show()
        }
    }
    edit?.let { input ->
        val origin = dshWebOrigin(input)
        AlertDialog(onDismissRequest = { edit = null }, title = { Text("DeepSeek 网页版") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("填写这台电脑的 dsh 网页地址。用浏览器登录后，从列表选择原来的会话。")
                OutlinedTextField(value = input, onValueChange = { edit = it }, singleLine = true,
                    label = { Text("网页地址") }, placeholder = { Text("https://example.com") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    isError = input.isNotEmpty() && origin == null)
                Text("请填 http:// 或 https:// 开头的地址，不要粘贴带登录码的链接。", fontSize = 13.sp)
            } },
            confirmButton = { TextButton({
                if (origin != null && vm.saveWebAddress(environment, origin)) {
                    address = origin
                    edit = null
                    open(origin)
                }
            }, enabled = origin != null) { Text("保存并打开") } },
            dismissButton = { TextButton({ edit = null }) { Text("取消") } })
    }
    return { settings -> if (settings || address.isBlank()) edit = address else open(address) }
}
