package dev.avinya.ads

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import dev.avinya.ads.internal.DeclaredAppId
import dev.avinya.ads.internal.InitializationTimeouts
import dev.avinya.ads.internal.NativeAdManagerImpl
import dev.avinya.ads.internal.awaitNativeCallback
import dev.avinya.ads.internal.emitOrLogDrop
import dev.avinya.ads.nativead.AndroidNativeAdPlatform
import dev.avinya.ads.nativead.AndroidNativeMemorySignal
import dev.avinya.ads.nativead.NativeAdManager
import dev.avinya.ads.nativead.NativeAdMemoryPolicy
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

internal class AndroidGoogleAdManager(
    val appContext: Context,
    val activityProvider: () -> Activity?
) : GoogleAdManagerBase() {
    override val platformTag: String = "Android"
    override val nativeInitializationDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate

    /**
     * Shared by every full-screen slot, so a dismissed ad reverts audio to the global state this
     * manager actually applied to GMA rather than to hardcoded defaults.
     *
     * The supplier is deliberately lazy: slots are created before `initialize()` completes, and
     * `null` correctly means "the host configured nothing, so GMA's own defaults apply". iOS has
     * no equivalent — its slots take no audio controller at all.
     */
    private val fullScreenAudioController =
        AndroidFullScreenAudioController { appliedConfigIdentitySnapshot()?.globalRequestConfiguration }

    override val consent: ConsentController =
        AndroidConsentController(
            activityProvider,
            appContext,
            onCanRequestAds = resume@{ config ->
                val mode = privacyOptionsResumeMode() ?: return@resume
                initialize(config, mode)
            },
            storedConsentStart = storedConsentStart,
        )
    private val androidDiagnostics = AndroidAdDiagnostics(activityProvider)
    override val diagnostics: AdDiagnostics = androidDiagnostics
    override val tracking: AdTrackingController = AndroidTrackingController

    private val nativeManager = NativeAdManagerImpl(
        policy = null,
        platform = AndroidNativeAdPlatform(),
        canRequestAds = { adRequestBlockedError() == null },
        // Routed through the shared drop-aware helper like every other emitter. This path called
        // tryEmit and discarded the Boolean -- the exact pattern emitOrLogDrop was introduced to
        // remove -- so a dropped native event was silent, precisely where batching makes bursts
        // most likely.
        eventSink = { mutableEvents.emitOrLogDrop(it, "NativeAds") },
        telemetry = loadTelemetrySink,
    )
    override val nativeAds: NativeAdManager = nativeManager

    init {
        // Must run after `consent` above is constructed — see GoogleAdManagerBase.startAdmissionTracking.
        startAdmissionTracking()
    }

    /**
     * Registered once, when native ads are first configured — not in the constructor.
     *
     * Before this existed, `AndroidNativeMemorySignal` was built and unit-tested but never
     * constructed outside tests, so the memory-pressure trimming the documentation promises
     * simply did not happen. Registration is deferred to configuration time because there is
     * no inventory to trim until a coordinator exists, and because the manager is constructed
     * with a context that may not yet have an application attached.
     */
    private var memorySignal: AndroidNativeMemorySignal? = null

    internal override fun configureNativeAdsAfterAcceptedInitialization(config: AdConfig) {
        nativeManager.configure(config.nativeAdMemoryPolicy)
        if (memorySignal == null) {
            // `applicationContext` is null on a bare mock in host tests; fall back to the
            // context itself rather than failing initialization over a diagnostics listener.
            memorySignal = runCatching {
                AndroidNativeMemorySignal(appContext) { nativeManager.onMemoryPressure(it) }
            }.getOrElse { failure ->
                AdLogger.w(
                    "Could not observe Android memory pressure; native ad inventory will not be " +
                        "trimmed when the system asks for memory.",
                    failure,
                )
                null
            }
        }
    }

    override fun configuredNativePolicyOrNull(): NativeAdMemoryPolicy? = nativeManager.configuredPolicyOrNull()

    override fun onNativeConsentRevoked() {
        nativeManager.onConsentRevoked()
    }

    override fun onNativeRequestsAllowed() {
        nativeManager.onRequestsAllowed()
    }

    override fun appId(config: AdConfig): String = config.androidAppId

    internal override val declaredAppIdSource: String =
        "AndroidManifest.xml meta-data \"com.google.android.gms.ads.APPLICATION_ID\""

    // declaredAppIdRequiredByPlatformSdk defaults to false, which is correct on Android: GMA Next-Gen
    // initializes from AdConfig.androidAppId directly; only UMP reads this manifest meta-data.

    // NOT what GMA Next-Gen itself uses -- see initializeMobileAdsNative below, which passes
    // config.androidAppId straight into InitializationConfig.Builder. This manifest value is
    // read by the User Messaging Platform SDK for its own consent-app resolution, so a mismatch
    // here means GMA and UMP could resolve two different apps' identities, not that "GMA will
    // use the wrong one".
    internal override val declaredAppIdConsumerDescription: String =
        "The User Messaging Platform (UMP) SDK resolves its own application identity from this " +
            "manifest value when gathering consent; GMA Next-Gen itself always initializes with " +
            "AdConfig.androidAppId directly and never reads this key."

    // A failure reading package manager state (a permission issue, a test environment without
    // one) is Unknown, not Missing: it is not evidence the manifest lacks the key, so it must
    // never be reported as a configuration gap -- see DeclaredAppId's KDoc.
    internal override fun declaredAppId(): DeclaredAppId = try {
        // A meta-data entry declared with an empty android:value is the same gap as an absent
        // key -- UMP cannot resolve an application from it either way.
        DeclaredAppId.ofDeclaredValue(
            appContext.packageManager
                .getApplicationInfo(appContext.packageName, PackageManager.GET_META_DATA)
                .metaData
                ?.getString("com.google.android.gms.ads.APPLICATION_ID")
        )
    } catch (t: Throwable) {
        DeclaredAppId.Unknown
    }

    override fun captureDiagnosticsSnapshotOnMain() {
        androidDiagnostics.captureSnapshotOnMain()
    }

    // MobileAds.initialize blocks its thread (GMA Next-Gen documents it as @WorkerThread doing
    // disk and network work), so it runs on its own detached IO scope rather than on the caller's
    // coroutine. That is what lets the accept watchdog below actually give up: a timeout cannot
    // interrupt a blocked thread, and a watchdog running on that same blocked coroutine would never
    // fire. A call that hangs past the watchdog keeps one IO thread until it returns; GMA has already
    // been handed the configuration by then, which handedOffConfigIdentity records.
    private val blockingInitializationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun initializeMobileAdsNative(
        config: AdConfig,
        requestedIdentity: AdInitializationConfigIdentity,
        markHandoff: suspend () -> Unit,
    ): NativeInitializationHandle {
        AdLogger.d("Android initializing MobileAds with global request configuration.")
        val initializationConfig = InitializationConfig.Builder(config.androidAppId)
            .setRequestConfiguration(requestedIdentity.globalRequestConfiguration.toAndroidRequestConfiguration())
            .build()
        // The builder and request-configuration mapping can reject a malformed app ID;
        // nothing is owned by GMA until MobileAds.initialize is actually called.
        markHandoff()
        // GMA Next-Gen's reference: "When this method returns, the SDK is ready to accept requests
        // but not all 3P SDKs may be ready yet." The listener is the adapters' own signal, and can
        // fire before initialize returns, later, or never.
        val adapters = CompletableDeferred<Unit>()
        val accepted = blockingInitializationScope.async {
            MobileAds.initialize(appContext, initializationConfig) { adapters.complete(Unit) }
        }
        // MUST stay bounded: a timeout is NOT a CancellationException (see awaitNativeCallback), so
        // it reaches the base class as a real, retryable failure. The requested identity is pinned
        // as handed-off before this call regardless, so retrying the SAME configuration is still
        // the correct next step, while a retry with a DIFFERENT one is refused deterministically.
        awaitNativeCallback(
            operation = "MobileAds.initialize",
            timeout = InitializationTimeouts.nativeInitialize
        ) {
            accepted.await()
        }
        // Applied at the accept point, not after the adapter callback, so they are in force for
        // every request once Ready is published — which no longer waits for every adapter.
        config.globalRequestConfiguration.publisherFirstPartyIdEnabled?.let {
            MobileAds.putPublisherFirstPartyIdEnabled(it)
        }
        config.globalRequestConfiguration.appMuted?.let {
            MobileAds.setUserMutedApp(it)
        }
        config.globalRequestConfiguration.appVolume?.let {
            MobileAds.setUserControlledAppVolume(it.coerceIn(0f, 1f))
        }
        return NativeInitializationHandle(adapters)
    }

    /**
     * Applies a runtime request-configuration change.
     *
     * A whole `RequestConfiguration` is passed, built from the complete
     * [GlobalRequestConfiguration] the caller supplied, so any field they left at its default
     * is sent as that default rather than being left at a previously applied value. That is
     * the behaviour this SDK wants regardless of how GMA merges internally: the reference
     * documents the setter as "the global RequestConfiguration that will be used for every
     * AdRequest" but does not state replace-versus-merge, and the implementation delegates
     * into obfuscated internals, so do not assume either without testing on a device.
     *
     * The three settings that live outside `RequestConfiguration` — first-party ID and the
     * two audio controls — are applied the same way `initializeMobileAdsNative` applies them;
     * all three are documented as runtime-callable.
     */
    internal override suspend fun applyGlobalRequestConfigurationNative(
        configuration: GlobalRequestConfiguration,
    ) {
        MobileAds.setRequestConfiguration(configuration.toAndroidRequestConfiguration())
        configuration.publisherFirstPartyIdEnabled?.let { MobileAds.putPublisherFirstPartyIdEnabled(it) }
        configuration.appMuted?.let { MobileAds.setUserMutedApp(it) }
        configuration.appVolume?.let { MobileAds.setUserControlledAppVolume(it.coerceIn(0f, 1f)) }
    }

    override fun banner(placement: AdPlacement): BannerAdController =
        registerBanner(placement) { owned ->
            AdLogger.d("Android banner controller created. placement=${owned.id}")
            AndroidBannerAdController(owned, mutableEvents, ::adRequestBlockedError, activityProvider)
        }

    override fun interstitial(placement: AdPlacement): InterstitialAdController =
        registerFullScreenSlot(placement, AdFormat.Interstitial) {
            AndroidInterstitialSlot(
                it, activityProvider, mutableEvents, ::adRequestBlockedError,
                ::onPresentationChanged, fullScreenArbiter, fullScreenAudioController
            )
        } as InterstitialAdController

    override fun rewarded(placement: AdPlacement): RewardedAdController =
        registerFullScreenSlot(placement, AdFormat.Rewarded) {
            AndroidRewardedSlot(
                it, activityProvider, mutableEvents, ::adRequestBlockedError,
                ::onPresentationChanged, fullScreenArbiter, fullScreenAudioController
            )
        } as RewardedAdController

    override fun rewardedInterstitial(placement: AdPlacement): RewardedInterstitialAdController =
        registerFullScreenSlot(placement, AdFormat.RewardedInterstitial) {
            AndroidRewardedInterstitialSlot(
                it, activityProvider, mutableEvents, ::adRequestBlockedError,
                ::onPresentationChanged, fullScreenArbiter, fullScreenAudioController
            )
        } as RewardedInterstitialAdController

    override fun appOpen(placement: AdPlacement): AppOpenAdController =
        registerFullScreenSlot(placement, AdFormat.AppOpen) {
            AndroidAppOpenSlot(
                it, activityProvider, mutableEvents, ::adRequestBlockedError,
                ::onPresentationChanged, fullScreenArbiter, fullScreenAudioController
            )
        } as AppOpenAdController
}
