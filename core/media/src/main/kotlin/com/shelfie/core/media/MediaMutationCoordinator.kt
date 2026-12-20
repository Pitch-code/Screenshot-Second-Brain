package com.shelfie.core.media

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes picker-file and deletion mutations that cross Room and the filesystem.
 *
 * This is deliberately a dependency-free leaf singleton so both [PickerImporter]
 * and [ScreenshotDeleter] receive the same process-wide mutex without creating a DI
 * cycle. The lock order is media mutation -> [IndexCoordinator] ->
 * [RuleMutationCoordinator] -> Room. Code holding a later lock must never acquire
 * this one.
 */
@Singleton
class MediaMutationCoordinator @Inject constructor() {
    private val mutex = Mutex()

    suspend fun <T> withMutationLock(block: suspend () -> T): T =
        mutex.withLock { block() }
}
