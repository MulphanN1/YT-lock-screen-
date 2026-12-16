package com.ytbg.app

import android.app.StatusBarManager
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(R.id.settingsRoot)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setTitle(R.string.settings_title)
            setTitleTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setNavigationIcon(R.drawable.ic_back)
            setNavigationContentDescription(R.string.close)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        }

        supportFragmentManager.addOnBackStackChangedListener {
            val inAdvanced = supportFragmentManager.backStackEntryCount > 0
            toolbar.setTitle(if (inAdvanced) R.string.settings_advanced else R.string.settings_title)
        }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        } else {
            val inAdvanced = supportFragmentManager.backStackEntryCount > 0
            toolbar.setTitle(if (inAdvanced) R.string.settings_advanced else R.string.settings_title)
        }
    }

    fun openAdvancedSettings() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.settingsContainer, AdvancedSettingsFragment())
            .addToBackStack("advanced")
            .commit()
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        private var pendingInstallApk: File? = null
        private var checkingUpdate = false

        private val installPermission =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                val apk = pendingInstallApk
                pendingInstallApk = null
                val host = activity as? AppCompatActivity ?: return@registerForActivityResult
                if (apk != null && apk.exists() &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || host.packageManager.canRequestPackageInstalls())
                ) {
                    AppUpdater.installApk(host, apk, ::requestInstallPermission)
                }
            }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            // Same file as Prefs, so the app reads what is changed here.
            preferenceManager.sharedPreferencesName = Prefs.FILE
            setPreferencesFromResource(R.xml.settings, rootKey)

            findPreference<ListPreference>(Prefs.KEY_APP_LANGUAGE)?.setOnPreferenceChangeListener { _, newValue ->
                val tag = newValue as? String ?: "system"
                val locales = if (tag == "system") {
                    LocaleListCompat.getEmptyLocaleList()
                } else {
                    LocaleListCompat.forLanguageTags(tag)
                }
                AppCompatDelegate.setApplicationLocales(locales)
                true
            }

            findPreference<MultiSelectListPreference>(Prefs.KEY_SPONSOR_CATEGORIES)?.summaryProvider =
                Preference.SummaryProvider<MultiSelectListPreference> { preference ->
                    val names = preference.entryValues.indices
                        .filter { preference.entryValues[it].toString() in preference.values }
                        .map { preference.entries[it] }
                    if (names.isEmpty()) getString(R.string.settings_nothing_selected) else names.joinToString(", ")
                }

            findPreference<Preference>("add_widget")?.setOnPreferenceClickListener {
                addWidget()
                true
            }
            findPreference<Preference>("add_tile")?.setOnPreferenceClickListener {
                addTile()
                true
            }
            findPreference<Preference>("battery_optimization")?.setOnPreferenceClickListener {
                openBatterySettings()
                true
            }
            findPreference<Preference>("crash_log")?.setOnPreferenceClickListener {
                showCrashLog()
                true
            }
            findPreference<Preference>("advanced_settings")?.setOnPreferenceClickListener {
                (activity as? SettingsActivity)?.openAdvancedSettings()
                true
            }
            findPreference<Preference>("version")?.summary =
                getString(R.string.settings_version_build, appVersion(), AppUpdater.CURRENT_BUILD)
            findPreference<Preference>("check_update")?.setOnPreferenceClickListener {
                checkForUpdates()
                true
            }
        }

        override fun onResume() {
            super.onResume()
            updateBatterySummary()
            updateCheckSummary()
        }

        private fun updateCheckSummary() {
            val pref = findPreference<Preference>("check_update") ?: return
            val context = requireContext()
            val latest = Prefs.latestKnownBuild(context)
            pref.summary = when {
                checkingUpdate -> getString(R.string.settings_update_checking)
                latest > AppUpdater.CURRENT_BUILD -> getString(R.string.settings_update_available_summary, latest)
                else -> getString(R.string.settings_check_update_summary)
            }
        }

        private fun checkForUpdates() {
            if (checkingUpdate) return
            checkingUpdate = true
            updateCheckSummary()
            val context = requireContext()
            AppUpdater.checkNow(context) { result ->
                if (!isAdded) return@checkNow
                checkingUpdate = false
                updateCheckSummary()
                when (result) {
                    is AppUpdater.CheckResult.Available -> {
                        val host = activity as? AppCompatActivity ?: return@checkNow
                        AppUpdater.showUpdateDialog(host, result.release, allowSkip = false, ::requestInstallPermission)
                    }
                    AppUpdater.CheckResult.UpToDate -> Toast.makeText(
                        requireContext(),
                        getString(R.string.settings_update_up_to_date, AppUpdater.CURRENT_BUILD),
                        Toast.LENGTH_SHORT,
                    ).show()
                    AppUpdater.CheckResult.Failed -> Toast.makeText(
                        requireContext(),
                        R.string.settings_update_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        private fun requestInstallPermission(apkFile: File) {
            pendingInstallApk = apkFile
            try {
                installPermission.launch(AppUpdater.unknownSourcesIntent(requireContext()))
            } catch (e: ActivityNotFoundException) {
                pendingInstallApk = null
            }
        }

        private fun updateBatterySummary() {
            val pref = findPreference<Preference>("battery_optimization") ?: return
            val power = requireContext().getSystemService(PowerManager::class.java)
            val unrestricted = power?.isIgnoringBatteryOptimizations(requireContext().packageName) == true
            pref.setSummary(
                if (unrestricted) R.string.settings_battery_unrestricted else R.string.settings_battery_restricted,
            )
        }

        private fun openBatterySettings() {
            val context = requireContext()
            val intents = listOf(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            )
            for (intent in intents) {
                try {
                    startActivity(intent)
                    return
                } catch (e: ActivityNotFoundException) {
                    // Try the next fallback.
                }
            }
        }

        private fun appVersion(): String {
            val context = requireContext()
            return context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        }

        private fun addWidget() {
            val context = requireContext()
            val manager = AppWidgetManager.getInstance(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.isRequestPinAppWidgetSupported) {
                manager.requestPinAppWidget(ComponentName(context, PlayerWidget::class.java), null, null)
            } else {
                showHint(R.string.settings_widget, R.string.settings_widget_manual)
            }
        }

        private fun addTile() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestTile()
            } else {
                showHint(R.string.tiles_dialog_title, R.string.tiles_dialog_text)
            }
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        private fun requestTile() {
            val context = requireContext()
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(context, BackgroundTileService::class.java),
                getString(R.string.tile_background),
                Icon.createWithResource(context, R.drawable.ic_power),
                context.mainExecutor,
            ) { result ->
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                    Toast.makeText(context, R.string.settings_tile_already, Toast.LENGTH_SHORT).show()
                }
            }
        }

        private fun showCrashLog() {
            val context = requireContext()
            val report = Diagnostics.report(context)
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.settings_crash_log)
                .setMessage(report ?: getString(R.string.settings_crash_log_empty))
                .setPositiveButton(android.R.string.ok, null)
            if (report != null) {
                dialog.setNeutralButton(R.string.settings_copy) { _, _ ->
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(getString(R.string.settings_crash_log), report))
                }
                dialog.setNegativeButton(R.string.settings_share) { _, _ ->
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, getString(R.string.settings_crash_log))
                        putExtra(Intent.EXTRA_TEXT, report)
                    }
                    try {
                        startActivity(Intent.createChooser(send, getString(R.string.settings_share)))
                    } catch (_: ActivityNotFoundException) {
                    }
                }
            }
            dialog.show()
        }

        private fun showHint(title: Int, message: Int) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    class AdvancedSettingsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.sharedPreferencesName = Prefs.FILE
            setPreferencesFromResource(R.xml.settings_advanced, rootKey)

            findPreference<Preference>("clear_webview_cache")?.setOnPreferenceClickListener {
                Prefs.requestForceCacheReload(requireContext())
                Toast.makeText(requireContext(), R.string.settings_adv_cache_cleared, Toast.LENGTH_SHORT).show()
                true
            }
        }
    }
}
