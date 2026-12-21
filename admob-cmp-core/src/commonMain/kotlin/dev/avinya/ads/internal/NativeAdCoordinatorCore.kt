@file:OptIn(dev.avinya.ads.InternalAdMobCmpApi::class)

package dev.avinya.ads.internal

import dev.avinya.ads.AdAttemptResult
import dev.avinya.ads.AdError
import dev.avinya.ads.AdErrorCode
import dev.avinya.ads.AdEvent
import dev.avinya.ads.AdFormat
import dev.avinya.ads.AdLoadTelemetry
import dev.avinya.ads.AdLogger
import dev.avinya.ads.AdPlacement
import dev.avinya.ads.AdRequestOutcome
import dev.avinya.ads.AdResponseInfo
import dev.avinya.ads.NativeAdDiscardReason
import dev.avinya.ads.INTERNAL_LOAD_ERROR_CODE
import dev.avinya.ads.isRetryableLoadFailure
import dev.avinya.ads.retryAdLoad
import dev.avinya.ads.nativead.NativeAdBatching
import dev.avinya.ads.nativead.NativeAdInfo
import dev.avinya.ads.nativead.NativeAdMemoryPolicy
import dev.avinya.ads.nativead.NativeAdSessionPolicy
import dev.avinya.ads.nativead.NativeAdSlotState
import dev.avinya.ads.nativead.NativeAdWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Shared with [NativeAdManagerImpl.dormantHandleLocked], which enforces the same two rules
 * before a coordinator exists yet (see the KDoc there for why). Neither message names a
 * throwing class: whichever of the two call sites throws it, the message must stay correct
 * for both, so it names the session key and the policy fields instead.
 */
internal fun sessionPolicyMismatchMessage(key: String, existingPolicy: NativeAdSessionPolicy): String =
    "Native ad session '$key' already exists with a different policy " +
        "(maxRetainedAds=${existingPolicy.maxRetainedAds}, retainBehind=${existingPolicy.retainBehind}, " +
        "prefetchAhead=${existingPolicy.prefetchAhead}); close the existing session before reusing the " +
        "key with a new policy."

internal fun sessionRegistryFullMessage(maxSessionRecords: Int, key: String): String =
    "Native ad session registry full: maxSessionRecords ($maxSessionRecords) reached; cannot create " +
        "session '$key'."

/** A session's core and the generation that addresses it in [NativeAdCoordinatorCore]. */
internal data class NativeAdSessionBinding(val core: NativeAdSessionCore, val generation: Long)

/** Most spares kept per placement. Google's own NativeAdPreloader buffers two by default. */
internal const val MAX_SPARES_PER_PLACEMENT: Int = 2

/**
 * Process-wide coordinator that drives native-ad loads across every active
 * session, owns placement-level load scheduling, and bridges the
 * platform-specific [NativeAdPlatform] to the public
 * [dev.avinya.ads.nativead.NativeAdManager] / [dev.avinya.ads.nativead.NativeAdSession] surface.
 *
 * **Ownership model.** The coordinator is the **sole owner of every
 * admitted platform ad**. The [NativeAdGovernor] only tracks record ids
 * and reservation counts; the platform-side object lives in the
 * coordinator's [records] map and is destroyed exactly once via
 * [removeRecordLocked] on any of the invalidation paths:
 *  - [closeSession] / [clear] / [onConsentRevoked]
 *  - per-record 1-hour native TTL (the [tickLocked] pass)
 *  - spares past ¾ of their native TTL (the same [tickLocked] pass, via [sweepAgedSparesLocked])
 *  - inactive-session reap at [NativeAdMemoryPolicy.inactiveSessionTtl]
 *  - inactive-session LRU eviction at [NativeAdMemoryPolicy.maxInactiveSessions]
 *
 * **Session lifecycle.** Only the app ends a session, through [closeSession]; a handle's calls on
 * an ended session change nothing. [onConsentRevoked] destroys every ad and stops every load but
 * keeps each session and the slots its window wants. Those slots wait, unrequested, while
 * [canRequestAds] is false, and [onRequestsAllowed] re-offers them. An inactive session reaped by
 * the TTL or the LRU cap is parked, not ended ([parkLocked]): the next window update from any of
 * its handles resumes it.
 *
 * **Generation model.** Each placement has a generation counter. [clear]
 * and [onConsentRevoked] bump every placement's generation. A late
 * platform callback that arrives under an older generation is destroyed
 * on arrival — it never reaches a session. Per-slot generation is owned
 * by [NativeAdSessionCore]; the coordinator threads it through admit /
 * fail callbacks so a stale admit for a since-superseded slot is
 * dropped at the session.
 *
 * **Scheduling.** One [PlacementScheduler] per placement that has ever
 * had demand. The scheduler reserves capacity via the governor (using
 * the **granted** reservation count for the platform.load call, never
 * the originally requested count), serialises per-placement work, and
 * removes itself once it has no records, no reservations, no
 * in-flight work, and no queued requests.
 *
 * **TTL.**
 *  - 1-hour native ad TTL is enforced by [tickLocked] on every public
 *    mutator. Expired records destroy their platform ad, retire the
 *    governor accounting, and submit the [NativeAdSessionCore.expireSlot]
 *    reload demand to the right scheduler.
 *  - The same pass first destroys every spare (unshown-ad reuse) that has
 *    reached ¾ of its native TTL, so no slot is handed an ad too old to
 *    be shown in time.
 *  - Inactive-session TTL is [NativeAdMemoryPolicy.inactiveSessionTtl]
 *    (default 30 minutes). The coordinator tracks the inactive set in
 *    insertion order (LinkedHashMap) so eviction is LRU.
 *  - [NativeAdMemoryPolicy.maxSessionRecords] is the hard cap on
 *    live + inactive sessions; the 65th call to [session] throws. Parked
 *    sessions do not count.
 *
 * **Locking.** One [FullScreenStateLock] per coordinator instance. The
 * lock is held across every mutator; per-placement work is launched on
 * [scope] so platform calls and `platform.destroy` happen outside the
 * lock.
 */
internal class NativeAdCoordinatorCore<A : Any>(
    private val memoryPolicy: NativeAdMemoryPolicy,
    private val platform: NativeAdPlatform<A>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clock: () -> Instant = { Clock.System.now() },
    private val canRequestAds: () -> Boolean = { true },
    private val eventSink: (AdEvent) -> Unit = {},
    reuseUnshownAds: Boolean = false,
    // AdManager.loadTelemetry. Called only with [lock] released.
    private val telemetry: FullScreenLoadTelemetrySink = FullScreenLoadTelemetrySink.None,
    // Clock for request durations. Monotonic, unlike [clock], which is wall time.
    private val requestTimeSource: TimeSource = TimeSource.Monotonic,
) {
    private val lock = FullScreenStateLock()
    private val governor = NativeAdGovernor(memoryPolicy)
    private val sessions = mutableMapOf<String, SessionHolder>()
    private val inactiveOrder = LinkedHashMap<String, Instant>()
    // Inactive sessions reaped by the TTL or the LRU cap, oldest first. They hold no ads and no
    // loads and count toward no limit, but keep their core, flows and generation; see parkLocked.
    // A key is never in both this map and [sessions].
    private val parked = LinkedHashMap<String, SessionHolder>()
    private val schedulers = mutableMapOf<String, PlacementScheduler>()
    // Sole record of every admitted platform ad. Destroyed exactly once.
    private val records = mutableMapOf<NativeAdRecordId, RecordEntry>()
    private val reservationOwners = mutableMapOf<NativeAdRecordId, ReservationOwner>()
    // NativeAdManager.reuseUnshownAds. Off unless the app opts in.
    private var reuseUnshownAds: Boolean = reuseUnshownAds
    // Spares by placement, oldest load first. Every id here is also in [records] with a null
    // owner; removeRecordLocked, the single exit for records, keeps the two in step.
    private val spares = mutableMapOf<AdPlacement, MutableList<NativeAdRecordId>>()
    private var nextSessionGeneration = 1L
    // Test-only override for "now". Production uses the real clock.
    private var testNow: Instant? = null
    private var stateListener: () -> Unit = {}

    /** Which session slot a record fills. */
    private data class SlotOwner(val sessionKey: String, val slotKey: String, val generation: Long) {
        /** True when this is [sessionKey]'s [slotKey], whatever the slot's generation. */
        fun fills(sessionKey: String, slotKey: String): Boolean =
            this.sessionKey == sessionKey && this.slotKey == slotKey
    }

    private inner class RecordEntry(
        val ad: A,
        val placementId: String,
        // Null only for a spare (unshown-ad reuse). Never left pointing at a slot the record no
        // longer fills: an expiry would then clear that slot even though it now holds another ad.
        var owner: SlotOwner?,
        val placement: AdPlacement,
        val mediaInfo: dev.avinya.ads.nativead.NativeMediaInfo?,
        // What NativeAdSession.adInfo publishes for this ad, and the id its events are bound under.
        val info: NativeAdInfo,
        val loadedAt: Instant,
        var rendererId: String? = null,
        // Set the first time a renderer takes the record. A record that reached a view is never a
        // spare: moving it would need every mediation adapter to re-register cleanly, and Google's
        // Meta adapter destroys its ad when a view is untracked.
        var everRendered: Boolean = false,
        // Set by an impression, click or paid event. Showing such an ad again earns nothing.
        var impressed: Boolean = false,
    )

    private inner class SessionHolder(
        val core: NativeAdSessionCore,
        val generation: Long,
        var lastActive: Instant,
        var active: Boolean = true,
    ) {
        fun binding(): NativeAdSessionBinding = NativeAdSessionBinding(core, generation)
    }

    private inner class ReservationOwner(
        val placementId: String,
        val sessionKey: String,
        val slotKey: String,
        val slotGeneration: Long,
        val reservation: NativeAdLoadReservation,
    )

    /** A launched platform load's reservation-to-slot association. */
    private inner class ReservationSlotPair(
        val reservation: NativeAdLoadReservation,
        val entry: SlotDemandEntry,
    ) {
        /**
         * Set when the governor cancelled this reservation (a memory trim, or visible demand at the
         * hard cap). Such a load was taken away to lower the footprint or to make room, so its ad
         * must never come back as a spare: only loads the session abandoned may. Lives on the pair,
         * so it is forgotten with the launch and needs no cleanup.
         */
        var cancelledByGovernor: Boolean = false
    }

    private inner class Effects {
        val destroy = mutableListOf<A>()
        val cancel = mutableListOf<Job>()

        /**
         * Set when this mutation released capacity that some other session could now use.
         *
         * Per-Effects, so it cannot leak into the next public call, and deliberately NOT set
         * by the governor's own eviction-to-make-room path: that frees a permit only to hand
         * it straight to the caller, and re-offering it would let visible slots at the hard
         * cap evict each other in a loop inside one locked section.
         */
        var capacityFreed = false

        /**
         * Load events for [eventSink]. Collected under [lock] and emitted only by [run], so no
         * collector ever runs inside the lock, and every event arrives after the session state
         * it describes has been published.
         */
        val events = mutableListOf<AdEvent>()

        /** Load telemetry, collected under [lock] for the same reason as [events]. */
        val signals = mutableListOf<AdLoadTelemetry>()

        fun run() {
            cancel.distinct().forEach { it.cancel() }
            destroy.distinct().forEach(platform::destroy)
            signals.forEach(telemetry.emit)
            // Platform loads settle asynchronously. Notify only after all work that
            // escaped the coordinator lock, so observers can safely obtain the
            // authoritative governor/session snapshot without lock recursion.
            stateListener()
            events.forEach(eventSink)
        }
    }

    // -----------------------------------------------------------------------
    // Public surface
    // -----------------------------------------------------------------------

    /** Installed once by the public facade; always invoked outside [lock]. */
    fun setStateListener(listener: () -> Unit) {
        stateListener = listener
    }

    fun session(
        key: String,
        policy: NativeAdSessionPolicy = NativeAdSessionPolicy(),
        flows: NativeAdSessionFlows? = null,
    ): NativeAdSessionCore = openSession(key, policy, flows).core

    /**
     * Returns the session for [key], creating it if needed, together with its generation. Read in
     * the same locked section as the session, so a close on another thread cannot leave a caller
     * holding a core without the generation that addresses it.
     */
    fun openSession(
        key: String,
        policy: NativeAdSessionPolicy = NativeAdSessionPolicy(),
        flows: NativeAdSessionFlows? = null,
    ): NativeAdSessionBinding {
        val (binding, effects) = lock.withLock {
            val effects = Effects()
            require(key.isNotBlank()) { "session key must not be blank" }
            tickLocked(effects)
            sessions[key]?.let { holder ->
                // A session key MUST keep one policy for its lifetime; reusing it with a
                // different policy is a programming error, not a reconfiguration.
                if (holder.core.policy != policy) {
                    throw IllegalStateException(sessionPolicyMismatchMessage(key, holder.core.policy))
                }
                holder.lastActive = nowLocked()
                if (!holder.active) {
                    holder.active = true
                    inactiveOrder.remove(key)
                }
                return@withLock holder.binding() to effects
            }
            // A reaped session used to be gone, so its key could be reused with any policy. A
            // parked one keeps that: another policy replaces it instead of throwing.
            parked[key]?.takeIf { it.core.policy != policy }?.let { replaced ->
                parked.remove(key)
                replaced.core.close()
            }
            if (sessions.size >= memoryPolicy.maxSessionRecords) {
                throw IllegalStateException(sessionRegistryFullMessage(memoryPolicy.maxSessionRecords, key))
            }
            parked.remove(key)?.let { holder ->
                sessions[key] = holder
                holder.lastActive = nowLocked()
                holder.active = true
                return@withLock holder.binding() to effects
            }
            val holder = SessionHolder(
                core = NativeAdSessionCore(
                    key,
                    policy,
                    memoryPolicy.inactiveSessionLimit,
                    flows ?: NativeAdSessionFlows(),
                    canRequestAds,
                ),
                generation = nextSessionGeneration++,
                lastActive = nowLocked(),
            )
            sessions[key] = holder
            holder.binding() to effects
        }
        effects.run()
        return binding
    }

    /** Coordinator-issued identity for session-scoped operations, of a live or a parked session. */
    fun sessionGeneration(key: String): Long? = lock.withLock { (sessions[key] ?: parked[key])?.generation }

    private fun currentHolderLocked(key: String, generation: Long): SessionHolder? =
        sessions[key]?.takeIf { it.generation == generation }

    /**
     * Moves the parked session with this generation back into the registry and returns it, or
     * returns null. While the registry is full the session stays parked.
     */
    private fun unparkLocked(key: String, generation: Long): SessionHolder? {
        val holder = parked[key]?.takeIf { it.generation == generation } ?: return null
        if (sessions.size >= memoryPolicy.maxSessionRecords) return null
        parked.remove(key)
        sessions[key] = holder
        return holder
    }

    /**
     * Reaps an inactive session without ending it. Its ads are destroyed, never pooled, as a reap
     * always did; its core, flows and generation are kept, so every handle stays valid and the
     * next window update resumes the session. A handle held by a ViewModel easily outlives the
     * inactive TTL, and ending the session here ended it under that handle.
     *
     * At most [NativeAdMemoryPolicy.maxSessionRecords] stay parked, so an app that opens a key
     * per screen and never closes them cannot grow this without bound; past it the oldest ends.
     */
    private fun parkLocked(key: String, holder: SessionHolder, effects: Effects) {
        applySessionMutationLocked(holder, holder.core.purgeRecords(), effects, NativeAdDiscardReason.SessionEnded)
        schedulers.values.toList().forEach { it.cancelForSessionLocked(key, effects) }
        parked[key] = holder
        while (parked.size > memoryPolicy.maxSessionRecords) {
            val oldest = parked.keys.first()
            parked.remove(oldest)?.core?.close()
        }
    }

    fun closeSession(key: String) {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            closeSessionLocked(key, effects)
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    /** Caller must hold [lock]. Shared by both [closeSession] overloads. */
    private fun closeSessionLocked(key: String, effects: Effects) {
        // A parked session holds no ads and no loads: closing it only ends it for its handles.
        parked.remove(key)?.let { it.core.close(); return }
        val holder = sessions.remove(key) ?: return
        inactiveOrder.remove(key)
        applySessionMutationLocked(holder, holder.core.close(), effects, NativeAdDiscardReason.SessionEnded, poolable = true)
        schedulers.values.toList().forEach { it.cancelForSessionLocked(key, effects) }
        cleanupSchedulersLocked()
    }

    fun closeSession(key: String, sessionGeneration: Long) {
        // Check and remove in ONE critical section. Checking under the lock, releasing it, then
        // closing by key alone let a replacement session created in between be closed instead:
        // the generation check authorised a mutation it did not actually cover, and the
        // consumer's current handle was silently torn down. The sibling generation-scoped
        // overloads (updateWindow, deactivateSession) already do check-and-mutate as one.
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            val known = currentHolderLocked(key, sessionGeneration) ?: parked[key]?.takeIf { it.generation == sessionGeneration }
            if (known == null) return@withLock effects
            closeSessionLocked(key, effects)
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    /**
     * Destroys every ad and stops every load. Sessions stay open but forget their slots, so
     * nothing loads until a session's next window update.
     */
    fun clear() = purgeInventory { it.clear() }

    /**
     * Destroys every ad and stops every load, after consent was withdrawn or the request
     * configuration changed what may be served. Sessions stay open and keep the slots their windows
     * want: those load again at once when requests are still allowed (a configuration change),
     * and otherwise wait for [onRequestsAllowed].
     *
     * Ending the sessions here instead, as this once did, ended them under every handle the app
     * still held, and the next window update from a composed feed then crashed the app. Privacy
     * needs the ads gone; a session's slot keys and policy hold no user data.
     */
    fun onConsentRevoked() = purgeInventory { it.purgeRecords() }

    /**
     * Re-offers the slots that waited while requests were not allowed. Called when consent allows
     * ad requests again, so a slot on screen loads without waiting for its next window update,
     * which an unchanged viewport never sends.
     */
    fun onRequestsAllowed() {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            // Those slots are deferred demand, so the pass that re-offers freed capacity serves them.
            effects.capacityFreed = true
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    /**
     * Shared by [clear] and [onConsentRevoked]. [resetSession] runs after every record and
     * reservation is already gone, so the mutation it returns has nothing left to apply.
     */
    private fun purgeInventory(resetSession: (NativeAdSessionCore) -> Unit) {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            // Bumped first, so whatever a running or cancelled load still returns is destroyed on arrival.
            placementGenBumpAll()
            schedulers.values.toList().forEach { it.purgeLocked(effects) }
            destroyAllRecordsLocked(effects, NativeAdDiscardReason.Cleared)
            sessions.values.forEach { resetSession(it.core) }
            cleanupSchedulersLocked()
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    fun updateWindow(sessionKey: String, window: NativeAdWindow) {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            val holder = sessions[sessionKey]
                ?: parked[sessionKey]?.let { unparkLocked(sessionKey, it.generation) }
                ?: return@withLock effects
            holder.lastActive = nowLocked()
            if (!holder.active) {
                holder.active = true
                inactiveOrder.remove(sessionKey)
            }
            applySessionMutationLocked(holder, holder.core.updateWindow(window), effects, NativeAdDiscardReason.SlotLeft, poolable = true)
            effects
        }
        effects.run()
    }

    /**
     * Applies [window] to the session with this generation, resuming it if it was parked. Returns
     * false, changing nothing, when that session was closed or replaced under the same key, or is
     * parked while the registry is full.
     */
    fun updateWindow(sessionKey: String, sessionGeneration: Long, window: NativeAdWindow): Boolean {
        val (applied, effects) = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            val holder = currentHolderLocked(sessionKey, sessionGeneration)
                ?: unparkLocked(sessionKey, sessionGeneration)
                ?: return@withLock false to effects
            holder.lastActive = nowLocked()
            if (!holder.active) {
                holder.active = true
                inactiveOrder.remove(sessionKey)
            }
            applySessionMutationLocked(holder, holder.core.updateWindow(window), effects, NativeAdDiscardReason.SlotLeft, poolable = true)
            true to effects
        }
        effects.run()
        return applied
    }

    fun setMounted(sessionKey: String, slotKey: String, mounted: Boolean) {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            sessions[sessionKey]?.let { holder ->
                holder.core.recordIdFor(slotKey)?.let { recordId ->
                    applySessionMutationLocked(
                        holder,
                        holder.core.setMounted(slotKey, recordId, mounted),
                        effects,
                        NativeAdDiscardReason.SlotLeft,
                    )
                    governor.setMounted(recordId, mounted)
                }
                holder.lastActive = nowLocked()
            }
            effects
        }
        effects.run()
    }

    fun deactivateSession(sessionKey: String) {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            sessions[sessionKey]?.let { holder ->
                applySessionMutationLocked(holder, holder.core.deactivate(), effects, NativeAdDiscardReason.SessionEnded, poolable = true)
                holder.active = false
                inactiveOrder.remove(sessionKey)
                inactiveOrder[sessionKey] = nowLocked()
                tickLocked(effects)
            }
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    fun deactivateSession(sessionKey: String, sessionGeneration: Long) {
        val effects = lock.withLock {
            val effects = Effects()
            tickLocked(effects)
            currentHolderLocked(sessionKey, sessionGeneration)?.let { holder ->
                applySessionMutationLocked(holder, holder.core.deactivate(), effects, NativeAdDiscardReason.SessionEnded, poolable = true)
                holder.active = false
                inactiveOrder.remove(sessionKey)
                inactiveOrder[sessionKey] = nowLocked()
                tickLocked(effects)
            }
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    fun acquireForRender(
        sessionKey: String,
        sessionGeneration: Long,
        slotKey: String,
        placement: AdPlacement,
        rendererId: String,
    ): NativeAdRenderRecord<A>? = lock.withLock {
        val holder = currentHolderLocked(sessionKey, sessionGeneration) ?: return@withLock null
        val recordId = holder.core.recordIdFor(slotKey) ?: return@withLock null
        val entry = records[recordId] ?: return@withLock null
        val owner = entry.owner ?: return@withLock null
        if (
            !owner.fills(sessionKey, slotKey) ||
            owner.generation != holder.core.slotGenerationFor(slotKey) ||
            entry.placement != placement
        ) {
            return@withLock null
        }
        if (entry.rendererId != null && entry.rendererId != rendererId) return@withLock null
        entry.rendererId = rendererId
        entry.everRendered = true
        applySessionMutationLocked(holder, holder.core.setMounted(slotKey, recordId, true), Effects(), NativeAdDiscardReason.SlotLeft)
        governor.setMounted(recordId, true)
        NativeAdRenderRecord(recordId, entry.info.adInstanceId, entry.ad, entry.mediaInfo)
    }

    fun releaseRenderer(
        sessionKey: String,
        sessionGeneration: Long,
        slotKey: String,
        placement: AdPlacement,
        recordId: NativeAdRecordId,
        rendererId: String,
    ) {
        val effects = lock.withLock {
            val effects = Effects()
            val holder = currentHolderLocked(sessionKey, sessionGeneration) ?: return@withLock effects
            val entry = records[recordId] ?: return@withLock effects
            val owner = entry.owner ?: return@withLock effects
            if (
                !owner.fills(sessionKey, slotKey) ||
                entry.placement != placement ||
                entry.rendererId != rendererId
            ) {
                return@withLock effects
            }
            entry.rendererId = null
            applySessionMutationLocked(holder, holder.core.setMounted(slotKey, recordId, false), effects, NativeAdDiscardReason.SlotLeft)
            governor.setMounted(recordId, false)
            // An unmounted record becomes an eviction candidate, so demand blocked at the hard
            // cap may now be satisfiable.
            effects.capacityFreed = true
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    fun onMemoryPressure(pressure: NativeMemoryPressure) {
        val effects = lock.withLock {
            val effects = Effects()
            val result = governor.trim(pressure)
            // Settle each cancelled reservation directly instead of routing through
            // cancelSlotLocked(). That helper finds what to cancel by re-querying
            // reservationOwners — which this loop has just removed the entry from — so it found
            // nothing, left the pair in activeReservations, and never settled the slot. Every
            // terminal path then rejected the pair via isPairLiveLocked(), so no success,
            // failure or timeout could clear inFlight: the slot showed Loading forever, and
            // reconcileDemands() skips a slot with inFlight set, so even an identical window
            // update could not revive it.
            //
            // cancelSlotLocked() is not simply mis-ordered here: it assumes the session has
            // ALREADY invalidated the slot, which is true for a viewport change and false
            // under memory pressure, where the slot is still desired.
            result.cancelledReservations.forEach(::settleCancelledReservationLocked)
            // freesCapacity = false: a trim exists to LOWER the footprint, so re-offering the
            // capacity it just reclaimed would undo the trim in the same locked section.
            result.retiredRecordIds.forEach {
                removeRecordLocked(it, effects, NativeAdDiscardReason.MemoryPressure, freesCapacity = false)
            }
            effects
        }
        effects.run()
    }

    /**
     * Retires one reservation the governor has already cancelled: drop the ownership entry,
     * drop the scheduler's pair, and settle the slot as deferred so it can be requested again.
     *
     * Deferred rather than failed on purpose — `recordDeferred` leaves `lastError` null, which
     * is what keeps the slot eligible for the next reconciliation. Caller must hold [lock].
     */
    private fun settleCancelledReservationLocked(reservation: NativeAdLoadReservation) {
        val owner = reservationOwners.remove(reservation.id) ?: return
        schedulers[owner.placementId]?.forgetCancelledReservationLocked(reservation)
        sessions[owner.sessionKey]?.core?.recordDeferred(owner.slotKey, owner.slotGeneration)
    }

    fun schedulerCount(): Int = lock.withLock { schedulers.size }

    fun tickForTest(duration: Duration) {
        val effects = lock.withLock {
            val effects = Effects()
            testNow = nowLocked() + duration
            tickLocked(effects)
            effects
        }
        effects.run()
    }

    fun managerState(): dev.avinya.ads.nativead.NativeAdManagerState = lock.withLock {
        val governorState = governor.state()
        dev.avinya.ads.nativead.NativeAdManagerState(
            loadedAds = governorState.loadedRecords,
            reservedLoads = governorState.reservedLoads,
            activeSessions = sessions.values.count { it.active },
            inactiveSessions = sessions.values.count { !it.active },
            hardLimit = governorState.hardLimit,
        )
    }

    /** Turns unshown-ad reuse on or off. Turning it off destroys every spare. */
    fun setReuseUnshownAds(enabled: Boolean) {
        val effects = lock.withLock {
            val effects = Effects()
            reuseUnshownAds = enabled
            if (!enabled) spares.values.flatten().toList().forEach { removeRecordLocked(it, effects, NativeAdDiscardReason.Cleared) }
            reconsiderDeferredLocked(effects)
            effects
        }
        effects.run()
    }

    // -----------------------------------------------------------------------
    // Internal helpers (must be called under `lock`)
    // -----------------------------------------------------------------------

    private fun nowLocked(): Instant = testNow ?: clock()

    private fun tickLocked(effects: Effects = Effects()) {
        val now = nowLocked()

        // Reap inactive sessions past the TTL.
        val inactiveCutoff = now - memoryPolicy.inactiveSessionTtl
        val toReap = inactiveOrder.entries.filter { it.value <= inactiveCutoff }.map { it.key }
        for (key in toReap) {
            val holder = sessions.remove(key) ?: continue
            inactiveOrder.remove(key)
            parkLocked(key, holder, effects)
        }
        // Enforce the LRU cap on inactive sessions.
        while (inactiveOrder.size > memoryPolicy.maxInactiveSessions) {
            val oldest = inactiveOrder.entries.firstOrNull()?.key ?: break
            val holder = sessions.remove(oldest) ?: break
            inactiveOrder.remove(oldest)
            parkLocked(oldest, holder, effects)
        }

        sweepAgedSparesLocked(now, effects)

        // Expire records past the 1-hour native-ad TTL.
        val expiredRecordIds = records.entries
            .filter { (_, meta) -> meta.loadedAt <= now - meta.placement.cachePolicy.expirationPolicy.nativeTtl }
            .map { (id, _) -> id }
            .toList()
        for (recordId in expiredRecordIds) {
            val entry = records[recordId] ?: continue
            val owner = entry.owner
            val holder = owner?.let { sessions[it.sessionKey] }
            val demand = owner?.let { holder?.core?.expireSlot(it.slotKey) }
            removeRecordLocked(recordId, effects, NativeAdDiscardReason.Expired)
            // The reload demand is submitted to the right placement
            // scheduler so the platform call is reissued.
            if (holder != null && demand != null && demand.demands.isNotEmpty()) {
                applySessionMutationLocked(holder, demand, effects, NativeAdDiscardReason.Expired)
            }
        }
    }

    /** Spares past their reuse cutoff can no longer be handed out. */
    private fun sweepAgedSparesLocked(now: Instant, effects: Effects) {
        spares.values.flatten().filter { now >= usableUntil(records.getValue(it)) }
            .forEach { removeRecordLocked(it, effects, NativeAdDiscardReason.Expired) }
    }

    private fun applySessionMutationLocked(
        holder: SessionHolder,
        mutation: NativeAdSessionMutation,
        effects: Effects,
        // Why the ads in [mutation] are being let go.
        reason: NativeAdDiscardReason,
        // True only where a session lets go of a slot it no longer needs: a window change, a
        // deactivation, or the app closing it. Expiry, reaping, purges and renderer release stay false.
        poolable: Boolean = false,
    ) {
        mutation.invalidateLoads.forEach { invalidation ->
            schedulers.values.toList().forEach { scheduler ->
                scheduler.cancelSlotLocked(holder.core.key, invalidation, effects)
            }
        }
        mutation.reclassifications.forEach { governor.reclassify(it.recordId, it.priority) }
        mutation.retireRecordIds.forEach { retireLocked(it, effects, reason, poolable) }
        submitDemand(holder, mutation, effects)
        // After the demand, so a slot this same mutation asked for counts as waiting. On every
        // mutation: the last waiting slot can fall behind the viewport without invalidating anything.
        schedulers.values.forEach { it.cancelUnwantedLoadLocked(effects) }
    }

    private fun submitDemand(holder: SessionHolder, demand: NativeAdSessionMutation, effects: Effects) {
        if (demand.demands.isEmpty()) return
        val unmet = demand.demands.filterNot { adoptSpareLocked(holder, it, effects) }
        if (unmet.isEmpty()) return
        val byPlacement = unmet.groupBy { it.placement.id }
        for ((placementId, entries) in byPlacement) {
            val scheduler = schedulers.getOrPut(placementId) { PlacementScheduler(placementId) }
            scheduler.submit(holder, entries, effects)
        }
    }

    private fun placementGenBumpAll() {
        if (schedulers.isEmpty()) return
        for (placementId in schedulers.keys.toList()) {
            schedulers[placementId]?.bumpGeneration()
        }
    }

    /**
     * Destroy every record the holder currently owns, then remove the
     * corresponding metadata. Called from [clear], [onConsentRevoked],
     * and the inactive-session reap path in [tickLocked].
     */
    private fun destroyAllRecordsLocked(effects: Effects, reason: NativeAdDiscardReason) {
        records.keys.toList().forEach { removeRecordLocked(it, effects, reason) }
    }

    /** A spare may be handed out only during the first three quarters of its TTL, so it can still be shown in time. */
    private fun usableUntil(record: RecordEntry): Instant =
        record.loadedAt + record.placement.cachePolicy.expirationPolicy.nativeTtl * 3 / 4

    /**
     * Retires a record its session let go of. With reuse on, an ad that never reached a view,
     * never reported an impression, click or paid event, and is young enough becomes a spare for
     * its placement. Anything else is destroyed as before.
     */
    private fun retireLocked(
        recordId: NativeAdRecordId,
        effects: Effects,
        reason: NativeAdDiscardReason,
        poolable: Boolean,
    ) {
        val record = records[recordId] ?: return
        if (poolable && isPoolableLocked(record)) {
            poolLocked(recordId, record, effects)
        } else {
            removeRecordLocked(recordId, effects, reason)
        }
    }

    /** Reuse is on, and [record] never reached a view, never reported engagement, and is young enough. */
    private fun isPoolableLocked(record: RecordEntry): Boolean =
        reuseUnshownAds && !record.everRendered && !record.impressed && nowLocked() < usableUntil(record)

    /** Makes [record] a spare for its placement. The caller has already detached it from its slot. */
    private fun poolLocked(recordId: NativeAdRecordId, record: RecordEntry, effects: Effects) {
        record.owner = null
        record.rendererId = null
        governor.reclassify(recordId, NativeAdPriority.Spare)
        val pool = spares.getOrPut(record.placement) { mutableListOf() }
        pool += recordId
        pool.sortBy { records.getValue(it).loadedAt }
        AdLogger.d("Native spare kept. placement=${record.placementId} spares=${pool.size}")
        while (pool.size > MAX_SPARES_PER_PLACEMENT) {
            removeRecordLocked(pool.first(), effects, NativeAdDiscardReason.SpareLimit)
        }
        // A new spare is supply that deferred demand can adopt, and speculative demand may evict it
        // to make room, so it must wake reconsiderDeferredLocked like any freed capacity.
        effects.capacityFreed = true
    }

    /**
     * Gives [entry]'s slot the oldest usable spare of an identical placement instead of a new
     * request. Returns false when there is none, or when the session no longer wants the slot.
     */
    private fun adoptSpareLocked(holder: SessionHolder, entry: SlotDemandEntry, effects: Effects): Boolean {
        if (!reuseUnshownAds) return false
        val now = nowLocked()
        // Drop spares too old to be shown in time, and any that reported an impression, click or
        // paid event while kept: showing those again earns nothing.
        spares[entry.placement]?.filter { val record = records.getValue(it); record.impressed || now >= usableUntil(record) }
            ?.forEach { removeRecordLocked(it, effects, NativeAdDiscardReason.Expired) }
        val recordId = spares[entry.placement]?.firstOrNull() ?: return false
        val record = records.getValue(recordId)
        if (!holder.core.recordAdmitted(entry.key, recordId, record.mediaInfo, record.info, entry.generation)) return false
        spares[entry.placement]?.let { pool ->
            pool.remove(recordId)
            if (pool.isEmpty()) spares.remove(entry.placement)
        }
        record.owner = SlotOwner(holder.core.key, entry.key, entry.generation)
        governor.reclassify(recordId, entry.admittedPriority)
        governor.touch(recordId)
        AdLogger.d("Native spare adopted. placement=${record.placementId} slot=${entry.key}")
        return true
    }

    /**
     * Destroy and remove the records for [retiredRecordIds] belonging
     * to [sessionKey]. Safe to call when the records are not present
     * (e.g. an already-reaped record). Used by [closeSession] and the
     * inactive-session reap path.
     */
    private fun removeRecordLocked(
        recordId: NativeAdRecordId,
        effects: Effects,
        reason: NativeAdDiscardReason,
        freesCapacity: Boolean = true,
    ) {
        val entry = records.remove(recordId) ?: return
        if (!entry.impressed) {
            val response = entry.info.responseInfo
            effects.signals += discardSignal(entry.placementId, entry.loadedAt, nowLocked(), reason, response)
        }
        if (entry.owner == null) {
            spares[entry.placement]?.let { pool ->
                pool.remove(recordId)
                if (pool.isEmpty()) spares.remove(entry.placement)
            }
            AdLogger.d("Native spare dropped. placement=${entry.placementId}")
        }
        entry.rendererId = null
        entry.owner?.let { sessions[it.sessionKey]?.core?.recordEvicted(it.slotKey, recordId) }
        schedulers[entry.placementId]?.activeRecordIds?.remove(recordId)
        governor.retire(recordId)
        effects.destroy += entry.ad
        // A retired record returns a permit to the governor. The one caller that passes false
        // is the governor's own evict-to-make-room decision, whose permit is already spoken
        // for by the reservation that triggered it.
        if (freesCapacity) effects.capacityFreed = true
        cleanupSchedulersLocked()
    }

    private fun discardSignal(
        placementId: String,
        loadedAt: Instant,
        discardedAt: Instant,
        reason: NativeAdDiscardReason,
        responseInfo: AdResponseInfo?,
    ) = AdLoadTelemetry.NativeAdDiscarded(placementId, AdFormat.Native, loadedAt, discardedAt, reason, responseInfo)

    /** The report for an ad that arrived and is destroyed without ever becoming a record. */
    private fun discardedOnArrival(placement: AdPlacement, ad: A, now: Instant) = discardSignal(
        placement.id, now, now, NativeAdDiscardReason.NotWantedOnArrival, platform.responseInfo(ad),
    )

    private fun destroyOnArrivalLocked(placement: AdPlacement, ad: A, effects: Effects) {
        effects.signals += discardedOnArrival(placement, ad, nowLocked())
        effects.destroy += ad
    }

    private fun cleanupSchedulersLocked() {
        schedulers.entries.removeAll { (_, scheduler) -> scheduler.isIdleLocked() }
    }

    /**
     * Offers freed capacity to demand that was previously denied it.
     *
     * Without this, a slot denied a reservation was marked deferred and simply dropped: the
     * governor knew capacity had since been released and the session still wanted the slot,
     * but nothing connected the two. A scrolling feed hid it, because every scroll republishes
     * a window and re-drives demand — a single inline slot does not. `rememberNativeAdSlotSession`
     * updates its window exactly once, so such a slot stayed Empty for the whole life of the
     * screen with no error and no retry.
     *
     * Runs once per public mutation, after the mutation itself, and only when that mutation
     * actually freed something. The `capacityFreed` flag is cleared first so demand submitted
     * from inside the pass — which can itself retire records — cannot re-enter it. Caller must
     * hold [lock].
     */
    private fun reconsiderDeferredLocked(effects: Effects) {
        if (!effects.capacityFreed) return
        effects.capacityFreed = false
        sessions.values.filter { it.active }.toList().forEach { holder ->
            submitDemand(holder, holder.core.reconsiderDeferred(), effects)
        }
    }

    /** Platform callbacks are accepted only while their owned record is current. */
    private fun routeEvent(recordId: NativeAdRecordId, instanceId: String, event: AdEvent) {
        val current = lock.withLock {
            val entry = records[recordId]?.takeIf { it.info.adInstanceId == instanceId }
            if (entry != null && event.marksEngagement()) {
                entry.impressed = true
            }
            entry != null
        }
        if (current) eventSink(event)
    }

    /** An impression, click or paid event: after one, showing the ad again earns nothing. */
    private fun AdEvent.marksEngagement(): Boolean =
        this is AdEvent.Impression || this is AdEvent.Clicked || this is AdEvent.Paid

    private inner class PlacementScheduler(val placementId: String) {
        private val queue = mutableListOf<Batch>()
        private var currentJob: Job? = null
        // True while startNextLocked runs. Between taking the batch off the queue and setting
        // currentJob, a governor reserve can retire a spare, whose removeRecordLocked runs
        // cleanupSchedulersLocked; this scheduler then looks idle and would be dropped, leaving
        // its load running detached from every purge and from schedulerCount().
        private var starting = false
        // The running load's placement, and whether every slot it was loading for has left.
        private var launchedPlacement: AdPlacement? = null
        private var launchedSlotsLeft = false
        val activeRecordIds = mutableSetOf<NativeAdRecordId>()
        private val activeReservations = mutableListOf<ReservationSlotPair>()
        private var generation: Long = 0L

        private inner class Batch(val holder: SessionHolder, val entries: List<SlotDemandEntry>)

        /** A queued entry whose slot still wants an ad, with what it wants now. */
        private inner class Waiting(val batch: Batch, val entry: SlotDemandEntry, val demand: LiveDemand)

        fun submit(holder: SessionHolder, entries: List<SlotDemandEntry>, effects: Effects) {
            queue.add(Batch(holder, entries))
            if (currentJob == null) startNextLocked(effects)
        }

        /**
         * Drops the queue, releases every reservation, and cancels the running load, so the next
         * demand starts at once instead of queuing behind a load whose ad is destroyed on arrival.
         * The caller has already bumped [generation].
         */
        fun purgeLocked(effects: Effects) {
            queue.clear()
            releaseReservationsLocked(effects)
            currentJob?.let(effects.cancel::add)
        }

        fun cancelForSessionLocked(sessionKey: String, effects: Effects) {
            val it = queue.iterator()
            while (it.hasNext()) {
                if (it.next().holder.core.key == sessionKey) it.remove()
            }
            // We do not cancel an in-flight load here: the late result is
            // still subject to the generation check.
            processNextOrCleanupLocked(effects)
        }

        fun bumpGeneration() {
            generation++
        }

        /**
         * Drops a reservation this scheduler launched that the governor cancelled, without
         * touching the queue, and marks its pair so a late ad for it is destroyed, never kept.
         */
        fun forgetCancelledReservationLocked(reservation: NativeAdLoadReservation) {
            activeReservations.filter { it.reservation === reservation }.forEach { it.cancelledByGovernor = true }
            activeReservations.removeAll { it.reservation === reservation }
        }

        fun cancelSlotLocked(sessionKey: String, invalidation: SlotGeneration, effects: Effects) {
            // Demand is queued per window update and grouped by placement only, so a queued Batch
            // holds several slots, and may hold slots from a session that shares a slot key and
            // generation with another (`generation` is a PER-SESSION counter). So the queue is
            // rebuilt entry by entry, scoped to the session, and emptied batches are dropped.
            val surviving = mutableListOf<Batch>()
            queue.forEach { batch ->
                if (batch.holder.core.key != sessionKey) {
                    surviving += batch
                    return@forEach
                }
                val (invalidated, live) = batch.entries.partition { entry ->
                    entry.key == invalidation.slotKey && entry.generation == invalidation.generation
                }
                invalidated.forEach { batch.holder.core.recordDeferred(it.key, it.generation) }
                if (live.isNotEmpty()) surviving += Batch(batch.holder, live)
            }
            queue.clear()
            queue.addAll(surviving)
            // `reservationOwners` is shared by every placement's scheduler, and the coordinator
            // broadcasts each invalidation to all of them. Without the placement check, the first
            // scheduler visited claimed and released another placement's owner. That placement
            // then saw no owners and never cancelled its unwanted load, which ran to completion
            // only for its ad to be destroyed on arrival.
            val owners = reservationOwners.values.filter {
                it.placementId == placementId &&
                    it.sessionKey == sessionKey &&
                    it.slotKey == invalidation.slotKey &&
                    it.slotGeneration == invalidation.generation
            }
            owners.forEach { owner ->
                reservationOwners.remove(owner.reservation.id)
                activeReservations.removeAll { it.reservation === owner.reservation }
                governor.releaseReservation(owner.reservation)
            }
            // The dropped slot has left `activeReservations`, so it no longer binds on arrival
            // (isPairLiveLocked). Whether its load is still worth running is decided by
            // cancelUnwantedLoadLocked, once this mutation has queued its own demand.
            if (owners.isNotEmpty() && activeReservations.isEmpty()) launchedSlotsLeft = true
            processNextOrCleanupLocked(effects)
        }

        /**
         * Cancels the running load once a slot left it and nothing can use its ad: no slot it was
         * loading for is left, no slot of the same placement is waiting to take the ad
         * ([handOffLocked]), and reuse is off, so it cannot be kept. A Sequential load is for one
         * slot. A Google-only load covers up to five and keeps running while any of them is wanted;
         * nothing is handed over for it. Cancelling does not stop the network request; it only
         * guarantees the ad is thrown away.
         */
        fun cancelUnwantedLoadLocked(effects: Effects) {
            if (!launchedSlotsLeft || reuseUnshownAds || activeReservations.isNotEmpty()) return
            if (launchedPlacement?.let(::mostUrgentWaitingLocked) != null) return
            currentJob?.let(effects.cancel::add)
        }

        private fun startNextLocked(effects: Effects) {
            val wasStarting = starting
            starting = true
            try {
                launchNextLocked(effects)
            } finally {
                starting = wasStarting
            }
        }

        /**
         * Takes what to load next off the queue, reserves for it, and launches its load. That is one
         * slot for a Sequential placement and one chunk for a Google-only one; see [takeNextLocked].
         * Only [startNextLocked] calls this.
         */
        private fun launchNextLocked(effects: Effects) {
            val requested = takeNextLocked()
            if (requested == null) {
                processNextOrCleanupLocked(effects)
                return
            }
            val candidateEntries = requested.entries
            val grantedPairs = reserveLocked(requested.holder, candidateEntries, effects)
            val genAtSubmit = generation
            val placement = candidateEntries.first().placement
            // Load the **granted** count, not the original demand. When
            // the governor could only reserve some of the requested
            // permits (visible demand at the hard cap with no eviction
            // room), the platform only sees the granted size — never
            // zero, because reserve with allowPartial=true still
            // surfaces whatever fit.
            val grantedCount = grantedPairs.size
            if (grantedCount == 0) {
                processNextOrCleanupLocked(effects)
                return
            }
            // This call's own grants, not the whole activeReservations list. Result binding is
            // positional against grantedCount, so any pair lingering from an earlier launch would
            // shift the ad-to-slot mapping. Serialisation via currentJob keeps the two equal today,
            // which made that an invariant held by accident; deriving it here makes it structural.
            // Replaced when the arriving ad is handed to another slot (handOffLocked); everything
            // after that, including every terminal handler, settles the new pair.
            var launchedPairs = grantedPairs.toList()
            launchedPlacement = placement
            launchedSlotsLeft = false
            // ATOMIC, not the default start. cancelSlotLocked() can cancel this job before its
            // first dispatch — a viewport change in the same frame that submitted it — and a
            // DEFAULT-start coroutine cancelled before it starts never runs its body at all.
            // handleCancelled() therefore never ran and `currentJob` was never cleared, so
            // submit(), processNextOrCleanupLocked() and isIdleLocked() all treated this
            // placement as permanently busy: every later demand for it sat at Loading for the
            // rest of the process. ATOMIC guarantees the body starts, hits its first
            // suspension, and settles through handleCancelled().
            @OptIn(DelicateCoroutinesApi::class)
            currentJob = scope.launch(start = CoroutineStart.ATOMIC) {
                // Outside the cancellable boundaries below. This job runs on the coordinator's
                // own dispatcher while every platform load hops to Main, so EVERY native load
                // crosses a real thread boundary on the way back — the case withContext's
                // prompt-cancellation guarantee discards, silently and with no cleanup hook.
                // withTimeoutOrNull can likewise return null with the batch already produced.
                val undelivered = UndeliveredLoad<NativeAdPlatformBatch<A>>()
                // Spare-priority permits for ads whose slots were cancelled while they loaded, by
                // batch index. Every exit below consumes or releases them.
                var sparePermits = emptyMap<Int, NativeAdLoadReservation>()
                // The latest platform call's telemetry. Every call reports exactly one outcome.
                var request: NativeAdRequest? = null
                var requests = 0
                try {
                    var attempted = false
                    val result = withTimeoutOrNull(placement.timeoutPolicy.loadTimeout) {
                        retryAdLoad(placement.retryPolicy, { it.isRetryableLoadFailure() }) {
                            if (!canRequestAds()) AdAttemptResult.Failure(AdError.consentRequired())
                            else if (attempted && !isGenerationCurrent(genAtSubmit)) AdAttemptResult.Failure(AdError.message("Native ad load was invalidated."))
                            else if (attempted && isLaunchAbandoned(launchedPairs)) AdAttemptResult.Failure(AdError.message("Native ad load was abandoned."))
                            else {
                                attempted = true
                                val started = telemetry.startNativeRequest(
                                    placementId,
                                    requested.holder.core.key,
                                    visible = launchedPairs.first().entry.demandClass == NativeAdDemandClass.Visible,
                                    attempt = ++requests,
                                    timeSource = requestTimeSource,
                                )
                                request = started
                                telemetry.requestAds(started) {
                                    undelivered.capture(platform.load(placement, grantedCount, genAtSubmit))
                                }
                            }
                        }
                    } ?: AdAttemptResult.Failure(AdError.message("Native ad load timed out after ${placement.timeoutPolicy.loadTimeout}."))
                    if (result is AdAttemptResult.Success) {
                        // Delivered: handleSuccess / handleBindingFailure own every ad in this
                        // batch from here, and both destroy what they do not admit.
                        undelivered.take()
                        try {
                            val handOff = Effects()
                            val liveAtBinding = lock.withLock {
                                launchedPairs = handOffLocked(launchedPairs, result.value.ads.size, genAtSubmit, handOff)
                                launchedPairs.map(::isPairLiveLocked).also { live ->
                                    sparePermits = sparePermitsLocked(launchedPairs, live, result.value.ads.size, genAtSubmit)
                                }
                            }
                            handOff.run()
                            launchedPairs.forEachIndexed { index, pair ->
                                val ad = result.value.ads.getOrNull(index) ?: return@forEachIndexed
                                // A live pair binds under its own reservation. A cancelled one binds
                                // only when it got a spare permit, under that permit's id.
                                val recordId = if (liveAtBinding[index]) {
                                    pair.reservation.id
                                } else {
                                    sparePermits[index]?.id ?: return@forEachIndexed
                                }
                                val instanceId = recordId.adInstanceId
                                platform.bindEvents(ad, instanceId) { event -> routeEvent(recordId, instanceId, event) }
                            }
                        } catch (failure: Throwable) {
                            // A cancel decided before the ad was handed on is not a binding fault:
                            // handleCancelled re-queues the slot that just took it instead of failing it.
                            // The job is read once: a cancel landing after this belongs to
                            // handleBindingFailure, which destroys the ads itself.
                            if (!currentCoroutineContext().isActive) {
                                undelivered.capture(result)
                                currentCoroutineContext().ensureActive()
                            }
                            handleBindingFailure(launchedPairs, genAtSubmit, result.value.ads, failure, sparePermits.values)
                            return@launch
                        }
                    }
                    handleResult(launchedPairs, genAtSubmit, result, sparePermits, request)
                } catch (cancelled: CancellationException) {
                    handleCancelled(launchedPairs, genAtSubmit, sparePermits.values)
                    throw cancelled
                } finally {
                    // A batch the platform produced that no terminal path received. Destroyed
                    // here because nothing else holds it: the governor counts permits, not
                    // platform objects, so an undestroyed batch is a pure leak that also keeps
                    // its ads registered in the platform's placement map.
                    undelivered.take()?.ads?.forEach { ad ->
                        val report = discardedOnArrival(placement, ad, clock())
                        platform.destroy(ad)
                        telemetry.emit(report)
                    }
                    // Still open only for a call that answered with ads none of which were kept.
                    request?.finish(AdRequestOutcome.Discarded)?.let(telemetry.emit)
                }
            }
        }

        /**
         * Removes and returns what the next load carries, or null when nothing queued still wants one.
         *
         * A queue headed by a Google-only batch gives up to five of its entries, one multi-ad
         * request; the rest goes back to the head. Otherwise one request serves one slot: the most
         * urgent waiting one. Slots that no longer want a load, or are now behind the viewport, are
         * deferred here.
         */
        private fun takeNextLocked(): Batch? {
            if (queue.first().entries.first().placement.isGoogleOnly()) {
                val requested = queue.removeAt(0)
                val chunk = requested.entries.take(5)
                if (chunk.size < requested.entries.size) {
                    queue.add(0, Batch(requested.holder, requested.entries.drop(chunk.size)))
                }
                return Batch(requested.holder, chunk)
            }
            val pruned = queue.mapNotNull { batch ->
                val entries = batch.entries.filter { entry ->
                    // A Google-only placement sharing this id waits for its own turn at the head.
                    val kept = entry.placement.isGoogleOnly() || waitingDemand(batch.holder, entry) != null
                    if (!kept) batch.holder.core.recordDeferred(entry.key, entry.generation)
                    kept
                }
                if (entries.isEmpty()) null else Batch(batch.holder, entries)
            }
            queue.clear()
            queue.addAll(pruned)
            val next = mostUrgentWaitingLocked() ?: return null
            return Batch(next.batch.holder, listOf(takeLocked(next)))
        }

        /** What [entry]'s slot wants now, or null when it wants no load or is behind the viewport. */
        private fun waitingDemand(holder: SessionHolder, entry: SlotDemandEntry): LiveDemand? =
            holder.core.liveDemand(entry.key, entry.generation)?.takeIf { it.band != NativeAdBand.RetainBehind }

        /**
         * The most urgent queued slot as its session stands now, not as it stood when it was
         * demanded: on screen before prefetch, then the lower viewport rank, then the older demand.
         * Only slots of exactly [placement] when given; never a Google-only one. Changes nothing.
         */
        private fun mostUrgentWaitingLocked(placement: AdPlacement? = null): Waiting? {
            var best: Waiting? = null
            queue.forEach { batch ->
                batch.entries.forEach entries@{ entry ->
                    if (entry.placement.isGoogleOnly() || (placement != null && entry.placement != placement)) {
                        return@entries
                    }
                    val demand = waitingDemand(batch.holder, entry) ?: return@entries
                    val current = best
                    if (current == null || demand.isMoreUrgentThan(current.demand)) best = Waiting(batch, entry, demand)
                }
            }
            return best
        }

        /** Takes [waiting]'s entry off the queue, carrying what its slot wants now. */
        private fun takeLocked(waiting: Waiting): SlotDemandEntry {
            val index = queue.indexOf(waiting.batch)
            val rest = waiting.batch.entries - waiting.entry
            if (rest.isEmpty()) queue.removeAt(index) else queue[index] = Batch(waiting.batch.holder, rest)
            return waiting.entry.copy(
                band = waiting.demand.band,
                demandClass = waiting.demand.demandClass,
                admittedPriority = waiting.demand.priority,
            )
        }

        /**
         * The pairs an arriving load settles. Only a Sequential load of the current generation that
         * answered with an ad is rerouted; anything else keeps the pairs it launched with.
         */
        private fun handOffLocked(
            launchedPairs: List<ReservationSlotPair>,
            adCount: Int,
            submittedGen: Long,
            effects: Effects,
        ): List<ReservationSlotPair> {
            if (adCount == 0 || generation != submittedGen) return launchedPairs
            if (launchedPairs.first().entry.placement.isGoogleOnly()) return launchedPairs
            return listOf(handOffLocked(launchedPairs.single(), effects))
        }

        /**
         * Chooses the slot an arriving Sequential ad is bound for, the one most likely to show it
         * now, and returns that slot's pair. Its own slot keeps it unless that slot has left or is
         * behind the viewport and another slot of the same placement is waiting. This is routing,
         * not keeping, so it does not depend on reuseUnshownAds.
         *
         * A slot behind the viewport passes its permit on, so one ad never holds two. A slot that
         * left had its permit released already, so the waiting slot asks the governor for its own;
         * refused, it stays queued for its own request and the ad goes the way it did before.
         */
        private fun handOffLocked(pair: ReservationSlotPair, effects: Effects): ReservationSlotPair {
            val owner = reservationOwners[pair.reservation.id]?.takeIf { isPairLiveLocked(pair) }
            val ownDemand = owner?.let { sessions[it.sessionKey]?.core?.liveDemand(it.slotKey, it.slotGeneration) }
            if (owner != null && ownDemand?.band != NativeAdBand.RetainBehind) return pair
            val waiting = mostUrgentWaitingLocked(pair.entry.placement) ?: return pair
            val reservation = if (owner != null) {
                activeReservations.remove(pair)
                sessions[owner.sessionKey]?.core?.recordDeferred(owner.slotKey, owner.slotGeneration)
                pair.reservation
            } else {
                reservePermitLocked(waiting.demand.demandClass, waiting.demand.priority, effects) ?: return pair
            }
            val entry = takeLocked(waiting)
            AdLogger.d("Native ad handed to a waiting slot. placement=$placementId from=${pair.entry.key} to=${entry.key}")
            return registerLocked(waiting.batch.holder, entry, reservation)
        }

        private fun AdPlacement.isGoogleOnly(): Boolean = nativeOptions.batching == NativeAdBatching.GoogleOnly

        private fun LiveDemand.isMoreUrgentThan(other: LiveDemand): Boolean =
            if (demandClass != other.demandClass) demandClass == NativeAdDemandClass.Visible
            else viewportRank < other.viewportRank

        /**
         * Reserves a permit for each entry and records its pair, adopting a spare instead where one
         * fits. Returns this call's own grants; a denied entry is settled as deferred.
         */
        private fun reserveLocked(
            holder: SessionHolder,
            entries: List<SlotDemandEntry>,
            effects: Effects,
        ): List<ReservationSlotPair> {
            val grantedPairs = mutableListOf<ReservationSlotPair>()
            entries.forEach { entry ->
                // A spare may have landed while this slot waited, such as a late arrival from the
                // load ahead of it. Adopting it here saves a request.
                if (adoptSpareLocked(holder, entry, effects)) return@forEach
                val reservation = reservePermitLocked(entry.demandClass, entry.admittedPriority, effects)
                if (reservation == null) {
                    holder.core.recordDeferred(entry.key, entry.generation)
                } else {
                    grantedPairs += registerLocked(holder, entry, reservation)
                }
            }
            return grantedPairs
        }

        /** One permit from the governor, settling whatever it evicted or cancelled to grant it. */
        private fun reservePermitLocked(
            demandClass: NativeAdDemandClass,
            priority: NativeAdPriority,
            effects: Effects,
        ): NativeAdLoadReservation? {
            val decision = governor.reserve(demandClass, priority, count = 1, allowPartial = false)
            // Consume both retired records and cancelled reservations from the decision — they are
            // the platform objects / permits the prior call already accounted for.
            decision.retiredRecordIds.forEach {
                removeRecordLocked(it, effects, NativeAdDiscardReason.CapacityEvicted, freesCapacity = false)
            }
            // Same settlement as the memory-pressure path, through one helper. These two
            // sites handled the identical event differently for a while — this one
            // correctly, the other not at all — which is exactly the divergence that made
            // the memory-pressure defect invisible.
            decision.cancelledReservations.forEach(::settleCancelledReservationLocked)
            return decision.reservations.singleOrNull()
        }

        /** Records that [entry]'s slot holds [reservation] for the running load. */
        private fun registerLocked(
            holder: SessionHolder,
            entry: SlotDemandEntry,
            reservation: NativeAdLoadReservation,
        ): ReservationSlotPair {
            val pair = ReservationSlotPair(reservation, entry)
            activeReservations += pair
            reservationOwners[reservation.id] =
                ReservationOwner(placementId, holder.core.key, entry.key, entry.generation, reservation)
            return pair
        }

        private fun unfilledBatchError(): AdError = AdError(
            code = INTERNAL_LOAD_ERROR_CODE,
            message = "Native ad batch completed without filling every reserved slot.",
        )

        private fun isGenerationCurrent(submittedGen: Long): Boolean = lock.withLock {
            generation == submittedGen && schedulers[placementId] === this
        }

        /**
         * True once no slot this launch loads for is wanted any more and no slot of its placement
         * waits to take the ad instead. Only a retry asks this: a
         * first attempt that succeeds still delivers, so its ads can land as late arrivals.
         */
        private fun isLaunchAbandoned(launchedPairs: List<ReservationSlotPair>): Boolean = lock.withLock {
            launchedPairs.none(::isPairLiveLocked) &&
                mostUrgentWaitingLocked(launchedPairs.first().entry.placement) == null
        }

        private fun handleResult(
            launchedPairs: List<ReservationSlotPair>,
            submittedGen: Long,
            result: AdAttemptResult<NativeAdPlatformBatch<A>>,
            sparePermits: Map<Int, NativeAdLoadReservation>,
            request: NativeAdRequest?,
        ) {
            val effects = lock.withLock {
                val effects = Effects()
            currentJob = null
            val currentGen = generation
            val stale = submittedGen != currentGen
            if (stale) {
                if (result is AdAttemptResult.Success) {
                    val placement = launchedPairs.first().entry.placement
                    result.value.ads.forEach { destroyOnArrivalLocked(placement, it, effects) }
                }
                releaseSparePermitsLocked(sparePermits.values, effects)
                releaseReservationsLocked(effects)
                processNextOrCleanupLocked(effects)
                reconsiderDeferredLocked(effects)
                return@withLock effects
            }
            when (result) {
                is AdAttemptResult.Success -> handleSuccess(launchedPairs, result.value, effects, sparePermits, request)
                is AdAttemptResult.Failure -> {
                    releaseSparePermitsLocked(sparePermits.values, effects)
                    handleFailure(launchedPairs, result.error, effects)
                }
            }
            processNextOrCleanupLocked(effects)
            reconsiderDeferredLocked(effects)
            effects
            }
            effects.run()
        }

        private fun handleCancelled(
            launchedPairs: List<ReservationSlotPair>,
            submittedGen: Long,
            sparePermits: Collection<NativeAdLoadReservation>,
        ) {
            val effects = lock.withLock {
                val effects = Effects()
                // A slot whose load was cancelled under it may still be wanted, above all a sibling in
                // a multi-slot Google-only load, which must not lose its ad through no fault of its own.
                // Marking them Deferred and stopping there left them Empty until something external
                // re-drove demand (updateWindow / setMounted / expireSlot) — and since a deferred
                // slot holds no record, the TTL sweep never touches it, so an unchanged viewport
                // left them empty indefinitely.
                val resubmit = mutableMapOf<String, MutableList<SlotDemandEntry>>()
                if (generation == submittedGen) {
                    livePairs(launchedPairs).forEach { pair ->
                        val owner = reservationOwners[pair.reservation.id] ?: return@forEach
                        val holder = sessions[owner.sessionKey]
                        // A closed session is already removed from `sessions`, so the null check
                        // covers closure; `active` covers a deactivated one.
                        if (holder != null && holder.active) {
                            // Deliberately NOT recordDeferred here. recordAdmitted requires
                            // entry.inFlight == generation, and recordDeferred nulls it — so
                            // deferring first and re-queueing after would guarantee the ad we just
                            // asked for is rejected on arrival. Leaving the slot in flight is what
                            // makes the resubmission actually deliver.
                            resubmit.getOrPut(owner.sessionKey) { mutableListOf() } += pair.entry
                        } else {
                            // Nothing can carry this demand any more; settle it so the slot is not
                            // left believing a load is still in flight.
                            holder?.core?.recordDeferred(owner.slotKey, owner.slotGeneration)
                        }
                    }
                }
                currentJob = null
                releaseSparePermitsLocked(sparePermits, effects)
                releaseReservationsLocked(effects)
                // Re-queue before processNextOrCleanupLocked, which is what starts the next batch —
                // and which would otherwise delete this scheduler outright once the queue is empty.
                resubmit.forEach { (sessionKey, entries) ->
                    sessions[sessionKey]?.let { holder -> queue.add(Batch(holder, entries)) }
                }
                processNextOrCleanupLocked(effects)
                reconsiderDeferredLocked(effects)
                effects
            }
            effects.run()
        }

        private fun handleBindingFailure(
            launchedPairs: List<ReservationSlotPair>,
            submittedGen: Long,
            ads: List<A>,
            failure: Throwable,
            sparePermits: Collection<NativeAdLoadReservation>,
        ) {
            val effects = lock.withLock {
                val effects = Effects()
                if (generation == submittedGen) {
                    val error = AdError.message(failure.message ?: "Native ad event binding failed.")
                    livePairs(launchedPairs).forEach { pair ->
                        reservationOwners[pair.reservation.id]?.let { failSlotLocked(it, pair.entry.generation, error, effects) }
                    }
                }
                val placement = launchedPairs.first().entry.placement
                ads.forEach { destroyOnArrivalLocked(placement, it, effects) }
                releaseSparePermitsLocked(sparePermits, effects)
                currentJob = null
                releaseReservationsLocked(effects)
                processNextOrCleanupLocked(effects)
                reconsiderDeferredLocked(effects)
                effects
            }
            effects.run()
        }

        private fun handleSuccess(
            launchedPairs: List<ReservationSlotPair>,
            result: NativeAdPlatformBatch<A>,
            effects: Effects,
            sparePermits: Map<Int, NativeAdLoadReservation>,
            request: NativeAdRequest?,
        ) {
            val ads = result.ads
            // Records this call created. A later one may push an earlier one out of the spare pool.
            val keptIds = mutableListOf<NativeAdRecordId>()
            launchedPairs.forEachIndexed { index, pair ->
                val ad = ads.getOrNull(index)
                if (ad == null) {
                    settleUnfilledPair(pair, result.unfilledError, effects)
                    return@forEachIndexed
                }
                if (!isPairLiveLocked(pair)) {
                    // A pair cancelled before binding may hold a spare permit. One cancelled after
                    // binding has none: its events were bound under a released id.
                    val permit = sparePermits[index]
                    if (permit == null || !keepLateArrivalLocked(permit, pair, ad, effects)) {
                        if (reuseUnshownAds) AdLogger.d("Native late arrival dropped. placement=$placementId permit=${permit != null}")
                        destroyOnArrivalLocked(pair.entry.placement, ad, effects)
                    } else {
                        keptIds += permit.id
                    }
                    return@forEachIndexed
                }
                val reservation = pair.reservation
                val entry = pair.entry
                val owner = reservationOwners.remove(reservation.id)
                try {
                    val recordId = governor.admit(reservation)
                    val admittedOwner = owner?.takeIf {
                        it.reservation === reservation && it.slotGeneration == entry.generation
                    }
                    if (admittedOwner == null || !admitLocked(admittedOwner, pair, recordId, ad, effects)) {
                        governor.retire(recordId)
                        destroyOnArrivalLocked(entry.placement, ad, effects)
                    } else {
                        keptIds += recordId
                    }
                } catch (e: IllegalStateException) {
                    reservationOwners.remove(reservation.id)
                    destroyOnArrivalLocked(entry.placement, ad, effects)
                }
            }
            ads.drop(launchedPairs.size).forEach {
                destroyOnArrivalLocked(launchedPairs.first().entry.placement, it, effects)
            }
            activeReservations.removeAll { active -> launchedPairs.any { it.reservation === active.reservation } }
            val kept = keptIds.firstNotNullOfOrNull { records[it] }
            val outcome = when {
                kept != null -> AdRequestOutcome.Loaded(kept.info.responseInfo)
                ads.isEmpty() -> AdRequestOutcome.Failed(result.unfilledError ?: unfilledBatchError())
                else -> AdRequestOutcome.Discarded
            }
            request?.finish(outcome)?.let { effects.signals += it }
        }

        /**
         * Gives [ad] to [owner]'s slot as record [recordId] and reports it as [AdEvent.Loaded].
         * Returns false when the session refuses it; the caller then retires the permit and
         * destroys the ad, and nothing here refers to [recordId], so the scheduler can still go idle.
         */
        private fun admitLocked(
            owner: ReservationOwner,
            pair: ReservationSlotPair,
            recordId: NativeAdRecordId,
            ad: A,
            effects: Effects,
        ): Boolean {
            val entry = pair.entry
            val record = newRecordLocked(recordId, ad, entry.placement, SlotOwner(owner.sessionKey, entry.key, entry.generation))
            val core = sessions[owner.sessionKey]?.core ?: return false
            // Read before admitting, which ends the wait this reads.
            val live = core.liveDemand(owner.slotKey, entry.generation)
            if (!core.recordAdmitted(owner.slotKey, recordId, record.mediaInfo, record.info, entry.generation)) return false
            // The slot may have scrolled while the request was in flight, and a window update only
            // reclassifies slots that already hold an ad.
            // Compared with what the permit was reserved with, which after a hand-off is not this slot's.
            if (live != null && live.priority != pair.reservation.priority) governor.reclassify(recordId, live.priority)
            records[recordId] = record
            activeRecordIds.add(recordId)
            effects.events += AdEvent.Loaded(placementId, record.info.responseInfo)
            return true
        }

        /**
         * Settles [owner]'s slot as failed by this load and reports it as [AdEvent.LoadFailed].
         * Reported only when the slot was still waiting for this load, so a slot reports a
         * failure once, and a load nobody waits for any more reports nothing.
         */
        private fun failSlotLocked(owner: ReservationOwner, generation: Long, error: AdError, effects: Effects) {
            if (sessions[owner.sessionKey]?.core?.recordFailed(owner.slotKey, error, generation) == true) {
                effects.events += AdEvent.LoadFailed(placementId, error)
            }
        }

        /**
         * The single place a record takes its platform snapshot. [NativeAdPlatform.mediaInfo] and
         * [NativeAdPlatform.responseInfo] are field reads of what the platform captured at load,
         * which is what makes calling them here, under [lock], safe.
         */
        private fun newRecordLocked(
            recordId: NativeAdRecordId,
            ad: A,
            placement: AdPlacement,
            owner: SlotOwner?,
        ): RecordEntry = RecordEntry(
            ad = ad,
            placementId = placementId,
            owner = owner,
            placement = placement,
            mediaInfo = platform.mediaInfo(ad),
            info = NativeAdInfo(recordId.adInstanceId, placementId, platform.responseInfo(ad)),
            loadedAt = nowLocked(),
        )

        private fun settleUnfilledPair(
            pair: ReservationSlotPair,
            suppliedError: AdError?,
            effects: Effects,
        ) {
            if (!isPairLiveLocked(pair)) return
            val reservation = pair.reservation
            val owner = reservationOwners[reservation.id]
            val error = suppliedError ?: unfilledBatchError()
            if (owner?.reservation === reservation && owner.slotGeneration == pair.entry.generation) {
                failSlotLocked(owner, pair.entry.generation, error, effects)
            }
            reservationOwners.remove(reservation.id)
            try {
                governor.releaseReservation(reservation)
                effects.capacityFreed = true
            } catch (_: IllegalStateException) {
                // The governor already settled this exact token.
            }
        }

        /**
         * Settles every slot still waiting for this load as failed. A load refused because
         * requests stopped being allowed while it waited is not a failure of the slot: those slots
         * are deferred instead, report nothing, and are re-offered by [onRequestsAllowed], exactly
         * as if the session had never demanded them.
         */
        private fun handleFailure(
            launchedPairs: List<ReservationSlotPair>,
            error: AdError,
            effects: Effects,
        ) {
            val refused = error.code == AdErrorCode.CONSENT_REQUIRED
            livePairs(launchedPairs).forEach { pair ->
                val owner = reservationOwners[pair.reservation.id] ?: return@forEach
                if (refused) {
                    sessions[owner.sessionKey]?.core?.recordDeferred(owner.slotKey, pair.entry.generation)
                } else {
                    failSlotLocked(owner, pair.entry.generation, error, effects)
                }
            }
            releaseReservationsLocked(effects)
        }

        /**
         * Reserves a spare-priority permit for each ad that arrived after its slot was cancelled,
         * so the ad can be kept rather than destroyed. Granted only below the soft limit and never
         * by evicting anything, and only for a slot the session abandoned: a load the governor
         * cancelled (a trim, or visible demand at the hard cap) never gets one, or keeping it would
         * undo that cancellation. An ad without a permit is destroyed as before.
         */
        private fun sparePermitsLocked(
            launchedPairs: List<ReservationSlotPair>,
            liveAtBinding: List<Boolean>,
            adCount: Int,
            submittedGen: Long,
        ): Map<Int, NativeAdLoadReservation> {
            if (!reuseUnshownAds || generation != submittedGen) return emptyMap()
            val permits = mutableMapOf<Int, NativeAdLoadReservation>()
            for (index in launchedPairs.indices) {
                if (liveAtBinding[index] || index >= adCount || launchedPairs[index].cancelledByGovernor) continue
                governor.reserve(NativeAdDemandClass.Speculative, NativeAdPriority.Spare, 1, allowPartial = false)
                    .reservations.singleOrNull()?.let { permits[index] = it }
            }
            return permits
        }

        private fun releaseSparePermitsLocked(permits: Collection<NativeAdLoadReservation>, effects: Effects) {
            permits.forEach { permit ->
                try {
                    governor.releaseReservation(permit)
                    effects.capacityFreed = true
                } catch (_: IllegalStateException) {
                    // Already settled.
                }
            }
        }

        /** Keeps an ad whose slot was cancelled while it loaded as a spare. Returns false when it cannot be kept. */
        private fun keepLateArrivalLocked(
            permit: NativeAdLoadReservation,
            pair: ReservationSlotPair,
            ad: A,
            effects: Effects,
        ): Boolean {
            if (!reuseUnshownAds) {
                releaseSparePermitsLocked(listOf(permit), effects)
                return false
            }
            val recordId = try {
                governor.admit(permit)
            } catch (_: IllegalStateException) {
                // A memory trim or visible demand cancelled the permit after binding.
                return false
            }
            val record = newRecordLocked(recordId, ad, pair.entry.placement, owner = null)
            records[recordId] = record
            activeRecordIds.add(recordId)
            AdLogger.d("Native late arrival kept. placement=$placementId")
            poolLocked(recordId, record, effects)
            // The network filled this request and the ad is kept, so it is a load like any other.
            effects.events += AdEvent.Loaded(placementId, record.info.responseInfo)
            return true
        }

        private fun releaseReservationsLocked(effects: Effects? = null) {
            for (pair in activeReservations) {
                val res = pair.reservation
                reservationOwners.remove(res.id)
                try {
                    governor.releaseReservation(res)
                    // Every released permit is capacity another session may be waiting on.
                    effects?.capacityFreed = true
                } catch (_: IllegalStateException) {
                    // Already gone.
                }
            }
            activeReservations.clear()
        }

        /** Only the token identity originally granted to this launched slot may settle it. */
        private fun livePairs(launchedPairs: List<ReservationSlotPair>): List<ReservationSlotPair> =
            launchedPairs.filter(::isPairLiveLocked)

        private fun isPairLiveLocked(pair: ReservationSlotPair): Boolean =
            reservationOwners[pair.reservation.id]?.reservation === pair.reservation &&
                activeReservations.any { it.reservation === pair.reservation }

        private fun processNextOrCleanupLocked(effects: Effects) {
            if (queue.isNotEmpty() && currentJob == null) {
                startNextLocked(effects)
            } else if (activeRecordIds.isEmpty() && activeReservations.isEmpty() && currentJob == null) {
                // By identity: a replacement registered under the same key is not ours to remove.
                if (schedulers[placementId] === this) schedulers.remove(placementId)
            }
        }

        fun isIdleLocked(): Boolean =
            !starting && queue.isEmpty() && activeRecordIds.isEmpty() && activeReservations.isEmpty() && currentJob == null
    }
}
