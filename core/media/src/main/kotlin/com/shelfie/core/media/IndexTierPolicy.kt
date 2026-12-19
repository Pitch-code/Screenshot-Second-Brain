package com.shelfie.core.media

/** Batch sizes and deadlines for foreground and scheduled indexing. */
object IndexTierPolicy {

    /** Newest screenshots seeded during the first visible foreground pass. */
    const val IMMEDIATE_BATCH = 60

    /**
     * Queue page committed by the coordinator before the worker checks its
     * deadline. Small pages bound duplicate recovery work after process death.
     */
    const val INDEX_CHUNK = 50

    /**
     * Maximum duration of one scheduled worker page.
     *
     * Four minutes stays comfortably inside WorkManager's execution window. If
     * work remains, the worker appends a new request to the same unique chain and
     * succeeds, so normal pagination never increases retry backoff.
     */
    const val INDEX_RUN_BUDGET_MILLIS = 4L * 60L * 1000L

    /** Small queue page used when the shelf resumes and while it remains visible. */
    const val CATCH_UP_BATCH = 12

    /** Stored-text classifications refreshed per scheduled worker iteration. */
    const val CLASSIFICATION_REFRESH_CHUNK = 50

    /** Small startup pass; remaining stale rows stay with the unified worker. */
    const val CLASSIFICATION_REFRESH_FOREGROUND_BATCH = 12

    /** Periodic MediaStore reconciliation interval. */
    const val RECONCILE_INTERVAL_HOURS = 6L
}
