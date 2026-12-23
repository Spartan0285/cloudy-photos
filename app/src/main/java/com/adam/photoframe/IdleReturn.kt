package com.adam.photoframe

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Returns a secondary screen (Library, Shared Albums, an album, Settings) to the frame after a
 * stretch of no interaction, so the device always drifts back to showing photos. Reset on every
 * touch; cancelled while the screen isn't resumed.
 */
class IdleReturn(
    private val activity: AppCompatActivity,
    private val timeoutMs: Long = 120_000L,
    private val hold: () -> Boolean = { false },   // while true (e.g. casting), stay put and re-arm
) {
    private var job: Job? = null

    fun reset() {
        job?.cancel()
        job = activity.lifecycleScope.launch {
            delay(timeoutMs)
            if (hold()) { reset(); return@launch }   // don't drift back to the frame mid-cast
            // CLEAR_TOP brings the frame (the root) forward and clears any screens stacked above it.
            activity.startActivity(
                Intent(activity, SlideshowActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            @Suppress("DEPRECATION") activity.overridePendingTransition(0, 0)
            activity.finish()
        }
    }

    fun cancel() { job?.cancel() }
}
