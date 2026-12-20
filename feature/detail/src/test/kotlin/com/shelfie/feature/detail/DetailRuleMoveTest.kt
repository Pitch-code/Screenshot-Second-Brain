package com.shelfie.feature.detail

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DetailRuleMoveTest {

    @Test
    fun `manual move commits before optional rule failure`() = runTest {
        var moved = false

        moveManuallyThenCreateOptionalRule(
            move = { moved = true },
            createRule = { error("DataStore unavailable") },
        )

        assertThat(moved).isTrue()
    }

    @Test
    fun `manual move survives optional rule cancellation`() = runTest {
        var moved = false
        var cancellationObserved = false

        try {
            moveManuallyThenCreateOptionalRule(
                move = { moved = true },
                createRule = { throw CancellationException("screen closed") },
            )
        } catch (_: CancellationException) {
            cancellationObserved = true
        }

        assertThat(moved).isTrue()
        assertThat(cancellationObserved).isTrue()
    }
}
