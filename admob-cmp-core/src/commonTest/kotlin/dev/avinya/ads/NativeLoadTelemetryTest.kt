@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.avinya.ads

import dev.avinya.ads.internal.FullScreenLoadTelemetrySink
import dev.avinya.ads.internal.NativeAdCoordinatorCore
import dev.avinya.ads.internal.NativeAdPlatformBatch
import dev.avinya.ads.internal.NativeMemoryPressure
import dev.avinya.ads.nativead.NativeAdMemoryPolicy
import dev.avinya.ads.nativead.NativeAdSlot
import dev.avinya.ads.nativead.NativeAdWindow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Native requests and discarded ads on [AdLoadTelemetry]. Single-slot windows except where the case needs more. */
class NativeLoadTelemetryTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val placement = AdPlacement("p", AdFormat.Native, AdUnitIds(android = "x", ios = "y"))
    private val signals = mutableListOf<AdLoadTelemetry>()
    private var canRequest = true

    @AfterTest
    fun teardown() {
        scope.cancel()
    }

    private fun platform(
        load: suspend () -> AdAttemptResult<NativeAdPlatformBatch<FakeAd>> = { filled(FakeAd(1)) },
    ): FakePlatform = FakePlatform { _, _, _ -> load() }

    private fun filled(vararg ads: FakeAd): AdAttemptResult<NativeAdPlatformBatch<FakeAd>> =
        AdAttemptResult.Success(NativeAdPlatformBatch(ads.toList(), null))

    private fun coordinator(
        platform: FakePlatform,
        reuse: Boolean = false,
        memoryPolicy: NativeAdMemoryPolicy = NativeAdMemoryPolicy(),
    ): NativeAdCoordinatorCore<FakeAd> {
        var nextId = 0L
        return NativeAdCoordinatorCore(
            memoryPolicy = memoryPolicy,
            platform = platform,
            scope = scope,
            canRequestAds = { canRequest },
            reuseUnshownAds = reuse,
            telemetry = FullScreenLoadTelemetrySink(emit = { signals += it }, nextRequestId = { ++nextId }),
            requestTimeSource = VirtualTimeSource(dispatcher.scheduler),
        ).also { it.session("s") }
    }

    private fun NativeAdCoordinatorCore<FakeAd>.show(vararg visible: String, ahead: List<String> = emptyList()) =
        updateWindow(
            "s",
            NativeAdWindow(
                visible = visible.map { NativeAdSlot(it, placement) },
                prefetchAhead = ahead.map { NativeAdSlot(it, placement) },
            ),
        )

    private val started get() = signals.filterIsInstance<AdLoadTelemetry.RequestStarted>()
    private val finished get() = signals.filterIsInstance<AdLoadTelemetry.RequestFinished>()
    private val discarded get() = signals.filterIsInstance<AdLoadTelemetry.NativeAdDiscarded>()

    @Test
    fun `a filled request reports one pair with the same id`() = runTest(dispatcher) {
        val platform = platform { delay(300.milliseconds); filled(FakeAd(1)) }
        platform.responseInfoFor = { AdResponseInfo(responseId = "r") }
        val coordinator = coordinator(platform)

        coordinator.show("a")
        advanceUntilIdle()

        val origin = AdLoadOrigin.NativeSlot("s", visible = true)
        assertEquals(
            listOf<AdLoadTelemetry>(
                AdLoadTelemetry.RequestStarted("p", AdFormat.Native, 1L, origin, 1),
                AdLoadTelemetry.RequestFinished(
                    "p", AdFormat.Native, 1L, origin, 1, 300.milliseconds,
                    AdRequestOutcome.Loaded(AdResponseInfo(responseId = "r")),
                ),
            ),
            signals,
        )
    }

    @Test
    fun `a prefetch request is reported as not visible`() = runTest(dispatcher) {
        val coordinator = coordinator(platform())

        coordinator.show(ahead = listOf("a"))
        advanceUntilIdle()

        assertEquals(AdLoadOrigin.NativeSlot("s", visible = false), started.single().origin)
    }

    @Test
    fun `a no-fill reports the error`() = runTest(dispatcher) {
        val error = AdError(code = "3", message = "No fill")
        val coordinator = coordinator(platform { AdAttemptResult.Failure(error) })

        coordinator.show("a")
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Failed(error), finished.single().outcome)
        assertEquals(1, started.size)
    }

    @Test
    fun `a success carrying no ad is a failed request`() = runTest(dispatcher) {
        val error = AdError(code = "3", message = "No fill")
        val coordinator = coordinator(platform { AdAttemptResult.Success(NativeAdPlatformBatch(emptyList(), error)) })

        coordinator.show("a")
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Failed(error), finished.single().outcome)
    }

    @Test
    fun `a retried network error reports two pairs`() = runTest(dispatcher) {
        val coordinator = coordinator(platform { AdAttemptResult.Failure(AdError(code = "NETWORK_ERROR", message = "offline")) })

        coordinator.show("a")
        advanceUntilIdle()

        assertEquals(listOf(1, 2), started.map { it.attempt })
        assertEquals(listOf(1, 2), finished.map { it.attempt })
        assertEquals(started.map { it.requestId }, finished.map { it.requestId })
        assertEquals(2, started.map { it.requestId }.toSet().size)
    }

    @Test
    fun `a load that passes its timeout reports TimedOut`() = runTest(dispatcher) {
        val coordinator = coordinator(platform { awaitCancellation() })

        coordinator.show("a")
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.TimedOut, finished.single().outcome)
    }

    @Test
    fun `a load cancelled because its slot left reports Cancelled`() = runTest(dispatcher) {
        val coordinator = coordinator(platform { awaitCancellation() })

        coordinator.show("a")
        runCurrent()
        coordinator.show()
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Cancelled, finished.single().outcome)
    }

    @Test
    fun `an ad that arrives after its slot left reports Discarded and one discard`() = runTest(dispatcher) {
        // Ignores cancellation, as a network request already in flight does.
        val gate = CompletableDeferred<Unit>()
        val platform = platform { withContext(NonCancellable) { gate.await() }; filled(FakeAd(1)) }
        val coordinator = coordinator(platform)

        coordinator.show("a")
        runCurrent()
        coordinator.show()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Discarded, finished.single().outcome)
        assertEquals(NativeAdDiscardReason.NotWantedOnArrival, discarded.single().reason)
        assertEquals(listOf(FakeAd(1)), platform.destroyed)
    }

    @Test
    fun `a load cancelled before it starts reports no request`() = runTest(dispatcher) {
        val coordinator = coordinator(platform { yield(); filled(FakeAd(1)) })

        coordinator.show("a")
        coordinator.show() // same frame: the load job has not been dispatched
        advanceUntilIdle()

        assertEquals(emptyList(), signals)
    }

    @Test
    fun `a late arrival with no room for a spare reports Discarded`() = runTest(dispatcher) {
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        val coordinator = coordinator(
            platform {
                if (++calls > 1) gate.await()
                filled(FakeAd(calls))
            },
            reuse = true,
            memoryPolicy = NativeAdMemoryPolicy(softLimit = 1, hardLimit = 2),
        )
        coordinator.session("other")
        coordinator.updateWindow("other", NativeAdWindow(visible = listOf(NativeAdSlot("o", placement))))
        advanceUntilIdle()
        signals.clear()

        coordinator.show("a")
        runCurrent()
        coordinator.show()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Discarded, finished.single().outcome)
        assertEquals(NativeAdDiscardReason.NotWantedOnArrival, discarded.single().reason)
    }

    @Test
    fun `a late arrival kept as a spare is a loaded request and no discard`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val coordinator = coordinator(platform { gate.await(); filled(FakeAd(1)) }, reuse = true)

        coordinator.show("a")
        runCurrent()
        coordinator.show()
        gate.complete(Unit)
        advanceUntilIdle()

        assertIs<AdRequestOutcome.Loaded>(finished.single().outcome)
        assertEquals(emptyList(), discarded)
    }

    @Test
    fun `a spare over the per-placement limit reports SpareLimit`() = runTest(dispatcher) {
        var next = 0
        val platform = FakePlatform { _, count, _ -> filled(*Array(count) { FakeAd(++next) }) }
        val coordinator = coordinator(platform, reuse = true)
        coordinator.show("a", "b", "c")
        advanceUntilIdle()

        coordinator.show()
        advanceUntilIdle()

        assertEquals(listOf(NativeAdDiscardReason.SpareLimit), discarded.map { it.reason })
    }

    @Test
    fun `an ad evicted to make room reports CapacityEvicted`() = runTest(dispatcher) {
        val coordinator = coordinator(platform(), memoryPolicy = NativeAdMemoryPolicy(softLimit = 1, hardLimit = 1))
        coordinator.show(ahead = listOf("a"))
        advanceUntilIdle()

        coordinator.show("b", ahead = listOf("a"))
        advanceUntilIdle()

        assertEquals(listOf(NativeAdDiscardReason.CapacityEvicted), discarded.map { it.reason })
    }

    @Test
    fun `an ad the platform returns after the timeout is discarded on arrival`() = runTest(dispatcher) {
        // Ignores cancellation, so the ad is produced and then dropped at the timeout boundary.
        val gate = CompletableDeferred<Unit>()
        val platform = platform {
            withContext(NonCancellable) { gate.await() }
            filled(FakeAd(1))
        }
        val coordinator = coordinator(platform)

        coordinator.show("a")
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Discarded, finished.single().outcome)
        assertEquals(NativeAdDiscardReason.NotWantedOnArrival, discarded.single().reason)
    }

    @Test
    fun `a failed event binding reports Discarded and one discard`() = runTest(dispatcher) {
        val platform = platform().apply { bindFailure = IllegalStateException("bind") }
        val coordinator = coordinator(platform)

        coordinator.show("a")
        advanceUntilIdle()

        assertEquals(AdRequestOutcome.Discarded, finished.single().outcome)
        assertEquals(NativeAdDiscardReason.NotWantedOnArrival, discarded.single().reason)
    }

    @Test
    fun `a consent refusal reports nothing`() = runTest(dispatcher) {
        val coordinator = coordinator(platform())
        coordinator.show("a")
        canRequest = false // withdrawn before the load job first runs
        advanceUntilIdle()

        assertEquals(emptyList(), signals)
    }

    @Test
    fun `an unshown ad retired on TTL reports Expired`() = runTest(dispatcher) {
        val coordinator = coordinator(platform())
        coordinator.show("a")
        advanceUntilIdle()

        coordinator.tickForTest(2.hours)
        runCurrent()

        val report = discarded.single()
        assertEquals(NativeAdDiscardReason.Expired, report.reason)
        assertTrue(report.discardedAt - report.loadedAt > 1.hours)
    }

    @Test
    fun `an ad that reported an impression is removed without a report`() = runTest(dispatcher) {
        val ad = FakeAd(1)
        val platform = platform { filled(ad) }
        val coordinator = coordinator(platform)
        coordinator.show("a")
        advanceUntilIdle()
        platform.emit(ad, AdEvent.Impression("p"))

        coordinator.closeSession("s")
        advanceUntilIdle()

        assertEquals(listOf(ad), platform.destroyed)
        assertEquals(emptyList(), discarded)
    }

    @Test
    fun `each discarded ad is reported once with why it went`() = runTest(dispatcher) {
        val cases: List<Pair<NativeAdDiscardReason, (NativeAdCoordinatorCore<FakeAd>) -> Unit>> = listOf(
            NativeAdDiscardReason.SlotLeft to { it.show() },
            NativeAdDiscardReason.SessionEnded to { it.closeSession("s") },
            NativeAdDiscardReason.Cleared to { it.clear() },
            NativeAdDiscardReason.MemoryPressure to {
                it.onMemoryPressure(NativeMemoryPressure.Critical)
            },
        )
        cases.forEach { (reason, remove) ->
            signals.clear()
            val coordinator = coordinator(platform())
            coordinator.show("a")
            advanceUntilIdle()

            remove(coordinator)
            coordinator.closeSession("s")
            coordinator.clear()
            advanceUntilIdle()

            assertEquals(listOf(reason), discarded.map { it.reason })
        }
    }

    private class VirtualTimeSource(private val scheduler: TestCoroutineScheduler) : TimeSource {
        override fun markNow(): TimeMark = object : TimeMark {
            private val start = scheduler.currentTime
            override fun elapsedNow(): Duration = (scheduler.currentTime - start).milliseconds
        }
    }
}
