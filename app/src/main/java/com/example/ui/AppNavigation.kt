package com.example.ui

import com.example.capErrorDetailTextOrNull

import android.app.Application
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.RadioButtonChecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementLaunchRequest
import com.example.announcements.AnnouncementOwnerConfig
import com.example.data.DuroodRepository
import com.example.data.local.DailyCountEntity
import com.example.floating.FloatingCounterManager
import com.example.groups.GroupRepository
import com.example.groups.InviteLink
import com.example.groups.PendingInviteStore
import com.example.groups.isInviteCodeForJoinedGroup
import com.example.groups.freshMemberHistoryDays
import com.example.groups.freshPeriodHistories
import com.example.groups.memberHistoryRosterValid
import com.example.ui.auth.AuthFlowStore
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.LinkPasswordScreen
import com.example.ui.auth.VerifyEmailScreen
import com.example.ui.auth.mapFirebaseAuthError
import com.example.ui.auth.mapVerificationActionCodeError
import com.example.ui.auth.reauthenticateWithGoogle
import com.example.ui.auth.signOutUser
import com.example.ui.components.rememberReduceMotion
import com.example.ui.screens.AnimatedLogoLoadingScreen
import com.example.ui.screens.CounterScreen
import com.example.ui.screens.CustomCounterDetailScreen
import com.example.ui.screens.CustomCountersScreen
import com.example.ui.screens.GroupDetailScreen
import com.example.ui.screens.GroupHistoryScreen
import com.example.ui.screens.GroupsHubScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.MemberHistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.MessagesHistoryScreen
import com.example.ui.screens.ScheduledAnnouncementsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SetupScreen
import com.example.ui.screens.SplashScreen
import com.example.ui.screens.SplashSessionGuard
import com.example.ui.screens.StatsScreen
import com.example.ui.theme.AppThemeColors
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthActionCodeException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

private const val ROUTE_CUSTOM_COUNTERS = "custom_counters"
private const val ROUTE_CUSTOM_COUNTER_DETAIL = "custom_counter_detail/{counterId}"
private const val ROUTE_MESSAGES_HISTORY = "messages_history"
private const val ROUTE_SCHEDULED_ANNOUNCEMENTS = "scheduled_announcements"
private const val ROUTE_GROUPS = "groups"
private const val ROUTE_GROUP_DETAIL = "group_detail/{groupId}"
// Fix 313: a member's Durood history inside a group.
private const val ROUTE_GROUP_MEMBER_HISTORY = "group_member_history/{groupId}/{memberId}"
// Fix 321: the GROUP's history (combined + per-member blocks).
private const val ROUTE_GROUP_HISTORY = "group_history/{groupId}"

internal val NESTED_TAB_SUB_ROUTES = listOf(
    ROUTE_MESSAGES_HISTORY,
    ROUTE_SCHEDULED_ANNOUNCEMENTS,
    ROUTE_CUSTOM_COUNTER_DETAIL,
    ROUTE_CUSTOM_COUNTERS,
    ROUTE_GROUP_DETAIL,
    ROUTE_GROUP_MEMBER_HISTORY,
    ROUTE_GROUP_HISTORY,
    ROUTE_GROUPS
)

/**
 * Round 39 Area A F4: verification-link failure
 * wording at this Area A choke point. OrNull +
 * generic fallback — a raw mapper message that
 * is whitespace up to the cap used to cap to a
 * bare ellipsis, assertively spoken with no
 * instruction. The mapper itself (sign-in code)
 * is untouched. Pure for tests.
 */
internal fun verificationFailureMessage(
    error: Exception
): String =
    capErrorDetailTextOrNull(mapFirebaseAuthError(error))
        ?: "Could not verify your email. " +
            "Please try requesting a new " +
            "verification email."

/**
 * Round 24 Area A F2: how a status message is presented.
 * A banner route only CONSUMES the message when the
 * banner actually shows it — in Settings a local notice
 * covers the status (banner = localNotice ?: status), and
 * the old unconditional consume meant leaving Settings
 * never displayed that status anywhere. Covered = WAIT
 * (it shows when the notice clears, or snackbars on
 * leaving). Consumed tracking is by generation, so a
 * same-text replacement is a new message again.
 *
 * Round 25 Area A F3: "shown" must be literally true.
 * The hub/detail banners sat at the top of the scroll
 * content (offscreen from actions below) and the
 * detail spinner branch rendered no banner at all,
 * yet the route alone marked the status consumed.
 * Those banners (and Settings', F4) are now sticky
 * headers rendered whenever their route is composed
 * — spinner branch included — and consumption also
 * waits while popups cannot present (splash/intro
 * covering the route), so consumed = actually shown.
 */
internal enum class StatusPresentation {
    CONSUME_BANNER, SNACKBAR, WAIT
}

internal fun statusPresentation(
    statusHasBanner: Boolean,
    statusShownInBanner: Boolean,
    canPresentPopups: Boolean,
    generation: Long,
    consumedGeneration: Long?
): StatusPresentation = when {
    // Round 25 F3: never consume behind the splash /
    // intro cover — wait until the sticky banner can
    // actually be seen.
    statusHasBanner && statusShownInBanner &&
        canPresentPopups ->
        StatusPresentation.CONSUME_BANNER
    statusHasBanner -> StatusPresentation.WAIT
    !canPresentPopups -> StatusPresentation.WAIT
    generation == consumedGeneration ->
        StatusPresentation.WAIT
    else -> StatusPresentation.SNACKBAR
}

internal data class TabNavigationSpec(
    val route: String,
    val saveStateOnLeave: Boolean = false,
    val restoreStateOnEnter: Boolean = false,
    val launchSingleTop: Boolean = true
)

internal fun resolveRootTabNavigationSpec(targetRoute: String): TabNavigationSpec {
    // Fix 116 (Round 6 U-6-P2-1): save + restore the tab's state, so
    // switching tabs keeps scroll position, dialogs and forms. The old
    // false/false destroyed every tab's state on every switch.
    return TabNavigationSpec(
        route = targetRoute,
        saveStateOnLeave = true,
        restoreStateOnEnter = true,
        launchSingleTop = true
    )
}

// ⌬ (U+2332) as a custom tab icon. This is the Noto Sans Symbols glyph redrawn for
// legibility at 24.dp: the faithful trace read as a solid triangle (paper plane)
// because its outline was thick and its hollow interior + bar vanished at small
// sizes. The outline is thin (2u) in the Noto ⌬ glyph itself, and at the
// 24.dp tab size that reads as a plain paper plane — the bar disappears.
// Settings tab icon is the REAL ⌬ glyph (U+2332), traced contour-for-contour
// from Noto Sans Symbols (fontTools, 29 Nov 21:29 PKT) — NOT an approximation.
// Fix 108: the previous design F (fix 106, thin frame + sharp tip) rendered
// correctly as drawn but still read as a paper plane on the user's phone
// (screenshot 29 Nov 21:22 PKT) — its sharp tip and steep slopes made a
// dart. The real glyph is different in exactly the ways that matter: a
// BLUNT tip (flat vertical edge, not a point), a WIDE flat triangle
// (gentle slopes), a thin 69-unit bar that stops short of the tip, and big
// holes. Side-by-side renders at 24px confirmed the real glyph reads as a
// taper while design F reads as a dart. Contours below are the glyph's own
// (UPM 1000, y flipped, scaled to the 24 viewport with a 0.5 inset):
// outer (51,-44)->(51,640)->(821,314)->(821,282); top hole
// (122,333)->(608,333)->(122,541); bottom hole (122,55)->(610,264)->
// (122,264). The holes wind opposite to the outer contour, so NonZero fill
// cuts them correctly. A font glyph is NOT used: the app font (Inter)
// does not contain U+2332, so a text glyph depends on device font fallback.
// Default size 24.dp, same as the other tabs.
private val TaperIcon: ImageVector = ImageVector.Builder(
    name = "Taper",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f
).addPath(
    pathData = listOf(
        // Outer triangle with a BLUNT tip (flat edge 11.52..12.48) — the
        // real Noto U+2332 outline.
        PathNode.MoveTo(0.5f, 22.22f),
        PathNode.LineTo(0.5f, 1.78f),
        PathNode.LineTo(23.5f, 11.52f),
        PathNode.LineTo(23.5f, 12.48f),
        PathNode.Close,
        // Top hole — big white triangle above the bar.
        PathNode.MoveTo(2.62f, 10.95f),
        PathNode.LineTo(17.14f, 10.95f),
        PathNode.LineTo(2.62f, 4.74f),
        PathNode.Close,
        // Bottom hole — big white triangle below the bar.
        PathNode.MoveTo(2.62f, 19.26f),
        PathNode.LineTo(17.2f, 13.02f),
        PathNode.LineTo(2.62f, 13.02f),
        PathNode.Close
    ),
    pathFillType = PathFillType.NonZero,
    fill = SolidColor(Color.Black)
).build()

internal enum class AppTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    HOME("home", "Home", Icons.Filled.Home, Icons.Outlined.Home),
    COUNTER("counter", "Counter", Icons.Filled.RadioButtonChecked, Icons.Outlined.RadioButtonChecked),
    HISTORY("history", "History", Icons.Filled.History, Icons.Outlined.History),
    STATS("stats", "Stats", Icons.Filled.BarChart, Icons.Outlined.BarChart),
    SETTINGS("settings", "Settings", TaperIcon, TaperIcon)
}

// Settings tab icon is the TaperIcon vector above (clarified ⌬); it is drawn with
// Icon like every other tab so the NavigationBar/Rail tint (selected/unselected)
// applies the same way. No text glyph is used here.
// Internal (not private) so the Round 29 F6 test can
// pin the decorative icon directly.
@Composable
internal fun TabIcon(tab: AppTab, selected: Boolean) {
    Icon(
        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
        // Round 29 Area A F6: decorative — the tab's
        // visible label text is right beside it in both
        // the NavigationBar and the NavigationRail, so
        // TalkBack read "Home, Home". The item itself
        // keeps the label + selected state semantics.
        contentDescription = null
        // Fix 111: user order 01:08 PKT 30 Nov — leave the ⌬ shape as it
        // is, just make the Settings icon SMALLER again (back to the
        // default 24dp, same as the other tabs). The 30dp version from fix
        // 110 looked worse because it was bigger than the rest.
    )
}

/**
 * Round 11 Area A P2-2: the MainViewModel is keyed by uid AND
 * auth-session generation. Keying by uid alone retained the
 * same VM across a same-session sign-out -> re-login (the
 * activity ViewModelStore outlives the composition), so
 * setActiveUserId/init never re-ran: reminders kept refusing
 * under the signed-out marker, the widget stayed stale, and
 * account A's collectors kept syncing under account B.
 */
internal fun mainViewModelSessionKey(userId: String, generation: Int): String =
    "$userId#$generation"

/** True when the signed-in identity actually changed away
 *  from a previous account (sign-out or account switch) —
 *  the retained VM must be cleared and the generation bumped.
 *  A first login (previous == null) has no VM to clear. */
internal fun isAuthSessionChange(previousUid: String?, newUid: String?): Boolean =
    previousUid != null && previousUid != newUid

@Composable
fun AppNavigation(
    auth: FirebaseAuth = Firebase.auth,
    pendingVerificationCode: String? = null,
    onConsumeVerificationCode: () -> Unit = {},
    pendingWidgetAction: String? = null,
    // Round 17 Area A P3-5: uid the pending widget action
    // was delivered under; honoured only for that account.
    pendingWidgetActionUserId: String? = null,
    onConsumeWidgetAction: () -> Unit = {},
    pendingAnnouncementRequest: AnnouncementLaunchRequest? = null,
    onConsumeAnnouncementRequest: () -> Unit = {},
    pendingOpenUpdateInstall: Boolean = false,
    onConsumeOpenUpdateInstall: () -> Unit = {},
    pendingInviteCode: String? = null,
    onConsumeInviteCode: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var showSplash by rememberSaveable {
        mutableStateOf(!SplashSessionGuard.hasPlayedColdStartSplash)
    }
    var currentUser by remember { mutableStateOf(auth.currentUser) }
    var authRefreshTick by remember { mutableIntStateOf(0) }
    var skippedLinkPromptForUid by remember { mutableStateOf<String?>(null) }
    var verificationErrorMessage by remember { mutableStateOf<String?>(null) }
    val reduceMotion = rememberReduceMotion()
    // Round 11 Area A P2-2: auth-session generation + retained
    // VM clearing (see mainViewModelSessionKey). The activity
    // store holds only MainViewModel, so clearing it on
    // sign-out / account switch stops the old account's
    // collectors (sync/theme/groups/conflicts) for good.
    // Round 12 Area A P2-1: rememberSaveable, not remember —
    // rotation recreates the activity but retains the VM
    // store; a plain remember reset the generation to 0, the
    // session key changed, and a DUPLICATE MainViewModel was
    // created beside the retained one (two sync/group
    // collectors). lastAuthUid must survive too, or the
    // re-registered listener compared against the current
    // uid and missed a sign-out that landed while rotated.
    var authSessionGeneration by rememberSaveable { mutableIntStateOf(0) }
    var lastAuthUid by rememberSaveable { mutableStateOf(auth.currentUser?.uid) }
    val viewModelStoreOwner = LocalViewModelStoreOwner.current

    DisposableEffect(auth, viewModelStoreOwner) {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            val updated = firebaseAuth.currentUser
            if (isAuthSessionChange(lastAuthUid, updated?.uid)) {
                authSessionGeneration++
                // Round 16 Area A P1-1: clearing here is
                // safe even when this auth change IS the
                // account deletion landing — the delete
                // coroutine + sign-out handoff run in a
                // non-VM scope (MainViewModel
                // .accountDeleteScope) and the repository
                // Auth-delete phase is NonCancellable, so
                // the local wipe and guard release finish
                // after this clear instead of being
                // cancelled by it.
                runCatching { viewModelStoreOwner?.viewModelStore?.clear() }
            }
            lastAuthUid = updated?.uid
            if (updated == null) {
                skippedLinkPromptForUid = null
            }
            currentUser = updated
            authRefreshTick++
        }
        auth.addAuthStateListener(listener)
        onDispose {
            auth.removeAuthStateListener(listener)
        }
    }

    val user = remember(currentUser, authRefreshTick) { auth.currentUser }

    val hasPasswordLinked = remember(user, authRefreshTick) {
        user?.providerData?.any { it.providerId == EmailAuthProvider.PROVIDER_ID } == true
    }
    val isGoogleSignedIn = remember(user, authRefreshTick) {
        user?.providerData?.any { it.providerId == GoogleAuthProvider.PROVIDER_ID } == true
    }

    // Round 8 Share S2 (pending invite re-peek on sign-in):
    // MainActivity peeks the persisted invite ONCE at create,
    // under whoever was signed in then. A code bound to
    // account A was hidden from a signed-out / account-B
    // peek, and signing in as A in the same session never
    // re-peeked — the owed join waited for a cold restart.
    // Re-peek whenever a verified account arrives; the
    // join effect in MainTabScaffold re-validates binding +
    // expiry before joining, and consuming clears both the
    // local copy and MainActivity's.
    var effectivePendingInviteCode by remember {
        mutableStateOf(pendingInviteCode)
    }
    LaunchedEffect(pendingInviteCode) {
        if (pendingInviteCode != null) {
            effectivePendingInviteCode = pendingInviteCode
        }
    }
    LaunchedEffect(user?.uid, user?.isEmailVerified, isGoogleSignedIn) {
        val uid = user?.uid ?: return@LaunchedEffect
        if (!user.isEmailVerified && !isGoogleSignedIn) {
            return@LaunchedEffect
        }
        PendingInviteStore.peek(context, userId = uid)?.let { code ->
            effectivePendingInviteCode = code
        }
        // Round 13 Area B P3: a tapped invite kept behind
        // another account's bound invite surfaces here if
        // MainActivity's immediate toast never ran (process
        // death between save and toast) — never silent.
        PendingInviteStore.consumeKeptInviteNotice(
            context, userId = uid
        )?.let { code ->
            Toast.makeText(
                context,
                "Another invite is already waiting for a different " +
                    "account on this phone. Enter code $code manually " +
                    "in Groups to join this group.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // If a verification App Link arrives while signed out or already verified, apply and consume cleanly
    LaunchedEffect(pendingVerificationCode, user?.uid, user?.isEmailVerified, isGoogleSignedIn) {
        val code = pendingVerificationCode ?: run {
            verificationErrorMessage = null
            return@LaunchedEffect
        }
        val needsVerifyScreen = user != null && !user.isEmailVerified && !isGoogleSignedIn
        if (!needsVerifyScreen) {
            verificationErrorMessage = null
            var verified = false
            try {
                auth.applyActionCode(code).await()
                val signedInUser = auth.currentUser
                if (signedInUser != null) {
                    signedInUser.reload().await()
                    currentUser = auth.currentUser
                    authRefreshTick++
                    verified = auth.currentUser?.isEmailVerified == true
                    if (!verified) {
                        verificationErrorMessage =
                            "Email not verified yet — please check your inbox and tap the verification link."
                    }
                } else {
                    verified = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FirebaseAuthActionCodeException) {
                verificationErrorMessage = mapVerificationActionCodeError(e)
            } catch (e: Exception) {
                // Round 38 Area A F1: cap at this Area A
                // choke point — the mapper's fallback arm
                // returns the raw exception message whole,
                // and it rendered entire in the snackbar /
                // auth-screen error. The mapper itself
                // (sign-in code) is untouched.
                verificationErrorMessage =
                    verificationFailureMessage(e)
            } finally {
                if (verified) {
                    verificationErrorMessage = null
                    onConsumeVerificationCode()
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Compose the underlying destination immediately so if the user is already signed in at cold start,
        // MainViewModel loads Room/Firestore data in parallel during the single 1.35s splash animation.
        if (user == null) {
            if (!showSplash) {
                AuthScreen(
                    onAuthChanged = {
                        currentUser = auth.currentUser
                        authRefreshTick++
                    },
                    externalErrorMessage = verificationErrorMessage
                )
            }
        } else if (!user.isEmailVerified && !isGoogleSignedIn) {
            if (!showSplash) {
                VerifyEmailScreen(
                    email = user.email.orEmpty(),
                    pendingActionCode = pendingVerificationCode,
                    onConsumeActionCode = onConsumeVerificationCode,
                    onVerified = {
                        AuthFlowStore.markFreshLogin(user.uid)
                        currentUser = auth.currentUser
                        authRefreshTick++
                    },
                    // Round 1 A-P2-1: sign-out cleanup (floating button,
                    // widget user, reminders) now lives inside signOutUser.
                    onSignOut = {
                        signOutUser(
                            context = context,
                            credentialManager = credentialManager,
                            scope = scope,
                            onSignOutComplete = {
                                currentUser = null
                                authRefreshTick++
                            }
                        )
                    }
                )
            }
        } else {
            val uid = user.uid
            val fallbackName = AuthFlowStore.getSignupDisplayName(context, uid)
                ?: user.displayName?.takeIf { it.isNotBlank() }
                ?: user.email?.substringBefore("@")
                ?: "Friend"
            val accountCreatedAtMillis = user.metadata?.creationTimestamp ?: 0L
            key(uid, authSessionGeneration) {
                AuthenticatedAppRoot(
                    currentUserId = uid,
                    authSessionGeneration = authSessionGeneration,
                    userEmail = user.email.orEmpty(),
                    fallbackDisplayName = fallbackName,
                    accountCreatedAtMillis = accountCreatedAtMillis,
                    hasPasswordLinked = hasPasswordLinked,
                    isGoogleSignedIn = isGoogleSignedIn,
                    skippedLinkPromptForUid = skippedLinkPromptForUid,
                    canPresentPopups = !showSplash,
                    pendingWidgetAction = pendingWidgetAction,
                    pendingWidgetActionUserId = pendingWidgetActionUserId,
                    onConsumeWidgetAction = onConsumeWidgetAction,
                    pendingAnnouncementRequest = pendingAnnouncementRequest,
                    onConsumeAnnouncementRequest = onConsumeAnnouncementRequest,
                    pendingOpenUpdateInstall = pendingOpenUpdateInstall,
                    onConsumeOpenUpdateInstall = onConsumeOpenUpdateInstall,
                    pendingInviteCode = effectivePendingInviteCode,
                    onConsumeInviteCode = {
                        effectivePendingInviteCode = null
                        onConsumeInviteCode()
                    },
                    externalStatusMessage = verificationErrorMessage,
                    onClearExternalStatusMessage = { verificationErrorMessage = null },
                    onPasswordLinked = {
                        currentUser = auth.currentUser
                        authRefreshTick++
                    },
                    onSkipLinkPassword = {
                        skippedLinkPromptForUid = uid
                    },
                    // Round 1 A-P2-1: sign-out cleanup (floating button,
                    // widget user, reminders) now lives inside signOutUser.
                    onSignOut = {
                        signOutUser(
                            context = context,
                            credentialManager = credentialManager,
                            scope = scope,
                            onSignOutComplete = {
                                currentUser = null
                                authRefreshTick++
                            }
                        )
                    }
                )
            }
        }

        if (showSplash) {
            SplashScreen(
                onFinished = {
                    SplashSessionGuard.markPlayed()
                    showSplash = false
                }
            )
        }
    }
}

@Composable
private fun AuthenticatedAppRoot(
    currentUserId: String,
    authSessionGeneration: Int = 0,
    userEmail: String,
    fallbackDisplayName: String,
    accountCreatedAtMillis: Long,
    hasPasswordLinked: Boolean,
    isGoogleSignedIn: Boolean,
    skippedLinkPromptForUid: String?,
    canPresentPopups: Boolean,
    pendingWidgetAction: String?,
    pendingWidgetActionUserId: String? = null,
    onConsumeWidgetAction: () -> Unit,
    pendingAnnouncementRequest: AnnouncementLaunchRequest?,
    onConsumeAnnouncementRequest: () -> Unit,
    pendingOpenUpdateInstall: Boolean = false,
    onConsumeOpenUpdateInstall: () -> Unit = {},
    pendingInviteCode: String? = null,
    onConsumeInviteCode: () -> Unit = {},
    externalStatusMessage: String? = null,
    onClearExternalStatusMessage: () -> Unit = {},
    onPasswordLinked: () -> Unit,
    onSkipLinkPassword: () -> Unit,
    onSignOut: () -> Unit
) {
    val context = LocalContext.current
    // Round 17 Area A P3-5: drop a pending widget action
    // bound to another account instead of executing it
    // under this one (see widgetActionForUser).
    val boundPendingWidgetAction = com.example.widgetActionForUser(
        pendingWidgetAction, pendingWidgetActionUserId, currentUserId
    )
    LaunchedEffect(pendingWidgetAction, pendingWidgetActionUserId, currentUserId) {
        if (pendingWidgetAction != null &&
            boundPendingWidgetAction == null
        ) {
            onConsumeWidgetAction()
        }
    }
    // Round 11 Area A P2-2: clear the signed-out marker and
    // refresh the widget on every login, even if a VM somehow
    // survived — reminders/widget must never keep refusing
    // under the previous session's marker. (Sign-in code
    // itself is untouched; this is navigation lifecycle.)
    LaunchedEffect(currentUserId, authSessionGeneration) {
        WidgetAndFloatingBridge.setActiveUserId(context, currentUserId)
        runCatching {
            WidgetAndFloatingBridge.refreshWidgetsFromDatabaseAsync(context)
        }
    }
    val viewModel: MainViewModel = viewModel(
        key = mainViewModelSessionKey(currentUserId, authSessionGeneration),
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) as Application
                MainViewModel(
                    repository = DuroodRepository(app),
                    currentUserId = currentUserId,
                    fallbackDisplayName = fallbackDisplayName,
                    accountCreatedAtMillis = accountCreatedAtMillis,
                    appContext = app,
                    isEmailSignInProvider = hasPasswordLinked,
                    isGoogleSignedInProvider = isGoogleSignedIn
                )
            }
        }
    )

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refreshCurrentDate()
                    viewModel.ensureRemindersScheduled()
                    viewModel.onResumeInstallCheck()
                    viewModel.refreshGlobalStats()
                    viewModel.refreshAnnouncements()
                    viewModel.refreshAnnouncementHistory()
                    if (viewModel.isGroupDetailOpen()) {
                        viewModel.refreshOpenGroupDetailNow()
                    }
                    FloatingCounterManager.onHostResumeCheckPermission(context)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    viewModel.onAppPaused()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val reduceMotion = rememberReduceMotion()
    val destination = resolvePostLoginDestination(
        isLoading = uiState.isLoading,
        hasOfflineLoadError = uiState.initialLoadOfflineError,
        hasExistingSetupOrData = uiState.hasExistingDataOrSetup,
        isEmailSignIn = viewModel.isEmailSignInSession(),
        isGoogleSignedIn = isGoogleSignedIn,
        hasPasswordLinked = hasPasswordLinked,
        hasSkippedBackupPasswordPrompt = skippedLinkPromptForUid == currentUserId
    )
    var postSignupIntroActive by rememberSaveable(currentUserId) {
        mutableStateOf(AuthFlowStore.isNewEmailSignup(context, currentUserId))
    }
    var postSignupIntroCompleted by rememberSaveable(currentUserId) {
        mutableStateOf(false)
    }

    LaunchedEffect(destination, postSignupIntroCompleted) {
        if (!postSignupIntroCompleted &&
            !postSignupIntroActive &&
            (destination == PostLoginDestination.SETUP || destination == PostLoginDestination.LINK_BACKUP_PASSWORD)
        ) {
            postSignupIntroActive = true
        }
    }

    val holdForPostSignupIntro = postSignupIntroActive &&
        !postSignupIntroCompleted &&
        destination != PostLoginDestination.OFFLINE_LOAD_ERROR
    val showLoadingOrPostSignupOverlay =
        destination != PostLoginDestination.OFFLINE_LOAD_ERROR &&
            (destination == PostLoginDestination.LOGO_LOADING || holdForPostSignupIntro)

    Box(modifier = Modifier.fillMaxSize()) {
        if (destination != PostLoginDestination.LOGO_LOADING) {
            Crossfade(
                targetState = destination,
                animationSpec = tween(durationMillis = if (reduceMotion) 0 else 220, easing = FastOutSlowInEasing),
                label = "post_login_destination_transition"
            ) { targetDestination ->
                when (targetDestination) {
                    PostLoginDestination.LOGO_LOADING -> Unit

                    PostLoginDestination.OFFLINE_LOAD_ERROR -> {
                        AnimatedLogoLoadingScreen(
                            offlineErrorMessage = "Couldn't load your data — check internet",
                            onRetry = { viewModel.retryInitialLoad() },
                            onSwitchAccount = onSignOut
                        )
                    }

                    PostLoginDestination.LINK_BACKUP_PASSWORD -> {
                        LinkPasswordScreen(
                            email = userEmail,
                            onLinked = onPasswordLinked,
                            onSkip = onSkipLinkPassword,
                            onSignOut = onSignOut
                        )
                    }

                    PostLoginDestination.SETUP -> {
                        // Round 41 Area A F2: bounded seed —
                        // a corrupt mega profile/signup/
                        // Firebase name was fed whole into
                        // SetupScreen state and trim-scanned
                        // on every recomposition. Each
                        // candidate is judged through the
                        // bounded display cap (blank-within-
                        // cap falls through, as before);
                        // sign-in itself is untouched.
                        val initialSetupName =
                            capErrorDetailTextOrNull(
                                uiState.profile?.displayName,
                                com.example.MAX_DISPLAY_NAME_CHARS
                            ) ?: capErrorDetailTextOrNull(
                                AuthFlowStore.getSignupDisplayName(
                                    context, currentUserId
                                ),
                                com.example.MAX_DISPLAY_NAME_CHARS
                            ) ?: com.example.boundedNameForDisplay(
                                fallbackDisplayName, "Friend"
                            )
                        SetupScreen(
                            initialName = initialSetupName,
                            initialDailyTarget = uiState.dailyTarget,
                            onCompleteSetup = { name, dailyTarget ->
                                viewModel.onCompleteSetup(name, dailyTarget)
                            }
                        )
                    }

                    PostLoginDestination.HOME -> {
                        MainTabScaffold(
                            viewModel = viewModel,
                            uiState = uiState,
                            userEmail = userEmail,
                            canPresentPopups = canPresentPopups && !holdForPostSignupIntro,
                            pendingWidgetAction = boundPendingWidgetAction,
                            onConsumeWidgetAction = onConsumeWidgetAction,
                            pendingAnnouncementRequest = pendingAnnouncementRequest,
                            onConsumeAnnouncementRequest = onConsumeAnnouncementRequest,
                            pendingOpenUpdateInstall = pendingOpenUpdateInstall,
                            onConsumeOpenUpdateInstall = onConsumeOpenUpdateInstall,
                            pendingInviteCode = pendingInviteCode,
                            onConsumeInviteCode = onConsumeInviteCode,
                            externalStatusMessage = externalStatusMessage,
                            onClearExternalStatusMessage = onClearExternalStatusMessage
                        )
                    }
                }
            }
        }

        if (showLoadingOrPostSignupOverlay) {
            AnimatedLogoLoadingScreen(
                playPostSignupIntro = holdForPostSignupIntro,
                onPostSignupIntroFinished = {
                    postSignupIntroCompleted = true
                    postSignupIntroActive = false
                }
            )
        }
    }
}

// Fix 106 (user order 29 Nov 20:25 PKT): swipe left/right anywhere on a
// root tab to move to the next/previous tab — Home ↔ Counter ↔ History ↔
// Stats ↔ Settings, forward and backward. Only on the 5 root tabs:
// nested screens (groups, counter detail, messages history, scheduled
// announcements) never swipe. No wrap-around at the ends — swiping left
// on Settings or right on Home does nothing. Threshold 64.dp so a small
// accidental drag does nothing. No horizontal scrolling exists inside
// any tab screen (verified by grep), so this cannot fight an inner
// horizontal gesture, and vertical scrolling is untouched — the detector
// only consumes horizontal drags.
// Fix 127c (repair): WindowInsets.isImeVisible is an experimental layout
// API — Fix 122 added the read without the opt-in, so the build has failed
// on this line ever since (the "green" runs for 122–126 all built the old
// Fix 113 commit, so the break was never caught until the 127 run).
@OptIn(ExperimentalLayoutApi::class)
private fun Modifier.tabSwipeToNavigate(
    currentRoute: String,
    navigateToTab: (String) -> Unit
): Modifier = composed {
    val density = LocalDensity.current
    val thresholdPx = with(density) { 64.dp.toPx() }
    val tabs = AppTab.entries
    val currentIndex = tabs.indexOfFirst { it.route == currentRoute }
    // Fix 122 (Round 7 U-P3-8): the detector used to swallow horizontal
    // drags even while the user was typing in a text field (cursor moves,
    // text selection). When the keyboard is up, the swipe is off — the
    // key includes imeVisible so the detector re-registers as the
    // keyboard opens and closes.
    val imeVisible = WindowInsets.isImeVisible
    pointerInput(currentRoute, imeVisible) {
        if (imeVisible) return@pointerInput
        if (currentIndex < 0) return@pointerInput
        var totalDrag = 0f
        detectHorizontalDragGestures(
            onDragStart = { totalDrag = 0f },
            onDragEnd = {
                when {
                    totalDrag < -thresholdPx && currentIndex < tabs.lastIndex ->
                        navigateToTab(tabs[currentIndex + 1].route)
                    totalDrag > thresholdPx && currentIndex > 0 ->
                        navigateToTab(tabs[currentIndex - 1].route)
                }
                totalDrag = 0f
            },
            onDragCancel = { totalDrag = 0f },
            onHorizontalDrag = { _, dragAmount -> totalDrag += dragAmount }
        )
    }
}

/**
 * Round 31 Area A F1: an update-tray tap is acted on
 * once the APK is ready OR the check has settled
 * without one (stale tap). Either way the user lands
 * on Home first — the dialog lives there. Pure for
 * tests.
 */
internal fun updateInstallTapSettled(
    ready: Boolean,
    checkSettled: Boolean
): Boolean = ready || checkSettled

@Composable
internal fun MainTabScaffold(
    viewModel: MainViewModel,
    uiState: MainUiState,
    userEmail: String = "",
    canPresentPopups: Boolean = true,
    pendingWidgetAction: String? = null,
    onConsumeWidgetAction: () -> Unit = {},
    pendingAnnouncementRequest: AnnouncementLaunchRequest? = null,
    onConsumeAnnouncementRequest: () -> Unit = {},
    pendingOpenUpdateInstall: Boolean = false,
    onConsumeOpenUpdateInstall: () -> Unit = {},
    pendingInviteCode: String? = null,
    onConsumeInviteCode: () -> Unit = {},
    externalStatusMessage: String? = null,
    onClearExternalStatusMessage: () -> Unit = {}
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: AppTab.HOME.route
    val reduceMotion = rememberReduceMotion()
    val animDuration = if (reduceMotion) 0 else 200
    var openCustomAmountOnHomeLaunch by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    val isCustomCountersRoute = currentRoute == ROUTE_CUSTOM_COUNTERS ||
        currentRoute.startsWith("custom_counter_detail")
    val isGroupsRoute = currentRoute == ROUTE_GROUPS ||
        currentRoute.startsWith("group_detail") ||
        currentRoute.startsWith("group_member_history") ||
        // Round 10 Area B P3-11: group history is a groups
        // route too (banner/status + tab state).
        currentRoute.startsWith("group_history")
    val isMessagesHistoryRoute = currentRoute == ROUTE_MESSAGES_HISTORY

    fun navigateToTab(route: String) {
        val spec = resolveRootTabNavigationSpec(route)
        // Fix 116 (Round 6 U-6-P2-1): clear the NESTED routes only, so a
        // nested screen never lingers across a tab switch. The old sweep
        // also cleared every ROOT tab's back stack, which destroyed the
        // state saveState/restoreState had just preserved.
        NESTED_TAB_SUB_ROUTES.forEach { nestedRoute ->
            navController.clearBackStack(nestedRoute)
        }
        // Cluster A fix (bottom tab must open its ROOT page):
        // clearBackStack only drops SAVED state, and the saved
        // stack for a tab is keyed by the TAB route, not the
        // nested one — so History -> Messages -> Stats saved
        // [history, messages] under "history" (popUpTo
        // saveState) and the next History tap restored
        // Messages. Pop any live nested entries back to
        // their root tab WITHOUT saving first, so the
        // saveState below only ever saves a root entry
        // (scroll/form state kept, Fix 116) and restoreState
        // can only land on the root page. Re-tapping the
        // current tab from a nested screen likewise lands
        // on its root.
        val rootRoutes = AppTab.entries.map { it.route }.toSet()
        while (true) {
            val topRoute =
                navController.currentDestination?.route ?: break
            if (topRoute in rootRoutes) break
            if (!navController.popBackStack()) break
        }

        if (route == AppTab.HOME.route) {
            val popped = navController.popBackStack(AppTab.HOME.route, inclusive = false)
            if (!popped &&
                navController.currentDestination?.route != AppTab.HOME.route
            ) {
                navController.navigate(spec.route) {
                    popUpTo(navController.graph.findStartDestination().id) {
                        inclusive = true
                        saveState = spec.saveStateOnLeave
                    }
                    launchSingleTop = spec.launchSingleTop
                    restoreState = spec.restoreStateOnEnter
                }
            }
            return
        }

        // Judge by the live destination, not the composed
        // currentRoute: the nested pop above may have just
        // landed on the target root (re-tap from nested).
        if (navController.currentDestination?.route == spec.route) {
            return
        }

        navController.navigate(spec.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                inclusive = false
                saveState = spec.saveStateOnLeave
            }
            launchSingleTop = spec.launchSingleTop
            restoreState = spec.restoreStateOnEnter
        }
    }

    LaunchedEffect(pendingWidgetAction) {
        when (pendingWidgetAction) {
            OneCroreWidgetProvider.ACTION_WIDGET_OPEN_COUNTER -> {
                openCustomAmountOnHomeLaunch = false
                navigateToTab(AppTab.COUNTER.route)
                onConsumeWidgetAction()
            }

            OneCroreWidgetProvider.ACTION_WIDGET_ADD_CUSTOM -> {
                openCustomAmountOnHomeLaunch = true
                navigateToTab(AppTab.HOME.route)
                onConsumeWidgetAction()
            }

            OneCroreWidgetProvider.ACTION_WIDGET_ENABLE_FLOATING -> {
                FloatingCounterManager.requestEnableFloatingButton(context)
                onConsumeWidgetAction()
            }
        }
    }

    LaunchedEffect(pendingAnnouncementRequest) {
        val request = pendingAnnouncementRequest ?: return@LaunchedEffect
        navigateToTab(AppTab.HOME.route)
        viewModel.openAnnouncementFromNotification(request)
        onConsumeAnnouncementRequest()
    }

    // Group invite LINK (owner order 15 Dec 2026): code arrived by deep
    // link (persisted across sign-in/setup) -> join directly with the
    // exact manual-join logic, then open the joined group.
    // Round 10 Area B P3-9: the clipboard prompt waits for
    // the pending-invite join to settle, then runs — the old
    // LaunchedEffect(Unit) returned once when a pending code
    // existed and suppressed the prompt for the whole cold
    // start. A code that joined (or proved invalid) never
    // prompts again from the clipboard.
    var pendingInviteJoinInFlight by remember { mutableStateOf(false) }
    var settledInviteCode by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingInviteCode) {
        val code = pendingInviteCode ?: return@LaunchedEffect
        // Clear only the in-memory state here. The persisted code
        // survives a transient failure (offline / group limit) and
        // retries on the next cold start; it is cleared on success or
        // a definitive invalid code.
        onConsumeInviteCode()
        // Round 4 P3: re-validate expiry + account binding at join
        // time — the account that reaches Home may not be the one
        // the link was tapped under, and the code may have aged
        // out while setup was pending.
        val joinUid = runCatching { Firebase.auth.currentUser?.uid }
            .getOrNull().orEmpty()
        if (PendingInviteStore.peek(context, userId = joinUid) != code) {
            return@LaunchedEffect
        }
        // Owner rule (16 Dec 2026): already a member of this
        // code's group — handled for good. Clear the pending
        // invite and persist handled instead of re-joining /
        // re-prompting on every app open. An explicit manual
        // code entry still joins if they later leave. The tap
        // itself still opens the group — a silent no-op read
        // as a dead link.
        val joinedGroup = runCatching {
            GroupRepository.getGroupsForUser(context, joinUid)
                .firstOrNull { isInviteCodeForJoinedGroup(code, listOf(it.inviteCode)) }
        }.getOrNull()
        if (joinedGroup != null) {
            settledInviteCode = code
            PendingInviteStore.clear(context, code, userId = joinUid)
            PendingInviteStore.markInviteHandled(context, code, userId = joinUid)
            navController.navigate("group_detail/${joinedGroup.id}") {
                launchSingleTop = true
            }
            return@LaunchedEffect
        }
        pendingInviteJoinInFlight = true
        viewModel.onJoinGroupByCode(
            code,
            onJoined = { joined ->
                pendingInviteJoinInFlight = false
                settledInviteCode = code
                PendingInviteStore.clear(context, code, userId = joinUid)
                // Handled once = never prompt again for this
                // code (the clipboard may still hold the link).
                PendingInviteStore.markInviteHandled(context, code, userId = joinUid)
                // Round 17 Area B P3-2: launchSingleTop —
                // a duplicate join callback (link tap +
                // clipboard prompt / recomposition) stacked
                // two detail screens for the same group;
                // Back then landed on the same group again.
                navController.navigate("group_detail/${joined.id}") {
                    launchSingleTop = true
                }
            },
            onJoinFailed = { err ->
                pendingInviteJoinInFlight = false
                // Owner order 20 Dec 2026: ek dafa ke baad dobara
                // nahi. Transient/limit fail par bhi pending invite
                // settle ho jata hai — warna har cold start par
                // auto-join + error repeat hota tha. Fresh link tap
                // ya manual code se join phir bhi ho sakta hai.
                settledInviteCode = code
                PendingInviteStore.clear(context, code, userId = joinUid)
                PendingInviteStore.markInviteHandled(context, code, userId = joinUid)
            }
        )
    }

    // Deferred join after install: the landing page copies the invite
    // link when Download is tapped. Once per cold start, if the
    // clipboard holds exactly an invite link / bare code (and the user
    // has not dismissed that code), ASK before joining — never silent.
    var clipboardInviteCode by remember { mutableStateOf<String?>(null) }
    var clipboardChecked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pendingInviteCode, pendingInviteJoinInFlight) {
        if (clipboardChecked || pendingInviteCode != null ||
            pendingInviteJoinInFlight
        ) {
            return@LaunchedEffect
        }
        clipboardChecked = true
        val clipText = runCatching {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            // Round 38 Area B F5: bound before scanning
            // the clipboard — an exact invite link/code
            // is short; a mega-clip is never scanned on
            // cold start.
            // Round 39 Area B N6: text-backed items ONLY,
            // never coerceToText — a null-text URI/HTML/
            // intent item coerced unbounded before the
            // length bound ever saw it. The landing
            // page copies plain text.
            clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.let { item ->
                    InviteLink.boundedClipboardInviteText(item.text)
                }
        }.getOrNull()
        val code = InviteLink.extractCodeFromClipboardText(clipText)
        // Round 6 P3: dismissal is per account with expiry.
        val clipboardUid = runCatching { Firebase.auth.currentUser?.uid }
            .getOrNull().orEmpty()
        if (code != null && code != settledInviteCode) {
            // Owner rule (16 Dec 2026): prompt ONCE per code,
            // ever. Already handled (joined / dismissed /
            // already member on an earlier open), dismissed
            // before this rule existed, or already a member
            // of this code's group (e.g. the link was copied
            // to share it) — persist handled and never prompt
            // again. Membership is read from the local group
            // registry, not uiState, which may not be loaded
            // yet on cold start.
            val alreadyMember = runCatching {
                isInviteCodeForJoinedGroup(
                    code,
                    GroupRepository.getGroupsForUser(context, clipboardUid)
                        .map { it.inviteCode }
                )
            }.getOrDefault(false)
            if (alreadyMember ||
                PendingInviteStore.isInviteHandled(context, code, userId = clipboardUid) ||
                PendingInviteStore.isClipboardDismissed(context, code, userId = clipboardUid)
            ) {
                PendingInviteStore.markInviteHandled(context, code, userId = clipboardUid)
            } else {
                // Owner order 20 Dec 2026: prompt dikha = handled.
                // App kill / transient fail ke baad bhi ye prompt
                // dobara nahi aayega; Join is ek dafa mein hi hai,
                // baad mein manual code/link tap chalega.
                PendingInviteStore.markClipboardDismissed(context, code, userId = clipboardUid)
                PendingInviteStore.markInviteHandled(context, code, userId = clipboardUid)
                clipboardInviteCode = code
            }
        }
    }
    clipboardInviteCode?.let { code ->
        val clipboardUid = runCatching { Firebase.auth.currentUser?.uid }
            .getOrNull().orEmpty()
        AlertDialog(
            onDismissRequest = {
                PendingInviteStore.markClipboardDismissed(context, code, userId = clipboardUid)
                PendingInviteStore.markInviteHandled(context, code, userId = clipboardUid)
                clipboardInviteCode = null
            },
            title = { Text("Join group?") },
            text = { Text("You opened an invite link for code $code. Join this group?") },
            confirmButton = {
                TextButton(onClick = {
                    clipboardInviteCode = null
                    viewModel.onJoinGroupByCode(
                        code,
                        onJoined = { joined ->
                            // Never ask again for this code on later
                            // cold starts (owner order 20 Dec 2026:
                            // prompt dikha = handled, fail par bhi).
                            PendingInviteStore.markClipboardDismissed(context, code, userId = clipboardUid)
                            PendingInviteStore.markInviteHandled(context, code, userId = clipboardUid)
                            navController.navigate("group_detail/${joined.id}") {
                                launchSingleTop = true
                            }
                        },
                        onJoinFailed = {
                            PendingInviteStore.markClipboardDismissed(context, code, userId = clipboardUid)
                            PendingInviteStore.markInviteHandled(context, code, userId = clipboardUid)
                        }
                    )
                }) { Text("Join") }
            },
            dismissButton = {
                TextButton(onClick = {
                    PendingInviteStore.markClipboardDismissed(context, code, userId = clipboardUid)
                    PendingInviteStore.markInviteHandled(context, code, userId = clipboardUid)
                    clipboardInviteCode = null
                }) { Text("Not now") }
            }
        )
    }

    // Round 1 U-P2-2: the user tapped the "Update download complete"
    // notification (app was closed when the download finished). Open the
    // install dialog once the downloaded APK is confirmed ready; if the
    // update check settles without a ready APK, drop the request so it
    // never pops a dialog for a later update.
    LaunchedEffect(pendingOpenUpdateInstall, uiState.pendingApkInstallReady, uiState.isUpdateCheckSettled) {
        if (!pendingOpenUpdateInstall) return@LaunchedEffect
        if (!updateInstallTapSettled(
                ready = uiState.pendingApkInstallReady,
                checkSettled = uiState.isUpdateCheckSettled
            )
        ) return@LaunchedEffect
        // Round 31 Area A F1: go Home for BOTH arms.
        // The update dialog renders only on Home, so
        // the stale arm (update exists, not downloaded)
        // opened it invisibly on whatever tab was
        // showing and it popped up later on Home. The
        // message-only arm landing on Home is harmless
        // — a tray tap means "take me to the update".
        navigateToTab(AppTab.HOME.route)
        if (uiState.pendingApkInstallReady) {
            viewModel.openUpdateDialog()
        } else {
            // Round 30 Area A F4: stale tray tap —
            // retract it and surface an honest message
            // instead of consuming it silently.
            viewModel.onStaleUpdateInstallTap()
        }
        onConsumeOpenUpdateInstall()
    }

    LaunchedEffect(currentRoute) {
        if (currentRoute == AppTab.HOME.route) {
            viewModel.refreshAnnouncements()
        }
    }

    LaunchedEffect(externalStatusMessage, canPresentPopups) {
        if (!canPresentPopups) return@LaunchedEffect
        val msg = externalStatusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        onClearExternalStatusMessage()
    }

    // Round 6 Area A P3: status feedback must be VISIBLE where
    // the action happened. statusMessage only rendered as a
    // banner in Settings and Groups, so a blocked tap / failed
    // edit / conflict notice on Home, Counter, History, Stats or
    // Custom Counters was set and silently never seen. Show it
    // as a snackbar on those routes (Settings/Groups keep their
    // banner, no double display), then clear it.
    // Round 24 Area A F2: only routes that actually render
    // the status banner count — group history/member
    // screens have none, so a status there snackbars
    // instead of being consumed unseen.
    val statusHasBanner = currentRoute == AppTab.SETTINGS.route ||
        currentRoute == ROUTE_GROUPS ||
        currentRoute.startsWith("group_detail")
    // Round 7 Area A P3 (snackbar stale): a message shown as a
    // Settings/Groups banner was never cleared, so navigating
    // to a snackbar route popped it again as a stale snackbar
    // long after the action. Track the consumed message: a
    // banner display consumes it, and only a NEW message
    // snackbars.
    // Round 24 Area A F2: consumed is tracked by GENERATION
    // and marked only when actually shown. The Settings
    // banner shows the local notice over the status, so a
    // status under a notice was consumed unseen and leaving
    // Settings never displayed it; now it waits, then shows
    // when the notice clears or snackbars on leaving. A
    // same-text replacement carries a new generation, so it
    // presents again and the snackbar-end clear is guarded
    // to the shown generation.
    val settingsLocalNotice by
        viewModel.backupTransferState.notice
            .collectAsStateWithLifecycle()
    // Round 25 F3: hub/detail banners are sticky
    // headers (detail spinner branch included), so on
    // those routes the banner is rendered in view
    // whenever the screen is composed — shown is true,
    // not assumed from the route over offscreen /
    // unrendered content.
    val statusShownInBanner = when {
        currentRoute == ROUTE_GROUPS ||
            currentRoute.startsWith("group_detail") -> true
        currentRoute == AppTab.SETTINGS.route ->
            settingsLocalNotice == null
        else -> false
    }
    var consumedStatusGeneration by remember {
        mutableStateOf<Long?>(null)
    }
    LaunchedEffect(
        uiState.statusMessage,
        uiState.statusMessageGeneration,
        statusHasBanner,
        statusShownInBanner,
        canPresentPopups
    ) {
        val msg = uiState.statusMessage?.takeIf { it.isNotBlank() }
            ?: return@LaunchedEffect
        val generation = uiState.statusMessageGeneration
        when (
            statusPresentation(
                statusHasBanner = statusHasBanner,
                statusShownInBanner = statusShownInBanner,
                canPresentPopups = canPresentPopups,
                generation = generation,
                consumedGeneration = consumedStatusGeneration
            )
        ) {
            StatusPresentation.CONSUME_BANNER ->
                consumedStatusGeneration = generation
            StatusPresentation.WAIT -> Unit
            StatusPresentation.SNACKBAR -> {
                consumedStatusGeneration = generation
                snackbarHostState.showSnackbar(msg)
                viewModel.clearStatusMessageIfCurrent(generation)
            }
        }
    }

    val palette = AppThemeColors.palette
    // Fix 164 (owner order 23 Dec 2026): data update download
    // progress bar at the very top — files + percent.
    val downloadProgress by com.example.qa.LocalDataSync
        .downloadProgress.collectAsStateWithLifecycle()

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvasBackground)
    ) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            containerColor = palette.canvasBackground,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                if (downloadProgress.active) {
                    androidx.compose.foundation.layout.Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.canvasBackground)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "Downloading ${downloadProgress.label}… " +
                                "${downloadProgress.filesDone}/${downloadProgress.filesTotal} files • " +
                                "${downloadProgress.percent}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.navSelectedText
                        )
                        LinearProgressIndicator(
                            progress = {
                                downloadProgress.percent / 100f
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            color = palette.navSelectedText
                        )
                    }
                }
            },
            bottomBar = {
                if (!useNavRail) {
                    androidx.compose.foundation.layout.Column {
                        HorizontalDivider(color = palette.navDivider, thickness = 1.dp)
                        NavigationBar(
                            containerColor = palette.navContainer,
                            tonalElevation = 0.dp
                        ) {
                            AppTab.entries.forEach { tab ->
                                val selected = currentRoute == tab.route ||
                                    (tab == AppTab.HOME && isGroupsRoute) ||
                                    (tab == AppTab.COUNTER && isCustomCountersRoute) ||
                                    (tab == AppTab.HISTORY && isMessagesHistoryRoute)
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateToTab(tab.route) },
                                    icon = {
                                        TabIcon(tab = tab, selected = selected)
                                    },
                                    label = {
                                        Text(
                                            text = tab.label,
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = palette.navSelectedIcon,
                                        selectedTextColor = palette.navSelectedText,
                                        indicatorColor = palette.navIndicator,
                                        unselectedIconColor = palette.navUnselected,
                                        unselectedTextColor = palette.navUnselected
                                    ),
                                    modifier = Modifier.testTag("nav_${tab.route}")
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavRail) {
                    NavigationRail(
                        containerColor = palette.navContainer,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        AppTab.entries.forEach { tab ->
                            val selected = currentRoute == tab.route ||
                                (tab == AppTab.HOME && isGroupsRoute) ||
                                (tab == AppTab.COUNTER && isCustomCountersRoute) ||
                                (tab == AppTab.HISTORY && isMessagesHistoryRoute)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    TabIcon(tab = tab, selected = selected)
                                },
                                label = {
                                    Text(
                                        text = tab.label,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = palette.navSelectedIcon,
                                    selectedTextColor = palette.navSelectedText,
                                    indicatorColor = palette.navIndicator,
                                    unselectedIconColor = palette.navUnselected,
                                    unselectedTextColor = palette.navUnselected
                                ),
                                modifier = Modifier.testTag("nav_${tab.route}")
                            )
                        }
                    }
                    VerticalDivider(color = palette.navDivider, thickness = 1.dp)
                }

                NavHost(
                    navController = navController,
                    startDestination = AppTab.HOME.route,
                    enterTransition = { fadeIn(tween(animDuration, easing = FastOutSlowInEasing)) },
                    exitTransition = { fadeOut(tween(animDuration, easing = FastOutSlowInEasing)) },
                    popEnterTransition = { fadeIn(tween(animDuration, easing = FastOutSlowInEasing)) },
                    popExitTransition = { fadeOut(tween(animDuration, easing = FastOutSlowInEasing)) },
                    modifier = Modifier
                        .weight(1f)
                        .tabSwipeToNavigate(currentRoute, ::navigateToTab)
                ) {
                    composable(AppTab.HOME.route) {
                        // Live counter (28 Dec): home par group totals
                        // live, screen band = listener band.
                        val homeGroupIds = uiState.userGroups.map { it.id }
                        DisposableEffect(homeGroupIds) {
                            viewModel.startLiveGroupCounters(homeGroupIds)
                            onDispose { viewModel.stopLiveGroupCounters() }
                        }
                        HomeScreen(
                            uiState = uiState,
                            canPresentPopups = canPresentPopups,
                            onOpenCounter = { navigateToTab(AppTab.COUNTER.route) },
                            onAddCustomAmount = viewModel::onAddCustomAmount,
                            initialShowCustomDialog = openCustomAmountOnHomeLaunch,
                            onConsumedInitialCustomDialog = { openCustomAmountOnHomeLaunch = false },
                            onOpenCustomCounter = { counterId ->
                                navController.navigate("custom_counter_detail/$counterId")
                            },
                            onOpenCustomCounters = {
                                navController.navigate(ROUTE_CUSTOM_COUNTERS)
                            },
                            onOpenStats = { navigateToTab(AppTab.STATS.route) },
                            onOpenGroups = {
                                navController.navigate(ROUTE_GROUPS)
                            },
                            onDismissMilestoneBadge = viewModel::dismissMilestoneBadgeCelebration,
                            onDismissGroupCelebration = viewModel::dismissGroupCelebrationPopup,
                            onCheckForUpdate = viewModel::checkForAppUpdate,
                            onRefreshGlobalStats = viewModel::refreshGlobalStats,
                            onRefreshAnnouncements = viewModel::refreshAnnouncements,
                            onAnnouncementShown = viewModel::onAnnouncementShown,
                            onDismissAnnouncement = viewModel::dismissAnnouncement,
                            onAnnouncementAction = viewModel::onAnnouncementActionClicked,
                            onOpenUpdateDialog = viewModel::openUpdateDialog,
                            onDismissUpdateDialog = viewModel::dismissUpdateDialogForLater,
                            onMinimiseUpdateDownload = viewModel::hideUpdateDialogTemporarily,
                            onCancelUpdateDownload = viewModel::cancelUpdateDownload,
                            onUpdateNow = viewModel::onUpdateNowClicked
                        )
                    }
                    composable(AppTab.COUNTER.route) {
                        CounterScreen(
                            uiState = uiState,
                            onTapPlusOne = viewModel::onTapPlusOne,
                            onAddCustomAmount = viewModel::onAddCustomAmount,
                            onOpenCustomCounters = { navController.navigate(ROUTE_CUSTOM_COUNTERS) }
                        )
                    }
                    composable(AppTab.HISTORY.route) {
                        val historyDays by viewModel.historyAllDaysFlow.collectAsStateWithLifecycle()
                        HistoryScreen(
                            uiState = uiState,
                            historyDays = historyDays,
                            onEditDayCount = viewModel::onEditDayCount,
                            onOpenMessagesHistory = {
                                viewModel.refreshAnnouncementHistory()
                                navController.navigate(ROUTE_MESSAGES_HISTORY)
                            }
                        )
                    }
                    composable(AppTab.STATS.route) {
                        val historyDays by viewModel.historyAllDaysFlow.collectAsStateWithLifecycle()
                        // Fix 129 (Round 8 P3-2): withAllDays ran on every
                        // recomposition — memoize on the inputs StatsScreen
                        // can see (history + profile + date + account age).
                        val statsUiState = remember(historyDays, uiState.profile, uiState.currentDate, uiState.accountCreatedAtMillis) {
                            uiState.withAllDays(historyDays)
                        }
                        StatsScreen(uiState = statsUiState)
                    }
                    composable(AppTab.SETTINGS.route) {
        val hasPasswordLinked = Firebase.auth.currentUser?.providerData?.any { it.providerId == EmailAuthProvider.PROVIDER_ID } == true
        val credentialManager = remember(context) { CredentialManager.create(context) }
        // R4-D9: the owner's daily announcement cap, kept in state so the
        // picker reflects the saved value immediately after a change.
        var announcementDailyCap by remember {
            mutableStateOf(AnnouncementFrequencyStore.configuredMaxShowsPerDay)
        }
        // Round 1 P2-4: announcements saved on this phone but not yet
        // published to the cloud, shown persistently in Settings.
        val pendingAnnouncementCount by viewModel.pendingAnnouncementCountFlow.collectAsStateWithLifecycle()
                        SettingsScreen(
                            uiState = uiState,
                            onUpdateDisplayName = viewModel::onUpdateDisplayName,
                            onUpdatePlan = viewModel::onUpdatePlan,
                            onUpdateReminders = viewModel::onUpdateReminders,
                            onSyncNow = { viewModel.triggerSync(silent = false) },
                            onClearStatusMessage = viewModel::clearStatusMessageIfCurrent,
                            onExportBackupJson = viewModel::exportBackupWithWarnings,
                            onRestoreBackupJson = viewModel::restoreBackupJson,
                            onDeleteAccount = viewModel::deleteAccount,
                            backupTransferState = viewModel.backupTransferState,
                            userEmail = userEmail,
                            onScheduleAnnouncement = viewModel::scheduleOrPublishAnnouncement,
                            announcementDailyCap = announcementDailyCap,
                            pendingAnnouncementCount = pendingAnnouncementCount,
                            onAnnouncementDailyCapChange = { value ->
                                AnnouncementFrequencyStore.setConfiguredMaxShowsPerDay(context, value)
                                announcementDailyCap = AnnouncementFrequencyStore.configuredMaxShowsPerDay
                            },
                            // Fix R5-A-P2-1 (Round 5): open the owner
                            // Scheduled list (future announcements).
                            onOpenScheduledAnnouncements = {
                                viewModel.refreshScheduledAnnouncements()
                                navController.navigate(ROUTE_SCHEDULED_ANNOUNCEMENTS)
                            },
                            // Fix R5-U-P3-4 (Round 5): hoist the parent's
                            // per-recomposition value into Settings.
                            hasPasswordLinkedOverride = hasPasswordLinked,
            onVerifyPasswordForDelete = if (hasPasswordLinked) null else { _ -> reauthenticateWithGoogle(context, credentialManager) },
                        )
                    }
                    composable(ROUTE_SCHEDULED_ANNOUNCEMENTS) {
                        val scheduledItems by viewModel.scheduledAnnouncementsFlow.collectAsStateWithLifecycle()
                        ScheduledAnnouncementsScreen(
                            items = scheduledItems,
                            onBack = { navController.popBackStack() },
                            onDeleteAnnouncement = viewModel::deleteAnnouncement,
                            onScheduleAnnouncement = viewModel::scheduleOrPublishAnnouncement
                        )
                    }
                    composable(ROUTE_MESSAGES_HISTORY) {
                        val effectiveEmail = userEmail.ifBlank {
                            runCatching { Firebase.auth.currentUser?.email }.getOrNull().orEmpty()
                        }
                        MessagesHistoryScreen(
                            entries = uiState.announcementHistory,
                            historyLoaded = uiState.announcementHistoryLoaded,
                            onBack = { navController.popBackStack() },
                            onActionClick = viewModel::onHistoryAnnouncementActionClicked,
                            isOwner = AnnouncementOwnerConfig.isOwnerAccount(effectiveEmail),
                            onDeleteAnnouncement = viewModel::deleteAnnouncement,
                            onScheduleAnnouncement = viewModel::scheduleOrPublishAnnouncement
                        )
                    }
                    composable(ROUTE_CUSTOM_COUNTERS) {
                        CustomCountersScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onOpenCounter = { counterId ->
                                navController.navigate("custom_counter_detail/$counterId")
                            },
                            onCreateCounter = { name, target ->
                                viewModel.onCreateCustomCounter(name, target) { newId ->
                                    navController.navigate("custom_counter_detail/$newId")
                                }
                            },
                            onUpdateCounter = viewModel::onUpdateCustomCounter,
                            onDeleteCounter = viewModel::onDeleteCustomCounter
                        )
                    }
                    composable(
                        route = ROUTE_CUSTOM_COUNTER_DETAIL,
                        arguments = listOf(navArgument("counterId") { type = NavType.StringType })
                    ) { entry ->
                        val counterId = entry.arguments?.getString("counterId").orEmpty()
                        CustomCounterDetailScreen(
                            counterId = counterId,
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onTapPlusOne = { onAccepted ->
                                viewModel.onTapCustomCounterPlusOne(
                                    counterId, onAccepted
                                )
                            },
                            onAddCustomAmount = { amount, onAccepted ->
                                viewModel.onAddCustomCounterAmount(
                                    counterId, amount, onAccepted
                                )
                            },
                            onUpdateCounter = { name, target, count, countAtOpen ->
                                viewModel.onUpdateCustomCounter(counterId, name, target, count, countAtOpen)
                            }
                        )
                    }
                    composable(ROUTE_GROUPS) {
                        androidx.compose.runtime.LaunchedEffect(Unit) {
                            viewModel.refreshGroupsHubOnce()
                        }
                        // Live counter (28 Dec): hub par har group live,
                        // screen band = listener band.
                        val hubGroupIds = uiState.userGroups.map { it.id }
                        DisposableEffect(hubGroupIds) {
                            viewModel.startLiveGroupCounters(hubGroupIds)
                            onDispose { viewModel.stopLiveGroupCounters() }
                        }
                        GroupsHubScreen(
                            groups = uiState.userGroups,
                            groupsLoaded = uiState.userGroupsLoaded,
                            slotCount = uiState.userGroupSlotCount,
                            statusMessage = uiState.statusMessage,
                            statusMessageGeneration =
                                uiState.statusMessageGeneration,
                            isJoiningGroup = uiState.isJoiningGroup,
                            onClearStatusMessage = viewModel::clearStatusMessageIfCurrent,
                            onBack = { navController.popBackStack() },
                            onOpenGroup = { groupId ->
                                navController.navigate("group_detail/$groupId")
                            },
                            onCreateGroup = { name, type, zikrName, target, weeklyTarget, periodKind, startKey, endKey ->
                                viewModel.onCreateGroup(name, type, zikrName, target, weeklyTarget, periodKind, startKey, endKey) { created ->
                                    navController.navigate("group_detail/${created.id}")
                                }
                            },
                            onJoinByCode = { code ->
                                viewModel.onJoinGroupByCode(
                                    code,
                                    onJoined = { joined ->
                                        navController.navigate("group_detail/${joined.id}") {
                                            launchSingleTop = true
                                        }
                                    }
                                )
                            }
                        )
                    }
                    composable(
                        route = ROUTE_GROUP_DETAIL,
                        arguments = listOf(navArgument("groupId") { type = NavType.StringType })
                    ) { entry ->
                        val groupId = entry.arguments?.getString("groupId").orEmpty()
                        val selectedGroup = uiState.userGroups.firstOrNull { it.id == groupId }
                        val uid = uiState.profile?.userId
                            ?: com.google.firebase.Firebase.auth.currentUser?.uid
                            ?: ""
                        // Fix 314: period histories for the Week / Month /
                        // Custom totals on the detail screen.
                        val periodHistoriesState by viewModel.groupPeriodHistoriesState.collectAsStateWithLifecycle()
                        // Round 24 Area B P3: retained period
                        // histories render only for the fresh
                        // roster + a viewer on it — a removed
                        // member's doc, a removed viewer, or an
                        // auth switch (uid no longer on the
                        // roster) clears them at render, before
                        // any reload lands.
                        val visiblePeriodHistories =
                            if (periodHistoriesState.groupId == groupId) {
                                freshPeriodHistories(
                                    periodHistoriesState.histories,
                                    selectedGroup, uid
                                )
                            } else {
                                null
                            }
                        GroupDetailScreen(
                            group = selectedGroup,
                            currentUserId = uid,
                            currentDate = uiState.currentDate,
                            isRefreshing = uiState.isGroupRefreshing,
                            // Fix 142 (Round 9 L2-P1-2): status + busy row
                            // on the detail screen.
                            statusMessage = uiState.statusMessage,
                            statusMessageGeneration =
                                uiState.statusMessageGeneration,
                            onClearStatusMessage = viewModel::clearStatusMessageIfCurrent,
                            ownerActionBusyUserId = uiState.groupOwnerActionUserId,
                            onScreenOpen = { viewModel.openGroupDetail(groupId) },
                            onScreenClose = { viewModel.closeGroupDetail(groupId) },
                            onRefresh = { viewModel.refreshOpenGroupDetailNow(groupId) },
                            onBack = {
                                if (navController.currentBackStackEntry?.destination?.route == ROUTE_GROUP_DETAIL) {
                                    navController.popBackStack()
                                }
                            },
                            onRenameGroup = viewModel::onRenameGroup,
                            onAddGroupOwner = viewModel::onAddGroupOwner,
                            onRemoveGroupOwner = viewModel::onRemoveGroupOwner,
                            onRemoveGroupMember = viewModel::onRemoveGroupMember,
                            onLeaveGroup = { id ->
                                viewModel.onLeaveGroup(id) {
                                    if (navController.currentBackStackEntry?.destination?.route == ROUTE_GROUP_DETAIL) {
                                        navController.popBackStack()
                                    }
                                }
                            },
                            onDeleteGroup = { id ->
                                // Round 6 P3 (delete navigation
                                // result): pop only when the
                                // delete actually lands — a
                                // failed delete (demoted in the
                                // cloud) used to strand the user
                                // at the hub with no group.
                                viewModel.onDeleteGroup(id) {
                                    if (navController.currentBackStackEntry?.destination?.route == ROUTE_GROUP_DETAIL) {
                                        navController.popBackStack()
                                    }
                                }
                            },
                            onAdjustMainGroupCount = viewModel::onAdjustMainGroupCount,
                            onIncrementCustomZikr = viewModel::onIncrementCustomZikrGroup,
                            // Fix 313: tap a member to open their Durood history.
                            onOpenMemberHistory = { gid, mid ->
                                navController.navigate("group_member_history/$gid/$mid")
                            },
                            // Fix 321: the GROUP history button.
                            onOpenGroupHistory = { gid ->
                                navController.navigate("group_history/$gid")
                            },
                            // Fix 314: period histories + weekly target.
                            // P2-9: histories are keyed by groupId — a
                            // previous group's load must never render
                            // under this group.
                            periodHistories = visiblePeriodHistories.orEmpty(),
                            periodHistoriesLoading = periodHistoriesState.groupId != groupId || periodHistoriesState.isLoading,
                            periodHistoriesError = if (visiblePeriodHistories != null) periodHistoriesState.errorMessage else null,
                            periodHistoriesDeferredCount = if (visiblePeriodHistories != null) periodHistoriesState.deferredMemberCount else 0,
                            onRetryPeriodHistories = { viewModel.retryGroupPeriodHistories(groupId) },
                            onSetWeeklyTarget = viewModel::onSetWeeklyTarget
                        )
                    }
                    // Fix 313: a member's Durood history, opened by tapping
                    // the member inside a group. Group-members only (the
                    // ViewModel re-checks membership before fetching; the
                    // rules enforce it server-side).
                    composable(
                        route = ROUTE_GROUP_MEMBER_HISTORY,
                        arguments = listOf(
                            navArgument("groupId") { type = NavType.StringType },
                            navArgument("memberId") { type = NavType.StringType }
                        )
                    ) { entry ->
                        val groupId = entry.arguments?.getString("groupId").orEmpty()
                        val memberId = entry.arguments?.getString("memberId").orEmpty()
                        // Round 25 Area B P3: same viewer source
                        // as the detail/history routes, and the
                        // load is keyed on it — an auth switch
                        // while this screen is open re-runs the
                        // load (whose actor fence clears the
                        // previous account's retained state)
                        // instead of rendering it under the new
                        // account.
                        val uid = uiState.profile?.userId
                            ?: com.google.firebase.Firebase.auth.currentUser?.uid
                            ?: ""
                        val memberHistoryState by viewModel.memberHistoryState.collectAsStateWithLifecycle()
                        androidx.compose.runtime.LaunchedEffect(groupId, memberId, uid) {
                            viewModel.openMemberHistory(groupId, memberId)
                        }
                        // Round 10 Area B P3-12: identity guard —
                        // a previous member/group state must
                        // never render under this route; loading
                        // shows until the matching state lands.
                        val state = memberHistoryState?.takeIf {
                            it.groupId == groupId && it.memberId == memberId
                        }
                        // Round 25 Area B P3: fresh-roster
                        // render gate. The retained state
                        // rendered unjudged, so a member/viewer
                        // removed while the screen was open (or
                        // a deleted/custom group, or a switched
                        // viewer off the roster) kept the
                        // retained days AND the stale state
                        // display name on screen. Days now
                        // re-judge against the fresh roster at
                        // render, the name comes from the fresh
                        // member row ONLY (never the retained
                        // state's), and roster absence shows a
                        // spinner + auto-backs like the
                        // detail/history screens.
                        val selectedGroup = uiState.userGroups
                            .firstOrNull { it.id == groupId }
                        val rosterValid = memberHistoryRosterValid(
                            selectedGroup, uid, memberId
                        )
                        if (!rosterValid) {
                            var didAutoReturn by remember(groupId, memberId, uid) {
                                mutableStateOf(false)
                            }
                            androidx.compose.runtime.LaunchedEffect(groupId, memberId, uid) {
                                // Grace like detail/history: a
                                // transient roster rewrite must
                                // not kick the viewer out; a
                                // roster that re-lists viewer +
                                // member within it cancels this
                                // (the branch leaves composition).
                                kotlinx.coroutines.delay(1500L)
                                if (!didAutoReturn) {
                                    didAutoReturn = true
                                    viewModel.closeMemberHistory()
                                    if (navController.currentBackStackEntry?.destination?.route == ROUTE_GROUP_MEMBER_HISTORY) {
                                        navController.popBackStack()
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        } else {
                            val freshDays = state?.let {
                                freshMemberHistoryDays(
                                    selectedGroup, uid, memberId,
                                    it.days.associate { day ->
                                        day.dateKey to day.count
                                    }
                                )
                            }
                            // Round 41 Area B F1: pass the
                            // RAW fresh-roster name — the
                            // old trim()/isNotBlank()
                            // scanned a corrupt mega name
                            // whole on every recomposition;
                            // MemberHistoryScreen bounds
                            // it for display (blank mega
                            // reads Friend there).
                            val memberName = selectedGroup?.members
                                ?.firstOrNull { it.userId == memberId }
                                ?.displayName
                                ?: "Friend"
                            MemberHistoryScreen(
                                memberDisplayName = memberName,
                                days = freshDays.orEmpty().entries.map { (dateKey, count) ->
                                    DailyCountEntity(
                                        userId = memberId,
                                        dateKey = dateKey,
                                        count = count,
                                        pendingSync = false,
                                        dailyTarget = state?.dailyTarget ?: 0
                                    )
                                }.sortedByDescending { it.dateKey },
                                dailyTarget = state?.dailyTarget ?: 0,
                                currentDate = uiState.currentDate,
                                isLoading = state?.isLoading ?: true,
                                errorMessage = state?.errorMessage,
                                onBack = {
                                    viewModel.closeMemberHistory()
                                    if (navController.currentBackStackEntry?.destination?.route == ROUTE_GROUP_MEMBER_HISTORY) {
                                        navController.popBackStack()
                                    }
                                },
                                onRetry = { viewModel.openMemberHistory(groupId, memberId) }
                            )
                        }
                    }
                    // Fix 321: the GROUP's history — all members
                    // together + each member separately. Same period
                    // histories the detail screen loads; reloaded here
                    // because closing the detail screen clears them.
                    composable(
                        route = ROUTE_GROUP_HISTORY,
                        arguments = listOf(navArgument("groupId") { type = NavType.StringType })
                    ) { entry ->
                        val groupId = entry.arguments?.getString("groupId").orEmpty()
                        val selectedGroup = uiState.userGroups.firstOrNull { it.id == groupId }
                        // Fix 325: same current-user source as the
                        // detail route for the owner-only history tabs.
                        val uid = uiState.profile?.userId
                            ?: com.google.firebase.Firebase.auth.currentUser?.uid
                            ?: ""
                        val periodHistoriesState by viewModel.groupPeriodHistoriesState.collectAsStateWithLifecycle()
                        // Round 24: keyed on uid too — an auth
                        // switch while history is open re-runs
                        // the load, whose actor fence clears
                        // the previous account's histories.
                        androidx.compose.runtime.LaunchedEffect(groupId, uid) {
                            viewModel.loadGroupPeriodHistories(groupId)
                        }
                        val visibleHistories =
                            if (periodHistoriesState.groupId == groupId) {
                                freshPeriodHistories(
                                    periodHistoriesState.histories,
                                    selectedGroup, uid
                                )
                            } else {
                                null
                            }
                        GroupHistoryScreen(
                            group = selectedGroup,
                            currentDate = uiState.currentDate,
                            // P2-9: same groupId guard as the detail route.
                            histories = visibleHistories.orEmpty(),
                            isLoading = periodHistoriesState.groupId != groupId || periodHistoriesState.isLoading,
                            errorMessage = if (visibleHistories != null) periodHistoriesState.errorMessage else null,
                            // Round 40 Area B F1: same deferred
                            // count the detail route passes —
                            // history totals past the fetch cap
                            // are partial and must say so.
                            deferredMemberCount = if (visibleHistories != null) periodHistoriesState.deferredMemberCount else 0,
                            // Fix 325: history tabs are owner-only.
                            // selectedGroup comes from the live
                            // userGroups flow, so a rollback that
                            // corrects the owner list recomposes this
                            // screen and the tabs vanish at once
                            // (Fix 324 Item 4 behaviour).
                            isOwner = selectedGroup?.isOwner(uid) ?: false,
                            currentUserId = uid,
                            onBack = {
                                if (navController.currentBackStackEntry?.destination?.route == ROUTE_GROUP_HISTORY) {
                                    navController.popBackStack()
                                }
                            },
                            onRetry = { viewModel.retryGroupPeriodHistories(groupId) }
                        )
                    }
                }
            }
        }
    }
}
