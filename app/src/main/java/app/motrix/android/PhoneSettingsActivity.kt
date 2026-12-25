package app.motrix.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.preference.Preference
import android.preference.PreferenceFragment
import android.provider.Settings
import android.view.MenuItem
import android.widget.Toast

/** Settings that only exist on a phone. */
class PhoneSettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) {
            @Suppress("DEPRECATION")
            fragmentManager.beginTransaction().replace(android.R.id.content, PhoneSettings()).commit()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) finish()
        return true
    }
}

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class PhoneSettings : PreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var prefs: Prefs
    private var installing = false

    private fun preference(key: String): Preference = findPreference(key)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(activity)
        addPreferencesFromResource(R.xml.phone_settings)
        preference("battery").setOnPreferenceClickListener { askForBattery() }
        preference("password").setOnPreferenceClickListener { copyPassword() }
        preference("ytdlp").setOnPreferenceClickListener { installYtDlp() }
        preference("log").setOnPreferenceClickListener { shareLog() }
        preference("version").summary = "${BuildConfig.VERSION_NAME} (Motrix ${activity.assets.open("runtime.id").bufferedReader().readText().substringBefore('-')})"
    }

    override fun onResume() {
        super.onResume()
        prefs.store.registerOnSharedPreferenceChangeListener(this)
        refresh()
    }

    override fun onPause() {
        prefs.store.unregisterOnSharedPreferenceChangeListener(this)
        super.onPause()
    }

    private fun refresh() {
        val exempt = activity.system<PowerManager>().isIgnoringBatteryOptimizations(activity.packageName)
        preference("battery").setSummary(if (exempt) R.string.battery_ok else R.string.battery_summary)
        val address = Lan.address(activity)
        val ready = MotrixService.state as? MotrixService.State.Ready
        preference(Prefs.LAN_ACCESS).summary = when {
            !prefs.lanAccess -> getString(R.string.lan_summary)
            address == null || ready == null -> getString(R.string.lan_no_network)
            else -> getString(R.string.lan_address, ready.api.origin.replace("127.0.0.1", address))
        }
        preference("password").apply {
            isEnabled = prefs.lanAccess
            summary = if (prefs.lanAccess) prefs.token else getString(R.string.password_summary)
        }
        preference(Prefs.PORT_MAPPING).setSummary(if (MotrixService.portsOpen && prefs.portMapping) R.string.ports_open else R.string.ports_summary)
        if (!installing) preference("ytdlp").setSummary(if (YtDlp(Runtime(activity)).installed) R.string.ytdlp_installed else R.string.ytdlp_summary)
    }

    override fun onSharedPreferenceChanged(store: SharedPreferences?, key: String?) {
        when (key) {
            Prefs.LAN_ACCESS -> MotrixService.send(activity, MotrixService.ACTION_RESTART)
            Prefs.PORT_MAPPING -> MotrixService.send(activity, MotrixService.ACTION_PORTS)
        }
        refresh()
    }

    @SuppressLint("BatteryLife")
    private fun askForBattery(): Boolean {
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
        runCatching { startActivity(request) }
            .recoverCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        return true
    }

    private fun copyPassword(): Boolean {
        activity.system<ClipboardManager>().setPrimaryClip(ClipData.newPlainText("Motrix", prefs.token))
        toast(getString(R.string.copied))
        return true
    }

    private fun installYtDlp(): Boolean {
        if (installing) return true
        installing = true
        val item = preference("ytdlp")
        val owner = activity
        item.summary = getString(R.string.ytdlp_installing, 0)
        Thread {
            val result = runCatching {
                val tool = YtDlp(Runtime(owner.applicationContext))
                var shown = 0
                tool.install { percent ->
                    if (percent != shown) {
                        shown = percent
                        owner.runOnUiThread { item.summary = owner.getString(R.string.ytdlp_installing, percent) }
                    }
                }
                (MotrixService.state as? MotrixService.State.Ready)?.let { tool.enable(it.api) }
            }
            owner.runOnUiThread {
                installing = false
                val error = result.exceptionOrNull()
                item.summary = if (error == null) owner.getString(R.string.ytdlp_installed) else owner.getString(R.string.ytdlp_failed, error.message)
            }
        }.start()
        return true
    }

    private fun shareLog(): Boolean {
        val text = runCatching { Runtime(activity).log.readText().takeLast(100_000) }.getOrDefault("")
        // The log must not carry the password to another app.
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.replace(prefs.token, "***"))
        startActivity(Intent.createChooser(send, getString(R.string.log_title)))
        return true
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
