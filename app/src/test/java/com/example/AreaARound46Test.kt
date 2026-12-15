package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.data.local.counterPushHealTarget
import com.example.data.local.counterRowNeedsHeal
import com.example.data.local.dayRowNeedsHeal
import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.util.Date

// Round 46 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound46Test {

    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        val context =
            ApplicationProvider.getApplicationContext<Context>()
        prefs = context.getSharedPreferences(
            "round46_prefs", Context.MODE_PRIVATE
        )
        prefs.edit().clear().commit()
    }

    private fun pastTs(now: Long) = Timestamp(Date(now - 60_000L))

    private fun legitDay(
        now: Long,
        dateKey: String
    ): MutableMap<String, Any?> = mutableMapOf(
        "userId" to "u1",
        "dateKey" to dateKey,
        "count" to 2600L,
        "clientUpdatedAt" to now,
        "dailyTarget" to 2600L,
        "manualEditAtMillis" to now,
        "deltaPushIds" to mapOf("deviceA" to "push1"),
        "createdAt" to pastTs(now),
        "updatedAt" to pastTs(now)
    )

    // F1: a type-valid/rules-invalid day doc judges
    // exactly its damaged fields; a legit doc judges
    // empty so its push stays byte-identical.
    @Test
    fun cloudDayRepairJudgesWholeDoc() {
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()

        assertTrue(
            DuroodRepository.cloudDayRepairFields(
                legitDay(now, today), "u1", today,
                "deviceA", now
            ).isEmpty()
        )

        // manualEditAtMillis -5: the delta/metadata
        // branches never write it and were denied
        // whole-doc forever.
        val manual = legitDay(now, today)
        manual["manualEditAtMillis"] = -5L
        val manualRepair =
            DuroodRepository.cloudDayRepairFields(
                manual, "u1", today, "deviceA", now
            )
        assertEquals(0L, manualRepair["manualEditAtMillis"])
        assertEquals(1, manualRepair.size)

        // deltaPushIds non-map and >16 both heal to
        // the bounded parse, own stamp preserved.
        val nonMap = legitDay(now, today)
        nonMap["deltaPushIds"] = "push1"
        assertEquals(
            emptyMap<String, String>(),
            DuroodRepository.cloudDayRepairFields(
                nonMap, "u1", today, "deviceA", now
            )["deltaPushIds"]
        )
        val many = legitDay(now, today)
        many["deltaPushIds"] = (0 until 17).associate {
            "device$it" to "push$it"
        } + ("deviceA" to "mine")
        val manyRepair =
            DuroodRepository.cloudDayRepairFields(
                many, "u1", today, "deviceA", now
            )["deltaPushIds"] as Map<*, *>
        assertEquals(16, manyRepair.size)
        assertEquals("mine", manyRepair["deviceA"])

        // Identity mismatch + future createdAt repair
        // to the path identity / a re-stamp.
        val identity = legitDay(now, today)
        identity["userId"] = "someone-else"
        identity["dateKey"] = "2020-01-01"
        identity["createdAt"] =
            Timestamp(Date(now + 86_400_000L))
        val identityRepair =
            DuroodRepository.cloudDayRepairFields(
                identity, "u1", today, "deviceA", now
            )
        assertEquals("u1", identityRepair["userId"])
        assertEquals(today, identityRepair["dateKey"])
        assertTrue(identityRepair.containsKey("createdAt"))

        // Corrupt count / target / client stamp.
        val corrupt = legitDay(now, today)
        corrupt["count"] = -5L
        corrupt["dailyTarget"] = 20_000_000L
        corrupt["clientUpdatedAt"] = -1L
        val corruptRepair =
            DuroodRepository.cloudDayRepairFields(
                corrupt, "u1", today, "deviceA", now
            )
        assertEquals(0L, corruptRepair["count"])
        assertTrue(corruptRepair.containsKey("dailyTarget"))
        assertEquals(0L, corruptRepair["clientUpdatedAt"])
        assertTrue(
            DuroodRepository.cloudCountNeedsRepair(-5L)
        )
        assertFalse(
            DuroodRepository.cloudCountNeedsRepair(2600L)
        )

        // Payload fields win over repair; an empty
        // repair returns the payload itself.
        val payload = mapOf<String, Any>(
            "manualEditAtMillis" to now
        )
        assertSame(
            payload,
            DuroodRepository.withCloudRepair(
                payload, emptyMap()
            )
        )
        assertEquals(
            now,
            DuroodRepository.withCloudRepair(
                payload, manualRepair
            )["manualEditAtMillis"]
        )
    }

    // F1 counter/profile twins.
    @Test
    fun cloudCounterAndProfileRepairJudgeWholeDoc() {
        val now = System.currentTimeMillis()
        val counter = mutableMapOf<String, Any?>(
            "userId" to "u1",
            "name" to "Istighfar",
            "targetCount" to 3300L,
            "currentCount" to 120L,
            "clientUpdatedAt" to now,
            "manualEditAtMillis" to -5L,
            "deltaPushIds" to "junk",
            "createdAt" to Timestamp(Date(now + 86_400_000L)),
            "updatedAt" to pastTs(now)
        )
        val counterRepair =
            DuroodRepository.cloudCounterRepairFields(
                counter, "u1", "deviceA", now
            )
        assertEquals(0L, counterRepair["manualEditAtMillis"])
        assertEquals(
            emptyMap<String, String>(),
            counterRepair["deltaPushIds"]
        )
        assertTrue(counterRepair.containsKey("createdAt"))
        assertFalse(counterRepair.containsKey("name"))

        counter["manualEditAtMillis"] = now
        counter["deltaPushIds"] =
            mapOf("deviceA" to "push1")
        counter["createdAt"] = pastTs(now)
        assertTrue(
            DuroodRepository.cloudCounterRepairFields(
                counter, "u1", "deviceA", now
            ).isEmpty()
        )

        fun legitProfile(): MutableMap<String, Any?> =
            mutableMapOf(
                "userId" to "u1",
                "displayName" to "Amina Tariq",
                "dailyTarget" to 2600L,
                "setupCompleted" to true,
                "reminder1Hour" to 18L,
                "reminder1Minute" to 0L,
                "reminder2Hour" to 21L,
                "reminder2Minute" to 0L,
                "remindersEnabled" to true,
                "themeMode" to "bw",
                "startedAtMillis" to now - 86_400_000L,
                "createdAt" to pastTs(now),
                "updatedAt" to pastTs(now)
            )
        assertTrue(
            DuroodRepository.cloudProfileRepairFields(
                legitProfile(), "u1", now
            ).isEmpty()
        )
        // deleted=false is legit; a non-bool deleted
        // and a negative deletedAtMillis repair by
        // deletion, never guessed into a tombstone.
        val notDeleted = legitProfile()
        notDeleted["deleted"] = false
        notDeleted["deletedAtMillis"] = 0L
        assertTrue(
            DuroodRepository.cloudProfileRepairFields(
                notDeleted, "u1", now
            ).isEmpty()
        )
        val damaged = legitProfile()
        damaged["deleted"] = "yes"
        damaged["deletedAtMillis"] = -5L
        damaged["userId"] = "someone-else"
        damaged["createdAt"] =
            Timestamp(Date(now + 86_400_000L))
        val profileRepair =
            DuroodRepository.cloudProfileRepairFields(
                damaged, "u1", now
            )
        assertTrue(profileRepair.containsKey("deleted"))
        assertTrue(
            profileRepair.containsKey("deletedAtMillis")
        )
        assertEquals("u1", profileRepair["userId"])
        assertTrue(profileRepair.containsKey("createdAt"))
    }

    // F2: needsHeal judges identity; encode skips
    // invalid-identity rows with a count instead of
    // failing the whole backup or dropping silently.
    @Test
    fun invalidIdentityQuarantinedNotDropped() {
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        fun day(dateKey: String) = DailyCountEntity(
            userId = "u1", dateKey = dateKey, count = 100L,
            pendingSync = true, updatedAtMillis = now,
            dailyTarget = 2600, lastSyncedCount = -1L
        )
        assertFalse(dayRowNeedsHeal(day(today), now))
        assertTrue(dayRowNeedsHeal(day("not-a-date"), now))
        assertTrue(
            dayRowNeedsHeal(
                day(LocalDate.now().plusDays(10).toString()),
                now
            )
        )
        assertTrue(dayRowNeedsHeal(day("1999-12-31"), now))

        fun counter(id: String) = CustomCounterEntity(
            id = id, userId = "u1", name = "Istighfar",
            targetCount = 3300L, currentCount = 120L,
            pendingSync = true, createdAtMillis = now,
            updatedAtMillis = now
        )
        assertFalse(
            counterRowNeedsHeal(
                counter("550e8400-e29b-41d4-a716-446655440000"),
                now
            )
        )
        assertTrue(
            counterRowNeedsHeal(counter("bad id!"), now)
        )
        assertTrue(counterRowNeedsHeal(counter(""), now))

        val profile = UserProfileEntity(
            userId = "u1", displayName = "Amina Tariq",
            dailyTarget = 2600, setupCompleted = true,
            startedAtMillis = now - 86_400_000L,
            updatedAtMillis = now
        )
        val outcome = BackupCodec.encodeWithOutcome(
            profile,
            listOf(day(today), day("not-a-date")),
            listOf(
                counter("counter_1"),
                counter("bad id!")
            )
        )
        assertEquals(1, outcome.skippedInvalidDays)
        assertEquals(1, outcome.skippedInvalidCounters)
        assertEquals(2, outcome.skippedInvalidTotal)
        val decoded = BackupCodec.decode(outcome.json)
        assertEquals(1, decoded.days.size)
        assertEquals(today, decoded.days[0].first)
        assertEquals(1, decoded.customCounters.size)
        assertEquals(
            "counter_1", decoded.customCounters[0].id
        )
        // Strict encode still fails loudly.
        try {
            BackupCodec.encode(
                profile, listOf(day("not-a-date"))
            )
            fail("strict encode must refuse invalid identity")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertNull(
            DuroodRepository.invalidIdentityWarning("day", 0)
        )
        assertTrue(
            DuroodRepository.invalidIdentityWarning(
                "day", 2
            )!!.contains("stay on this phone")
        )
    }

    // F3: a re-owned or vanished counter is skipped,
    // never pushed under this uid.
    @Test
    fun counterPushHealTargetSkipsMismatch() {
        val now = System.currentTimeMillis()
        val snapshot = CustomCounterEntity(
            id = "counter_1", userId = "u1",
            name = "Istighfar", targetCount = 3300L,
            currentCount = 120L, pendingSync = true,
            createdAtMillis = now, updatedAtMillis = now
        )
        assertSame(
            snapshot,
            counterPushHealTarget(snapshot, snapshot)
        )
        assertNull(
            counterPushHealTarget(
                snapshot,
                snapshot.copy(userId = "u2")
            )
        )
        assertNull(counterPushHealTarget(snapshot, null))
    }

    // Minor: a small-chunk set whose marker count
    // exceeds the parts present is missing its tail
    // — refuse whole instead of joining truncated
    // and re-marking it complete. The undercount
    // direction still joins (Round 45).
    @Test
    fun smallChunkMarkerTailMissingRefuses() {
        assertFalse(
            corruptChunkSetJoinable(3, listOf(3, 3))
        )
        assertTrue(
            corruptChunkSetJoinable(1, listOf(3, 3))
        )
        assertTrue(
            corruptChunkSetJoinable(2, listOf(3, 3))
        )
        assertFalse(
            corruptChunkSetJoinable(
                1,
                listOf(CORRUPT_RAW_CHUNK_CHARS, 3)
            )
        )
        assertFalse(corruptChunkSetJoinable(2, emptyList()))

        prefs.edit()
            .putString("k#corrupt_raw", "abc")
            .putString("k#corrupt_raw#2", "def")
            .putString("k#corrupt_raw#marker", "v2:3")
            .commit()
        assertNull(prefs.readPreservedCorruptRaw("k"))
        // A preserve must not re-mark the truncated
        // copy as complete or overwrite the partial set.
        prefs.preserveCorruptRaw("k", "new-entry")
        assertNull(prefs.readPreservedCorruptRaw("k"))
        assertEquals(
            "v2:3",
            prefs.getString("k#corrupt_raw#marker", null)
        )

        // Undercount still joins and re-marks actual.
        prefs.edit()
            .putString("b#corrupt_raw", "abc")
            .putString("b#corrupt_raw#2", "def")
            .putString("b#corrupt_raw#marker", "v2:1")
            .commit()
        assertEquals("abcdef", prefs.readPreservedCorruptRaw("b"))
    }
}
