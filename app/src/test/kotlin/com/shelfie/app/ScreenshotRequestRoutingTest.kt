package com.shelfie.app

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ScreenshotRequestRoutingTest {

    @Test
    fun `shell opens then consumes one valid screenshot request`() {
        val events = mutableListOf<String>()

        val routed = routeScreenshotRequest(
            requestedScreenshotId = 42L,
            open = { events += "open:$it" },
            consume = { events += "consume:$it" },
        )

        assertThat(routed).isTrue()
        assertThat(events).containsExactly("open:42", "consume:42").inOrder()
    }

    @Test
    fun `shell ignores an absent or invalid request`() {
        var calls = 0

        assertThat(
            routeScreenshotRequest(null, open = { calls++ }, consume = { calls++ }),
        ).isFalse()
        assertThat(
            routeScreenshotRequest(0L, open = { calls++ }, consume = { calls++ }),
        ).isFalse()
        assertThat(calls).isEqualTo(0)
    }
}
