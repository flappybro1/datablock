package com.appblocker

import android.content.Context

/** Stores which apps are blocked on which network, and whether blocking is on. */
object Prefs {
    private const val FILE = "firewall"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_WIFI = "block_wifi"
    private const val KEY_MOBILE = "block_mobile"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context) = sp(ctx).getBoolean(KEY_ENABLED, false)
    fun setEnabled(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean(KEY_ENABLED, on).apply()

    fun wifiBlocked(ctx: Context): Set<String> = HashSet(sp(ctx).getStringSet(KEY_WIFI, emptySet())!!)
    fun mobileBlocked(ctx: Context): Set<String> = HashSet(sp(ctx).getStringSet(KEY_MOBILE, emptySet())!!)

    fun setWifiBlocked(ctx: Context, pkg: String, blocked: Boolean) = update(ctx, KEY_WIFI, pkg, blocked)
    fun setMobileBlocked(ctx: Context, pkg: String, blocked: Boolean) = update(ctx, KEY_MOBILE, pkg, blocked)

    private fun update(ctx: Context, key: String, pkg: String, blocked: Boolean) {
        val set = HashSet(sp(ctx).getStringSet(key, emptySet())!!)
        if (blocked) set.add(pkg) else set.remove(pkg)
        sp(ctx).edit().putStringSet(key, set).apply()
    }
}
