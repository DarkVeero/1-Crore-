package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.boundedDisplayCount
import com.example.boundedDisplayCustomTarget
import com.example.boundedIdForTag
import com.example.boundedNameForDisplay
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.data.DuroodRepository
import com.example.data.GlobalCounterStats
import com.example.data.GlobalStatsCache
import com.example.data.local.CustomCounterEntity
import com.example.data.local.dayRowNeedsHeal
import com.example.floating.FloatingCounterManager
import com.example.floating.SmallOneCroreLogoGlyph
import com.example.ui.MainUiState
import com.example.ui.capFeedbackMessage
import com.example.ui.exactCapRefusal
import com.example.ui.components.AnnouncementDialog
import com.example.ui.components.BlackPillButton
import com.example.ui.components.DuroodCollectionButton
import com.example.ui.components.DuroodCollectionSection
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.MilestoneBadgeCelebrationDialog
import com.example.ui.components.OfflineSyncBadge
import com.example.ui.components.RollingNumberText
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.formatNumber
import com.example.ui.components.formatSyncTime
import com.example.ui.components.homeLastSyncedSubtext
import com.example.ui.components.isAllowedAskLink
import com.example.announcements.percentEncodeNonAsciiUrlSuffix
import com.example.ui.components.rememberReduceMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.example.qa.BookRepository
import com.example.qa.QaConfig
import com.example.qa.QaConfigStore
import com.example.qa.QaRepository
import com.example.ui.components.AskQuestionDialog
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.PureBlack
import com.example.update.AppUpdateInfo
import com.example.update.AppUpdateManager
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val ARABIC_GREETING = "صَلُّوا عَلَيْهِ\nوَسَلِّمُوا تَسْلِيمًا"
internal const val HOME_AYAT_BASE_FONT_SIZE_SP = 22f

// Round 13 Area A P3-10: Home previewed EVERY custom counter
// eagerly inside its scroll Column — at the 1,000-counter cap
// that composed 1,000 rows (each with a progress bar) on
// every Home entry. Preview a bounded slice; the full list
// lives on CustomCountersScreen (already a LazyColumn).
internal const val HOME_CUSTOM_COUNTER_PREVIEW_LIMIT = 10

internal fun <T> homeCustomCounterPreview(
    counters: List<T>,
    limit: Int = HOME_CUSTOM_COUNTER_PREVIEW_LIMIT
): List<T> = counters.take(limit.coerceAtLeast(0))

internal fun arabicGraphemeEndIndices(text: String): List<Int> {
    val ends = mutableListOf<Int>()
    var i = 0
    while (i < text.length) {
        if (text[i] == '\n') {
            i++
            continue
        }
        i++
        while (i < text.length) {
            val type = Character.getType(text[i])
            if (type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt()
            ) {
                i++
            } else {
                break
            }
        }
        ends.add(i)
    }
    return ends
}

@Composable
fun HomeScreen(
    uiState: MainUiState,
    canPresentPopups: Boolean = true,
    onOpenCounter: () -> Unit,
    // Round 28 Area A F9: accepted-signal callback for
    // the confirmation vibration (see CounterScreen).
    onAddCustomAmount: (Long, onAccepted: () -> Unit) -> Boolean =
        { _, _ -> true },
    initialShowCustomDialog: Boolean = false,
    onConsumedInitialCustomDialog: () -> Unit = {},
    onOpenCustomCounter: (String) -> Unit,
    onOpenStats: () -> Unit = {},
    onOpenGroups: () -> Unit = {},
    onDismissMilestoneBadge: () -> Unit = {},
    onDismissGroupCelebration: () -> Unit = {},
    onCheckForUpdate: () -> Unit,
    onRefreshGlobalStats: () -> Unit = {},
    onRefreshAnnouncements: () -> Unit = {},
    onAnnouncementShown: (AnnouncementItem) -> Unit = {},
    onDismissAnnouncement: () -> Unit = {},
    onAnnouncementAction: (AnnouncementItem) -> Unit = {},
    onOpenUpdateDialog: () -> Unit,
    onDismissUpdateDialog: () -> Unit,
    onMinimiseUpdateDownload: () -> Unit = {},
    onCancelUpdateDownload: () -> Unit,
    onUpdateNow: () -> Unit,
    // P3-10: "View all" target for the bounded Home preview.
    onOpenCustomCounters: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()
    val palette = AppThemeColors.palette
    var showCustomDialog by remember { mutableStateOf(initialShowCustomDialog) }
    var showAskDialog by remember { mutableStateOf(false) }
    // Durood Collection (owner order 18 Dec 2026): expands under the
    // TOTAL RECITED card.
    var showDuroodCollection by remember { mutableStateOf(false) }
    // Fix 247 (Ask Any Question): Q&A search — repository is cheap to
    // hold here; the dialog owns all of its own search state.
    // Fix 303 (local search): the repositories read Room now, so they
    // take the shared AppDatabase instance.
    val localDb = remember { com.example.data.local.AppDatabase.getInstance(context) }
    val qaRepository = remember { QaRepository(context, localDb) }
    // Fix 249 (Book PDF Finder): book search, same pattern.
    val bookRepository = remember { BookRepository(context, localDb) }

    // Fix 303 (owner spec 15:06 — the 40-minute promise): check the
    // manifest on every open (Home entry). A delta with a newly added
    // book/answer reaches the user inside the promised window.
    // refresh() is a no-op while a sync is already running, so this
    // costs one tiny manifest GET when nothing changed.
    LaunchedEffect(Unit) {
        com.example.qa.LocalDataSync.refresh(context)
    }

    LaunchedEffect(initialShowCustomDialog) {
        if (initialShowCustomDialog) {
            showCustomDialog = true
            onConsumedInitialCustomDialog()
        }
    }
    // Fix 254 (2 Dec 2026): notification permission — ask on EVERY Home
    // open until granted. The system dialog shows while it still can;
    // once permanently denied, our own dialog (Settings button) shows
    // instead. lastNotificationRequestMillis stops the resume right
    // after answering the system dialog from re-prompting at once.
    val lifecycleOwner = LocalLifecycleOwner.current
    var showNotificationSettingsDialog by remember { mutableStateOf(false) }
    var lastNotificationRequestMillis by remember { mutableLongStateOf(0L) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        // The result just arrived — stamp it so the ON_RESUME right
        // after does not treat this as a fresh app open.
        lastNotificationRequestMillis = System.currentTimeMillis()
        if (granted) {
            AnnouncementNotificationHelper.ensureSubscribedToAnnouncementsTopic(context)
        }
    }

    fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!AnnouncementNotificationHelper.shouldRequestNotificationPermissionOnHomeOpen(context)) return
        val activity = context as? Activity ?: return
        if (AnnouncementNotificationHelper.isNotificationPermissionPermanentlyDenied(activity, context)) {
            showNotificationSettingsDialog = true
            return
        }
        if (System.currentTimeMillis() - lastNotificationRequestMillis < 5000L) return
        lastNotificationRequestMillis = System.currentTimeMillis()
        AnnouncementNotificationHelper.markNotificationPermissionRequested(context)
        runCatching {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Fix 254: check on every resume, not just first composition — an
    // app open after a denial, and a return from Settings, both count.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                maybeRequestNotificationPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val animatedProgress by animateFloatAsState(
        targetValue = uiState.progressFraction,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 280, easing = FastOutSlowInEasing),
        label = "home_progress"
    )
    // Fix 129 (Round 8 P3-1): the formatter was rebuilt on every
    // recomposition — memoize it on the date it formats.
    val finishDateFormatted = remember(uiState.estimatedFinishDate) {
        uiState.estimatedFinishDate.format(
            DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US)
        )
    }

    LaunchedEffect(Unit) {
        onCheckForUpdate()
        onRefreshGlobalStats()
        onRefreshAnnouncements()
        AnnouncementNotificationHelper.ensureSubscribedToAnnouncementsTopic(context)
    }

    LaunchedEffect(uiState.isOnline) {
        if (uiState.isOnline) {
            onRefreshGlobalStats()
            onRefreshAnnouncements()
        }
    }

    LaunchedEffect(canPresentPopups) {
        if (canPresentPopups) {
            onRefreshAnnouncements()
        }
    }

    // Fix 254: our own dialog when the system one is permanently gone —
    // "Open Settings" takes the user straight to the app's Settings page.
    if (showNotificationSettingsDialog) {
        AlertDialog(
            onDismissRequest = { showNotificationSettingsDialog = false },
            title = {
                Text(
                    text = "Turn on notifications",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = "Announcements and reminders need notifications. Open Settings to turn them on.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNotificationSettingsDialog = false
                        runCatching {
                            val settingsIntent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                            ).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(settingsIntent)
                        }
                    },
                    modifier = Modifier.testTag("home_notification_settings_open")
                ) {
                    Text(text = "Open Settings", color = palette.onCard)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showNotificationSettingsDialog = false },
                    modifier = Modifier.testTag("home_notification_settings_later")
                ) {
                    Text(text = "Later", color = palette.onCardSubtext)
                }
            },
            containerColor = palette.cardSurface,
            modifier = Modifier.testTag("home_notification_settings_dialog")
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val horizontalMargin = if (maxWidth < 340.dp) 16.dp else 24.dp
        FaintGridBackground(reduceMotion = reduceMotion)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = horizontalMargin,
                    end = horizontalMargin,
                    top = 12.dp,
                    bottom = 20.dp
                )
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(0.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_header_column")
            ) {
                val globalStats = uiState.globalStats
                val hasGlobalStats = globalStats != null
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_header_top_row")
                ) {
                    val headerGutter = if (maxWidth < 312.dp) 8.dp else 12.dp
                    val maxAyatWidth = minOf((maxWidth - headerGutter) * 0.48f, 232.dp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(headerGutter)
                    ) {
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (hasGlobalStats && globalStats != null) {
                                GlobalCounterTopLeftBlock(
                                    stats = globalStats,
                                    isOnline = uiState.isOnline,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        AnimatedArabicGreeting(
                            reduceMotion = reduceMotion,
                            modifier = Modifier.widthIn(max = maxAyatWidth)
                        )
                    }
                }
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .testTag("home_header_below_ayat_spacer")
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_welcome_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "Welcome, ${uiState.displayName}",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCanvas,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.testTag("home_welcome_text")
                        )
                        uiState.startDateFormatted?.let { started ->
                            Text(
                                text = "Started $started",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.onCanvasSubtext,
                                modifier = Modifier.testTag("home_started_date")
                            )
                        }
                    }
                    // Fix 247 (Ask Any Question): the Ask button fills the
                    // dead space on the right of the welcome row. "Ask" only
                    // — the full words live in the popup's search field.
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AskButton(
                            onClick = { showAskDialog = true },
                            reduceMotion = reduceMotion
                        )
                        if (uiState.availableUpdate != null) {
                            UpdateBadgeIconButton(
                                onClick = onOpenUpdateDialog,
                                isDownloading = uiState.isDownloadingUpdate,
                                downloadProgress = uiState.updateDownloadProgress
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                OfflineSyncBadge(
                    isOnline = uiState.isOnline,
                    hasPendingSync = uiState.hasPendingSync,
                    isSyncing = uiState.isSyncing,
                    lastSyncedAtMillis = uiState.profile?.lastSyncedAtMillis ?: 0L,
                    pendingSyncDuroodCount = uiState.pendingSyncDuroodCount,
                    pendingSyncDaysCount = uiState.pendingSyncDaysCount
                )
            }

            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "TOTAL RECITED",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.onCardSubtext
                        )
                        // Durood Collection (owner order 18 Dec 2026):
                        // small white button, green border, top-right
                        // corner where the percent used to sit; the
                        // percent now sits above the progress line.
                        DuroodCollectionButton(
                            expanded = showDuroodCollection,
                            onClick = {
                                showDuroodCollection = !showDuroodCollection
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    RollingNumberText(
                        value = uiState.totalCount,
                        style = MaterialTheme.typography.displayMedium,
                        reduceMotion = reduceMotion,
                        color = palette.onCard
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "out of ${formatNumber(DuroodRepository.ONE_CRORE)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCardSubtext
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Text(
                            text = uiState.progressPercentFormatted,
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.onCard,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .background(palette.track, RoundedCornerShape(999.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animatedProgress.coerceAtLeast(if (uiState.totalCount > 0L) 0.01f else 0f))
                                .fillMaxHeight()
                                .background(palette.accent, RoundedCornerShape(999.dp))
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${formatNumber(uiState.remaining)} remaining",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCard
                        )
                        Text(
                            text = "Goal",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCardSubtext
                        )
                    }
                }
            }

            if (showDuroodCollection) {
                DuroodCollectionSection()
            }

            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                    ) {
                        HomeMetricCell(
                            label = "TODAY VS TARGET",
                            value = "${formatNumber(uiState.todayCount)} / ${formatNumber(uiState.dailyTarget.toLong())}",
                            subtext = if (uiState.todayRemaining == 0L) "Today complete" else "${formatNumber(uiState.todayRemaining)} left today",
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(palette.hairline)
                        )
                        HomeMetricCell(
                            label = "DAYS LEFT",
                            value = formatNumber(uiState.daysLeft),
                            subtext = "at ${formatNumber(uiState.dailyTarget.toLong())} / day",
                            modifier = Modifier.weight(1f)
                        )
                    }

                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                    ) {
                        HomeMetricCell(
                            label = "FINISH DATE",
                            value = finishDateFormatted,
                            subtext = "Estimated completion",
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(palette.hairline)
                        )
                        HomeMetricCell(
                            label = "LAST SYNCED",
                            value = formatSyncTime(uiState.profile?.lastSyncedAtMillis ?: 0L),
                            // P3-3: never "Up to date"
                            // under "Not synced yet".
                            subtext = homeLastSyncedSubtext(
                                hasPendingSync = uiState.hasPendingSync,
                                lastSyncedAtMillis = uiState.profile?.lastSyncedAtMillis ?: 0L,
                                pendingDuroodCount = uiState.pendingSyncDuroodCount,
                                pendingDaysCount = uiState.pendingSyncDaysCount
                            ),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_counter_actions_row"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BlackPillButton(
                    text = "Open Counter",
                    onClick = onOpenCounter,
                    reduceMotion = reduceMotion,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("home_open_counter_button")
                )
                WhiteBorderPillButton(
                    text = "Custom Add",
                    onClick = { showCustomDialog = true },
                    reduceMotion = reduceMotion,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("home_custom_add_button")
                )
            }

            if (uiState.customCounters.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_custom_counters_list"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "CUSTOM COUNTERS",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCanvasSubtext
                    )
                    Surface(
                        color = palette.cardSurface,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            // P3-10: bounded preview only (see
                            // HOME_CUSTOM_COUNTER_PREVIEW_LIMIT).
                            val previewCounters =
                                homeCustomCounterPreview(uiState.customCounters)
                            previewCounters.forEachIndexed { index, counter ->
                                HomeCustomCounterRow(
                                    counter = counter,
                                    onClick = { onOpenCustomCounter(counter.id) }
                                )
                                if (index < previewCounters.lastIndex) {
                                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                                }
                            }
                            if (uiState.customCounters.size >
                                previewCounters.size
                            ) {
                                HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                                Text(
                                    text = "View all ${uiState.customCounters.size} counters",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        // Round 27 Area A F3: announce
                                        // as a button, not plain text.
                                        .clickable(
                                            role = Role.Button,
                                            onClick = onOpenCustomCounters
                                        )
                                        .minimumInteractiveComponentSize()
                                        .padding(horizontal = 18.dp, vertical = 14.dp)
                                        .testTag("home_custom_counters_view_all")
                                )
                            }
                        }
                    }
                }
            }

            HomeMyGroupsCard(
                groups = uiState.userGroups,
                onOpenGroups = onOpenGroups,
                slotCount = uiState.userGroupSlotCount
            )

            // Fix 172 (Round 10 L5-P2-2): the row reads "any pill running"
            // now, not Main-only — while a group pill runs it shows ON with
            // the group name, and a tap stops that pill instead of starting
            // Main over it.
            val floatingState by FloatingCounterManager.state.collectAsStateWithLifecycle()
            FloatingButtonHomeToggleRow(
                isEnabled = floatingState.isRunning,
                activeGroupName = floatingState.activeGroupName.takeIf {
                    floatingState.isRunning && floatingState.activeGroupId != null
                },
                onToggle = {
                    FloatingCounterManager.toggleFloatingButton(context)
                }
            )

            // Fix 258 (owner order 3 Dec 05:59 PKT): brand card sits below the
            // floating button and above "Share this app" — counter buttons
            // stay right under the stats grid.
            AkQurbatBrandCard(reduceMotion = reduceMotion)

            WhiteBorderPillButton(
                text = "Share this app",
                onClick = {
                    // Fix 132 (user order 14:53 PKT Nov 30): one tap shares
                    // directly — logo image + promo text, no choice dialog,
                    // no Home card. AppUpdateManager.shareApp already sends
                    // the logo with the text (text-only fallback if the
                    // image fails).
                    scope.launch { AppUpdateManager.shareApp(context) }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_share_app_button")
            )

        }
    }

    if (showCustomDialog) {
        CustomAmountDialog(
            // Round 34 Area A F3: cap refusal names
            // the cap (see CounterScreen).
            // Round 45 Area A F2: notice only for a
            // proven legit cap (raw row present and
            // heal-free) — a heal-needing row
            // confirms through to the DAO heal.
            refusalNotice = if (
                exactCapRefusal(
                    uiState.todayCount,
                    uiState.allDays.any {
                        it.dateKey ==
                            uiState.currentDate.toString()
                    },
                    uiState.allDays.firstOrNull {
                        it.dateKey ==
                            uiState.currentDate.toString()
                    }?.let { dayRowNeedsHeal(it) } == true,
                    DuroodRepository.MAX_COUNT
                )
            ) {
                capFeedbackMessage(
                    requested = 1L, added = 0L
                )
            } else {
                null
            },
            onDismiss = { showCustomDialog = false },
            onConfirm = { amount ->
                // Round 28 Area A F9: buzz on acceptance
                // only — a fenced/capped add stays silent.
                // Round 32 Area A F10: refusal keeps the
                // dialog (and typed amount) open.
                onAddCustomAmount(amount) {
                    triggerTapVibration(context, strong = true)
                }
            }
        )
    }

    // Fix 247 (Ask Any Question): the question popup.
    if (showAskDialog) {
        AskQuestionDialog(
            qaRepository = qaRepository,
            bookRepository = bookRepository,
            isOnline = uiState.isOnline,
            onDismiss = { showAskDialog = false }
        )
    }

    val availableUpdate = uiState.availableUpdate
    val isUpdateDialogVisible = canPresentPopups && uiState.showUpdateDialog && availableUpdate != null
    val isAnnouncementVisible = canPresentPopups &&
        (uiState.isDirectAnnouncement || uiState.isUpdateCheckSettled) &&
        uiState.activeAnnouncement != null
    val pendingBadge = uiState.pendingMilestoneBadge
    val pendingGroupCelebration = uiState.pendingGroupCelebration

    if (isUpdateDialogVisible && availableUpdate != null) {
        AppUpdateDialog(
            update = availableUpdate,
            isPreparing = uiState.isPreparingUpdate,
            isDownloading = uiState.isDownloadingUpdate,
            downloadProgress = uiState.updateDownloadProgress,
            downloadStatusText = uiState.updateDownloadStatusText,
            needsInstallPermission = uiState.needsInstallUnknownAppsPermission,
            pendingInstallReady = uiState.pendingApkInstallReady,
            errorMessage = uiState.updateErrorMessage,
            forcedEscapeAvailable = uiState.forcedUpdateEscapeAvailable,
            onUpdateNow = onUpdateNow,
            onDismiss = onDismissUpdateDialog,
            onMinimiseDownload = onMinimiseUpdateDownload,
            onCancelDownload = onCancelUpdateDownload
        )
    } else if (isAnnouncementVisible && uiState.activeAnnouncement != null) {
        val announcement = uiState.activeAnnouncement
        LaunchedEffect(announcement.id, uiState.isDirectAnnouncement) {
            onAnnouncementShown(announcement)
        }
        AnnouncementDialog(
            announcement = announcement,
            onDismiss = onDismissAnnouncement,
            onActionClick = onAnnouncementAction
        )
    } else if (canPresentPopups && pendingBadge != null) {
        MilestoneBadgeCelebrationDialog(
            badge = pendingBadge,
            earnedCount = uiState.badgeProgress.earnedCount,
            onDismiss = onDismissMilestoneBadge
        )
    } else if (canPresentPopups && pendingGroupCelebration != null) {
        GroupCelebrationPopupDialog(
            notice = pendingGroupCelebration,
            onDismiss = onDismissGroupCelebration
        )
    }
}

@Composable
fun GlobalCounterTopLeftBlock(
    stats: GlobalCounterStats,
    isOnline: Boolean,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    BoxWithConstraints(modifier = modifier.testTag("home_global_counter_block")) {
        var textScale by remember(maxWidth, stats.totalCount, stats.userCount, isOnline) {
            mutableFloatStateOf(1f)
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(1.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = GlobalStatsCache.formatTotalLine(stats.totalCount),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = (11f * textScale).sp,
                    lineHeight = (14f * textScale).sp,
                    letterSpacing = 0.sp
                ),
                color = palette.onCanvas,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                softWrap = true,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layoutResult ->
                    if ((layoutResult.lineCount > 1 || layoutResult.hasVisualOverflow) && textScale > 0.78f) {
                        textScale = (textScale - 0.06f).coerceAtLeast(0.78f)
                    }
                },
                modifier = Modifier.testTag("home_global_counter_total")
            )
            Text(
                text = GlobalStatsCache.formatUsersLine(stats.userCount),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = (10f * textScale).sp,
                    lineHeight = (13f * textScale).sp,
                    letterSpacing = 0.sp
                ),
                color = palette.onCanvasSubtext,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("home_global_counter_users")
            )
            Text(
                text = GlobalStatsCache.formatSubtitleLine(
                    isOnline = isOnline,
                    fetchedAtMillis = stats.fetchedAtMillis,
                    // Fix 160 (Round 10 L3-P2-4): show the age of the
                    // global total itself (server updatedAtMillis) and
                    // warn when it is older than ~2 h.
                    serverUpdatedAtMillis = stats.serverUpdatedAtMillis
                ),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = (9f * textScale).sp,
                    lineHeight = (12f * textScale).sp,
                    letterSpacing = 0.sp
                ),
                color = palette.onCanvasSubtext,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                softWrap = true,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layoutResult ->
                    if (layoutResult.hasVisualOverflow && textScale > 0.78f) {
                        textScale = (textScale - 0.06f).coerceAtLeast(0.78f)
                    }
                },
                modifier = Modifier.testTag("home_global_counter_subtitle")
            )
        }
    }
}

@Composable
private fun UpdateBadgeIconButton(
    onClick: () -> Unit,
    isDownloading: Boolean = false,
    downloadProgress: Float? = null
) {
    val palette = AppThemeColors.palette
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .testTag("home_update_badge_button")
    ) {
        Box(modifier = Modifier.size(26.dp)) {
            // Round 1 U-NEW-1: while the update downloads in the background
            // (dialog minimised), the badge shows live progress so the user
            // can see it running and tap back into the dialog.
            if (isDownloading) {
                CircularProgressIndicator(
                    progress = { downloadProgress ?: 0f },
                    color = palette.accent,
                    trackColor = palette.track,
                    strokeWidth = 2.dp,
                    modifier = Modifier
                        .size(26.dp)
                        .align(Alignment.Center)
                )
            }
            Icon(
                imageVector = Icons.Outlined.SystemUpdate,
                contentDescription = if (isDownloading) "Update downloading" else "Update available",
                tint = palette.onCanvas,
                modifier = Modifier
                    .size(22.dp)
                    .align(Alignment.Center)
            )
            if (!isDownloading) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .align(Alignment.TopEnd)
                        .background(palette.accent, CircleShape)
                        .border(1.5.dp, palette.canvasBackground, CircleShape)
                )
            }
        }
    }
}

// Fix 247 (Ask Any Question): the "Ask" button. Black pill in the same
// style as Open Counter, with a magnifier icon. The word types itself out
// again and again — the same looping reveal as the Arabic greeting above —
// so the eye is drawn to it and people notice they can ask anything here.
// Static "Ask" when reduce-motion is on.
@Composable
private fun AskButton(
    onClick: () -> Unit,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    val label = "Ask"
    var visibleChars by remember(reduceMotion) {
        mutableIntStateOf(if (reduceMotion) label.length else 0)
    }
    val labelAlpha = remember(reduceMotion) { Animatable(1f) }

    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            labelAlpha.snapTo(1f)
            visibleChars = label.length
            return@LaunchedEffect
        }
        while (true) {
            labelAlpha.snapTo(1f)
            visibleChars = 0
            delay(300L)
            for (count in 1..label.length) {
                visibleChars = count
                delay(160L)
            }
            delay(1800L)
            labelAlpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing)
            )
            visibleChars = 0
            delay(300L)
        }
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = palette.accent,
        contentColor = palette.onAccent,
        // Round 28 Area A F4: pin the spoken name to the
        // full label — the typewriter substring below
        // cycled the accessible name through "", "A",
        // "As", "Ask". The partial Text's own semantics
        // are cleared; the animation is unchanged.
        modifier = modifier
            .semantics { contentDescription = label }
            .testTag("home_ask_button")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = palette.onAccent,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = label.substring(0, visibleChars),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = palette.onAccent,
                maxLines = 1,
                modifier = Modifier
                    .graphicsLayer { alpha = labelAlpha.value }
                    .clearAndSetSemantics {}
            )
        }
    }
}

@Composable
private fun AnimatedArabicGreeting(
    reduceMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    val clusterEnds = remember { arabicGraphemeEndIndices(ARABIC_GREETING) }
    var visibleClusters by remember(reduceMotion) {
        mutableIntStateOf(if (reduceMotion) clusterEnds.size else 0)
    }
    val greetingAlpha = remember(reduceMotion) { Animatable(1f) }

    LaunchedEffect(reduceMotion) {
        if (!reduceMotion) {
            repeat(2) {
                greetingAlpha.snapTo(1f)
                visibleClusters = 0
                delay(200L)
                for (count in 1..clusterEnds.size) {
                    visibleClusters = count
                    delay(110L)
                }
                delay(2000L)
                greetingAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing)
                )
                visibleClusters = 0
                delay(300L)
            }
        greetingAlpha.snapTo(1f)
            visibleClusters = clusterEnds.size
        } else {
            greetingAlpha.snapTo(1f)
            visibleClusters = clusterEnds.size
        }
    }

    val displayedGreeting = when {
        reduceMotion || visibleClusters >= clusterEnds.size -> ARABIC_GREETING
        visibleClusters <= 0 -> ""
        else -> ARABIC_GREETING.substring(0, clusterEnds[visibleClusters - 1])
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        BoxWithConstraints(modifier = modifier) {
            var greetingFontSizeSp by remember(maxWidth) { mutableFloatStateOf(HOME_AYAT_BASE_FONT_SIZE_SP) }
            val currentStyle = MaterialTheme.typography.headlineMedium.copy(
                fontSize = greetingFontSizeSp.sp,
                lineHeight = (greetingFontSizeSp * 1.4f).sp,
                textAlign = TextAlign.Right,
                textDirection = TextDirection.Rtl
            )
            Box(contentAlignment = Alignment.CenterEnd) {
                Text(
                    text = ARABIC_GREETING,
                    style = currentStyle,
                    textAlign = TextAlign.Right,
                    maxLines = 2,
                    softWrap = true,
                    overflow = TextOverflow.Clip,
                    color = palette.onCanvas,
                    fontWeight = FontWeight.SemiBold,
                    onTextLayout = { layoutResult ->
                        if ((layoutResult.hasVisualOverflow || layoutResult.lineCount > 2) && greetingFontSizeSp > 11f) {
                            greetingFontSizeSp = (greetingFontSizeSp - 1f).coerceAtLeast(11f)
                        }
                    },
                    // Round 28 Area A F4: this invisible
                    // full-text sizer was a second spoken
                    // node — the greeting read twice (full
                    // sizer + partial visible). Sizer is
                    // layout-only now.
                    modifier = Modifier
                        .alpha(0f)
                        .clearAndSetSemantics {}
                )
                Text(
                    text = displayedGreeting,
                    style = currentStyle,
                    textAlign = TextAlign.Right,
                    maxLines = 2,
                    softWrap = true,
                    overflow = TextOverflow.Clip,
                    color = palette.onCanvas,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            alpha = greetingAlpha.value
                        }
                        // Round 28 Area A F4: the one spoken
                        // greeting node, always the full
                        // text — never the typewriter
                        // substring. (Plain semantics, not
                        // clearAndSet: the Text node's
                        // layout-result action must stay.)
                        .semantics {
                            contentDescription = ARABIC_GREETING
                        }
                        .testTag("home_arabic_greeting")
                )
            }
        }
    }
}

/**
 * Round 30 Area A F3: is this status text the
 * per-percent progress line from
 * AppUpdateManager.formatDownloadProgressText
 * ("Downloading 12.3 MB / 27.0 MB (45%)" or, with no
 * known total, "Downloading update (12.3 MB)...")?
 * Those re-emit as bytes land and must not ride a
 * live region; every state text ("Syncing...",
 * "Starting download...", "Downloading update...",
 * "Download complete...") carries no size/percent
 * and stays live. Pure for tests.
 */
internal fun isUpdateProgressText(text: String): Boolean =
    text.startsWith("Downloading ") &&
        (text.contains(" MB") || text.contains('%'))

@Composable
internal fun AppUpdateDialog(
    update: AppUpdateInfo,
    isPreparing: Boolean,
    isDownloading: Boolean,
    downloadProgress: Float?,
    downloadStatusText: String?,
    needsInstallPermission: Boolean,
    pendingInstallReady: Boolean,
    errorMessage: String?,
    forcedEscapeAvailable: Boolean = false,
    onUpdateNow: () -> Unit,
    onDismiss: () -> Unit,
    onMinimiseDownload: () -> Unit = {},
    onCancelDownload: () -> Unit
) {
    val palette = AppThemeColors.palette
    val busy = isPreparing || isDownloading
    // U-P3-2: a forced dialog is normally non-dismissible — unless its
    // escape hatch opened after repeated download failures, in which case
    // the user may dismiss it and keep using the app for this session.
    val canDismiss = !update.isForced || forcedEscapeAvailable
    Dialog(
        onDismissRequest = {
            if (canDismiss) {
                onDismiss()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = canDismiss,
            dismissOnClickOutside = canDismiss,
            usePlatformDefaultWidth = false
        )
    ) {
        // Round 26 Area A F3: the scrim was a nameless
        // full-screen clickable — TalkBack landed on an
        // unlabeled control covering the whole dialog.
        // A raw tap gesture keeps the pointer dismiss
        // with NO semantics node (clearAndSetSemantics on
        // this Box would clear the dialog card's own
        // semantics too, and would not remove the
        // same-node clickable semantics anyway — see
        // MonochromeComponents). Same pattern as the
        // milestone / group-celebration scrims.
        // rememberUpdatedState: canDismiss flips when the
        // forced-update escape hatch opens, and the
        // gesture detector must see the current value.
        val currentCanDismiss by rememberUpdatedState(canDismiss)
        val currentOnDismiss by rememberUpdatedState(onDismiss)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.scrim)
                .pointerInput(Unit) {
                    detectTapGestures {
                        if (currentCanDismiss) {
                            currentOnDismiss()
                        }
                    }
                }
                .testTag("app_update_dialog_scrim"),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .padding(horizontal = 24.dp, vertical = 24.dp)
                    .widthIn(max = 420.dp)
                    .heightIn(max = 600.dp)
                    .fillMaxWidth()
                    .border(1.dp, palette.strongBorder, RoundedCornerShape(16.dp))
                    // Round 27 Area A F2: consume taps on the
                    // card itself — without this, a tap on the
                    // card's empty area / changelog fell
                    // through to the scrim and dismissed the
                    // dialog (mid-download that marked it
                    // dismissed-for-later). Same consume-tap
                    // as the milestone / group-celebration
                    // cards; buttons inside still get their
                    // own taps first.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .testTag("app_update_dialog")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Version ${update.versionName} is available",
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("update_dialog_title")
                    )
                    if (update.changelog.isNotBlank()) {
                        Text(
                            text = update.changelog,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCard,
                            modifier = Modifier.testTag("update_dialog_changelog")
                        )
                    }
                    if (update.isForced) {
                        Text(
                            text = "This update contains a critical data-safety or bug fix and is required to continue.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCardSubtext,
                            modifier = Modifier.testTag("update_dialog_forced_notice")
                        )
                    }
                    if (isPreparing || isDownloading) {
                        if (downloadProgress != null && isDownloading) {
                            LinearProgressIndicator(
                                progress = { downloadProgress },
                                color = palette.accent,
                                trackColor = palette.track,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("update_download_progress_bar")
                            )
                        } else {
                            LinearProgressIndicator(
                                color = palette.accent,
                                trackColor = palette.track,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("update_download_progress_bar")
                            )
                        }
                        // Round 30 Area A F3: the status
                        // node is a polite live region
                        // (Round 29), but the per-percent
                        // progress text ("Downloading
                        // X / Y (pct%)", re-emitted every
                        // >=1%) rode the same node — up to
                        // ~100 announcements per download.
                        // State changes (preparing /
                        // downloading / complete) announce
                        // on the status node; the changing
                        // numbers get their own non-live
                        // node. The progress bar keeps its
                        // own semantics above.
                        val rawStatusText = downloadStatusText
                            ?: if (isPreparing) {
                                "Syncing your counts to cloud before updating..."
                            } else {
                                "Downloading update..."
                            }
                        val isProgressText = isDownloading &&
                            isUpdateProgressText(rawStatusText)
                        Text(
                            text = if (isProgressText) {
                                "Downloading update..."
                            } else {
                                rawStatusText
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onCardSubtext,
                            modifier = Modifier
                                .testTag("update_download_status_text")
                                .semantics {
                                    liveRegion =
                                        LiveRegionMode.Polite
                                }
                        )
                        if (isProgressText) {
                            Text(
                                text = rawStatusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.onCardSubtext,
                                modifier = Modifier.testTag(
                                    "update_download_progress_text"
                                )
                            )
                        }
                    }
                    if (pendingInstallReady && !busy &&
                        !needsInstallPermission
                    ) {
                        // Round 30 Area A F3: the complete
                        // state announces too (permission
                        // and error already have their own
                        // live nodes below).
                        Text(
                            text = downloadStatusText
                                ?: "Download complete",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onCardSubtext,
                            modifier = Modifier
                                .testTag("update_download_status_text")
                                .semantics {
                                    liveRegion =
                                        LiveRegionMode.Polite
                                }
                        )
                    }
                    if (needsInstallPermission) {
                        Text(
                            text = "Download complete. Allow 'Install unknown apps' for 1 Crore once in Settings so Android can install this update.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCard,
                            modifier = Modifier
                                .testTag("update_install_permission_notice")
                                .semantics {
                                    liveRegion =
                                        LiveRegionMode.Polite
                                }
                        )
                    }
                    if (errorMessage != null) {
                        Surface(
                            color = palette.subtleSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, palette.error, RoundedCornerShape(8.dp))
                        ) {
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.onCard,
                                modifier = Modifier
                                    .padding(10.dp)
                                    .testTag("update_error_banner")
                                    // Round 29 Area A F7:
                                    // errors assert.
                                    .semantics {
                                        liveRegion =
                                            LiveRegionMode.Assertive
                                    }
                            )
                        }
                    }
                    // Round 1 U-NEW-1 (user, 28 Nov): the download keeps running
                    // in the background while the user uses the app. This only
                    // hides the dialog — it does NOT cancel the download and does
                    // NOT mark it dismissed-for-later. The Home badge keeps showing
                    // progress, and the install popup comes back to the front by
                    // itself when the download finishes. Full-width row so the
                    // label never overflows on narrow phones.
                    // Round 32 Area A F5: hidden when the
                    // forced dialog has no escape yet —
                    // hideUpdateDialogTemporarily refuses
                    // there, so the button was a dead tap.
                    // Round 33 Area A minor: also while
                    // PREPARING (pre-install sync, up to
                    // 10s) — Later is disabled then and
                    // this was the only escape missing.
                    // Hiding cancels nothing; the install
                    // popup returns when ready.
                    if ((isDownloading || isPreparing) &&
                        canDismiss
                    ) {
                        TextButton(
                            onClick = onMinimiseDownload,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("update_minimise_download_button")
                        ) {
                            Text("Run in background", color = palette.onCardSubtext)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!update.isForced || forcedEscapeAvailable) {
                            if (isDownloading) {
                                TextButton(
                                    onClick = onCancelDownload,
                                    modifier = Modifier.testTag("update_cancel_download_button")
                                ) {
                                    Text("Cancel", color = palette.onCardSubtext)
                                }
                            } else {
                                TextButton(
                                    onClick = onDismiss,
                                    enabled = !isPreparing,
                                    modifier = Modifier.testTag("update_later_button")
                                ) {
                                    Text("Later", color = palette.onCardSubtext)
                                }
                            }
                        }
                        val actionLabel = when {
                            isPreparing -> "Syncing..."
                            isDownloading -> "Downloading..."
                            needsInstallPermission -> "Allow & Install"
                            pendingInstallReady -> "Install now"
                            else -> "Update now"
                        }
                        BlackPillButton(
                            text = actionLabel,
                            enabled = !busy,
                            onClick = onUpdateNow,
                            modifier = Modifier.testTag("update_now_button")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeCustomCounterRow(
    counter: CustomCounterEntity,
    onClick: () -> Unit
) {
    val palette = AppThemeColors.palette
    // Round 41 Area A F4: Home row clamped pair.
    val displayCurrent = boundedDisplayCount(counter.currentCount)
    val displayTarget = boundedDisplayCustomTarget(counter.targetCount)
    val ratio = (displayCurrent.toDouble() / displayTarget.toDouble())
        .toFloat()
        .coerceIn(0f, 1f)
    // Round 1 Area A: never show 100.0% before the counter completes.
    val pct = String.format(
        Locale.US, "%.1f%%",
        if (displayCurrent < displayTarget) minOf(ratio * 100f, 99.9f) else ratio * 100f
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // Round 27 Area A F3: button role + named action
            // so TalkBack announces what the row opens.
            .clickable(
                role = Role.Button,
                onClickLabel = "Open " +
                    boundedNameForDisplay(counter.name, "Counter"),
                onClick = onClick
            )
            .minimumInteractiveComponentSize()
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag(
                "home_custom_counter_" +
                    boundedIdForTag(counter.id)
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = boundedNameForDisplay(
                    counter.name, "Counter"
                ),
                style = MaterialTheme.typography.titleMedium,
                color = palette.onCard,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "${formatNumber(displayCurrent)} / ${formatNumber(displayTarget)} · $pct",
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(palette.track)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(ratio.coerceAtLeast(if (displayCurrent > 0L) 0.01f else 0f))
                    .fillMaxHeight()
                    .background(palette.accent, RoundedCornerShape(999.dp))
            )
        }
    }
}

@Composable
fun FloatingButtonHomeToggleRow(
    isEnabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    // Fix 172 (Round 10 L5-P2-2): name of the group the running pill is
    // counting to, or null when Main (or nothing) runs. Shown in the row so
    // the user can see the active target instead of a bare ON.
    activeGroupName: String? = null
) {
    val palette = AppThemeColors.palette
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .clickable(role = Role.Switch, onClick = onToggle)
            .semantics {
                contentDescription = "Floating button"
                stateDescription = if (isEnabled) "On" else "Off"
            }
            .testTag("home_floating_button_row")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(palette.accent)
                ) {
                    SmallOneCroreLogoGlyph(modifier = Modifier.size(20.dp))
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Floating button",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        // Round 40 Area B: bounded display
                        // name (80 + ellipsis), raw state
                        // name untouched.
                        text = if (activeGroupName != null) {
                            "Group: ${boundedNameForDisplay(activeGroupName, "Group")} — ON"
                        } else {
                            "Count Durood over WhatsApp or any app"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCardSubtext
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Round 24 Area A F3: visual only — the row
            // above is the one labeled Role.Switch node.
            // This pill used to carry its own unlabeled
            // clickable, so TalkBack landed on a second,
            // nameless toggle inside the switch. No
            // clickable and no testTag here; tests drive
            // the row tag.
            Surface(
                color = if (isEnabled) palette.accent else palette.cardSurface,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.border(
                    width = 1.dp,
                    color = if (isEnabled) palette.accent else palette.hairline,
                    shape = RoundedCornerShape(999.dp)
                )
            ) {
                Text(
                    text = if (isEnabled) "ON" else "OFF",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isEnabled) palette.onAccent else palette.onCard,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }
    }
}

// Fix 255 (AK Qurbat brand): WhatsApp order link for the Home brand card.
// Pre-filled salaam, so the user only has to press Send.
// Owner correction 15 Dec 2026 10:49 PKT: the app order place shows ONE
// number only — 0327-7375491 IN PLACE OF the previous number, not both.
// Round 17 Area C (P3): the prefilled salam carries airaab
// (Arabic is always written with airaab) —
// اَلسَّلَامُ عَلَيْكُمْ وَرَحْمَةُ اللّٰهِ وَبَرَكَاتُهُ
internal const val AK_QURBAT_ORDER_URL =
    "https://wa.me/923277375491?text=%D8%A7%D9%8E%D9%84%D8%B3%D9%8E%D9%91%D9%84%D9%8E%D8%A7%D9%85%D9%8F%20%D8%B9%D9%8E%D9%84%D9%8E%D9%8A%D9%92%D9%83%D9%8F%D9%85%D9%92%20%D9%88%D9%8E%D8%B1%D9%8E%D8%AD%D9%92%D9%85%D9%8E%D8%A9%D9%8F%20%D8%A7%D9%84%D9%84%D9%91%D9%B0%D9%87%D9%90%20%D9%88%D9%8E%D8%A8%D9%8E%D8%B1%D9%8E%D9%83%D9%8E%D8%A7%D8%AA%D9%8F%D9%87%D9%8F"

/**
 * Round 25 Area A F6: the AK Qurbat website pill.
 * It was a bare clickable Box: no Role (TalkBack did
 * not announce a button), ~26dp tall (below the 48dp
 * minimum touch target), and in the invalid
 * "Coming Soon" state a DISABLED clickable — an
 * actionable-looking node that does nothing.
 * Now: valid = one Role.Button node with a 48dp
 * minimum target (the visual pill stays compact,
 * centred inside the target); invalid = plain
 * non-actionable text in the same 48dp slot (no
 * clickable, no role, no Disabled semantics), dimmed
 * as before (Round 11 D-NEW-1).
 */
@Composable
internal fun AkQurbatWebsitePill(
    text: String,
    websiteUrlValid: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    Box(
        modifier = modifier
            .padding(top = 4.dp)
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .then(
                if (websiteUrlValid) {
                    Modifier.clickable(
                        role = Role.Button,
                        onClickLabel = "Open AK Qurbat website",
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            )
            .testTag("home_ak_qurbat_website_button"),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .alpha(if (websiteUrlValid) 1f else 0.6f)
                .border(
                    1.dp,
                    Color(0xFFB8860B),
                    RoundedCornerShape(50)
                )
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = palette.onCanvas,
                // Round 11 Lane D (D-NEW-2): overflow guard.
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // Round 28 Area A F4: the "Coming Soon"
                // dots animate 0-3; the spoken text stays
                // the plain label without cycling dots.
                modifier = Modifier.semantics {
                    contentDescription = text.trimEnd('.')
                }
            )
        }
    }
}

// Fix 255 (AK Qurbat brand): permanent brand card on Home, below the stats
// grid and above the counter buttons. Black + gold (brand identity), exact
// transparent gold monogram — the logo file is used as-is, no changes.
// "AK Qurbat" bold, Urdu tagline, "First try, then fly", Order Now → WhatsApp.
@Composable
private fun AkQurbatBrandCard(
    reduceMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // Fix 323 Item F: the card is transparent (Fix 271, grid shows
    // through), so its text must follow the palette — the hardcoded
    // black was invisible on a dark phone. The black logo is tinted
    // white in dark mode below.
    val palette = AppThemeColors.palette
    // Fix 260: the website pill reads its text + link from qa_config so
    // the owner flips "Coming Soon" to "Visit" with no app update.
    var websiteConfig by remember { mutableStateOf(QaConfig()) }
    LaunchedEffect(Unit) {
        websiteConfig = QaConfigStore.fetch(context)
    }
    // Round 10 Area C: the qa_config website URL was opened
    // unvalidated — a mistyped or poisoned value (http:,
    // javascript:, intent:, a userinfo spoof) reached ACTION_VIEW
    // as-is. Same strict HTTPS rule as Ask links; an invalid URL
    // keeps the pill in its dimmed "Coming Soon" state.
    val websiteUrlValid = isAllowedAskLink(websiteConfig.websiteUrl)
    // Fix 260: "Coming Soon" dots animate in a loop inside the pill
    // (static when reduce-motion, and never on the Visit state once a
    // website URL is set in qa_config).
    var comingSoonDots by remember { mutableIntStateOf(0) }
    LaunchedEffect(websiteUrlValid, reduceMotion) {
        if (reduceMotion || websiteUrlValid) {
            comingSoonDots = 0
            return@LaunchedEffect
        }
        while (true) {
            delay(450L)
            comingSoonDots = (comingSoonDots + 1) % 4
        }
    }
    // Fix 255b: "First try, then fly" loops the Ask-button typewriter so
    // attention keeps landing on it (static full text when reduce-motion).
    // Fix 260: owner 3 Dec 07:15 PKT — slogan stays in place, words in
    // Title Case, NO comma: "First Try Then Fly" (first letter big).
    val flyLabel = "First Try Then Fly"
    var flyVisibleChars by remember(reduceMotion) {
        mutableIntStateOf(if (reduceMotion) flyLabel.length else 0)
    }
    val flyAlpha = remember(reduceMotion) { Animatable(1f) }

    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            flyAlpha.snapTo(1f)
            flyVisibleChars = flyLabel.length
            return@LaunchedEffect
        }
        while (true) {
            flyAlpha.snapTo(1f)
            flyVisibleChars = 0
            delay(300L)
            for (count in 1..flyLabel.length) {
                flyVisibleChars = count
                delay(90L)
            }
            delay(1800L)
            flyAlpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing)
            )
            flyVisibleChars = 0
            delay(300L)
        }
    }
    // Fix 271 (owner 3 Dec 11:47 PKT — screenshot, green circle round the
    // whole card): the card's WHITE background is gone. The card is now
    // transparent so the Home's faint grid shows straight through it —
    // and with the logo itself transparent (Fix 268), no white box can
    // appear anywhere in the card. Gold border stays so the card keeps
    // its shape on the grid; black text + black Order Now stay as-is
    // (the grid background is light, so both stay readable).
    Surface(
        color = Color.Transparent,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFFB8860B), RoundedCornerShape(16.dp))
            .testTag("home_ak_qurbat_card")
    ) {
        // Fix 264 (owner 3 Dec 07:57 PKT): whole card section a bit
        // smaller — tighter padding + shorter Order Now + smaller gaps.
        // Title, tagline, slogan, pill and Order Now itself stay as-is.
        Column(modifier = Modifier.padding(12.dp)) {
            // Fix 265b (owner 3 Dec 08:17 PKT: "code parh ke jahan issue
            // ho wahan set karo"): I read the whole card — the issue is
            // the logo was trapped in ONE row's height (64dp) next to the
            // title, so it could never render big/clear and its faint
            // spray looked "half". Fix: the logo now spans the FULL height
            // of the text block on the left (80dp), with the brand name
            // above the taglines on the right (his 08:14 words: taglines
            // right, logo in their place, "AK Qurbat" above). Card is now
            // genuinely small (~152dp vs code 96's ~178dp) AND the logo is
            // big and clear. Tagline fits on one line in the wide column.
            // (Fix 287: the box is now 96dp square — the v5 drawable is a
            // 512x512 canvas with the art 512x349 inside, so the art
            // renders 96dp wide. Supersedes the 80dp box above.)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Fix 287 (owner order 3 Dec 20:26 PKT): the v5 drawable is
                // built from HIS OWN light-bg reference, so the AK letters
                // are bold hollow bands (never solid-filled), the mist is
                // light silver and QURBAT reads. Box is 96dp square — the
                // drawable is a 512x512 canvas with the art 512x349 inside,
                // so Fit renders the art 96dp wide. (Supersedes the old
                // "logo must NOT get bigger" order and the 80x61.25 box.)
                Image(
                    painter = painterResource(id = R.drawable.ak_qurbat_logo_black),
                    // Round 29 Area A F6: decorative —
                    // the "AK Qurbat" title sits right
                    // beside it; TalkBack read the name
                    // twice in a row.
                    contentDescription = null,
                    // Fix 323 Item F: the only logo drawable is black —
                    // tint it white on a dark phone (the art is black on
                    // transparent, so the tint inverts it cleanly).
                    colorFilter = if (isSystemInDarkTheme()) ColorFilter.tint(Color.White) else null,
                    modifier = Modifier.width(96.dp).height(96.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "AK Qurbat",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Black,
                            color = palette.onCanvas,
                            // Round 11 Lane D (D-NEW-2): overflow guard.
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        // Fix 260: website pill in the card's top-right empty space.
                        // "Coming Soon" now; when websiteUrl is set in qa_config it
                        // shows the cloud text and opens the link — no app update.
                        // Round 25 F6: Role.Button + 48dp target
                        // when valid, non-actionable when not
                        // (see AkQurbatWebsitePill).
                        AkQurbatWebsitePill(
                            text = websiteConfig.websiteButtonText +
                                if (!websiteUrlValid) {
                                    ".".repeat(comingSoonDots)
                                } else {
                                    ""
                                },
                            websiteUrlValid = websiteUrlValid,
                            onClick = {
                                // Round 32 Area A F10: no
                                // browser used to fail
                                // silently (the Order button
                                // already Toasts) — say so.
                                val opened = runCatching {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(
                                                percentEncodeNonAsciiUrlSuffix(
                                                    websiteConfig.websiteUrl
                                                ) ?: websiteConfig
                                                    .websiteUrl.trim()
                                            )
                                        ).apply {
                                            addFlags(
                                                Intent.FLAG_ACTIVITY_NEW_TASK
                                            )
                                        }
                                    )
                                    true
                                }.getOrDefault(false)
                                if (!opened) {
                                    Toast.makeText(
                                        context,
                                        "Could not open the website. Please install a browser and try again.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "ہر سانس میں قربت کا احساس",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = palette.onCanvas.copy(alpha = 0.85f),
                        maxLines = 1,
                        // Round 11 Lane D (D-NEW-2): was maxLines = 1 with
                        // default Clip — now ellipsises instead of clipping
                        // mid-word under large font scale.
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = flyLabel.substring(0, flyVisibleChars),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCanvas.copy(alpha = 0.75f),
                        // Round 28 Area A F4: spoken slogan
                        // is the full line, not the
                        // typewriter substring.
                        modifier = Modifier
                            .graphicsLayer { alpha = flyAlpha.value }
                            .semantics {
                                contentDescription = flyLabel
                            }
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            BlackPillButton(
                // Owner 16 Dec 2026: button par sirf "Order Now"
                // show ho, number peeche rahe (tap = WhatsApp).
                text = "Order Now",
                onClick = {
                    // Round 17 Area C (P3): no WhatsApp/browser
                    // used to fail silently — the tap looked
                    // dead. Say so in proper English.
                    val opened = runCatching {
                        context.startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(AK_QURBAT_ORDER_URL)
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                        true
                    }.getOrDefault(false)
                    if (!opened) {
                        Toast.makeText(
                            context,
                            "Could not open WhatsApp. Please install WhatsApp or a browser and try again.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                },
                reduceMotion = reduceMotion,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                maxLines = 1,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_ak_qurbat_order_button")
            )
        }
    }
}

@Composable
private fun HomeMetricCell(
    label: String,
    value: String,
    subtext: String,
    modifier: Modifier = Modifier
) {
    val palette = AppThemeColors.palette
    Column(
        modifier = modifier.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = palette.onCardSubtext
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = palette.onCard,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = subtext,
            style = MaterialTheme.typography.labelMedium,
            color = palette.onCardSubtext
        )
    }
}
