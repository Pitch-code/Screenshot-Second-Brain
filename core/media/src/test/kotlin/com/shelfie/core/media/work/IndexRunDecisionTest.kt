package com.shelfie.core.media.work

import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.IndexBatchResult
import org.junit.Test

class IndexRunDecisionTest {

    @Test
    fun `unexpected failure uses WorkManager retry`() {
        val result = batch(unexpectedFailure = true)

        assertThat(nextIndexRunAction(result, deadlineReached = false))
            .isEqualTo(IndexRunAction.Retry)
    }

    @Test
    fun `access loss finishes without retrying`() {
        val result = batch(accessLost = true)

        assertThat(nextIndexRunAction(result, deadlineReached = false))
            .isEqualTo(IndexRunAction.Complete)
    }

    @Test
    fun `empty or drained queue finishes`() {
        val empty = IndexBatchResult(
            candidatesExisted = false,
            workMayRemain = false,
        )
        val drained = batch(workMayRemain = false)

        assertThat(nextIndexRunAction(empty, deadlineReached = false))
            .isEqualTo(IndexRunAction.Complete)
        assertThat(nextIndexRunAction(drained, deadlineReached = false))
            .isEqualTo(IndexRunAction.Complete)
    }

    @Test
    fun `work released by an empty quota pass continues`() {
        val released = IndexBatchResult(
            candidatesExisted = false,
            workMayRemain = true,
        )

        assertThat(nextIndexRunAction(released, deadlineReached = false))
            .isEqualTo(IndexRunAction.Continue)
    }

    @Test
    fun `remaining work continues before deadline`() {
        assertThat(nextIndexRunAction(batch(), deadlineReached = false))
            .isEqualTo(IndexRunAction.Continue)
    }

    @Test
    fun `remaining work at deadline enqueues continuation instead of retry`() {
        assertThat(nextIndexRunAction(batch(), deadlineReached = true))
            .isEqualTo(IndexRunAction.EnqueueContinuation)
    }

    private fun batch(
        workMayRemain: Boolean = true,
        accessLost: Boolean = false,
        unexpectedFailure: Boolean = false,
    ) = IndexBatchResult(
        candidatesExisted = true,
        workMayRemain = workMayRemain,
        accessLost = accessLost,
        unexpectedFailure = unexpectedFailure,
    )
}
