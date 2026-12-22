package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.BackupFileWriter
import com.example.data.DuroodRepository
import com.example.data.GlobalCounterStats
import com.example.data.GlobalStatsCache
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.ui.MainViewModel
import com.example.widget.WidgetAndFloatingBridge
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

// Round 15 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound15Test {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // P2-4: signed-out marker wins even while Firebase
    // still reports the uid (sign-out window).
    @Test
    fun verifiedUserIdHonoursSignedOutMarker() {
        val signedIn = WidgetAndFloatingBridge.FirebaseIdentity(
            authAvailable = true, uid = "uid_a"
        )
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId(
                override = null, stored = "uid_a",
                identity = signedIn, signedOut = true
            )
        )
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.verifiedUserId(
                override = null, stored = "uid_a",
                identity = signedIn, signedOut = false
            )
        )
    }

    // P2-5: cancelled delete keeps the persisted guard
    // only when destructive steps started and the
    // outcome is unknown.
    @Test
    fun deleteCancelGuardMatrix() {
        assertTrue(
            MainViewModel.deleteCancelKeepsPersistedGuard(
                destructiveStarted = true,
                deleteSucceeded = false,
                knownFailureRestored = false
            )
        )
        assertFalse(
            MainViewModel.deleteCancelKeepsPersistedGuard(
                destructiveStarted = false,
                deleteSucceeded = false,
                knownFailureRestored = false
            )
        )
        assertFalse(
            MainViewModel.deleteCancelKeepsPersistedGuard(
                destructiveStarted = true,
                deleteSucceeded = true,
                knownFailureRestored = false
            )
        )
        assertFalse(
            MainViewModel.deleteCancelKeepsPersistedGuard(
                destructiveStarted = true,
                deleteSucceeded = false,
                knownFailureRestored = true
            )
        )
    }

    // P3-1: poisoned local reminder/start/stamps are
    // bounded before the profile merge.
    @Test
    fun sanitizedLocalProfileBoundsPoison() {
        val now = 1_700_000_000_000L
        val poisoned = UserProfileEntity(
            userId = "u",
            displayName = "Tester",
            dailyTarget = Int.MAX_VALUE,
            setupCompleted = true,
            reminder1Hour = 99,
            reminder1Minute = -5,
            reminder2Hour = -1,
            reminder2Minute = 500,
            startedAtMillis = Long.MAX_VALUE,
            lastSyncedAtMillis = 1L,
            updatedAtMillis = Long.MAX_VALUE,
            displayNameUpdatedAtMillis = Long.MAX_VALUE,
            dailyTargetUpdatedAtMillis = 1L,
            remindersUpdatedAtMillis = Long.MAX_VALUE,
            themeUpdatedAtMillis = -10L
        )
        val clean = DuroodRepository
            .sanitizedLocalProfileForMerge(poisoned, now)
        assertEquals(23, clean.reminder1Hour)
        assertEquals(0, clean.reminder1Minute)
        assertEquals(0, clean.reminder2Hour)
        assertEquals(59, clean.reminder2Minute)
        val cap = now + 7L * 24L * 60L * 60L * 1000L
        assertEquals(cap, clean.startedAtMillis)
        assertEquals(cap, clean.updatedAtMillis)
        assertEquals(cap, clean.displayNameUpdatedAtMillis)
        assertEquals(cap, clean.remindersUpdatedAtMillis)
        assertEquals(0L, clean.lastSyncedAtMillis)
        assertEquals(0L, clean.dailyTargetUpdatedAtMillis)
        assertEquals(0L, clean.themeUpdatedAtMillis)
    }

    // P3-2: export refuses an over-cap backup clearly;
    // a normal export stays restorable.
    @Test
    fun encodeRefusesOversizeBackup() {
        val hugeGroup = JSONObject()
            .put("id", "group-1")
            // Round 56: group name is required at encode.
            .put("name", "G")
            .put("blob", "x".repeat(BackupCodec.MAX_BACKUP_BYTES))
        try {
            BackupCodec.encode(
                profile = null,
                days = emptyList(),
                groups = listOf(hugeGroup)
            )
            fail("oversize export must fail")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                e.message.orEmpty().contains("larger than")
            )
        }
        val small = BackupCodec.encode(
            profile = null, days = emptyList()
        )
        assertTrue(
            small.toByteArray(Charsets.UTF_8).size <=
                BackupCodec.MAX_BACKUP_BYTES
        )
        BackupCodec.decode(small)
    }

    // P3-3: present-but-non-array sections count as
    // dropped, never silent.
    @Test
    fun nonArrayBackupSectionsCounted() {
        val payload = BackupCodec.decode(
            """
            {"dailyCounts": {"2026-12-01": 5},
             "customCounters": "nope",
             "groups": 42}
            """.trimIndent()
        )
        assertEquals(1, payload.droppedDays)
        assertEquals(1, payload.droppedCounters)
        assertEquals(1, payload.droppedGroups)
        assertTrue(payload.days.isEmpty())
        assertTrue(payload.customCounters.isEmpty())
        assertTrue(payload.groups.isEmpty())

        val absent = BackupCodec.decode("{}")
        assertEquals(0, absent.droppedDays)
        assertEquals(0, absent.droppedCounters)
        assertEquals(0, absent.droppedGroups)
    }

    // P3-4: server version monotonic regardless of
    // fetchedAt.
    @Test
    fun globalStatsServerVersionMonotonic() {
        val now = System.currentTimeMillis()
        val current = GlobalCounterStats(
            totalCount = 200L, userCount = 20L,
            fetchedAtMillis = now,
            serverUpdatedAtMillis = now
        )
        // Fetched later, older server doc: reject.
        assertFalse(
            GlobalStatsCache.shouldAcceptStats(
                current,
                current.copy(
                    totalCount = 150L,
                    fetchedAtMillis = now + 60_000L,
                    serverUpdatedAtMillis = now - 60_000L
                )
            )
        )
        // Unknown server version never replaces known.
        assertFalse(
            GlobalStatsCache.shouldAcceptStats(
                current,
                current.copy(
                    fetchedAtMillis = now + 60_000L,
                    serverUpdatedAtMillis = 0L
                )
            )
        )
        // Same server version, fresher fetch: accept.
        assertTrue(
            GlobalStatsCache.shouldAcceptStats(
                current,
                current.copy(fetchedAtMillis = now + 60_000L)
            )
        )
    }

    // P3-5: delta maths saturates, never overflows.
    @Test
    fun deltaMathSaturates() {
        val max = DuroodRepository.MAX_COUNT
        assertEquals(
            max,
            DuroodRepository.cappedDeltaFinalCount(
                100L, Long.MAX_VALUE
            )
        )
        assertFalse(
            DuroodRepository.deltaPushWithinCap(
                100L, Long.MAX_VALUE
            )
        )
        assertEquals(
            max,
            DuroodRepository.saturatingDelta(
                Long.MAX_VALUE, Long.MIN_VALUE
            )
        )
        assertEquals(
            -max,
            DuroodRepository.saturatingDelta(
                Long.MIN_VALUE, Long.MAX_VALUE
            )
        )
        assertEquals(
            40L,
            DuroodRepository.saturatingDelta(100L, 60L)
        )
    }

    // P3-7: bubble offset clamps on resize/stage shrink.
    @Test
    fun bubbleOffsetClamp() {
        assertEquals(
            252f,
            FloatingCounterManager.clampBubbleOffsetPx(
                offsetPx = 300f, stagePx = 400f,
                bubblePx = 148f
            ),
            0.001f
        )
        assertEquals(
            0f,
            FloatingCounterManager.clampBubbleOffsetPx(
                offsetPx = -10f, stagePx = 400f,
                bubblePx = 54f
            ),
            0.001f
        )
        assertEquals(
            0f,
            FloatingCounterManager.clampBubbleOffsetPx(
                offsetPx = Float.NaN, stagePx = 400f,
                bubblePx = 54f
            ),
            0.001f
        )
        assertEquals(
            0f,
            FloatingCounterManager.clampBubbleOffsetPx(
                offsetPx = 100f, stagePx = 100f,
                bubblePx = 148f
            ),
            0.001f
        )
    }

    // P3-8: quota claim is atomic and releasable.
    @Test
    fun reminderQuotaClaimAndRelease() = runBlocking {
        ReminderScheduler.resetForTest(context)
        val today = "2026-12-15"
        assertTrue(
            ReminderScheduler.claimSlotToday(context, today, 1)
        )
        // Same slot again: already spent.
        assertFalse(
            ReminderScheduler.claimSlotToday(context, today, 1)
        )
        assertTrue(
            ReminderScheduler.claimSlotToday(context, today, 2)
        )
        // Release slot 1: it may claim again, count
        // never exceeds the day cap.
        ReminderScheduler.releaseSlotClaim(context, today, 1)
        assertTrue(
            ReminderScheduler.claimSlotToday(context, today, 1)
        )
        assertFalse(
            ReminderScheduler.canSendSlotToday(context, today, 1)
        )
        assertFalse(
            ReminderScheduler.canSendSlotToday(context, today, 2)
        )
        ReminderScheduler.resetForTest(context)
    }

    // P3-9: verified write + previous-backup rollback.
    @Test
    fun backupWriterVerifiesAndRollsBack() {
        // Success path.
        var stored = "previous".toByteArray()
        val written = BackupFileWriter.writeVerified(
            bytes = "new-backup".toByteArray(),
            openInput = { ByteArrayInputStream(stored) },
            openOutput = {
                object : ByteArrayOutputStream() {
                    override fun close() {
                        stored = toByteArray()
                        super.close()
                    }
                }
            }
        )
        assertTrue(written is BackupFileWriter.Outcome.Written)
        assertEquals("new-backup", String(stored))

        // Write fails halfway: previous restored.
        stored = "previous".toByteArray()
        var outputCalls = 0
        val rolledBack = BackupFileWriter.writeVerified(
            bytes = "new-backup".toByteArray(),
            openInput = { ByteArrayInputStream(stored) },
            openOutput = {
                outputCalls++
                if (outputCalls == 1) {
                    object : OutputStream() {
                        override fun write(b: Int) {
                            throw IOException("disk full")
                        }
                    }
                } else {
                    object : ByteArrayOutputStream() {
                        override fun close() {
                            stored = toByteArray()
                            super.close()
                        }
                    }
                }
            }
        )
        assertTrue(
            rolledBack is
                BackupFileWriter.Outcome.FailedPreviousRestored
        )
        assertEquals("previous", String(stored))

        // Previous too large to hold + write fails:
        // caller is told it may be damaged.
        val huge = ByteArray(BackupCodec.MAX_BACKUP_BYTES + 1)
        val lost = BackupFileWriter.writeVerified(
            bytes = "new".toByteArray(),
            openInput = { ByteArrayInputStream(huge) },
            openOutput = {
                object : OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("disk full")
                    }
                }
            }
        )
        assertTrue(
            lost is BackupFileWriter.Outcome.FailedPreviousLost
        )
    }
}
