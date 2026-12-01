package my.umarh.paudio.feature.hearingtest

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import my.umarh.paudio.audio.device.NoiseLevel
import my.umarh.paudio.core.model.TestMode
import my.umarh.paudio.designsystem.PAudioTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class Round3Haptics : HapticFeedback {
    val events = mutableListOf<HapticFeedbackType>()
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
        events += hapticFeedbackType
    }
}

/** Third review round of M9a, UI side (DECISIONS §27.2). Each test fails when its fix is reverted (probed). */
@RunWith(AndroidJUnit4::class)
class ReviewRound3UiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val testing = SessionState.Testing(TestMode.QUICK, 0.3f, 5, 18, 4000, trialOpen = false, dial = null, calibrationWarning = false)

    // ---- Back during a save retry asks before discarding the finished test --------------------------------------

    @Test
    fun backDuringASaveRetryAsksLeaveWithoutSaving() {
        var backs = 0
        val actions = RecordingActions()
        rule.setContent {
            PAudioTheme(seedColor = Color(0xFF3F6FB5), darkTheme = false) {
                HearingTestContent(
                    HearingTestUiState.Active(SessionState.RetrySaving), false, MutableStateFlow<NoiseLevel?>(null),
                    emptyFlow(), actions, { backs++ },
                )
            }
        }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithTag(Tags.LEAVE_UNSAVED_DIALOG).assertExists()
        rule.onNodeWithTag(Tags.EXIT_DIALOG).assertDoesNotExist()
        assertThat(backs).isEqualTo(0)
    }

    // ---- a late signal never marks a newer stimulus -------------------------------------------------------------

    @Test
    fun aSignalOverTakenByANewStimulusIsDroppedNotFiredLate() {
        val haptics = Round3Haptics()
        val signals = MutableSharedFlow<SessionSignal>(extraBufferCapacity = 4)
        var playing by mutableStateOf(true)
        var seq = 5L
        val heard = context.getString(R.string.hearingtest_ack_heard)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides haptics) {
                PAudioTheme(seedColor = Color(0xFF3F6FB5), darkTheme = false) {
                    HearingTestContent(
                        HearingTestUiState.Active(testing), playing, MutableStateFlow<NoiseLevel?>(null), signals,
                        RecordingActions(), {}, stimulusSeqNow = { seq },
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(100)
        // The answer to stimulus 5 reaches the UI late: by the time it is silent, stimulus 6 has started and ended.
        signals.tryEmit(SessionSignal.Responded(heard = true, stimulusSeq = 5))
        rule.mainClock.advanceTimeBy(100)
        seq = 6
        playing = false
        // Deliver the writes to the composition now (a test-thread write is otherwise applied at the next idle check,
        // which would let a stale haptic slip past this assertion and fire later).
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(400)
        assertThat(haptics.events).isEmpty()
        rule.onNodeWithContentDescription(heard).assertDoesNotExist()

        // A current signal fires, haptic and announcement.
        signals.tryEmit(SessionSignal.Responded(heard = true, stimulusSeq = 6))
        rule.mainClock.advanceTimeBy(400)
        assertThat(haptics.events).hasSize(1)
        rule.onNodeWithContentDescription(heard).assertExists()
    }

    // ---- TalkBack: the same acknowledgement twice is announced twice, with no added delay ------------------------

    @Test
    fun aRepeatedAcknowledgementLandsOnTheOtherLiveRegionAtOnce() {
        val signals = MutableSharedFlow<SessionSignal>(extraBufferCapacity = 4)
        val heard = context.getString(R.string.hearingtest_ack_heard)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            PAudioTheme(seedColor = Color(0xFF3F6FB5), darkTheme = false) {
                HearingTestContent(
                    HearingTestUiState.Active(testing), false, MutableStateFlow<NoiseLevel?>(null), signals,
                    RecordingActions(), {},
                )
            }
        }
        fun slot(i: Int) = rule.onNodeWithTag(Tags.ACK_SLOTS[i])
        fun says(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(text))
        rule.mainClock.advanceTimeBy(100)
        signals.tryEmit(SessionSignal.Responded(heard = true, stimulusSeq = 1))
        rule.mainClock.advanceTimeBy(32)
        slot(0).assert(says(heard))
        slot(1).assert(says(""))
        // The same answer again: within two frames (no blank, no delay) it is a change on the OTHER node, which the
        // accessibility diff reports; the same node going "Heard" -> "Heard" would be no change at all.
        signals.tryEmit(SessionSignal.Responded(heard = true, stimulusSeq = 2))
        rule.mainClock.advanceTimeBy(32)
        slot(1).assert(says(heard))
        slot(0).assert(says(""))
        signals.tryEmit(SessionSignal.Responded(heard = true, stimulusSeq = 3))
        rule.mainClock.advanceTimeBy(32)
        slot(0).assert(says(heard))
        slot(1).assert(says(""))
    }
}
