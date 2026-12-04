package com.appblocker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

/** Turns blocking back on after a reboot or an app update, if it was on before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // prepare() returns null only when the user has already granted VPN permission.
        if (Prefs.isEnabled(context) && VpnService.prepare(context) == null) {
            FirewallVpnService.start(context)
        }
    }
}
