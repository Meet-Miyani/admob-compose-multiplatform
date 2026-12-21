package dev.avinya.ads.internal

import dev.avinya.ads.AdAttemptResult
import dev.avinya.ads.AdError
import dev.avinya.ads.AdFormat
import dev.avinya.ads.AdLoadOrigin
import dev.avinya.ads.AdLoadTelemetry
import dev.avinya.ads.AdRequestOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One native platform call's open outcome. Touched only by the loading coroutine, so a plain flag
 * is enough to report exactly once.
 */
internal class NativeAdRequest(
    private val placementId: String,
    private val requestId: Long,
    private val origin: AdLoadOrigin,
    private val attempt: Int,
    private val startedAt: TimeMark,
) {
    private var reported = false

    /** The report to send, or null when this call already reported. */
    fun finish(outcome: AdRequestOutcome): AdLoadTelemetry.RequestFinished? {
        if (reported) return null
        reported = true
        return AdLoadTelemetry.RequestFinished(
            placementId, AdFormat.Native, requestId, origin, attempt, startedAt.elapsedNow(), outcome,
        )
    }
}

/**
 * Reports the start of one platform call. Null when the job is already cancelled: the platform call
 * throws before it sends anything. That happens when a slot leaves before this load's first dispatch.
 */
internal suspend fun FullScreenLoadTelemetrySink.startNativeRequest(
    placementId: String,
    sessionKey: String,
    visible: Boolean,
    attempt: Int,
    timeSource: TimeSource,
): NativeAdRequest? {
    if (!currentCoroutineContext().isActive) return null
    val requestId = nextRequestId()
    val origin = AdLoadOrigin.NativeSlot(sessionKey, visible)
    emit(AdLoadTelemetry.RequestStarted(placementId, AdFormat.Native, requestId, origin, attempt))
    return NativeAdRequest(placementId, requestId, origin, attempt, timeSource.markNow())
}

/**
 * Runs one platform call, reporting how it ended unless it answered with ads: whether those were
 * kept is only known once the caller has tried to admit them.
 */
internal suspend fun <T> FullScreenLoadTelemetrySink.requestAds(
    request: NativeAdRequest?,
    load: suspend () -> AdAttemptResult<T>,
): AdAttemptResult<T> {
    val answer = try {
        load()
    } catch (timeout: TimeoutCancellationException) {
        request?.finish(AdRequestOutcome.TimedOut)?.let(emit)
        throw timeout
    } catch (cancelled: CancellationException) {
        request?.finish(AdRequestOutcome.Cancelled)?.let(emit)
        throw cancelled
    } catch (failure: Throwable) {
        AdAttemptResult.Failure(AdError.message(failure.message ?: "Native ad platform load failed unexpectedly."))
    }
    if (answer is AdAttemptResult.Failure) request?.finish(AdRequestOutcome.Failed(answer.error))?.let(emit)
    return answer
}
