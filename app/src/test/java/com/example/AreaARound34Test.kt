package com.example

import android.content.Context
import android.os.Environment
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.ui.DownloadObservationClaim
import com.example.ui.MainUiState
import com.example.ui.capFeedbackMessage
import com.example.ui.screens.CounterScreen
import com.example.update.AppUpdateInfo
import com.example.update.AppUpdateManager
import com.example.update.DriveVersionJsonUpdateSource
import com.example.update.UpdateDownloadCompleteReceiver
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 34 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound34Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() = runBlocking {
        AppUpdateManager.resetDismissedStateForTest(context)
        AppUpdateManager.setPendingDownloadIdForTest(
            context, null
        )
        Unit
    }

    private fun updateInfo(versionCode: Int) =
        AppUpdateInfo(
            versionCode = versionCode,
            versionName = "v$versionCode",
            downloadUrl = "https://example.com/a.apk",
            changelog = "notes"
        )

    // F1: corrupt update DataStore — every guarded
    // read falls back and every guarded edit is
    // dropped instead of crashing "Later" /
    // "Update now" / the update check; cancellation
    // still propagates. (The guard helpers are the
    // exact wrappers all production edit/data.first
    // sites in AppUpdateManager now run through;
    // only the ForTest seams stay unguarded.)
    @Test
    fun corruptUpdatePrefsGuarded() = runBlocking {
        val read = AppUpdateManager.guardUpdatePrefsRead(
            fallback = -1L
        ) {
            throw IllegalStateException("corrupt store")
        }
        assertEquals(-1L, read)

        var editRan = false
        AppUpdateManager.guardUpdatePrefsEdit {
            editRan = true
            throw IllegalStateException("corrupt store")
        }
        assertTrue(editRan)

        val readCancelled = runCatching {
            AppUpdateManager.guardUpdatePrefsRead(-1L) {
                throw CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(readCancelled is CancellationException)

        val editCancelled = runCatching {
            AppUpdateManager.guardUpdatePrefsEdit {
                throw CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(editCancelled is CancellationException)

        // "Later" on a healthy store still records the
        // dismissal (the guarded edit really writes).
        val now = System.currentTimeMillis()
        AppUpdateManager.markDismissedForLater(
            context, 200, now
        )
        assertFalse(
            AppUpdateManager.shouldAutoShowDialog(
                context, updateInfo(200), now
            )
        )
        Unit
    }

    // F1: cleanup still sweeps stale APKs (and a
    // newer remote still surfaces through
    // applyFetchedRelease, whose cleanup read is
    // guarded — a corrupt store reads as no
    // persisted id, never a throw).
    @Test
    fun cleanupAndApplyFetchedReleaseSurvive() =
        runBlocking {
            val downloadsDir = context.getExternalFilesDir(
                Environment.DIRECTORY_DOWNLOADS
            )!!
            downloadsDir.mkdirs()
            val stale = File(
                downloadsDir, "1crore-update-150.apk"
            ).apply { writeText("stale") }
            val kept = File(
                downloadsDir, "1crore-update-200.apk"
            ).apply { writeText("kept") }
            AppUpdateManager.setPendingDownloadIdForTest(
                context, null
            )

            AppUpdateManager.cleanupStaleUpdateDownloads(
                context, keepVersionCode = 200
            )
            assertFalse(stale.exists())
            assertTrue(kept.exists())

            stale.writeText("stale again")
            val applied = AppUpdateManager
                .applyFetchedRelease(
                    context, 149, updateInfo(200)
                )
            assertEquals(200, applied?.versionCode)
            assertFalse(stale.exists())
            assertTrue(kept.exists())
            // Leave no cached update / APK behind for
            // other tests: a not-newer remote clears
            // the cache and sweeps the kept file.
            assertNull(
                AppUpdateManager.applyFetchedRelease(
                    context, 149, updateInfo(149)
                )
            )
            assertFalse(kept.exists())
            Unit
        }

    // F2: version.json body is capped at 256KB;
    // over-cap reads as a fetch failure (null ->
    // FETCH_FAILED), never a proven no-update.
    @Test
    fun versionJsonBodyCapped() {
        val cap = DriveVersionJsonUpdateSource
            .MAX_VERSION_JSON_BYTES
        assertEquals(256 * 1024, cap)

        val small = """{"versionCode":200}"""
        assertEquals(
            small,
            DriveVersionJsonUpdateSource.readBoundedUtf8(
                ByteArrayInputStream(
                    small.toByteArray(Charsets.UTF_8)
                )
            )
        )
        // Exactly at the cap reads; one byte over
        // is a fetch failure.
        assertNotNull(
            DriveVersionJsonUpdateSource.readBoundedUtf8(
                ByteArrayInputStream(ByteArray(cap))
            )
        )
        assertNull(
            DriveVersionJsonUpdateSource.readBoundedUtf8(
                ByteArrayInputStream(ByteArray(cap + 1))
            )
        )
        // A valid body under the cap still parses.
        val json = DriveVersionJsonUpdateSource
            .readBoundedUtf8(
                ByteArrayInputStream(
                    (
                        """{"versionCode":200,""" +
                            """"versionName":"v200",""" +
                            """"apkUrl":"https://example.com/a.apk"}"""
                        ).toByteArray(Charsets.UTF_8)
                )
            )
        assertEquals(
            200,
            DriveVersionJsonUpdateSource
                .parseVersionJson(json!!)?.versionCode
        )
        // Over-cap -> fetchFromUrl null -> remote
        // null -> FETCH_FAILED classification.
        val classified = AppUpdateManager
            .classifyUpdateCheck(
                remote = null,
                installedVersionCode = 149,
                resolvedUpdate = null
            )
        assertEquals(
            AppUpdateManager.UpdateCheckOutcome
                .FETCH_FAILED,
            classified.outcome
        )
    }

    // F3: main custom-amount at the permanent cap
    // names the cap in the dialog, not "please
    // wait" (the VM cap message sat behind the
    // modal).
    @Test
    fun customAmountAtCapNamesCap() {
        composeTestRule.setContent {
            MaterialTheme {
                CounterScreen(
                    uiState = MainUiState(
                        isLoading = false,
                        todayCount =
                            DuroodRepository.MAX_COUNT,
                        // Round 45: cap notice only for a
                        // proven legit cap row in allDays.
                        allDays = listOf(
                            com.example.data.local.DailyCountEntity(
                                userId = "u1",
                                dateKey = java.time.LocalDate
                                    .now().toString(),
                                count = DuroodRepository.MAX_COUNT,
                                dailyTarget = 2600,
                                lastSyncedCount =
                                    DuroodRepository.MAX_COUNT
                            )
                        )
                    ),
                    onTapPlusOne = {},
                    onAddCustomAmount = { _, _ -> false },
                    onOpenCustomCounters = {},
                    initialShowCustomDialog = true
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("custom_amount_input")
            .performTextInput("500")
        composeTestRule
            .onNodeWithTag("confirm_custom_amount_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            capFeedbackMessage(requested = 1L, added = 0L)!!
        ).assertExists()
        composeTestRule.onNodeWithText(
            "Could not add right now — please wait and try again."
        ).assertDoesNotExist()
        // Dialog (and typed amount) stay open.
        composeTestRule.onNodeWithText("500").assertExists()
    }

    // F4: claim ownership — a stale owner's release
    // (probe miss, superseded job, cancel of an old
    // observation) never frees the live claim.
    @Test
    fun downloadClaimOwnerToken() {
        val claim = DownloadObservationClaim()
        val probeToken = claim.tryClaim()
        assertNotNull(probeToken)
        // A live observation starts during the probe
        // and force-claims.
        val liveToken = claim.claim()
        assertTrue(liveToken != probeToken)
        // Probe misses and releases its own token:
        // the live claim stands.
        assertFalse(claim.release(probeToken!!))
        assertTrue(claim.isClaimed())
        assertNull(claim.tryClaim())
        // Only the owner frees it.
        assertTrue(claim.release(liveToken))
        assertFalse(claim.isClaimed())
        // Double release is a no-op.
        assertFalse(claim.release(liveToken))
        assertNotNull(claim.tryClaim())
    }

    // F5: recheck+post is atomic against
    // cancel-generation+cancel-notification — a
    // cancel landing while the recheck runs cannot
    // slip between recheck and post and leave a
    // resurrected 7001: it runs after the post and
    // retracts it. And once cancelled, the recheck
    // refuses to post at all.
    @Test
    fun installNotificationPostCancelAtomic() {
        val generation =
            AppUpdateManager.beginDownloadGeneration()
        val order = mutableListOf<String>()
        val recheckEntered = CountDownLatch(1)
        val releaseRecheck = CountDownLatch(1)

        val poster = Thread {
            UpdateDownloadCompleteReceiver
                .postInstallNotificationIfCurrent(
                    isCurrent = {
                        recheckEntered.countDown()
                        releaseRecheck.await(
                            5, TimeUnit.SECONDS
                        )
                        !AppUpdateManager
                            .isDownloadGenerationCancelled(
                                generation
                            )
                    },
                    post = {
                        synchronized(order) {
                            order.add("post")
                        }
                    }
                )
        }.apply { isDaemon = true }
        poster.start()
        assertTrue(
            recheckEntered.await(5, TimeUnit.SECONDS)
        )

        val canceller = Thread {
            UpdateDownloadCompleteReceiver
                .cancelGenerationAndInstallNotification(
                    context, generation
                ) {
                    synchronized(order) {
                        order.add("cancel")
                    }
                }
        }.apply { isDaemon = true }
        canceller.start()
        // The cancel block cannot complete while the
        // recheck+post holds the lock.
        canceller.join(300L)
        assertTrue(canceller.isAlive)
        releaseRecheck.countDown()
        poster.join(5_000L)
        canceller.join(5_000L)
        assertFalse(poster.isAlive)
        assertFalse(canceller.isAlive)
        // Post first, retract after — never
        // cancel-then-post (the resurrection).
        assertEquals(listOf("post", "cancel"), order)
        assertTrue(
            AppUpdateManager
                .isDownloadGenerationCancelled(generation)
        )

        // After the cancel, a redelivered broadcast's
        // recheck refuses and nothing posts.
        var posted = false
        val didPost = UpdateDownloadCompleteReceiver
            .postInstallNotificationIfCurrent(
                isCurrent = {
                    !AppUpdateManager
                        .isDownloadGenerationCancelled(
                            generation
                        )
                },
                post = { posted = true }
            )
        assertFalse(didPost)
        assertFalse(posted)
    }
}
