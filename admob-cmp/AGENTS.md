# admob-cmp — Agent Guide

Compose Multiplatform AdMob SDK. Package `dev.avinya.ads`; Maven artifact
`dev.avinya.ads:admob-cmp`. Android (GMA Next-Gen, API 26+) + iOS (GMA 13.x,
iOS 15+).

## Entry points

- Compose: `rememberAdManager()` (process-wide singleton), `LocalAdManager`
- Android, outside Compose: `AdMob.manager(context)` — takes a `Context` because Android's
  Activity-lifecycle tracking (`CurrentActivityTracker`) needs one to register against.
- iOS, outside Compose: `IosAdMob.manager` — a parameterless property; iOS's host-window
  resolution (`RootViewController.kt`) needs no equivalent context object. The name differs
  from Android's `AdMob` (harmless, but intentional if you're looking for symmetry: don't
  rename either without a written migration plan — see "Public API changes" in the root
  [AGENTS.md](../AGENTS.md)).
- Placements via `LocalAdPlacements` (provides `AdPlacements`) or your own `AdPlacement` instances

## Canonical initialization

```kotlin
val adManager = rememberAdManager()
LaunchedEffect(Unit) {
    adManager.gatherConsentAndInitialize(
        AdConfig(androidAppId = "ca-app-pub-…", iosAppId = "ca-app-pub-…", testMode = true)
    )
}
// Gate UI on: adManager.status.collectAsState() == AdManagerStatus.Ready
```

Other consent strategies: `adManager.initialize(config, ConsentMode.InitializeOnlyIfAlreadyAllowed)`
or `ConsentMode.SkipConsent`. `InitializeOnlyIfAlreadyAllowed` reuses a consent info update that already
succeeded in this launch (from `gatherConsent` or `requestConsentInfoUpdate`), so the manual order makes
one UMP request, not two.

Startup settings, extension properties on `AdManager` (import `dev.avinya.ads.adapterStartupWait` and
`dev.avinya.ads.startFromStoredConsent`), set before the first consent call:
- `adapterStartupWait` (default 5 s, 0–30 s): `Ready` comes when the mediation adapters report back or this
  long after the SDK accepts requests, whichever is first. `adManager.adapterStartup` follows the adapters.
- `startFromStoredConsent` (opt-in, default false): starts the Mobile Ads SDK from consent stored in an
  earlier session while the launch's UMP update is in flight. First-run and declined users are unaffected; a
  withdrawal closes the gate and purges; on iOS only once ATT has been answered.

**iOS: this snippet does not request ATT.** `gatherConsentAndInitialize` runs UMP consent and
then initializes; it never calls `tracking.requestAuthorization()`. Requesting ads before ATT
resolves permanently forfeits the IDFA for those requests, so an iOS app must do one of:

- configure a UMP **IDFA message** in the AdMob UI, which makes UMP present ATT during
  `gatherConsent` (it is a dashboard setting, not a property of this helper); or
- sequence ATT itself with a `BeforeMobileAdsInitialize` hook, or the explicit
  `gatherConsent` → `requestAuthorization` → `initialize(…, InitializeOnlyIfAlreadyAllowed)`
  form — see "iOS: App Tracking Transparency" below; or
- deliberately not request tracking. Ads still serve without the IDFA; Google's guidance is to
  keep requesting ads when ATT is denied, just without that identifier.

## Formats → API

| `AdFormat` | Controller (from `AdManager`) | Composable | Test ids (Android / iOS) |
|---|---|---|---|
| `Banner` | `banner(placement)` | `BannerAdView(placement)` | `TestAdIds.ANDROID_BANNER` / `IOS_BANNER` (collapsible: `ANDROID_COLLAPSIBLE_BANNER` / `IOS_COLLAPSIBLE_BANNER`) |
| `Interstitial` | `interstitial(placement)` | — | `ANDROID_INTERSTITIAL` / `IOS_INTERSTITIAL` |
| `Rewarded` | `rewarded(placement)` | — | `ANDROID_REWARDED` / `IOS_REWARDED` |
| `RewardedInterstitial` | `rewardedInterstitial(placement)` | — | `ANDROID_REWARDED_INTERSTITIAL` / `IOS_REWARDED_INTERSTITIAL` |
| `AppOpen` | `appOpen(placement)` + `AppOpenAdCoordinator` | — | `ANDROID_APP_OPEN` / `IOS_APP_OPEN` |
| `Native` | `nativeAds.session(key, policy)` | `NativeAdView(session, slotKey, placement, layout)` | `ANDROID_NATIVE` / `IOS_NATIVE` |

`TestAdIds` constants are flat (`TestAdIds.ANDROID_BANNER`) — there is no
`TestAdIds.Android.*` nesting.

## Full-screen pattern

```kotlin
val ad = remember(adManager) { adManager.interstitial(placement) }
scope.launch {
    ad.load()                                  // suspend; AdLoadState back
    when (val r = ad.show()) {                 // suspends until dismissed
        is AdShowResult.Shown -> Unit
        is AdShowResult.NotReady -> Unit       // load() first
        is AdShowResult.Failed -> log(r.error)
    }
}
```

Multi-ad caching: `cachePolicy = AdCachePolicy(maxSize = 3, reloadAfterShow = true)`
on the placement. FIFO show, TTL eviction (1h; app-open 4h). The `reloadAfterShow`
reload replays the request options of the most recent `load()` that issued a
request — it previously rebuilt them from `placement.requestOptions`, dropping any
custom `AdRequestOptions`. A cache-full or consent-blocked `load()` issues no
request, so it does not become the replayed snapshot.

`show()` is not reentrant per controller: a second `show()` call while the
first is still on screen for the *same* controller returns `NotReady`
immediately rather than queuing behind it. Await one `show()`'s result before
calling it again.

## Banner

```kotlin
AdPlacement(
    id = "home_banner", format = AdFormat.Banner,
    adUnitIds = AdUnitIds(android = "…", ios = "…"),
    bannerSizePolicy = AdSizePolicy.LargeAnchoredAdaptive(collapsible = CollapsiblePlacement.Bottom),
    bannerRefreshPolicy = BannerRefreshPolicy.SdkManaged(60.seconds)  // 30s–120s; or AdServerManaged / Manual
)
BannerAdView(placement = placement, modifier = Modifier.fillMaxWidth())
```

`Manual` policy = no auto-load; call `adManager.banner(placement).refresh()`.

### Banner geometry (headless callers)

`BannerAdView` measures its own container and supplies the width for you — prefer it.
Driving a controller directly means supplying the geometry yourself:

```kotlin
adManager.banner(placement).load(geometry = BannerGeometry(widthDp = 320))
```

> **Breaking change.** `load()` previously took `(sizePolicy, requestOptions)` and resolved
> its own width — from an `Activity` on Android, from `UIScreen.mainScreen` on iOS. The iOS
> path silently produced full-screen width in iPad split view, Slide Over and popovers,
> sizing every banner wrong with no error. Width is now a host-supplied input:
> `load(geometry, sizePolicy, requestOptions)`. Existing no-arg `load()` calls still
> compile — `geometry` defaults to `null` — but a headless call with no geometry now
> **fails** rather than guessing when the platform cannot resolve a width.

`refresh()` replays the **whole** resolved request — geometry, size policy *and* request
options — from the most recent `load()`. It previously kept only the resolved size and
rebuilt options from `placement.requestOptions`, silently dropping any custom
`AdRequestOptions` the original `load()` was given. It fails if nothing has been loaded yet.

## Native

```kotlin
val layout = adLayout {
    column(modifier = AdModifier.fillMaxWidth()) {
        media(modifier = AdModifier.fillMaxWidth().aspectRatio(16f / 9f))
        headline(maxLines = 2)
        body(maxLines = 3)
        row(spacing = 8.dp) { icon(modifier = AdModifier.size(24.dp)); advertiser(); adBadge() }
        callToAction(modifier = AdModifier.fillMaxWidth())
    }
}
// Own this above individual rows/cells; keys come from the feed model, never indexes.
val session = rememberNativeAdFeedSession(
    sessionKey = "home-feed",
    listState = listState,
    itemCount = items.size,
    slotAt = { index -> (items[index] as? FeedItem.NativeSlot)?.slot },
)
items(items, key = { it.key }) { item ->
    if (item is FeedItem.NativeSlot) {
        NativeAdView(session = session, slotKey = item.slot.key, placement = placement, layout = layout)
    }
}
```

For a `LazyVerticalGrid`/`LazyHorizontalGrid`, pass `gridState = gridState` to the corresponding
`rememberNativeAdFeedSession` overload. Use the same stable model key for the lazy item and its
`NativeAdSlot`; a stable Compose key by itself does not retain a native ad outside the session.

DSL nodes are functions with named args (`headline(maxLines = 2)`), NOT
property-assignment blocks. `adBadge()` is policy-required (validator warns).
The call-to-action node styles the button but always displays the creative-provided CTA text as
supplied. `NativeAdView.modifier` owns the loaded and placeholder footprint; loading/failure
content should not repeat the row/cell sizing modifier.
The manager owns native platform objects; applications report stable `NativeAdSlot`s through
`NativeAdSession.updateWindow`, while `NativeAdView` obtains the single internal renderer
lease. Do not preload, acquire, release, or retain platform objects yourself. A default session
retains three active records (previous/current/next) and one inactive anchor. All native sessions
share one process-wide governor with a soft limit of four and hard limit of six
loaded-plus-reserved ads; those limits are not per feed. `cachePolicy.expirationPolicy.nativeTtl`
remains the per-placement TTL (one hour by default), while `AdCachePolicy.maxSize` and
`reloadAfterShow` are independent full-screen cache controls and do not size native sessions.

Leaving a tab calls `deactivate()` and keeps the bounded inactive anchor. Call `close()` only
when the logical destination is permanently discarded. Only the app ends a session: after
`close()` its calls do nothing (none throws) and `session(key)` returns a new one. A session 30
minutes inactive is reaped: its anchor is destroyed, but every handle stays valid and the next
`updateWindow` resumes it. Withdrawn consent, and an `updateGlobalRequestConfiguration` that
affects serving, destroy every native ad but keep sessions and their wanted slots; those wait as
`Empty`, with no request and no `LoadFailed`, and load without a window update once requests are
allowed. `NativeAdSession.state` supplies `Empty`, `Loading`, `Ready`, `Mounted`,
`Retained`, and `Failed` slot states; preserve row geometry for loading and failure rather than
removing an ad row.

**Reusing unshown ads (opt-in, off by default).** `adManager.nativeAds.reuseUnshownAds = true` keeps
native ads that were loaded but never shown — dropped by a window change, a deactivation or a close,
or landing after their slot was cancelled — and gives them to the next slot of an equal `AdPlacement`
instead of requesting new ones. At most two per placement, only within the first three quarters of
`nativeTtl`, never an ad that reached a view or reported an impression, click or paid event. Kept
ads count toward the governor limits and go first under memory pressure or competing demand;
consent revocation, a serving-affecting configuration change, `clear()` and turning the switch off
destroy them. Turn it on for feeds that prefetch ahead or screens that close sessions with unseen
prefetched ads.

**Who served a native ad.** Two layers, like banner and full-screen ads. On `AdManager.events`,
each native ad that enters inventory (admitted to a slot, or kept as a spare) reports
`AdEvent.Loaded(placementId, responseInfo)`, and each slot whose load fails reports
`AdEvent.LoadFailed` once, after retries; adopting a spare, or waiting for consent, reports
nothing. On the session,
`NativeAdSession.adInfo: StateFlow<Map<String, NativeAdInfo>>` holds the ad in each `Ready`,
`Mounted` or `Retained` slot: its `adInstanceId` (the id on its `Impression`/`Clicked`/`Paid`
events), `placementId` and `responseInfo`. Follow `adInfo` to notice a new ad in a slot; slot
states can compare equal across a swap. It is state, not a log: count fills with `Loaded`. The
coordinator emits load events only from `Effects.run()`, outside its lock, after state is
published; never call `eventSink` under the lock. `NativeAdInfo` is deliberately not a data class.

For custom native-ad typography, prefer
`AdFontFamily.FromCompose(resourceBackedFontFamily)`. Preview uses the Compose family directly;
Android applies Compose's resolved `Typeface`, and iOS registers loaded resource bytes with
CoreText before constructing `UIFont`. Consumers do not add Android font XML, `UIAppFonts`, or
platform font names. Keep `AdFontFamily.Named` for advanced fonts already installed or externally
registered. Any unavailable, unsupported, or corrupt Compose family falls back to the current
platform system font.

> **Platform gap — native video events on Android.** iOS emits five video events
> (`VideoStarted`, `VideoPlayed`, `VideoPaused`, `VideoEnded`, `VideoMuted`) via
> `GADVideoControllerDelegate`. The Android GMA Next-Gen SDK exposes no equivalent
> callback surface on `NativeAd`, so Android emits none. Do not rely on native video
> events for cross-platform logic. This is an upstream SDK gap, not an admob-cmp
> omission.

## App-open

```kotlin
val coordinator = remember(adManager) {
    AppOpenAdCoordinator(
        manager = adManager,
        controller = adManager.appOpen(placement),
        config = AppOpenConfig(minBackgroundDuration = 4.seconds, cooldownBetweenShows = 4.hours)
    )
}
LaunchedEffect(Unit) { coordinator.start(this) }
// coordinator.isBlocked = true during purchases/onboarding/other full-screen ads,
// and while a screen showing banner or native ads is visible (Google: never over other ads)
// coordinator.skipAfterAdClick = true  // opt-in: no app-open ad on return from an ad's landing page
// coordinator.returns: one AppOpenReturn per return (away time + outcome); none for the start-up foreground
```

The foreground reported as the app starts (no background before it) is not a return: it neither
shows nor loads, on both platforms. `preloadOnStart` is the only load before the first return. A
`showOnColdStart` ad that misses `coldStartTimeout` is kept for the next qualifying return, never
shown late. `adManager.loadTelemetry` reports each full-screen and native ad request (origin, duration, outcome),
each cached full-screen ad that expired unseen and each native ad discarded unshown
(`NativeAdDiscarded`); tag your own full-screen loads with `withContext(AdLoadTag("…"))`.

## Consent / privacy options

Show a privacy-settings button **only** when
`adManager.consent.privacyOptionsRequirementStatus.value == PrivacyOptionsRequirementStatus.Required`,
then call `adManager.consent.showPrivacyOptions()`. Do NOT gate on
`ConsentStatus.Obtained`.

## Hard rules

1. Wrap controller lookups in `remember { adManager.x(placement) }` — never per-recomposition work in composition.
2. Own one named native session above its rows; use stable model-owned slot keys, never indexes
   or serialised platform objects. The SDK alone owns render leases and platform ads.
3. Call `show()` from a UI-scoped coroutine, never `GlobalScope`; it suspends for the ad's full lifetime.
4. Android-only options that iOS silently ignores: `immersiveMode`, `customClickGesture`, `publisherProvidedId`, `categoryExclusions`, `skipUninitializedAdapters`. (`customTargeting` and `placementId` ARE mapped on both platforms.)
5. Video `AdEvent`s are iOS-only until the Android Next-Gen SDK exposes video callbacks.
6. Don't construct `AdManager` implementations; only `rememberAdManager()` / `AdMob.manager(context)`.
7. Use static, finite `AdPlacement.id`s. Controllers are cached per id for the manager's lifetime and not auto-evicted — never generate per-item ids like `"feed_item_$index"`. For feeds/lists reuse one placement id and report stable model-owned native slot keys to one session.

## Config flags: `testMode` and `strictTestMode`

> **`testMode` vs `strictTestMode` — these are not the same flag.**
> `AdDebugOptions.testMode` configures **UMP consent debugging** only. It does **not**
> make GMA serve test ads; only registering a device in
> `GlobalRequestConfiguration.testDeviceIds`, or using a `TestAdIds` unit, does that.
> `AdPlacement.strictTestMode` is the safety guard: it **throws at construction** if the
> placement points at a production ad unit. Turn it on in debug builds.

- App-ID preflight: `AdAppIdVerification.policy` (`FailWhenUnusable` default, `Strict`, `WarnOnly`) — set before the first `initialize()` call.

## iOS setup (executable steps)

1. Add SPM packages to the Xcode project (File → Add Package Dependencies):
   - `https://github.com/googleads/swift-package-manager-google-mobile-ads.git` — version 13.x (must match the bound major)
   - `https://github.com/googleads/swift-package-manager-google-user-messaging-platform.git` — version 3.x
2. Merge into the app target's `Info.plist`:

```xml
<key>GADApplicationIdentifier</key>
<string>ca-app-pub-3940256099942544~1458002511</string><!-- replace sample id -->
<key>SKAdNetworkItems</key>
<array><dict><key>SKAdNetworkIdentifier</key><string>cstr6suwn9.skadnetwork</string></dict></array>
```

3. If no Swift file imports GoogleMobileAds, add `-framework JavaScriptCore` to
   `OTHER_LDFLAGS` (static Kotlin framework does not autolink it).
4. Verify: `./gradlew :admob-cmp-core:doctorIos` (report-only; prints ✅/❌ per check).

### iOS: App Tracking Transparency (required)

Add to the Xcode app target's `Info.plist`:

```xml
<key>NSUserTrackingUsageDescription</key>
<string>This identifier will be used to deliver personalised ads to you.</string>
```

**Without this key the ATT prompt cannot be shown and iOS withholds the IDFA**, so every
request serves non-personalised ads at materially lower eCPM.

Call order matters — UMP consent first, then ATT, then your first ad request:

```kotlin
adManager.consent.gatherConsent(config)
adManager.tracking.requestAuthorization()
adManager.initialize(config, ConsentMode.InitializeOnlyIfAlreadyAllowed)
```

Requesting ads before ATT resolves permanently forfeits the IDFA for those requests.
Android has no ATT; `adManager.tracking` is a no-op there, always reporting
`AdTrackingAuthorization.NotApplicable`.

## Troubleshooting

| Symptom | Cause → fix |
|---|---|
| `AdErrorCode.SDK_NOT_READY` (`sdk_not_ready`) | `initialize` not finished — gate on `status == Ready` |
| `AdErrorCode.CONSENT_REQUIRED` (`consent_required`) | UMP forbids requests — run `gatherConsentAndInitialize` / check `canRequestAds` |
| GMA code `3` (Android) / `1` (iOS) | No fill — normal; retry later (non-retryable by policy) |
| GMA code `0`/`2` (Android), `2`/`5`/`11` (iOS) | Internal/network/timeout — auto-retried per `AdRetryPolicy` (default `maxAttempts = 2`: the initial attempt plus one retry; set `maxAttempts = 1` for no retry) |
| iOS link: `_OBJC_CLASS_$_GADMobileAds` undefined | GMA SPM package missing → step 1 above |
| iOS link: `_OBJC_CLASS_$_JSContext` undefined | Add `-framework JavaScriptCore` → step 3 above |
| Banner composable renders nothing | Manager not `Ready`, or `Manual` refresh policy with no `refresh()` call |
| App ID mismatch / missing | Check manifest / Info.plist, or configure `AdAppIdVerification.policy` (`FailWhenUnusable`, `Strict`, `WarnOnly`) |

## KDoc style for data-class constructors

Three styles existed side by side — a trailing `@param` block (`AdPlacement`), a trailing
`@property` block (`AdTimeoutPolicy`), and a `/** */` comment directly above each `val`
(`AdRequestOptions`). Standardize on the third, per-property form for any constructor parameter
that is a stored property (`val`/`var`) — it is what Dokka renders most usefully next to the
member itself, and it was already the most common of the three in this codebase. `AdPlacement`
and `AdTimeoutPolicy` have been converted; migrate others opportunistically when touching them,
rather than as a standalone sweep.

`@param` remains correct — and is the only option — for a **secondary constructor** whose
parameters are plain (no `val`/`var`), such as `AdPlacement`'s convenience constructor that takes
`androidAdUnitId`/`iosAdUnitId` and builds an `AdUnitIds` internally. There is no property to
attach a doc comment to in that case.

## Module internals (for agents modifying this library)

- `internal/FullScreenSlotCore` — shared load/show state machine: a
  generation-tagged `slotState` (load state + TTL'd FIFO cache, mutated only
  under `publicationLock`), retry via `AdRetry`, consent gate, `canPresent()`
  probe, `onAdLoaded` hook (Android applies `placementId` there). Platform
  slots implement `loadAd`/`presentAd(ad, options, presentation)`/`destroyAd`/
  `canPresent` only. `clear()` bumps the generation so any load/reload still
  in flight for the old generation is invalidated instead of repopulating a
  cleared cache. A slot's `show()` is not reentrant: a second call while a
  presentation is active on that controller returns `NotReady` rather than
  queuing.
- `internal/FullScreenPresentationHandle` — one-shot ownership token for a
  single presentation, passed into `presentAd`. The core owns it until the
  platform slot calls `tryHandOffToCallbacks()` just before invoking the SDK's
  show; after that, only the SDK's terminal callback (`close(wasShown)`) or a
  pre-hand-off cancellation (`closeIfCoreOwned()`) may close it, and closing
  decrements the process-wide presence count exactly once. Never retain a
  platform delegate for an ad before `tryHandOffToCallbacks()` succeeds — if
  it returns false (cancellation raced in first), the SDK show never happens
  and nothing will ever call `destroyAd` to release that delegate.
- `AdAttemptResult.Success/Failure` is the internal load-callback bridge.
- iOS: every ObjC delegate is weak — keep strong Kotlin refs alongside the ad
  (native coordinator record delegates, slot `FullScreenDelegateStore`, keyed by ad
  identity so destroying one ad can't sever a different ad's live delegate).
  Paid-event handlers capture ads via `WeakReference` (ARC cycles).
- `AndroidGoogleAdManager`/`IosGoogleAdManager.initialize()`: concurrent
  callers with an *equivalent* request (same effective `AdConfig` identity —
  app id + merged `GlobalRequestConfiguration` — and `ConsentMode`) share one
  in-flight attempt; a distinct request waiting behind it re-registers its own
  attempt once the leader settles. The native GMA/UMP singleton only actually
  initializes once per process: after `appliedConfigIdentity` is set, later
  calls with the *same* identity are no-ops that replay the applied status: a
  call with a *different* identity is ignored with a logged warning, not
  re-applied. A follower joining an in-flight attempt is reconciled against the
  **full** configuration before it returns, including the native memory policy
  that is deliberately outside the native identity — otherwise a concurrent
  caller is told `Ready` for a policy that was never installed, while the same
  call made a moment later is a conflict.
- Request configuration is the one part of that identity that CAN change after
  initialization, through `updateGlobalRequestConfiguration()` — both platform
  SDKs support it at runtime (`MobileAds.setRequestConfiguration`, and iOS's
  mutable `requestConfiguration`). It applies on Main under
  `mobileAdsInitializationMutex`, updates `appliedConfigIdentity` so a later
  `initialize()` with the new values is equivalent rather than a conflict, and
  purges cached inventory only when a serving-relevant field changed (content
  rating, age treatment, personalization, first-party ID — not audio or test
  devices). It is an extension over the internal `RequestConfigurationUpdater`
  capability, not an `AdManager` member: adding an abstract member would break
  every consumer implementing the interface, and the ABI is frozen.
- `AdInitializationHook`s run exactly once per real native-init attempt.
  `AfterMobileAdsInitialize` runs inside the detached `nativeInitializationScope`,
  so cancelling one `initialize()` caller can never skip or duplicate it;
  `BeforeConsentRequest` and `BeforeMobileAdsInitialize` run in the leading
  caller's own coroutine (the consent controllers and `initializeMobileAds`
  dispatch them), so they are cancellable with that caller — except that with
  `startFromStoredConsent` on, `BeforeMobileAdsInitialize` may run in the SDK's
  own stored-consent start instead, before the consent call returns. Either way it
  runs once, under the native-start lock. Ordering:
  `status` is published as `Ready` **before** the After hook runs, so a hook may
  load an ad or await `Ready` (mediation adapters may still be starting — `Ready`
  waits for them only up to `adapterStartupWait`); the leading `initialize()` still returns only
  after the hook finishes. Work that must precede every ad request therefore
  belongs in `BeforeMobileAdsInitialize`, not `AfterMobileAdsInitialize`.
  Calling `initialize()` from inside a hook returns the current status instead
  of deadlocking — detected via a coroutine-context marker, so only for a
  nested call that inherits the hook's context.
- Tests: `commonTest` only, hand-written fakes (`Fakes.kt`), injectable
  `clock`/`foregroundEvents` seams. Run `./gradlew :admob-cmp:iosSimulatorArm64Test`
  and `:admob-cmp:testAndroidHostTest`.
- API surface: `explicitApi()` + KGP ABI validation — after any public change
  run `./gradlew :admob-cmp:updateKotlinAbi` and commit `api/admob-cmp.klib.api`.
- iOS bindings: cinterop against XCFrameworks downloaded by the
  `dev.avinya.ads.admob-cmp` Gradle plugin (`build/admob-cmp-ios-frameworks/`,
  version-stamped). Bindings-only distribution — NEVER add `staticLibraries`
  to the `.def` files.
- **Never cite a line number in a cross-file comment.** A comment pointing at
  `OtherFile.kt:123` goes stale the moment either file is edited, and nothing
  catches it — one already had (`AndroidGoogleAdManager.kt` cited a line in
  `IosGoogleAdManager.kt` that had drifted by 46 lines and, worse, no longer
  supported the claim being made). Name the symbol instead
  (`IosGoogleAdManager.admissionScope`), which survives reformatting and
  reordering.
- **Comments state invariants, not history.** Write what must remain true and
  what breaks if it is violated, in the present tense. Git history is where
  "what changed and when" belongs.

  ```kotlin
  // NO  — changelog voice; the reader gets a story, not a rule
  // P1-11: this used to filter expired entries WITHOUT mutating, so the
  // expired SDK objects stayed retained until some later call.

  // YES — invariant voice; the reader gets a rule they can follow
  // Expiry MUST prune, not merely filter. A non-mutating filter leaves the
  // expired SDK objects retained and loadState at Loaded until some later
  // show/load/clear happens to touch the slot.
  ```

  Specifically, do not write: **ticket/plan IDs** (`P1-11`, `sub-project O`) —
  they die with the tracker and this repo has already had to strip a whole
  round of them; **dates or authors** — `git blame` owns those; **status
  labels** (`Regression:`, `Fixed:`, `Bugfix:`) — they classify without
  instructing, and every such comment could carry one.

  The one case where naming the *old, broken* version earns its place is
  Chesterton's Fence: the correct code looks over-complicated and someone will
  "clean it up" straight back into the defect. Then say so outright —
  `IosAdMappers.toValueMicros` tells the reader not to reduce it to
  `doubleValue * 1_000_000`, because that is precisely the edit they would make.
  That is a guardrail, not history.

  In tests, prefer `// Pins: <contract>` — a regression test documents the
  behaviour it locks down, not the incident that prompted it.
