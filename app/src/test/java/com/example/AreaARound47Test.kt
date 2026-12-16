package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.ui.BackupTransferState
import com.example.ui.screens.exportFailureBaseCap
import com.example.ui.screens.exportNoticeWithWarnings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 47 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound47Test {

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

    private fun warnings(): List<String> = listOfNotNull(
        DuroodRepository.invalidIdentityWarning("day", 1),
        DuroodRepository.invalidIdentityWarning("counter", 2)
    )

    // F1: warnings ride the export claim with the
    // bytes and are taken exactly once at picker
    // return — never pre-set as a status the banner
    // auto-clears while the picker is open.
    @Test
    fun exportWarningsRideClaimToPickerReturn() {
        val transfer = BackupTransferState()
        val claim = transfer.claimExport()!!
        assertTrue(
            transfer.stashExportBytes(
                byteArrayOf(1, 2, 3), claim, warnings()
            )
        )
        assertEquals(warnings(), transfer.pendingExportWarnings)

        val payload = transfer.takeExportPayload()
        assertEquals(3, payload.bytes.size)
        assertEquals(warnings(), payload.warnings)
        // Taken once: a second take is empty, and the
        // stash no longer holds the warnings.
        assertTrue(transfer.pendingExportWarnings.isEmpty())
        val second = transfer.takeExportPayload()
        assertEquals(0, second.bytes.size)
        assertTrue(second.warnings.isEmpty())
        transfer.finishExport()

        // A stale claim cannot stash its warnings over
        // the live export's.
        val live = transfer.claimExport()!!
        assertTrue(
            transfer.stashExportBytes(
                byteArrayOf(9), live, warnings()
            )
        )
        assertFalse(
            transfer.stashExportBytes(
                byteArrayOf(8), live + 99L,
                listOf("stale warning")
            )
        )
        assertEquals(warnings(), transfer.pendingExportWarnings)

        // Clearing the export clears its warnings, and
        // the next claim starts warning-free.
        assertTrue(transfer.clearExport(live))
        assertTrue(transfer.pendingExportWarnings.isEmpty())
        val next = transfer.claimExport()!!
        assertTrue(transfer.pendingExportWarnings.isEmpty())
        assertTrue(
            transfer.stashExportBytes(byteArrayOf(7), next)
        )
        assertTrue(
            transfer.takeExportPayload().warnings.isEmpty()
        )
        transfer.finishExport()
    }

    // F1: the picker-return notice joins the result
    // with the warnings whole — save success no
    // longer overwrites them, cancel shows them
    // alone, and no-warning exports read exactly as
    // before.
    @Test
    fun exportNoticeJoinsWarningsAtReturn() {
        val saved = exportNoticeWithWarnings(
            "Backup saved successfully.", warnings()
        )!!
        assertTrue(saved.startsWith("Backup saved successfully."))
        for (warning in warnings()) {
            assertTrue(saved.contains(warning))
        }
        assertTrue(saved.length <= MAX_ERROR_DETAIL_CHARS)

        // Cancel: warnings alone, no fake result.
        assertEquals(
            warnings().joinToString(" "),
            exportNoticeWithWarnings(null, warnings())
        )
        // No warnings: byte-identical old notices;
        // silent cancel stays silent.
        assertEquals(
            "Backup saved successfully.",
            exportNoticeWithWarnings(
                "Backup saved successfully.", emptyList()
            )
        )
        assertNull(exportNoticeWithWarnings(null, emptyList()))
    }

    // F1: a failure base composed under the reserved
    // cap keeps BOTH the kept-vs-damaged suffix and
    // the warnings whole inside the banner cap, even
    // with a mega cause detail.
    @Test
    fun exportFailureNoticeKeepsSuffixAndWarnings() {
        val base = composeCappedWithSuffix(
            prefix = "Backup export failed: ",
            detail = "x".repeat(5_000),
            suffix = " Your previous backup in that " +
                "file was kept.",
            maxChars = exportFailureBaseCap(warnings())
        )
        val notice = exportNoticeWithWarnings(
            base, warnings()
        )!!
        assertTrue(notice.contains("was kept."))
        for (warning in warnings()) {
            assertTrue(notice.contains(warning))
        }
        assertTrue(notice.length <= MAX_ERROR_DETAIL_CHARS)

        // No warnings: full cap, as before.
        assertEquals(
            MAX_ERROR_DETAIL_CHARS,
            exportFailureBaseCap(emptyList())
        )
    }

    // F2: exact invalid-identity counting over
    // candidate identities (the SQL pre-filter is a
    // superset; these judges decide).
    @Test
    fun countInvalidIdentitiesExact() {
        val today = LocalDate.now()
        assertEquals(
            0,
            DuroodRepository.countInvalidDayIdentities(
                listOf(
                    today.toString(),
                    today.plusDays(2).toString(),
                    "2024-02-29",
                    "2000-01-01"
                )
            )
        )
        assertEquals(
            7,
            DuroodRepository.countInvalidDayIdentities(
                listOf(
                    today.plusDays(10).toString(),
                    "1999-12-31",
                    "2023-02-29",
                    "2026-02-30",
                    "2026-04-31",
                    "2026-13-01",
                    "not-a-date"
                )
            )
        )
        assertEquals(
            0,
            DuroodRepository.countInvalidCounterIdentities(
                listOf(
                    "550e8400-e29b-41d4-a716-446655440000",
                    "counter_1",
                    "a".repeat(128)
                )
            )
        )
        assertEquals(
            3,
            DuroodRepository.countInvalidCounterIdentities(
                listOf("bad id!", "", "a".repeat(129))
            )
        )
    }

    // F2: the bounded DAO candidate queries count
    // invalid identities pending or not — the old
    // pending-only count let a non-pending
    // quarantined row sync silently. Valid rows,
    // other users' rows and deleted counters never
    // candidate.
    @Test
    fun invalidIdentityCandidatesAllRowsBounded() =
        runBlocking {
            val uid = "r47_user"
            val today = LocalDate.now()
            val maxValid = today.plusDays(
                BackupCodec.FUTURE_DATE_ALLOWANCE_DAYS
            ).toString()
            fun day(
                userId: String,
                dateKey: String,
                pending: Boolean
            ) = DailyCountEntity(
                userId = userId, dateKey = dateKey,
                count = 100L, pendingSync = pending
            )
            val dao = db.dailyCountDao()
            dao.upsertDay(day(uid, today.toString(), false))
            dao.upsertDay(day(uid, "2024-02-29", false))
            dao.upsertDay(day(uid, maxValid, false))
            // Non-pending invalid: the F2 hole.
            dao.upsertDay(
                day(uid, today.plusDays(10).toString(), false)
            )
            dao.upsertDay(day(uid, "1999-12-31", false))
            dao.upsertDay(day(uid, "2023-02-29", true))
            dao.upsertDay(day(uid, "not-a-date", false))
            dao.upsertDay(day(uid, "x".repeat(500), false))
            dao.upsertDay(day("other", "not-a-date", false))

            val dayCandidates =
                dao.getInvalidDayKeyCandidates(
                    uid, maxValid, BackupCodec.MAX_BACKUP_DAYS
                )
            assertEquals(
                5,
                DuroodRepository.countInvalidDayIdentities(
                    dayCandidates
                )
            )
            // Identities return substr-bounded.
            assertTrue(dayCandidates.all { it.length <= 11 })
            // The query itself is bounded by LIMIT.
            assertTrue(
                dao.getInvalidDayKeyCandidates(
                    uid, maxValid, 2
                ).size <= 2
            )
            assertTrue(
                DuroodRepository.invalidIdentityWarning(
                    "day",
                    DuroodRepository
                        .countInvalidDayIdentities(dayCandidates)
                )!!.contains("5 day record(s)")
            )

            fun counter(
                id: String,
                userId: String = uid,
                pending: Boolean = false,
                deleted: Boolean = false
            ) = CustomCounterEntity(
                id = id, userId = userId, name = "Istighfar",
                targetCount = 3300L, currentCount = 120L,
                pendingSync = pending, isDeleted = deleted
            )
            val counterDao = db.customCounterDao()
            counterDao.upsertCounter(counter("counter_1"))
            counterDao.upsertCounter(counter("a".repeat(128)))
            // Non-pending invalid active: the F2 hole.
            counterDao.upsertCounter(counter("bad id!"))
            counterDao.upsertCounter(
                counter("also bad?", pending = true)
            )
            counterDao.upsertCounter(counter("b".repeat(500)))
            // Deleted invalid keeps its delete path —
            // no warning candidate.
            counterDao.upsertCounter(
                counter("deleted bad!", deleted = true)
            )
            counterDao.upsertCounter(
                counter("other bad!", userId = "other")
            )

            val counterCandidates = counterDao
                .getInvalidCounterIdCandidates(
                    uid, BackupCodec.MAX_BACKUP_DAYS
                )
            assertEquals(
                3,
                DuroodRepository
                    .countInvalidCounterIdentities(
                        counterCandidates
                    )
            )
            assertTrue(
                counterCandidates.all { it.length <= 129 }
            )
            assertTrue(
                counterDao.getInvalidCounterIdCandidates(
                    uid, 1
                ).size <= 1
            )
        }
}
