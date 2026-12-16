package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 48 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
//
// F1: SQLite length() / GLOB / comparisons stop at
// an embedded NUL, so a day key
// '2026-01-01' + NUL + junk and a counter id
// 'valid' + NUL + 'evil' looked valid to the
// Round 47 candidate queries and never
// candidated, while the Kotlin judges reject
// both — sync succeeded with no invalid-identity
// warning. The queries now candidate on
// instr(col, char(0)) > 0 and append an invalid
// '!' marker in the SELECT (substr truncates at
// the NUL, so the bare valid-looking prefix would
// re-judge valid and the warning would still be
// lost). NUL rows are seeded with raw SQL
// char(0) inserts, exactly as a corrupt / restored
// row would sit in the table.
@RunWith(RobolectricTestRunner::class)
class AreaARound48Test {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context =
            ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun exec(sql: String) {
        db.openHelper.writableDatabase.execSQL(sql)
    }

    private fun insertRawDay(
        userId: String,
        dateKeyExpr: String,
        pending: Boolean
    ) {
        exec(
            "INSERT INTO daily_counts (userId, dateKey, " +
                "`count`, pendingSync, isManualEdit, " +
                "updatedAtMillis, dailyTarget, " +
                "lastSyncedCount, metadataPendingSync) " +
                "VALUES ('$userId', $dateKeyExpr, 100, " +
                "${if (pending) 1 else 0}, 0, 0, 0, -1, 0)"
        )
    }

    private fun insertRawCounter(
        idExpr: String,
        userId: String,
        pending: Boolean,
        deleted: Boolean
    ) {
        exec(
            "INSERT INTO custom_counters (id, userId, " +
                "name, targetCount, currentCount, " +
                "pendingSync, isManualEdit, isDeleted, " +
                "createdAtMillis, updatedAtMillis, " +
                "lastSyncedCount, metadataPendingSync) " +
                "VALUES ($idExpr, '$userId', 'Istighfar', " +
                "3300, 120, ${if (pending) 1 else 0}, 0, " +
                "${if (deleted) 1 else 0}, 0, 0, -1, 0)"
        )
    }

    // F1: the Kotlin judges already reject NUL
    // identities — it was only the SQL candidate
    // filter that could not see them.
    @Test
    fun kotlinJudgesRejectNulIdentities() {
        assertEquals(
            2,
            DuroodRepository.countInvalidDayIdentities(
                listOf(
                    "2026-01-01\u0000junk",
                    "\u00002026-01-01"
                )
            )
        )
        assertEquals(
            2,
            DuroodRepository.countInvalidCounterIdentities(
                listOf("valid\u0000evil", "\u0000valid")
            )
        )
    }

    // F1: NUL day keys candidate (pending or not)
    // with the '!' marker, so the exact re-judge
    // counts them and the sync warning fires.
    // Valid rows and other users' NUL rows never
    // candidate; a plain invalid row still does.
    @Test
    fun nulDayKeysCandidateWithMarker() = runBlocking {
        val uid = "r48_user"
        val today = LocalDate.now()
        val maxValid = today.plusDays(
            BackupCodec.FUTURE_DATE_ALLOWANCE_DAYS
        ).toString()
        val dao = db.dailyCountDao()
        fun day(dateKey: String, pending: Boolean) =
            DailyCountEntity(
                userId = uid, dateKey = dateKey,
                count = 100L, pendingSync = pending
            )
        // Valid prefix twin: same visible date as
        // the NUL row below, must not candidate.
        dao.upsertDay(day("2026-01-01", false))
        dao.upsertDay(day(today.toString(), false))
        // The F1 hole: valid date + NUL + junk,
        // non-pending (quarantined, syncs silently
        // without the warning).
        insertRawDay(
            uid, "'2026-01-01' || char(0) || 'junk'",
            pending = false
        )
        // NUL first: substr truncates to empty, the
        // marker alone must still judge invalid.
        insertRawDay(
            uid, "char(0) || '2026-01-01'",
            pending = true
        )
        // Trailing NUL only.
        insertRawDay(
            uid, "'2025-06-15' || char(0)",
            pending = false
        )
        // Plain invalid regression.
        dao.upsertDay(day("not-a-date", false))
        // Another user's NUL row never candidates.
        insertRawDay(
            "other", "'2026-01-01' || char(0) || 'junk'",
            pending = false
        )

        val candidates = dao.getInvalidDayKeyCandidates(
            uid, maxValid, BackupCodec.MAX_BACKUP_DAYS
        )
        assertEquals(
            setOf(
                "2026-01-01!", "!", "2025-06-15!",
                "not-a-date"
            ),
            candidates.toSet()
        )
        assertEquals(4, candidates.size)
        // Marker form stays inside the Round 47
        // 11-char identity bound.
        assertTrue(candidates.all { it.length <= 11 })
        assertEquals(
            4,
            DuroodRepository.countInvalidDayIdentities(
                candidates
            )
        )
        assertTrue(
            DuroodRepository.invalidIdentityWarning(
                "day",
                DuroodRepository.countInvalidDayIdentities(
                    candidates
                )
            )!!.contains("4 day record(s)")
        )
    }

    // F1 counter twin: NUL ids candidate (pending
    // or not) with the '!' marker — including a
    // full 128-char valid prefix, where the marker
    // is the 129th char. Valid, deleted and other
    // users' rows never candidate.
    @Test
    fun nulCounterIdsCandidateWithMarker() = runBlocking {
        val uid = "r48_user"
        val counterDao = db.customCounterDao()
        fun counter(
            id: String,
            pending: Boolean = false,
            deleted: Boolean = false
        ) = CustomCounterEntity(
            id = id, userId = uid, name = "Istighfar",
            targetCount = 3300L, currentCount = 120L,
            pendingSync = pending, isDeleted = deleted
        )
        // Valid twins of the NUL rows below.
        counterDao.upsertCounter(counter("valid"))
        counterDao.upsertCounter(counter("a".repeat(128)))
        // The F1 hole: valid id + NUL + evil,
        // non-pending.
        insertRawCounter(
            "'valid' || char(0) || 'evil'", uid,
            pending = false, deleted = false
        )
        // 128-char valid prefix + NUL + evil:
        // length() stops at 128, GLOB sees clean.
        insertRawCounter(
            "'" + "a".repeat(128) + "' || char(0) || 'evil'",
            uid, pending = true, deleted = false
        )
        // NUL first.
        insertRawCounter(
            "char(0) || 'valid'", uid,
            pending = false, deleted = false
        )
        // Plain invalid regression.
        counterDao.upsertCounter(counter("bad id!"))
        // Deleted NUL row keeps its delete path —
        // no warning candidate (Round 47 rule).
        insertRawCounter(
            "'deleted' || char(0) || 'evil'", uid,
            pending = false, deleted = true
        )
        // Another user's NUL row never candidates.
        insertRawCounter(
            "'other' || char(0) || 'evil'", "other",
            pending = false, deleted = false
        )

        val candidates = counterDao
            .getInvalidCounterIdCandidates(
                uid, BackupCodec.MAX_BACKUP_DAYS
            )
        assertEquals(
            setOf(
                "valid!", "a".repeat(128) + "!", "!",
                "bad id!"
            ),
            candidates.toSet()
        )
        assertEquals(4, candidates.size)
        // Marker form stays inside the Round 47
        // 129-char identity bound.
        assertTrue(candidates.all { it.length <= 129 })
        assertEquals(
            4,
            DuroodRepository.countInvalidCounterIdentities(
                candidates
            )
        )
        assertTrue(
            DuroodRepository.invalidIdentityWarning(
                "counter",
                DuroodRepository
                    .countInvalidCounterIdentities(candidates)
            )!!.contains("4 counter record(s)")
        )
    }
}
