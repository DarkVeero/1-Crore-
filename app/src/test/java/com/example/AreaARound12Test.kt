package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.remote.FirestoreCustomCounter
import com.example.data.remote.FirestoreDailyCount
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.sync.SyncWorker
import com.example.ui.BackupTransferState
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 12 Area A regression tests (written, not run here).
// P2-1 (rememberSaveable auth generation) is composition
// state — covered by the session-key tests in Round 11 and
// verified by inspection; no unit seam exists for rotation.
@RunWith(RobolectricTestRunner::class)
class AreaARound12Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        db.close()
    }

    // P2-2: heal payload comes from the FRESH salvage with
    // stamps/target bounded — a far-future manual stamp and
    // an over-cap target/count never write back raw.
    @Test
    fun healedFieldsUseFreshSalvageBounded() {
        val now = 1_700_000_000_000L
        val freshDay = FirestoreDailyCount(
            id = "2026-12-15", userId = "u", dateKey = "2026-12-15",
            count = DuroodRepository.MAX_COUNT + 5L,
            clientUpdatedAt = now + 365L * 86_400_000L,
            manualEditAtMillis = now - 1000L,
            dailyTarget = 99_000_000
        )
        val dayFields = DuroodRepository.healedDayFields(
            "u", freshDay, nowMillis = now
        )
        assertEquals(
            DuroodRepository.MAX_COUNT, dayFields["count"]
        )
        assertEquals(
            now + 7L * 86_400_000L, dayFields["clientUpdatedAt"]
        )
        assertEquals(now - 1000L, dayFields["manualEditAtMillis"])
        // Round 45 Area A F1: an unrecorded target
        // is OMITTED — writing 0 rejected the heal
        // under the rules (1..10M when present).
        assertEquals(null, dayFields["dailyTarget"])

        // Fresh rename/target win over local; malformed
        // defaults ("Counter"/1) fall back to local.
        val freshCounter = FirestoreCustomCounter(
            id = "c1", userId = "u", name = "Fresh Name",
            targetCount = 500L, currentCount = 42L,
            clientUpdatedAt = now, manualEditAtMillis = 0L
        )
        val counterFields = DuroodRepository.healedCounterFields(
            uid = "u", fresh = freshCounter,
            localName = "Local Name", localTargetCount = 100L,
            nowMillis = now
        )
        assertEquals("Fresh Name", counterFields["name"])
        assertEquals(500L, counterFields["targetCount"])
        assertEquals(42L, counterFields["currentCount"])

        val defaulted = DuroodRepository.healedCounterFields(
            uid = "u",
            fresh = freshCounter.copy(name = "Counter", targetCount = 1L),
            localName = "Local Name", localTargetCount = 100L,
            nowMillis = now
        )
        assertEquals("Local Name", defaulted["name"])
        assertEquals(100L, defaulted["targetCount"])
    }

    // P2-3: a slower first restore read cannot overwrite the
    // second pick or clear its in-flight flag.
    @Test
    fun restoreClaimSupersedesSlowerFirstPick() {
        val transfer = BackupTransferState()
        val first = transfer.claimRestoreRead()
        assertTrue(transfer.restoreReadInFlight.value)
        val second = transfer.claimRestoreRead()
        // Second (faster) read lands first and stashes.
        assertTrue(transfer.stashPendingRestore("second", second))
        assertTrue(transfer.finishRestoreRead(second))
        assertFalse(transfer.restoreReadInFlight.value)
        // Slower first read lands last: discarded entirely.
        assertFalse(transfer.stashPendingRestore("first", first))
        assertFalse(transfer.finishRestoreRead(first))
        assertEquals("second", transfer.pendingRestoreJson.value)
        assertFalse(transfer.isRestoreClaimCurrent(first))
    }

    // P3-1 + P3-2: invalid-id warning exists; malformed doc
    // counts as present for the delete intent.
    @Test
    fun invalidDocWarningAndMalformedDeletePresence() {
        assertNull(DuroodRepository.invalidCloudDocWarning("day", 0))
        assertTrue(
            DuroodRepository.invalidCloudDocWarning("day", 2)!!
                .contains("invalid id")
        )
        assertTrue(
            DuroodRepository.deletedCounterCloudDocPresent(
                inCloudMap = false, inMalformedSet = true
            )
        )
        assertTrue(
            DuroodRepository.deletedCounterCloudDocPresent(
                inCloudMap = true, inMalformedSet = false
            )
        )
        assertFalse(
            DuroodRepository.deletedCounterCloudDocPresent(
                inCloudMap = false, inMalformedSet = false
            )
        )
    }

    // P3-3: delete fence claim token — second claim refused,
    // stale token cannot release, owner token can.
    @Test
    fun deleteClaimTokenLifecycle() {
        val transfer = BackupTransferState()
        val token = transfer.claimDeleteConfirmToken()
        assertNotNull(token)
        assertTrue(transfer.deleteConfirmInFlight.value)
        assertNull(transfer.claimDeleteConfirmToken())
        assertFalse(transfer.clearDeleteConfirm(token!! + 99L))
        assertTrue(transfer.deleteConfirmInFlight.value)
        assertTrue(transfer.clearDeleteConfirm(token))
        assertFalse(transfer.deleteConfirmInFlight.value)
        // Re-claim after abandon (wrong password retry).
        assertNotNull(transfer.claimDeleteConfirmToken())
    }

    // P3-4: atomic count-check insert — cap and existing row.
    @Test
    fun insertCounterIfUnderCapIsAtomicGate() = runBlocking {
        val dao = db.customCounterDao()
        fun counter(id: String) = CustomCounterEntity(
            id = id, userId = "cap_user", name = id,
            targetCount = 100L, currentCount = 0L,
            pendingSync = false, isDeleted = false,
            createdAtMillis = 1L, updatedAtMillis = 1L
        )
        assertEquals(1, dao.insertCounterIfUnderCap(counter("a"), cap = 2))
        assertEquals(1, dao.insertCounterIfUnderCap(counter("b"), cap = 2))
        assertEquals(
            "cap reached", 0,
            dao.insertCounterIfUnderCap(counter("c"), cap = 2)
        )
        assertEquals(
            "existing row never overwritten", -1,
            dao.insertCounterIfUnderCap(counter("a"), cap = 2)
        )
        assertEquals(2, dao.getActiveCounters("cap_user").size)
        Unit
    }

    // P3-5: delta push final count capped; increment only
    // within cap.
    @Test
    fun deltaPushCappedAtMaxCount() {
        val max = DuroodRepository.MAX_COUNT
        assertTrue(DuroodRepository.deltaPushWithinCap(max - 10L, 10L))
        assertFalse(DuroodRepository.deltaPushWithinCap(max - 10L, 11L))
        assertFalse(DuroodRepository.deltaPushWithinCap(max, 1L))
        assertEquals(max, DuroodRepository.cappedDeltaFinalCount(max - 10L, 11L))
        assertEquals(max, DuroodRepository.cappedDeltaFinalCount(max, 50L))
        assertEquals(150L, DuroodRepository.cappedDeltaFinalCount(100L, 50L))
    }

    // P3-6: catch-up fires both due slots, in order; sent or
    // yesterday slots excluded.
    @Test
    fun dueCatchUpSlotsIncludesBoth() {
        val zone = ZoneId.of("Asia/Karachi")
        val now = ZonedDateTime.of(2026, 12, 15, 22, 30, 0, 0, zone)
        val due1 = now.withHour(18).withMinute(0)
            .toInstant().toEpochMilli()
        val due2 = now.withHour(21).withMinute(0)
            .toInstant().toEpochMilli()
        assertEquals(
            listOf(1, 2),
            ReminderScheduler.dueCatchUpSlots(
                due1, due2, now, null, null
            )
        )
        assertEquals(
            listOf(2),
            ReminderScheduler.dueCatchUpSlots(
                due1, due2, now, "2026-12-15", null
            )
        )
        val yesterday = due1 - 86_400_000L
        assertEquals(
            listOf(2),
            ReminderScheduler.dueCatchUpSlots(
                yesterday, due2, now, null, null
            )
        )
        assertEquals(
            emptyList<Int>(),
            ReminderScheduler.dueCatchUpSlots(0L, 0L, now, null, null)
        )
    }

    // P3-7: persisted pill restore decision matrix; gated
    // restore with nothing persisted does not run.
    @Test
    fun persistedRestoreActionMatrix() {
        val none = FloatingCounterManager.PersistedRestoreAction.NONE
        val restore = FloatingCounterManager.PersistedRestoreAction.RESTORE
        val stop = FloatingCounterManager.PersistedRestoreAction.STOP
        assertEquals(
            none,
            FloatingCounterManager.persistedRestoreAction(
                persistedRunning = false, actuallyRunning = false,
                canDrawOverlays = true, canEnable = true
            )
        )
        assertEquals(
            none,
            FloatingCounterManager.persistedRestoreAction(
                persistedRunning = true, actuallyRunning = true,
                canDrawOverlays = true, canEnable = true
            )
        )
        assertEquals(
            restore,
            FloatingCounterManager.persistedRestoreAction(
                persistedRunning = true, actuallyRunning = false,
                canDrawOverlays = true, canEnable = true
            )
        )
        assertEquals(
            stop,
            FloatingCounterManager.persistedRestoreAction(
                persistedRunning = true, actuallyRunning = false,
                canDrawOverlays = false, canEnable = true
            )
        )
        assertEquals(
            stop,
            FloatingCounterManager.persistedRestoreAction(
                persistedRunning = true, actuallyRunning = false,
                canDrawOverlays = true, canEnable = false
            )
        )
        assertFalse(
            FloatingCounterManager.restorePersistedFloatingMode(context)
        )
        assertFalse(FloatingCounterManager.isPersistedRunning(context))
    }

    // P3-8: cancellation rethrown; group half gated on the
    // same signed-in account.
    @Test
    fun syncWorkerCancellationAndSignOutGate() = runBlocking {
        try {
            SyncWorker.runCatchingCancellable<Unit> {
                throw CancellationException("cancelled")
            }
            fail("CancellationException must propagate")
        } catch (_: CancellationException) {
            // expected
        }
        val failed = SyncWorker.runCatchingCancellable<Unit> {
            throw IllegalStateException("boom")
        }
        assertTrue(failed.isFailure)
        assertTrue(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = "u", expectedUid = "u",
                signedOut = false, deletionInProgress = false
            )
        )
        assertFalse(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = null, expectedUid = "u",
                signedOut = true, deletionInProgress = false
            )
        )
        assertFalse(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = "other", expectedUid = "u",
                signedOut = false, deletionInProgress = false
            )
        )
        assertFalse(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = "u", expectedUid = "u",
                signedOut = false, deletionInProgress = true
            )
        )
        Unit
    }

    // P3-9: unsynced tap counter atomic under concurrency
    // and resets exactly at the batch threshold.
    @Test
    fun unsyncedTapCounterAtomic() {
        val pool = Executors.newFixedThreadPool(8)
        repeat(50) {
            pool.submit {
                WidgetAndFloatingBridge.recordUnsyncedTap(context)
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(
            50L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        var thresholdHit = false
        repeat(50) {
            if (WidgetAndFloatingBridge.recordUnsyncedTap(context)) {
                thresholdHit = true
            }
        }
        assertTrue("threshold at 100 taps", thresholdHit)
        assertEquals(
            0L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
    }

    // P3-10: a failed picker launch releases the export
    // claim (finishExport) so the next export can claim.
    @Test
    fun exportClaimReleasedAfterPickerFailure() {
        val transfer = BackupTransferState()
        val claim = transfer.claimExport()
        assertNotNull(claim)
        assertTrue(transfer.stashExportBytes(byteArrayOf(1), claim))
        assertNull(transfer.claimExport())
        transfer.finishExport()
        assertFalse(transfer.exportInFlight.value)
        assertNull(transfer.pendingExportBytes)
        assertNotNull(transfer.claimExport())
    }

    // P3-11: same-text notice replacement — the old
    // generation's timer cannot clear the new notice.
    @Test
    fun noticeGenerationSameTextSafe() {
        val transfer = BackupTransferState()
        transfer.setNotice("Backup saved successfully.")
        val firstGeneration = transfer.noticeGeneration.value
        transfer.setNotice("Backup saved successfully.")
        val secondGeneration = transfer.noticeGeneration.value
        assertTrue(secondGeneration > firstGeneration)
        transfer.clearNoticeIfCurrent(
            "Backup saved successfully.", firstGeneration
        )
        assertEquals(
            "Backup saved successfully.", transfer.notice.value
        )
        transfer.clearNoticeIfCurrent(
            "Backup saved successfully.", secondGeneration
        )
        assertNull(transfer.notice.value)
    }
}
