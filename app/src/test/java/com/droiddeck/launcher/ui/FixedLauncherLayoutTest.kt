package com.droiddeck.launcher.ui

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.FullscreenMode
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h460dp-land-mdpi")
class FixedLauncherLayoutTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private lateinit var view: View
    private val fixed = mutableStateOf(false)
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun launcherSwitchIsSearchableOffByDefaultAndSavesChanges() {
        val entry = SettingsIndex.search(context, "system bars").single { it.title == R.string.setup_fixed_launcher_layout }
        assertEquals(SettingsSection.LAUNCHER, entry.section)
        assertFalse(SessionPrefs.fixedLauncherLayout(context))
        launcher(navigate = "settings:launcher")
        val toggle = compose.onNodeWithTag("setting-fixed-launcher-layout")
        toggle.performScrollTo().performClick()
        compose.runOnIdle { assertTrue(SessionPrefs.fixedLauncherLayout(context)) }
        toggle.performClick()
        compose.runOnIdle { assertFalse(SessionPrefs.fixedLauncherLayout(context)) }
    }

    @Test fun landscapeOnlyKeepsTheRailAndSteamControlsStillAndRespectsTheCutout() {
        fixed.value = true
        launcher(FullscreenMode.LANDSCAPE_ONLY)
        val left = bounds("rail-steam").left
        bars(cutout = 26)
        assertEquals(left + 26.dp, bounds("rail-steam").left)
        val original = positions()
        bars(top = 48, bottom = 16, cutout = 26)
        assertEquals(original, positions())
        bars(top = 32, right = 48, cutout = 26)
        assertEquals(original, positions())
        bars(cutout = 26)
        assertEquals(original, positions())
    }

    @Test fun desktopLaunchAndOptionsStayInPlaceWithSideNavigation() {
        fixed.value = true
        launcher(navigate = "desktop")
        val open = compose.onNodeWithText(context.getString(R.string.content_open_desktop))
        val button = open.getUnclippedBoundsInRoot()
        val options = bounds("sheet-open")
        bars(top = 32, right = 48)
        assertEquals(button, open.getUnclippedBoundsInRoot())
        assertEquals(options, bounds("sheet-open"))
    }

    @Test @Config(qualifiers = "w480dp-h840dp-port-mdpi")
    fun bottomTabsMoveByDefaultAndStayFixedAsSoonAsEnabled() {
        launcher()
        val original = positions()
        bars(top = 24, bottom = 48)
        assertEquals(original.first().bottom - 48.dp, bounds("rail-steam").bottom)
        compose.runOnIdle { fixed.value = true }
        compose.mainClock.advanceTimeBy(500)
        assertEquals(original, positions())
        bars()
        assertEquals(original, positions())
    }

    @Test @Config(qualifiers = "w480dp-h840dp-port-mdpi")
    fun landscapeOnlyStillAvoidsPermanentBarsInPortrait() {
        fixed.value = true
        launcher(FullscreenMode.LANDSCAPE_ONLY)
        val bottom = bounds("rail-steam").bottom
        bars(top = 24, bottom = 48)
        assertEquals(bottom - 48.dp, bounds("rail-steam").bottom)
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
    private fun positions() = listOf("rail-steam", "play-steam", "sheet-open").map(::bounds)

    private fun bars(top: Int = 0, bottom: Int = 0, right: Int = 0, cutout: Int = 0) {
        compose.runOnIdle {
            view.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.displayCutout(), Insets.of(cutout, 0, 0, 0))
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, right, bottom))
                .build())
        }
        compose.mainClock.advanceTimeBy(500)
    }

    private fun launcher(mode: FullscreenMode = FullscreenMode.ALWAYS, navigate: String? = null) {
        compose.mainClock.autoAdvance = navigate == "settings:launcher"
        compose.setContent {
            view = LocalView.current
            DroidDeckTheme {
                FrontEndScreen(FrontEndState(
                    installed = "r9", ready = true, available = null, busy = false, stage = "", percent = -1,
                    desktopInstalled = true, offlineAccount = null, frameGenLabel = "", romsDir = null, logsEnabled = false,
                    steamGames = emptyList(), emulators = emptyList(), running = null, navigate = navigate,
                    launcherFullscreenMode = mode, fixedLauncherLayout = fixed.value,
                ), FrontEndActions(
                    onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
                    onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
                    onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
                    onProtons = {}, onComponents = {}, onPerformance = {}, onRoms = {}, onFiles = {}, onLogs = {},
                    onSetPhantomProcessLimit = { _, _ -> },
                    onFixedLauncherLayout = { SessionPrefs.setFixedLauncherLayout(context, it); fixed.value = it },
                ))
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        bars()
    }
}
