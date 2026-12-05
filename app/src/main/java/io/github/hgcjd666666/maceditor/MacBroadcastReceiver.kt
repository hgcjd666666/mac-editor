package io.github.hgcjd666666.maceditor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class MacBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val mac = intent.getStringExtra(EXTRA_MAC)
        val ssid = intent.getStringExtra(EXTRA_SSID) ?: ""
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (mac != null) editor.putString("deviceMac", mac.uppercase())
        editor.putString("ssid", ssid)
        editor.putInt("macRandomizationSetting", intent.getIntExtra(EXTRA_SETTING, -1))
        // 有响应才更新，UI 靠它判断 hook 是否真的活着
        editor.putLong("lastSeen", System.currentTimeMillis())
        editor.apply()
    }

    companion object {
        const val ACTION_MAC_DETECTED = "${BuildConfig.APPLICATION_ID}.ACTION_MAC_DETECTED"
        const val EXTRA_MAC = "mac"
        const val EXTRA_SSID = "ssid"
        const val EXTRA_SETTING = "setting"
        const val PREFS_NAME = "local_prefs"
    }
}
