package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.GlobalCounterStats
import com.example.data.GlobalStatsCache
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.floating.FloatingBubbleUiState
import com.example.floating.FloatingCounterManager
import com.example.floating.FloatingTargetMode
import com.example.groups.GroupRepository
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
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

// Round 18 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound18Test {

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
        GlobalStatsCache.clearCache(context)
        context.getSharedPreferences(
            "one_crore_pending_delta_pushes", Context.MODE_PRIVATE
        ).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        GlobalStatsCache.clearCache(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    private fun pendingPrefs() = context.getSharedPreferences(
        "one_crore_pending_delta_pushes", Context.MODE_PRIVATE
    )

    // P2-1: the floating pill's group-lock wait is
    // bounded — a held lock refuses instead of queueing
    // unboundedly under deletionWriteMutex; a free lock
    // runs the block; acquisition-only bound means a
    // slow block still completes once acquired.
    @Test
    fun boundedMutexWaitRefusesWhenHeld() = runBlocking {
        val mutex = Mutex()
        var ran = false
        val refused = mutex.withLock {
            GroupRepository.withMutexBoundedWait(
                mutex, waitMillis = 50L
            ) {
                ran = true
                "done"
            }
        }
        assertNull(refused)
        assertFalse(ran)

        val done = GroupRepository.withMutexBoundedWait(
            mutex, waitMillis = 1_000L
        ) {
            ran = true
            "done"
        }
        assertEquals("done", done)
        assertTrue(ran)
        // The bound stays well inside beginAccountDeletion's
        // 5s wait, so a pill tap can never wedge a delete.
        assertTrue(
            GroupRepository.FLOATING_TAP_GROUP_LOCK_WAIT_MILLIS <
                5_000L
        )
        Unit
    }

    // P2-2/P3-6: pending-delta clears remove the record
    // (commit path), and deleting a custom counter clears
    // its pending record with it.
    @Test
    fun pendingDeltaClearsAndDeleteCounterClearsRecord() =
        runBlocking {
            val userId = "r18_user"
            val counter = CustomCounterEntity(
                id = "r18_counter",
                userId = userId,
                name = "Istighfar",
                targetCount = 100L,
                currentCount = 65L,
                lastSyncedCount = 60L
            )
            db.customCounterDao().upsertCounter(counter)
            val record = DuroodRepository.encodePendingDeltaPush(
                DuroodRepository.PendingDeltaPush(
                    pushId = DuroodRepository.newDeltaPushId(),
                    snapshotCount = 110L,
                    snapshotUpdatedAtMillis = 1_000L,
                    baseline = 100L
                )
            )
            pendingPrefs().edit()
                .putString("$userId|counter|r18_counter", record)
                .putString("$userId|day|2026-12-15", record)
                .putString("other|counter|r18_counter", record)
                .commit()

            repo().deleteCustomCounter(userId, "r18_counter")
            assertFalse(
                pendingPrefs().contains(
                    "$userId|counter|r18_counter"
                )
            )
            // Other records untouched by the counter delete.
            assertTrue(
                pendingPrefs().contains("$userId|day|2026-12-15")
            )

            repo().clearPendingDeltaPushesForUser(userId)
            assertFalse(
                pendingPrefs().contains("$userId|day|2026-12-15")
            )
            assertTrue(
                pendingPrefs().contains(
                    "other|counter|r18_counter"
                )
            )
            Unit
        }

    // P3-1: a successful counter reconcile clears the
    // pending record (the throw path keeps it — clear
    // sits after the rebase, matching the day twin).
    @Test
    fun counterReconcileClearsRecordOnSuccess() = runBlocking {
        val userId = "r18_reconcile_user"
        val counter = CustomCounterEntity(
            id = "r18_reconcile_counter",
            userId = userId,
            name = "Durood",
            targetCount = 100L,
            currentCount = 110L,
            lastSyncedCount = 100L,
            updatedAtMillis = 2_000L
        )
        db.customCounterDao().upsertCounter(counter)
        pendingPrefs().edit().putString(
            "$userId|counter|r18_reconcile_counter",
            DuroodRepository.encodePendingDeltaPush(
                DuroodRepository.PendingDeltaPush(
                    pushId = DuroodRepository.newDeltaPushId(),
                    snapshotCount = 110L,
                    snapshotUpdatedAtMillis = 2_000L,
                    baseline = 100L
                )
            )
        ).commit()

        repo().reconcilePushedCounter(
            counter, rawFinalCount = 110L, deltaClaimed = true
        )
        assertFalse(
            pendingPrefs().contains(
                "$userId|counter|r18_reconcile_counter"
            )
        )
        val after = db.customCounterDao()
            .getCounter("r18_reconcile_counter")
        assertNotNull(after)
        assertEquals(110L, after!!.lastSyncedCount)
        Unit
    }

    // P3-2: the VM batch record binding (uid+epoch via
    // recordUnsyncedTapForUser) — a switch between the
    // increment and the record credits nobody.
    @Test
    fun vmTapRecordBoundToUidAndEpoch() {
        WidgetAndFloatingBridge.setActiveUserId(context, "userA")
        val epochA = WidgetAndFloatingBridge
            .unsyncedTapSnapshot(context).epoch
        WidgetAndFloatingBridge.setActiveUserId(context, "userB")
        assertFalse(
            WidgetAndFloatingBridge.recordUnsyncedTapForUser(
                context, "userA", epochA
            )
        )
        assertEquals(
            0L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
    }

    // P3-3: future fetchedAt is implausible, never
    // accepted, and a poisoned current/cache heals on
    // the next real fetch instead of rejecting it.
    @Test
    fun globalStatsFutureFetchedAtPoisonHeals() {
        val now = System.currentTimeMillis()
        val future = now + 24L * 60L * 60L * 1000L
        assertFalse(
            GlobalStatsCache.isPlausibleFetchedAt(future, now)
        )
        assertTrue(
            GlobalStatsCache.isPlausibleFetchedAt(now, now)
        )
        // Small clock skew is still plausible.
        assertTrue(
            GlobalStatsCache.isPlausibleFetchedAt(
                now + 60_000L, now
            )
        )

        val poisoned = GlobalCounterStats(
            totalCount = 999L, userCount = 9L,
            fetchedAtMillis = future,
            serverUpdatedAtMillis = future
        )
        val real = GlobalCounterStats(
            totalCount = 200L, userCount = 20L,
            fetchedAtMillis = now,
            serverUpdatedAtMillis = now
        )
        // Poisoned current heals; future incoming refused.
        assertTrue(
            GlobalStatsCache.shouldAcceptStats(
                poisoned, real, now
            )
        )
        assertFalse(
            GlobalStatsCache.shouldAcceptStats(
                real, poisoned, now
            )
        )
        assertFalse(
            GlobalStatsCache.shouldAcceptStats(
                null, poisoned, now
            )
        )

        // A future-stamped copy is never cached.
        GlobalStatsCache.saveCached(context, poisoned)
        assertNull(GlobalStatsCache.getCached(context))

        // A poisoned cache on disk (written by the old
        // build under a future clock) heals: read drops
        // it, the next real save lands.
        context.getSharedPreferences(
            "one_crore_global_stats_cache", Context.MODE_PRIVATE
        ).edit()
            .putBoolean("has_value", true)
            .putLong("total_count", 999L)
            .putLong("user_count", 9L)
            .putLong("fetched_at_millis", future)
            .putLong("server_updated_at_millis", future)
            .commit()
        assertNull(GlobalStatsCache.getCached(context))
        GlobalStatsCache.saveCached(context, real)
        assertEquals(
            200L, GlobalStatsCache.getCached(context)?.totalCount
        )
    }

    // P3-4: check-then-stop re-verifies pill identity —
    // a different pill (or a restarted one) is never
    // stopped by a check that saw another.
    @Test
    fun floatingStopReverifiesPillIdentity() {
        val groupA = FloatingBubbleUiState(
            isRunning = true,
            mode = FloatingTargetMode.GROUP,
            activeGroupId = "groupA"
        )
        assertTrue(
            FloatingCounterManager.shouldStopGroupPill(
                groupA, "groupA",
                expectedGeneration = 7L, currentGeneration = 7L
            )
        )
        // Different group started since the check.
        assertFalse(
            FloatingCounterManager.shouldStopGroupPill(
                groupA.copy(activeGroupId = "groupB"),
                "groupA",
                expectedGeneration = 7L, currentGeneration = 8L
            )
        )
        // Same group restarted since the check.
        assertFalse(
            FloatingCounterManager.shouldStopGroupPill(
                groupA, "groupA",
                expectedGeneration = 7L, currentGeneration = 8L
            )
        )
        // Main pill started since the check.
        assertFalse(
            FloatingCounterManager.shouldStopGroupPill(
                groupA.copy(
                    mode = FloatingTargetMode.MAIN,
                    activeGroupId = null
                ),
                "groupA",
                expectedGeneration = 7L, currentGeneration = 7L
            )
        )
        // Already stopped.
        assertFalse(
            FloatingCounterManager.shouldStopGroupPill(
                groupA.copy(isRunning = false), "groupA",
                expectedGeneration = 7L, currentGeneration = 7L
            )
        )
    }

    // P3-5: stamp parse is iteration-bounded and capped,
    // own stamp found even past the walk bound, and
    // eviction drops the OLDEST stamp first.
    @Test
    fun deltaStampParseBoundedAndEvictsOldest() {
        val base = 1_700_000_000_000L
        // Oversized crafted map, own entry last.
        val crafted = LinkedHashMap<String, String>()
        for (i in 0 until 500) {
            crafted["device$i"] =
                DuroodRepository.newDeltaPushId(base + i)
        }
        crafted["myDevice"] =
            DuroodRepository.newDeltaPushId(base + 1_000L)
        val parsed = DuroodRepository.parseDeltaStamps(
            crafted, ownDeviceKey = "myDevice"
        )
        assertTrue(
            parsed.size <= DuroodRepository.MAX_DELTA_STAMPS
        )
        assertEquals(crafted["myDevice"], parsed["myDevice"])

        // PushId claim time round-trips; legacy ids are
        // oldest; far-future claims do not win eviction.
        val pushId = DuroodRepository.newDeltaPushId(base)
        assertEquals(
            base,
            DuroodRepository.deltaPushIdClaimedAtMillis(pushId)
        )
        assertEquals(
            0L,
            DuroodRepository.deltaPushIdClaimedAtMillis(
                "abc123legacyhex"
            )
        )
        assertEquals(
            0L,
            DuroodRepository.deltaPushIdClaimedAtMillis(
                DuroodRepository.newDeltaPushId(
                    base + 100L * 365L * 24L * 60L * 60L * 1000L
                )
            )
        )

        // 20 other devices, increasing claim times: the
        // merged map keeps ours + the 15 newest others;
        // the oldest stamps are the ones evicted.
        val others = (0 until 20).associate { i ->
            "device$i" to
                DuroodRepository.newDeltaPushId(base + i * 1_000L)
        }
        val merged = DuroodRepository.mergedDeltaStamps(
            others, "myDevice",
            DuroodRepository.newDeltaPushId(base + 100_000L)
        )
        assertEquals(
            DuroodRepository.MAX_DELTA_STAMPS, merged.size
        )
        assertNotNull(merged["myDevice"])
        assertNull(merged["device0"])
        assertNull(merged["device4"])
        assertNotNull(merged["device5"])
        assertNotNull(merged["device19"])
    }
}
