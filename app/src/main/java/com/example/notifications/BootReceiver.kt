package com.example.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) {
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Fix 184 (Lane D audit): each step guarded on its own —
                // the old sequential block meant a throw in the reminder
                // reschedule (e.g. a Room read failing at boot) skipped
                // the announcement reschedule entirely, leaving alarms
                // unarmed after a reboot with no trace. Same pattern as
                // OneCroreApp's startup block.
                runCatching { ReminderScheduler.rescheduleFromSavedStateIfPossible(context) }
                    .onFailure { android.util.Log.w("BootReceiver", "Boot: reminder reschedule failed", it) }
                runCatching { com.example.announcements.AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context) }
                    .onFailure { android.util.Log.w("BootReceiver", "Boot: pending-announcement reschedule failed", it) }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
