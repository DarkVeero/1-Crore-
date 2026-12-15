package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "user_profiles")
data class UserProfileEntity(
    @PrimaryKey val userId: String,
    val displayName: String,
    val dailyTarget: Int = 2600,
    val setupCompleted: Boolean = false,
    val reminder1Hour: Int = 18,
    val reminder1Minute: Int = 0,
    val reminder2Hour: Int = 21,
    val reminder2Minute: Int = 0,
    val remindersEnabled: Boolean = true,
    val startedAtMillis: Long = 0L,
    val lastSyncedAtMillis: Long = 0L,
    val pendingSync: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val themeMode: String = "bw",
    // Round 6 Area A P2: per-field edit stamps for the profile
    // merge. One whole-row timestamp meant a pending name edit on
    // this phone reverted a newer plan/reminder edit from another
    // phone (and vice versa). 0 = legacy row, no field evidence.
    val displayNameUpdatedAtMillis: Long = 0L,
    val dailyTargetUpdatedAtMillis: Long = 0L,
    val remindersUpdatedAtMillis: Long = 0L,
    val themeUpdatedAtMillis: Long = 0L
)

@Entity(
    tableName = "daily_counts",
    primaryKeys = ["userId", "dateKey"]
)
data class DailyCountEntity(
    val userId: String,
    val dateKey: String,
    val count: Long,
    val pendingSync: Boolean = true,
    val isManualEdit: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    /**
     * The daily target that was in force when this day was recorded (R4-C9).
     * 0 = not recorded (rows written before this field existed) — History falls
     * back to the current setting's target for those days.
     */
    val dailyTarget: Int = 0,
    /**
     * Fix 144 (Round 9 L3-P1-1): the cloud count as of this device's last
     * successful push of this day — the baseline for delta sync. A push
     * sends only (count - lastSyncedCount) via FieldValue.increment, so
     * two phones counting on one account stop overwriting each other's
     * taps. -1 = unknown (rows written before this field existed): the
     * first sync treats the current cloud count as the baseline, so
     * nothing double-counts. maxOf stays only as the migration guard.
     */
    val lastSyncedCount: Long = -1L,
    // Round 6 Area A P2: pendingSync alone could not tell a
    // count-only pending row (taps) from a metadata-pending row
    // (dailyTarget not yet uploaded) — a tap-pending row whose
    // target merely differed from a newer cloud target blocked
    // the ensure-clear and re-uploaded the stale target over it.
    val metadataPendingSync: Boolean = false
)

@Entity(tableName = "custom_counters")
data class CustomCounterEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val name: String,
    val targetCount: Long,
    val currentCount: Long = 0L,
    val pendingSync: Boolean = true,
    val isManualEdit: Boolean = false,
    val isDeleted: Boolean = false,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis(),
    /**
     * Fix 186 (Lane B audit, 1 Dec): the delta-sync baseline for custom
     * counters, mirroring Fix 144's lastSyncedCount on daily counts.
     * Two phones counting the same custom zikr on one account used to
     * lose taps exactly like daily counts did (absolute-set push +
     * maxOf merge). A push now sends only (currentCount -
     * lastSyncedCount) via FieldValue.increment. -1 = unknown (rows
     * written before this field existed): the first sync treats the
     * current cloud count as the baseline, so nothing double-counts.
     */
    val lastSyncedCount: Long = -1L,
    // Round 6 Area A P2 / Round 7 Area A P0: metadata-pending
    // split (name/target not yet uploaded), mirroring
    // DailyCountEntity. The Room v9 migration added this column
    // and Daos/repository read it, but the entity field itself
    // was missing — the module did not compile.
    val metadataPendingSync: Boolean = false
)
