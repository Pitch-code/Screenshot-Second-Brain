package com.shelfie.core.media

import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialises rule-definition mutations with commits that depend on a rule snapshot.
 *
 * Rules live in DataStore while rule ownership lives in Room, so neither store can
 * provide a transaction spanning the whole change. This process-wide guard closes
 * that gap. [generation] cheaply tells an indexer whether its batch snapshot became
 * stale while OCR was running; changed generations are reclassified under this lock
 * immediately before the final Room commit.
 *
 * The coordinator deliberately has no storage dependencies. Keeping it as a small
 * leaf dependency lets the repository, coordinator, refresher, and indexer share it
 * without introducing a dependency cycle.
 */
@Singleton
class RuleMutationCoordinator @Inject constructor() {
    private val mutex = Mutex()
    private val generation = AtomicLong(0L)

    fun generation(): Long = generation.get()

    /** Call while holding [withRuleLock], after a durable rule definition changes. */
    fun markRulesChanged(): Long = generation.incrementAndGet()

    suspend fun <T> withRuleLock(block: suspend () -> T): T = mutex.withLock { block() }
}
