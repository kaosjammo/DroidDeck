package com.droiddeck.launcher.ui

import android.content.Context
import android.provider.Settings
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SessionPausedOverlayTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @After fun restoreMotion() {
        val context = RuntimeEnvironment.getApplication() as Context
        SessionPrefs.setAnimationsEnabled(context, true)
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        Motion.refresh(context)
    }

    private fun progress(): Float =
        compose.onNodeWithTag(RESUME_ORB_TAG).fetchSemanticsNode().config[ResumeHoldProgressKey]

    private fun keyEvent(action: Int, code: Int, repeat: Int = 0): KeyEvent =
        KeyEvent(AndroidKeyEvent(0L, 0L, action, code, repeat))

    private fun keyDown(code: Int, repeat: Int = 0): KeyEvent =
        keyEvent(AndroidKeyEvent.ACTION_DOWN, code, repeat)

    private fun keyUp(code: Int): KeyEvent =
        keyEvent(AndroidKeyEvent.ACTION_UP, code)

    @Test fun holdProgressFractionClampsAndScales() {
        assertEquals(0f, holdProgressFraction(-100L), 0f)
        assertEquals(0f, holdProgressFraction(0L), 0f)
        assertEquals(0.5f, holdProgressFraction(HOLD_TO_RESUME_MS * 500_000L), 0.001f)
        assertEquals(1f, holdProgressFraction(HOLD_TO_RESUME_MS * 1_000_000L), 0f)
        assertEquals(1f, holdProgressFraction(HOLD_TO_RESUME_MS * 2_000_000L), 0f)
    }

    @Test fun backgroundTapAndBottomEdgeSwipeDoNotResume() {
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.waitForIdle()

        val overlay = compose.onNodeWithContentDescription("Steam is paused")
        overlay.performTouchInput {
            down(Offset(10f, 10f))
            advanceEventTime(50L)
            up()
        }
        overlay.performTouchInput {
            down(Offset(center.x, bottom - 2f))
            moveTo(Offset(center.x, center.y), delayMillis = 120L)
            moveTo(Offset(center.x, top + 20f), delayMillis = 120L)
            up()
        }
        compose.waitForIdle()

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun quickTapOnResumeOrbDoesNotResume() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(200)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(400)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun draggingOffOrbCancelsHoldAndResetsProgress() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        val mid = progress()
        assertTrue("expected partial hold progress, got $mid", mid in 0.35f..0.65f)

        orb.performTouchInput { moveBy(Offset(120f, 0f)) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun holdingOrbCompletesOnceAndHandsOffSmoothlyToEngaged() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        var engaged by mutableStateOf(false)
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = engaged,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = {
                        resumes++
                        engaged = true
                    },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        val mid = progress()
        assertTrue("expected partial hold progress, got $mid", mid in 0.35f..0.65f)
        assertEquals(0, resumes)

        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2 + 64L)
        assertEquals(1, resumes)
        assertEquals(1f, progress(), 0.001f)

        // Staying held past completion and releasing must not double-fire or rewind the ring.
        compose.mainClock.advanceTimeBy(500)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(200)
        assertEquals(1, resumes)
        assertEquals(1f, progress(), 0.001f)
    }

    @Test fun reducedMotionStillRequiresFullHoldDuration() {
        val context = RuntimeEnvironment.getApplication() as Context
        SessionPrefs.setAnimationsEnabled(context, false)
        Motion.refresh(context)
        assertEquals(0f, Motion.scale, 0f)

        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertEquals(0, resumes)
        assertTrue(progress() in 0.35f..0.65f)

        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2 + 64L)
        assertEquals(1, resumes)
        orb.performTouchInput { up() }
    }

    @Test fun controllerConfirmAndSemanticClickStillResume() {
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.waitForIdle()

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.assertIsFocused()

        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_BUTTON_A))
        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_BUTTON_A, repeat = 1))
        orb.performKeyPress(keyUp(AndroidKeyEvent.KEYCODE_BUTTON_A))
        compose.waitForIdle()
        assertEquals(1, resumes)

        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_ENTER))
        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_ENTER, repeat = 1))
        orb.performKeyPress(keyUp(AndroidKeyEvent.KEYCODE_ENTER))
        compose.waitForIdle()
        assertEquals(2, resumes)

        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_DPAD_CENTER))
        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_DPAD_CENTER, repeat = 1))
        orb.performKeyPress(keyUp(AndroidKeyEvent.KEYCODE_DPAD_CENTER))
        compose.waitForIdle()
        assertEquals(3, resumes)

        // Touch click does not bypass hold-to-resume, while TalkBack / droiddeckctl semantic OnClick does.
        orb.performClick()
        compose.waitForIdle()
        assertEquals(3, resumes)

        orb.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(4, resumes)
    }

    @Test fun multiTouchOnOrbCancelsHold() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(pointerId = 0, position = center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertTrue(progress() in 0.35f..0.65f)

        orb.performTouchInput { down(pointerId = 1, position = center + Offset(12f, 0f)) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput {
            up(pointerId = 1)
            up(pointerId = 0)
        }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun multiTouchOnBackdropCancelsHold() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val overlay = compose.onNodeWithContentDescription("Steam is paused")
        val orbCenter = compose.onNodeWithTag(RESUME_ORB_TAG).fetchSemanticsNode().boundsInRoot.center
        overlay.performTouchInput { down(pointerId = 0, position = orbCenter) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertTrue(progress() in 0.35f..0.65f)

        overlay.performTouchInput {
            down(pointerId = 1, position = Offset(10f, 10f))
            advanceEventTime(50L)
            up(pointerId = 1)
        }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        overlay.performTouchInput { up(pointerId = 0) }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun smallDriftOutsideOrbRadiusCancelsHold() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        val radius = orb.fetchSemanticsNode().size.width / 2f
        orb.performTouchInput { down(Offset(center.x + radius - 2f, center.y)) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertTrue(progress() in 0.35f..0.65f)

        // Move only 4px (below touchSlop), crossing just outside the orb circle radius.
        orb.performTouchInput { moveBy(Offset(4f, 0f)) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun pointerCancelCancelsHoldAndResetsProgress() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertTrue(progress() in 0.35f..0.65f)

        orb.performTouchInput { cancel() }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun holdRetrySucceedsAfterPointerCancel() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertTrue(progress() in 0.35f..0.65f)

        orb.performTouchInput { cancel() }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)

        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        orb.performTouchInput { up() }
        assertEquals(1, resumes)
        assertEquals(1f, progress(), 0.001f)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun batchedHistoricalMovementOutsideBoundsCancelsHold() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val overlay = compose.onNodeWithContentDescription("Steam is paused")
        val orbCenter = compose.onNodeWithTag(RESUME_ORB_TAG).fetchSemanticsNode().boundsInRoot.center
        overlay.performTouchInput { down(orbCenter) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        assertTrue(progress() in 0.35f..0.65f)

        // End 1px from down (within slop and radius) so AndroidComposeView dispatches ACTION_MOVE,
        // while the batched historical sample exits bounds.
        overlay.performTouchInput {
            updatePointerTo(0, orbCenter + Offset(1f, 0f))
            moveWithHistory(
                relativeHistoricalTimes = listOf(-8L),
                historicalCoordinates = listOf(orbCenter + Offset(120f, 0f)),
                delayMillis = 16L,
            )
        }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        overlay.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun backdropFirstMultiTouchRejectsOrbHold() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val overlay = compose.onNodeWithContentDescription("Steam is paused")
        val orbCenter = compose.onNodeWithTag(RESUME_ORB_TAG).fetchSemanticsNode().boundsInRoot.center
        overlay.performTouchInput {
            down(pointerId = 0, position = Offset(10f, 10f))
            advanceEventTime(50L)
            down(pointerId = 1, position = orbCenter)
        }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        overlay.performTouchInput {
            up(pointerId = 1)
            up(pointerId = 0)
        }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(0, resumes)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun becomingNonIdleMidHoldPreventsHoldResume() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        var engaged by mutableStateOf(false)
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = engaged,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS / 2)
        val mid = progress()
        assertTrue(mid in 0.35f..0.65f)

        engaged = true
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(200)

        assertEquals(0, resumes)
        assertTrue("expected engaged ring not to rewind below $mid, got ${progress()}", progress() >= mid)
    }

    @Test fun failureWithoutObservedEngagedResetsRingAndAllowsRetry() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        var failures by mutableIntStateOf(0)
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = failures,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = {
                        resumes++
                        failures++
                    },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)

        assertEquals(1, resumes)
        assertEquals(0f, progress(), 0.001f)

        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        orb.performTouchInput { up() }
        assertEquals(2, resumes)
    }

    @Test fun unengagedNoOpResumeResetsRingAfterGracePeriod() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        assertEquals(1, resumes)
        assertEquals(1f, progress(), 0.001f)

        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(HOLD_UNENGAGED_RESET_MS + 300L)
        assertEquals(0f, progress(), 0.001f)
    }

    @Test fun failedResumeResetsAndAllowsHoldingAgain() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        var engaged by mutableStateOf(false)
        var failures by mutableIntStateOf(0)
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = engaged,
                    failures = failures,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = {
                        resumes++
                        engaged = true
                    },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        orb.performTouchInput { up() }
        assertEquals(1, resumes)
        assertEquals(1f, progress(), 0.001f)

        engaged = false
        failures++
        compose.mainClock.advanceTimeBy(500)
        assertEquals(0f, progress(), 0.001f)

        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS + 64L)
        orb.performTouchInput { up() }
        assertEquals(2, resumes)
        assertEquals(1f, progress(), 0.001f)
    }

    @Test fun directResumeDuringActiveTouchHoldCancelsHoldAndResumesOnce() {
        compose.mainClock.autoAdvance = false
        var resumes = 0
        compose.setContent {
            DroidDeckTheme {
                SessionPausedOverlay(
                    suspended = true,
                    engaged = false,
                    failures = 0,
                    frame = null,
                    animateIn = false,
                    title = "Steam is paused",
                    onResume = { resumes++ },
                    onFrameNeeded = {},
                    onHidden = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(100)

        val orb = compose.onNodeWithTag(RESUME_ORB_TAG)
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS - 48L)
        assertEquals(0, resumes)

        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_ENTER))
        orb.performKeyPress(keyUp(AndroidKeyEvent.KEYCODE_ENTER))
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(1, resumes)

        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS - 48L)
        orb.performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(2, resumes)

        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS - 48L)
        orb.performKeyPress(keyDown(AndroidKeyEvent.KEYCODE_BUTTON_A))
        orb.performKeyPress(keyUp(AndroidKeyEvent.KEYCODE_BUTTON_A))
        compose.mainClock.advanceTimeBy(HOLD_TO_RESUME_MS)
        orb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(3, resumes)
    }
}
