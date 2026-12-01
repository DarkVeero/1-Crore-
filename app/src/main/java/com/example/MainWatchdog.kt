package com.example

import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * Fix 196 (DIAGNOSTIC, temporary): the Main thread freezes after sign-in
 * (ANR confirmed 15:25:58 PKT 1 Dec, no frames drawn) but the app code has
 * no visible blocking call and /data/anr/traces.txt does not exist on this
 * device, so the exact blocking call cannot be read from the phone. This
 * watchdog runs on a background thread and watches Main: when Main stays
 * stuck in the same stack for > 3 s it logs the full Main stack trace to
 * logcat (tag "MainWatchdog"), which the next logcat will contain. Remove
 * once the real cause is found.
 */
object MainWatchdog {
    private const val TAG = "MainWatchdog"
    private const val CHECK_INTERVAL_MS = 1000L
    private const val STUCK_AFTER_CHECKS = 3
    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        thread(name = "MainWatchdog", isDaemon = true) {
            var lastStackKey = ""
            var stuckChecks = 0
            var reported = false
            while (true) {
                try {
                    Thread.sleep(CHECK_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@thread
                }
                val mainThread = Looper.getMainLooper().thread
                val stack = mainThread.stackTrace
                // Key = top 6 frames (where Main is right now).
                val key = stack.take(6).joinToString("|") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                if (key == lastStackKey && key.isNotBlank()) {
                    stuckChecks++
                    if (stuckChecks >= STUCK_AFTER_CHECKS && !reported) {
                        reported = true
                        Log.e(TAG, "MAIN STUCK for ${stuckChecks}s at ${SystemClock.uptimeMillis()} — full stack:")
                        stack.forEachIndexed { i, frame ->
                            Log.e(TAG, "  #$i $frame")
                        }
                    }
                } else {
                    lastStackKey = key
                    stuckChecks = 0
                    // Main moved on — allow one more report if it sticks again.
                    if (reported) reported = false
                }
            }
        }
    }
}
