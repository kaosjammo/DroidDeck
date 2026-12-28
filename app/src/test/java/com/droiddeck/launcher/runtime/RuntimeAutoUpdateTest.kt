package com.droiddeck.launcher.runtime

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.session.OfflineMode
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class)
class RuntimeAutoUpdateTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val defaultOnline = AutoComponents.online
    private val defaultHeldBack = AutoComponents.firstRunHeldBack
    private val defaultWifiOrEthernet = RuntimeAutoUpdate.wifiOrEthernet

    @Before fun resetHooks() {
        AutoComponents.online = { true }
        AutoComponents.firstRunHeldBack = { false }
        RuntimeAutoUpdate.wifiOrEthernet = { true }
    }

    @After fun restoreHooks() {
        AutoComponents.online = defaultOnline
        AutoComponents.firstRunHeldBack = defaultHeldBack
        RuntimeAutoUpdate.wifiOrEthernet = defaultWifiOrEthernet
    }

    @Test fun anInstalledRuntimeBehindTheCatalogUpdatesByItself() {
        assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2"))
    }

    @Test fun aFirstLaunchInstallsTheRuntimeByItself() {
        assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2"))
    }

    @Test fun aRuntimeTheUserRemovedIsNotPutBack() {
        RuntimeAutoUpdate.seed(context)
        assertFalse(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2"))
        assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2"))
    }

    @Test fun aFailingFirstInstallStopsTryingAfterAFewLaunches() {
        repeat(RuntimeAutoUpdate.MAX_ATTEMPTS) { assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", it * RuntimeAutoUpdate.RETRY_MS)) }
        assertFalse(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", 10 * RuntimeAutoUpdate.RETRY_MS))
    }

    @Test fun theSameOrNoReleaseIsLeftAlone() {
        assertFalse(RuntimeAutoUpdate.claim(context, null, null))
        assertFalse(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc2", "ubuntu-r1-rc2"))
        assertFalse(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", null))
        assertFalse(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", ""))
    }

    @Test fun aFailingUpdateStopsTryingAfterAFewLaunches() {
        repeat(RuntimeAutoUpdate.MAX_ATTEMPTS) { assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", it * RuntimeAutoUpdate.RETRY_MS)) }
        assertFalse(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", 10 * RuntimeAutoUpdate.RETRY_MS))
    }

    @Test fun aRetryWaitsBeforeUsingTheNextTry() {
        assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", 1_000L))
        assertFalse(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", 2_000L))
        assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", 1_000L + RuntimeAutoUpdate.RETRY_MS))
    }

    @Test fun aNewerCatalogReleaseStartsAgain() {
        repeat(RuntimeAutoUpdate.MAX_ATTEMPTS) { RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", it * RuntimeAutoUpdate.RETRY_MS) }
        assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc3", 5 * RuntimeAutoUpdate.RETRY_MS))
    }

    @Test fun goingBackToAnEarlierReleaseKeepsItsCount() {
        repeat(RuntimeAutoUpdate.MAX_ATTEMPTS) { RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", it * RuntimeAutoUpdate.RETRY_MS) }
        assertTrue(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc3", 5 * RuntimeAutoUpdate.RETRY_MS))
        assertFalse(RuntimeAutoUpdate.claim(context, "ubuntu-r1-rc1", "ubuntu-r1-rc2", 10 * RuntimeAutoUpdate.RETRY_MS))
    }

    @Test fun aCutOffDownloadResumesWithoutUsingATry() {
        assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2"))
        repeat(10) {
            RuntimeAutoUpdate.downloading(context, "ubuntu-r1-rc2", true)
            assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", System.currentTimeMillis() + RuntimeAutoUpdate.DOWNLOAD_RETRY_MS))
        }
    }

    @Test fun aCutOffDownloadIsNotStartedAgainAtOnceUnlessAsked() {
        assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2"))
        RuntimeAutoUpdate.downloading(context, "ubuntu-r1-rc2", true)
        assertFalse(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2"))
        assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", downloadGapMs = 0L))
    }

    @Test fun anInstallThatFailsAfterItsDownloadKeepsTheLimit() {
        repeat(RuntimeAutoUpdate.MAX_ATTEMPTS) {
            assertTrue(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", it * RuntimeAutoUpdate.RETRY_MS))
            RuntimeAutoUpdate.downloading(context, "ubuntu-r1-rc2", false)
        }
        assertFalse(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", 10 * RuntimeAutoUpdate.RETRY_MS, downloadGapMs = 0L))
    }

    @Test fun aRemovedRuntimeStaysAwayEvenWithAPartialDownload() {
        RuntimeAutoUpdate.downloading(context, "ubuntu-r1-rc2", true)
        RuntimeAutoUpdate.seed(context)
        assertFalse(RuntimeAutoUpdate.claim(context, null, "ubuntu-r1-rc2", downloadGapMs = 0L))
    }

    @Test fun preferenceDefaultsToTrueAndPersists() {
        assertTrue(SessionPrefs.runtimeAutoDownload(context))
        SessionPrefs.setRuntimeAutoDownload(context, false)
        assertFalse(SessionPrefs.runtimeAutoDownload(context))
        SessionPrefs.setRuntimeAutoDownload(context, true)
        assertTrue(SessionPrefs.runtimeAutoDownload(context))
    }

    @Test fun autoDownloadDisabledBlocksFreshInstallAndUpdates() {
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = false, offline = false, online = true, heldBack = false, nonCellular = true, canDraw = true,
        ))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = false, offline = false, online = true, heldBack = false, nonCellular = true, canDraw = true,
        ))

        SessionPrefs.setVkBridge(context, true)
        SessionPrefs.setRuntimeAutoDownload(context, false)
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))
        assertFalse(RuntimeAutoUpdate.installsItself(context))
    }

    @Test fun meteredOrPowerSaveBlocksFreshInstallAndUpdates() {
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = true, offline = false, online = true, heldBack = true, nonCellular = true, canDraw = true,
        ))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = true, offline = false, online = true, heldBack = true, nonCellular = true, canDraw = true,
        ))

        SessionPrefs.setVkBridge(context, true)
        AutoComponents.firstRunHeldBack = { true }
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))
    }

    @Test fun unmeteredCellularBlocksFreshInstallAndUpdatesWhileWifiAndEthernetAllow() {
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = true, offline = false, online = true, heldBack = false, nonCellular = false, canDraw = true,
        ))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = true, offline = false, online = true, heldBack = false, nonCellular = false, canDraw = true,
        ))

        RuntimeAutoUpdate.wifiOrEthernet = RuntimeAutoUpdate::hasNonCellularTransport
        SessionPrefs.setVkBridge(context, true)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork!!

        fun setTransport(vararg transports: Int, unmetered: Boolean = true) {
            val caps = ShadowNetworkCapabilities.newInstance()
            val shadow = shadowOf(caps)
            transports.forEach { shadow.addTransportType(it) }
            shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (unmetered) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            shadowOf(cm).setNetworkCapabilities(network, caps)
        }

        // Unmetered 5G cellular must still be blocked even when isActiveNetworkMetered is false.
        setTransport(NetworkCapabilities.TRANSPORT_CELLULAR, unmetered = true)
        assertFalse(RuntimeAutoUpdate.hasNonCellularTransport(context))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))

        setTransport(NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_VPN, unmetered = true)
        assertFalse(RuntimeAutoUpdate.hasNonCellularTransport(context))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))

        setTransport(NetworkCapabilities.TRANSPORT_WIFI, unmetered = true)
        assertTrue(RuntimeAutoUpdate.hasNonCellularTransport(context))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))

        setTransport(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_VPN, unmetered = true)
        assertTrue(RuntimeAutoUpdate.hasNonCellularTransport(context))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = null))

        setTransport(NetworkCapabilities.TRANSPORT_ETHERNET, unmetered = true)
        assertTrue(RuntimeAutoUpdate.hasNonCellularTransport(context))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))

        val unvalidated = ShadowNetworkCapabilities.newInstance()
        shadowOf(unvalidated).apply {
            addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
        shadowOf(cm).setNetworkCapabilities(network, unvalidated)
        AutoComponents.online = AutoComponents::isOnline
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
    }

    @Test fun offlineModeAndNoNetworkBlockFreshInstallAndUpdates() {
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = true, offline = true, online = true, heldBack = false, nonCellular = true, canDraw = true,
        ))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = true, offline = true, online = true, heldBack = false, nonCellular = true, canDraw = true,
        ))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = true, offline = false, online = false, heldBack = false, nonCellular = true, canDraw = true,
        ))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = true, offline = false, online = false, heldBack = false, nonCellular = true, canDraw = true,
        ))

        SessionPrefs.setVkBridge(context, true)
        OfflineMode.setMode(context, OfflineMode.Mode.ON)
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))

        OfflineMode.setMode(context, OfflineMode.Mode.AUTO)
        AutoComponents.online = { false }
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertFalse(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))
    }

    @Test fun canDrawOnlyGatesFreshInstall() {
        assertFalse(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = true, offline = false, online = true, heldBack = false, nonCellular = true, canDraw = false,
        ))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = true, offline = false, online = true, heldBack = false, nonCellular = true, canDraw = false,
        ))
    }

    @Test fun enabledOnlineUnmeteredAllowsFreshInstallAndUpdates() {
        assertTrue(RuntimeAutoUpdate.canAutoDownload(
            installed = null, autoDownloadEnabled = true, offline = false, online = true, heldBack = false, nonCellular = true, canDraw = true,
        ))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(
            installed = "ubuntu-r1-rc1", autoDownloadEnabled = true, offline = false, online = true, heldBack = false, nonCellular = true, canDraw = true,
        ))

        SessionPrefs.setVkBridge(context, true)
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = null))
        assertTrue(RuntimeAutoUpdate.canAutoDownload(context, installed = "ubuntu-r1-rc1"))
        assertTrue(RuntimeAutoUpdate.installsItself(context))
    }

    @Test fun autoStartupSessionIsBlockedWhenRuntimeMissingAndAutoDownloadDisallowed() {
        assertFalse(RuntimeAutoUpdate.canAutoStartSession(runtimeInstalled = false, canAutoDownloadRuntime = false))
        assertTrue(RuntimeAutoUpdate.canAutoStartSession(runtimeInstalled = false, canAutoDownloadRuntime = true))
        assertTrue(RuntimeAutoUpdate.canAutoStartSession(runtimeInstalled = true, canAutoDownloadRuntime = false))

        SessionPrefs.setVkBridge(context, true)
        SessionPrefs.setRuntimeAutoDownload(context, false)
        assertFalse(RuntimeAutoUpdate.canAutoStartSession(context))

        SessionPrefs.setRuntimeAutoDownload(context, true)
        RuntimeAutoUpdate.wifiOrEthernet = { false }
        assertFalse(RuntimeAutoUpdate.canAutoStartSession(context))

        RuntimeAutoUpdate.wifiOrEthernet = { true }
        assertTrue(RuntimeAutoUpdate.canAutoStartSession(context))
    }

    @Test fun catalogControllerSeparatesManageFromManualInstallAndCoalescesRequests() {
        val controller = RuntimeCatalogController()

        assertTrue(controller.request(manage = true))
        assertEquals(RuntimeCatalogOutcome.REFRESHED, controller.onResult(installed = "ubuntu-r1", releaseVersion = "ubuntu-r2"))

        assertTrue(controller.request(manage = true))
        assertEquals(RuntimeCatalogOutcome.REFRESHED, controller.onResult(installed = null, releaseVersion = "ubuntu-r2"))

        assertTrue(controller.request(manage = true))
        assertEquals(RuntimeCatalogOutcome.OPEN_MANAGE, controller.onResult(installed = "ubuntu-r1", releaseVersion = "ubuntu-r1"))

        assertTrue(controller.request())
        assertFalse(controller.request(manualInstall = true))
        assertEquals(RuntimeCatalogOutcome.MANUAL_INSTALL, controller.onResult(installed = null, releaseVersion = "ubuntu-r2"))

        assertTrue(controller.request(manualInstall = true))
        assertEquals(RuntimeCatalogOutcome.MANUAL_FAILED, controller.onResult(installed = null, releaseVersion = null))
        assertTrue(controller.request())
        assertEquals(RuntimeCatalogOutcome.AUTO_UPDATE, controller.onResult(installed = null, releaseVersion = "ubuntu-r2"))
    }
}
