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
import kotlinx.coroutines.test.StandardTestDispatcher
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
    ): NativeAdCoordinatorCore<FakeAd> {
        var nextId = 0L
        return NativeAdCoordinatorCore(
            memoryPolicy = memoryPolicy,
            platform = platform,
            scope = scope,
            eventSink = { events += it },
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
        coord.show("c", ahead = listOf("b"), behind = listOf("a"))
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
}
