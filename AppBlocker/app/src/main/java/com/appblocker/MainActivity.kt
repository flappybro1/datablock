package com.appblocker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        const val ACTION_STATUS = "com.appblocker.STATUS"
        private const val REQ_VPN = 1
    }

    private data class AppEntry(val pkg: String, val label: String, val system: Boolean, val info: ApplicationInfo)

    private lateinit var masterSwitch: Switch
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var search: EditText
    private lateinit var showSystem: CheckBox
    private lateinit var list: ListView

    private var allApps: List<AppEntry> = emptyList()
    private var shown: List<AppEntry> = emptyList()
    private var wifi = HashSet<String>()
    private var mobile = HashSet<String>()
    private val iconCache = HashMap<String, Drawable>()
    private val adapter = AppAdapter()
    private var suppressSwitch = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        masterSwitch = findViewById<Switch>(R.id.masterSwitch)!!
        statusTitle = findViewById<TextView>(R.id.statusTitle)!!
        statusDetail = findViewById<TextView>(R.id.statusDetail)!!
        search = findViewById<EditText>(R.id.search)!!
        showSystem = findViewById<CheckBox>(R.id.showSystem)!!
        list = findViewById<ListView>(R.id.appList)!!
        list.adapter = adapter

        wifi = HashSet(Prefs.wifiBlocked(this))
        mobile = HashSet(Prefs.mobileBlocked(this))

        masterSwitch.setOnCheckedChangeListener { _, on ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (on) requestStart() else turnOff()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = applyFilter()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        showSystem.setOnCheckedChangeListener { _, _ -> applyFilter() }

        // Tapping a row toggles both Wi-Fi and mobile together.
        list.setOnItemClickListener { _, _, pos, _ ->
            val pkg = shown[pos].pkg
            val block = !(pkg in wifi && pkg in mobile)
            setBlocked(pkg, wifi = block, mobile = block)
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)

        loadApps()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(statusReceiver, filter)
        refreshStatus()
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(statusReceiver)
    }

    // ------------------------------------------------------------------ menu

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Always-on VPN settings")
        menu.add(0, 2, 0, "How it works")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> runCatching { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
            2 -> AlertDialog.Builder(this)
                .setTitle("How it works")
                .setMessage(
                    "App Blocker creates a local VPN on your phone. Nothing is sent to any server.\n\n" +
                        "Only the apps you tick are put inside it, and all their internet traffic is " +
                        "refused, so they behave as if the phone is offline (no ads, no downloads). " +
                        "Every other app uses Wi-Fi and mobile data normally.\n\n" +
                        "Wi-Fi rules apply on Wi-Fi, mobile rules on mobile data. Tap a row to toggle both.\n\n" +
                        "Tip: turn on Always-on VPN for App Blocker so it stays active after reboots. " +
                        "Android allows only one VPN at a time."
                )
                .setPositiveButton("OK", null)
                .show()
        }
        return true
    }

    // ------------------------------------------------------------------ on / off

    private fun requestStart() {
        val consent = VpnService.prepare(this)
        if (consent != null) startActivityForResult(consent, REQ_VPN)
        else onActivityResult(REQ_VPN, RESULT_OK, null)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VPN) return
        if (resultCode == RESULT_OK) {
            Prefs.setEnabled(this, true)
            FirewallVpnService.start(this)
        } else {
            Prefs.setEnabled(this, false)
        }
        list.postDelayed({ refreshStatus() }, 300)
        refreshStatus()
    }

    private fun turnOff() {
        Prefs.setEnabled(this, false)
        FirewallVpnService.stop(this)
        list.postDelayed({ refreshStatus() }, 300)
    }

    private fun refreshStatus() {
        val on = Prefs.isEnabled(this)
        suppressSwitch = true
        masterSwitch.isChecked = on
        suppressSwitch = false
        statusTitle.text = if (on) "Blocking is on" else "Blocking is off"
        statusDetail.text = when {
            on && FirewallVpnService.status.isNotEmpty() -> FirewallVpnService.status
            on -> "Starting…"
            else -> "${wifi.size} on Wi-Fi, ${mobile.size} on mobile selected. Turn on to block."
        }
    }

    // ------------------------------------------------------------------ app list

    private fun setBlocked(pkg: String, wifi: Boolean? = null, mobile: Boolean? = null) {
        wifi?.let {
            if (it) this.wifi.add(pkg) else this.wifi.remove(pkg)
            Prefs.setWifiBlocked(this, pkg, it)
        }
        mobile?.let {
            if (it) this.mobile.add(pkg) else this.mobile.remove(pkg)
            Prefs.setMobileBlocked(this, pkg, it)
        }
        adapter.notifyDataSetChanged()
        FirewallVpnService.reload(this)
        refreshStatus()
    }

    private fun loadApps() {
        statusDetail.text = "Loading apps…"
        Executors.newSingleThreadExecutor().execute {
            val pm = packageManager
            val apps = pm.getInstalledApplications(0)
                .filter { it.packageName != packageName }
                // Only apps that can use the internet at all.
                .filter { pm.checkPermission(Manifest.permission.INTERNET, it.packageName) == PackageManager.PERMISSION_GRANTED }
                .map {
                    val sys = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 &&
                        pm.getLaunchIntentForPackage(it.packageName) == null
                    AppEntry(it.packageName, pm.getApplicationLabel(it).toString(), sys, it)
                }
                .sortedBy { it.label.lowercase() }
            runOnUiThread {
                allApps = apps
                applyFilter()
                refreshStatus()
            }
        }
    }

    private fun applyFilter() {
        val q = search.text.toString().trim().lowercase()
        val sys = showSystem.isChecked
        shown = allApps
            .filter { sys || !it.system || it.pkg in wifi || it.pkg in mobile }
            .filter { q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.contains(q) }
            // Blocked apps first.
            .sortedByDescending { it.pkg in wifi || it.pkg in mobile }
        adapter.notifyDataSetChanged()
    }

    private inner class AppAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_app, parent, false)
            val app = shown[position]
            v.findViewById<TextView>(R.id.name)!!.text = app.label
            v.findViewById<TextView>(R.id.pkg)!!.text = app.pkg
            v.findViewById<ImageView>(R.id.icon)!!.setImageDrawable(
                iconCache.getOrPut(app.pkg) { app.info.loadIcon(packageManager) }
            )
            v.findViewById<CheckBox>(R.id.blockWifi)!!.apply {
                setOnCheckedChangeListener(null)
                isChecked = app.pkg in wifi
                setOnCheckedChangeListener { _, c -> setBlocked(app.pkg, wifi = c) }
            }
            v.findViewById<CheckBox>(R.id.blockMobile)!!.apply {
                setOnCheckedChangeListener(null)
                isChecked = app.pkg in mobile
                setOnCheckedChangeListener { _, c -> setBlocked(app.pkg, mobile = c) }
            }
            return v
        }
    }
}
