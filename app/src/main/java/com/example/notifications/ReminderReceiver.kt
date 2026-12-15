package com.example.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Round 3 Area A P3: validate the slot; an invalid extra is
        // ignored instead of firing as slot 2.
        val slot = intent.getIntExtra(ReminderScheduler.EXTRA_SLOT, 1)
        if (!ReminderScheduler.isValidSlot(slot)) return
        val triggerMillis = intent
            .getLongExtra(ReminderScheduler.EXTRA_TRIGGER_MILLIS, 0L)
            .takeIf { it > 0L }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ReminderScheduler.evaluateAndSendReminder(
                    context = context,
                    slotOverride = slot,
                    allowCatchUp = false,
                    expectedTriggerMillis = triggerMillis
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bug-hunt 6 Dec 2026: the receiver coroutine had
                // try/finally but no catch — a throw in the reminder
                // evaluation crashed the whole app process when the
                // alarm fired. A failed reminder is a log line.
                android.util.Log.w("ReminderReceiver", "Reminder evaluation failed", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
