package com.localtransfer.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.localtransfer.LocalTransferApp
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class ClipboardPushActivity : ComponentActivity() {

    private val triggered = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !triggered.compareAndSet(false, true)) {
            return
        }

        val app = application as LocalTransferApp
        lifecycleScope.launch {
            val message = try {
                val sentCount = app.clipboardSyncManager.readAndPushClipboard(this@ClipboardPushActivity)
                when {
                    sentCount > 0 -> "已同步剪贴板到 $sentCount 台设备"
                    app.onlinePeers.value.isEmpty() -> "未发现已配对在线设备"
                    else -> "剪贴板为空或无需重复同步"
                }
            } catch (e: Exception) {
                "剪贴板同步失败: ${e.message ?: "未知错误"}"
            }

            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
