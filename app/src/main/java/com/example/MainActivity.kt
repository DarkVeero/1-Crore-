package com.example

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.announcements.AnnouncementLaunchRequest
import com.example.announcements.AnnouncementNotificationHelper
import com.example.groups.InviteLink
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.ui.AppNavigation
import com.example.ui.auth.extractVerificationOobCode
import com.example.update.UpdateDownloadCompleteReceiver
import com.example.ui.theme.OneCroreTheme
import com.example.ui.theme.ThemePreferenceStore
import com.example.widget.OneCroreWidgetProvider
import com.google.firebase.Firebase
import com.google.firebase.auth.auth

/**
 * Round 9 Area A P3: a widget action is honoured only on the
 * fresh delivery that carried it, for the account signed in at
 * that moment. Reading it on every onCreate replayed the stale
 * intent after recreation, and holding it while signed out let
 * it execute after a later sign-in (possibly another account).
 */
internal fun widgetActionAcceptable(
    isFreshCreate: Boolean,
    isSignedIn: Boolean,
    action: String?
): String? = action?.takeIf { isFreshCreate && isSignedIn }

/**
 * Round 17 Area A P3-5: a pending widget action is bound
 * to the account signed in when it was delivered. The
 * action can sit pending through splash/setup while the
 * account signs out and another signs in — it then
 * executed under the new account (e.g. enabling the
 * floating pill for someone who never tapped the
 * widget). It is honoured only for its bound uid;
 * anything else is dropped, never replayed later.
 */
internal fun widgetActionForUser(
    action: String?,
    boundUserId: String?,
    currentUserId: String?
): String? = action?.takeIf {
    !boundUserId.isNullOrBlank() && boundUserId == currentUserId
}

/**
 * Round 35 Area A F5: onNewIntent assigned the
 * extracted verification code unconditionally, so a
 * widget / announcement / invite intent (no code,
 * extraction null) wiped a still-unconsumed code —
 * unlike the widget, announcement and invite
 * handlers, which only set when present. A new code
 * replaces; no code keeps the pending one. Pure
 * for tests.
 */
internal fun nextPendingVerificationCode(
    current: String?,
    extracted: String?
): String? = extracted ?: current

/**
 * Round 15 Area C (P3-3): an announcement tap is honoured only
 * on the fresh delivery that carried it (cold-start onCreate or
 * onNewIntent), and its extras are consumed either way. Reading
 * the launch intent on every onCreate replayed the tap after a
 * recreation (rotation, theme switch, process restore) — the
 * popup reopened after the user had already dismissed it, the
 * same replay the widget action and invite link already guard
 * against. Generic fallback keys are stripped only from an
 * announcement intent, never from an unrelated launch.
 */
internal fun consumeAnnouncementLaunchRequest(
    intent: Intent?,
    isFreshCreate: Boolean
): AnnouncementLaunchRequest? {
    if (intent == null) return null
    val extras = intent.extras ?: return null
    val isAnnouncementIntent =
        extras.getBoolean(
            AnnouncementNotificationHelper.EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION,
            false
        ) ||
            extras.getString("type")?.trim()
                .equals("announcement", ignoreCase = true) ||
            extras.containsKey(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID
            )
    val request = if (isFreshCreate) {
        AnnouncementNotificationHelper.extractLaunchRequestFromIntent(intent)
    } else {
        null
    }
    if (isAnnouncementIntent || request != null) {
        listOf(
            AnnouncementNotificationHelper.EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_TITLE,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_BODY,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_URL,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_URGENT,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_IMAGE_URL,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_SHOW_ONCE,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_START_AT,
            AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_UPDATED_AT,
            // Raw FCM fallback keys extractLaunchRequestFromIntent
            // also reads — leaving them would replay the tap.
            "type", "announcementId", "announcement_id", "id",
            "title", "body", "message", "gcm.notification.title",
            "gcm.notification.body", "buttonUrl", "url", "link",
            "isUrgent", "urgent", "imageUrl", "showOnce",
            "startAtMillis", "updatedAtMillis"
        ).forEach { intent.removeExtra(it) }
    }
    return request
}

class MainActivity : ComponentActivity() {
    private var pendingVerificationCode by mutableStateOf<String?>(null)
    private var pendingWidgetAction by mutableStateOf<String?>(null)
    // Round 17 Area A P3-5: uid the pending action belongs to.
    private var pendingWidgetActionUserId by mutableStateOf<String?>(null)
    private var pendingAnnouncementRequest by mutableStateOf<AnnouncementLaunchRequest?>(null)
    private var pendingOpenUpdateInstall by mutableStateOf(false)
    private var pendingInviteCode by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            splashScreen.setOnExitAnimationListener { splashScreenView ->
                splashScreenView.remove()
            }
        }
        super.onCreate(savedInstanceState)
        ThemePreferenceStore.reloadFromDevicePrefs(this)
        pendingVerificationCode = extractVerificationOobCode(intent?.data)
        // Round 3 Area A P3: token-verified widget action only.
        // Round 9 Area A P3: fresh create + signed in only (see
        // widgetActionAcceptable), and the extra is consumed
        // from the intent so a recreation cannot replay it.
        consumeWidgetAction(
            intent, isFreshCreate = savedInstanceState == null
        ).let { (action, actionUserId) ->
            pendingWidgetAction = action
            pendingWidgetActionUserId = actionUserId
        }
        pendingAnnouncementRequest = consumeAnnouncementLaunchRequest(
            intent, isFreshCreate = savedInstanceState == null
        )
        pendingOpenUpdateInstall = savedInstanceState == null &&
            intent?.getBooleanExtra(
                UpdateDownloadCompleteReceiver.EXTRA_OPEN_UPDATE_INSTALL, false
            ) == true
        intent?.removeExtra(UpdateDownloadCompleteReceiver.EXTRA_OPEN_UPDATE_INSTALL)
        // Group invite link: persist first (survives sign-in/setup and
        // process death), then hand to navigation for the direct join.
        // Round 4 P3: bind the persisted invite to the signed-in
        // account (blank when signed out — claimed at sign-in)
        // and stamp it for expiry.
        val inviteUid = runCatching { Firebase.auth.currentUser?.uid }
            .getOrNull().orEmpty()
        // Round 6 Area B P3 (intent recreation once): only a
        // FRESH create consumes the launch intent. On recreation
        // (theme switch, rotation, process restore) the same
        // intent re-saved an already-consumed invite and
        // refreshed its expiry, re-joining after the user had
        // left. The persisted pending invite is still peeked.
        if (savedInstanceState == null) {
            InviteLink.extractCodeFromUri(intent?.data?.toString())?.let { code ->
                showKeptInviteNoticeIfNeeded(
                    PendingInviteStore.save(this, code, userId = inviteUid),
                    inviteUid
                )
            }
            intent?.data = null
        }
        pendingInviteCode = PendingInviteStore.peek(this, userId = inviteUid)
        // Fix 323 Item F: the status/nav bars follow the SYSTEM theme —
        // light icons on a dark phone, dark icons on a light phone. The
        // Activity has no uiMode configChanges, so it recreates on a
        // theme switch and this runs fresh.
        val isDarkMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val initialBarStyle = if (isDarkMode) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(
            statusBarStyle = initialBarStyle,
            navigationBarStyle = initialBarStyle
        )
        setContent {
            val activeTheme by ThemePreferenceStore.themeModeFlow(this).collectAsStateWithLifecycle()
            val isDark = isSystemInDarkTheme()
            LaunchedEffect(activeTheme, isDark) {
                val barStyle = if (isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle
                )
            }
            OneCroreTheme(themeMode = activeTheme, darkTheme = isDark) {
                AppNavigation(
                    pendingVerificationCode = pendingVerificationCode,
                    onConsumeVerificationCode = { pendingVerificationCode = null },
                    pendingWidgetAction = pendingWidgetAction,
                    pendingWidgetActionUserId = pendingWidgetActionUserId,
                    onConsumeWidgetAction = {
                        pendingWidgetAction = null
                        pendingWidgetActionUserId = null
                    },
                    pendingAnnouncementRequest = pendingAnnouncementRequest,
                    onConsumeAnnouncementRequest = { pendingAnnouncementRequest = null },
                    pendingOpenUpdateInstall = pendingOpenUpdateInstall,
                    onConsumeOpenUpdateInstall = { pendingOpenUpdateInstall = false },
                    pendingInviteCode = pendingInviteCode,
                    // Pending-invite fix: consuming clears only the
                    // in-memory state (so the effect does not re-fire).
                    // The persisted code is cleared by navigation once
                    // the join succeeds or proves definitively invalid
                    // — a transient failure must keep it for the next
                    // cold start.
                    onConsumeInviteCode = {
                        pendingInviteCode = null
                    }
                )
            }
        }
    }

    /**
     * Round 13 Area B P3: a tapped invite that could not
     * replace another account's bound invite is never lost
     * silently — say so at once, with the code to enter
     * manually. The stored notice is consumed here; if the
     * process died before this ran, AppNavigation consumes
     * and shows it on the next sign-in instead.
     */
    private fun showKeptInviteNoticeIfNeeded(
        result: PendingInviteSaveResult,
        inviteUid: String
    ) {
        if (result != PendingInviteSaveResult.KEPT_OTHER_ACCOUNT) return
        val code = PendingInviteStore.consumeKeptInviteNotice(
            this, userId = inviteUid
        ) ?: return
        Toast.makeText(
            this,
            "Another invite is already waiting for a different " +
                "account on this phone. Enter code $code manually " +
                "in Groups to join this group.",
            Toast.LENGTH_LONG
        ).show()
    }

    /** Returns the accepted action + the uid it is bound
     *  to (P3-5), or null to null. */
    private fun consumeWidgetAction(
        intent: Intent?,
        isFreshCreate: Boolean
    ): Pair<String?, String?> {
        val action = OneCroreWidgetProvider.verifiedWidgetAction(this, intent)
        // Consume either way: the launch intent must never carry
        // a widget action into a later recreation.
        intent?.removeExtra(OneCroreWidgetProvider.EXTRA_WIDGET_ACTION)
        val signedInUid = runCatching {
            Firebase.auth.currentUser?.uid
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val accepted = widgetActionAcceptable(
            isFreshCreate, signedInUid != null, action
        )
        return accepted to signedInUid.takeIf { accepted != null }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Round 35 Area A F5: only a present code
        // overwrites — a widget/announcement intent
        // must not wipe an unconsumed one.
        pendingVerificationCode = nextPendingVerificationCode(
            pendingVerificationCode,
            extractVerificationOobCode(intent.data)
        )
        consumeWidgetAction(intent, isFreshCreate = true)
            .let { (action, actionUserId) ->
                if (action != null) {
                    pendingWidgetAction = action
                    pendingWidgetActionUserId = actionUserId
                }
            }
        consumeAnnouncementLaunchRequest(intent, isFreshCreate = true)
            ?.let { request ->
                pendingAnnouncementRequest = request
            }
        if (intent.getBooleanExtra(
                UpdateDownloadCompleteReceiver.EXTRA_OPEN_UPDATE_INSTALL, false
            )
        ) {
            pendingOpenUpdateInstall = true
        }
        InviteLink.extractCodeFromUri(intent.data?.toString())?.let { code ->
            val inviteUid = runCatching { Firebase.auth.currentUser?.uid }
                .getOrNull().orEmpty()
            showKeptInviteNoticeIfNeeded(
                PendingInviteStore.save(this, code, userId = inviteUid),
                inviteUid
            )
            pendingInviteCode = PendingInviteStore.peek(this, userId = inviteUid)
        }
        intent.data = null
    }
}
