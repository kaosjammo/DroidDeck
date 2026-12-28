package com.droiddeck.launcher.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.annotation.VisibleForTesting
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.session.OfflineMode
import com.droiddeck.launcher.session.SessionPrefs

internal enum class RuntimeCatalogOutcome {
    MANUAL_INSTALL,
    OPEN_MANAGE,
    AUTO_UPDATE,
    REFRESHED,
    MANUAL_FAILED,
    AUTO_FAILED,
}

internal class RuntimeCatalogController {
    private var checking = false
    private var pendingManualInstall = false
    private var pendingManage = false

    @Synchronized fun request(manualInstall: Boolean = false, manage: Boolean = false): Boolean {
        if (manualInstall) pendingManualInstall = true
        if (manage) pendingManage = true
        if (checking) return false
        checking = true
        return true
    }

    @Synchronized fun onResult(installed: String?, releaseVersion: String?): RuntimeCatalogOutcome {
        checking = false
        val manual = pendingManualInstall
        val manage = pendingManage
        pendingManualInstall = false
        pendingManage = false
        if (releaseVersion == null) {
            return if (manual || manage) RuntimeCatalogOutcome.MANUAL_FAILED else RuntimeCatalogOutcome.AUTO_FAILED
        }
        if (manual && installed == null) return RuntimeCatalogOutcome.MANUAL_INSTALL
        if (manage) {
            return if (installed != null && releaseVersion == installed) RuntimeCatalogOutcome.OPEN_MANAGE
            else RuntimeCatalogOutcome.REFRESHED
        }
        return RuntimeCatalogOutcome.AUTO_UPDATE
    }
}

object RuntimeAutoUpdate {
    private const val PREFS = "runtime-auto-update"
    const val MAX_ATTEMPTS = 3
    const val RETRY_MS = 10 * 60_000L

    const val DOWNLOAD_RETRY_MS = 15_000L

    private const val SEEDED = "seeded"

    @VisibleForTesting internal var wifiOrEthernet: (Context) -> Boolean = ::hasNonCellularTransport

    fun hasNonCellularTransport(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    fun canAutoDownload(
        installed: String?,
        autoDownloadEnabled: Boolean,
        offline: Boolean,
        online: Boolean,
        heldBack: Boolean,
        nonCellular: Boolean,
        canDraw: Boolean,
    ): Boolean =
        autoDownloadEnabled && !offline && online && !heldBack && nonCellular && (installed != null || canDraw)

    fun canAutoDownload(context: Context, installed: String?): Boolean = canAutoDownload(
        installed = installed,
        autoDownloadEnabled = SessionPrefs.runtimeAutoDownload(context),
        offline = OfflineMode.enabled(context),
        online = AutoComponents.online(context),
        heldBack = AutoComponents.firstRunHeldBack(context),
        nonCellular = wifiOrEthernet(context),
        canDraw = DeviceSupport.canDraw(context),
    )

    fun canAutoStartSession(runtimeInstalled: Boolean, canAutoDownloadRuntime: Boolean): Boolean =
        runtimeInstalled || canAutoDownloadRuntime

    fun canAutoStartSession(context: Context): Boolean = canAutoStartSession(
        runtimeInstalled = LinuxRuntime.isInstalled(context) && LinuxRuntimeInstaller.installedVersion(context) != null,
        canAutoDownloadRuntime = canAutoDownload(context, installed = null),
    )

    fun due(installed: String?, release: String?, attempts: Int, lastAt: Long = 0L, now: Long = lastAt + RETRY_MS, first: Boolean = false): Boolean =
        (installed != null || first) && !release.isNullOrEmpty() && release != installed && attempts < MAX_ATTEMPTS &&
            (attempts == 0 || now - lastAt !in 0 until RETRY_MS)

    fun key(appVersion: Int, release: String) = "$appVersion:$release"

    fun claim(context: Context, installed: String?, release: String?, now: Long = System.currentTimeMillis(),
              downloadGapMs: Long = DOWNLOAD_RETRY_MS): Boolean {
        if (release.isNullOrEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = key(BuildConfig.VERSION_CODE, release)
        synchronized(this) {
            val attempts = prefs.getInt(key, 0)
            val first = installed == null && !prefs.getBoolean(SEEDED, false)
            val lastAt = prefs.getLong("$key@at", 0L)
            if (prefs.getBoolean("$key@downloading", false) && now - lastAt !in 0 until downloadGapMs &&
                due(installed, release, 0, first = first)) {
                prefs.edit().putLong("$key@at", now).apply()
                return true
            }
            if (!due(installed, release, attempts, lastAt, now, first)) return false
            val edit = prefs.edit()
            prefs.all.keys.filterNot { it.startsWith("${BuildConfig.VERSION_CODE}:") || it == SEEDED }.forEach { edit.remove(it) }
            edit.putInt(key, attempts + 1).putLong("$key@at", now).apply()
            return true
        }
    }

    /** Marks the download part of an install: one that is cut off, by the network or by Android, resumes without using a try. */
    @JvmStatic
    fun downloading(context: Context, release: String, active: Boolean) {
        val key = key(BuildConfig.VERSION_CODE, release)
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        synchronized(this) {
            if (active) edit.putBoolean("$key@downloading", true).putLong("$key@at", System.currentTimeMillis()) else edit.remove("$key@downloading")
            edit.commit()
        }
    }

    /** False once a runtime was installed (so one the user removed stays away) or when automatic downloads are off. */
    fun installsItself(context: Context): Boolean =
        SessionPrefs.runtimeAutoDownload(context) &&
            !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SEEDED, false)

    fun seed(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(SEEDED, false)) prefs.edit().putBoolean(SEEDED, true).apply()
    }
}
