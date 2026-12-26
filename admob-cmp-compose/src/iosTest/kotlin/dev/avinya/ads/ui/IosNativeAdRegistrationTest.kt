@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, dev.avinya.ads.InternalAdMobCmpApi::class)

package dev.avinya.ads.ui

import GoogleMobileAds.GADNativeAd
import GoogleMobileAds.GADNativeAdView
import androidx.compose.ui.unit.dp
import dev.avinya.ads.nativead.layout.AdModifier
import dev.avinya.ads.nativead.layout.AdTemplates
import dev.avinya.ads.nativead.layout.AdVisibilityPolicy
import dev.avinya.ads.nativead.layout.adLayout
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.UIKit.NSLayoutConstraint
import platform.UIKit.UILabel
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WIDTH = 402.0

private val IosNativeAdHostView.adView: GADNativeAdView get() = subviews.first() as GADNativeAdView

private class AdWithLongCopy : GADNativeAd() {
    override fun headline(): String? = "A headline long enough to wrap more than once. ".repeat(4)
    override fun body(): String? = "A body long enough to wrap many times over. ".repeat(8)
    override fun callToAction(): String? = "Install this application right now"
    override fun advertiser(): String? = "An advertiser with a remarkably long registered name"
    override fun store(): String? = "The Example Application Store"
    override fun price(): String? = "US$1,234,567.89 per month"
}

/**
 * Pins: the ad is bound to its view exactly once, and only while that view is in a window and
 * contains every asset it displays.
 *
 * Assigning `GADNativeAdView.nativeAd` hands the view to Google and the mediated network as the one
 * the ad is rendered in. Measuring lays the host out with no window, so a layout pass alone must
 * not do it.
 */
class IosNativeAdRegistrationTest {
    private val window = UIWindow(frame = CGRectMake(0.0, 0.0, WIDTH, 3000.0)).also { it.hidden = false }

    /** Embeds the host the way `UIKitView` does: pinned to all four edges of a frame-driven view. */
    private fun IosNativeAdHostView.pinInto(parent: UIView) {
        parent.addSubview(this)
        translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activateConstraints(
            listOf(
                leftAnchor.constraintEqualToAnchor(parent.leftAnchor),
                rightAnchor.constraintEqualToAnchor(parent.rightAnchor),
                topAnchor.constraintEqualToAnchor(parent.topAnchor),
                bottomAnchor.constraintEqualToAnchor(parent.bottomAnchor),
            ),
        )
    }

    /** Finishes the layout pass, then the main-queue turn the host defers registration to. */
    private fun settle() {
        window.layoutIfNeeded()
        NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05))
    }

    private fun composeHost(width: Double = WIDTH, height: Double) = UIView(frame = CGRectMake(0.0, 0.0, width, height))

    /** Measures the host, shows it in the window at [shownHeight], and reports whether it registered. */
    private fun registersAt(host: IosNativeAdHostView, shownHeight: (measured: Double) -> Double): Boolean {
        val parent = composeHost(height = shownHeight(host.measureHeight(WIDTH)))
        host.pinInto(parent)
        window.addSubview(parent)
        settle()
        val registered = host.adView.nativeAd != null
        parent.removeFromSuperview()
        return registered
    }

    @Test
    fun `measuring a detached host does not register the ad`() {
        val host = hostForTest()

        host.measureHeight(WIDTH)
        settle()

        val laidOut = host.bounds.useContents { size.height }
        assertTrue(laidOut > 100.0, "the measuring pass did not lay the ad out; the test proves nothing")
        assertNull(host.adView.nativeAd, "the ad was registered before it had a window")
    }

    /**
     * Compose wraps the view in two frame-driven parents, inserts them into the window while they
     * are still zero-sized, and sets their frames afterwards. Binding on insertion would check
     * containment against the measured size rather than the shown one. The media fills this layout,
     * so at zero size it is contained and only the size check stands in the way.
     */
    @Test
    fun `a host inserted before its frame is set registers only once it has a size`() {
        val host = hostForTest(layout = adLayout { media(modifier = AdModifier.fillMaxWidth().aspectRatio(1f)) })
        val height = host.measureHeight(WIDTH)
        val group = UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0))
        val parent = composeHost(width = 0.0, height = 0.0)
        group.addSubview(parent)
        host.pinInto(parent)

        window.addSubview(group)
        assertNull(host.adView.nativeAd, "the ad was registered on insertion, before Compose sized it")
        settle()
        assertNull(host.adView.nativeAd, "the ad was registered at zero size")

        group.setFrame(CGRectMake(0.0, 0.0, WIDTH, height))
        parent.setFrame(CGRectMake(0.0, 0.0, WIDTH, height))
        settle()

        assertNotNull(host.adView.nativeAd, "the ad was not registered once it was shown at its size")
    }

    /**
     * The host already has its final size here, so nothing but entering the window can ask for the
     * layout pass that registers the ad — which is why the request itself is asserted too: UIKit
     * laying a view out on its own at this point is not something it promises.
     */
    @Test
    fun `entering a window at an unchanged size registers the ad`() {
        val host = hostForTest()
        val height = host.measureHeight(WIDTH)
        val parent = composeHost(height = height)
        host.pinInto(parent)
        parent.layoutIfNeeded()
        settle()
        assertEquals(height, host.bounds.useContents { size.height }, absoluteTolerance = 0.5)
        assertNull(host.adView.nativeAd, "the ad was registered before it had a window")

        window.addSubview(parent)
        assertTrue(host.layer.needsLayout(), "entering a window did not ask for a layout pass")
        settle()

        assertNotNull(host.adView.nativeAd, "entering the window did not register the ad")
    }

    @Test
    fun `leaving and re-entering a window does not register the ad again`() {
        val host = hostForTest()
        val parent = composeHost(height = host.measureHeight(WIDTH))
        host.pinInto(parent)
        window.addSubview(parent)
        settle()
        assertNotNull(host.adView.nativeAd)
        // Cleared by hand so that a second assignment would show.
        host.adView.nativeAd = null

        parent.removeFromSuperview()
        window.addSubview(parent)
        host.setNeedsLayout()
        settle()

        assertNull(host.adView.nativeAd, "the ad was registered a second time")
    }

    /** Registration waits one turn, and Compose can let go of the view inside it. */
    @Test
    fun `a host released before its turn does not register`() {
        val host = hostForTest()
        val parent = composeHost(height = host.measureHeight(WIDTH))
        host.pinInto(parent)
        window.addSubview(parent)
        window.layoutIfNeeded()

        host.releaseHost()
        settle()

        assertNull(host.adView.nativeAd, "a released host registered its ad")
    }

    /**
     * A bounded slot, or a `Match`-height root, shows the ad shorter than it was measured. Inside
     * the layout pass the media still has its measured height and looks as if it overflows, so
     * containment has to be judged on the settled frames.
     */
    @Test
    fun `an ad shown shorter than it was measured registers`() {
        for (shown in listOf(400.0, 200.0)) {
            for (fillsHost in listOf(false, true)) {
                val registered = registersAt(hostForTest(fillsHost)) { measured ->
                    assertTrue(measured > shown, "the slot must be shorter than the content")
                    shown
                }
                assertTrue(registered, "not registered at ${shown}pt, fillsHost=$fillsHost")
            }
        }
    }

    /** `UIStackView` parks a hidden child outside its bounds; the ad must not be refused for it. */
    @Test
    fun `an asset hidden because the ad does not supply it does not block registration`() {
        val layout = adLayout {
            row(modifier = AdModifier.fillMaxWidth().padding(all = 12.dp)) {
                icon(modifier = AdModifier.size(48.dp), visibilityPolicy = AdVisibilityPolicy.HideWhenMissing)
                column(modifier = AdModifier.weight(1f)) { text(text = "Sponsored") }
            }
        }

        assertTrue(registersAt(hostForTest(layout = layout)) { it })
    }

    @Test
    fun `every template registers with long copy and with no assets and in a shorter slot`() {
        val templates = mapOf(
            "compact" to AdTemplates.compact,
            "medium" to AdTemplates.medium,
            "feedCard" to AdTemplates.feedCard,
        )
        for ((name, layout) in templates) {
            for ((copy, ad) in listOf("no assets" to GADNativeAd(), "long copy" to AdWithLongCopy())) {
                for (scale in listOf(1.0, 0.7)) {
                    assertTrue(
                        registersAt(hostForTest(layout = layout, nativeAd = ad)) { it * scale },
                        "$name with $copy was not registered at $scale of its height",
                    )
                }
            }
        }
    }

    /** An asset outside the ad view is an AdMob policy violation; a later layout may correct it. */
    @Test
    fun `an ad with an asset outside its view registers only once the asset is inside`() {
        val host = hostForTest()
        val label = UILabel().apply { text = "Headline" }
        label.translatesAutoresizingMaskIntoConstraints = false
        // Beside the media, as deep in the tree as a rendered asset sits.
        host.adView.mediaView!!.superview!!.addSubview(label)
        host.adView.headlineView = label
        label.leadingAnchor.constraintEqualToAnchor(host.adView.leadingAnchor).active = true
        val outside = label.bottomAnchor.constraintEqualToAnchor(host.adView.topAnchor, constant = -10.0)
        outside.active = true
        val parent = composeHost(height = host.measureHeight(WIDTH))
        host.pinInto(parent)
        window.addSubview(parent)
        settle()
        assertNull(host.adView.nativeAd, "an ad with an asset outside its view was registered")

        outside.active = false
        label.topAnchor.constraintEqualToAnchor(host.adView.topAnchor).active = true
        host.setNeedsLayout()
        settle()

        assertNotNull(host.adView.nativeAd, "the corrected ad was not registered")
    }
}
