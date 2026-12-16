package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.example.data.BackupCodec
import com.example.boundedCleanedNameOrNull
import com.example.saturatingAddLong
import com.example.stripInvisibleNameChars
import kotlinx.coroutines.flow.Flow

/**
 * Round 44 Area A F3: an increment's outcome — how
 * much actually landed, and whether the write left
 * a pending row behind. A zero-added heal of a
 * corrupt row writes pendingSync=true; callers
 * must still enqueue sync for it, while a legit
 * zero-move at the cap writes nothing and must
 * not. [added] -1 (custom only) = counter gone.
 */
internal data class IncrementResult(
    val added: Long,
    val wrotePending: Boolean
)

/**
 * Round 44 Area A F1: heal a corrupt sync baseline
 * on write. Legit baselines (-1 unknown, 0..100M)
 * pass through byte-identically. A negative other
 * than -1 is unknown, exactly as the pending
 * display already judged it, so it heals to -1.
 * Over-cap: the clamped display pending delta was
 * 0 (clamped count <= 100M <= clamped baseline),
 * so the healed baseline keeps that delta honest
 * after this write — newCount minus only the
 * positive move this write made — instead of
 * cementing a 100M baseline that would swallow
 * every future tap's delta on a small count.
 * [base]/[newCount] are clamped 0..100M by callers.
 */
internal fun healedSyncBaseline(
    baseline: Long,
    base: Long,
    newCount: Long
): Long = when {
    baseline == -1L -> -1L
    baseline < -1L -> -1L
    baseline <= 100_000_000L -> baseline
    else -> (newCount -
        (newCount - base).coerceAtLeast(0L))
        .coerceIn(0L, 100_000_000L)
}

/**
 * Round 44 Area A F1: heal a corrupt recorded
 * daily target on write (backup encode refuses
 * <0 or >10M). A recorded positive target clamps
 * to 10M; 0 (unrecorded) and corrupt negatives
 * stamp the target in force, itself clamped
 * 0..10M so a corrupt profile target cannot
 * re-poison the row. Legit targets unchanged.
 */
internal fun healedDailyTarget(
    existingTarget: Int?,
    targetInForce: Int
): Int {
    val existing = existingTarget ?: 0
    return if (existing > 0) {
        existing.coerceAtMost(10_000_000)
    } else {
        targetInForce.coerceIn(0, 10_000_000)
    }
}

// Round 45 Area A F3: backup encode refuses an
// updatedAtMillis that is neither 0 (unrecorded)
// nor in 2000-01-01..now+7d (BackupCodec
// isAllowedMillis) — the same bound the cloud
// merge applies. A stamp outside it is corrupt
// and a heal write must repair it even at zero
// count move, exactly like a corrupt baseline.
internal const val HEAL_MIN_MILLIS = 946_684_800_000L
internal const val HEAL_FUTURE_ALLOWANCE_MILLIS =
    7L * 24L * 60L * 60L * 1000L
// Round 59 Area A F6: plausible ceiling
// 2100-01-01 (the announcement/book bound).
// A wall clock at Long.MAX stretched every
// now+7d bound to Long.MAX, so poison stamps
// read plausible and healed stamps landed
// at Long.MAX. The bound now caps here; a
// legit now / ancient stamp is unchanged.
internal const val HEAL_MAX_MILLIS = 4_102_444_800_000L

internal fun healBoundMillis(nowMillis: Long): Long =
    minOf(
        saturatingAddLong(
            nowMillis, HEAL_FUTURE_ALLOWANCE_MILLIS
        ),
        HEAL_MAX_MILLIS
    )

internal fun stampNeedsHeal(
    stamp: Long,
    nowMillis: Long = System.currentTimeMillis()
): Boolean = stamp != 0L &&
    stamp !in HEAL_MIN_MILLIS..healBoundMillis(nowMillis)

/** The stamp a heal/write lands: a legit
 *  [nowMillis] passes through byte-identically;
 *  a corrupt caller stamp (negative, ancient,
 *  Long.MAX) heals to the wall clock instead of
 *  re-poisoning the row it just repaired. */
internal fun healedWriteStamp(
    nowMillis: Long,
    wallMillis: Long = System.currentTimeMillis()
): Long = if (nowMillis in HEAL_MIN_MILLIS..
        healBoundMillis(wallMillis)
) {
    nowMillis
} else {
    // Round 59 Area A F6: the wall fallback
    // caps at the ceiling too — a MAX wall
    // landed a Long.MAX heal stamp.
    wallMillis.coerceIn(HEAL_MIN_MILLIS, HEAL_MAX_MILLIS)
}

/** Bounded profile-stamp heal, mirroring
 *  DuroodRepository.boundedCloudMillis: unknown /
 *  ancient reads 0, far-future caps at now+7d —
 *  a field stamp must never be fabricated to
 *  "now", or it would win merges it never made. */
internal fun healedBoundedMillis(
    stamp: Long,
    nowMillis: Long = System.currentTimeMillis()
): Long {
    // Round 58 Area A F6: low-end twin of
    // boundedCloudMillis — a cap below the
    // plausible floor (now=0 / Long.MIN) reads
    // unknown (0), never a pre-2000/negative
    // "time".
    // Round 59 Area A F6: ceiling-capped
    // bound (see HEAL_MAX_MILLIS).
    val capMillis = healBoundMillis(nowMillis)
    return when {
        stamp < HEAL_MIN_MILLIS -> 0L
        capMillis < HEAL_MIN_MILLIS -> 0L
        else -> minOf(stamp, capMillis)
    }
}

/** Round 45 Area A F1/F3: a counter/profile name
 *  the cloud rules (size 1..80) or backup encode
 *  (non-blank span <= 80) refuse. Length judged
 *  first — a mega name is never blank-scanned.
 *  Round 55 Area A F2: an invisible-only name, or
 *  one carrying embedded invisibles (RLO spoof),
 *  also needs heal — the strip judge decides, so
 *  a legit Urdu ZWNJ name passes byte-identically. */
internal fun nameNeedsHeal(name: String): Boolean =
    name.length > 80 ||
        stripInvisibleNameChars(name) != name ||
        name.isBlank()

/** Heal a refused name bounded: only the first
 *  80 chars past the leading padding/invisibles
 *  are ever copied. A legit name (<= 80, speakable,
 *  no invisibles) passes through byte-identically,
 *  padding included. */
internal fun healedName(
    name: String,
    fallback: String
): String {
    if (!nameNeedsHeal(name)) return name
    // Round 56 Area A F4: strip the larger bounded
    // window first, then cap 80 — embedded
    // invisibles no longer eat the heal window and
    // truncate the real name behind them.
    return boundedCleanedNameOrNull(name) ?: fallback
}

internal fun healedCounterName(name: String): String =
    healedName(name, "Counter")

/** Rename-input cleaning, bounded like
 *  [healedName]: blank input keeps the existing
 *  name healed (a blank existing name used to
 *  survive every rename save and wedge sync /
 *  backup forever). Legit input trims and caps
 *  exactly as the old trim-then-truncate did. */
internal fun cleanCounterNameInput(
    input: String,
    existingName: String
): String {
    // Round 55 Area A F2: invisible-only input is
    // blank input (keeps the existing name healed);
    // embedded invisibles strip from a real rename.
    return boundedCleanedNameOrNull(input)
        ?: healedCounterName(existingName)
}

/** Round 44 Area A F1 + Round 45 F3: corrupt day
 *  fields a heal write must repair even at zero
 *  count move — every field backup encode or the
 *  cloud rules refuse. A 0 dailyTarget / 0 stamp
 *  is legit (unrecorded), not heal.
 *  Round 46 Area A F2: the IDENTITY is judged too.
 *  An invalid dateKey (not a date, ancient, or
 *  future past the +2d allowance) is refused by
 *  backup encode and the cloud rules alike, and
 *  no heal write can rename a primary key — the
 *  row is quarantined in place: push/export skip
 *  it with an honest warning and it stays on the
 *  phone (a future-dated day heals by itself when
 *  its date arrives). Judging it here keeps the
 *  exact-cap refusal and the zero-move heal write
 *  honest about the row instead of treating it as
 *  a legit at-cap row. */
internal fun dayRowNeedsHeal(
    existing: DailyCountEntity?,
    nowMillis: Long = System.currentTimeMillis()
): Boolean = existing != null && (
    !BackupCodec.isValidDateKey(existing.dateKey) ||
        existing.count !in 0L..100_000_000L ||
        existing.lastSyncedCount < -1L ||
        existing.lastSyncedCount > 100_000_000L ||
        existing.dailyTarget < 0 ||
        existing.dailyTarget > 10_000_000 ||
        stampNeedsHeal(existing.updatedAtMillis, nowMillis)
    )

/** Round 44 Area A F1 + Round 45 F3: custom twin
 *  of [dayRowNeedsHeal] (targetCount legit
 *  1..100M, name legit 1..80 non-blank).
 *  Round 46 Area A F2: an invalid counter id is
 *  judged exactly like an invalid dateKey (see
 *  [dayRowNeedsHeal]) — quarantined in place,
 *  skipped by push/export with a warning, never
 *  silently dropped; deleting the counter in the
 *  UI is the honest removal path. */
internal fun counterRowNeedsHeal(
    existing: CustomCounterEntity?,
    nowMillis: Long = System.currentTimeMillis()
): Boolean = existing != null && (
    !BackupCodec.isValidId(existing.id) ||
        existing.currentCount !in 0L..100_000_000L ||
        existing.lastSyncedCount < -1L ||
        existing.lastSyncedCount > 100_000_000L ||
        existing.targetCount !in 1L..100_000_000L ||
        nameNeedsHeal(existing.name) ||
        stampNeedsHeal(existing.updatedAtMillis, nowMillis)
    )

/**
 * Round 45 Area A F1: pre-push heal of a pending
 * day row, persisted by the caller before the
 * push snapshot is taken. Every field the cloud
 * rules refuse (count 0..100M, dailyTarget
 * 1..10M when present, clientUpdatedAt >= 0) and
 * backup encode refuses is clamped/healed with
 * the same judges the DAO tap writes use; a
 * legit row returns byte-identically. A corrupt
 * dailyTarget clamps to 10M, a negative one reads
 * unrecorded (0, omitted from the payload — the
 * target in force is never stamped onto a day
 * that did not record it). Pending/metadata
 * flags are preserved: the row was already
 * owed to the cloud.
 */
internal fun healedDayForPush(
    day: DailyCountEntity,
    nowMillis: Long = System.currentTimeMillis()
): DailyCountEntity {
    if (!dayRowNeedsHeal(day, nowMillis)) return day
    val healedCount = day.count.coerceIn(0L, 100_000_000L)
    return day.copy(
        count = healedCount,
        dailyTarget = when {
            day.dailyTarget > 10_000_000 -> 10_000_000
            day.dailyTarget < 0 -> 0
            else -> day.dailyTarget
        },
        updatedAtMillis = if (
            stampNeedsHeal(day.updatedAtMillis, nowMillis)
        ) {
            healedWriteStamp(nowMillis)
        } else {
            day.updatedAtMillis
        },
        lastSyncedCount = healedSyncBaseline(
            day.lastSyncedCount, healedCount, healedCount
        )
    )
}

/** Counter twin of [healedDayForPush]: name /
 *  target / current / stamp healed, legit rows
 *  byte-identical. A healed name/target is
 *  metadata the cloud must receive, so the
 *  metadata flag rises when either changed. */
internal fun healedCounterForPush(
    counter: CustomCounterEntity,
    nowMillis: Long = System.currentTimeMillis()
): CustomCounterEntity {
    if (!counterRowNeedsHeal(counter, nowMillis)) {
        return counter
    }
    val healedCurrent =
        counter.currentCount.coerceIn(0L, 100_000_000L)
    val healedName = healedCounterName(counter.name)
    val healedTarget =
        counter.targetCount.coerceIn(1L, 100_000_000L)
    return counter.copy(
        name = healedName,
        targetCount = healedTarget,
        currentCount = healedCurrent,
        updatedAtMillis = if (
            stampNeedsHeal(counter.updatedAtMillis, nowMillis)
        ) {
            healedWriteStamp(nowMillis)
        } else {
            counter.updatedAtMillis
        },
        lastSyncedCount = healedSyncBaseline(
            counter.lastSyncedCount,
            healedCurrent, healedCurrent
        ),
        metadataPendingSync = counter.metadataPendingSync ||
            healedName != counter.name ||
            healedTarget != counter.targetCount
    )
}

/**
 * Round 46 Area A F3: which row a counter push may
 * heal-and-push, judged on the FRESH row. The
 * pending snapshot was this account's row, but a
 * re-own (restore / account switch) landing before
 * the push made the fresh row ANOTHER account's —
 * returning it pushed that account's counter under
 * this uid and reconciled it as this account's.
 * A vanished row is likewise skipped (pushing the
 * snapshot would resurrect a hard-deleted counter).
 * Null = skip this counter entirely; the row stays
 * exactly as it is for its real owner / deletion.
 * Pure for tests.
 */
internal fun counterPushHealTarget(
    snapshot: CustomCounterEntity,
    fresh: CustomCounterEntity?
): CustomCounterEntity? =
    fresh?.takeIf { it.userId == snapshot.userId }

/**
 * Round 45 Area A F1: pre-push heal of the
 * profile row (reminder 99 / negative stamps
 * rejected the profile push and aborted sync
 * before days/counters ever ran). Values heal
 * exactly as the merge's sanitized local copy
 * already judged them, so merge decisions do
 * not change; pendingSync and lastSyncedAtMillis
 * are preserved untouched (the latter is the
 * deleted-elsewhere proof). Legit rows return
 * byte-identically.
 */
internal fun healedProfileForPush(
    profile: UserProfileEntity,
    nowMillis: Long = System.currentTimeMillis()
): UserProfileEntity = profile.copy(
    displayName = healedName(profile.displayName, "Friend"),
    dailyTarget = profile.dailyTarget.coerceIn(1, 10_000_000),
    reminder1Hour = profile.reminder1Hour.coerceIn(0, 23),
    reminder1Minute = profile.reminder1Minute.coerceIn(0, 59),
    reminder2Hour = profile.reminder2Hour.coerceIn(0, 23),
    reminder2Minute = profile.reminder2Minute.coerceIn(0, 59),
    startedAtMillis =
        healedBoundedMillis(profile.startedAtMillis, nowMillis),
    updatedAtMillis =
        healedBoundedMillis(profile.updatedAtMillis, nowMillis),
    displayNameUpdatedAtMillis = healedBoundedMillis(
        profile.displayNameUpdatedAtMillis, nowMillis
    ),
    dailyTargetUpdatedAtMillis = healedBoundedMillis(
        profile.dailyTargetUpdatedAtMillis, nowMillis
    ),
    remindersUpdatedAtMillis = healedBoundedMillis(
        profile.remindersUpdatedAtMillis, nowMillis
    ),
    themeUpdatedAtMillis = healedBoundedMillis(
        profile.themeUpdatedAtMillis, nowMillis
    )
)

@Dao
interface UserProfileDao {
    @Query("SELECT * FROM user_profiles WHERE userId = :userId LIMIT 1")
    fun observeProfile(userId: String): Flow<UserProfileEntity?>

    @Query("SELECT * FROM user_profiles WHERE userId = :userId LIMIT 1")
    suspend fun getProfile(userId: String): UserProfileEntity?

    @Query("SELECT userId FROM user_profiles ORDER BY updatedAtMillis DESC LIMIT 1")
    suspend fun getLatestUserId(): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProfile(profile: UserProfileEntity)

    // Round 5 Area A P2: profile field edits are single atomic
    // UPDATEs touching only their own fields. The old
    // read-copy-upsert in the repository lost a concurrent edit to
    // a DIFFERENT field (name vs plan vs reminders landing together
    // overwrote each other with the stale snapshot's values).
    @Query("UPDATE user_profiles SET dailyTarget = :dailyTarget, setupCompleted = 1, pendingSync = 1, updatedAtMillis = :nowMillis, dailyTargetUpdatedAtMillis = :nowMillis WHERE userId = :userId")
    suspend fun updatePlanFields(userId: String, dailyTarget: Int, nowMillis: Long): Int

    @Query("UPDATE user_profiles SET displayName = :displayName, pendingSync = 1, updatedAtMillis = :nowMillis, displayNameUpdatedAtMillis = :nowMillis WHERE userId = :userId")
    suspend fun updateDisplayNameField(userId: String, displayName: String, nowMillis: Long): Int

    @Query(
        "UPDATE user_profiles SET remindersEnabled = :enabled, " +
            "reminder1Hour = :r1Hour, reminder1Minute = :r1Minute, " +
            "reminder2Hour = :r2Hour, reminder2Minute = :r2Minute, " +
            "pendingSync = 1, updatedAtMillis = :nowMillis, remindersUpdatedAtMillis = :nowMillis WHERE userId = :userId"
    )
    suspend fun updateReminderFields(
        userId: String, enabled: Boolean,
        r1Hour: Int, r1Minute: Int, r2Hour: Int, r2Minute: Int,
        nowMillis: Long
    ): Int

    // Atomic startedAt pull-earlier: only moves when the stored
    // value is absent or later, never overwrites other fields.
    @Query(
        "UPDATE user_profiles SET startedAtMillis = :startedAtMillis " +
            "WHERE userId = :userId AND (startedAtMillis <= 0 OR startedAtMillis > :startedAtMillis)"
    )
    suspend fun updateStartedAtIfEarlier(userId: String, startedAtMillis: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProfileIfAbsent(profile: UserProfileEntity): Long

    @Query("UPDATE user_profiles SET lastSyncedAtMillis = :syncedAt, pendingSync = 0 WHERE userId = :userId")
    suspend fun markProfileSynced(userId: String, syncedAt: Long)

    // Fix 120 (Round 7 S-P2-4): advance the sync timestamp WITHOUT
    // clearing pendingSync — for a profile that changed mid-sync, the
    // timestamp must still advance (the Fix 112 guards depend on it)
    // while the new values stay pending for the next sync.
    @Query("UPDATE user_profiles SET lastSyncedAtMillis = :syncedAt WHERE userId = :userId")
    suspend fun stampLastSyncedAt(userId: String, syncedAt: Long)

    @Query("DELETE FROM user_profiles WHERE userId = :userId")
    suspend fun deleteProfile(userId: String)

    // Round 3 Area A P2-2 + Round 4 Area A P2: compare-and-upsert
    // for the cloud profile pull — a Settings edit landing between
    // the merge read and the pull upsert must not be overwritten by
    // stale cloud values. The comparison is the FULL row: comparing
    // only updatedAtMillis+pendingSync missed an edit that landed in
    // the same millisecond (or one that restored the same timestamp),
    // and the pull then silently reverted it.
    @Transaction
    suspend fun upsertProfileIfUnchanged(
        expected: UserProfileEntity?,
        entity: UserProfileEntity
    ): Boolean {
        val current = getProfile(entity.userId)
        if (current != expected) return false
        upsertProfile(entity)
        return true
    }

    // Round 4 Area A P1: compare-and-mark-synced — pendingSync is
    // cleared only if the row is still exactly the row that was
    // pushed (full-field compare, one transaction). An edit landing
    // between the end-of-sync read and an unconditional mark was
    // cleared unpushed and reverted by the next pull.
    @Transaction
    suspend fun markProfileSyncedIfUnchanged(
        expected: UserProfileEntity,
        syncedAt: Long
    ): Boolean {
        if (getProfile(expected.userId) != expected) return false
        markProfileSynced(expected.userId, syncedAt)
        return true
    }
}

@Dao
interface DailyCountDao {
    @Query("SELECT * FROM daily_counts WHERE userId = :userId ORDER BY dateKey DESC")
    fun observeAllDays(userId: String): Flow<List<DailyCountEntity>>

    @Query("SELECT * FROM daily_counts WHERE userId = :userId ORDER BY dateKey DESC LIMIT :limit")
    fun observeRecentDays(userId: String, limit: Int): Flow<List<DailyCountEntity>>

    // Round 43 Area A F3: per-row clamp in SQL,
    // mirroring boundedDisplayCount. The raw SUM let
    // one corrupt Long.MAX day poison the all-time
    // total (every badge earned) and two near-MAX
    // days overflowed SQLite SUM (VM fell back to 0,
    // the widget path crashed). Legit rows
    // (0..100M) sum byte-identically.
    @Query("SELECT COALESCE(SUM(MIN(MAX(count, 0), 100000000)), 0) FROM daily_counts WHERE userId = :userId")
    fun observeTotalCount(userId: String): Flow<Long>

    @Query("SELECT COALESCE(SUM(MIN(MAX(count, 0), 100000000)), 0) FROM daily_counts WHERE userId = :userId")
    suspend fun getTotalCountOnce(userId: String): Long

    @Query("SELECT COALESCE(MAX(MIN(MAX(count, 0), 100000000)), 0) FROM daily_counts WHERE userId = :userId AND dateKey = :dateKey")
    fun observeDayCount(userId: String, dateKey: String): Flow<Long>

    @Query(
        "SELECT (" +
            "EXISTS(SELECT 1 FROM daily_counts WHERE userId = :userId AND pendingSync = 1) OR " +
            "EXISTS(SELECT 1 FROM user_profiles WHERE userId = :userId AND pendingSync = 1) OR " +
            "EXISTS(SELECT 1 FROM custom_counters WHERE userId = :userId AND pendingSync = 1)" +
        ")"
    )
    fun observeHasPendingSync(userId: String): Flow<Boolean>

    @Query("SELECT COUNT(*) FROM daily_counts WHERE userId = :userId AND pendingSync = 1")
    fun observePendingDaysCount(userId: String): Flow<Int>

    // Round 1 Area A: the pending badge must show the UNSYNCED DELTA,
    // not the whole day count — a day synced to 2,600 with 5 new taps
    // read "2,605 Durood pending". Baseline -1 (never synced / unknown)
    // keeps the whole count, which is genuinely all unsynced. A manual
    // reduction below the baseline contributes 0 (the pending-days
    // count still surfaces it).
    // Round 43 Area A F3: same per-row clamp — a
    // corrupt count/baseline pair overflowed this
    // SUM (or the subtraction) exactly like the
    // all-time total. Baseline -1 (never synced)
    // still contributes the whole clamped count.
    @Query(
        "SELECT COALESCE(SUM(CASE WHEN lastSyncedCount >= 0 " +
            "THEN MAX(MIN(MAX(count, 0), 100000000) - " +
            "MIN(MAX(lastSyncedCount, 0), 100000000), 0) " +
            "ELSE MIN(MAX(count, 0), 100000000) END), 0) " +
            "FROM daily_counts WHERE userId = :userId AND pendingSync = 1"
    )
    fun observePendingDuroodTotal(userId: String): Flow<Long>

    @Query("SELECT * FROM daily_counts WHERE userId = :userId AND dateKey = :dateKey LIMIT 1")
    suspend fun getDay(userId: String, dateKey: String): DailyCountEntity?

    @Query("SELECT * FROM daily_counts WHERE userId = :userId ORDER BY dateKey DESC")
    suspend fun getAllDays(userId: String): List<DailyCountEntity>

    // Round 14 Area A P3-9: existence checks must not load the
    // whole history just to test isNotEmpty().
    @Query("SELECT EXISTS(SELECT 1 FROM daily_counts WHERE userId = :userId)")
    suspend fun hasAnyDay(userId: String): Boolean

    // Round 55 Area A F1: earliest VALID dateKey.
    // Plain MIN let one corrupt key that sorts
    // first (ancient / not-a-date / mega / NUL-
    // carrying) shadow every real day — the caller
    // parsed only that one key, got null, and the
    // preserved startedAt lost the real earliest
    // day. The WHERE is the exact BackupCodec
    // .isValidDateKey shape (length / GLOB / range /
    // month-day existence incl. leap years, NUL
    // excluded because SQLite length/GLOB stop at
    // it); the caller still re-judges the result.
    @Query(
        "SELECT MIN(dateKey) FROM daily_counts " +
            "WHERE userId = :userId AND " +
            "instr(dateKey, char(0)) = 0 AND " +
            "length(dateKey) = 10 AND " +
            "dateKey GLOB " +
            "'[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' AND " +
            "dateKey >= '2000-01-01' AND " +
            "dateKey <= :maxValidDateKey AND " +
            "substr(dateKey, 6, 2) BETWEEN '01' AND '12' AND " +
            "substr(dateKey, 9, 2) BETWEEN '01' AND '31' AND " +
            "NOT (substr(dateKey, 6, 2) IN ('04', '06', '09', '11') " +
            "AND substr(dateKey, 9, 2) > '30') AND " +
            "NOT (substr(dateKey, 6, 2) = '02' AND " +
            "substr(dateKey, 9, 2) > '29') AND " +
            "NOT (substr(dateKey, 6, 2) = '02' AND " +
            "substr(dateKey, 9, 2) = '29' AND (" +
            "CAST(substr(dateKey, 1, 4) AS INTEGER) % 4 != 0 OR " +
            "(CAST(substr(dateKey, 1, 4) AS INTEGER) % 100 = 0 " +
            "AND CAST(substr(dateKey, 1, 4) AS INTEGER) " +
            "% 400 != 0)))"
    )
    suspend fun getEarliestDateKey(
        userId: String,
        maxValidDateKey: String
    ): String?

    // S-P3-2: audience resolution only needs three aggregates, not the whole
    // history — the old getAllDays() load grew with every counted day.
    // Round 15 Area C (P3-6): past/today only — a future-dated
    // count (clock moved back, restored backup) stamped
    // lastActive in the future and the inactive-days audience
    // could never match. Same rule in MainViewModel's resolver.
    @Query("SELECT MAX(dateKey) FROM daily_counts WHERE userId = :userId AND count > 0 AND dateKey <= :todayKey")
    suspend fun getLatestActiveDateKey(userId: String, todayKey: String): String?

    @Query("SELECT MAX(dateKey) FROM daily_counts WHERE userId = :userId AND count > 0 AND dateKey < :todayKey")
    suspend fun getLatestPastActiveDateKey(userId: String, todayKey: String): String?

    @Query("SELECT MAX(updatedAtMillis) FROM daily_counts WHERE userId = :userId AND count > 0 AND dateKey < :todayKey")
    suspend fun getMaxPastActiveUpdatedAtMillis(userId: String, todayKey: String): Long?

    @Query("SELECT * FROM daily_counts WHERE userId = :userId AND pendingSync = 1 ORDER BY dateKey ASC")
    suspend fun getPendingDays(userId: String): List<DailyCountEntity>

    // Round 47 Area A F2: invalid-identity day
    // candidates for the sync warning, pending or
    // not — a non-pending quarantined row used to
    // sync silently. Bounded: the SQL pre-filter is
    // a superset of BackupCodec.isValidDateKey
    // failures (length / shape / 2000-01-01..max
    // range / month-day existence incl. leap
    // years), only candidates return, each identity
    // is substr-bounded (11 chars still judges
    // invalid), and the caller re-judges every
    // candidate with the exact Kotlin judge.
    // Round 48 Area A F1: SQLite length() / GLOB /
    // comparisons stop at an embedded NUL, so
    // '2026-01-01' + NUL + junk looked like a valid
    // 10-char date to every clause below and never
    // candidated, while the Kotlin judge rejects
    // it — sync succeeded with no warning.
    // instr(dateKey, char(0)) does see past the
    // prefix, so a NUL row always candidates; and
    // because substr() also truncates at the NUL
    // (returning the valid-looking prefix, which
    // the re-judge would pass), the SELECT appends
    // an invalid '!' marker for NUL rows so the
    // exact re-judge still counts them. The marker
    // form stays within the 11-char bound.
    @Query(
        "SELECT CASE WHEN instr(dateKey, char(0)) > 0 " +
            "THEN substr(dateKey, 1, 10) || '!' " +
            "ELSE substr(dateKey, 1, 11) END " +
            "FROM daily_counts " +
            "WHERE userId = :userId AND (" +
            "instr(dateKey, char(0)) > 0 OR " +
            "length(dateKey) != 10 OR " +
            "dateKey NOT GLOB " +
            "'[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR " +
            "dateKey < '2000-01-01' OR " +
            "dateKey > :maxValidDateKey OR " +
            "substr(dateKey, 6, 2) NOT BETWEEN '01' AND '12' OR " +
            "substr(dateKey, 9, 2) NOT BETWEEN '01' AND '31' OR " +
            "(substr(dateKey, 6, 2) IN ('04', '06', '09', '11') " +
            "AND substr(dateKey, 9, 2) > '30') OR " +
            "(substr(dateKey, 6, 2) = '02' AND " +
            "substr(dateKey, 9, 2) > '29') OR " +
            "(substr(dateKey, 6, 2) = '02' AND " +
            "substr(dateKey, 9, 2) = '29' AND (" +
            "CAST(substr(dateKey, 1, 4) AS INTEGER) % 4 != 0 OR " +
            "(CAST(substr(dateKey, 1, 4) AS INTEGER) % 100 = 0 " +
            "AND CAST(substr(dateKey, 1, 4) AS INTEGER) " +
            "% 400 != 0)))) LIMIT :limit"
    )
    suspend fun getInvalidDayKeyCandidates(
        userId: String,
        maxValidDateKey: String,
        limit: Int
    ): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDay(entity: DailyCountEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDays(entities: List<DailyCountEntity>)

    /**
     * Returns how much was ACTUALLY added (0 at the 100M
     * cap, less than [delta] when the cap eats part of
     * it). Round 28 Area A F10: a zero-move increment
     * writes NOTHING — it used to upsert anyway, setting
     * pendingSync and bumping updatedAtMillis for a tap
     * that counted nothing, which then recorded an
     * unsynced tap and triggered a sync.
     */
    @Transaction
    suspend fun incrementDay(userId: String, dateKey: String, delta: Long, nowMillis: Long, target: Int = 0): Long =
        incrementDayResult(userId, dateKey, delta, nowMillis, target).added

    /** Round 44 Area A F3: [incrementDay] plus
     *  whether a pending row was written, so a
     *  zero-added heal still enqueues sync. */
    @Transaction
    suspend fun incrementDayResult(userId: String, dateKey: String, delta: Long, nowMillis: Long, target: Int = 0): IncrementResult {
        if (delta <= 0L) return IncrementResult(0L, false)
        val existing = getDay(userId, dateKey)
        // Round 43 Area A F2: heal a corrupt
        // out-of-range row to its clamped (displayed)
        // base BEFORE the delta. The old raw-base math
        // turned -5 + 1 into 0 with added=5 (display
        // 0 -> 0 while session/flash/sync consumed 5),
        // and a Long.MAX row stayed unexportable
        // forever. This supersedes the Round 2
        // "tap never lowers over-cap" rule: display
        // already judged the row as 100M, so healing
        // to 100M changes nothing the user sees, and
        // added is the actual display delta.
        val base = (existing?.count ?: 0L)
            .coerceIn(0L, 100_000_000L)
        val newCount = if (delta >= 100_000_000L - base) {
            100_000_000L
        } else {
            base + delta
        }
        val added = newCount - base
        // Zero-move at the legit cap writes nothing
        // (Round 28 F10); a corrupt row still writes
        // its heal even though added=0 — Round 44
        // Area A F1: corrupt baseline/target too,
        // not only an over-cap count (a legit-cap
        // row with a Long.MAX baseline stayed
        // unexportable forever).
        if (added <= 0L && !dayRowNeedsHeal(existing)) {
            return IncrementResult(0L, false)
        }
        // R4-C9: stamp the day with the target in force when it is first created;
        // later increments keep the recorded target (never overwrite it with
        // today's target, or History would re-judge old days).
        // Round 44 Area A F1: a corrupt recorded
        // target heals clamped (see healedDailyTarget).
        val resolvedTarget =
            healedDailyTarget(existing?.dailyTarget, target)
        upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = dateKey,
                count = newCount,
                pendingSync = true,
                isManualEdit = existing?.isManualEdit ?: false,
                updatedAtMillis = healedWriteStamp(nowMillis),
                dailyTarget = resolvedTarget,
                // Fix 144 (Round 9 L3-P1-1): a tap must never reset the
                // delta-sync baseline — a reset would make the next sync
                // treat the whole local count as new taps.
                // Round 44 Area A F1: a corrupt baseline
                // heals (see healedSyncBaseline); legit
                // baselines pass through unchanged.
                lastSyncedCount = healedSyncBaseline(
                    existing?.lastSyncedCount ?: -1L,
                    base, newCount
                ),
                // Round 6 Area A P2: a newly stamped target is
                // metadata-pending; a plain tap is not.
                metadataPendingSync = (existing?.metadataPendingSync ?: false) ||
                    resolvedTarget != (existing?.dailyTarget ?: 0)
            )
        )
        return IncrementResult(added, true)
    }

    @Transaction
    suspend fun adjustDay(userId: String, dateKey: String, delta: Long, nowMillis: Long, target: Int = 0) {
        val existing = getDay(userId, dateKey)
        // Round 43 Area A F2: heal to the clamped
        // base before the delta (see incrementDay) —
        // an edit delta computed from the clamped
        // dialog-open count lands exactly on the
        // typed value. A zero delta on a legit row
        // writes nothing; on a corrupt row it writes
        // the heal alone.
        val base = (existing?.count ?: 0L)
            .coerceIn(0L, 100_000_000L)
        // Round 44 Area A F1: zero delta also heals
        // a corrupt baseline/target, not only count.
        if (delta == 0L && !dayRowNeedsHeal(existing)) {
            return
        }
        // Round 3 Area A P3: logging/editing an absent date to 0 (or
        // below) must not create a zero row that then syncs/shows in
        // History. Only a positive result creates the row.
        if (existing == null && delta < 0L) return
        val newCount = when {
            delta > 0L ->
                if (delta >= 100_000_000L - base) {
                    100_000_000L
                } else {
                    base + delta
                }
            delta < 0L ->
                if (delta <= -base) 0L else base + delta
            else -> base
        }
        // Round 44 Area A F1: heal corrupt
        // target/baseline on this write too.
        val resolvedTarget =
            healedDailyTarget(existing?.dailyTarget, target)
        upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = dateKey,
                count = newCount,
                pendingSync = true,
                isManualEdit = true,
                updatedAtMillis = healedWriteStamp(nowMillis),
                // Round 4 Area A P3: logging a past date stamps the
                // target in force now (like incrementDay) when the row
                // has none recorded — a 0 target made History judge
                // that day by whatever target is set later.
                dailyTarget = resolvedTarget,
                // Fix 144 (Round 9 L3-P1-1): preserve the baseline — the
                // manual push path re-baselines it to the pushed count.
                lastSyncedCount = healedSyncBaseline(
                    existing?.lastSyncedCount ?: -1L,
                    base, newCount
                ),
                metadataPendingSync = (existing?.metadataPendingSync ?: false) ||
                    resolvedTarget != (existing?.dailyTarget ?: 0)
            )
        )
    }

    @Transaction
    suspend fun setDayCount(userId: String, dateKey: String, count: Long, nowMillis: Long, target: Int = 0) {
        val existing = getDay(userId, dateKey)
        // Round 3 Area A P3: setting an absent date to 0 creates no row.
        if (existing == null && count <= 0L) return
        // Round 44 Area A F1: heal corrupt
        // target/baseline on this write too.
        val base = (existing?.count ?: 0L)
            .coerceIn(0L, 100_000_000L)
        val newCount = count.coerceIn(0L, 100_000_000L)
        val resolvedTarget =
            healedDailyTarget(existing?.dailyTarget, target)
        upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = dateKey,
                count = newCount,
                pendingSync = true,
                isManualEdit = true,
                updatedAtMillis = healedWriteStamp(nowMillis),
                // Round 4 Area A P3: same past-date target stamp as adjustDay.
                dailyTarget = resolvedTarget,
                // Fix 144 (Round 9 L3-P1-1): preserve the baseline — the
                // manual push path re-baselines it to the pushed count.
                lastSyncedCount = healedSyncBaseline(
                    existing?.lastSyncedCount ?: -1L,
                    base, newCount
                ),
                metadataPendingSync = (existing?.metadataPendingSync ?: false) ||
                    resolvedTarget != (existing?.dailyTarget ?: 0)
            )
        )
    }

    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0 WHERE userId = :userId AND dateKey = :dateKey")
    suspend fun markDaySynced(userId: String, dateKey: String)

    // Fix 144 (Round 9 L3-P1-1): mark synced AND record the cloud count
    // the row is synced to — the delta-sync baseline. A manual push sets
    // the cloud absolutely, so the baseline is the pushed count.
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey")
    suspend fun markDaySyncedWithBaseline(userId: String, dateKey: String, baseline: Long)

    // Fix 144 (Round 9 L3-P1-1): advance the baseline WITHOUT clearing
    // pendingSync — after a push that still leaves the local count above
    // the cloud (taps landed mid-push), the next push must send only the
    // remainder, not the already-pushed part again.
    @Query("UPDATE daily_counts SET lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey")
    suspend fun updateLastSyncedCount(userId: String, dateKey: String, baseline: Long)

    // Round 1 Area A: atomic post-push rebase — count becomes the
    // pushed cloud value plus only taps after the push snapshot, in
    // one UPDATE so a tap landing during reconciliation is counted
    // (its increment either lands before, and is in count, or after,
    // and adds on top) instead of being overwritten by an upsert of a
    // stale read. Manual rows are excluded: their absolute push owns
    // the count.
    // Round 4 Area A P2: pendingSync also stays set when METADATA
    // changed mid-push (dailyTarget edit bumps updatedAtMillis and/or
    // changes dailyTarget) — the old count-only CASE cleared pending
    // and the new target never uploaded. Sentinels (-1) keep the old
    // count-only behaviour for callers without a snapshot.
    @Query(
        "UPDATE daily_counts SET " +
            "count = MIN(100000000, :finalCount + MAX(count - :snapshotCount, 0)), " +
            "pendingSync = CASE WHEN count > :snapshotCount " +
            "OR (:snapshotUpdatedAtMillis >= 0 AND updatedAtMillis != :snapshotUpdatedAtMillis) " +
            "OR (:snapshotDailyTarget >= 0 AND dailyTarget != :snapshotDailyTarget) " +
            "THEN 1 ELSE 0 END, " +
            // Round 6 Area A P2: metadata flag clears only when
            // the target is still the pushed snapshot's; a target
            // stamped mid-push stays metadata-pending.
            "metadataPendingSync = CASE WHEN :snapshotDailyTarget < 0 " +
            "THEN metadataPendingSync " +
            "WHEN dailyTarget != :snapshotDailyTarget THEN 1 ELSE 0 END, " +
            "isManualEdit = 0, lastSyncedCount = :finalCount " +
            "WHERE userId = :userId AND dateKey = :dateKey AND isManualEdit = 0"
    )
    // Round 19 Area A P3-3: rows updated, so reconcile
    // knows whether the rebase actually landed (a manual
    // edit landing after the reconcile read makes the
    // isManualEdit = 0 guard no-op it).
    suspend fun rebaseDayAfterPush(
        userId: String, dateKey: String, snapshotCount: Long, finalCount: Long,
        snapshotUpdatedAtMillis: Long = -1L, snapshotDailyTarget: Int = -1
    ): Int

    // Fix 135 (Round 9 B1): atomic compare-and-clear — the clear only
    // lands if the row still holds exactly the count + timestamp just
    // read. A History edit (or tap) landing between the read and the
    // clear leaves the row pending instead of being marked synced
    // without ever being uploaded. Returns rows updated (0 = changed).
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0 WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun markDaySyncedIfUnchanged(userId: String, dateKey: String, count: Long, updatedAtMillis: Long): Int

    // Fix 144 (Round 9 L3-P1-1): compare-and-clear that also records the
    // baseline — same guard as markDaySyncedIfUnchanged, plus the cloud
    // count the row is synced to.
    // Round 5 Area A P2: the dailyTarget guard (sentinel -1 = no
    // check, legacy callers) — a same-millisecond target edit kept
    // count+updatedAt identical and was cleared unpushed.
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0 AND (:dailyTarget < 0 OR dailyTarget = :dailyTarget)")
    suspend fun markDaySyncedIfUnchangedWithBaseline(userId: String, dateKey: String, count: Long, updatedAtMillis: Long, baseline: Long, dailyTarget: Int = -1): Int

    // Round 2 Area A P3-10: compare-and-clear for the post-push
    // reconciliation — same atomic guard as
    // markDaySyncedIfUnchangedWithBaseline but WITHOUT the
    // isManualEdit = 0 condition: a manual row just absolute-pushed
    // must clear only if it is still exactly the pushed row, and an
    // edit landing between the reconcile read and the clear must
    // stay pending (the old unconditional mark cleared it unpushed).
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND (:dailyTarget < 0 OR dailyTarget = :dailyTarget)")
    suspend fun markDaySyncedIfUnchangedAnyManual(userId: String, dateKey: String, count: Long, updatedAtMillis: Long, baseline: Long, dailyTarget: Int = -1): Int

    // Round 2 Area A P3-10: atomic adopt-cloud-count for reconcile —
    // the upsert-from-read could overwrite an edit landing between
    // the read and the write.
    @Query("UPDATE daily_counts SET count = :finalCount, pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :finalCount, updatedAtMillis = MAX(updatedAtMillis, :nowMillis) WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0 AND (:dailyTarget < 0 OR dailyTarget = :dailyTarget)")
    suspend fun adoptCloudDayCountIfUnchanged(userId: String, dateKey: String, count: Long, updatedAtMillis: Long, finalCount: Long, nowMillis: Long, dailyTarget: Int = -1): Int

    @Query("UPDATE daily_counts SET pendingSync = 1 WHERE userId = :userId")
    suspend fun markAllDaysPendingSync(userId: String)

    // Round 3 Area A P2-1: after a failed Auth delete the cloud docs
    // may already be wiped — rows must re-push as never-pushed
    // (baseline -1), or the deleted-elsewhere purge drops counters
    // whose cloud doc the delete itself removed.
    @Query("UPDATE daily_counts SET pendingSync = 1, metadataPendingSync = 1, lastSyncedCount = -1 WHERE userId = :userId")
    suspend fun markAllDaysForRepush(userId: String)

    // Round 3 Area A P2-2: compare-and-upsert for the cloud merge —
    // the merge resolved from a fresh read, but a tap/edit landing
    // between that read and a plain upsert was overwritten by the
    // resolved value. The write lands only if the row is still
    // exactly the snapshot the resolution was based on (or still
    // absent, when expectedCount is null).
    // Round 4 Area A P2: full-row compare (was count+updatedAt only —
    // a same-millisecond target/manual/baseline change slipped past).
    @Transaction
    suspend fun upsertDayIfUnchanged(
        expected: DailyCountEntity?,
        entity: DailyCountEntity
    ): Boolean {
        if (getDay(entity.userId, entity.dateKey) != expected) return false
        upsertDay(entity)
        return true
    }

    @Query("DELETE FROM daily_counts WHERE userId = :userId")
    suspend fun deleteAllForUser(userId: String)
}

@Dao
interface CustomCounterDao {
    @Query("SELECT * FROM custom_counters WHERE userId = :userId AND isDeleted = 0 ORDER BY createdAtMillis DESC")
    fun observeActiveCounters(userId: String): Flow<List<CustomCounterEntity>>

    @Query("SELECT * FROM custom_counters WHERE id = :id AND isDeleted = 0 LIMIT 1")
    fun observeCounter(id: String): Flow<CustomCounterEntity?>

    @Query("SELECT * FROM custom_counters WHERE id = :id LIMIT 1")
    suspend fun getCounter(id: String): CustomCounterEntity?

    @Query("SELECT * FROM custom_counters WHERE userId = :userId")
    suspend fun getAllCountersIncludingDeleted(userId: String): List<CustomCounterEntity>

    @Query("SELECT * FROM custom_counters WHERE userId = :userId AND isDeleted = 0")
    suspend fun getActiveCounters(userId: String): List<CustomCounterEntity>

    // Round 13 Area A P3-11: cap checks count rows in SQL —
    // loading every active counter (up to 1,000) just to
    // compare its size against the cap ran on every cloud
    // pull insert.
    @Query("SELECT COUNT(*) FROM custom_counters WHERE userId = :userId AND isDeleted = 0")
    suspend fun countActiveCounters(userId: String): Int

    // Round 14 Area A P3-9: see hasAnyDay.
    @Query(
        "SELECT EXISTS(SELECT 1 FROM custom_counters " +
            "WHERE userId = :userId AND isDeleted = 0)"
    )
    suspend fun hasAnyActiveCounter(userId: String): Boolean

    @Query("SELECT * FROM custom_counters WHERE userId = :userId AND pendingSync = 1")
    suspend fun getPendingCounters(userId: String): List<CustomCounterEntity>

    // Round 47 Area A F2: counter twin of
    // DailyCountDao.getInvalidDayKeyCandidates —
    // ACTIVE invalid-id candidates, pending or not
    // (a deleted invalid row keeps its delete path
    // and earns no warning, matching export). The
    // SQL pre-filter is a superset of
    // BackupCodec.isValidId failures (length
    // 1..128, [a-zA-Z0-9_-] only); identities are
    // substr-bounded (129 chars still judges
    // invalid) and the caller re-judges exactly.
    // Round 48 Area A F1: day twin — length() and
    // GLOB stop at an embedded NUL, so
    // 'valid' + NUL + 'evil' measured 5 clean
    // chars and never candidated while the Kotlin
    // judge rejects it. instr(id, char(0)) sees
    // the NUL, and the SELECT appends an invalid
    // '!' marker (substr truncates at the NUL, so
    // the bare prefix would re-judge valid) within
    // the 129-char bound.
    @Query(
        "SELECT CASE WHEN instr(id, char(0)) > 0 " +
            "THEN substr(id, 1, 128) || '!' " +
            "ELSE substr(id, 1, 129) END " +
            "FROM custom_counters " +
            "WHERE userId = :userId AND isDeleted = 0 AND (" +
            "instr(id, char(0)) > 0 OR " +
            "length(id) NOT BETWEEN 1 AND 128 OR " +
            "id GLOB '*[^a-zA-Z0-9_-]*') LIMIT :limit"
    )
    suspend fun getInvalidCounterIdCandidates(
        userId: String,
        limit: Int
    ): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCounter(entity: CustomCounterEntity)

    /**
     * Returns how much was ACTUALLY added — see
     * [DailyCountDao.incrementDay] (Round 28 Area A
     * F10): zero-move at the cap writes nothing, so no
     * phantom pendingSync / updatedAtMillis bump.
     * -1 = no such counter (missing/deleted/not the
     * owner's), distinct from the cap's 0 so callers do
     * not report "maximum reached" for a gone counter.
     */
    @Transaction
    suspend fun incrementCounter(userId: String, counterId: String, delta: Long, nowMillis: Long): Long =
        incrementCounterResult(userId, counterId, delta, nowMillis).added

    /** Round 44 Area A F3: day twin — see
     *  [DailyCountDao.incrementDayResult]. */
    @Transaction
    suspend fun incrementCounterResult(userId: String, counterId: String, delta: Long, nowMillis: Long): IncrementResult {
        if (delta <= 0L) return IncrementResult(0L, false)
        val existing = getCounter(counterId)
            ?: return IncrementResult(-1L, false)
        if (existing.userId != userId || existing.isDeleted) {
            return IncrementResult(-1L, false)
        }
        // Round 43 Area A F2: clamped-base heal,
        // day twin (see incrementDay). added is the
        // actual display delta; a corrupt over-cap
        // row writes its heal even at added=0, a
        // legit at-cap row writes nothing.
        val base = existing.currentCount
            .coerceIn(0L, 100_000_000L)
        val newCount = if (delta >= 100_000_000L - base) {
            100_000_000L
        } else {
            base + delta
        }
        val added = newCount - base
        // Round 44 Area A F1: zero-move heal covers
        // corrupt baseline/targetCount too.
        if (added <= 0L && !counterRowNeedsHeal(existing)) {
            return IncrementResult(0L, false)
        }
        val healedTarget =
            existing.targetCount.coerceIn(1L, 100_000_000L)
        // Round 45 Area A F3: heal a blank/mega
        // name on this write too (see
        // healedCounterName); legit names unchanged.
        val healedName = healedCounterName(existing.name)
        upsertCounter(
            existing.copy(
                name = healedName,
                currentCount = newCount,
                targetCount = healedTarget,
                lastSyncedCount = healedSyncBaseline(
                    existing.lastSyncedCount, base, newCount
                ),
                metadataPendingSync =
                    existing.metadataPendingSync ||
                        healedName != existing.name ||
                        healedTarget != existing.targetCount,
                pendingSync = true,
                updatedAtMillis = healedWriteStamp(nowMillis)
            )
        )
        return IncrementResult(added, true)
    }

    // Fix R2-U-P3-2 (Round 2): atomic signed adjust — the repository used
    // to read the counter and upsert in two separate steps, so a tap
    // landing between the read and the write was lost. Same shape as
    // incrementCounter, but negative deltas are allowed (edit dialog).
    @Transaction
    suspend fun adjustCounter(userId: String, counterId: String, delta: Long, nowMillis: Long) {
        val existing = getCounter(counterId) ?: return
        if (existing.userId != userId || existing.isDeleted) return
        // Round 43 Area A F2: clamped-base heal,
        // day twin (see adjustDay). The edit delta
        // (typed - clamped dialog-open) now lands
        // exactly on the typed value even from a
        // corrupt raw row; a zero delta heals a
        // corrupt row and writes nothing on a legit
        // one.
        val base = existing.currentCount
            .coerceIn(0L, 100_000_000L)
        // Round 44 Area A F1: zero delta also heals
        // a corrupt baseline/targetCount.
        if (delta == 0L && !counterRowNeedsHeal(existing)) {
            return
        }
        val newCount = when {
            delta > 0L ->
                if (delta >= 100_000_000L - base) {
                    100_000_000L
                } else {
                    base + delta
                }
            delta < 0L ->
                if (delta <= -base) 0L else base + delta
            else -> base
        }
        val healedTarget =
            existing.targetCount.coerceIn(1L, 100_000_000L)
        // Round 45 Area A F3: heal a blank/mega
        // name on this write too (see
        // healedCounterName); legit names unchanged.
        val healedName = healedCounterName(existing.name)
        upsertCounter(
            existing.copy(
                name = healedName,
                currentCount = newCount,
                targetCount = healedTarget,
                lastSyncedCount = healedSyncBaseline(
                    existing.lastSyncedCount, base, newCount
                ),
                metadataPendingSync =
                    existing.metadataPendingSync ||
                        healedName != existing.name ||
                        healedTarget != existing.targetCount,
                pendingSync = true,
                // Fix 115 (Round 6 S6-P3-5): an edit-dialog reduction is a
                // manual edit, exactly like adjustDay — otherwise a sync
                // landing between this write and the metadata save reverts
                // the reduction to the cloud count via maxOf.
                isManualEdit = true,
                updatedAtMillis = healedWriteStamp(nowMillis)
            )
        )
    }

    // Fix R2-U-P3-2: same atomicity for the metadata saves — a tap landing
    // between their read and upsert overwrote the tapped value with the
    // stale base. The read now happens inside the transaction, and the
    // live count is preserved (meta) or set absolutely (details).
    @Transaction
    suspend fun updateCounterMeta(userId: String, counterId: String, name: String, targetCount: Long, nowMillis: Long) {
        val existing = getCounter(counterId) ?: return
        if (existing.userId != userId || existing.isDeleted) return
        // Round 45 Area A F3: bounded clean; blank
        // input keeps the existing name HEALED.
        val cleanName =
            cleanCounterNameInput(name, existing.name)
        // Round 44 Area A F1: this write preserves
        // the count, so heal a corrupt count/baseline
        // to the displayed value instead of carrying
        // them past another write unexportable.
        val healedCurrent = existing.currentCount
            .coerceIn(0L, 100_000_000L)
        upsertCounter(
            existing.copy(
                name = cleanName,
                targetCount = targetCount.coerceIn(1L, 100_000_000L),
                currentCount = healedCurrent,
                lastSyncedCount = healedSyncBaseline(
                    existing.lastSyncedCount,
                    healedCurrent, healedCurrent
                ),
                pendingSync = true,
                // Round 2 Area A P1-1: a rename/target-only edit is NOT
                // a manual count edit — marking it manual made the next
                // sync absolute-push the count and overwrite another
                // phone's taps. Preserve a manual flag already pending
                // from a real count edit; never set it here.
                isManualEdit = existing.isManualEdit,
                // Round 6 Area A P2: only an actual name/target
                // change is metadata-pending.
                metadataPendingSync = existing.metadataPendingSync ||
                    cleanName != existing.name ||
                    targetCount.coerceIn(1L, 100_000_000L) != existing.targetCount,
                updatedAtMillis = healedWriteStamp(nowMillis)
            )
        )
    }

    @Transaction
    suspend fun updateCounterDetails(userId: String, counterId: String, name: String, targetCount: Long, currentCount: Long, nowMillis: Long) {
        val existing = getCounter(counterId) ?: return
        if (existing.userId != userId || existing.isDeleted) return
        // Round 45 Area A F3: bounded clean; blank
        // input keeps the existing name HEALED.
        val cleanName =
            cleanCounterNameInput(name, existing.name)
        // Round 44 Area A F1: heal a corrupt
        // baseline on this write too.
        val healedBase = existing.currentCount
            .coerceIn(0L, 100_000_000L)
        val healedCurrent = currentCount
            .coerceIn(0L, 100_000_000L)
        upsertCounter(
            existing.copy(
                name = cleanName,
                targetCount = targetCount.coerceIn(1L, 100_000_000L),
                currentCount = healedCurrent,
                lastSyncedCount = healedSyncBaseline(
                    existing.lastSyncedCount,
                    healedBase, healedCurrent
                ),
                pendingSync = true,
                isManualEdit = existing.isManualEdit || currentCount.coerceIn(0L, 100_000_000L) != existing.currentCount,
                metadataPendingSync = existing.metadataPendingSync ||
                    cleanName != existing.name ||
                    targetCount.coerceIn(1L, 100_000_000L) != existing.targetCount,
                updatedAtMillis = healedWriteStamp(nowMillis)
            )
        )
    }

    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0 WHERE id = :id")
    suspend fun markCounterSynced(id: String)

    // Fix 186 (Lane B audit, 1 Dec): mark synced AND record the cloud
    // count the row is synced to — the delta-sync baseline, mirroring
    // markDaySyncedWithBaseline for daily counts.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :baseline WHERE id = :id")
    suspend fun markCounterSyncedWithBaseline(id: String, baseline: Long)

    // Fix 186: advance the baseline WITHOUT clearing pendingSync — after
    // a push that still leaves the local count above the cloud (taps
    // landed mid-push), the next push must send only the remainder.
    @Query("UPDATE custom_counters SET lastSyncedCount = :baseline WHERE id = :id")
    suspend fun updateCounterLastSyncedCount(id: String, baseline: Long)

    // Round 1 Area A: atomic post-push rebase, mirroring
    // rebaseDayAfterPush for custom counters.
    // Round 4 Area A P2: counter twin of the day rebase — a rename /
    // target edit landing mid-push keeps pendingSync set so the new
    // metadata uploads on the next sync instead of being cleared.
    @Query(
        "UPDATE custom_counters SET " +
            "currentCount = MIN(100000000, :finalCount + MAX(currentCount - :snapshotCount, 0)), " +
            "pendingSync = CASE WHEN currentCount > :snapshotCount " +
            "OR (:snapshotUpdatedAtMillis >= 0 AND updatedAtMillis != :snapshotUpdatedAtMillis) " +
            "OR (:snapshotName != '' AND name != :snapshotName) " +
            "OR (:snapshotTargetCount >= 0 AND targetCount != :snapshotTargetCount) " +
            "THEN 1 ELSE 0 END, " +
            "metadataPendingSync = CASE WHEN :snapshotName = '' AND :snapshotTargetCount < 0 " +
            "THEN metadataPendingSync " +
            "WHEN (:snapshotName != '' AND name != :snapshotName) " +
            "OR (:snapshotTargetCount >= 0 AND targetCount != :snapshotTargetCount) " +
            "THEN 1 ELSE 0 END, " +
            "isManualEdit = 0, lastSyncedCount = :finalCount " +
            "WHERE id = :id AND isManualEdit = 0"
    )
    // Round 19 Area A P3-3: rows updated (see day twin).
    suspend fun rebaseCounterAfterPush(
        id: String, snapshotCount: Long, finalCount: Long,
        snapshotUpdatedAtMillis: Long = -1L, snapshotName: String = "",
        snapshotTargetCount: Long = -1L
    ): Int

    // Fix 135 (Round 9 B1): same atomic compare-and-clear as
    // markDaySyncedIfUnchanged, for the custom-counter ensure loop.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0 WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun markCounterSyncedIfUnchanged(id: String, currentCount: Long, updatedAtMillis: Long): Int

    // Fix 186 (Lane B audit, 1 Dec): compare-and-clear that also records
    // the baseline — mirroring markDaySyncedIfUnchangedWithBaseline.
    // Round 5 Area A P2: name/target guards (sentinels "" / -1 =
    // no check) — a same-millisecond rename kept
    // count+updatedAt identical and was cleared unpushed.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :baseline WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0 AND (:name = '' OR name = :name) AND (:targetCount < 0 OR targetCount = :targetCount)")
    suspend fun markCounterSyncedIfUnchangedWithBaseline(id: String, currentCount: Long, updatedAtMillis: Long, baseline: Long, name: String = "", targetCount: Long = -1L): Int

    // Round 2 Area A P3-10: counter twins of the day queries above.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :baseline WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND (:name = '' OR name = :name) AND (:targetCount < 0 OR targetCount = :targetCount)")
    suspend fun markCounterSyncedIfUnchangedAnyManual(id: String, currentCount: Long, updatedAtMillis: Long, baseline: Long, name: String = "", targetCount: Long = -1L): Int

    @Query("UPDATE custom_counters SET currentCount = :finalCount, pendingSync = 0, isManualEdit = 0, metadataPendingSync = 0, lastSyncedCount = :finalCount, updatedAtMillis = MAX(updatedAtMillis, :nowMillis) WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0 AND (:name = '' OR name = :name) AND (:targetCount < 0 OR targetCount = :targetCount)")
    suspend fun adoptCloudCounterCountIfUnchanged(id: String, currentCount: Long, updatedAtMillis: Long, finalCount: Long, nowMillis: Long, name: String = "", targetCount: Long = -1L): Int

    // Round 5 Area A P2: atomic counter delete — the old
    // read-copy-upsert could overwrite a tap landing in between
    // (and a tap after it resurrected the count on a deleted row).
    @Query("UPDATE custom_counters SET isDeleted = 1, pendingSync = 1, updatedAtMillis = :nowMillis WHERE id = :id AND userId = :userId")
    suspend fun markCounterDeleted(userId: String, id: String, nowMillis: Long): Int

    @Query("DELETE FROM custom_counters WHERE id = :id")
    suspend fun hardDeleteCounter(id: String)

    @Query("UPDATE custom_counters SET pendingSync = 1 WHERE userId = :userId")
    suspend fun markAllCountersPendingSync(userId: String)

    // Round 3 Area A P2-1: counter twin of markAllDaysForRepush.
    // Deleted tombstones stay deleted (pending so the delete retries);
    // live rows re-push as never-pushed.
    @Query("UPDATE custom_counters SET pendingSync = 1, metadataPendingSync = 1, lastSyncedCount = -1 WHERE userId = :userId")
    suspend fun markAllCountersForRepush(userId: String)

    // Round 3 Area A P2-2: counter twin of upsertDayIfUnchanged.
    // Also refuses to steal another user's row (P2-4): if the row
    // exists under a different userId the write never lands.
    @Transaction
    suspend fun upsertCounterIfUnchanged(
        expected: CustomCounterEntity?,
        entity: CustomCounterEntity
    ): Boolean {
        val current = getCounter(entity.id)
        if (current != null && current.userId != entity.userId) return false
        // Round 4 Area A P2: full-row compare — pendingSync /
        // lastSyncedCount / createdAtMillis changes also block the
        // stale merge write now.
        if (current != expected) return false
        upsertCounter(entity)
        return true
    }

    // Round 12 Area A P3-4: atomic count-check + insert for
    // NEW counters. Creation checked the cap inside its own
    // transaction, but the cloud pull checked a snapshot
    // count taken before the merge loop and inserted in a
    // separate transaction — a create landing mid-pull (or
    // a pull insert landing mid-create) pushed the active
    // set past the cap and broke backup export. Both paths
    // now insert through here: the recount and the insert
    // are one transaction, serialized against each other.
    // Returns 1 = inserted, 0 = cap reached,
    // -1 = row already exists (never steals/overwrites).
    @Transaction
    suspend fun insertCounterIfUnderCap(
        entity: CustomCounterEntity,
        cap: Int
    ): Int {
        if (getCounter(entity.id) != null) return -1
        if (countActiveCounters(entity.userId) >= cap) return 0
        upsertCounter(entity)
        return 1
    }

    @Query("DELETE FROM custom_counters WHERE userId = :userId")
    suspend fun deleteAllForUser(userId: String)
}
