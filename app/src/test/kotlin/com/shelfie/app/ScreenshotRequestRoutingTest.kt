package com.shelfie.app

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.ScreenshotOpenRequest
import org.junit.Test

class ScreenshotRequestRoutingTest {

    @Test
    fun `shell consumes exact request before opening its screenshot`() {
        val events = mutableListOf<String>()
        val request = ScreenshotOpenRequest(screenshotId = 42L, reminderToken = 1_000L)

        val routed = routeScreenshotRequest(
            request = request,
            consume = {
                events += "consume:${it.screenshotId}:${it.reminderToken}"
                true
            },
            open = { events += "open:$it" },
        )

        assertThat(routed).isTrue()
        assertThat(events)
            .containsExactly("consume:42:1000", "open:42")
            .inOrder()
    }

    @Test
    fun `stale request that cannot be consumed never opens`() {
        var opened = false
        val routed = routeScreenshotRequest(
            request = ScreenshotOpenRequest(42L, 1_000L),
            consume = { false },
            open = { opened = true },
        )

        assertThat(routed).isFalse()
        assertThat(opened).isFalse()
    }

    @Test
    fun `later reminder token for same screenshot is independently routable`() {
        val consumed = mutableListOf<ScreenshotOpenRequest>()
        val opened = mutableListOf<Long>()
        val consume: (ScreenshotOpenRequest) -> Boolean = {
            consumed += it
            true
        }

        assertThat(
            routeScreenshotRequest(
                ScreenshotOpenRequest(42L, 1_000L),
                consume,
                opened::add,
            ),
        ).isTrue()
        assertThat(
            routeScreenshotRequest(
                ScreenshotOpenRequest(42L, 2_000L),
                consume,
                opened::add,
            ),
        ).isTrue()

        assertThat(consumed.map { it.reminderToken }).containsExactly(1_000L, 2_000L).inOrder()
        assertThat(opened).containsExactly(42L, 42L).inOrder()
    }

    @Test
    fun `shell ignores an absent request`() {
        var calls = 0

        assertThat(
            routeScreenshotRequest(null, consume = { calls++; true }, open = { calls++ }),
        ).isFalse()
        assertThat(calls).isEqualTo(0)
    }
}
