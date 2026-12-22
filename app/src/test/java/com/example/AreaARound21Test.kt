package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.floating.FloatingCounterManager
import com.example.floating.FloatingDragSurface
import com.example.ui.components.formatEstimatedDuration
import com.example.ui.components.homeLastSyncedSubtext
import com.example.ui.components.settingsSyncStatusLine
import com.example.ui.restoreSuccessMessage
import com.example.ui.screens.editPlanYearsInputInvalid
import com.example.ui.screens.editPlanYearsOutOfRange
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

// Round 21 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound21Test {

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
        DuroodRepository.clearPendingClearRetriesForTest()
        context.getSharedPreferences(
            "one_crore_pending_delta_pushes", Context.MODE_PRIVATE
        ).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        DuroodRepository.clearPendingClearRetriesForTest()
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

    // P2-2: Settings EditPlan years invalid logic —
    // cleared / 0 / "." / out-of-range block, in-range
    // passes, target-complete is inert.
    @Test
    fun editPlanYearsInvalidLogic() {
        val remaining = DuroodRepository.ONE_CRORE
        assertTrue(editPlanYearsInputInvalid("", remaining))
        assertTrue(editPlanYearsInputInvalid("0", remaining))
        assertTrue(editPlanYearsInputInvalid(".", remaining))
        assertTrue(editPlanYearsInputInvalid("0.001", remaining))
        assertTrue(editPlanYearsOutOfRange("0.001", remaining))
        assertFalse(editPlanYearsInputInvalid("10.54", remaining))
        assertFalse(editPlanYearsOutOfRange("10.54", remaining))
        // Remaining-aware: 1 year for 365 left is in range.
        assertFalse(editPlanYearsInputInvalid("1", 365L))
        assertTrue(editPlanYearsInputInvalid("100000", 365L))
        // Target complete: years never invalid.
        assertFalse(editPlanYearsInputInvalid("", 0L))
        assertFalse(editPlanYearsInputInvalid("0", 0L))
        assertFalse(editPlanYearsOutOfRange("0.001", 0L))
    }

    // P3-1: a pending-clear retry removes only the exact
    // captured value — a newly claimed record under the
    // same key (or a new key under the swept prefix)
    // stands.
    @Test
    fun pendingClearRetryKeepsNewClaim() {
        val key = "u1|day|2026-12-15"
        // Decision: exact match / absent remove, newer
        // value stands, uncaptured keys stand.
        assertEquals(
            setOf(key),
            DuroodRepository.pendingClearRetryRemovals(
                mapOf(key to mapOf(key to "old")),
                mapOf(key to "old", "u1|day|2026-12-16" to "new")
            )
        )
        assertEquals(
            emptySet<String>(),
            DuroodRepository.pendingClearRetryRemovals(
                mapOf(key to mapOf(key to "old")),
                mapOf(key to "new-claim")
            )
        )
        assertEquals(
            setOf(key),
            DuroodRepository.pendingClearRetryRemovals(
                mapOf(key to mapOf(key to "old")),
                emptyMap<String, String>()
            )
        )
        // Integration: retry entry for the old value, a
        // fresh claim now stands — retry must not delete
        // it, and the entry is superseded.
        pendingPrefs().edit().putString(key, "new-claim").commit()
        DuroodRepository.notePendingClearRetryForTest(
            key, mapOf(key to "old")
        )
        repo().retryPendingClears()
        assertEquals("new-claim", pendingPrefs().getString(key, null))
        // Prefix sweep: captured key goes, new key under
        // the same prefix stands.
        val captured = "u2|day|2026-12-15"
        val fresh = "u2|counter|c1"
        pendingPrefs().edit()
            .putString(captured, "old")
            .putString(fresh, "new-claim")
            .commit()
        DuroodRepository.notePendingClearRetryForTest(
            "u2|*", mapOf(captured to "old")
        )
        repo().retryPendingClears()
        assertFalse(pendingPrefs().contains(captured))
        assertEquals("new-claim", pendingPrefs().getString(fresh, null))
        assertTrue(pendingPrefs().contains("_clear_attempt"))
    }

    // P3-2: deletion-guard clear is stamped; a padded
    // uid clears its own guard; expiry clear is stamped.
    @Test
    fun deletionGuardClearStampedAndPadded() {
        identityPrefs().edit()
            .putBoolean("identity_migrated_v1", true)
            .putString("deleting_user_id", "uid_a")
            .putLong(
                "deleting_since_millis",
                System.currentTimeMillis()
            )
            .commit()
        assertTrue(
            WidgetAndFloatingBridge.isDeletionInProgress(
                context, " uid_a "
            )
        )
        assertFalse(
            WidgetAndFloatingBridge.isDeletionInProgress(
                context, "  "
            )
        )
        assertTrue(
            WidgetAndFloatingBridge.endAccountDeletion(
                context, " uid_a "
            )
        )
        assertFalse(identityPrefs().contains("deleting_user_id"))
        assertTrue(identityPrefs().contains("deleting_clear_attempt"))
        // Expiry: old guard clears itself, stamped.
        identityPrefs().edit()
            .putString("deleting_user_id", "uid_b")
            .putLong("deleting_since_millis", 1L)
            .remove("deleting_clear_attempt")
            .commit()
        assertNull(WidgetAndFloatingBridge.deletingUserId(context))
        assertFalse(identityPrefs().contains("deleting_user_id"))
        assertTrue(identityPrefs().contains("deleting_clear_attempt"))
    }

    // P3-3: sync + duration wording.
    @Test
    fun wordingSyncAndDuration() {
        // Home: never "Up to date" when never synced.
        assertEquals(
            "Nothing pending",
            homeLastSyncedSubtext(false, 0L)
        )
        assertEquals(
            "Up to date",
            homeLastSyncedSubtext(
                false, System.currentTimeMillis()
            )
        )
        // Round 40 Area A F7: a corrupt ancient stamp
        // (1_000 = 1970) reads as never synced.
        assertEquals(
            "Nothing pending",
            homeLastSyncedSubtext(false, 1_000L)
        )
        assertTrue(
            homeLastSyncedSubtext(true, 0L, 5L, 1)
                .contains("pending")
        )
        // Settings: never "Last synced: Not synced yet".
        assertEquals(
            "Not synced yet",
            settingsSyncStatusLine(0L, false)
        )
        assertTrue(
            settingsSyncStatusLine(0L, true, 5L, 1)
                .startsWith("Not synced yet · ")
        )
        assertTrue(
            settingsSyncStatusLine(
                System.currentTimeMillis(), false
            ).startsWith("Last synced: ")
        )
        // Duration: days under a year, singular year.
        assertEquals("≈ 1 day", formatEstimatedDuration(1.0 / 365.0))
        assertEquals("≈ 182 days", formatEstimatedDuration(0.498))
        assertEquals("≈ 1.0 year", formatEstimatedDuration(1.0))
        assertEquals("≈ 1.0 year", formatEstimatedDuration(1.04))
        assertEquals("≈ 10.5 years", formatEstimatedDuration(10.54))
        assertEquals("—", formatEstimatedDuration(0.0))
        assertEquals("—", formatEstimatedDuration(Double.NaN))
    }

    // P3-4: restore accounting — groups/ledger announce
    // once, ledger-only is not profile-only.
    @Test
    fun restoreAccountingWording() {
        val ledgerOnly = restoreSuccessMessage(
            0, 0, 3, 0, emptyList(), false
        )
        assertTrue(ledgerOnly.startsWith("Restored your backup safely"))
        assertTrue(ledgerOnly.contains("Includes 3 group history days."))
        val groupsOnly = restoreSuccessMessage(
            0, 2, 0, 0, emptyList(), false
        )
        assertTrue(groupsOnly.startsWith("Restored your backup safely"))
        assertTrue(groupsOnly.contains("Includes 2 groups."))
        assertFalse(groupsOnly.contains("Restored 2 records"))
        val mixed = restoreSuccessMessage(2, 1, 1, 0, emptyList(), false)
        assertTrue(mixed.contains("Restored 2 records safely"))
        assertTrue(mixed.contains("Includes 1 group."))
        assertTrue(
            restoreSuccessMessage(0, 0, 0, 0, emptyList(), false)
                .startsWith("Restored your profile safely")
        )
    }

    // P3-5: counter final>local adopt unchanged still
    // accounts; a changed row keeps its pending record;
    // a deleted claimed row accounts (record clears).
    @Test
    fun counterReconcileFinalAboveLocal() = runBlocking {
        val userId = "r21_user"
        val snapshot = CustomCounterEntity(
            id = "r21_counter",
            userId = userId,
            name = "Durood",
            targetCount = 1_000L,
            currentCount = 100L,
            lastSyncedCount = 100L,
            updatedAtMillis = 2_000L
        )
        db.customCounterDao().upsertCounter(snapshot)
        pendingPrefs().edit().putString(
            "$userId|counter|r21_counter", "record"
        ).commit()
        repo().reconcilePushedCounter(
            snapshot, rawFinalCount = 120L,
            deltaClaimed = false
        )
        val adopted = db.customCounterDao().getCounter("r21_counter")
        assertNotNull(adopted)
        assertEquals(120L, adopted!!.currentCount)
        assertEquals(120L, adopted.lastSyncedCount)
        assertFalse(
            pendingPrefs().contains("$userId|counter|r21_counter")
        )

        // Changed row (taps mid-push, final still above):
        // not adopted, baseline untouched, record stands.
        val changedSnapshot = snapshot.copy(
            id = "r21_changed",
            currentCount = 100L,
            lastSyncedCount = 100L,
            updatedAtMillis = 2_000L
        )
        db.customCounterDao().upsertCounter(
            changedSnapshot.copy(
                currentCount = 105L,
                pendingSync = true,
                updatedAtMillis = 3_000L
            )
        )
        pendingPrefs().edit().putString(
            "$userId|counter|r21_changed", "record"
        ).commit()
        repo().reconcilePushedCounter(
            changedSnapshot, rawFinalCount = 120L,
            deltaClaimed = false
        )
        val changed = db.customCounterDao().getCounter("r21_changed")
        assertNotNull(changed)
        assertEquals(105L, changed!!.currentCount)
        assertEquals(100L, changed.lastSyncedCount)
        assertTrue(
            pendingPrefs().contains("$userId|counter|r21_changed")
        )

        // Deleted claimed row: accounted, record clears.
        val deletedSnapshot = snapshot.copy(id = "r21_deleted")
        pendingPrefs().edit().putString(
            "$userId|counter|r21_deleted", "record"
        ).commit()
        repo().reconcilePushedCounter(
            deletedSnapshot, rawFinalCount = 120L,
            deltaClaimed = true
        )
        assertFalse(
            pendingPrefs().contains("$userId|counter|r21_deleted")
        )
        Unit
    }

    // P3-6: drag identity is per surface/token.
    @Test
    fun dragTokenPerSurfaceDecision() {
        val overlay = FloatingCounterManager.DragIdentity(7L, 3L)
        val compose = FloatingCounterManager.DragIdentity(8L, 3L)
        assertTrue(
            FloatingCounterManager.dragTokenApplies(overlay, 7L, 3L)
        )
        // The other surface's token never applies here.
        assertFalse(
            FloatingCounterManager.dragTokenApplies(overlay, 8L, 3L)
        )
        assertFalse(
            FloatingCounterManager.dragTokenApplies(compose, 7L, 3L)
        )
        // Stale generation / no slot never applies.
        assertFalse(
            FloatingCounterManager.dragTokenApplies(overlay, 7L, 4L)
        )
        assertFalse(
            FloatingCounterManager.dragTokenApplies(null, 7L, 3L)
        )
        // No pill running: start mints nothing, a stale
        // end stops nothing.
        assertNull(
            FloatingCounterManager.onDragStarted(
                FloatingDragSurface.OVERLAY
            )
        )
        assertNull(
            FloatingCounterManager.dragTokenForTest(
                FloatingDragSurface.OVERLAY
            )
        )
        assertFalse(
            FloatingCounterManager.onDragEnded(
                context, droppedOnClose = true,
                surface = FloatingDragSurface.COMPOSE,
                token = 8L
            )
        )
    }

    // P3-7: blank/padded stored identity does not clear
    // the cached owner's counts; a real switch does.
    @Test
    fun identityBlankAndPaddedPreserveOwnCache() {
        fun seed(active: String?, cachedOwner: String?) {
            WidgetAndFloatingBridge.resetForTest(context)
            val identity = identityPrefs().edit()
                .putBoolean("identity_migrated_v1", true)
                .putLong("unsynced_tap_count", 4L)
                .putLong("unsynced_tap_epoch", 2L)
            if (active != null) {
                identity.putString("active_user_id", active)
            }
            if (cachedOwner != null) {
                identity.putString("cached_user_id", cachedOwner)
            }
            identity.commit()
            countsPrefs().edit()
                .putLong("cached_today_count", 11L)
                .putLong("cached_total_count", 111L)
                .putString(
                    "cached_date_key", LocalDate.now().toString()
                )
                .commit()
        }
        // Blank active + own cached owner: preserved.
        seed(active = "   ", cachedOwner = "uid_a")
        WidgetAndFloatingBridge.setActiveUserId(context, "uid_a")
        assertEquals(11L, countsPrefs().getLong("cached_today_count", 0L))
        assertEquals(2L, identityPrefs().getLong("unsynced_tap_epoch", 0L))
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.getStoredActiveUserId(context)
        )
        // Padded previous + padded cached owner: own
        // cache preserved, stored uid trimmed.
        seed(active = " uid_a ", cachedOwner = " uid_a ")
        WidgetAndFloatingBridge.setActiveUserId(context, " uid_a ")
        assertEquals(11L, countsPrefs().getLong("cached_today_count", 0L))
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.getStoredActiveUserId(context)
        )
        // Real switch still clears.
        seed(active = "uid_b", cachedOwner = "uid_b")
        WidgetAndFloatingBridge.setActiveUserId(context, "uid_a")
        assertFalse(countsPrefs().contains("cached_today_count"))
    }
}
