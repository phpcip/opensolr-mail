package com.opensolr.mail.ui

import android.view.Choreographer
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.layout.PrefetchRequest
import androidx.compose.foundation.lazy.layout.PrefetchRequestScope
import androidx.compose.foundation.lazy.layout.PrefetchScheduler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/** A list whose next row is ready before it comes in: built ahead, after a frame is drawn, never in the frame that brings it in. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun rememberRowAhead(key: Any? = null): LazyListPrefetchStrategy {
    val view = LocalView.current
    return remember(view, key) {
        val usual = LazyListPrefetchStrategy()
        object : LazyListPrefetchStrategy by usual {
            override val prefetchScheduler: PrefetchScheduler = OneRowPerFrame(view)
        }
    }
}

/**
 * Compose builds ahead only what it expects to fit in what is left of a frame; a row that does not was then built as it
 * came in, in the same frame as the scroll and the tick. Here each drawn frame is followed by one row, and a late frame by none.
 */
@OptIn(ExperimentalFoundationApi::class)
private class OneRowPerFrame(private val view: View) : PrefetchScheduler, PrefetchRequestScope, Choreographer.FrameCallback, Runnable {
    private val waiting = ArrayDeque<PrefetchRequest>()
    private var asked = false
    private var frameAt = 0L
    private var skipped = 0

    override fun schedulePrefetch(prefetchRequest: PrefetchRequest) {
        waiting.addLast(prefetchRequest)
        ask()
    }

    private fun ask() {
        if (asked || waiting.isEmpty()) return
        asked = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameAt = frameTimeNanos
        // after the frame is measured and drawn
        view.post(this)
    }

    override fun run() {
        asked = false
        val began = System.nanoTime()
        val frame = (1e9f / (view.display?.refreshRate ?: 60f)).toLong()
        if (began - frameAt < frame || skipped >= MOST_SKIPPED) {
            skipped = 0
            // one no longer needed takes no time, so the next one goes in its place
            while (waiting.isNotEmpty() && System.nanoTime() - began < NOTHING_NANOS) {
                if (!with(waiting.first()) { execute() }) waiting.removeFirst()
            }
        } else skipped++
        ask()
    }

    override fun availableTimeNanos(): Long = Long.MAX_VALUE

    private companion object {
        const val MOST_SKIPPED = 2
        const val NOTHING_NANOS = 300_000L
    }
}
