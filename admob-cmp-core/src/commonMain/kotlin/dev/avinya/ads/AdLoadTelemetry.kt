package dev.avinya.ads

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Per-request load telemetry for full-screen formats (interstitial, rewarded, rewarded
 * interstitial and app open) and native ads, plus the loaded ads that were never shown.
 *
 * [AdEvent] reports what happened to an ad. This reports what the SDK asked the ad network for:
 * every request it sent to the Google Mobile Ads SDK, with how long it took and how it ended,
 * every cached full-screen ad that expired without being shown ([CachedAdExpired]), and every
 * native ad destroyed unshown ([NativeAdDiscarded]). Ad networks count such an ad as filled, so
 * these lower the show rate without any other trace.
 *
 * Native loads report [RequestStarted] and [RequestFinished] with `format = AdFormat.Native`, one
 * pair per call to the platform layer. For a `Sequential` placement, a call for one ad is one
 * network request; a call that loads several slots at once sends one request per ad under a single
 * pair. For a `GoogleOnly` placement one pair covers one multi-ad request.
 *
 * A hot stream, like [AdManager.events]: an entry nobody is collecting is dropped.
 *
 * New subtypes may be added in minor releases. Include an `else` branch when you switch on it.
 */
public sealed interface AdLoadTelemetry {
    /** The placement the request or the ad belongs to. */
    public val placementId: String

    /** Its format. */
    public val format: AdFormat

    /**
     * An ad request was sent to the platform SDK. Each retry attempt is its own request.
     *
     * A `load()` answered from the cache, one that waited for another load of the same slot and
     * then found it full, and one refused by the consent gate send nothing and report nothing.
     * A native load refused by the consent gate, or dropped before it reached the platform,
     * reports nothing either.
     */
    public data class RequestStarted(
        override val placementId: String,
        override val format: AdFormat,
        /** Unique for this process; [RequestFinished] carries the same value. */
        val requestId: Long,
        val origin: AdLoadOrigin,
        /** 1 for the first attempt of a load, 2 for its first retry, and so on. */
        val attempt: Int,
    ) : AdLoadTelemetry

    /** How a request ended. Exactly one per [RequestStarted], with the same [requestId]. */
    public data class RequestFinished(
        override val placementId: String,
        override val format: AdFormat,
        val requestId: Long,
        val origin: AdLoadOrigin,
        val attempt: Int,
        val duration: Duration,
        val outcome: AdRequestOutcome,
    ) : AdLoadTelemetry

    /**
     * A cached ad reached its TTL without being shown, and was destroyed. Exactly once per ad.
     *
     * Detected the next time the slot is used — `isReady()`, `availability()`, a load, a show,
     * or `clear()` — so [expiredAt] is the moment it expired, `loadedAt` plus the placement's TTL,
     * not the moment it was noticed. `clear()` and a consent withdrawal report only the ads already
     * past their TTL; the fresh ads they remove are not reported here.
     */
    public data class CachedAdExpired(
        override val placementId: String,
        override val format: AdFormat,
        val loadedAt: Instant,
        val expiredAt: Instant,
        val responseInfo: AdResponseInfo?,
    ) : AdLoadTelemetry

    /**
     * A loaded native ad was destroyed without having reported an impression, click or paid
     * event. At most once per ad.
     *
     * For an ad destroyed as it arrived, [loadedAt] and [discardedAt] are both the moment it was
     * destroyed. Not reported: ads the platform layer destroys itself because the load was
     * cancelled or timed out before it could hand them over.
     */
    public data class NativeAdDiscarded(
        override val placementId: String,
        override val format: AdFormat,
        val loadedAt: Instant,
        val discardedAt: Instant,
        val reason: NativeAdDiscardReason,
        val responseInfo: AdResponseInfo?,
    ) : AdLoadTelemetry
}

/**
 * Why a loaded native ad was destroyed without being shown.
 *
 * New values may be added in minor releases. Include an `else` branch when you switch on it.
 */
public enum class NativeAdDiscardReason {
    /** It reached its TTL, or, kept as a spare, grew too old to be handed to another slot. */
    Expired,

    /** The window no longer wanted the slot that held it. */
    SlotLeft,

    /** Its session was deactivated, closed, or reaped while inactive. */
    SessionEnded,

    /** A memory warning trimmed it. */
    MemoryPressure,

    /** It was removed at the capacity limit to make room for another load. */
    CapacityEvicted,

    /** It was a spare, and the placement already held as many spares as it keeps. */
    SpareLimit,

    /** `NativeAdManager.clear()`, a consent or request-configuration purge, or reuse turned off. */
    Cleared,

    /** It arrived but could not be given to a slot or kept as a spare. */
    NotWantedOnArrival,
}

/**
 * How one ad request ended.
 *
 * New outcomes may be added in minor releases. Include an `else` branch when you switch on it.
 */
public sealed interface AdRequestOutcome {
    /** An ad was loaded and kept. */
    public data class Loaded(val responseInfo: AdResponseInfo?) : AdRequestOutcome

    /** The platform SDK reported a failure. */
    public data class Failed(val error: AdError) : AdRequestOutcome

    /** The placement's `loadTimeout` passed before the platform SDK answered. */
    public data object TimedOut : AdRequestOutcome

    /** The caller, or the native load, was cancelled before the platform SDK answered. */
    public data object Cancelled : AdRequestOutcome

    /**
     * An ad arrived but could not be kept — the cache was already full, the slot was cleared or no
     * longer wanted, or the caller went away as it arrived — and was destroyed.
     */
    public data object Discarded : AdRequestOutcome
}

/**
 * What started an ad request.
 *
 * New origins may be added in minor releases. Include an `else` branch when you switch on it.
 */
public sealed interface AdLoadOrigin {
    /** `load()` called by the app; [tag] comes from an [AdLoadTag] in the calling coroutine. */
    public data class App(val tag: String?) : AdLoadOrigin

    /** `AdCachePolicy.reloadAfterShow` refilling the slot after a show. */
    public data object ReloadAfterShow : AdLoadOrigin

    /** `AppOpenAdCoordinator` at start: `preloadOnStart` or `showOnColdStart`. */
    public data object AppOpenStart : AdLoadOrigin

    /** `AppOpenAdCoordinator` loading after a return to the foreground. */
    public data object AppOpenAfterReturn : AdLoadOrigin

    /**
     * A native session loading for a slot. [visible] is true when the slot was on screen at the
     * time its load was queued, false for a prefetch. A call that loads several slots reports the
     * first of them.
     */
    public data class NativeSlot(val sessionKey: String, val visible: Boolean) : AdLoadOrigin
}

/**
 * Labels the app's own loads in [AdLoadTelemetry], without changing how they are called:
 *
 * ```kotlin
 * withContext(AdLoadTag("cold_start")) { controller.load() }
 * ```
 *
 * The tag is read once per `load()` call and reported as [AdLoadOrigin.App.tag].
 */
public class AdLoadTag(public val value: String) : AbstractCoroutineContextElement(AdLoadTag) {
    /** The [CoroutineContext.Key] of [AdLoadTag]. */
    public companion object Key : CoroutineContext.Key<AdLoadTag>

    override fun toString(): String = "AdLoadTag($value)"
}

/**
 * Load telemetry for this manager's full-screen formats and native ads. See [AdLoadTelemetry].
 *
 * An extension over an internal capability rather than a member, so [AdManager] gains no
 * abstract member. A manager without the capability ([NoOpAdManager], or a custom one) never
 * emits.
 */
public val AdManager.loadTelemetry: SharedFlow<AdLoadTelemetry>
    get() = (this as? LoadTelemetrySource)?.loadTelemetryFlow ?: SilentLoadTelemetry

/** Capability behind [loadTelemetry]. Implemented by the platform managers. */
internal interface LoadTelemetrySource {
    val loadTelemetryFlow: SharedFlow<AdLoadTelemetry>
}

private val SilentLoadTelemetry: SharedFlow<AdLoadTelemetry> =
    MutableSharedFlow<AdLoadTelemetry>().asSharedFlow()
