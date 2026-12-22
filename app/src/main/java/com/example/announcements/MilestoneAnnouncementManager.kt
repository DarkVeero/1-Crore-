package com.example.announcements

import com.example.preserveCorruptRaw
import com.example.qa.truncateSurrogateSafe

import android.content.Context
import com.example.data.GlobalCounterStats

object MilestoneAnnouncementManager {
    const val MILESTONE_ONE_LAKH = 100_000L
    const val MILESTONE_TEN_LAKH = 1_000_000L
    const val MILESTONE_ONE_CRORE = 10_000_000L
    val THRESHOLDS = listOf(MILESTONE_ONE_LAKH, MILESTONE_TEN_LAKH, MILESTONE_ONE_CRORE)

    private const val PREFS_NAME = "one_crore_milestone_announcements_prefs"
    private const val MILESTONE_ID_PREFIX = "milestone_"

    fun milestoneAnnouncementId(threshold: Long): String = "$MILESTONE_ID_PREFIX$threshold"

    // Round 4 Area C (P1): a milestone id is only a milestone when
    // its threshold is one of THRESHOLDS. The old prefix-only check
    // let any "milestone_<number>" (a spoofed launch extra, a stale
    // tray copy) build a fake milestone popup for a threshold that
    // does not exist and was never crossed.
    fun hasMilestoneIdPrefix(announcementId: String): Boolean {
        return announcementId.startsWith(MILESTONE_ID_PREFIX)
    }

    fun isMilestoneAnnouncementId(announcementId: String): Boolean {
        return parseMilestoneThresholdFromId(announcementId) != null
    }

    fun parseMilestoneThresholdFromId(announcementId: String): Long? {
        val threshold = parseMilestoneThresholdLenient(announcementId) ?: return null
        // Round 5 Area C (P3): canonical id only. toLongOrNull also
        // accepts "milestone_0100000" and "milestone_+100000" — ids
        // that parse as a real threshold but are NOT the canonical
        // "milestone_100000". Every store keyed by id (completed set,
        // schedule store, history, dispatched guard) then held a
        // second identity for the same milestone: completing the
        // canonical id did not complete the variant (it re-showed),
        // and completing the variant left the canonical eligible.
        // Only the exact id milestoneAnnouncementId() mints counts.
        return threshold.takeIf {
            announcementId == milestoneAnnouncementId(it)
        }
    }

    /** Lenient parse for normalising legacy stored ids (see below). */
    private fun parseMilestoneThresholdLenient(announcementId: String): Long? {
        if (!hasMilestoneIdPrefix(announcementId)) return null
        val threshold = announcementId.removePrefix(MILESTONE_ID_PREFIX).toLongOrNull()
            ?: return null
        return threshold.takeIf { it in THRESHOLDS }
    }

    /** Canonical form of a (possibly legacy non-canonical) milestone id. */
    internal fun canonicalMilestoneId(announcementId: String): String? =
        parseMilestoneThresholdLenient(announcementId)
            ?.let { milestoneAnnouncementId(it) }

    /**
     * Round 4 Area C (P1): may a tray tap on [announcementId] show
     * a milestone? Only when the threshold is real AND actually
     * crossed — proven by the global total, or by a stored copy
     * (the app only stores a milestone it dispatched after the
     * crossing, and the stats cache can be cold/stale on a
     * notification cold start). Anything else is refused: no fake
     * announcement is built for it.
     */
    fun isValidMilestoneTap(
        announcementId: String,
        globalTotalCount: Long?,
        hasStoredCopy: Boolean
    ): Boolean {
        val threshold = parseMilestoneThresholdFromId(announcementId) ?: return false
        if (hasStoredCopy) return true
        return globalTotalCount != null && globalTotalCount >= threshold
    }

    fun crossedMilestones(totalCount: Long): List<Long> {
        if (totalCount <= 0L) return emptyList()
        return THRESHOLDS.filter { totalCount >= it }
    }

    fun buildMilestoneAnnouncement(
        threshold: Long,
        nowMillis: Long = System.currentTimeMillis(),
        linkUrl: String? = null,
        buttonText: String? = null
    ): AnnouncementItem {
        // Round 4 Area C (P1): never build a milestone for a
        // threshold that does not exist (see isValidMilestoneTap).
        require(threshold in THRESHOLDS) { "Unknown milestone threshold: $threshold" }
        // Round 16 Area C (P3-6): strict https/no-userinfo,
        // the same rule as every announcement URL.
        val cleanUrl = linkUrl?.trim()?.takeIf {
            isValidHttpUrlWithHost(it)
        }
        // Round 53 Area A (F1): controls-only
        // button text cleans to absent and takes
        // the generic label, never an invisible one.
        val effectiveButtonText = if (cleanUrl != null) {
            firstCleanSingleLineString(buttonText)
                ?.truncateSurrogateSafe(
                    MAX_ANNOUNCEMENT_BUTTON_LENGTH
                ) ?: "Join"
        } else {
            null
        }
        val (title, body) = when (threshold) {
            MILESTONE_ONE_LAKH -> {
                "1 Lakh Durood Milestone! 🌙" to
                    "الْحَمْدُ لِلَّهِ! Everyone together has crossed 100,000 Durood Pak. Keep reciting to reach 1 Crore!"
            }

            MILESTONE_TEN_LAKH -> {
                "10 Lakh Durood Milestone! ✨" to
                    "مَاشَاءَ اللّٰهُ! Our community together has crossed 1,000,000 Durood Pak toward our 1 Crore goal!"
            }

            else -> {
                "1 Crore Durood Milestone! 🌙" to
                    "الْحَمْدُ لِلَّهِ! Everyone together has crossed 10,000,000 Durood Pak. The 1 Crore goal is complete!"
            }
        }
        val priority = if (threshold >= MILESTONE_TEN_LAKH) 21 else 20
        return AnnouncementItem(
            id = milestoneAnnouncementId(threshold),
            title = title,
            body = body,
            buttonText = effectiveButtonText,
            buttonAction = if (cleanUrl != null) AnnouncementAction.LINK else AnnouncementAction.NONE,
            buttonUrl = cleanUrl,
            startAtMillis = nowMillis.coerceIn(
                0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
            ),
            endAtMillis = (nowMillis.coerceIn(
                0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
            ) + 30L * AnnouncementItem.ONE_DAY_MILLIS)
                .coerceAtMost(
                    AnnouncementParser.MAX_TIMESTAMP_MILLIS
                ),
            maxShowsPerDay = 1,
            maxShowsPerWeek = 1,
            priority = priority,
            targetAudience = AnnouncementAudience.ALL
        )
    }

    // Round 42 Area C (F25): segmented user key,
    // legacy read-migrates in the getter below.
    internal fun completedKey(userId: String): String =
        "completed_milestones_v2_" +
            AnnouncementFrequencyStore.userKeySegment(userId)

    private fun legacyCompletedKey(userId: String): String =
        "completed_milestones_" +
            userId.trim().ifBlank { "default" }

    fun getCompletedMilestoneIds(context: Context, userId: String): Set<String> =
        AnnouncementStoreLock.withLock {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = completedKey(userId)
        // Round 32 Area C (P3-5): a corrupt-typed value
        // reads as no completions, never a throw.
        // Round 37 Area C (F11b): present-but-corrupt
        // is preserved aside before the next mark
        // overwrites the slot (it read as empty and
        // the completion record was destroyed, so the
        // milestone re-showed), and the read is
        // bounded — only THRESHOLDS.size canonical ids
        // can ever match, so the scan stops once all
        // are found and never parses a mega entry
        // (a huge stored set read whole before).
        val rawValue = runCatching { prefs.all[key] }
            .getOrNull()
        // Round 43 Area C (tombstone-merge twin):
        // legacy completions merge INTO current,
        // never read only when current is absent —
        // a write-first current set orphaned the
        // legacy completions and the milestone
        // re-showed. Union, like the tombstones.
        val legacyRawValue = runCatching {
            prefs.all[legacyCompletedKey(userId)]
        }.getOrNull()
        val fromLegacy = legacyRawValue != null
        // Round 44 Area C (F6): BOTH corrupt slots
        // preserve — the early return below used to
        // preserve only the current slot, so a
        // corrupt legacy set was destroyed
        // unpreserved by the next mark's overwrite
        // (or the dirty write-back) whenever the
        // current slot was corrupt too.
        if (rawValue != null && rawValue !is Set<*>) {
            prefs.preserveCorruptRaw(key, rawValue)
        }
        if (legacyRawValue != null &&
            legacyRawValue !is Set<*>
        ) {
            prefs.preserveCorruptRaw(
                legacyCompletedKey(userId), legacyRawValue
            )
        }
        if (rawValue != null && rawValue !is Set<*> &&
            legacyRawValue !is Set<*>
        ) {
            return@withLock emptySet()
        }
        // No union copy: both sets scan in place,
        // bounded by the thresholds break below.
        val storedSets = listOfNotNull(
            rawValue as? Set<*>,
            legacyRawValue as? Set<*>
        )
        // Round 5 Area C (P3): normalise legacy non-canonical entries
        // ("milestone_0100000" stored by an older build) to the
        // canonical id, or that completion would be orphaned by the
        // canonical-only parse and the milestone would re-show.
        val normalized = mutableSetOf<String>()
        var dirty = fromLegacy
        scan@ for (stored in storedSets) {
            for (entry in stored) {
                val id = entry as? String
                if (id == null || id.length > 64) {
                    dirty = true
                    continue
                }
                val canonical = canonicalMilestoneId(id)
                // Cluster A fix: add BEFORE the dirty
                // check. The old `canonical != id ||
                // !normalized.add(canonical)` short-
                // circuited on exactly the legacy entries
                // normalisation exists for, so the add
                // never ran and a legacy completion read
                // back as NO completions (milestone
                // re-showed).
                val added = canonical != null &&
                    normalized.add(canonical)
                if (canonical == null ||
                    canonical != id ||
                    !added
                ) {
                    dirty = true
                }
                if (normalized.size ==
                    THRESHOLDS.size
                ) {
                    break@scan
                }
            }
        }
        if (normalized.size == THRESHOLDS.size &&
            storedSets.sumOf { it.size } >
            normalized.size
        ) {
            dirty = true
        }
        // Round 6 Area C (P3): write the normalised set BACK. The
        // read-only normalisation left the legacy identity in
        // storage forever (markMilestoneCompletedForUser only
        // writes when a NEW id is added, and the canonical id is
        // already present via the legacy entry) — every other
        // reader of the raw set kept seeing the second identity.
        // (Also shrinks a huge/corrupt-entry set to the
        // at-most-3 real completions.)
        if (dirty) {
            // Write the new key BEFORE dropping the
            // legacy one, in one edit.
            val editor = prefs.edit()
                .putStringSet(key, normalized)
            if (fromLegacy) {
                editor.remove(legacyCompletedKey(userId))
            }
            editor.apply()
        }
        normalized
        }

    fun isMilestoneCompletedForUser(
        context: Context,
        userId: String,
        announcementId: String
    ): Boolean {
        if (!isMilestoneAnnouncementId(announcementId)) return false
        return announcementId in getCompletedMilestoneIds(context, userId)
    }

    fun markMilestoneCompletedForUser(
        context: Context,
        userId: String,
        announcementId: String
    ) {
        AnnouncementStoreLock.withLock {
        if (!isMilestoneAnnouncementId(announcementId)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 5 Area C (P3): store the canonical set (legacy
        // variants folded in), never a second identity.
        val current = getCompletedMilestoneIds(context, userId).toMutableSet()
        if (current.add(announcementId)) {
            prefs.edit().putStringSet(completedKey(userId), current).apply()
        }
        }
    }

    fun getEligibleMilestoneCandidates(
        context: Context,
        userId: String,
        globalStats: GlobalCounterStats?,
        nowMillis: Long = System.currentTimeMillis()
    ): List<AnnouncementItem> {
        if (globalStats == null) return emptyList()
        val completed = getCompletedMilestoneIds(context, userId)
        return crossedMilestones(globalStats.totalCount)
            .map { threshold -> buildMilestoneAnnouncement(threshold = threshold, nowMillis = nowMillis) }
            .filterNot { item -> item.id in completed }
    }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
