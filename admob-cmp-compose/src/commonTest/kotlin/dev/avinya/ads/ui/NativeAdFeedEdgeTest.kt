package dev.avinya.ads.ui

import dev.avinya.ads.AdFormat
import dev.avinya.ads.AdPlacement
import dev.avinya.ads.nativead.NativeAdSession
import dev.avinya.ads.nativead.NativeAdSessionPolicy
import dev.avinya.ads.nativead.NativeAdSessionState
import dev.avinya.ads.nativead.NativeAdSlot
import dev.avinya.ads.nativead.NativeAdWindow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/** The windows a feed publishes near its start and end, where one side of the viewport runs out of slots. */
class NativeAdFeedEdgeTest {
    private val placement = AdPlacement("native", AdFormat.Native, "android-native", "ios-native")
    private val policy = NativeAdSessionPolicy(maxRetainedAds = 5, retainBehind = 1, prefetchAhead = 3)
    private val everyThirdRow = slotsAt(2, 5, 8, 11, 14, 17, 20)
    private val refreshed: (Int) -> NativeAdSlot? = { index ->
        everyThirdRow(index)?.let { NativeAdSlot("new-$index", placement) }
    }

    @Test
    fun `a refresh at the start after scrolling back loads the next slot`() = assertWindows(
        frame(0) to Window(visible = listOf("ad-2"), ahead = listOf("ad-5", "ad-8", "ad-11")),
        frame(6) to Window(visible = listOf("ad-8"), ahead = listOf("ad-11", "ad-14", "ad-17"), behind = listOf("ad-5")),
        // A jump back to the start: the feed cannot go any further back.
        frame(0) to Window(visible = listOf("ad-2"), ahead = listOf("ad-5")),
        // Pull to refresh: the same place with new slot keys.
        frame(0, slotAt = refreshed) to Window(visible = listOf("new-2"), ahead = listOf("new-5")),
    )

    @Test
    fun `resting just below the start loads the next slot and keeps it on the way down`() {
        val slotAt = slotsAt(0, 6, 12, 18)
        assertWindows(
            frame(6, slotAt = slotAt) to Window(visible = listOf("ad-6"), ahead = listOf("ad-12", "ad-18"), behind = listOf("ad-0")),
            frame(0, offset = 30, slotAt = slotAt) to Window(visible = listOf("ad-0"), ahead = listOf("ad-6")),
            // A slot is before the viewport again, but the feed has not moved a full row down yet.
            frame(1, offset = 0, slotAt = slotAt) to Window(ahead = listOf("ad-0"), behind = listOf("ad-6")),
            // A full row down turns the direction forward.
            frame(1, offset = 30, slotAt = slotAt) to Window(ahead = listOf("ad-6", "ad-12", "ad-18"), behind = listOf("ad-0")),
        )
    }

    @Test
    fun `a grid resting just below the start loads the next slot`() {
        // Two columns and three rows on screen, so a line is two indexes.
        val slotAt = slotsAt(3, 9, 15, 21)
        assertWindows(
            frame(line = 4, indexes = 8..13, slotAt = slotAt) to
                Window(visible = listOf("ad-9"), ahead = listOf("ad-15", "ad-21"), behind = listOf("ad-3")),
            frame(line = 0, indexes = 0..5, offset = 20, slotAt = slotAt) to
                Window(visible = listOf("ad-3"), ahead = listOf("ad-9")),
        )
    }

    @Test
    fun `a refresh in the middle after scrolling back keeps loading towards the start`() = assertWindows(
        frame(16) to Window(visible = listOf("ad-17"), ahead = listOf("ad-20"), behind = listOf("ad-14")),
        frame(13) to Window(visible = listOf("ad-14"), ahead = listOf("ad-11", "ad-8", "ad-5"), behind = listOf("ad-17")),
        frame(13, slotAt = refreshed) to
            Window(visible = listOf("new-14"), ahead = listOf("new-11", "new-8", "new-5"), behind = listOf("new-17")),
    )

    @Test
    fun `placeholders that load before the viewport take the prefetch back`() {
        // Rows 0 to 9 are Paging placeholders, so no slot is known there yet.
        val placeholders = slotsAt(11, 14, 17, 20)
        assertWindows(
            frame(16, slotAt = placeholders) to Window(visible = listOf("ad-17"), ahead = listOf("ad-20"), behind = listOf("ad-14")),
            frame(10, slotAt = placeholders) to Window(visible = listOf("ad-11"), ahead = listOf("ad-14")),
            frame(10) to Window(visible = listOf("ad-11"), ahead = listOf("ad-8", "ad-5", "ad-2"), behind = listOf("ad-14")),
        )
    }

    @Test
    fun `rows inserted before the start keep the next slot loading`() {
        val inserted: (Int) -> NativeAdSlot? = { index ->
            if (index == 7) NativeAdSlot("older-7", placement) else everyThirdRow(index - 10)
        }
        assertWindows(
            frame(6) to Window(visible = listOf("ad-8"), ahead = listOf("ad-11", "ad-14", "ad-17"), behind = listOf("ad-5")),
            frame(0) to Window(visible = listOf("ad-2"), ahead = listOf("ad-5")),
            // Ten older rows arrive and the list keeps its place by key.
            frame(10, itemCount = 40, slotAt = inserted) to
                Window(visible = listOf("ad-2"), ahead = listOf("ad-5", "ad-8", "ad-11"), behind = listOf("older-7")),
        )
    }

    @Test
    fun `a page appended at the end is prefetched when it arrives`() = assertWindows(
        // The end of the loaded rows, which is only temporary in a paged feed.
        frame(7, itemCount = 11) to Window(visible = listOf("ad-8"), behind = listOf("ad-5")),
        frame(7, itemCount = 30) to Window(visible = listOf("ad-8"), ahead = listOf("ad-11", "ad-14", "ad-17"), behind = listOf("ad-5")),
    )

    /** Feeds the frames to one binding, in order, and checks the window each of them publishes. */
    private fun assertWindows(vararg expected: Pair<NativeAdViewportInput, Window>) {
        val session = RecordingSession()
        val binding = NativeAdViewportSessionBinding(session, policy)
        expected.forEach { (frame, _) -> binding.update(frame) }
        assertEquals(expected.map { it.second }, session.windows)
    }

    /** One measured frame starting at [line]: a list with four rows on screen unless [indexes] says otherwise. */
    private fun frame(
        line: Int,
        offset: Int = 0,
        indexes: IntRange = line..line + 3,
        itemCount: Int = 30,
        slotAt: (Int) -> NativeAdSlot? = everyThirdRow,
    ) = NativeAdViewportInput(resolveNativeAdViewport(indexes.toList(), itemCount, policy, slotAt), line, offset)

    private fun slotsAt(vararg indexes: Int): (Int) -> NativeAdSlot? = { index ->
        index.takeIf { it in indexes }?.let { NativeAdSlot("ad-$it", placement) }
    }

    private data class Window(
        val visible: List<String> = emptyList(),
        val ahead: List<String> = emptyList(),
        val behind: List<String> = emptyList(),
    )

    private class RecordingSession : NativeAdSession {
        override val key: String = "recording"
        override val policy: NativeAdSessionPolicy = NativeAdSessionPolicy()
        override val state: StateFlow<NativeAdSessionState> = MutableStateFlow(NativeAdSessionState(false, emptyMap()))
        val windows = mutableListOf<Window>()

        override fun updateWindow(window: NativeAdWindow) {
            windows += Window(window.visible.keys(), window.prefetchAhead.keys(), window.retainBehind.keys())
        }

        override fun deactivate() = Unit
        override fun close() = Unit

        private fun List<NativeAdSlot>.keys(): List<String> = map(NativeAdSlot::key)
    }
}
