package my.umarh.paudio.feature.hearingtest

import com.google.common.collect.Range
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import my.umarh.paudio.core.audiometry.QuickResponder
import my.umarh.paudio.core.model.Ear
import my.umarh.paudio.core.model.EnvSnapshot
import my.umarh.paudio.core.model.StereoBuffer
import my.umarh.paudio.core.model.TestMode
import my.umarh.paudio.testing.FakeEnvironmentChecks
import org.junit.After
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * A gate mutex whose `lock()` returns normally and THEN runs [afterLock], still inside the timeout scope in `run()`:
 * the window in which a cancel from another thread (Exit / `onCleared` on main; the session runs on its own thread)
 * lands in production. Calling `cancel()` from the hook puts it there deterministically.
 */
private class HookedMutex(private val d: Mutex = Mutex(), private val afterLock: () -> Unit) : Mutex by d {
    override suspend fun lock(owner: Any?) {
        d.lock(owner)
        afterLock()
    }
}

/** Third review round of M9a (DECISIONS §27.2). Each test fails when its fix is reverted (probed). */
@OptIn(ExperimentalCoroutinesApi::class)
class ReviewRound3Test {
    private fun TestScope.brainScope() = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    private fun Rig.testing(): SessionState.Testing? = session.state.value as? SessionState.Testing

    private fun TestScope.statesOf(rig: Rig): MutableList<SessionState> {
        val out = CopyOnWriteArrayList<SessionState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.session.state.collect { out += it } }
        return out
    }

    /** At every Quick onset (trialOpen false -> true) nothing but the invisible trialOpen flag may change. */
    private fun assertOnsetsChangeNothingVisible(states: List<SessionState>) {
        val testing = states.filterIsInstance<SessionState.Testing>()
        var onsets = 0
        for ((x, y) in testing.zipWithNext()) {
            if (!x.trialOpen && y.trialOpen) {
                onsets++
                assertThat(y.copy(trialOpen = false)).isEqualTo(x)
            }
        }
        assertThat(onsets).isGreaterThan(5)
    }

    /** Idle Quick screens published back to back that differ: the republish before the gap had something to fix. */
    private fun correctedRepublishes(states: List<SessionState>): Int {
        // A Paused state between two idle Testing states is filtered out, so "afterPause republish, then the idle
        // screen of the engine" shows up as two consecutive idle Testing states.
        val testing = states.filterIsInstance<SessionState.Testing>()
        return testing.zipWithNext().count { (x, y) -> !x.trialOpen && !y.trialOpen && x != y }
    }

    // ---- item 1: the gate lock must not leak on a cancellation right after it was granted ---------------------

    @Test
    fun aCancelLandingRightAfterTheGateWasGrantedReleasesTheGate() = runTest {
        var victim: TestSession? = null
        var fired = false
        val gate = SessionGate(
            HookedMutex {
                if (!fired) {
                    fired = true
                    victim?.cancel() // lock() has returned; the timeout scope has not completed yet
                }
            },
        )
        val first = Rig.virtual(testScheduler, TestMode.QUICK, timed = true, earlyMinCatches = 100_000, gate = gate)
        victim = first.session
        first.session.start()
        advanceUntil { first.session.state.value.isAfterCleanup }
        assertThat(fired).isTrue()
        assertThat(first.session.state.value).isEqualTo(SessionState.Aborted(AbortReason.USER))
        assertThat(first.trace.acquired.get()).isEqualTo(0) // nothing else was acquired
        assertThat(gate.mutex.isLocked).isFalse()

        // ...so the next test is not refused with "the previous test is still closing" (5 s gate timeout).
        val second = Rig.virtual(testScheduler, TestMode.QUICK, timed = true, seed = 5, earlyMinCatches = 100_000, gate = gate)
        second.session.start()
        advanceUntil { second.session.state.value !is SessionState.Starting }
        assertThat(second.session.state.value).isInstanceOf(SessionState.ChannelCheck::class.java)
        second.session.cancelAndJoin()
        assertThat(gate.mutex.isLocked).isFalse()
    }

    // ---- item 2: no Quick progress change at the onset after a resume or a Redo --------------------------------

    @Test
    fun quickOnsetChangesNothingVisibleAfterAResume() = runTest {
        val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = true, seed = 3, earlyMinCatches = 100_000)
        Brain(rig, normalListener(), scope = brainScope(), heardMs = 600, notHeardMs = 1575).install()
        val states = statesOf(rig)
        rig.session.start()
        repeat(8) {
            // Some trials, then a focus loss in the middle of a real (non-catch) stimulus; that point restarts after
            // Continue. Late enough that most points already have answered trials, so the restart lowers progress.
            val opened = states.count { it is SessionState.Testing && it.trialOpen }
            advanceUntil(stepMs = 5) {
                states.count { s -> s is SessionState.Testing && s.trialOpen } >= opened + 10 &&
                    rig.testing()?.trialOpen == true && rig.tone.playing.value && !rig.tone.played.last().info().silent
            }
            rig.focus.lose()
            advanceUntil { rig.session.state.value is SessionState.Paused }
            rig.session.resume()
            advanceUntil { rig.session.state.value is SessionState.Testing }
        }
        val opened = states.count { it is SessionState.Testing && it.trialOpen }
        advanceUntil { states.count { s -> s is SessionState.Testing && s.trialOpen } >= opened + 3 }
        rig.session.cancelAndJoin()
        assertThat(correctedRepublishes(states)).isAtLeast(1) // a restart lowered the progress at least once
        assertOnsetsChangeNothingVisible(states)
    }

    @Test
    fun quickOnsetChangesNothingVisibleAfterARedo() = runTest {
        val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = true, seed = 3, earlyMinCatches = 1)
        val listener = normalListener()
        // "Heard" to everything, catch trials included, until the Redo; afterwards never a false positive (with one
        // catch trial enough for the early prompt, the simulated listener's occasional false alarm would re-prompt).
        val guessing = AtomicBoolean(true)
        val responder = QuickResponder { t -> if (guessing.get()) true else !t.isCatch && listener.respond(t) }
        Brain(rig, listener, responder, scope = brainScope(), heardMs = 600, notHeardMs = 1575).install()
        val states = statesOf(rig)
        rig.session.start()
        advanceUntil { (rig.session.state.value as? SessionState.Paused)?.reason == PauseReason.UNRELIABLE }
        guessing.set(false)
        val beforeRedo = states.size
        rig.session.redoTest()
        val opened = states.count { it is SessionState.Testing && it.trialOpen }
        advanceUntil { states.count { s -> s is SessionState.Testing && s.trialOpen } >= opened + 8 }
        rig.session.cancelAndJoin()
        // The fresh run's first onset shows 1 kHz ("nothing answered yet"), not the discarded run's last frequency.
        val firstOnset = states.drop(beforeRedo).filterIsInstance<SessionState.Testing>().first { it.trialOpen }
        assertThat(firstOnset.frequencyHz).isEqualTo(TestSession.CHECK_FREQ_HZ)
        assertThat(correctedRepublishes(states)).isAtLeast(1) // the fresh engine's progress was published early
        assertOnsetsChangeNothingVisible(states)
    }

    // ---- NIT: the channel-check guard starts at the next beep's own rise ---------------------------------------

    @Test
    fun channelCheckGuardCountsFromTheNextBeepsOwnOnset() = runTest {
        val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = true, seed = 3)
        val tone = rig.tone as ScriptedTone
        tone.currentTimeMs = { testScheduler.currentTime }
        tone.tailScope = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler))
        tone.tailMs = 100 // the answered beep's flag trails its ramp-down
        tone.leadMs = 100 // a newly queued beep reaches the head this much later
        rig.session.start()
        advanceUntil(stepMs = 5) { rig.session.channelAnswerArmed }
        val ear = rig.tone.played.last().info().ear
        val onsetsBefore = tone.onsets.size
        rig.session.answerChannel(if (ear == Ear.LEFT) ChannelAnswer.LEFT else ChannelAnswer.RIGHT)
        runCurrent()
        advanceUntil(stepMs = 5) { rig.session.channelAnswerArmed }
        val armedAt = currentTime
        val onset = tone.onsets.drop(onsetsBefore).first()
        // Without the wait for silence, the previous beep's tail reads as this beep's onset: armed 200 ms after it.
        assertThat(armedAt - onset).isAtLeast(TestSession.CHANNEL_ANSWER_GUARD_MS)
        rig.session.cancelAndJoin()
    }

    // ---- NIT: signals carry the stimulus count at emission (the UI drops stale ones) -----------------------------

    @Test
    fun everySignalCarriesTheSessionsStimulusCountAtEmission() = runTest {
        val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = true, seed = 21, earlyMinCatches = 100_000)
        Brain(rig, normalListener(21), scope = brainScope(), heardMs = 300, notHeardMs = 1575).install()
        val pairs = CopyOnWriteArrayList<Pair<Long, Long>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            rig.session.signals.collect { pairs += it.stimulusSeq to rig.session.stimulusSeq }
        }
        rig.session.start()
        advanceUntil { pairs.size >= 15 }
        rig.session.cancelAndJoin()
        for ((carried, live) in pairs) assertThat(carried).isEqualTo(live)
        assertThat(pairs.map { it.first }).isInStrictOrder()
        assertThat(pairs.first().first).isGreaterThan(0L)
    }

    // ---- NIT: a save retry is its own state (Back asks "Leave without saving?", not "Stop the test?") ------------

    @Test
    fun aSaveRetryPublishesRetrySavingAfterTheCleanupAndEndsFinished() = runTest {
        val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = false, seed = 3, earlyMinCatches = 100_000)
        rig.store.failSave = true
        Brain(rig, normalListener()).install()
        rig.session.start()
        advanceUntil { rig.session.state.value is SessionState.SaveFailed }
        rig.store.failSave = false
        val gate = CompletableDeferred<Unit>()
        rig.store.saveGate = gate
        val retry = launch { rig.session.retrySave() }
        runCurrent()
        val during = rig.session.state.value
        // Release the store before asserting: its write waits in NonCancellable, so a failed assertion with the gate
        // still closed would hang the test instead of failing it.
        gate.complete(Unit)
        retry.join()
        assertThat(during).isEqualTo(SessionState.RetrySaving)
        assertThat(during.isAfterCleanup).isTrue()
        assertThat(rig.tone.isOpen).isFalse()
        assertThat(rig.bypass.bypassed.value).isFalse()
        assertThat(rig.session.state.value).isInstanceOf(SessionState.Finished::class.java)
    }

    // ---- NIT: the process lifecycle pauses the test (rotation, then screen-off) ---------------------------------

    /** Reset after runTest has finished: the ViewModel's own coroutines still touch Main while the test unwinds. */
    @After fun resetMain() = Dispatchers.resetMain()

    @Test
    fun aProcessStopPausesTheRunningTestThroughTheViewModel() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        run {
            val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = true)
            val foreground = MutableStateFlow(true)
            val vm = HearingTestViewModel(
                requestedProfileId = null,
                deps = rig.deps,
                env = FakeEnvironmentChecks(EnvSnapshot(false, 0f, false, false)),
                noise = CountingNoiseMeter(),
                dispatchers = SessionDispatcherFactory { rig.sessionDispatcher },
                randomSource = { Random(2) },
                appForeground = { foreground },
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect { } }
            val brain = Brain(rig, normalListener(), scope = brainScope(), sessionProvider = { vm.currentSession!! })
            brain.autoQuick = false
            brain.install()
            vm.chooseMode(TestMode.QUICK)
            runCurrent()
            vm.startTest()
            advanceUntil { (vm.currentSession?.state?.value as? SessionState.Testing)?.trialOpen == true }
            // No activity observer is involved: only the process lifecycle reports the stop.
            foreground.value = false
            runCurrent()
            val paused = vm.currentSession!!.state.value
            assertThat(paused).isInstanceOf(SessionState.Paused::class.java)
            assertThat((paused as SessionState.Paused).reason).isEqualTo(PauseReason.BACKGROUNDED)
            vm.currentSession!!.cancelAndJoin()
        }
    }

    // ---- review SHOULD-FIX: a stop while Start's checks run keeps the test from starting in the background ------

    @Test
    fun aStopDuringStartsChecksKeepsTheTestFromStartingInTheBackground() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val rig = Rig.virtual(testScheduler, TestMode.QUICK, timed = true)
        val vm = HearingTestViewModel(
            requestedProfileId = null,
            deps = rig.deps,
            env = FakeEnvironmentChecks(EnvSnapshot(false, 0f, false, false)),
            noise = CountingNoiseMeter(),
            dispatchers = SessionDispatcherFactory { rig.sessionDispatcher },
            randomSource = { Random(2) },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect { } }
        vm.chooseMode(TestMode.QUICK)
        runCurrent()
        vm.startTest() // the page re-validation is queued on main...
        vm.onStopped() // ...and Home is pressed before it ran: that stop finds no session to pause
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertThat(vm.currentSession).isNull()
        assertThat(rig.trace.acquired.get()).isEqualTo(0)
        assertThat(rig.tone.openCount.get()).isEqualTo(0)
        // back in the app, Start works as usual
        vm.onStarted()
        vm.startTest()
        runCurrent()
        assertThat(vm.currentSession).isNotNull()
        vm.currentSession!!.cancelAndJoin()
    }

    // ---- §27.3: the Thorough dial loop keeps its period whatever the device's writer lead ------------------------

    /** Thorough up to a looping dial, on a stream whose idle-start lead is [leadMs] (about 300 ms on real phones). */
    private fun TestScope.thoroughAtTheDial(leadMs: Long): Rig {
        val rig = Rig.virtual(testScheduler, TestMode.THOROUGH, timed = true, seed = 5)
        val tone = rig.tone as ScriptedTone
        tone.currentTimeMs = { testScheduler.currentTime }
        tone.leadMs = leadMs
        Brain(rig, normalListener(), scope = brainScope()).apply { autoThorough = false }.install()
        rig.session.start()
        advanceUntil(stepMs = 5) { rig.testing()?.dial != null && rig.tone.playing.value }
        return rig
    }

    @Test
    fun thoroughDialLoopRunsAtItsDesignedPeriodWhateverTheWriterLead() = runTest {
        val rig = thoroughAtTheDial(leadMs = 290)
        val tone = rig.tone as ScriptedTone
        var silentEdges = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            var last = true
            rig.session.pulseAudible.collect { a -> if (last && !a) silentEdges++; last = a }
        }
        val from = tone.onsets.size
        advanceTimeBy(6_000)
        runCurrent()
        val periods = tone.onsets.drop(from).zipWithNext { a, b -> b - a }
        // 225 ms pulse + 200 ms gap = 425 ms (~141/min). Awaiting each buffer before queuing the next made it
        // 425 + 2 x 290 = 1005 ms (~60/min), what a user heard on a real phone.
        assertThat(periods.size).isAtLeast(12)
        for (p in periods) assertThat(p).isIn(Range.closed(420L, 430L))
        // The look-ahead still leaves a silent gap in the audible flag every period (the dial tick lands there).
        assertThat(silentEdges).isAtLeast(periods.size)
        rig.session.cancelAndJoin()
    }

    @Test
    fun aConfirmDropsTheQueuedPulseInsteadOfPlayingItOut() = runTest {
        val rig = thoroughAtTheDial(leadMs = 290)
        val tone = rig.tone as ScriptedTone
        advanceUntil(stepMs = 5) { rig.session.dialArmed }
        // Into a gap: the next pulse (and its gap) are queued behind it by now.
        advanceUntil(stepMs = 5) { !rig.tone.playing.value }
        val confirmedAt = currentTime
        rig.session.dialConfirm()
        runCurrent()
        advanceTimeBy(TestSession.THOROUGH_PRE_RUN_MS.toLong() - 50)
        runCurrent()
        // Nothing sounds between the confirm and the next run's pre-run silence (stopCurrent before the cancel would
        // have let the queued pulse play out).
        assertThat(tone.onsets.filter { it >= confirmedAt }).isEmpty()
        rig.session.cancelAndJoin()
    }

    // ---- NIT: ScriptedTone's lagging tail never clears a newer stimulus' flag -----------------------------------

    @Test
    fun scriptedToneTailNeverClearsANewerStimulusFlag() = runTest {
        val tone = ScriptedTone({ true }, timed = true)
        tone.tailScope = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler))
        tone.tailMs = 100
        tone.open(48_000)
        tone.play(StereoBuffer(FloatArray(480), FloatArray(480), 48_000)) // 10 ms; its tail drop is due 100 ms later
        val second = launch { tone.play(StereoBuffer(FloatArray(48_000), FloatArray(48_000), 48_000)) } // 1 s
        advanceTimeBy(300)
        runCurrent()
        assertThat(tone.playing.value).isTrue()
        second.join()
    }
}
