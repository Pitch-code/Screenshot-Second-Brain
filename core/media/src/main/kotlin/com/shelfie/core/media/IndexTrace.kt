package com.shelfie.core.media

import android.os.Build
import android.os.Trace
import java.util.concurrent.atomic.AtomicInteger

/** Fixed, non-sensitive stages emitted to on-device system traces. */
internal enum class IndexTraceStage(val sectionName: String) {
    DECODE("shelfie-index-decode"),
    OCR("shelfie-index-ocr"),
    CLASSIFY("shelfie-index-classify"),
    VISUAL_LABEL("shelfie-index-visual-label"),
    QUALITY("shelfie-index-quality"),
    DB_WRITE("shelfie-index-db-write"),
}

private val nextTraceCookie = AtomicInteger()

/**
 * Runs [block] inside an asynchronous Android trace section when the API supports it.
 *
 * Section names come only from [IndexTraceStage], so trace buffers never receive
 * URIs, filenames, recognised text, labels, categories, ids, or extracted values.
 * Exceptions and cancellation propagate unchanged, and every opened section closes.
 */
internal suspend fun <T> traceIndexStage(
    stage: IndexTraceStage,
    block: suspend () -> T,
): T {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return block()

    val cookie = nextTraceCookie.updateAndGet { current ->
        if (current == Int.MAX_VALUE) 1 else current + 1
    }
    Trace.beginAsyncSection(stage.sectionName, cookie)
    return try {
        block()
    } finally {
        Trace.endAsyncSection(stage.sectionName, cookie)
    }
}
