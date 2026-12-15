package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.floating.FloatingCounterManager
import com.example.ui.screens.setupDailyOverMax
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 19 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound19Test {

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

    // P3-1: state + generation are captured as one
    // identity — the pair always names the same pill,
    // and a generation bump (stop/restart) invalidates
    // the earlier capture instead of pairing old state
    // with the new generation.
    @Test
    fun pillIdentityCaptureIsAtomicPair() {
        val (state, generation) =
            FloatingCounterManager.capturePillIdentity()
        assertEquals(FloatingCounterManager.state.value, state)
        assertEquals(FloatingCounterManager.generation, generation)

        FloatingCounterManager.resetForTest(context)
        val (state2, generation2) =
            FloatingCounterManager.capturePillIdentity()
        assertTrue(generation2 > generation)
        assertEquals(FloatingCounterManager.state.value, state2)
        assertEquals(
            FloatingCounterManager.generation, generation2
        )
        // A stop aimed at the stale generation is a no-op.
        FloatingCounterManager.stopFloatingButtonIfGeneration(
            context, generation
        )
        assertEquals(
            generation2, FloatingCounterManager.generation
        )
    }

    // P3-2: with our own key passed (as the heal paths
    // now do), an oversized stamp map keeps THIS
    // device's stamp instead of evicting it.
    @Test
    fun healStampParseKeepsOwnStamp() {
        val stamps = (1..20).associate { i ->
            "device$i" to DuroodRepository.newDeltaPushId()
        } + ("ownDevice" to "ownPushId")
        val parsed = DuroodRepository.parseDeltaStamps(
            stamps, ownDeviceKey = "ownDevice"
        )
        assertEquals("ownPushId", parsed["ownDevice"])
        assertTrue(parsed.size <= 16)
    }

    // P3-3 (decision): baseline advances only for a
    // manual row changed mid-push whose landed value we
    // wrote (claimed delta or manual absolute set).
    @Test
    fun manualReconcileBaselineDecision() {
        fun decide(
            claimed: Boolean,
            snapshotManual: Boolean,
            localManual: Boolean,
            changed: Boolean
        ) = DuroodRepository.manualEditReconcileAdvancesBaseline(
            claimed, snapshotManual, localManual, changed
        )
        assertTrue(decide(true, false, true, true))
        assertTrue(decide(false, true, true, true))
        // Metadata-only push wrote no count: no advance,
        // a genuine cloud move must still conflict.
        assertFalse(decide(false, false, true, true))
        assertFalse(decide(true, false, false, true))
        assertFalse(decide(true, false, true, false))
    }

    // P3-3 (counter integration): delta landed, user
    // manual-edited mid-push. Reconcile preserves the
    // manual row, advances only the baseline to the
    // landed value, and only then clears the record —
    // no spurious cloud-moved conflict next sync.
    @Test
    fun counterReconcileManualMidPushAdvancesBaseline() =
        runBlocking {
            val userId = "r19_user"
            val snapshot = CustomCounterEntity(
                id = "r19_counter",
                userId = userId,
                name = "Durood",
                targetCount = 100L,
                currentCount = 110L,
                lastSyncedCount = 100L,
                updatedAtMillis = 2_000L
            )
            // Mid-push manual correction to 105.
            db.customCounterDao().upsertCounter(
                snapshot.copy(
                    currentCount = 105L,
                    isManualEdit = true,
                    pendingSync = true,
                    updatedAtMillis = 3_000L
                )
            )
            pendingPrefs().edit().putString(
                "$userId|counter|r19_counter",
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
                deltaClaimed = true
            )

            val after = db.customCounterDao()
                .getCounter("r19_counter")
            assertNotNull(after)
            assertEquals(105L, after!!.currentCount)
            assertTrue(after.isManualEdit)
            assertTrue(after.pendingSync)
            assertEquals(110L, after.lastSyncedCount)
            assertFalse(
                pendingPrefs().contains(
                    "$userId|counter|r19_counter"
                )
            )
            // The manual check now passes against the
            // cloud value we landed (110 == baseline).
            assertFalse(
                repo().isManualCounterConflicted(
                    userId, after, cloudCount = 110L,
                    record = false
                )
            )
            Unit
        }

    // P3-3: a metadata-only push (no claimed delta, non-
    // manual snapshot) that finds a manual row does NOT
    // advance the baseline or clear the record.
    @Test
    fun counterReconcileMetadataOnlyKeepsBaselineAndRecord() =
        runBlocking {
            val userId = "r19_meta_user"
            val snapshot = CustomCounterEntity(
                id = "r19_meta_counter",
                userId = userId,
                name = "Durood",
                targetCount = 100L,
                currentCount = 110L,
                lastSyncedCount = 100L,
                updatedAtMillis = 2_000L
            )
            db.customCounterDao().upsertCounter(
                snapshot.copy(
                    currentCount = 105L,
                    isManualEdit = true,
                    pendingSync = true,
                    updatedAtMillis = 3_000L
                )
            )
            pendingPrefs().edit().putString(
                "$userId|counter|r19_meta_counter",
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
                snapshot, rawFinalCount = 100L,
                deltaClaimed = false
            )

            val after = db.customCounterDao()
                .getCounter("r19_meta_counter")
            assertNotNull(after)
            assertEquals(105L, after!!.currentCount)
            assertEquals(100L, after.lastSyncedCount)
            assertTrue(
                pendingPrefs().contains(
                    "$userId|counter|r19_meta_counter"
                )
            )
            Unit
        }

    // P3-4: scrub only after a durable identity copy.
    @Test
    fun identityScrubGatedOnCommit() {
        // Commit attempted and failed: never scrub, even
        // though memory now reads migrated.
        assertFalse(
            WidgetAndFloatingBridge.identityScrubAllowed(
                alreadyMigrated = false,
                identityCommitSucceeded = false
            )
        )
        assertFalse(
            WidgetAndFloatingBridge.identityScrubAllowed(
                alreadyMigrated = true,
                identityCommitSucceeded = false
            )
        )
        // Commit succeeded: scrub.
        assertTrue(
            WidgetAndFloatingBridge.identityScrubAllowed(
                alreadyMigrated = false,
                identityCommitSucceeded = true
            )
        )
        // Migrated in an earlier process, no failure
        // known: scrub stale keys (restore case).
        assertTrue(
            WidgetAndFloatingBridge.identityScrubAllowed(
                alreadyMigrated = true,
                identityCommitSucceeded = null
            )
        )
        assertFalse(
            WidgetAndFloatingBridge.identityScrubAllowed(
                alreadyMigrated = false,
                identityCommitSucceeded = null
            )
        )
    }

    // P3-5: a minted device key whose commit failed is
    // not usable — memory holding it proves nothing.
    @Test
    fun deltaDeviceKeyCommitHonoured() {
        assertTrue(
            DuroodRepository.deltaDeviceKeyCommitUsable(true)
        )
        assertFalse(
            DuroodRepository.deltaDeviceKeyCommitUsable(false)
        )
    }

    // P3-6: spent-record detection covers the rebased-
    // below-snapshot clear failure without breaking the
    // legit landing-unknown retry.
    @Test
    fun pendingDeltaRecordSpentDetection() {
        val existing = DuroodRepository.PendingDeltaPush(
            pushId = "push1",
            snapshotCount = 110L,
            snapshotUpdatedAtMillis = 1_000L,
            baseline = 100L
        )
        fun reusable(baseline: Long, count: Long) =
            DuroodRepository.pendingDeltaRecordReusable(
                existing, baseline, count
            )
        // Legit retry: baseline unmoved, count at/above
        // snapshot (taps since the claim).
        assertTrue(reusable(100L, 110L))
        assertTrue(reusable(100L, 115L))
        // Clear failure after rebase below snapshot:
        // baseline 60, taps to 65 — spent, claim fresh.
        assertFalse(reusable(60L, 65L))
        // Baseline reached the snapshot: spent.
        assertFalse(reusable(110L, 110L))
        // Baseline moved any other way: accounted.
        assertFalse(reusable(105L, 115L))
        // Count fell below snapshot, baseline unmoved.
        assertFalse(reusable(100L, 105L))
    }

    // P3-7: Setup warns/blocks like Settings instead of
    // silently clamping years or truncating daily.
    @Test
    fun setupPlanRangeGuards() {
        assertTrue(setupDailyOverMax("100000000"))
        assertFalse(setupDailyOverMax("10000000"))
        assertFalse(setupDailyOverMax(""))
        // 0.001 years implies far over 10,000,000/day.
        assertTrue(setupYearsOutOfRange("0.001"))
        // Huge years imply under 1/day.
        assertTrue(setupYearsOutOfRange("100000"))
        assertFalse(setupYearsOutOfRange("10.54"))
        assertFalse(setupYearsOutOfRange(""))
        assertFalse(setupYearsOutOfRange("0"))
    }
}
