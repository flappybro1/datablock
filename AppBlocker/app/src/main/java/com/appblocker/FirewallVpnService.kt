package com.appblocker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * A local "VPN" that never connects anywhere. Only the apps you block are routed into it
 * (via addAllowedApplication), and every packet they send is answered with a reject or
 * dropped. All other apps are not in the VPN at all and use the network normally.
 *
 * The block list follows the active network: Wi-Fi rules on Wi-Fi/Ethernet,
 * mobile rules on cellular. Switching networks rebuilds the tunnel automatically.
 */
class FirewallVpnService : VpnService() {

    enum class NetType { WIFI, MOBILE, NONE }

    companion object {
        private const val TAG = "AppBlocker"
        private const val ACTION_START = "com.appblocker.START"
        private const val ACTION_STOP = "com.appblocker.STOP"
        private const val ACTION_RELOAD = "com.appblocker.RELOAD"
        private const val CHANNEL = "firewall"
        private const val NOTIFY_ID = 1

        @Volatile var isRunning = false
            private set
        @Volatile var status: String = ""
            private set

        fun start(ctx: Context) = send(ctx, ACTION_START)
        fun reload(ctx: Context) { if (isRunning) send(ctx, ACTION_RELOAD) }
        fun stop(ctx: Context) {
            if (isRunning) send(ctx, ACTION_STOP, foreground = false)
        }

        private fun send(ctx: Context, action: String, foreground: Boolean = true) {
            val i = Intent(ctx, FirewallVpnService::class.java).setAction(action)
            if (foreground && Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
            else ctx.startService(i)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var cm: ConnectivityManager
    private var callback: ConnectivityManager.NetworkCallback? = null

    private var tun: ParcelFileDescriptor? = null
    private var worker: TunWorker? = null
    private var currentType: NetType? = null
    private var currentApps: Set<String> = emptySet()

    override fun onCreate() {
        super.onCreate()
        cm = getSystemService(ConnectivityManager::class.java)!!
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means the system restarted us (START_STICKY) or always-on VPN started us.
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            else -> {
                goForeground("Starting…")
                isRunning = true
                registerNetworkCallback()
                rebuild(force = intent?.action == ACTION_RELOAD)
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        // User turned us off from system settings or another VPN took over.
        Prefs.setEnabled(this, false)
        shutdown()
    }

    override fun onDestroy() {
        closeTunnel()
        unregisterNetworkCallback()
        isRunning = false
        super.onDestroy()
    }

    private fun shutdown() {
        closeTunnel()
        unregisterNetworkCallback()
        isRunning = false
        status = ""
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    // ------------------------------------------------------------------ network tracking

    private fun activeType(): NetType {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return NetType.NONE) ?: return NetType.NONE
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetType.MOBILE
            else -> NetType.NONE
        }
    }

    private fun registerNetworkCallback() {
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
            private fun changed() { handler.post { rebuild(force = false) } }
        }
        // Our own app is never inside our VPN, so the default network seen here is the real one.
        cm.registerDefaultNetworkCallback(cb)
        callback = cb
    }

    private fun unregisterNetworkCallback() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
    }

    // ------------------------------------------------------------------ tunnel

    private fun rebuild(force: Boolean) {
        val type = activeType()
        val wanted = when (type) {
            NetType.WIFI -> Prefs.wifiBlocked(this)
            NetType.MOBILE -> Prefs.mobileBlocked(this)
            NetType.NONE -> Prefs.wifiBlocked(this) + Prefs.mobileBlocked(this)
        }.filter { it != packageName && isInstalled(it) }.toSet()

        if (!force && type == currentType && wanted == currentApps && (wanted.isEmpty() == (tun == null))) return
        currentType = type
        currentApps = wanted

        val netName = when (type) { NetType.WIFI -> "Wi-Fi"; NetType.MOBILE -> "mobile data"; NetType.NONE -> "no network" }

        if (wanted.isEmpty()) {
            // IMPORTANT: a VPN with no allowed apps would capture EVERY app, so close it instead.
            closeTunnel()
            updateStatus("On $netName: no apps blocked")
            return
        }

        val newTun = try {
            Builder().apply {
                setSession(getString(R.string.app_name))
                addAddress("10.111.222.1", 32)
                addRoute("0.0.0.0", 0)
                addAddress("fd00:6162:6c6b::1", 128)
                addRoute("::", 0)
                // DNS goes into the tunnel too, where it is refused immediately.
                addDnsServer("10.111.222.2")
                setMtu(1500)
                for (pkg in wanted) {
                    try { addAllowedApplication(pkg) } catch (e: PackageManager.NameNotFoundException) { }
                }
                setConfigureIntent(
                    PendingIntent.getActivity(
                        this@FirewallVpnService, 0,
                        Intent(this@FirewallVpnService, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e)
            null
        }

        if (newTun == null) {
            // Permission was revoked (establish returns null) – stop entirely.
            updateStatus("VPN permission missing – open the app")
            Prefs.setEnabled(this, false)
            shutdown()
            return
        }

        // Swap tunnels: the new one is live before the old one goes away, so nothing leaks.
        val oldWorker = worker
        val oldTun = tun
        tun = newTun
        worker = TunWorker(newTun).also { it.start() }
        oldWorker?.halt()
        runCatching { oldTun?.close() }

        updateStatus("On $netName: ${wanted.size} app${if (wanted.size == 1) "" else "s"} blocked")
    }

    private fun closeTunnel() {
        worker?.halt()
        worker = null
        runCatching { tun?.close() }
        tun = null
    }

    private fun isInstalled(pkg: String) = try {
        packageManager.getApplicationInfo(pkg, 0); true
    } catch (e: PackageManager.NameNotFoundException) { false }

    /** Reads everything blocked apps send and answers with a reject (or drops it). */
    private class TunWorker(pfd: ParcelFileDescriptor) : Thread("tun-worker") {
        private val fd = pfd.fileDescriptor
        @Volatile private var stopped = false

        fun halt() { stopped = true; interrupt() }

        override fun run() {
            val input = FileInputStream(fd)
            val output = FileOutputStream(fd)
            val buf = ByteArray(32767)
            val pfd = StructPollfd().apply { this.fd = this@TunWorker.fd; events = OsConstants.POLLIN.toShort() }
            while (!stopped) {
                try {
                    if (Os.poll(arrayOf(pfd), 1000) <= 0) continue
                    val n = input.read(buf)
                    if (n <= 0) continue
                    PacketRejector.reject(buf, n)?.let { output.write(it) }
                } catch (e: Exception) {
                    if (stopped) break
                    // fd closed underneath us or a transient error; stop if the fd is gone.
                    if (!fd.valid()) break
                }
            }
        }
    }

    // ------------------------------------------------------------------ notification

    private fun updateStatus(text: String) {
        status = text
        getSystemService(NotificationManager::class.java)!!.notify(NOTIFY_ID, buildNotification(text))
        sendBroadcast(Intent(MainActivity.ACTION_STATUS).setPackage(packageName))
    }

    private fun goForeground(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFY_ID, n)
        }
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)!!
        val b = if (Build.VERSION.SDK_INT >= 26) {
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Blocking status", NotificationManager.IMPORTANCE_LOW)
                )
            }
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return b.setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("App Blocker is on")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
