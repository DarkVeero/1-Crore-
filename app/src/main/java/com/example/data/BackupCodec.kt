package com.example.data

import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeParseException

data class BackupCustomCounter(
    val id: String,
    val name: String,
    val targetCount: Long,
    val currentCount: Long
)

data class BackupPayload(
    val displayName: String?,
    val dailyTarget: Int?,
    val reminder1Hour: Int?,
    val reminder1Minute: Int?,
    val reminder2Hour: Int?,
    val reminder2Minute: Int?,
    val remindersEnabled: Boolean?,
    val startedAtMillis: Long? = null,
    val days: List<Pair<String, Long>>,
    val customCounters: List<BackupCustomCounter>,
    val themeMode: String? = null,
    val droppedDays: Int = 0,
    val droppedCounters: Int = 0,
    val dayUpdatedAtMillis: Map<String, Long> = emptyMap(),
    // R4-C9: the daily target in force on each day, so a restore keeps each day's own target.
    val dayDailyTargets: Map<String, Int> = emptyMap(),
    // Round 1 P1-3: groups ride along as raw JSON (GroupItem encode/decode
    // lives in GroupRepository, so this codec stays free of the groups
    // package). Absent in old backups — decode tolerates that.
    val groups: List<JSONObject> = emptyList(),
    val droppedGroups: Int = 0,
    // Fix 322 Step 7: the group's own daily ledger (groupId -> dateKey ->
    // count) — without it a backup restore brought the groups back but
    // their history was empty. Absent in old backups — decode tolerates
    // that.
    val groupDailyLedger: Map<String, Map<String, Long>> = emptyMap(),
    val droppedLedgerDays: Int = 0
)

object BackupCodec {
    private val dateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val idRegex = Regex("^[a-zA-Z0-9_\\-]+$")

    // Round 1 Area A: decode bounds mirror the caps the app itself
    // enforces when writing (Daos / DuroodRepository coerce counts and
    // custom targets to 100M). A backup entry beyond them cannot have
    // come from the app, so it is dropped (and counted as skipped)
    // instead of restoring a poisoned total.
    private const val MAX_COUNT = 100_000_000L
    private const val MAX_DISPLAY_NAME_LENGTH = 80

    private fun isValidDateKey(dateKey: String): Boolean {
        if (!dateRegex.matches(dateKey)) return false
        return try {
            // Future days are rejected too: a restored future row would
            // sit in History/streak maths as a day that has not happened.
            !LocalDate.parse(dateKey).isAfter(LocalDate.now())
        } catch (_: DateTimeParseException) {
            false
        }
    }

    fun encode(
        profile: UserProfileEntity?,
        days: List<DailyCountEntity>,
        customCounters: List<CustomCounterEntity> = emptyList(),
        // Round 1 P1-3: groups previously never reached a backup — clear app
        // data meant groups gone forever. Callers pass the user's groups as
        // raw JSON (GroupRepository.encodeGroupForBackup).
        groups: List<JSONObject> = emptyList(),
        // Fix 322 Step 7: the group daily ledger (groupId -> dateKey ->
        // count). Without it a restore brought the groups back with an
        // empty history.
        groupDailyLedger: Map<String, Map<String, Long>> = emptyMap()
    ): String {
        val root = JSONObject().apply {
            put("app", "1 Crore")
            put("version", 2)
            put("exportedAtMillis", System.currentTimeMillis())
            if (profile != null) {
                put("profile", JSONObject().apply {
                    put("displayName", profile.displayName)
                    put("dailyTarget", profile.dailyTarget)
                    put("reminder1Hour", profile.reminder1Hour)
                    put("reminder1Minute", profile.reminder1Minute)
                    put("reminder2Hour", profile.reminder2Hour)
                    put("reminder2Minute", profile.reminder2Minute)
                    put("remindersEnabled", profile.remindersEnabled)
                    put("startedAtMillis", profile.startedAtMillis)
                    put("themeMode", com.example.ui.theme.AppThemeMode.fromStorageKey(profile.themeMode).storageKey)
                })
            }
            val arr = JSONArray()
            days.sortedBy { it.dateKey }.forEach { day ->
                arr.put(JSONObject().apply {
                    put("dateKey", day.dateKey)
                    put("count", day.count)
                    if (day.updatedAtMillis > 0L) {
                        put("updatedAtMillis", day.updatedAtMillis)
                    }
                    // R4-C9: carry the day's own target so a restore keeps it.
                    if (day.dailyTarget > 0) {
                        put("dailyTarget", day.dailyTarget)
                    }
                })
            }
            put("dailyCounts", arr)

            val countersArr = JSONArray()
            customCounters.filter { !it.isDeleted }.forEach { c ->
                countersArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("targetCount", c.targetCount)
                    put("currentCount", c.currentCount)
                })
            }
            put("customCounters", countersArr)

            // Round 1 P1-3: groups are local-only (no cloud sync), so the
            // backup is their only durability. Stored verbatim as the same
            // JSON the groups registry uses.
            if (groups.isNotEmpty()) {
                val groupsArr = JSONArray()
                groups.forEach { groupsArr.put(it) }
                put("groups", groupsArr)
            }

            // Fix 322 Step 7: the group daily ledger rides with the
            // backup — group history is local-only too, and a restore
            // without it brought the groups back with an empty history.
            if (groupDailyLedger.isNotEmpty()) {
                val ledgerObj = JSONObject()
                for ((groupId, daysMap) in groupDailyLedger) {
                    if (daysMap.isEmpty()) continue
                    val daysObj = JSONObject()
                    for ((dateKey, count) in daysMap) {
                        if (count > 0L) daysObj.put(dateKey, count)
                    }
                    if (daysObj.length() > 0) ledgerObj.put(groupId, daysObj)
                }
                if (ledgerObj.length() > 0) put("groupDailyLedger", ledgerObj)
            }
        }
        return root.toString(2)
    }

    fun decode(jsonText: String): BackupPayload {
        val root = JSONObject(jsonText)
        val profileObj = root.optJSONObject("profile")
        val arr = root.optJSONArray("dailyCounts") ?: JSONArray()
        val dayUpdatedAtMillisMap = mutableMapOf<String, Long>()
        val dayDailyTargetsMap = mutableMapOf<String, Int>()
        // Round 1 Area A: duplicate dateKeys collapse to the highest
        // count (restore merges by max anyway; duplicates previously
        // double-counted restoredItems and let the last copy win the
        // expected-count verification).
        val dayCountsByKey = linkedMapOf<String, Long>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val dateKey = item.optString("dateKey", "").trim()
            val count = item.optLong("count", -1L)
            if (isValidDateKey(dateKey) && count in 0L..MAX_COUNT) {
                val previous = dayCountsByKey[dateKey]
                if (previous == null || count > previous) {
                    dayCountsByKey[dateKey] = count
                }
                if (item.has("updatedAtMillis")) {
                    val updatedAt = item.optLong("updatedAtMillis", 0L)
                    // A future edit time would poison manual-edit
                    // conflict comparisons after restore; drop it.
                    if (updatedAt > 0L && updatedAt <= System.currentTimeMillis()) {
                        val previousUpdatedAt = dayUpdatedAtMillisMap[dateKey] ?: 0L
                        if (updatedAt > previousUpdatedAt) {
                            dayUpdatedAtMillisMap[dateKey] = updatedAt
                        }
                    }
                }
                // R4-C9: a day's own target, when the backup recorded one.
                if (item.has("dailyTarget")) {
                    val dayTarget = item.optInt("dailyTarget", 0)
                    if (dayTarget in 1..10_000_000) {
                        dayDailyTargetsMap[dateKey] = dayTarget
                    }
                }
            }
        }
        val days = dayCountsByKey.entries.map { it.key to it.value }
        val countersArr = root.optJSONArray("customCounters") ?: JSONArray()
        // Round 1 Area A: duplicate counter ids collapse to the highest
        // current count, and target/current are bounded to the app's
        // 100M cap (see MAX_COUNT).
        val countersById = linkedMapOf<String, BackupCustomCounter>()
        for (i in 0 until countersArr.length()) {
            val item = countersArr.optJSONObject(i) ?: continue
            val id = item.optString("id", "").trim()
            val name = item.optString("name", "").trim()
            val target = item.optLong("targetCount", 0L)
            val current = item.optLong("currentCount", -1L)
            if (idRegex.matches(id) && name.isNotEmpty() &&
                target in 1L..MAX_COUNT && current in 0L..MAX_COUNT
            ) {
                val candidate = BackupCustomCounter(id, name.take(80), target, current)
                val previous = countersById[id]
                if (previous == null || current > previous.currentCount) {
                    countersById[id] = candidate
                }
            }
        }
        val counters = countersById.values.toList()
        // Round 1 P1-3: groups arrive as raw JSON; only shape-checked here
        // (object with a plausible id). GroupRepository decodes them into
        // GroupItems at restore time and drops anything it cannot parse.
        val groupsArr = root.optJSONArray("groups") ?: JSONArray()
        val groups = buildList {
            for (i in 0 until groupsArr.length()) {
                val item = groupsArr.optJSONObject(i) ?: continue
                if (idRegex.matches(item.optString("id", "").trim())) {
                    add(item)
                }
            }
        }
        // Fix 322 Step 7: the group daily ledger — groupId -> dateKey ->
        // count. Invalid group ids, dates or counts are dropped (and
        // counted) rather than failing the whole restore.
        val ledgerObj = root.optJSONObject("groupDailyLedger")
        var droppedLedgerDays = 0
        val groupDailyLedger = buildMap {
            if (ledgerObj != null) {
                val groupIds = ledgerObj.keys()
                while (groupIds.hasNext()) {
                    val gid = groupIds.next()
                    val daysObj = ledgerObj.optJSONObject(gid)
                    if (!idRegex.matches(gid) || daysObj == null) {
                        droppedLedgerDays++
                        continue
                    }
                    val daysMap = buildMap {
                        val dateKeys = daysObj.keys()
                        while (dateKeys.hasNext()) {
                            val dateKey = dateKeys.next()
                            val count = daysObj.optLong(dateKey, -1L)
                            if (isValidDateKey(dateKey) && count in 1L..MAX_COUNT) {
                                put(dateKey, count)
                            } else {
                                droppedLedgerDays++
                            }
                        }
                    }
                    if (daysMap.isNotEmpty()) put(gid, daysMap)
                }
            }
        }
        return BackupPayload(
            displayName = profileObj?.optString("displayName")?.trim()
                ?.takeIf { it.isNotBlank() }?.take(MAX_DISPLAY_NAME_LENGTH),
            dailyTarget = profileObj?.optInt("dailyTarget", 0)?.takeIf { it in 1..10_000_000 },
            reminder1Hour = profileObj?.optInt("reminder1Hour", -1)?.takeIf { it in 0..23 },
            reminder1Minute = profileObj?.optInt("reminder1Minute", -1)?.takeIf { it in 0..59 },
            reminder2Hour = profileObj?.optInt("reminder2Hour", -1)?.takeIf { it in 0..23 },
            reminder2Minute = profileObj?.optInt("reminder2Minute", -1)?.takeIf { it in 0..59 },
            remindersEnabled = if (profileObj?.has("remindersEnabled") == true) {
                profileObj.optBoolean("remindersEnabled")
            } else {
                null
            },
            // Round 1 Area A: a future start time is not a start time.
            startedAtMillis = profileObj?.optLong("startedAtMillis", 0L)
                ?.takeIf { it > 0L && it <= System.currentTimeMillis() },
            days = days,
            customCounters = counters,
        droppedDays = arr.length() - days.size,
        droppedCounters = countersArr.length() - counters.size,
        groups = groups,
        droppedGroups = groupsArr.length() - groups.size,
            themeMode = profileObj?.optString("themeMode")?.takeIf { it.isNotBlank() }?.let {
                com.example.ui.theme.AppThemeMode.fromStorageKey(it).storageKey
            },
            dayUpdatedAtMillis = dayUpdatedAtMillisMap,
            dayDailyTargets = dayDailyTargetsMap,
            groupDailyLedger = groupDailyLedger,
            droppedLedgerDays = droppedLedgerDays
        )
    }

    /**
     * Restore-test gate: verifies that a backup JSON string is valid, contains recognizable
     * 1 Crore backup structure, and survives a full decode -> re-encode -> re-decode round-trip
     * without losing any daily count, custom counter, or startedAtMillis metadata.
     */
    fun verifyBackupRoundTrip(jsonText: String): Result<BackupPayload> {
        return try {
            val root = JSONObject(jsonText)
            val hasRecognizedStructure = root.has("dailyCounts") ||
                root.has("profile") ||
                root.has("customCounters") ||
                root.has("groups") ||
                root.optString("app") == "1 Crore"
            if (!hasRecognizedStructure) {
                return Result.failure(IllegalArgumentException("Unrecognized backup format."))
            }

            val firstPass = decode(jsonText)
            val syntheticProfile = UserProfileEntity(
                userId = "verify_gate",
                displayName = firstPass.displayName ?: "Friend",
                dailyTarget = firstPass.dailyTarget ?: DuroodRepository.DEFAULT_DAILY_TARGET,
                setupCompleted = true,
                reminder1Hour = firstPass.reminder1Hour ?: 18,
                reminder1Minute = firstPass.reminder1Minute ?: 0,
                reminder2Hour = firstPass.reminder2Hour ?: 21,
                reminder2Minute = firstPass.reminder2Minute ?: 0,
                remindersEnabled = firstPass.remindersEnabled ?: true,
                startedAtMillis = firstPass.startedAtMillis ?: 0L
            )
            val syntheticDays = firstPass.days.map { (dateKey, count) ->
                DailyCountEntity(
                    userId = "verify_gate",
                    dateKey = dateKey,
                    count = count,
                    updatedAtMillis = firstPass.dayUpdatedAtMillis[dateKey] ?: 0L,
                    dailyTarget = firstPass.dayDailyTargets[dateKey] ?: 0
                )
            }
            val syntheticCounters = firstPass.customCounters.map { c ->
                CustomCounterEntity(
                    id = c.id,
                    userId = "verify_gate",
                    name = c.name,
                    targetCount = c.targetCount,
                    currentCount = c.currentCount
                )
            }
            val reEncoded = encode(syntheticProfile, syntheticDays, syntheticCounters, firstPass.groups, firstPass.groupDailyLedger)
            val secondPass = decode(reEncoded)

            // Fix 322 Step 7: the group daily ledger must survive the
            // round-trip too.
            if (firstPass.groupDailyLedger != secondPass.groupDailyLedger) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: group daily ledger mismatch."))
            }

            // Round 1 P1-3: groups must survive the round-trip too (compared
            // as sorted JSON strings — order is preserved, but the comparison
            // should not depend on it).
            if (firstPass.groups.map { it.toString() }.sorted() != secondPass.groups.map { it.toString() }.sorted()) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: groups mismatch."))
            }
            if (firstPass.days.sortedBy { it.first } != secondPass.days.sortedBy { it.first }) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: daily counts mismatch."))
            }
            if (firstPass.dayUpdatedAtMillis != secondPass.dayUpdatedAtMillis) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: day updatedAtMillis mismatch."))
            }
            // R4-C9: per-day targets must survive the round-trip too.
            if (firstPass.dayDailyTargets != secondPass.dayDailyTargets) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: day dailyTarget mismatch."))
            }
            if (firstPass.customCounters != secondPass.customCounters) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: custom counters mismatch."))
            }
            if (firstPass.startedAtMillis != secondPass.startedAtMillis) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: startedAtMillis mismatch."))
            }
            Result.success(firstPass)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
