package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w1200dp-h752dp-land", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FrontEndSetupRuntimeAutoDownloadTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun toggleRendersInOverviewAndUpdatesPreference() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(SessionPrefs.runtimeAutoDownload(app))
        var enabled by mutableStateOf(SessionPrefs.runtimeAutoDownload(app))
        var runtimeClicks = 0

        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus(), LocalNarrowPane provides false) {
                    FocusGlideHost {
                        SetupPanel(
                            FrontEndState(
                                installed = null, ready = false, available = "ubuntu-r1", busy = false, stage = "", percent = -1,
                                desktopInstalled = false, offlineAccount = null, frameGenLabel = "",
                                romsDir = null, logsEnabled = false, steamGames = emptyList(), emulators = emptyList(), running = null,
                                runtimeAutoDownload = enabled,
                            ),
                            FrontEndActions(
                                onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
                                onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
                                onInstallPackage = {}, onRemovePackage = {},
                                onRuntime = { runtimeClicks++ },
                                onRuntimeAutoDownload = { on ->
                                    SessionPrefs.setRuntimeAutoDownload(app, on)
                                    enabled = on
                                },
                                onFrameGenPick = {}, onProtons = {}, onComponents = {}, onPerformance = {},
                                onRoms = {}, onFiles = {}, onLogs = {},
                                onSetPhantomProcessLimit = { _, _ -> },
                            ),
                            onOpenDeveloperOptions = {},
                            onRequestWirelessAdb = {},
                            onPairWirelessDebugging = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText(text(R.string.setup_runtime_auto_download)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.setup_runtime_auto_download_hint)).performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag("setting-runtime-auto-download").performScrollTo().performClick()
        assertFalse(enabled)
        assertFalse(SessionPrefs.runtimeAutoDownload(app))

        compose.onNodeWithText(text(R.string.setup_install)).performScrollTo().performClick()
        assertEquals(1, runtimeClicks)

        compose.onNodeWithTag("setting-runtime-auto-download").performScrollTo().performClick()
        assertTrue(enabled)
        assertTrue(SessionPrefs.runtimeAutoDownload(app))
    }

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)
}
