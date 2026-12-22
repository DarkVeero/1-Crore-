package com.example.ui.components

import android.app.ActivityManager
import android.content.Context
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.boundedDisplayCount
import com.example.boundedDisplayCustomTarget
import com.example.boundedDisplayTotal
import com.example.saturatingAddLong
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.CharcoalDivider
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin

@Volatile
private var lowRamOverrideForTest: Boolean? = null

fun setLowRamDeviceOverrideForTest(overrideValue: Boolean?) {
    lowRamOverrideForTest = overrideValue
}

fun isLowEndOrLowRamDevice(context: Context): Boolean {
    lowRamOverrideForTest?.let { return it }
    return try {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val lowCores = Runtime.getRuntime().availableProcessors() <= 2
        isLowRam || lowCores
    } catch (_: Exception) {
        false
    }
}

@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: Exception) {
            false
        }
    }
}

// Fix 122 (Round 7 U-P3-4/U-P3-5): these formatters were allocated on
// every call — formatNumber runs on every counter/Home recomposition.
// Round 2 Area A P3-14: NumberFormat/SimpleDateFormat are NOT
// thread-safe and formatNumber is called off Main too (widget
// provider binder thread, floating service, background sync
// messages) — a shared instance corrupts output under concurrency.
// One instance per thread instead.
private val cachedNumberFormat = ThreadLocal.withInitial<NumberFormat> {
    NumberFormat.getNumberInstance(Locale.US)
}
private val cachedSyncTimeFormat = ThreadLocal.withInitial<SimpleDateFormat> {
    SimpleDateFormat("dd MMM, h:mm a", Locale.getDefault())
}

fun formatNumber(value: Long): String = cachedNumberFormat.get()!!.format(value)

/**
 * Round 40 Area A F7: plausible last-synced bound,
 * boundedCloudMillis-style (2000-01-01 .. now + 7
 * days). A corrupt far-future/ancient stamp showed
 * a nonsense raw date (and "Last synced: <year
 * 99999>"); it now reads as not synced. A stamp
 * modestly ahead (clock moved back) still shows
 * its actual date, as before. Pure for tests.
 */
internal fun isPlausibleSyncMillis(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis()
): Boolean =
    // Round 60 Area A F1: 2100 ceiling cap —
    // a wall near Long.MAX made a Long.MAX
    // last-synced stamp plausible and the
    // sync line formatted a nonsense date.
    millis >= 946_684_800_000L &&
        millis <= minOf(
            saturatingAddLong(
                nowMillis, 7L * 24L * 60L * 60L * 1000L
            ),
            com.example.data.BackupCodec
                .MAX_PLAUSIBLE_MILLIS
        )

fun formatSyncTime(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis()
): String {
    if (!isPlausibleSyncMillis(millis, nowMillis)) {
        return "Not synced yet"
    }
    val diff = nowMillis - millis
    return when {
        // Round 20 Area A P3-7: a future stamp (clock
        // moved back / restored backup) is not "Just
        // now" — show the actual date.
        diff < 0L ->
            cachedSyncTimeFormat.get()!!.format(Date(millis))
        diff < 60_000L -> "Just now"
        diff < 3_600_000L -> "${diff / 60_000L}m ago"
        else -> cachedSyncTimeFormat.get()!!.format(Date(millis))
    }
}

private data class CachedGridCell(
    val col: Int,
    val row: Int,
    val phaseOffset: Float
)

internal const val FAINT_GRID_SETTLE_DURATION_MS = 4_000
internal const val FAINT_GRID_OSCILLATION_AMPLITUDE_DP = 7f
// Single source of truth for the grid cell size: the splash drift (SplashScreen.kt)
// moves exactly one cell, so it must use this constant, never a literal 32.dp.
internal const val FAINT_GRID_SPACING_DP = 32

@Composable
fun FaintGridBackground(
    modifier: Modifier = Modifier,
    gridSpacing: Dp = FAINT_GRID_SPACING_DP.dp,
    reduceMotion: Boolean = rememberReduceMotion(),
    driftDurationMs: Int = FAINT_GRID_SETTLE_DURATION_MS,
    pulseDurationMs: Int = FAINT_GRID_SETTLE_DURATION_MS,
    minSquareAlpha: Float = 0.004f,
    maxSquareAlphaDelta: Float = 0.012f
) {
    val context = LocalContext.current
    val palette = AppThemeColors.palette
    val canvasBgState = rememberUpdatedState(palette.canvasBackground)
    val cellInkState = rememberUpdatedState(palette.onCanvas)
    val gridHairlineState = rememberUpdatedState(palette.canvasGridHairline)

    val isLowRam = remember(context) { isLowEndOrLowRamDevice(context) }
    val staticMode = reduceMotion || isLowRam

    val oscillationFractionState = if (staticMode) {
        null
    } else {
        val gridAnimatable = remember { Animatable(-1f) }
        LaunchedEffect(Unit) {
            gridAnimatable.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 4_000, easing = EaseInOutSine)
            )
        }
        gridAnimatable.asState()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("faint_grid_background")
            .drawWithCache {
                val stepPx = gridSpacing.toPx().coerceAtLeast(8f)
                val amplitudePx = FAINT_GRID_OSCILLATION_AMPLITUDE_DP.dp.toPx()
                val cols = ceil(size.width / stepPx).toInt() + 2
                val rows = ceil(size.height / stepPx).toInt() + 3
                val cellSide = (stepPx - 2f).coerceAtLeast(1f)
                val cellSize = Size(cellSide, cellSide)

                val sparseCells = buildList {
                    for (c in -1 until cols) {
                        for (r in -2 until rows) {
                            val hash = ((c * 73856093) xor (r * 19349663)) and 0x7FFFFFFF
                            if (hash % 7 == 0) {
                                add(
                                    CachedGridCell(
                                        col = c,
                                        row = r,
                                        phaseOffset = (hash % 13) * 0.48f
                                    )
                                )
                            }
                        }
                    }
                }

                onDrawBehind {
                    val canvasBg = canvasBgState.value
                    val cellInk = cellInkState.value
                    val gridLineColor = gridHairlineState.value
                    drawRect(color = canvasBg)
                    // Read infinite animation value inside draw phase ONLY (zero recompositions)
                    val fraction = if (staticMode) 0f else (oscillationFractionState?.value ?: 0f)
                    val offsetYPx = fraction * amplitudePx
                    val pulsePhase = (fraction + 1f) * 0.5f * PI.toFloat()

                    for (i in sparseCells.indices) {
                        val cell = sparseCells[i]
                        val wave = (sin(pulsePhase + cell.phaseOffset) + 1f) * 0.5f
                        val alpha = minSquareAlpha + wave * maxSquareAlphaDelta
                        val left = cell.col * stepPx
                        val top = cell.row * stepPx + offsetYPx
                        if (top + cellSide >= 0f && top <= size.height) {
                            drawRect(
                                color = cellInk.copy(alpha = alpha),
                                topLeft = Offset(left + 1f, top + 1f),
                                size = cellSize
                            )
                        }
                    }

                    var x = 0f
                    while (x <= size.width) {
                        drawLine(
                            color = gridLineColor,
                            start = Offset(x, 0f),
                            end = Offset(x, size.height),
                            strokeWidth = 1f
                        )
                        x += stepPx
                    }
                    var y = offsetYPx - stepPx
                    while (y <= size.height + stepPx) {
                        if (y >= 0f && y <= size.height) {
                            drawLine(
                                color = gridLineColor,
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = 1f
                            )
                        }
                        y += stepPx
                    }
                }
            }
    )
}

@Composable
fun BlackPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    // Round 24 Area A F1: disabled LOOK while staying
    // enabled — the submit-attempt confirm must take the
    // tap (to reveal what's missing) and announce as an
    // enabled button, not a disabled one. A truly
    // disabled Button merged its Disabled semantics into
    // the attempt wrapper (clearAndSetSemantics clears
    // descendants only, and Button's semantics sit on
    // the same node), so TalkBack said "disabled" for a
    // control that does act on tap.
    visualDisabled: Boolean = false,
    reduceMotion: Boolean = rememberReduceMotion(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
    maxLines: Int = Int.MAX_VALUE
) {
    val palette = AppThemeColors.palette
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled && !visualDisabled) 0.97f else 1f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 150, easing = FastOutSlowInEasing),
        label = "pill_scale"
    )

    if (visualDisabled) {
        // Round 25 Area A F5, cluster A round 2: the
        // attempt-state pill must carry NO click
        // semantics of its own. A Material Button is a
        // merging-semantics boundary: the wrapper's
        // clearAndSetSemantics absorbs it in the merged
        // tree, but the unmerged tree still held TWO
        // clickable nodes for one control (wrapper +
        // Button), so keyboard/TalkBack could land
        // twice. This branch is a plain tap surface —
        // pointer + key handling, ripple, focus — with
        // no OnClick/Role semantics at all; the
        // SubmitAttemptWrapper node is the single
        // clickable in both trees. Touch and Enter/
        // Space still route to onClick (the attempt).
        Box(
            contentAlignment = Alignment.Center,
            modifier = modifier
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(palette.hairline)
                .indication(interactionSource, ripple())
                .focusable(
                    enabled = enabled,
                    interactionSource = interactionSource
                )
                .onKeyEvent { event ->
                    if (enabled &&
                        event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter ||
                            event.key == Key.NumPadEnter ||
                            event.key == Key.Spacebar)
                    ) {
                        onClick()
                        true
                    } else {
                        false
                    }
                }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures(
                        onPress = { offset ->
                            val press =
                                PressInteraction.Press(offset)
                            interactionSource.emit(press)
                            val released = tryAwaitRelease()
                            interactionSource.emit(
                                if (released) {
                                    PressInteraction.Release(press)
                                } else {
                                    PressInteraction.Cancel(press)
                                }
                            )
                        },
                        onTap = { onClick() }
                    )
                }
                .padding(contentPadding)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = palette.onCardSubtext,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis
            )
        }
        return
    }

    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (visualDisabled) {
                palette.hairline
            } else {
                palette.accent
            },
            contentColor = if (visualDisabled) {
                palette.onCardSubtext
            } else {
                palette.onAccent
            },
            disabledContainerColor = palette.hairline,
            disabledContentColor = palette.onCardSubtext
        ),
        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
        contentPadding = contentPadding,
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun WhiteBorderPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    reduceMotion: Boolean = rememberReduceMotion(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    maxLines: Int = Int.MAX_VALUE
) {
    val palette = AppThemeColors.palette
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 150, easing = FastOutSlowInEasing),
        label = "outlined_pill_scale"
    )

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, if (enabled) palette.strongBorder else palette.hairline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = palette.cardSurface,
            contentColor = palette.onCard,
            disabledContentColor = palette.onCardSubtext
        ),
        contentPadding = contentPadding,
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis
        )
    }
}

fun formatPendingSyncSummary(
    pendingDuroodCount: Long,
    pendingDaysCount: Int
): String {
    // Round 41 Area A F4: corrupt negative pending
    // never renders (badge/summary choke).
    val cleanPendingCount = boundedDisplayTotal(
        pendingDuroodCount
    )
    val cleanPendingDays = pendingDaysCount.coerceAtLeast(0)
    return if (cleanPendingCount > 0L && cleanPendingDays > 0) {
        val dayWord = if (cleanPendingDays == 1) "day" else "days"
        "${formatNumber(cleanPendingCount)} Durood ($cleanPendingDays $dayWord) pending"
    } else if (cleanPendingCount > 0L) {
        "${formatNumber(cleanPendingCount)} Durood pending"
    } else if (cleanPendingDays > 0) {
        val dayWord = if (cleanPendingDays == 1) "day" else "days"
        "$cleanPendingDays $dayWord pending"
    } else {
        "Pending upload"
    }
}

/**
 * Round 21 Area A P3-3: Home LAST SYNCED subtext. Never
 * "Up to date" under a "Not synced yet" value — a phone
 * that has never synced with nothing pending says so
 * plainly instead of claiming currency.
 */
fun homeLastSyncedSubtext(
    hasPendingSync: Boolean,
    lastSyncedAtMillis: Long,
    pendingDuroodCount: Long = 0L,
    pendingDaysCount: Int = 0
): String = when {
    hasPendingSync -> formatPendingSyncSummary(
        pendingDuroodCount, pendingDaysCount
    )
    // F7: corrupt stamp reads as never synced.
    !isPlausibleSyncMillis(lastSyncedAtMillis) ->
        "Nothing pending"
    else -> "Up to date"
}

/** P3-3: Settings sync line — never the contradictory
 *  "Last synced: Not synced yet". */
fun settingsSyncStatusLine(
    lastSyncedAtMillis: Long,
    hasPendingSync: Boolean,
    pendingDuroodCount: Long = 0L,
    pendingDaysCount: Int = 0
): String {
    val base = if (!isPlausibleSyncMillis(lastSyncedAtMillis)) {
        "Not synced yet"
    } else {
        "Last synced: ${formatSyncTime(lastSyncedAtMillis)}"
    }
    return if (hasPendingSync) {
        base + " · " + formatPendingSyncSummary(
            pendingDuroodCount, pendingDaysCount
        )
    } else {
        base
    }
}

/**
 * P3-3: estimated duration wording. Under a year shows
 * days (never "≈ 0.0 years" at a high daily target);
 * ~1 year is singular ("≈ 1.0 year", never "1.0
 * years"); non-positive / non-finite shows "—".
 */
fun formatEstimatedDuration(years: Double): String {
    if (!years.isFinite() || years <= 0.0) return "—"
    val days = kotlin.math.ceil(years * 365.0).toLong()
        .coerceAtLeast(1L)
    if (days < 365L) {
        return "≈ $days ${if (days == 1L) "day" else "days"}"
    }
    val rounded = kotlin.math.round(years * 10.0) / 10.0
    val text = String.format(
        java.util.Locale.US, "%.1f", rounded
    )
    return "≈ $text ${if (rounded == 1.0) "year" else "years"}"
}

fun formatOfflineSyncBadgeLabel(
    isOnline: Boolean,
    hasPendingSync: Boolean,
    isSyncing: Boolean,
    lastSyncedAtMillis: Long,
    pendingSyncDuroodCount: Long = 0L,
    pendingSyncDaysCount: Int = 0
): String {
    val pendingDetail = if (hasPendingSync && (pendingSyncDuroodCount > 0L || pendingSyncDaysCount > 0)) {
        formatPendingSyncSummary(pendingSyncDuroodCount, pendingSyncDaysCount)
    } else {
        null
    }
    return when {
        isSyncing -> "Syncing..."
        !isOnline -> if (pendingDetail != null) {
            "Offline · $pendingDetail · Saved on phone, will sync"
        } else {
            "Offline · Saved on phone, will sync"
        }
        hasPendingSync -> if (pendingDetail != null) {
            "Saved on phone · $pendingDetail, will sync"
        } else {
            "Saved on phone, will sync"
        }
        // P3-7: never "Synced · Not synced yet".
        // F7: corrupt stamp likewise.
        !isPlausibleSyncMillis(lastSyncedAtMillis) ->
            "Not synced yet"
        else -> "Synced · ${formatSyncTime(lastSyncedAtMillis)}"
    }
}

@Composable
fun OfflineSyncBadge(
    isOnline: Boolean,
    hasPendingSync: Boolean,
    isSyncing: Boolean,
    lastSyncedAtMillis: Long,
    modifier: Modifier = Modifier,
    pendingSyncDuroodCount: Long = 0L,
    pendingSyncDaysCount: Int = 0
) {
    val palette = AppThemeColors.palette
    val label = formatOfflineSyncBadgeLabel(
        isOnline = isOnline,
        hasPendingSync = hasPendingSync,
        isSyncing = isSyncing,
        lastSyncedAtMillis = lastSyncedAtMillis,
        pendingSyncDuroodCount = pendingSyncDuroodCount,
        pendingSyncDaysCount = pendingSyncDaysCount
    )
    val isFilledDot = isOnline && !hasPendingSync && !isSyncing

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .background(palette.subtleSurface, RoundedCornerShape(999.dp))
            .border(1.dp, palette.hairline, RoundedCornerShape(999.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {}
            .testTag("offline_sync_badge")
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(if (isFilledDot) palette.accent else palette.cardSurface, CircleShape)
                .border(1.dp, if (isFilledDot) palette.accent else palette.strongBorder, CircleShape)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (!isOnline || hasPendingSync) palette.onCard else palette.onCardSubtext
        )
    }
}

@Composable
fun RollingNumberText(
    value: Long,
    style: TextStyle,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = rememberReduceMotion(),
    color: Color = AppThemeColors.palette.onCanvas
) {
    val formatted = formatNumber(value)
    // Rapid taps (< 250ms apart) skip the per-digit slide+fade and update instantly.
    // lastChangeMillis is a plain holder (not State); updating it does not recompose.
    val lastChangeHolder = remember { object { var millis: Long = 0L } }
    val skipDigitAnimation = remember(value) {
        val now = System.currentTimeMillis()
        val skip = lastChangeHolder.millis != 0L && now - lastChangeHolder.millis < 250L
        lastChangeHolder.millis = now
        skip
    }
    // Round 28 Area A F3: one spoken node with the full
    // formatted number. The per-digit Text nodes below
    // made TalkBack read the count digit by digit
    // ("1", "2", ",", "3"...); clearAndSetSemantics
    // drops those and pins the whole number. Visuals
    // (digit slide/fade) are unchanged.
    val numberSemantics = Modifier.clearAndSetSemantics {
        contentDescription = formatted
    }
    if (reduceMotion) {
        Text(
            text = formatted,
            style = style,
            color = color,
            modifier = modifier.then(numberSemantics)
        )
        return
    }

    Row(
        modifier = modifier.then(numberSemantics),
        verticalAlignment = Alignment.CenterVertically
    ) {
        formatted.forEachIndexed { index, ch ->
            val placeFromRight = formatted.length - 1 - index
            key(placeFromRight) {
                if (ch.isDigit()) {
                    AnimatedContent(
                        targetState = ch,
                        transitionSpec = {
                            if (skipDigitAnimation) EnterTransition.None togetherWith ExitTransition.None else
                            (slideInVertically(
                                animationSpec = tween(180, easing = EaseOutCubic)
                            ) { height -> height / 2 } + fadeIn(tween(150, easing = EaseOutCubic)))
                                .togetherWith(
                                    slideOutVertically(
                                        animationSpec = tween(150, easing = FastOutSlowInEasing)
                                    ) { height -> -height / 2 } + fadeOut(tween(120, easing = FastOutSlowInEasing))
                                )
                        },
                        label = "digit_$placeFromRight"
                    ) { digit ->
                        Text(
                            text = digit.toString(),
                            style = style,
                            color = color
                        )
                    }
                } else {
                    Text(
                        text = ch.toString(),
                        style = style,
                        color = color
                    )
                }
            }
        }
    }
}

@Composable
fun DailyProgressRing(
    todayCount: Long,
    dailyTarget: Int,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = rememberReduceMotion(),
    content: @Composable () -> Unit
) {
    DailyProgressRing(
        todayCount = todayCount,
        dailyTarget = dailyTarget.toLong(),
        modifier = modifier,
        reduceMotion = reduceMotion,
        content = content
    )
}

@Composable
fun DailyProgressRing(
    todayCount: Long,
    dailyTarget: Long,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = rememberReduceMotion(),
    content: @Composable () -> Unit
) {
    // Round 41 Area A F4: ring judged on clamped
    // count/target (custom target cap; daily
    // targets arrive already <= ONE_CRORE).
    val targetLong = boundedDisplayCustomTarget(dailyTarget)
    val displayToday = boundedDisplayCount(todayCount)
    val rawProgress = (displayToday.toDouble() / targetLong.toDouble()).toFloat().coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = rawProgress,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 250, easing = FastOutSlowInEasing),
        label = "ring_progress"
    )

    var prevCompleted by remember { mutableStateOf(displayToday >= targetLong) }
    var pulseTrigger by remember { mutableStateOf(false) }

    LaunchedEffect(displayToday, targetLong) {
        val nowCompleted = displayToday >= targetLong
        if (!prevCompleted && nowCompleted && !reduceMotion) {
            pulseTrigger = true
            kotlinx.coroutines.delay(240L)
            pulseTrigger = false
        }
        prevCompleted = nowCompleted
    }

    val ringScale by animateFloatAsState(
        targetValue = if (pulseTrigger) 1.045f else 1f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 240, easing = FastOutSlowInEasing),
        label = "ring_pulse"
    )

    val palette = AppThemeColors.palette
    val ringTrackColor = palette.track
    val ringProgressColor = palette.accent

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.graphicsLayer {
            scaleX = ringScale
            scaleY = ringScale
        }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 6.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
                color = ringTrackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
            if (animatedProgress > 0f) {
                drawArc(
                    color = ringProgressColor,
                    startAngle = -90f,
                    sweepAngle = 360f * animatedProgress,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }
        content()
    }
}
