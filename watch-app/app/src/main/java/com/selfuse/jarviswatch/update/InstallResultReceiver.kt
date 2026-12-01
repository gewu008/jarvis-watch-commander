package com.selfuse.jarviswatch.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast

class InstallResultReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_INSTALL_CONFIRM = "com.selfuse.jarviswatch.ACTION_INSTALL_CONFIRM"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    // Forward to foreground MainActivity first to avoid Android 15 BAL blocks
                    context.sendBroadcast(
                        Intent(ACTION_INSTALL_CONFIRM)
                            .setPackage(context.packageName)
                            .putExtra(Intent.EXTRA_INTENT, confirmIntent)
                    )
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(context, "J.A.R.V.I.S. 更新成功", Toast.LENGTH_LONG).show()
            }
            else -> {
                val hint = message.ifBlank { "状态码 $status" }
                Toast.makeText(context, "更新未完成: $hint", Toast.LENGTH_LONG).show()
            }
        }
    }
}
