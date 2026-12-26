package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.frontend.SteamAppInfo
import com.droiddeck.launcher.input.InputAction
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputProfile
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-port", application = android.app.Application::class)
class GameControllerHintTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx = RuntimeEnvironment.getApplication()
    private val steam = Library.SteamGame(42, "Game", null, "internal")
    private val partial = ctx.getString(R.string.game_hint_partial)
    private val keyboard = ctx.getString(R.string.game_hint_keyboard_mouse)

    private fun show(value: String? = null, game: Library.SteamGame = steam) {
        val hint = if (value == null) gameControllerHint(ctx, game) { error("Unexpected appinfo lookup") } else {
            val file = SteamAppInfo.appinfoFile(ctx)
            file.parentFile!!.mkdirs()
            file.writeText("42 { common { controller_support $value } }")
            gameControllerHint(ctx, game)
        }
        compose.setContent {
            DroidDeckTheme {
                Box(Modifier.width(240.dp)) { GameStatusChips(game.source, "Internal storage", 12_000_000_000L, hint) }
            }
        }
    }

    private fun expectNoHint(value: String? = null, game: Library.SteamGame = steam) {
        show(value, game)
        compose.onNodeWithText(partial).assertDoesNotExist()
        compose.onNodeWithText(keyboard).assertDoesNotExist()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun partialSupportWrapsBelowStorageOnNarrowScreens() {
        show("partial")
        val label = compose.onNodeWithText(partial).assertIsDisplayed().getUnclippedBoundsInRoot()
        val storage = compose.onNodeWithText("Internal storage").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(label.top > storage.bottom && label.left >= 0.dp && label.right <= 240.dp)
    }

    @Test fun noSupportSuggestsKeyboardAndMouse() {
        show("none")
        compose.onNodeWithText(keyboard).assertIsDisplayed()
    }

    @Test fun fullSupportNeedsNoHint() {
        expectNoHint("full")
    }

    @Test fun nonSteamGamesSkipLookup() {
        expectNoHint(game = Library.SteamGame(42, "Game", null, Library.ADDED, source = "gog"))
    }

    @Test fun mountedStatusLineTracksAddedReplacedAndClearedControls() {
        val file = SteamAppInfo.appinfoFile(ctx)
        file.parentFile!!.mkdirs()
        file.writeText("42 { common { controller_support partial } }")
        compose.setContent { DroidDeckTheme { GameStatusLine(steam.source, steam, null, null, null, false) } }
        fun visible(expected: Boolean) = compose.waitUntil(5_000) {
            compose.onAllNodesWithText(partial).fetchSemanticsNodes().isNotEmpty() == expected
        }
        visible(true)
        InputLibraries.update(ctx) { it.withGameProfile("42", steam.name, InputProfile.DESKTOP) }
        visible(false)
        InputLibraries.update(ctx) { it.resetGame("42").withGameProfile("43", "Other", InputProfile.DESKTOP) }
        visible(true)
        InputLibraries.update(ctx) { it.withGameControl(false, "42", steam.name, InputControl.A, InputAction.Disabled) }
        visible(false)
        InputLibraries.update(ctx) { it.resetGame("42") }
        visible(true)
    }

    @Test fun pinnedProfileSkipsLookup() {
        InputLibraries.update(ctx) { it.withGameProfile("42", steam.name, InputProfile.DESKTOP) }
        expectNoHint()
    }

    @Test fun customButtonSkipsLookup() {
        InputLibraries.update(ctx) { it.withGameControl(false, "game:42", steam.name, InputControl.A, InputAction.Disabled) }
        expectNoHint()
    }
}
