package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Quota fix (owner order 28 Dec 2026): windowed history
// sync + 2-query announcement poll. The network fetch
// itself is not directly testable here; every pure
// decision that bounds the reads is asserted.
@RunWith(RobolectricTestRunner::class)
class QuotaHistorySyncTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance()
    )

    @Test
    fun historyWindowIsLastEightDays() {
        // Today - 7 .. today = 8 day docs at most on a
        // normal sync, however long the history is.
        assertEquals(
            "2026-12-21",
            DuroodRepository.historyFetchCutoffKey(
                LocalDate.of(2026, 12, 28)
            )
        )
        assertEquals(
            "2026-12-25",
            DuroodRepository.historyFetchCutoffKey(
                LocalDate.of(2027, 1, 1)
            )
        )
    }

    @Test
    fun fullHistoryOnlyWhenNeeded() {
        val week = DuroodRepository.FULL_HISTORY_RECONCILE_INTERVAL_MS
        // Normal sync, reconciled yesterday: windowed.
        assertFalse(
            DuroodRepository.shouldFetchFullHistory(
                hasLocalDays = true,
                lastFullFetchMillis = now - day,
                nowMillis = now,
                forceFull = false
            )
        )
        // A week since the last reconcile: full.
        assertTrue(
            DuroodRepository.shouldFetchFullHistory(
                hasLocalDays = true,
                lastFullFetchMillis = now - week,
                nowMillis = now,
                forceFull = false
            )
        )
        // Fresh phone / restore (no local days): full,
        // however recent the stamp claims to be.
        assertTrue(
            DuroodRepository.shouldFetchFullHistory(
                hasLocalDays = false,
                lastFullFetchMillis = now,
                nowMillis = now,
                forceFull = false
            )
        )
        // Never reconciled (first sync after update): full.
        assertTrue(
            DuroodRepository.shouldFetchFullHistory(
                hasLocalDays = true,
                lastFullFetchMillis = 0L,
                nowMillis = now,
                forceFull = false
            )
        )
        // Manual Sync Now always forces full.
        assertTrue(
            DuroodRepository.shouldFetchFullHistory(
                hasLocalDays = true,
                lastFullFetchMillis = now,
                nowMillis = now,
                forceFull = true
            )
        )
    }

    @Test
    fun announcementPollIsTwoQueriesSweepIsDaily() {
        val repo = repo()
        // Normal poll: live/future + tombstone only.
        val poll = repo.announcementScopeQueries(now, fullSweep = false)
        assertEquals(2, poll.size)
        assertTrue(
            poll.any {
                it.field == "endAtMillis" && it.lowerBound == now
            }
        )
        assertTrue(
            poll.any { it.field == "deleted" && it.equalTo == true }
        )
        // Full sweep keeps every scope.
        val sweep = repo.announcementScopeQueries(now, fullSweep = true)
        assertEquals(13, sweep.size)
        // Sweep at most once a day; never-run sweeps.
        assertTrue(
            DuroodRepository.shouldRunAnnouncementFullSweep(0L, now)
        )
        assertFalse(
            DuroodRepository.shouldRunAnnouncementFullSweep(
                now - day + 60_000L, now
            )
        )
        assertTrue(
            DuroodRepository.shouldRunAnnouncementFullSweep(
                now - day, now
            )
        )
    }
}
