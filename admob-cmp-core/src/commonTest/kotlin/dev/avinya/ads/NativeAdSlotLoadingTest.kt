@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.avinya.ads

import dev.avinya.ads.internal.FullScreenLoadTelemetrySink
import dev.avinya.ads.internal.NativeAdCoordinatorCore
import dev.avinya.ads.internal.NativeAdPlatformBatch
import dev.avinya.ads.internal.NativeMemoryPressure
import dev.avinya.ads.nativead.NativeAdMemoryPolicy
import dev.avinya.ads.nativead.NativeAdSlot
import dev.avinya.ads.nativead.NativeAdSlotState
import dev.avinya.ads.nativead.NativeAdWindow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Per-slot loading: one request per slot, the most urgent slot first, one failure per slot. */
class NativeAdSlotLoadingTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val placement = AdPlacement("p", AdFormat.Native, AdUnitIds(android = "x", ios = "y"))
    private val events = mutableListOf<AdEvent>()
    private val signals = mutableListOf<AdLoadTelemetry>()

    /** One per platform call, completed by the test to let that call answer. */
    private val calls = mutableListOf<CompletableDeferred<AdAttemptResult<NativeAdPlatformBatch<FakeAd>>>>()
    private val platform = FakePlatform { _, _, _ ->
        CompletableDeferred<AdAttemptResult<NativeAdPlatformBatch<FakeAd>>>().also { calls += it }.await()
    }

    @AfterTest
    fun teardown() {
        scope.cancel()
    }

    private fun coordinator(
        platform: FakePlatform = this.platform,
        memoryPolicy: NativeAdMemoryPolicy = NativeAdMemoryPolicy(),
        reuse: Boolean = false,
    ): NativeAdCoordinatorCore<FakeAd> {
        var nextId = 0L
        return NativeAdCoordinatorCore(
            memoryPolicy = memoryPolicy,
            platform = platform,
            scope = scope,
            eventSink = { events += it },
            reuseUnshownAds = reuse,
            telemetry = FullScreenLoadTelemetrySink(emit = { signals += it }, nextRequestId = { ++nextId }),
        )
    }

    private fun NativeAdCoordinatorCore<FakeAd>.show(
        vararg visible: String,
        ahead: List<String> = emptyList(),
        behind: List<String> = emptyList(),
        session: String = "s",
    ) = updateWindow(
        session,
        NativeAdWindow(
            visible = visible.map { NativeAdSlot(it, placement) },
            prefetchAhead = ahead.map { NativeAdSlot(it, placement) },
            retainBehind = behind.map { NativeAdSlot(it, placement) },
        ),
    )

    private fun fill(call: Int) {
        calls[call].complete(AdAttemptResult.Success(NativeAdPlatformBatch(listOf(FakeAd(call)), null)))
    }

    private fun fail(call: Int, code: String = "3") {
        calls[call].complete(AdAttemptResult.Failure(AdError(code = code, message = "no ad")))
    }

    private val failures get() = events.filterIsInstance<AdEvent.LoadFailed>()

    /** No slot is left Loading, and no permit is left reserved. */
    private fun NativeAdCoordinatorCore<FakeAd>.assertNothingStuck(session: String = "s") {
        val slots = session(session).state.value.slots
        assertTrue(slots.values.none { it == NativeAdSlotState.Loading }, "stuck slot: $slots")
        assertEquals(0, managerState().reservedLoads)
    }

    @Test fun `three slots make three calls of one and each ad is delivered as it arrives`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b", "c"))
        runCurrent()
        fill(0)
        runCurrent()

        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["a"], "ready before the second call returns")
        assertEquals(2, calls.size)
        assertEquals(NativeAdSlotState.Loading, session.state.value.slots["b"])

        fill(1)
        runCurrent()
        fill(2)
        advanceUntilIdle()

        assertEquals(listOf(1, 1, 1), platform.loadCalls.map { it.second })
        val started = signals.filterIsInstance<AdLoadTelemetry.RequestStarted>().map { it.requestId }
        val finished = signals.filterIsInstance<AdLoadTelemetry.RequestFinished>().map { it.requestId }
        assertEquals(3, started.toSet().size, "one pair per network request")
        assertEquals(started, finished)
        coord.assertNothingStuck()
    }

    @Test fun `a no fill fails only the requested slot and the others get their own request`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b", "c"))
        runCurrent()
        fail(0)
        runCurrent()
        fill(1)
        runCurrent()
        fill(2)
        advanceUntilIdle()

        assertEquals(3, platform.loadCalls.size)
        assertIs<NativeAdSlotState.Failed>(session.state.value.slots["a"])
        assertIs<NativeAdSlotState.Retained>(session.state.value.slots["b"])
        assertIs<NativeAdSlotState.Retained>(session.state.value.slots["c"])
        assertEquals(1, failures.size)
        coord.assertNothingStuck()
    }

    @Test fun `a waiting slot that scrolls on screen is the next request`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b", "c"))
        runCurrent()
        coord.show("c", "a", ahead = listOf("b"))
        runCurrent()
        fill(0)
        runCurrent()
        fill(1)
        runCurrent()

        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["c"])
        assertEquals(NativeAdSlotState.Loading, session.state.value.slots["b"])
        val visible = signals.filterIsInstance<AdLoadTelemetry.RequestStarted>()
            .map { (it.origin as AdLoadOrigin.NativeSlot).visible }
        assertEquals(listOf(true, true, false), visible, "c was queued as prefetch and was on screen at launch")
    }

    @Test fun `a timeout on the second request leaves the first ad in place`() = runTest(dispatcher) {
        var call = 0
        val platform = FakePlatform { _, _, _ ->
            if (call++ > 0) awaitCancellation()
            AdAttemptResult.Success(NativeAdPlatformBatch(listOf(FakeAd(1)), null))
        }
        val coord = coordinator(platform)
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["a"])
        assertIs<NativeAdSlotState.Failed>(session.state.value.slots["b"])
        assertEquals(emptyList(), platform.destroyed)
        coord.assertNothingStuck()
    }

    @Test fun `offline every slot is tried once with its retries and then left alone`() = runTest(dispatcher) {
        val platform = FakePlatform { _, _, _ ->
            AdAttemptResult.Failure(AdError(code = "NETWORK_ERROR", message = "offline"))
        }
        val coord = coordinator(platform)
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b", "c"))
        advanceUntilIdle()
        coord.show("a", ahead = listOf("b", "c"))
        advanceUntilIdle()

        assertEquals(6, platform.loadCalls.size, "two attempts for each of three slots")
        assertEquals(3, session.state.value.slots.values.count { it is NativeAdSlotState.Failed })
        assertEquals(3, failures.size)
        assertEquals(0, coord.schedulerCount())
        coord.assertNothingStuck()
    }

    @Test fun `a slot behind the viewport with no ad is not requested`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", behind = listOf("z"))
        runCurrent()
        fill(0)
        advanceUntilIdle()

        assertEquals(1, calls.size)
        assertEquals(NativeAdSlotState.Empty, session.state.value.slots["z"])
        coord.assertNothingStuck()
    }

    @Test fun `a waiting slot that falls behind goes empty quietly and is requested when it returns`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("a", behind = listOf("b"))
        fail(0)
        advanceUntilIdle()

        assertEquals(1, calls.size)
        assertEquals(NativeAdSlotState.Empty, session.state.value.slots["b"])
        assertEquals(1, failures.size, "only the requested slot reports a failure")
        assertEquals(0, coord.schedulerCount(), "pruning the last queued slot removes the scheduler")

        coord.show("b")
        runCurrent()
        fill(1)
        advanceUntilIdle()
        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
    }

    @Test fun `a slot that came on screen while loading holds its ad at visible priority`() = runTest(dispatcher) {
        val coord = coordinator(memoryPolicy = NativeAdMemoryPolicy(softLimit = 2, hardLimit = 3))
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        fill(0)
        runCurrent()
        coord.show("b", "c", behind = listOf("a"))
        fill(1)
        runCurrent()
        fill(2)
        advanceUntilIdle()

        // The trim takes the lowest priority first: the ad behind, not the one that loaded as prefetch.
        coord.onMemoryPressure(NativeMemoryPressure.Moderate)

        assertEquals(listOf(0), platform.destroyed.map { it.id })
        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
    }

    @Test fun `urgency is compared across sessions on one placement`() = runTest(dispatcher) {
        val coord = coordinator()
        coord.session("s")
        val other = coord.session("t")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("x", session = "t")
        fill(0)
        runCurrent()
        fill(1)
        runCurrent()

        assertIs<NativeAdSlotState.Ready>(other.state.value.slots["x"], "on screen beats an older prefetch")
    }

    // -- Binding an arriving ad -----------------------------------------------------------------

    private fun NativeAdCoordinatorCore<FakeAd>.held() = managerState().let { it.loadedAds + it.reservedLoads }

    // One ad is already held at a soft limit of one, so no spare permit is granted: only the
    // hand-off can get the arriving ad to b.
    private fun assertLandsInWaitingSlot(reuse: Boolean, demandedByTheSameUpdate: Boolean) = runTest(dispatcher) {
        val coord = coordinator(memoryPolicy = NativeAdMemoryPolicy(softLimit = 1, hardLimit = 3), reuse = reuse)
        val session = coord.session("s")
        val first = if (demandedByTheSameUpdate) arrayOf("r", "a") else arrayOf("r", "a", "b")
        coord.show(*first)
        runCurrent()
        fill(0)
        runCurrent()
        coord.show("r", "b")
        runCurrent()
        fill(1)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
        assertEquals(2, platform.loadCalls.size, "one request per ad needed")
        assertEquals(emptyList(), platform.destroyed)
        assertEquals(2, coord.held())
        coord.assertNothingStuck()
    }

    @Test fun `with reuse off an ad whose slot left goes to the waiting slot`() =
        assertLandsInWaitingSlot(reuse = false, demandedByTheSameUpdate = false)

    @Test fun `with reuse on an ad whose slot left goes to the waiting slot`() =
        assertLandsInWaitingSlot(reuse = true, demandedByTheSameUpdate = false)

    @Test fun `a jump keeps the load running for the slot the same update asked for`() =
        assertLandsInWaitingSlot(reuse = false, demandedByTheSameUpdate = true)

    @Test fun `an ad whose slot fell behind goes to the on screen slot on the same permit`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b", behind = listOf("a"))
        runCurrent()
        assertEquals(1, coord.held())
        fill(0)
        advanceUntilIdle()

        assertEquals(1, coord.held(), "transferred, not reserved a second time")
        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
        assertEquals(NativeAdSlotState.Empty, session.state.value.slots["a"])
        assertEquals(1, calls.size)
        assertEquals(emptyList(), platform.destroyed)
        assertEquals(1, events.filterIsInstance<AdEvent.Loaded>().size)
        coord.assertNothingStuck()
    }

    @Test fun `an ad whose slot fell behind stays with it when nobody is waiting`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a")
        runCurrent()
        coord.show(behind = listOf("a"))
        fill(0)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Retained>(session.state.value.slots["a"])
        coord.assertNothingStuck()
    }

    @Test fun `a load nobody waits for is cancelled when reuse is off`() = runTest(dispatcher) {
        var cancelled = 0
        val platform = FakePlatform { _, _, _ ->
            try { awaitCancellation() } finally { cancelled++ }
        }
        val coord = coordinator(platform)
        coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b")
        runCurrent()
        assertEquals(0, cancelled, "b waits for it")
        coord.show()
        runCurrent()

        assertEquals(1, cancelled, "b left too")
        assertEquals(0, coord.schedulerCount())
        coord.assertNothingStuck()
    }

    @Test fun `a load is cancelled when the only waiting slot falls behind`() = runTest(dispatcher) {
        var cancelled = 0
        val platform = FakePlatform { _, _, _ ->
            try { awaitCancellation() } finally { cancelled++ }
        }
        val coord = coordinator(platform)
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b")
        coord.show(behind = listOf("b"))
        runCurrent()

        assertEquals(1, cancelled)
        assertEquals(NativeAdSlotState.Empty, session.state.value.slots["b"])
        assertEquals(0, coord.schedulerCount())
        coord.assertNothingStuck()
    }

    @Test fun `a cancel that races a hand off does not fail the slot that took the ad`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b", behind = listOf("a"))
        // As when a cancel decided just before the hand-off lands on the first suspension after it.
        platform.onBind = {
            platform.onBind = null
            currentCoroutineContext().cancel()
            yield()
        }
        fill(0)
        runCurrent()
        assertEquals(NativeAdSlotState.Loading, session.state.value.slots["b"])
        fill(1)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
        assertEquals(emptyList(), failures)
        assertEquals(listOf(0), platform.destroyed.map { it.id })
        coord.assertNothingStuck()
    }

    @Test fun `an ad whose load the governor cancelled is still handed to a waiting slot`() = runTest(dispatcher) {
        val coord = coordinator(reuse = true)
        val session = coord.session("s")
        coord.show(ahead = listOf("a", "b"))
        runCurrent()
        coord.onMemoryPressure(NativeMemoryPressure.Critical)
        fill(0)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Retained>(session.state.value.slots["b"])
        assertEquals(NativeAdSlotState.Empty, session.state.value.slots["a"])
        assertEquals(1, calls.size)
        assertEquals(emptyList(), platform.destroyed)
        coord.assertNothingStuck()
    }

    @Test fun `a retry is not abandoned while another slot waits`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a")
        runCurrent()
        coord.show("b")
        fail(0, code = "NETWORK_ERROR")
        advanceTimeBy(10_000) // past the backoff, short of the load timeout
        assertEquals(2, calls.size)
        fill(1)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
        val attempts = signals.filterIsInstance<AdLoadTelemetry.RequestStarted>().map { it.attempt }
        assertEquals(listOf(1, 2), attempts, "the second call is a's retry, not b's own request")
        coord.assertNothingStuck()
    }

    @Test fun `a refused hand off leaves the waiting slot queued for its own request`() = runTest(dispatcher) {
        val coord = coordinator(memoryPolicy = NativeAdMemoryPolicy(softLimit = 1, hardLimit = 3))
        val session = coord.session("s")
        coord.show("r", "l", ahead = listOf("w"))
        runCurrent()
        fill(0)
        runCurrent()
        coord.show("r", ahead = listOf("w"))
        // The listener runs between the refused hand-off and the settling of the load.
        var whileRefused: NativeAdSlotState? = null
        coord.setStateListener {
            if (whileRefused == null) {
                whileRefused = session.state.value.slots["w"]
                coord.show("r", "w")
            }
        }
        fill(1)
        runCurrent()

        assertEquals(NativeAdSlotState.Loading, whileRefused, "not deferred by the refusal")
        assertEquals(listOf(1), platform.destroyed.map { it.id })
        assertEquals(3, calls.size)
        fill(2)
        advanceUntilIdle()
        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["w"])
        coord.assertNothingStuck()
    }

    @Test fun `a binding failure after a hand off fails the slot that received the ad`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b", behind = listOf("a"))
        platform.bindFailure = IllegalStateException("bind")
        fill(0)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Failed>(session.state.value.slots["b"])
        assertEquals(NativeAdSlotState.Empty, session.state.value.slots["a"])
        assertEquals(listOf(0), platform.destroyed.map { it.id })
        assertEquals(1, failures.size)
        assertEquals(1, signals.filterIsInstance<AdLoadTelemetry.NativeAdDiscarded>().size)
        assertEquals(0, coord.held())
        coord.assertNothingStuck()
    }

    @Test fun `a no fill does not fail the waiting slot`() = runTest(dispatcher) {
        val coord = coordinator()
        val session = coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b")
        fail(0)
        runCurrent()

        assertEquals(NativeAdSlotState.Loading, session.state.value.slots["b"])
        assertEquals(2, calls.size, "b gets its own request")
        fill(1)
        advanceUntilIdle()
        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["b"])
        val first = signals.filterIsInstance<AdLoadTelemetry.RequestFinished>().first().outcome
        assertIs<AdRequestOutcome.Failed>(first, "the load ran on for b rather than being cancelled")
        assertEquals(emptyList(), failures)
        coord.assertNothingStuck()
    }

    @Test fun `an ad requested as prefetch and handed to an on screen slot is held as on screen`() = runTest(dispatcher) {
        val coord = coordinator(memoryPolicy = NativeAdMemoryPolicy(softLimit = 3, hardLimit = 4))
        val session = coord.session("s")
        coord.show("r", "q", ahead = listOf("p"))
        repeat(2) { runCurrent(); fill(it) }
        runCurrent()
        coord.show("v", behind = listOf("r", "q", "p"))
        fill(2)
        runCurrent()
        coord.show("v", "t", behind = listOf("r", "q"))
        runCurrent()
        fill(3)
        advanceUntilIdle()

        // Four ads over a soft limit of three: the trim takes the lowest priority.
        coord.onMemoryPressure(NativeMemoryPressure.Moderate)

        // The victim is r's or q's ad. The handed on one is FakeAd(2).
        assertEquals(1, platform.destroyed.size)
        assertTrue(platform.destroyed.single().id < 2, "an ad behind, not the handed on one")
        assertIs<NativeAdSlotState.Ready>(session.state.value.slots["v"])
    }

    @Test fun `an ad crosses to a waiting slot of another session`() = runTest(dispatcher) {
        val coord = coordinator()
        coord.session("s")
        val other = coord.session("t")
        coord.show("a")
        runCurrent()
        coord.show("x", session = "t")
        coord.closeSession("s")
        runCurrent()
        fill(0)
        advanceUntilIdle()

        assertIs<NativeAdSlotState.Ready>(other.state.value.slots["x"])
        assertEquals(1, calls.size)
        assertEquals(1, coord.held())
        assertEquals(emptyList(), platform.destroyed)
        coord.assertNothingStuck("t")
    }

    private fun assertDestroyedOnceWhenTargetLeavesDuringBinding(reuse: Boolean) = runTest(dispatcher) {
        val coord = coordinator(reuse = reuse)
        coord.session("s")
        coord.show("a", ahead = listOf("b"))
        runCurrent()
        coord.show("b", behind = listOf("a"))
        platform.bindGate = CompletableDeferred()
        fill(0)
        runCurrent()
        coord.show(behind = listOf("a"))
        platform.bindGate?.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(0), platform.destroyed.map { it.id })
        assertEquals(1, signals.filterIsInstance<AdLoadTelemetry.RequestFinished>().size)
        assertEquals(1, signals.filterIsInstance<AdLoadTelemetry.NativeAdDiscarded>().size)
        assertEquals(0, coord.held())
        assertEquals(0, coord.schedulerCount())
        coord.assertNothingStuck()
    }

    @Test fun `with reuse off a target that leaves during binding loses the ad exactly once`() =
        assertDestroyedOnceWhenTargetLeavesDuringBinding(reuse = false)

    @Test fun `with reuse on a target that leaves during binding loses the ad exactly once`() =
        assertDestroyedOnceWhenTargetLeavesDuringBinding(reuse = true)
}
