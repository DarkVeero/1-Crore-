package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.GlobalCounterStats
import com.example.data.GlobalStatsCache
import com.example.sync.SyncWorker
import com.example.ui.BackupTransferState
import com.example.ui.MainViewModel
import com.example.ui.screens.settingsErrorDetail
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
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
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Round 17 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound17Test {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        WidgetAndFloatingBridge.resetForTest(context)
        GlobalStatsCache.clearCache(context)
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        GlobalStatsCache.clearCache(context)
    }

    // P1: delta stamp recognition — only this device's
    // exact pushId counts as landed; another phone's
    // stamp never masks ours, and merging keeps theirs.
    @Test
    fun deltaStampLandedOnlyForOwnPushId() {
        val stamps = mapOf("deviceA" to "push1", "deviceB" to "push9")
        assertTrue(
            DuroodRepository.deltaStampAlreadyLanded(
                stamps, "deviceA", "push1"
            )
        )
        assertFalse(
            DuroodRepository.deltaStampAlreadyLanded(
                stamps, "deviceA", "push2"
            )
        )
        assertFalse(
            DuroodRepository.deltaStampAlreadyLanded(
                stamps, "deviceC", "push1"
            )
        )
        val merged = DuroodRepository.mergedDeltaStamps(
            stamps, "deviceA", "push2"
        )
        assertEquals("push2", merged["deviceA"])
        assertEquals("push9", merged["deviceB"])
    }

    // P1: stamp map stays within the rules cap and our
    // entry always survives the merge.
    @Test
    fun deltaStampsCappedWithOwnEntryKept() {
        val many = (1..40).associate { "device$it" to "push$it" }
        val merged = DuroodRepository.mergedDeltaStamps(
            many, "myDevice", "myPush"
        )
        assertEquals(
            DuroodRepository.MAX_DELTA_STAMPS, merged.size
        )
        assertEquals("myPush", merged["myDevice"])
    }

    // P1: cloud stamp parsing bounds crafted values.
    @Test
    fun parseDeltaStampsBoundsCraftedMaps() {
        assertEquals(
            emptyMap<String, String>(),
            DuroodRepository.parseDeltaStamps(null)
        )
        assertEquals(
            emptyMap<String, String>(),
            DuroodRepository.parseDeltaStamps("not a map")
        )
        val parsed = DuroodRepository.parseDeltaStamps(
            mapOf(
                "deviceA" to "push1",
                "deviceB" to 42,
                "" to "push2",
                "deviceC" to "x".repeat(100)
            )
        )
        assertEquals(mapOf("deviceA" to "push1"), parsed)
    }

    // P1: pending record encode/decode round-trip and
    // corrupt records never decode into a stamp skip.
    @Test
    fun pendingDeltaPushRoundTripAndCorruptRejected() {
        val push = DuroodRepository.PendingDeltaPush(
            pushId = "abc123",
            snapshotCount = 150L,
            snapshotUpdatedAtMillis = 123456L,
            baseline = 100L
        )
        assertEquals(
            push,
            DuroodRepository.decodePendingDeltaPush(
                DuroodRepository.encodePendingDeltaPush(push)
            )
        )
        assertNull(DuroodRepository.decodePendingDeltaPush(null))
        assertNull(DuroodRepository.decodePendingDeltaPush(""))
        assertNull(
            DuroodRepository.decodePendingDeltaPush("a|b|c")
        )
        assertNull(
            DuroodRepository.decodePendingDeltaPush(
                "abc|-5|123|100"
            )
        )
        assertNull(
            DuroodRepository.decodePendingDeltaPush(
                "abc|150|123|-2"
            )
        )
        // First-run baseline -1 is legitimate.
        assertNotNull(
            DuroodRepository.decodePendingDeltaPush(
                "abc|150|123|-1"
            )
        )
    }

    // P3-1: a uid-bound sync that refused a switched
    // account is non-retryable for this worker run.
    @Test
    fun syncAccountChangedIsNonRetryable() {
        assertTrue(
            SyncWorker.isNonRetryableSyncFailure(
                firestoreCode = null,
                isAuthException = false,
                message =
                    DuroodRepository.SYNC_ACCOUNT_CHANGED_MESSAGE
            )
        )
    }

    // P3-2: post-write tap record is bound to uid+epoch —
    // a switch between write and record must not count
    // the tap into the new account's batch counter.
    @Test
    fun recordUnsyncedTapBoundToUidAndEpoch() {
        WidgetAndFloatingBridge.setActiveUserId(context, "userA")
        val epochA =
            WidgetAndFloatingBridge.unsyncedTapSnapshot(context).epoch
        // Wrong uid: refused, counter untouched.
        assertFalse(
            WidgetAndFloatingBridge.recordUnsyncedTapForUser(
                context, "userB", epochA
            )
        )
        assertEquals(
            0L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // Right uid+epoch: recorded (below threshold).
        assertFalse(
            WidgetAndFloatingBridge.recordUnsyncedTapForUser(
                context, "userA", epochA
            )
        )
        assertEquals(
            1L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // Switch account: epoch bumps + counter resets; the
        // old uid/epoch record is refused outright.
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
        // Stale epoch for the CURRENT uid is refused too.
        assertFalse(
            WidgetAndFloatingBridge.recordUnsyncedTapForUser(
                context, "userB", epochA
            )
        )
        assertEquals(
            0L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
    }

    // P3-3: last sync error key is per account.
    @Test
    fun lastSyncErrorKeyPerAccount() {
        assertEquals(
            "last_sync_error|userA",
            MainViewModel.lastSyncErrorKey("userA")
        )
        assertTrue(
            MainViewModel.lastSyncErrorKey("userA") !=
                MainViewModel.lastSyncErrorKey("userB")
        )
    }

    // P3-4: export and restore-read mutually fence.
    @Test
    fun exportRestoreMutualFence() {
        val transfer = BackupTransferState()
        val exportClaim = transfer.claimExport()
        assertNotNull(exportClaim)
        assertEquals(-1L, transfer.claimRestoreRead())
        transfer.clearExport(exportClaim)
        val restoreClaim = transfer.claimRestoreRead()
        assertTrue(restoreClaim >= 0L)
        assertNull(transfer.claimExport())
        transfer.finishRestoreRead(restoreClaim)
        assertNotNull(transfer.claimExport())
    }

    // P3-5: pending widget action honoured only for its
    // bound account.
    @Test
    fun widgetActionBoundToAccount() {
        assertEquals(
            "open_counter",
            widgetActionForUser("open_counter", "userA", "userA")
        )
        assertNull(
            widgetActionForUser("open_counter", "userA", "userB")
        )
        assertNull(
            widgetActionForUser("open_counter", "userA", null)
        )
        assertNull(
            widgetActionForUser("open_counter", null, "userA")
        )
        assertNull(widgetActionForUser(null, "userA", "userA"))
    }

    // P3-7: concurrent saves never regress the cache —
    // the newest server version wins whichever thread
    // writes last.
    @Test
    fun globalStatsCacheConcurrentSavesKeepNewest() {
        val base = 1_700_000_000_000L
        val pool = Executors.newFixedThreadPool(8)
        for (i in 1..40) {
            pool.execute {
                GlobalStatsCache.saveCached(
                    context,
                    GlobalCounterStats(
                        totalCount = i.toLong(),
                        userCount = 1L,
                        fetchedAtMillis = base + i,
                        serverUpdatedAtMillis = base + i
                    )
                )
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        val cached = GlobalStatsCache.getCached(context)
        assertNotNull(cached)
        assertEquals(40L, cached!!.totalCount)
        // A stale save after the fact is still refused.
        GlobalStatsCache.saveCached(
            context,
            GlobalCounterStats(
                totalCount = 1L,
                userCount = 1L,
                fetchedAtMillis = base + 1,
                serverUpdatedAtMillis = base + 1
            )
        )
        assertEquals(
            40L, GlobalStatsCache.getCached(context)!!.totalCount
        )
    }

    // P3-8: null exception messages fall back, never
    // render as the literal "null".
    @Test
    fun settingsErrorDetailFallback() {
        assertEquals(
            "unknown error", settingsErrorDetail(null)
        )
        assertEquals(
            "unknown error",
            settingsErrorDetail(IOException())
        )
        assertEquals(
            "disk full",
            settingsErrorDetail(IOException("disk full"))
        )
    }
}
