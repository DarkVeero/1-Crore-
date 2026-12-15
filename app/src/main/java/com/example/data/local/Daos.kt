package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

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
}

@Dao
interface DailyCountDao {
    @Query("SELECT * FROM daily_counts WHERE userId = :userId ORDER BY dateKey DESC")
    fun observeAllDays(userId: String): Flow<List<DailyCountEntity>>

    @Query("SELECT * FROM daily_counts WHERE userId = :userId ORDER BY dateKey DESC LIMIT :limit")
    fun observeRecentDays(userId: String, limit: Int): Flow<List<DailyCountEntity>>

    @Query("SELECT COALESCE(SUM(count), 0) FROM daily_counts WHERE userId = :userId")
    fun observeTotalCount(userId: String): Flow<Long>

    @Query("SELECT COALESCE(SUM(count), 0) FROM daily_counts WHERE userId = :userId")
    suspend fun getTotalCountOnce(userId: String): Long

    @Query("SELECT COALESCE(MAX(count), 0) FROM daily_counts WHERE userId = :userId AND dateKey = :dateKey")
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
    @Query(
        "SELECT COALESCE(SUM(CASE WHEN lastSyncedCount >= 0 " +
            "THEN MAX(count - lastSyncedCount, 0) ELSE count END), 0) " +
            "FROM daily_counts WHERE userId = :userId AND pendingSync = 1"
    )
    fun observePendingDuroodTotal(userId: String): Flow<Long>

    @Query("SELECT * FROM daily_counts WHERE userId = :userId AND dateKey = :dateKey LIMIT 1")
    suspend fun getDay(userId: String, dateKey: String): DailyCountEntity?

    @Query("SELECT * FROM daily_counts WHERE userId = :userId ORDER BY dateKey DESC")
    suspend fun getAllDays(userId: String): List<DailyCountEntity>

    // S-P3-2: audience resolution only needs three aggregates, not the whole
    // history — the old getAllDays() load grew with every counted day.
    @Query("SELECT MAX(dateKey) FROM daily_counts WHERE userId = :userId AND count > 0")
    suspend fun getLatestActiveDateKey(userId: String): String?

    @Query("SELECT MAX(dateKey) FROM daily_counts WHERE userId = :userId AND count > 0 AND dateKey != :todayKey")
    suspend fun getLatestPastActiveDateKey(userId: String, todayKey: String): String?

    @Query("SELECT MAX(updatedAtMillis) FROM daily_counts WHERE userId = :userId AND count > 0 AND dateKey != :todayKey")
    suspend fun getMaxPastActiveUpdatedAtMillis(userId: String, todayKey: String): Long?

    @Query("SELECT * FROM daily_counts WHERE userId = :userId AND pendingSync = 1 ORDER BY dateKey ASC")
    suspend fun getPendingDays(userId: String): List<DailyCountEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDay(entity: DailyCountEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDays(entities: List<DailyCountEntity>)

    @Transaction
    suspend fun incrementDay(userId: String, dateKey: String, delta: Long, nowMillis: Long, target: Int = 0) {
        if (delta <= 0L) return
        val existing = getDay(userId, dateKey)
        // Round 2 Area A P3-9: a tap never lowers the count — a row
        // already above the 100M cap (poisoned cloud value) used to be
        // clamped DOWN to the cap by the next tap.
        val newCount = maxOf(existing?.count ?: 0L, ((existing?.count ?: 0L) + delta).coerceIn(0L, 100_000_000L))
        // R4-C9: stamp the day with the target in force when it is first created;
        // later increments keep the recorded target (never overwrite it with
        // today's target, or History would re-judge old days).
        val resolvedTarget = (existing?.dailyTarget ?: 0).takeIf { it > 0 } ?: target
        upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = dateKey,
                count = newCount,
                pendingSync = true,
                isManualEdit = existing?.isManualEdit ?: false,
                updatedAtMillis = nowMillis,
                dailyTarget = resolvedTarget,
                // Fix 144 (Round 9 L3-P1-1): a tap must never reset the
                // delta-sync baseline — a reset would make the next sync
                // treat the whole local count as new taps.
                lastSyncedCount = existing?.lastSyncedCount ?: -1L
            )
        )
    }

    @Transaction
    suspend fun adjustDay(userId: String, dateKey: String, delta: Long, nowMillis: Long) {
        if (delta == 0L) return
        val existing = getDay(userId, dateKey)
        val newCount = ((existing?.count ?: 0L) + delta).coerceIn(0L, 100_000_000L)
        upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = dateKey,
                count = newCount,
                pendingSync = true,
                isManualEdit = true,
                updatedAtMillis = nowMillis,
                dailyTarget = existing?.dailyTarget ?: 0,
                // Fix 144 (Round 9 L3-P1-1): preserve the baseline — the
                // manual push path re-baselines it to the pushed count.
                lastSyncedCount = existing?.lastSyncedCount ?: -1L
            )
        )
    }

    @Transaction
    suspend fun setDayCount(userId: String, dateKey: String, count: Long, nowMillis: Long) {
        val existing = getDay(userId, dateKey)
        upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = dateKey,
                count = count.coerceIn(0L, 100_000_000L),
                pendingSync = true,
                isManualEdit = true,
                updatedAtMillis = nowMillis,
                dailyTarget = existing?.dailyTarget ?: 0,
                // Fix 144 (Round 9 L3-P1-1): preserve the baseline — the
                // manual push path re-baselines it to the pushed count.
                lastSyncedCount = existing?.lastSyncedCount ?: -1L
            )
        )
    }

    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0 WHERE userId = :userId AND dateKey = :dateKey")
    suspend fun markDaySynced(userId: String, dateKey: String)

    // Fix 144 (Round 9 L3-P1-1): mark synced AND record the cloud count
    // the row is synced to — the delta-sync baseline. A manual push sets
    // the cloud absolutely, so the baseline is the pushed count.
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey")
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
    @Query(
        "UPDATE daily_counts SET " +
            "count = :finalCount + MAX(count - :snapshotCount, 0), " +
            "pendingSync = CASE WHEN count > :snapshotCount THEN 1 ELSE 0 END, " +
            "isManualEdit = 0, lastSyncedCount = :finalCount " +
            "WHERE userId = :userId AND dateKey = :dateKey AND isManualEdit = 0"
    )
    suspend fun rebaseDayAfterPush(userId: String, dateKey: String, snapshotCount: Long, finalCount: Long)

    // Fix 135 (Round 9 B1): atomic compare-and-clear — the clear only
    // lands if the row still holds exactly the count + timestamp just
    // read. A History edit (or tap) landing between the read and the
    // clear leaves the row pending instead of being marked synced
    // without ever being uploaded. Returns rows updated (0 = changed).
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0 WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun markDaySyncedIfUnchanged(userId: String, dateKey: String, count: Long, updatedAtMillis: Long): Int

    // Fix 144 (Round 9 L3-P1-1): compare-and-clear that also records the
    // baseline — same guard as markDaySyncedIfUnchanged, plus the cloud
    // count the row is synced to.
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun markDaySyncedIfUnchangedWithBaseline(userId: String, dateKey: String, count: Long, updatedAtMillis: Long, baseline: Long): Int

    // Round 2 Area A P3-10: compare-and-clear for the post-push
    // reconciliation — same atomic guard as
    // markDaySyncedIfUnchangedWithBaseline but WITHOUT the
    // isManualEdit = 0 condition: a manual row just absolute-pushed
    // must clear only if it is still exactly the pushed row, and an
    // edit landing between the reconcile read and the clear must
    // stay pending (the old unconditional mark cleared it unpushed).
    @Query("UPDATE daily_counts SET pendingSync = 0, isManualEdit = 0, lastSyncedCount = :baseline WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis")
    suspend fun markDaySyncedIfUnchangedAnyManual(userId: String, dateKey: String, count: Long, updatedAtMillis: Long, baseline: Long): Int

    // Round 2 Area A P3-10: atomic adopt-cloud-count for reconcile —
    // the upsert-from-read could overwrite an edit landing between
    // the read and the write.
    @Query("UPDATE daily_counts SET count = :finalCount, pendingSync = 0, isManualEdit = 0, lastSyncedCount = :finalCount, updatedAtMillis = MAX(updatedAtMillis, :nowMillis) WHERE userId = :userId AND dateKey = :dateKey AND count = :count AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun adoptCloudDayCountIfUnchanged(userId: String, dateKey: String, count: Long, updatedAtMillis: Long, finalCount: Long, nowMillis: Long): Int

    @Query("UPDATE daily_counts SET pendingSync = 1 WHERE userId = :userId")
    suspend fun markAllDaysPendingSync(userId: String)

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

    @Query("SELECT * FROM custom_counters WHERE userId = :userId AND pendingSync = 1")
    suspend fun getPendingCounters(userId: String): List<CustomCounterEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCounter(entity: CustomCounterEntity)

    @Transaction
    suspend fun incrementCounter(userId: String, counterId: String, delta: Long, nowMillis: Long) {
        if (delta <= 0L) return
        val existing = getCounter(counterId) ?: return
        if (existing.userId != userId || existing.isDeleted) return
        upsertCounter(
            existing.copy(
                currentCount = maxOf(existing.currentCount, (existing.currentCount + delta).coerceIn(0L, 100_000_000L)),
                pendingSync = true,
                updatedAtMillis = nowMillis
            )
        )
    }

    // Fix R2-U-P3-2 (Round 2): atomic signed adjust — the repository used
    // to read the counter and upsert in two separate steps, so a tap
    // landing between the read and the write was lost. Same shape as
    // incrementCounter, but negative deltas are allowed (edit dialog).
    @Transaction
    suspend fun adjustCounter(userId: String, counterId: String, delta: Long, nowMillis: Long) {
        if (delta == 0L) return
        val existing = getCounter(counterId) ?: return
        if (existing.userId != userId || existing.isDeleted) return
        upsertCounter(
            existing.copy(
                currentCount = (existing.currentCount + delta).coerceIn(0L, 100_000_000L),
                pendingSync = true,
                // Fix 115 (Round 6 S6-P3-5): an edit-dialog reduction is a
                // manual edit, exactly like adjustDay — otherwise a sync
                // landing between this write and the metadata save reverts
                // the reduction to the cloud count via maxOf.
                isManualEdit = true,
                updatedAtMillis = nowMillis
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
        val cleanName = name.trim().ifBlank { existing.name }.take(80)
        upsertCounter(
            existing.copy(
                name = cleanName,
                targetCount = targetCount.coerceIn(1L, 100_000_000L),
                pendingSync = true,
                // Round 2 Area A P1-1: a rename/target-only edit is NOT
                // a manual count edit — marking it manual made the next
                // sync absolute-push the count and overwrite another
                // phone's taps. Preserve a manual flag already pending
                // from a real count edit; never set it here.
                isManualEdit = existing.isManualEdit,
                updatedAtMillis = nowMillis
            )
        )
    }

    @Transaction
    suspend fun updateCounterDetails(userId: String, counterId: String, name: String, targetCount: Long, currentCount: Long, nowMillis: Long) {
        val existing = getCounter(counterId) ?: return
        if (existing.userId != userId || existing.isDeleted) return
        val cleanName = name.trim().ifBlank { existing.name }.take(80)
        upsertCounter(
            existing.copy(
                name = cleanName,
                targetCount = targetCount.coerceIn(1L, 100_000_000L),
                currentCount = currentCount.coerceIn(0L, 100_000_000L),
                pendingSync = true,
                isManualEdit = existing.isManualEdit || currentCount.coerceIn(0L, 100_000_000L) != existing.currentCount,
                updatedAtMillis = nowMillis
            )
        )
    }

    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0 WHERE id = :id")
    suspend fun markCounterSynced(id: String)

    // Fix 186 (Lane B audit, 1 Dec): mark synced AND record the cloud
    // count the row is synced to — the delta-sync baseline, mirroring
    // markDaySyncedWithBaseline for daily counts.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, lastSyncedCount = :baseline WHERE id = :id")
    suspend fun markCounterSyncedWithBaseline(id: String, baseline: Long)

    // Fix 186: advance the baseline WITHOUT clearing pendingSync — after
    // a push that still leaves the local count above the cloud (taps
    // landed mid-push), the next push must send only the remainder.
    @Query("UPDATE custom_counters SET lastSyncedCount = :baseline WHERE id = :id")
    suspend fun updateCounterLastSyncedCount(id: String, baseline: Long)

    // Round 1 Area A: atomic post-push rebase, mirroring
    // rebaseDayAfterPush for custom counters.
    @Query(
        "UPDATE custom_counters SET " +
            "currentCount = :finalCount + MAX(currentCount - :snapshotCount, 0), " +
            "pendingSync = CASE WHEN currentCount > :snapshotCount THEN 1 ELSE 0 END, " +
            "isManualEdit = 0, lastSyncedCount = :finalCount " +
            "WHERE id = :id AND isManualEdit = 0"
    )
    suspend fun rebaseCounterAfterPush(id: String, snapshotCount: Long, finalCount: Long)

    // Fix 135 (Round 9 B1): same atomic compare-and-clear as
    // markDaySyncedIfUnchanged, for the custom-counter ensure loop.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0 WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun markCounterSyncedIfUnchanged(id: String, currentCount: Long, updatedAtMillis: Long): Int

    // Fix 186 (Lane B audit, 1 Dec): compare-and-clear that also records
    // the baseline — mirroring markDaySyncedIfUnchangedWithBaseline.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, lastSyncedCount = :baseline WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun markCounterSyncedIfUnchangedWithBaseline(id: String, currentCount: Long, updatedAtMillis: Long, baseline: Long): Int

    // Round 2 Area A P3-10: counter twins of the day queries above.
    @Query("UPDATE custom_counters SET pendingSync = 0, isManualEdit = 0, lastSyncedCount = :baseline WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis")
    suspend fun markCounterSyncedIfUnchangedAnyManual(id: String, currentCount: Long, updatedAtMillis: Long, baseline: Long): Int

    @Query("UPDATE custom_counters SET currentCount = :finalCount, pendingSync = 0, isManualEdit = 0, lastSyncedCount = :finalCount, updatedAtMillis = MAX(updatedAtMillis, :nowMillis) WHERE id = :id AND currentCount = :currentCount AND updatedAtMillis = :updatedAtMillis AND isManualEdit = 0")
    suspend fun adoptCloudCounterCountIfUnchanged(id: String, currentCount: Long, updatedAtMillis: Long, finalCount: Long, nowMillis: Long): Int

    @Query("DELETE FROM custom_counters WHERE id = :id")
    suspend fun hardDeleteCounter(id: String)

    @Query("UPDATE custom_counters SET pendingSync = 1 WHERE userId = :userId")
    suspend fun markAllCountersPendingSync(userId: String)

    @Query("DELETE FROM custom_counters WHERE userId = :userId")
    suspend fun deleteAllForUser(userId: String)
}
