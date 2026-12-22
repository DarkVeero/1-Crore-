package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementItem
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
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
import kotlinx.coroutines.sync.withLock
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

// Round 9 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound9Test {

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
        runBlocking { ReminderScheduler.resetForTest(context) }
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

    // P1: named refresh jobs/listeners started during account
    // deletion must refuse (they escaped the cancel snapshot),
    // and a failed delete still re-attaches the listener.
    @Test
    fun namedRefreshPathsRefuseDuringDelete() = runBlocking {
        val userId = "r9a_vm_user"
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
            id = "r9a_group_1",
            name = "R9 Group",
            inviteCode = "R9CODE",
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
        viewModel.groupListenerAttachHook = { _, _ ->
            attachCalls++
            ({ })
        }
        // Triage C (round-2, previously unrun):
        // hold the delete in-flight — offline it
        // otherwise fail-restores inline on
        // Main.immediate before the during-delete
        // asserts run (listener already back).
        // The open-refresh job is in the delete's
        // cancel+join snapshot; blocking its hook
        // (non-cancellable IO latch wait) parks
        // the delete at the join until released.
        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val firstRefresh =
            java.util.concurrent.atomic.AtomicBoolean(true)
        viewModel.groupSingleRefreshHook = { groupId ->
            if (firstRefresh.compareAndSet(true, false)) {
                kotlinx.coroutines.withContext(
                    kotlinx.coroutines.Dispatchers.IO
                ) {
                    refreshEntered.countDown()
                    releaseRefresh.await(
                        10L, TimeUnit.SECONDS
                    )
                }
            }
            GroupRepository.getGroupById(context, groupId)
        }
        viewModel.groupBatchFlushHook = { _, _ -> }
        val vmStore = androidx.lifecycle.ViewModelStore()
        vmStore.put("r9a_vm", viewModel)
        try {
            ShadowLooper.idleMainLooper()
            viewModel.openGroupDetail(group.id)
            ShadowLooper.idleMainLooper()
            assertTrue(
                "open refresh must be in flight",
                refreshEntered.await(5L, TimeUnit.SECONDS)
            )
            assertEquals(1, attachCalls)
            assertEquals(1, viewModel.getOpenGroupListenerCountForTest())

            assertFalse(
                "test requires the offline delete path",
                NetworkMonitor.isCurrentlyOnline(context)
            )
            viewModel.deleteAccount { }
            assertEquals(
                "listener detached for the delete",
                0, viewModel.getOpenGroupListenerCountForTest()
            )

            // Every named refresh path refuses mid-delete: no
            // listener re-attach, no wedged period loading.
            viewModel.refreshGlobalStats()
            viewModel.refreshAnnouncements()
            viewModel.refreshAnnouncementHistory()
            viewModel.openGroupDetail(group.id)
            viewModel.loadGroupPeriodHistories(group.id)
            viewModel.refreshOpenGroupDetailNow(group.id)
            assertEquals(
                "no listener may re-attach during delete",
                1, attachCalls
            )
            assertEquals(0, viewModel.getOpenGroupListenerCountForTest())
            assertFalse(
                "period histories must not wedge isLoading",
                viewModel.groupPeriodHistoriesState.value.isLoading
            )

            // Announcement callback still fires on rejection.
            var completion: Pair<Boolean, String>? = null
            viewModel.scheduleOrPublishAnnouncement(
                AnnouncementItem(id = "r9a_ann_1", title = "T", body = "B")
            ) { ok, message -> completion = ok to message }
            assertNotNull(completion)
            assertFalse(completion!!.first)

            // Export during delete is refused by the account
            // operation claim, not handed a torn backup.
            var exportRefused = false
            try {
                viewModel.exportBackupJson()
            } catch (_: IllegalStateException) {
                exportRefused = true
            }
            assertTrue("export must refuse during delete", exportRefused)

            // Failed (offline) delete restores the listener.
            releaseRefresh.countDown()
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
            assertFalse(
                WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
            )
        } finally {
            vmStore.clear()
            ShadowLooper.idleMainLooper()
        }
        Unit
    }

    // P2: reminders refuse to arm after sign-out, and the
    // saved-state reschedule does not resurrect them from Room.
    @Test
    fun remindersRefuseAfterSignOut() = runBlocking {
        // Pure uid rule.
        assertFalse(
            ReminderScheduler.reminderUidAllowed(
                signedOut = true, authAvailable = true,
                firebaseUid = null, targetUid = "u1"
            )
        )
        assertFalse(
            ReminderScheduler.reminderUidAllowed(
                signedOut = false, authAvailable = true,
                firebaseUid = "u2", targetUid = "u1"
            )
        )
        assertTrue(
            ReminderScheduler.reminderUidAllowed(
                signedOut = false, authAvailable = true,
                firebaseUid = "u1", targetUid = "u1"
            )
        )
        // Boot window: auth not restored, no signed-out marker.
        assertTrue(
            ReminderScheduler.reminderUidAllowed(
                signedOut = false, authAvailable = true,
                firebaseUid = null, targetUid = "u1"
            )
        )

        val userId = "r9a_reminder_user"
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Amina",
                setupCompleted = true, remindersEnabled = true
            )
        )
        // Signed out: schedule + reschedule both refuse.
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        ReminderScheduler.scheduleReminders(
            context, enabled = true, r1Hour = 18, r1Minute = 0,
            r2Hour = 21, r2Minute = 0, userId = userId
        )
        assertNull(
            "no config may be saved after sign-out",
            ReminderScheduler.getSavedScheduleConfig(context)
        )
        ReminderScheduler.rescheduleFromSavedStateIfPossible(context, db)
        assertNull(
            "Room profile must not re-arm after sign-out",
            ReminderScheduler.getSavedScheduleConfig(context)
        )

        // Signed back in (active user restored): arming works.
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        ReminderScheduler.rescheduleFromSavedStateIfPossible(context, db)
        assertNotNull(ReminderScheduler.getSavedScheduleConfig(context))
        assertEquals(
            userId,
            ReminderScheduler.getSavedScheduleConfig(context)?.userId
        )
        Unit
    }

    // P2: begin's tap-mutex wait is bounded and a failed begin
    // leaves no pending guard wedging taps.
    @Test
    fun beginDeletionWaitIsBounded() {
        val userId = "r9a_begin_user"
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            runBlocking {
                WidgetAndFloatingBridge.deletionWriteMutex.withLock {
                    lockHeld.countDown()
                    releaseLock.await(15, TimeUnit.SECONDS)
                }
            }
        }
        holder.isDaemon = true
        holder.start()
        assertTrue(lockHeld.await(3, TimeUnit.SECONDS))

        var beginFailure: Throwable? = null
        val beginner = Thread {
            try {
                WidgetAndFloatingBridge.beginAccountDeletion(context, userId)
            } catch (e: Throwable) {
                beginFailure = e
            }
        }
        beginner.isDaemon = true
        val startedAt = System.currentTimeMillis()
        beginner.start()
        beginner.join(12_000L)
        try {
            assertFalse("begin must not hang unbounded", beginner.isAlive)
            assertNotNull("begin must fail on the bounded wait", beginFailure)
            assertTrue(
                "wait is bounded near 5s",
                System.currentTimeMillis() - startedAt < 11_000L
            )
            assertFalse(
                "no pending guard left behind",
                WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
            )
        } finally {
            releaseLock.countDown()
            holder.join(3_000L)
        }
    }

    // P3: global stats bounds.
    @Test
    fun globalStatsDocumentIsBounded() {
        val fetchedAt = 1_700_000_000_000L
        // Unbounded totals rejected.
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to Long.MAX_VALUE,
                    "userCount" to 10L
                ),
                fetchedAt
            )
        )
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 100L,
                    "userCount" to Long.MAX_VALUE
                ),
                fetchedAt
            )
        )
        // Fractional counts rejected, not truncated.
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf("totalCount" to 100.5, "userCount" to 10L),
                fetchedAt
            )
        )
        // Milestone list capped; far-future updatedAt dropped.
        val stats = GlobalStatsCache.parseGlobalStatsDocument(
            true,
            mapOf(
                "totalCount" to 123_456L,
                "userCount" to 42L,
                "sentMilestones" to (1L..500L).toList(),
                "updatedAtMillis" to fetchedAt + 365L * 86_400_000L
            ),
            fetchedAt
        )
        assertNotNull(stats)
        assertEquals(
            GlobalStatsCache.MAX_SENT_MILESTONES,
            stats!!.sentMilestones.size
        )
        assertEquals(0L, stats.serverUpdatedAtMillis)
        // A sane doc still parses whole.
        val sane = GlobalStatsCache.parseGlobalStatsDocument(
            true,
            mapOf(
                "totalCount" to 123_456L,
                "userCount" to 42L,
                "sentMilestones" to listOf(100_000L),
                "updatedAtMillis" to fetchedAt - 60_000L
            ),
            fetchedAt
        )
        assertNotNull(sane)
        assertEquals(123_456L, sane!!.totalCount)
        assertEquals(fetchedAt - 60_000L, sane.serverUpdatedAtMillis)
    }

    // P3: BackupCodec optInt truncation rejected.
    @Test
    fun backupCodecRejectsWrappedInts() {
        val wrap = 4_294_967_296L // 2^32
        val json = """
            {
              "app": "1 Crore",
              "profile": {
                "displayName": "Amina",
                "dailyTarget": ${wrap + 2600L},
                "reminder1Hour": ${wrap + 18L},
                "reminder1Minute": 30,
                "reminder2Hour": 21,
                "reminder2Minute": ${wrap + 15L}
              },
              "dailyCounts": [
                {"dateKey": "2026-12-01", "count": 100,
                 "dailyTarget": ${wrap + 2600L}}
              ],
              "customCounters": []
            }
        """.trimIndent()
        val payload = BackupCodec.decode(json)
        assertNull("wrapped dailyTarget must drop", payload.dailyTarget)
        assertNull("wrapped reminder hour must drop", payload.reminder1Hour)
        assertEquals(30, payload.reminder1Minute)
        assertEquals(21, payload.reminder2Hour)
        assertNull("wrapped reminder minute must drop", payload.reminder2Minute)
        assertTrue(
            "wrapped day target must drop",
            payload.dayDailyTargets.isEmpty()
        )
        // Valid values still decode.
        val valid = BackupCodec.decode(
            """
            {
              "app": "1 Crore",
              "profile": {"displayName": "Amina", "dailyTarget": 2600,
                          "reminder1Hour": 18, "reminder1Minute": 0},
              "dailyCounts": [
                {"dateKey": "2026-12-01", "count": 100, "dailyTarget": 2600}
              ],
              "customCounters": []
            }
            """.trimIndent()
        )
        assertEquals(2600, valid.dailyTarget)
        assertEquals(18, valid.reminder1Hour)
        assertEquals(2600, valid.dayDailyTargets["2026-12-01"])
    }

    // P3: widget action only on fresh delivery while signed in.
    @Test
    fun widgetActionAcceptance() {
        assertEquals(
            "widget_action_open_counter",
            widgetActionAcceptable(
                isFreshCreate = true, isSignedIn = true,
                action = "widget_action_open_counter"
            )
        )
        assertNull(
            "recreation must not replay",
            widgetActionAcceptable(
                isFreshCreate = false, isSignedIn = true,
                action = "widget_action_open_counter"
            )
        )
        assertNull(
            "signed-out tap must not execute after later sign-in",
            widgetActionAcceptable(
                isFreshCreate = true, isSignedIn = false,
                action = "widget_action_open_counter"
            )
        )
        assertNull(
            widgetActionAcceptable(
                isFreshCreate = true, isSignedIn = true, action = null
            )
        )
    }
}
