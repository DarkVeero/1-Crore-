package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementItem
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupItem
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.notifications.ReminderScheduler
import com.example.sync.NetworkMonitor
import com.example.ui.MainViewModel
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// Round 8 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound8Test {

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
        GroupRepository.resetForTest(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    // P1: deletion guard lock handoff — while begin is still
    // waiting out an in-flight tap write, the pending guard is
    // already visible and a fresh tap refuses instead of
    // queueing a write behind the mutex.
    @Test
    fun deletionGuardHandoffRefusesTapWhileBeginWaits() = runBlocking {
        val userId = "r8a_handoff_user"
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "A",
                setupCompleted = true
            )
        )
        // Hold the tap-write mutex as an in-flight tap would.
        WidgetAndFloatingBridge.deletionWriteMutex.lock()
        val beginThread = Thread {
            WidgetAndFloatingBridge.beginAccountDeletion(context, userId)
        }
        beginThread.isDaemon = true
        beginThread.start()
        try {
            val deadline = System.currentTimeMillis() + 3_000L
            while (!WidgetAndFloatingBridge.isDeletionInProgress(context, userId) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(10L)
            }
            assertTrue(
                "pending guard must be visible while begin waits",
                WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
            )
            assertTrue("begin must still be waiting", beginThread.isAlive)
            val tap = WidgetAndFloatingBridge.incrementCountAndSync(
                context, db = db, userIdOverride = userId
            )
            assertFalse("tap during handoff must refuse", tap.accepted)
        } finally {
            WidgetAndFloatingBridge.deletionWriteMutex.unlock()
        }
        beginThread.join(3_000L)
        assertFalse(beginThread.isAlive)
        assertTrue(
            "persisted guard stands after handoff",
            WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
        )
        assertEquals(
            0L,
            db.dailyCountDao().getDay(userId, LocalDate.now().toString())?.count ?: 0L
        )
        WidgetAndFloatingBridge.endAccountDeletion(context, userId)
        assertFalse(WidgetAndFloatingBridge.isDeletionInProgress(context, userId))
        Unit
    }

    // P2: tombstone timeout param is honoured — a zero budget
    // fails at once, a 1ms budget does not run the old 4s.
    @Test
    fun announcementTombstoneHonoursTimeoutParam() = runBlocking {
        val zero = repo().writeAnnouncementTombstone("r8a_ann", timeoutMs = 0L)
        assertTrue(zero.isFailure)
        assertTrue(zero.exceptionOrNull() is TimeoutException)

        val started = System.currentTimeMillis()
        val tiny = repo().writeAnnouncementTombstone("r8a_ann", timeoutMs = 1L)
        val elapsed = System.currentTimeMillis() - started
        assertTrue("1ms budget must not succeed offline", tiny.isFailure)
        assertTrue(
            "1ms budget must not run the hardcoded 4s (was ${elapsed}ms)",
            elapsed < 2_000L
        )
        Unit
    }

    // P2: restore reads/judges the profile inside the Room
    // transaction — a stale backup still cannot revert a newer
    // local profile, and its days still restore.
    @Test
    fun restoreKeepsNewerLocalProfileAndRestoresDays() = runBlocking {
        val userId = "r8a_restore_user"
        val now = System.currentTimeMillis()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId,
                displayName = "Newer Name",
                dailyTarget = 3100,
                setupCompleted = true,
                startedAtMillis = now - 86_400_000L,
                updatedAtMillis = now,
                displayNameUpdatedAtMillis = now,
                dailyTargetUpdatedAtMillis = now
            )
        )
        val today = LocalDate.now().toString()
        val backup = """
            {
              "app": "1 Crore",
              "version": 2,
              "exportedAtMillis": ${now - 86_400_000L},
              "profile": {
                "displayName": "Older Name",
                "dailyTarget": 2600,
                "startedAtMillis": ${now - 86_400_000L}
              },
              "dailyCounts": [
                {"dateKey": "$today", "count": 123,
                 "updatedAtMillis": ${now - 86_400_000L}}
              ],
              "customCounters": []
            }
        """.trimIndent()
        val result = repo().restoreBackupJson(userId, backup)
        assertTrue("restore must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        val profile = db.userProfileDao().getProfile(userId)
        assertNotNull(profile)
        assertEquals("Newer Name", profile!!.displayName)
        assertEquals(3100, profile.dailyTarget)
        assertEquals(123L, db.dailyCountDao().getDay(userId, today)?.count)
        Unit
    }

    // P2: reminder cancelAll teardown runs under the deletion
    // guard lock — it cannot clear config/alarms/work while a
    // schedule section holds the lock, and completes after.
    @Test
    fun reminderCancelAllWaitsForGuardLock() = runBlocking {
        ReminderScheduler.resetForTest(context)
        ReminderScheduler.scheduleReminders(
            context, enabled = true, r1Hour = 18, r1Minute = 30,
            r2Hour = 21, r2Minute = 15, userId = "r8a_reminder_user"
        )
        assertNotNull(ReminderScheduler.getSavedScheduleConfig(context))

        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            WidgetAndFloatingBridge.withDeletionGuardLock {
                lockHeld.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }
        holder.isDaemon = true
        holder.start()
        assertTrue(lockHeld.await(3, TimeUnit.SECONDS))

        val cancelDone = CountDownLatch(1)
        val canceller = Thread {
            runBlocking { ReminderScheduler.cancelAll(context) }
            cancelDone.countDown()
        }
        canceller.isDaemon = true
        canceller.start()
        try {
            Thread.sleep(400L)
            assertTrue(
                "cancelAll must wait for the guard lock",
                canceller.isAlive
            )
            assertNotNull(
                "config must survive until the lock frees",
                ReminderScheduler.getSavedScheduleConfig(context)
            )
        } finally {
            releaseLock.countDown()
        }
        assertTrue(cancelDone.await(5, TimeUnit.SECONDS))
        holder.join(3_000L)
        canceller.join(3_000L)
        assertNull(ReminderScheduler.getSavedScheduleConfig(context))
        Unit
    }

    // P2: backup group duplicate stamp is bounded — a
    // far-future duplicate cannot win, and a lone poisoned
    // stamp is normalized instead of riding into the registry.
    @Test
    fun backupGroupDuplicateStampIsBounded() {
        val now = System.currentTimeMillis()
        val json = """
            {
              "app": "1 Crore",
              "groups": [
                {"id": "g1", "name": "Legit Newer",
                 "updatedAtMillis": ${now - 1_000L}},
                {"id": "g1", "name": "Poisoned",
                 "updatedAtMillis": ${Long.MAX_VALUE}},
                {"id": "g2", "name": "Lone Poisoned",
                 "updatedAtMillis": ${Long.MAX_VALUE}}
              ]
            }
        """.trimIndent()
        val payload = BackupCodec.decode(json)
        assertEquals(2, payload.groups.size)
        val g1 = payload.groups.first { it.optString("id") == "g1" }
        assertEquals("Legit Newer", g1.optString("name"))
        assertEquals(now - 1_000L, g1.optLong("updatedAtMillis"))
        val g2 = payload.groups.first { it.optString("id") == "g2" }
        assertEquals(0L, g2.optLong("updatedAtMillis"))
    }

    // P1 + P2: launchTracked refuses during delete (callback
    // fires, block never runs), and a failed delete re-attaches
    // the open-group listener it detached.
    @Test
    fun failedDeleteReattachesListenerAndTrackedJobsRefuse() = runBlocking {
        val userId = "r8a_vm_user"
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Amina",
                setupCompleted = true,
                startedAtMillis = now - 86_400_000L
            )
        )
        val group = GroupItem(
            id = "r8a_group_1",
            name = "R8 Group",
            inviteCode = "R8CODE",
            type = GroupType.MAIN_DUROOD,
            creatorUserId = userId,
            ownerUserIds = listOf(userId),
            members = listOf(
                GroupMemberProgress(
                    userId = userId, displayName = "Amina",
                    todayCount = 10L, todayDateKey = today,
                    lifetimeTotalCount = 10L, updatedAtMillis = now
                )
            ),
            createdAtMillis = now - 86_400_000L,
            updatedAtMillis = now
        )
        GroupRepository.upsertGroupLocally(context, group)

        val viewModel = MainViewModel(
            repository = repo(),
            currentUserId = userId,
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
        var attachCalls = 0
        var detachCalls = 0
        viewModel.groupListenerAttachHook = { _, _ ->
            attachCalls++
            ({ detachCalls++ })
        }
        // Cluster A round 3 (flake, CI 51108554032): the
        // delete coroutine runs on Main.immediate, so when
        // every job it cancels had already settled, the
        // whole offline-failure restore ran INLINE inside
        // deleteAccount() and the listener was re-attached
        // (count 1) before the "detached" assert below —
        // pass/fail depended on whether a VM init job was
        // still active to suspend the delete at its join.
        // Hold the open-group refresh job (one of the jobs
        // the delete cancels and joins) on a gate the
        // cancellation cannot cut through: the delete then
        // deterministically stays in flight at that join
        // until the test releases the gate, well inside
        // its 10s mutation-wait bound. The restore's own
        // refresh re-enters the hook after the gate is
        // completed and passes straight through.
        val refreshGate =
            kotlinx.coroutines.CompletableDeferred<Unit>()
        var refreshEntered = false
        viewModel.groupSingleRefreshHook = { groupId ->
            if (!refreshGate.isCompleted) {
                refreshEntered = true
                kotlinx.coroutines.withContext(
                    kotlinx.coroutines.NonCancellable
                ) { refreshGate.await() }
            }
            GroupRepository.getGroupById(context, groupId)
        }
        viewModel.groupBatchFlushHook = { _, _ -> }
        val vmStore = androidx.lifecycle.ViewModelStore()
        vmStore.put("r8a_vm", viewModel)
        try {
            ShadowLooper.idleMainLooper()
            viewModel.openGroupDetail(group.id)
            // Bounded wait until the refresh job is parked
            // on the gate (see above) — only then is the
            // delete's in-flight window deterministic.
            val refreshDeadline =
                System.currentTimeMillis() + 3_000L
            while (!refreshEntered &&
                System.currentTimeMillis() < refreshDeadline
            ) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20L)
            }
            assertTrue(
                "open-group refresh must reach the gate",
                refreshEntered
            )
            assertEquals(1, attachCalls)
            assertEquals(1, viewModel.getOpenGroupListenerCountForTest())

            // Delete starts offline (Robolectric default), so
            // it fails before any destructive step and restores.
            assertFalse(
                "test requires the offline delete path",
                NetworkMonitor.isCurrentlyOnline(context)
            )
            viewModel.deleteAccount { }
            assertEquals(
                "listener detached for the delete",
                0, viewModel.getOpenGroupListenerCountForTest()
            )
            // A tracked mutation launched during the delete is
            // refused at entry and its callback still fires.
            var completion: Pair<Boolean, String>? = null
            viewModel.deleteAnnouncement(
                AnnouncementItem(id = "r8a_ann_1", title = "T", body = "B")
            ) { ok, message -> completion = ok to message }
            assertNotNull(
                "onRejected must fire during delete", completion
            )
            assertFalse(completion!!.first)

            // Release the refresh job: the delete's join
            // settles, the offline check fails it, and the
            // restore re-attaches the listener.
            refreshGate.complete(Unit)
            val deadline = System.currentTimeMillis() + 5_000L
            while ((viewModel.getOpenGroupListenerCountForTest() != 1 ||
                    WidgetAndFloatingBridge.isDeletionInProgress(context, userId)) &&
                System.currentTimeMillis() < deadline
            ) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20L)
            }
            assertEquals(
                "failed delete must re-attach the listener",
                1, viewModel.getOpenGroupListenerCountForTest()
            )
            assertEquals(2, attachCalls)
            assertEquals(1, detachCalls)
            assertFalse(
                "guard released after failed delete",
                WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
            )
        } finally {
            // Never leak the parked refresh job past a
            // failed assert above.
            refreshGate.complete(Unit)
            vmStore.clear()
            ShadowLooper.idleMainLooper()
        }
        Unit
    }
}
