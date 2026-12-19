package com.shelfie.core.media

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialises rule-definition mutations with commits that depend on a user rule.
 *
 * Rules live in DataStore while rule ownership lives in Room, so neither store can
 * provide a transaction spanning the whole change. This process-wide guard closes
 * that gap: add, repoint, and remove operations hold it across both stores, and an
 * index result that tentatively matched a rule revalidates and commits under the
 * same lock.
 *
 * The coordinator deliberately has no storage dependencies. Keeping it as a small
 * leaf dependency lets both [ScreenshotRepository] and [ScreenshotIndexer] share it
 * without introducing a dependency cycle.
 */
@Singleton
class RuleMutationCoordinator @Inject constructor() {
    private val mutex = Mutex()

    suspend fun <T> withRuleLock(block: suspend () -> T): T = mutex.withLock { block() }
}
