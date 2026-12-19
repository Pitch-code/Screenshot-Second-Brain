package com.shelfie.core.media

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Watches MediaStore for new screenshots.
 *
 * The observer is a hint, not a source of truth. OEMs may drop events and no
 * callback arrives while the process is dead, so each event runs idempotent
 * discovery and then asks the shared coordinator for a bounded queue pass.
 */
@Singleton
class ScreenshotContentObserver @Inject constructor(
    private val contentResolver: ContentResolver,
    private val repository: ScreenshotRepository,
    private val coordinator: IndexCoordinator,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Coalesces OEM callback bursts so they cannot run duplicate MediaStore scans. */
    private val discoveryMutex = Mutex()
    private var observer: ContentObserver? = null

    fun start() {
        if (observer != null) return

        val handler = Handler(Looper.getMainLooper())
        val newObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onMediaStoreChanged()
            }

            override fun onChange(selfChange: Boolean) {
                onMediaStoreChanged()
            }
        }

        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            /* notifyForDescendants = */ true,
            newObserver,
        )
        observer = newObserver
    }

    fun stop() {
        observer?.let(contentResolver::unregisterContentObserver)
        observer = null
    }

    private fun onMediaStoreChanged() {
        scope.launch {
            discoveryMutex.withLock {
                runCatching { repository.discoverNew() }

                // Do not return early when discovery finds nothing. An event for an
                // already-known row is still a useful prompt to drain pending work.
                coordinator.drain(MAX_IMMEDIATE_ON_CHANGE)
            }
        }
    }

    private companion object {
        /**
         * A notification normally represents one screenshot. Bound inline work
         * so a restore or bulk copy does not monopolise this observer scope.
         */
        const val MAX_IMMEDIATE_ON_CHANGE = 5
    }
}
