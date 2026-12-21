package dev.avinya.ads.nativead

import dev.avinya.ads.AdError
import dev.avinya.ads.AdFormat
import dev.avinya.ads.AdPlacement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow


/**
 * A single feed slot inside a [NativeAdSession].
 *
 * The [key] must be stable for the lifetime of the slot — a feed item is
 * re-keyed by index on every recomposition, so passing an index here will
 * re-load the slot whenever an item is recycled. Stable keys (article id,
 * placement-prefixed slug) are what allow the session to reuse the same
 * loaded ad across detach/reattach, tab changes, and configuration changes.
 *
 * The [placement] must be a [AdFormat.Native] placement. Using a non-native
 * placement with a [NativeAdSession] throws — native sessions are responsible
 * for the platform-specific GMA request shape, and reusing an interstitial
 * placement here would silently produce the wrong ad type.
 */
public data class NativeAdSlot(
    val key: String,
    val placement: AdPlacement,
) {
    init {
        require(key.isNotBlank()) { "NativeAdSlot.key must not be blank." }
        require(placement.format == AdFormat.Native) {
            "NativeAdSlot '${key}' has placement '${placement.id}' with format ${placement.format} " +
                "but NativeAdSession only supports Native placements."
        }
    }
}

/**
 * Snapshot of which slots a [NativeAdSession] should care about right now.
 *
 * The session ranks slots in order: every entry of [visible] first, then
 * [prefetchAhead], then [retainBehind]. Only the first
 * [NativeAdSessionPolicy.maxRetainedAds] ranked slots are admitted for
 * loading; the rest stay [NativeAdSlotState.Empty] until they enter the
 * window.
 *
 * A slot key may appear in more than one band — for example, the same key
 * in both [visible] and [prefetchAhead] as the viewport is updated. The
 * session core dedupes on first occurrence (visible wins over prefetchAhead,
 * which wins over retainBehind) so the consumer can report its raw viewport
 * without pre-collapsing the lists. The window **does** require that any key
 * reported in multiple bands use the same [NativeAdSlot.placement] —
 * reporting the same key with two different placements is a misconfiguration
 * and throws.
 *
 * Use [prefetchAhead] to warm the next item the user is about to scroll
 * into, and [retainBehind] to keep a small ring of recently-visible ads
 * alive for fast scroll-back. The session is free to evict anything outside
 * [visible] when memory pressure arrives.
 */
public data class NativeAdWindow(
    val visible: List<NativeAdSlot>,
    val retainBehind: List<NativeAdSlot> = emptyList(),
    val prefetchAhead: List<NativeAdSlot> = emptyList(),
) {
    init {
        require(visible.none { it.key.isBlank() }) { "NativeAdWindow.visible contains a blank slot key." }
        require(retainBehind.none { it.key.isBlank() }) { "NativeAdWindow.retainBehind contains a blank slot key." }
        require(prefetchAhead.none { it.key.isBlank() }) { "NativeAdWindow.prefetchAhead contains a blank slot key." }
        val seen = mutableMapOf<String, NativeAdSlot>()
        for (band in listOf(visible, prefetchAhead, retainBehind)) {
            for (slot in band) {
                val prior = seen.put(slot.key, slot)
                if (prior != null && prior.placement != slot.placement) {
                    throw IllegalArgumentException(
                        "NativeAdWindow reports slot key '${slot.key}' with two different placements: " +
                            "'${prior.placement.id}' and '${slot.placement.id}'. " +
                            "Reuse the same AdPlacement instance for the same key across viewport updates."
                    )
                }
            }
        }
    }
}

/**
 * State of a single slot inside a [NativeAdSession].
 *
 * The transition graph is governed by the session core, not by callers:
 *
 * - [Empty] — the session is unaware of the slot, the slot has been
 *   fully retired, or it is waiting because consent does not allow ad
 *   requests; it loads once consent does. Compose should render nothing.
 * - [Loading] — a load is in flight. Compose should render a placeholder.
 * - [Ready] — a loaded ad is available but not currently attached to a
 *   renderer. Compose may render the ad; the session will mark the slot
 *   [Mounted] once it observes the attach.
 * - [Mounted] — the ad is attached to a live renderer. It will not be
 *   evicted under any memory policy short of destruction.
 * - [Retained] — the slot has a live ad but it is currently outside the
 *   viewport. The session may evict it under memory pressure.
 * - [Failed] — the last load attempt for this slot failed. The session
 *   will **not** retry while the slot stays in the window, however many
 *   window updates arrive: a viewport reports once per scroll frame, so
 *   retrying on window update alone is a request loop rather than a
 *   retry. The slot is requested again once it leaves the window and
 *   comes back. Retryable transport failures have already been retried,
 *   under the placement's [dev.avinya.ads.AdRetryPolicy], before the
 *   failure ever reaches this state.
 *
 * [Ready], [Mounted], and [Retained] carry the snapshot of [NativeMediaInfo]
 * for the current ad, which Compose uses to lay out the asset region. It
 * may be `null` if the SDK has not yet resolved media for the ad.
 */
public sealed interface NativeAdSlotState {
    public data object Empty : NativeAdSlotState
    public data object Loading : NativeAdSlotState
    public data class Ready(val mediaInfo: NativeMediaInfo?) : NativeAdSlotState
    public data class Mounted(val mediaInfo: NativeMediaInfo?) : NativeAdSlotState
    public data class Retained(val mediaInfo: NativeMediaInfo?) : NativeAdSlotState
    public data class Failed(val error: AdError) : NativeAdSlotState
}

/**
 * Snapshot of a [NativeAdSession]'s slot map.
 *
 * [active] is true between the first [NativeAdSession.updateWindow] call
 * and [NativeAdSession.deactivate] / [NativeAdSession.close]. While inactive,
 * the session retains up to `min(NativeAdMemoryPolicy.inactiveSessionLimit,
 * policy.maxRetainedAds)` ranked anchor ads and discards the rest; the
 * default policy keeps one anchor, so most consumers see a single-record
 * inactive session unless they raise the cap deliberately.
 *
 * [slots] is the live map of slot key to state. The session removes entries
 * for slots that have left the window and have no retained/loaded record,
 * so consumers that key their composables off [slots] will not see unbounded
 * growth as the user scrolls.
 */
public data class NativeAdSessionState(
    val active: Boolean,
    val slots: Map<String, NativeAdSlotState>,
)

/**
 * Process-wide snapshot of the [NativeAdManager].
 *
 * [loadedAds] is the number of native ad objects currently alive in the
 * manager (across all sessions and platforms). [reservedLoads] is the number
 * of in-flight reservations that have not yet been admitted; together they
 * are bounded by [hardLimit] under all races, partial batches, and
 * cancellation. [activeSessions] and [inactiveSessions] report the
 * composition of the session registry.
 */
public data class NativeAdManagerState(
    val loadedAds: Int,
    val reservedLoads: Int,
    val activeSessions: Int,
    val inactiveSessions: Int,
    val hardLimit: Int,
)

/**
 * A named, viewport-aware native-ad session owned by the [NativeAdManager].
 *
 * One session represents one feed (or one screen of feed-shaped content).
 * The session owns the slot map, the priority ranking of [NativeAdWindow]
 * updates, the lifecycle of each slot's [NativeAdSlotState], and the
 * coordination with the manager's global admission governor. The session
 * does **not** own the platform ad object — the manager does — and does
 * **not** own the Compose renderer; it merely publishes state for the
 * renderer to observe.
 *
 * Sessions are obtained from [NativeAdManager.session]. Re-using a [key]
 * returns the existing session, but the [policy] argument is verified on
 * every call: a session that already exists for [key] with a different
 * policy causes [NativeAdManager.session] to throw.
 *
 * Only the app ends a session, with [close] or [NativeAdManager.closeSession].
 * After that, every call on it does nothing, and none of them throws;
 * [NativeAdManager.session] with the same key returns a new session. The SDK
 * never ends a session itself: withdrawn consent destroys its ads but keeps it
 * (see [NativeAdManager]), and a session reaped while inactive resumes on its
 * next [updateWindow] (see [deactivate]).
 *
 * Declared stable in `admob-cmp-compose/compose_compiler_config.conf` (this type is compiled
 * without the Compose plugin and would otherwise carry no stability metadata at all). An
 * implementation must honor that promise: [key] and [policy] never change identity after
 * construction, and every other observable change — slot admission, activation, closure, the
 * ad each slot holds — must be visible only through [state] and [adInfo], `StateFlow`s whose
 * identity never changes. Adding a plain `var` here, or a method whose effect isn't reflected
 * in those flows, would silently break recomposition for anything holding this session across
 * a `remember`.
 */
public interface NativeAdSession {
    /** Stable session key. Identifies the session inside the [NativeAdManager]. */
    public val key: String

    /** Policy this session was created with. Immutable for the session's lifetime. */
    public val policy: NativeAdSessionPolicy

    /** Current slot map and active flag. */
    public val state: StateFlow<NativeAdSessionState>

    /**
     * The native ad in each slot of this session, by slot key: which ad it is, and who served it.
     *
     * A slot has an entry exactly while its state in [state] is [NativeAdSlotState.Ready],
     * [NativeAdSlotState.Mounted] or [NativeAdSlotState.Retained]. A failed slot has none; the
     * mediation chain of its failed request is on [NativeAdSlotState.Failed]'s
     * [dev.avinya.ads.AdError.responseInfo].
     *
     * Follow this flow, not [state], to notice that a slot has a new ad. When a slot's ad expires
     * and an unshown ad kept by [NativeAdManager.reuseUnshownAds] replaces it in the same step,
     * [state] can report an equal `Ready` value and emit nothing; this map always changes,
     * because the new ad has a new [NativeAdInfo.adInstanceId]. It is updated before [state], so
     * it is never older than the state you are handling.
     *
     * With [NativeAdManager.reuseUnshownAds] on, an ad that was never shown can move to a slot
     * of another session and keeps its [NativeAdInfo]. An ad that reached a view never moves.
     *
     * This is state, not a log: an ad that fills a slot and leaves it between two collections may
     * never be seen here. To count every native fill, collect [dev.avinya.ads.AdEvent.Loaded] from
     * [dev.avinya.ads.AdManager.events].
     *
     * Empty before [dev.avinya.ads.AdManager.initialize] succeeds, and the same flow afterwards;
     * empty for good once the session is closed. The map has no defined order. The default
     * implementation, used by implementations of this interface outside this SDK, reports an
     * empty map that never changes.
     */
    public val adInfo: StateFlow<Map<String, NativeAdInfo>>
        get() = NoNativeAdInfo

    /**
     * Reports the new viewport window to the session. The session ranks the
     * contained slots, admits demand for the highest-priority ones under
     * [policy.maxRetainedAds], and starts loading. Calling with the same
     * window repeatedly is a no-op apart from slot-state publication.
     *
     * Reactivates a deactivated session, and resumes one that was reaped while
     * inactive. On a closed session it does nothing and logs a warning once.
     *
     * @throws IllegalArgumentException if the window contains a slot key
     *   that was previously admitted with a different [AdPlacement].
     */
    public fun updateWindow(window: NativeAdWindow)

    /**
     * Marks the session as inactive: the session retains up to
     * `min(NativeAdMemoryPolicy.inactiveSessionLimit, policy.maxRetainedAds)`
     * ranked anchors, preferring mounted and visible slots, falling back to
     * the most recently accessed ready record if there is no visible slot.
     * All other records are retired. Compose typically calls this from a
     * `DisposableEffect` when the host screen leaves composition. The
     * default policy retains a single anchor; consumers that want a wider
     * inactive ring should raise [NativeAdMemoryPolicy.inactiveSessionLimit]
     * deliberately.
     *
     * An inactive session is reaped after
     * [NativeAdMemoryPolicy.inactiveSessionTtl], or sooner when more than
     * [NativeAdMemoryPolicy.maxInactiveSessions] are inactive. Reaping destroys
     * its anchors but keeps the session and every reference to it valid: the
     * next [updateWindow] resumes it with the same [state] and [adInfo], and
     * loads its slots again.
     */
    public fun deactivate()

    /**
     * Retires every record the session owns and removes it from the
     * manager's registry. Idempotent — calling [close] on an already-closed
     * session is a no-op. After [close], [updateWindow], [deactivate] and
     * [close] do nothing; call [NativeAdManager.session] with the same key for
     * a new session.
     */
    public fun close()
}

/**
 * Process-wide native-ad coordinator.
 *
 * The manager owns exactly one admission governor and one set of per-placement
 * load schedulers. It serializes work per placement, reserves capacity before
 * invoking the platform, retries failed loads under the placement's
 * [AdRetryPolicy], enforces the 1-hour native-ad TTL, evicts under memory
 * pressure in the documented order (speculative prefetch → inactive anchor →
 * active retained-behind → active ready-ahead), and reaps inactive sessions
 * after [NativeAdMemoryPolicy.inactiveSessionTtl] (see
 * [NativeAdSession.deactivate]). Mounted ads are never eviction candidates
 * under any policy.
 *
 * Sessions are obtained via [session] and closed via [NativeAdSession.close]
 * or [closeSession]; nothing else closes them. [clear] destroys every ad the
 * manager owns but keeps every session.
 *
 * When consent stops allowing ad requests, or
 * [dev.avinya.ads.updateGlobalRequestConfiguration] changes which ads may be
 * served, the manager destroys every native ad and stops every load, but keeps
 * every session and the slots its window wants. While requests are not
 * allowed those slots stay [NativeAdSlotState.Empty]: nothing is requested and
 * no [dev.avinya.ads.AdEvent.LoadFailed] is reported. Once requests are allowed,
 * the slots in an active session's window load without a new window update.
 */
public interface NativeAdManager {
    /**
     * Memory policy the manager is operating under. Before initialization
     * succeeds, reports the default [NativeAdMemoryPolicy].
     */
    public val policy: NativeAdMemoryPolicy

    /** Live process-wide state snapshot. */
    public val state: StateFlow<NativeAdManagerState>

    /**
     * Returns the session for [key], creating it on first access.
     *
     * Before [dev.avinya.ads.AdManager.initialize] succeeds, returns an inert handle
     * that records its viewport window and materialises once initialization
     * completes.
     *
     * Re-using a key returns the existing session. The [policy] argument is
     * verified on every call: if a session already exists for [key] and the
     * supplied [policy] differs from the one in force, this method throws
     * rather than silently letting the consumer's later call change the
     * session's retention contract under it. Use [closeSession] to free the
     * key before creating a new session with a different policy. A session
     * reaped while inactive is resumed, or, with a different [policy],
     * replaced.
     *
     * @throws IllegalArgumentException if [key] is blank.
     * @throws IllegalStateException if the session registry already holds
     *   [NativeAdMemoryPolicy.maxSessionRecords] live sessions, or if a
     *   session already exists for [key] with a different [policy].
     */
    public fun session(
        key: String,
        policy: NativeAdSessionPolicy = NativeAdSessionPolicy(),
    ): NativeAdSession

    /**
     * Retires every record the session owns and removes it from the
     * registry, as [NativeAdSession.close] does. No-op if no session is
     * registered under [key].
     */
    public fun closeSession(key: String)

    /**
     * Destroys every loaded ad and releases every reservation. Sessions stay
     * open but forget their slots: each loads again on its next window
     * update, so a slot whose window does not change stays empty until then.
     * Safe to call repeatedly. Compose typically calls this from a
     * process-lifecycle effect or a debug reset.
     */
    public fun clear()

    /**
     * Keeps native ads that were loaded but never shown, and gives them to the next slot of the
     * same placement instead of destroying them and requesting a new ad. Off by default.
     *
     * An ad is kept when its slot left the session's window, when its session was deactivated
     * past its retained anchors or closed, or when it finished loading after its slot was
     * cancelled. It is kept only if it never reached a view, never reported an impression, a
     * click or a paid event, and is within the first three quarters of its placement's native
     * TTL. Only a slot whose [dev.avinya.ads.AdPlacement] is equal in every field can use it, so
     * different ad units, or different request options on one unit, never share. At most two ads
     * are kept per placement. They count toward the [NativeAdMemoryPolicy] limits and are the
     * first to go under memory pressure or when other demand needs room. Withdrawn consent, a
     * request configuration change that affects which ads are served, [clear], and turning this
     * off destroy them.
     *
     * This setting governs keeping an ad when nobody is waiting for it. An ad arriving for a slot
     * that no longer wants it (gone, or behind the viewport) is given to a waiting slot of an equal
     * placement whether or not this is on.
     *
     * With this on, a slot can become Ready without passing through Loading, and there are fewer
     * ad requests and load events. It can be set before initialization; the value applies once
     * native ads start. The default implementation, used by custom implementations of this
     * interface, keeps reuse off and ignores the value.
     */
    public var reuseUnshownAds: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") value) {}
}

/** What [NativeAdSession.adInfo] reports for a session that does not publish ads: empty, for good. */
private val NoNativeAdInfo: StateFlow<Map<String, NativeAdInfo>> =
    MutableStateFlow<Map<String, NativeAdInfo>>(emptyMap()).asStateFlow()
