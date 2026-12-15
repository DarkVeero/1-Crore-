package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.floating.FloatingCounterManager
import com.example.groups.GroupLogic
import com.example.ui.components.formatOfflineSyncBadgeLabel
import com.example.ui.components.formatSyncTime
import com.example.ui.restoreSuccessMessage
import com.example.ui.screens.logDateError
import com.example.ui.screens.setupDailyOverMax
import com.example.ui.screens.setupSummaryDailyText
import com.example.ui.screens.setupYearsInputInvalid
import com.example.ui.screens.setupYearsOutOfRange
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
import java.time.LocalDate

// Round 20 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound20Test {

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

    private fun countsPrefs() = context.getSharedPreferences(
        "one_crore_widget_floating_prefs", Context.MODE_PRIVATE
    )

    private fun identityPrefs() = context.getSharedPreferences(
        "one_crore_widget_identity_prefs", Context.MODE_PRIVATE
    )

    // P2-1: a claim whose commit failed is not usable —
    // it is dropped from memory so the retry re-claims
    // and must re-commit before pushing.
    @Test
    fun pendingDeltaClaimCommitHonoured() {
        assertTrue(
            DuroodRepository.pendingDeltaClaimCommitUsable(true)
        )
        assertFalse(
            DuroodRepository.pendingDeltaClaimCommitUsable(false)
        )
    }

    // P3-1 decision: accounted only when the rebase
    // updated rows or the baseline already holds the
    // landed value; a 0-row rebase over a stale baseline
    // (manual race) is not accounted.
    @Test
    fun reconcileAccountedDecision() {
        fun accounted(rows: Int, baseline: Long, final: Long) =
            DuroodRepository.reconcileAccountedAfterRebase(
                rows, baseline, final
            )
        assertTrue(accounted(1, 100L, 110L))
        assertTrue(accounted(0, 110L, 110L))
        assertFalse(accounted(0, 100L, 110L))
        assertFalse(accounted(0, -1L, 110L))
    }

    // P3-1 counter integration: count > final branch
    // rebases (taps since snapshot kept), baseline lands
    // on the final value, record clears only then.
    @Test
    fun counterReconcileCountAboveFinalRebases() =
        runBlocking {
            val userId = "r20_user"
            val snapshot = CustomCounterEntity(
                id = "r20_counter",
                userId = userId,
                name = "Durood",
                targetCount = 1_000L,
                currentCount = 110L,
                lastSyncedCount = 100L,
                updatedAtMillis = 2_000L
            )
            // Five taps landed mid-push.
            db.customCounterDao().upsertCounter(
                snapshot.copy(
                    currentCount = 115L,
                    pendingSync = true,
                    updatedAtMillis = 3_000L
                )
            )
            pendingPrefs().edit().putString(
                "$userId|counter|r20_counter",
                DuroodRepository.encodePendingDeltaPush(
                    DuroodRepository.PendingDeltaPush(
                        pushId =
                            DuroodRepository.newDeltaPushId(),
                        snapshotCount = 110L,
                        snapshotUpdatedAtMillis = 2_000L,
                        baseline = 100L
                    )
                )
            ).commit()

            repo().reconcilePushedCounter(
                snapshot, rawFinalCount = 110L,
                deltaClaimed = false
            )

            val after = db.customCounterDao()
                .getCounter("r20_counter")
            assertNotNull(after)
            assertEquals(115L, after!!.currentCount)
            assertEquals(110L, after.lastSyncedCount)
            assertTrue(after.pendingSync)
            assertFalse(
                pendingPrefs().contains(
                    "$userId|counter|r20_counter"
                )
            )
            Unit
        }

    // P3-2: clear-for-user is a stamped real write —
    // records gone, attempt stamp present so a retry
    // after a failed commit cannot be a no-change
    // false success.
    @Test
    fun clearPendingForUserStamped() {
        pendingPrefs().edit()
            .putString("u1|day|2026-12-15", "x")
            .putString("u1|counter|c1", "y")
            .putString("u2|day|2026-12-15", "z")
            .commit()
        repo().clearPendingDeltaPushesForUser("u1")
        assertFalse(pendingPrefs().contains("u1|day|2026-12-15"))
        assertFalse(pendingPrefs().contains("u1|counter|c1"))
        assertTrue(pendingPrefs().contains("u2|day|2026-12-15"))
        assertTrue(pendingPrefs().contains("_clear_attempt"))
    }

    // P3-3: drag callbacks act only for the generation
    // that started the drag.
    @Test
    fun dragGenerationGate() {
        assertTrue(
            FloatingCounterManager.dragCallbackApplies(5L, 5L)
        )
        assertFalse(
            FloatingCounterManager.dragCallbackApplies(5L, 6L)
        )
        assertFalse(
            FloatingCounterManager.dragCallbackApplies(null, 5L)
        )
        // No pill running, no drag started: end is a no-op
        // and never stops anything.
        assertFalse(
            FloatingCounterManager.onDragEnded(
                context, droppedOnClose = true
            )
        )
    }

    // P3-8: ownerless restored unsynced counter is
    // dropped on migration, not attributed to the next
    // sign-in; counts file is scrubbed.
    @Test
    fun ownerlessUnsyncedCounterDropped() {
        countsPrefs().edit()
            .putLong("unsynced_tap_count", 7L)
            .putLong("unsynced_tap_epoch", 3L)
            .commit()
        assertEquals(
            0L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        assertFalse(countsPrefs().contains("unsynced_tap_count"))
        assertFalse(countsPrefs().contains("unsynced_tap_epoch"))
        // First sign-in stays at zero.
        WidgetAndFloatingBridge.setActiveUserId(context, "uid_new")
        assertEquals(
            0L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        assertTrue(
            WidgetAndFloatingBridge.ownerlessFirstSignIn(null, null)
        )
        assertFalse(
            WidgetAndFloatingBridge.ownerlessFirstSignIn("uid_a", null)
        )
        assertFalse(
            WidgetAndFloatingBridge.ownerlessFirstSignIn(null, "uid_a")
        )
    }

    // P3-8: with a known owner the standing counter
    // migrates to the identity file and carries over.
    @Test
    fun ownedUnsyncedCounterMigrates() {
        identityPrefs().edit()
            .putBoolean("identity_migrated_v1", true)
            .putString("active_user_id", "uid_a")
            .putString("cached_user_id", "uid_a")
            .commit()
        countsPrefs().edit()
            .putLong("unsynced_tap_count", 7L)
            .putLong("unsynced_tap_epoch", 3L)
            .commit()
        assertEquals(
            7L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        assertFalse(countsPrefs().contains("unsynced_tap_count"))
        assertEquals(
            7L, identityPrefs().getLong("unsynced_tap_count", 0L)
        )
        // Same-user setActive does not clear it.
        WidgetAndFloatingBridge.setActiveUserId(context, "uid_a")
        assertEquals(
            7L,
            WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
    }

    // P3-4: Setup summary shows typed/invalid, clearing
    // years is invalid, Urdu digits parse.
    @Test
    fun setupSummaryAndUrduDigits() {
        assertTrue(setupYearsInputInvalid(""))
        assertTrue(setupYearsInputInvalid("0"))
        assertTrue(setupYearsInputInvalid("0.001"))
        assertFalse(setupYearsInputInvalid("10.54"))
        // Typed over-max daily shows typed, not clamped
        // to 10,000,000.
        assertEquals(
            "100,000,000 / day",
            setupSummaryDailyText("100000000", false)
        )
        assertEquals(
            "—", setupSummaryDailyText("2600", true)
        )
        assertEquals(
            "2,600 / day",
            setupSummaryDailyText("۲۶۰۰", false)
        )
        assertTrue(setupDailyOverMax("۱۰۰۰۰۰۰۰۰"))
        assertFalse(setupDailyOverMax("۲۶۰۰"))
        assertTrue(setupYearsOutOfRange("۰٫۰۰۱".replace('٫', '.')))
        assertEquals(
            "2026-12-15",
            GroupLogic.normalizeDigitInput("۲۰۲۶-۱۲-۱۵")
        )
    }

    // P3-9: log-date errors are named; today allowed;
    // Urdu-digit date parses.
    @Test
    fun logDateErrors() {
        val today = LocalDate.of(2026, 12, 15)
        assertNull(logDateError("2026-12-15", today))
        assertNull(logDateError("2026-12-14", today))
        assertNull(logDateError("۲۰۲۶-۱۲-۱۴", today))
        assertEquals(
            "Date cannot be in the future.",
            logDateError("2026-12-16", today)
        )
        assertEquals(
            "Earliest date is 2000-01-01.",
            logDateError("1999-12-31", today)
        )
        assertEquals(
            "Enter a valid date as YYYY-MM-DD.",
            logDateError("2026-13-40", today)
        )
        assertEquals(
            "Enter a valid date as YYYY-MM-DD.",
            logDateError("2026-12-150", today)
        )
        assertEquals(
            "Enter a date as YYYY-MM-DD.",
            logDateError("", today)
        )
    }

    // P3-7: plural / future / zero wording.
    @Test
    fun wordingGrammarFutureZero() {
        val now = 1_800_000_000_000L
        // Future sync stamp is not "Just now".
        assertTrue(
            formatSyncTime(now + 3_600_000L, now) != "Just now"
        )
        assertEquals("Just now", formatSyncTime(now - 1_000L, now))
        assertEquals("Not synced yet", formatSyncTime(0L, now))
        // Badge never says "Synced · Not synced yet".
        assertEquals(
            "Not synced yet",
            formatOfflineSyncBadgeLabel(
                isOnline = true,
                hasPendingSync = false,
                isSyncing = false,
                lastSyncedAtMillis = 0L
            )
        )
        assertEquals("1 user", GlobalStatsCache.formatUsersLine(1L))
        assertEquals("2 users", GlobalStatsCache.formatUsersLine(2L))
        assertEquals("0 users", GlobalStatsCache.formatUsersLine(0L))
        // Future global-stats stamp is not "just now".
        assertTrue(
            GlobalStatsCache.formatLastUpdatedTime(
                now + 3_600_000L, now
            ) != "just now"
        )
        assertFalse(
            GlobalStatsCache.formatSubtitleLine(
                isOnline = true,
                fetchedAtMillis = now + 3_600_000L,
                nowMillis = now
            ).contains("just now")
        )
        // Restore grammar + profile-only zero.
        assertTrue(
            restoreSuccessMessage(0, 0, 0, 0, emptyList(), false)
                .startsWith("Restored your profile safely")
        )
        assertTrue(
            restoreSuccessMessage(1, 0, 0, 1, emptyList(), false)
                .contains("Restored 1 record safely")
        )
        assertTrue(
            restoreSuccessMessage(1, 0, 0, 1, emptyList(), false)
                .contains("1 entry skipped.")
        )
        assertTrue(
            restoreSuccessMessage(2, 1, 1, 2, emptyList(), false)
                .contains("Restored 2 records safely")
        )
        assertTrue(
            restoreSuccessMessage(2, 1, 1, 2, emptyList(), false)
                .contains("Includes 1 group.")
        )
        assertTrue(
            restoreSuccessMessage(2, 1, 1, 2, emptyList(), false)
                .contains("2 entries skipped.")
        )
    }
}
