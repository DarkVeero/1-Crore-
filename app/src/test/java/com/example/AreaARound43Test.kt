package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.widget.WidgetAndFloatingBridge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 43 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound43Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WidgetAndFloatingBridge.resetForTest(context)
        prefs = context.getSharedPreferences(
            "round43_prefs", Context.MODE_PRIVATE
        )
        prefs.edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    // F1: distinct raw values sharing length and
    // head/tail (the old sampled fingerprint) both
    // preserve; a repeat short-circuits with no
    // duplicate append.
    @Test
    fun preserveDistinctRawSameHeadTailBothKept() {
        val head = "h".repeat(8_192)
        val tail = "t".repeat(8_192)
        val first = head + "AAAA" + tail
        val second = head + "BBBB" + tail
        prefs.preserveCorruptRaw("k", first)
        prefs.preserveCorruptRaw("k", second)
        val preserved = prefs.readPreservedCorruptRaw("k")
        assertNotNull(preserved)
        assertTrue(preserved!!.contains("AAAA"))
        assertTrue(preserved.contains("BBBB"))
        val lengthAfterBoth = preserved.length
        prefs.preserveCorruptRaw("k", first)
        prefs.preserveCorruptRaw("k", second)
        assertEquals(
            lengthAfterBoth,
            prefs.readPreservedCorruptRaw("k")!!.length
        )
    }

    // F1: a junk-appended mega marker still parses
    // its bounded prefix — the repeat preserve
    // short-circuits and the preserved copy reads.
    @Test
    fun preserveMegaMarkerPrefixShortCircuits() {
        prefs.preserveCorruptRaw("m", "garbage-one")
        val markerKey = "m#corrupt_raw#marker"
        val marker = prefs.getString(markerKey, null)
        assertNotNull(marker)
        prefs.edit()
            .putString(markerKey, marker + "\n" + "x".repeat(100_000))
            .commit()
        prefs.preserveCorruptRaw("m", "garbage-one")
        assertEquals(
            "garbage-one",
            prefs.readPreservedCorruptRaw("m")
        )
    }

    // F1: sets differing only beyond the preserved
    // repr entry cap have distinct fingerprints —
    // the second is not skipped as a repeat.
    @Test
    fun preserveSetDistinctBeyondReprCapNotSkipped() {
        val base = (0 until 5_000).map { "e$it" }.toSet()
        val first = base + "yyyy"
        val second = base + "zzzz"
        prefs.preserveCorruptRaw("s", first)
        val firstMarker =
            prefs.getString("s#corrupt_raw#marker", null)!!
        prefs.preserveCorruptRaw("s", second)
        val secondLength =
            prefs.readPreservedCorruptRaw("s")!!.length
        // The bounded reprs are identical (the
        // differing entry sits past the repr cap),
        // so length/text cannot grow; the distinct
        // fingerprint must still be recorded — a
        // skipped repeat would leave the marker as-is.
        val secondMarker =
            prefs.getString("s#corrupt_raw#marker", null)!!
        assertTrue(secondMarker != firstMarker)
        assertEquals(
            2, secondMarker.lines().drop(1).size
        )
        // Exact repeat still short-circuits.
        prefs.preserveCorruptRaw("s", second)
        assertEquals(
            secondLength,
            prefs.readPreservedCorruptRaw("s")!!.length
        )
    }

    // F1: preserving numeric/boolean getters judge
    // length before trim/lowercase; padded legit
    // values still recover byte-stably.
    @Test
    fun preservingGettersLengthFirst() {
        prefs.edit()
            .putString("long_mega", " ".repeat(100_000) + "123")
            .putString("long_ok", " 123 ")
            .putString("int_mega", "9".repeat(100_000))
            .putString("bool_mega", " ".repeat(100_000) + "true")
            .putString("bool_ok", " true ")
            .putString("set_mega", " ".repeat(100_000))
            .putString("set_ok", "entry-1")
            .commit()
        assertEquals(0L, prefs.safeGetLongPreserving("long_mega", 0L))
        assertNotNull(
            prefs.readPreservedCorruptRaw("long_mega")
        )
        assertEquals(123L, prefs.safeGetLongPreserving("long_ok", 0L))
        assertEquals(0, prefs.safeGetIntPreserving("int_mega", 0))
        assertFalse(prefs.safeGetBooleanPreserving("bool_mega", false))
        assertTrue(prefs.safeGetBooleanPreserving("bool_ok", false))
        assertTrue(prefs.safeGetStringSetPreserving("set_mega").isEmpty())
        assertEquals(
            setOf("entry-1"),
            prefs.safeGetStringSetPreserving("set_ok")
        )
    }

    // F1: the corrupt-set branch examines bounded —
    // valid entries recover, the mega entry is
    // preserved aside instead of mapped/filtered
    // whole.
    @Test
    fun preservingSetBranchBoundedExamination() {
        val fake = FakePrefs(
            mutableMapOf<String, Any?>(
                "k" to setOf<Any>(
                    "valid-1",
                    "x".repeat(100_000),
                    42,
                    "  "
                )
            )
        )
        assertEquals(
            setOf("valid-1", "42"),
            fake.safeGetStringSetPreserving("k")
        )
        assertNotNull(fake.readPreservedCorruptRaw("k"))
    }

    // F2: tap on a corrupt negative row heals to the
    // clamped base first; added is the display delta.
    @Test
    fun tapCorruptNegativeHealsAddedIsDisplayDelta() =
        runBlocking {
            val userId = "r43_tap_user"
            val today = LocalDate.now().toString()
            db.dailyCountDao().upsertDay(
                DailyCountEntity(
                    userId = userId, dateKey = today, count = -5L
                )
            )
            assertEquals(
                1L,
                db.dailyCountDao()
                    .incrementDay(userId, today, 1L, 1_000L)
            )
            assertEquals(
                1L,
                db.dailyCountDao().getDay(userId, today)!!.count
            )
            db.customCounterDao().upsertCounter(
                CustomCounterEntity(
                    id = "neg", userId = userId, name = "Neg",
                    targetCount = 10L, currentCount = -5L
                )
            )
            assertEquals(
                1L,
                db.customCounterDao()
                    .incrementCounter(userId, "neg", 1L, 1_000L)
            )
            assertEquals(
                1L,
                db.customCounterDao().getCounter("neg")!!
                    .currentCount
            )
        }

    // F2: tap on a corrupt over-cap row heals to the
    // displayed cap (added 0, heal persisted); a
    // legit at-cap row still writes nothing.
    @Test
    fun tapCorruptOverCapHealsLegitCapWritesNothing() =
        runBlocking {
            val userId = "r43_cap_user"
            val today = LocalDate.now().toString()
            db.dailyCountDao().upsertDay(
                DailyCountEntity(
                    userId = userId, dateKey = today,
                    count = Long.MAX_VALUE,
                    pendingSync = false, updatedAtMillis = 111L
                )
            )
            assertEquals(
                0L,
                db.dailyCountDao()
                    .incrementDay(userId, today, 1L, 999L)
            )
            val healed = db.dailyCountDao().getDay(userId, today)!!
            assertEquals(100_000_000L, healed.count)
            assertTrue(healed.pendingSync)

            // Round 45 F3: legit stamp — 111 is
            // encode-refused and now heals on tap.
            db.dailyCountDao().upsertDay(
                healed.copy(
                    pendingSync = false,
                    updatedAtMillis = 1_700_000_000_000L
                )
            )
            assertEquals(
                0L,
                db.dailyCountDao().incrementDay(
                    userId, today, 1L, 1_700_000_001_000L
                )
            )
            val legit = db.dailyCountDao().getDay(userId, today)!!
            assertFalse(legit.pendingSync)
            assertEquals(1_700_000_000_000L, legit.updatedAtMillis)

            db.customCounterDao().upsertCounter(
                CustomCounterEntity(
                    id = "big", userId = userId, name = "Big",
                    targetCount = 10L,
                    currentCount = Long.MAX_VALUE,
                    pendingSync = false, updatedAtMillis = 222L
                )
            )
            assertEquals(
                0L,
                db.customCounterDao()
                    .incrementCounter(userId, "big", 1L, 999L)
            )
            assertEquals(
                100_000_000L,
                db.customCounterDao().getCounter("big")!!
                    .currentCount
            )
        }

    // F2: edit delta from the clamped dialog-open
    // count lands exactly on the typed value from a
    // corrupt raw row; unchanged Save (delta 0)
    // heals; legit delta 0 writes nothing.
    @Test
    fun editDeltaLandsExactlyFromCorruptRow() = runBlocking {
        val userId = "r43_edit_user"
        val today = LocalDate.now().toString()
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c", userId = userId, name = "C",
                targetCount = 10L, currentCount = -100L
            )
        )
        // Typed 5, dialog-open clamped 0 -> delta 5.
        db.customCounterDao().adjustCounter(userId, "c", 5L, 1_000L)
        assertEquals(
            5L,
            db.customCounterDao().getCounter("c")!!.currentCount
        )
        db.customCounterDao().upsertCounter(
            db.customCounterDao().getCounter("c")!!
                .copy(currentCount = Long.MAX_VALUE)
        )
        // Typed 99,999,999, open clamped 100M -> -1.
        db.customCounterDao().adjustCounter(userId, "c", -1L, 2_000L)
        assertEquals(
            99_999_999L,
            db.customCounterDao().getCounter("c")!!.currentCount
        )
        // Unchanged Save heals a corrupt row.
        db.customCounterDao().upsertCounter(
            db.customCounterDao().getCounter("c")!!
                .copy(currentCount = -7L)
        )
        db.customCounterDao().adjustCounter(userId, "c", 0L, 3_000L)
        assertEquals(
            0L,
            db.customCounterDao().getCounter("c")!!.currentCount
        )
        // Legit delta 0 writes nothing.
        val legit = db.customCounterDao().getCounter("c")!!
            .copy(
                currentCount = 42L, pendingSync = false,
                // Round 45 F3: legit stamp (444 heals).
                updatedAtMillis = 1_700_000_000_000L
            )
        db.customCounterDao().upsertCounter(legit)
        db.customCounterDao().adjustCounter(
            userId, "c", 0L, 1_700_000_001_000L
        )
        val after = db.customCounterDao().getCounter("c")!!
        assertEquals(42L, after.currentCount)
        assertFalse(after.pendingSync)
        assertEquals(1_700_000_000_000L, after.updatedAtMillis)

        // Day twin + saturating deltas.
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = -100L
            )
        )
        db.dailyCountDao().adjustDay(userId, today, 5L, 1_000L)
        assertEquals(
            5L,
            db.dailyCountDao().getDay(userId, today)!!.count
        )
        db.dailyCountDao()
            .adjustDay(userId, today, Long.MAX_VALUE, 2_000L)
        assertEquals(
            100_000_000L,
            db.dailyCountDao().getDay(userId, today)!!.count
        )
        db.dailyCountDao()
            .adjustDay(userId, today, Long.MIN_VALUE, 3_000L)
        assertEquals(
            0L,
            db.dailyCountDao().getDay(userId, today)!!.count
        )
    }

    // F2: backup export still refuses a corrupt row
    // loudly (no silent clamp in encode); after a
    // heal-on-write the same row exports.
    @Test
    fun backupExportableAfterHeal() = runBlocking {
        val userId = "r43_backup_user"
        val today = LocalDate.now().toString()
        val corrupt = DailyCountEntity(
            userId = userId, dateKey = today,
            count = Long.MAX_VALUE
        )
        try {
            BackupCodec.encode(null, listOf(corrupt))
            fail("encode of corrupt day should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains(today))
        }
        db.dailyCountDao().upsertDay(corrupt)
        db.dailyCountDao().incrementDay(userId, today, 1L, 1_000L)
        val healed = db.dailyCountDao().getDay(userId, today)!!
        val encoded = BackupCodec.encode(null, listOf(healed))
        assertTrue(encoded.contains("100000000"))
    }

    // F3: all-time total clamps per row in SQL — two
    // Long.MAX days neither poison nor overflow it;
    // legit rows sum exactly.
    @Test
    fun totalClampsPerRowNoOverflow() = runBlocking {
        val userId = "r43_total_user"
        val today = LocalDate.now()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today.toString(),
                count = Long.MAX_VALUE
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = today.minusDays(1).toString(),
                count = Long.MAX_VALUE
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = today.minusDays(2).toString(),
                count = -500L
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = today.minusDays(3).toString(),
                count = 500L
            )
        )
        assertEquals(
            200_000_500L,
            db.dailyCountDao().getTotalCountOnce(userId)
        )
        assertEquals(
            200_000_500L,
            db.dailyCountDao().observeTotalCount(userId).first()
        )
        assertEquals(
            100_000_000L,
            db.dailyCountDao()
                .observeDayCount(userId, today.toString())
                .first()
        )
    }

    // F3: pending total clamps per row too — corrupt
    // count/baseline pairs cannot overflow it, and
    // the legit unsynced delta is unchanged.
    @Test
    fun pendingTotalClampsPerRow() = runBlocking {
        val userId = "r43_pending_user"
        val today = LocalDate.now()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today.toString(),
                count = Long.MAX_VALUE, pendingSync = true,
                lastSyncedCount = 0L
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = today.minusDays(1).toString(),
                count = Long.MAX_VALUE, pendingSync = true,
                lastSyncedCount = Long.MIN_VALUE
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = today.minusDays(2).toString(),
                count = 2_600L, pendingSync = true,
                lastSyncedCount = 2_595L
            )
        )
        assertEquals(
            200_000_005L,
            db.dailyCountDao()
                .observePendingDuroodTotal(userId).first()
        )
    }

    // F3: widget read path returns clamped counts
    // for corrupt rows instead of crashing.
    @Test
    fun widgetReadClampedNoCrash() = runBlocking {
        val today = LocalDate.now()
        // Seed both the override uid and the fallback
        // uid: identity resolution depends on whether
        // Firebase is initialised in this JVM, and
        // either resolution must read clamped counts.
        for (uid in listOf(
            "r43_widget_user",
            WidgetAndFloatingBridge.FALLBACK_USER_ID
        )) {
            db.dailyCountDao().upsertDay(
                DailyCountEntity(
                    userId = uid, dateKey = today.toString(),
                    count = Long.MAX_VALUE
                )
            )
            db.dailyCountDao().upsertDay(
                DailyCountEntity(
                    userId = uid,
                    dateKey = today.minusDays(1).toString(),
                    count = Long.MAX_VALUE
                )
            )
        }
        val snap = WidgetAndFloatingBridge.readCountsFromDatabase(
            context = context,
            db = db,
            userIdOverride = "r43_widget_user",
            todayKey = today.toString()
        )
        assertEquals(100_000_000L, snap.todayCount)
        assertEquals(200_000_000L, snap.totalCount)
    }

    /** Minimal prefs fake whose typed set read
     * throws, simulating a corrupt-typed set slot
     * real prefs files cannot produce in tests. */
    private class FakePrefs(
        private val map: MutableMap<String, Any?>
    ) : SharedPreferences {
        override fun getAll(): Map<String, *> = map
        override fun getString(
            key: String, defValue: String?
        ): String? = map[key] as? String ?: defValue
        override fun getStringSet(
            key: String, defValues: Set<String>?
        ): Set<String>? =
            throw ClassCastException("corrupt set slot")
        override fun getInt(key: String, defValue: Int): Int =
            map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long =
            map[key] as? Long ?: defValue
        override fun getFloat(
            key: String, defValue: Float
        ): Float = map[key] as? Float ?: defValue
        override fun getBoolean(
            key: String, defValue: Boolean
        ): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean =
            key in map
        override fun edit(): SharedPreferences.Editor =
            FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            listener:
            SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener:
            SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class FakeEditor :
            SharedPreferences.Editor {
            override fun putString(
                key: String, value: String?
            ): SharedPreferences.Editor {
                map[key] = value
                return this
            }
            override fun putStringSet(
                key: String, values: Set<String>?
            ): SharedPreferences.Editor {
                map[key] = values
                return this
            }
            override fun putInt(
                key: String, value: Int
            ): SharedPreferences.Editor {
                map[key] = value
                return this
            }
            override fun putLong(
                key: String, value: Long
            ): SharedPreferences.Editor {
                map[key] = value
                return this
            }
            override fun putFloat(
                key: String, value: Float
            ): SharedPreferences.Editor {
                map[key] = value
                return this
            }
            override fun putBoolean(
                key: String, value: Boolean
            ): SharedPreferences.Editor {
                map[key] = value
                return this
            }
            override fun remove(
                key: String
            ): SharedPreferences.Editor {
                map.remove(key)
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                map.clear()
                return this
            }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
    }
}
