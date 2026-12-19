package com.shelfie.core.database

import com.shelfie.core.database.dao.ScreenshotDao
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Recovers queue claims left behind by an earlier process.
 *
 * Every queue selection and direct claim waits for this barrier. The first caller
 * requeues stale IN_PROGRESS rows while holding [mutex]; later callers return
 * without touching the database. This ordering matters: running recovery at each
 * worker start could reset a claim that another worker is actively processing in
 * this same process.
 *
 * A failed recovery is not marked complete. The failure reaches the caller, and a
 * later entry point may retry before selecting or claiming any work.
 */
@Singleton
class IndexRecoveryBarrier @Inject constructor(
    private val dao: ScreenshotDao,
) {
    private val mutex = Mutex()

    @Volatile
    private var recoveryComplete = false

    suspend fun awaitRecovery() {
        if (recoveryComplete) return

        mutex.withLock {
            if (!recoveryComplete) {
                dao.requeueStaleInProgress()
                recoveryComplete = true
            }
        }
    }
}
