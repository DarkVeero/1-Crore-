package com.example.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FAINT_GRID_SPACING_DP
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.isLowEndOrLowRamDevice
import com.example.ui.components.rememberReduceMotion
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PureBlack
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

enum class SplashIntroStage {
    TILE_READY,
    DOT_DROP,
    ONE_REVEAL,
    BODY_TASBEEH_REVEAL,
    FOOTER_CREDIT,
    RING_SPIN,
    WAVE_WIPE,
    HOME_SETTLE,
    COMPLETE
}

data class SplashFrameValues(
    val dotT: Float,
    val oneT: Float,
    val bodyT: Float,
    val creditT: Float,
    val ringT: Float,
    val waveProgress: Float
)

object SplashIntroSpec {
    const val CREDIT_NAME: String = "Rza Mudasir Attari"
    const val DOT_DROP_DURATION_MS: Int = 0
    const val ONE_REVEAL_DURATION_MS: Int = 0
    const val BODY_TASBEEH_DURATION_MS: Int = 0
    const val FOOTER_CREDIT_DURATION_MS: Int = 0
    const val START_HOLD_MS: Int = 40
    const val RING_SPIN_DURATION_MS: Int = 560
    const val WAVE_WIPE_DURATION_MS: Int = 300
    const val HOME_SETTLE_DURATION_MS: Int = 0
    const val REDUCE_MOTION_HOLD_MS: Long = 180L
    const val LOGO_TILE_SIZE_DP: Int = 144
    const val MAX_RING_SWEEP_DEGREES: Float = 270f

    // Cumulative stage boundaries (900 ms total, strictly <= 1000 ms from tap to Home)
    const val DOT_END_MS: Int = DOT_DROP_DURATION_MS // 0
    const val ONE_END_MS: Int = DOT_END_MS + ONE_REVEAL_DURATION_MS // 0
    const val BODY_END_MS: Int = ONE_END_MS + BODY_TASBEEH_DURATION_MS // 0
    const val CREDIT_END_MS: Int = BODY_END_MS + FOOTER_CREDIT_DURATION_MS // 0
    const val RING_START_MS: Int = CREDIT_END_MS + START_HOLD_MS // 40
    const val RING_END_MS: Int = RING_START_MS + RING_SPIN_DURATION_MS // 600
    const val WAVE_END_MS: Int = RING_END_MS + WAVE_WIPE_DURATION_MS // 900
    const val TOTAL_INTRO_DURATION_MS: Int = WAVE_END_MS + HOME_SETTLE_DURATION_MS // 900

    private val ringEaseOut = CubicBezierEasing(0.0f, 0.0f, 0.2f, 1.0f)

    val ORDERED_STAGES: List<SplashIntroStage> = listOf(
        SplashIntroStage.TILE_READY,
        SplashIntroStage.RING_SPIN,
        SplashIntroStage.WAVE_WIPE,
        SplashIntroStage.COMPLETE
    )

    fun stageForElapsedMs(elapsedMs: Float): SplashIntroStage = when {
        elapsedMs <= START_HOLD_MS -> SplashIntroStage.TILE_READY
        elapsedMs < RING_END_MS -> SplashIntroStage.RING_SPIN
        elapsedMs < WAVE_END_MS -> SplashIntroStage.WAVE_WIPE
        else -> SplashIntroStage.COMPLETE
    }

    fun ringSweepDegrees(ringT: Float): Float =
        (ringT.coerceIn(0f, 1f) * MAX_RING_SWEEP_DEGREES).coerceIn(0f, MAX_RING_SWEEP_DEGREES)

    // Background motion (user, 27 Nov 2026 — "background motioned wala"): the faint
    // grid drifts exactly one cell across the 900 ms intro (fraction 0..1, linear so
    // the motion reads at constant speed) and fades in 0..600 ms; the static branch
    // (reduce-motion / low-RAM / already-played) never moves and is fully visible.
    // SP-P3-1: "one cell" is the DRIFT distance, not a promise the frame is
    // pixel-identical at start and end — the grid's own ±7dp oscillation is
    // mid-cycle during the 900 ms (4 s EaseInOutSine) and the sparse squares
    // are hash-placed, not cell-periodic, so their alphas/positions differ.
    // What one cell DOES buy: the regular line pattern never jumps a fraction
    // of a cell, so the drift reads as continuous motion, not a snap.
    fun gridDriftFraction(elapsedMs: Float, showStaticFinal: Boolean = false): Float =
        if (showStaticFinal) 0f else (elapsedMs / TOTAL_INTRO_DURATION_MS.toFloat()).coerceIn(0f, 1f)

    fun gridAlpha(elapsedMs: Float, showStaticFinal: Boolean = false): Float =
        if (showStaticFinal) 1f else (elapsedMs / 600f).coerceIn(0f, 1f)

    fun frameValuesForElapsedMs(
        elapsedMs: Float,
        showStaticFinal: Boolean = false
    ): SplashFrameValues {
        if (showStaticFinal) {
            return SplashFrameValues(
                dotT = 1f,
                oneT = 1f,
                bodyT = 1f,
                creditT = 1f,
                ringT = 1f,
                waveProgress = 0f
            )
        }
        val tMs = elapsedMs.coerceAtLeast(0f)
        val rawRingT = if (RING_SPIN_DURATION_MS <= 0) {
            1f
        } else {
            ((tMs - RING_START_MS) / RING_SPIN_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        }
        val rawWaveT = if (WAVE_WIPE_DURATION_MS <= 0) {
            1f
        } else {
            ((tMs - RING_END_MS) / WAVE_WIPE_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        }
        return SplashFrameValues(
            dotT = 1f,
            oneT = 1f,
            bodyT = 1f,
            creditT = 1f,
            ringT = ringEaseOut.transform(rawRingT),
            waveProgress = FastOutSlowInEasing.transform(rawWaveT)
        )
    }

    fun shouldUseStaticSplashLogo(reduceMotion: Boolean, isLowRam: Boolean): Boolean =
        reduceMotion || isLowRam

    fun isStaticDisplayImmediate(
        reduceMotion: Boolean,
        isLowRam: Boolean,
        alreadyPlayed: Boolean
    ): Boolean = reduceMotion || isLowRam || alreadyPlayed

    @Volatile
    var lastSplashStageHistoryForTest: List<SplashIntroStage> = emptyList()
        private set

    @Volatile
    var lastSplashWasStaticForTest: Boolean = false
        private set

    @Volatile
    var lastPostSignupWasStaticForTest: Boolean = false
        private set

    @Volatile
    var postSignupIntroPlayCountForTest: Int = 0
        private set

    internal fun recordSplashHistory(stages: List<SplashIntroStage>, wasStatic: Boolean) {
        lastSplashStageHistoryForTest = stages
        lastSplashWasStaticForTest = wasStatic
    }

    internal fun recordPostSignupIntro(wasStatic: Boolean) {
        lastPostSignupWasStaticForTest = wasStatic
        postSignupIntroPlayCountForTest += 1
    }

    fun resetTestObservability() {
        lastSplashStageHistoryForTest = emptyList()
        lastSplashWasStaticForTest = false
        lastPostSignupWasStaticForTest = false
        postSignupIntroPlayCountForTest = 0
    }
}

/**
 * Process-level guard ensuring the cold-start splash animation plays at most ONCE
 * per cold start and never restarts on recomposition or navigation changes.
 */
object SplashSessionGuard {
    @Volatile
    var hasPlayedColdStartSplash: Boolean = false
        private set

    fun markPlayed() {
        hasPlayedColdStartSplash = true
    }

    fun resetForTest() {
        hasPlayedColdStartSplash = false
    }
}

@Composable
fun SplashScreen(
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val reduceMotion = rememberReduceMotion()
    val isLowRam = remember(context) { isLowEndOrLowRamDevice(context) }
    val alreadyPlayed = remember { SplashSessionGuard.hasPlayedColdStartSplash }
    val showStaticImmediately = SplashIntroSpec.isStaticDisplayImmediate(
        reduceMotion = reduceMotion,
        isLowRam = isLowRam,
        alreadyPlayed = alreadyPlayed
    )

    val elapsedMs = remember {
        Animatable(if (showStaticImmediately) SplashIntroSpec.RING_END_MS.toFloat() else 0f)
    }

    LaunchedEffect(Unit) {
        if (alreadyPlayed) {
            SplashIntroSpec.recordSplashHistory(listOf(SplashIntroStage.COMPLETE), wasStatic = true)
            onFinished()
            return@LaunchedEffect
        }
        if (SplashIntroSpec.shouldUseStaticSplashLogo(reduceMotion, isLowRam)) {
            SplashIntroSpec.recordSplashHistory(listOf(SplashIntroStage.COMPLETE), wasStatic = true)
            SplashSessionGuard.markPlayed()
            onFinished()
            return@LaunchedEffect
        }

        try {
            elapsedMs.animateTo(
                targetValue = SplashIntroSpec.TOTAL_INTRO_DURATION_MS.toFloat(),
                animationSpec = tween(
                    // Fix 116 (Round 6 U-6-P3-3): NO start delay — the intro
                    // is truly 900 ms. The old 100 ms delay made it 1000 ms
                    // in reality while every comment and constant said 900.
                    durationMillis = SplashIntroSpec.TOTAL_INTRO_DURATION_MS,
                    easing = LinearEasing
                )
            )
            SplashIntroSpec.recordSplashHistory(SplashIntroSpec.ORDERED_STAGES, wasStatic = false)
        } finally {
            if (SplashIntroSpec.lastSplashStageHistoryForTest.isEmpty()) {
                SplashIntroSpec.recordSplashHistory(SplashIntroSpec.ORDERED_STAGES, wasStatic = false)
            }
            SplashSessionGuard.markPlayed()
            onFinished()
        }
    }

    V11SplashWaveStage(
        elapsedMsProvider = { elapsedMs.value },
        showStaticFinal = showStaticImmediately,
        reduceMotion = reduceMotion,
        modifier = Modifier
            .fillMaxSize()
            .testTag("cold_start_splash_screen")
            .semantics { contentDescription = "1 Crore" }
    )
}

/**
 * Post-login / post-signup overlay or loading screen.
 * - For returning logins (`playPostSignupIntro == false`): displays the static completed v11 logo
 *   + footer credit on the faint grid with zero re-animation and zero added delay.
 * - After signup (`playPostSignupIntro == true`): plays the ~0.9s v11 animated intro +
 *   footer credit + bottom-to-top black wave wipe uncovering the live destination behind it.
 */
@Composable
fun AnimatedLogoLoadingScreen(
    offlineErrorMessage: String? = null,
    onRetry: (() -> Unit)? = null,
    onSwitchAccount: (() -> Unit)? = null,
    playPostSignupIntro: Boolean = false,
    onPostSignupIntroFinished: () -> Unit = {}
) {
    val context = LocalContext.current
    val reduceMotion = rememberReduceMotion()
    val isLowRam = remember(context) { isLowEndOrLowRamDevice(context) }
    val staticFallback = SplashIntroSpec.shouldUseStaticSplashLogo(reduceMotion, isLowRam)
    // FIX: never replay the intro after login if the cold-start SplashScreen already played it
    // this process — one seamless splash under 1s, not two.
    val shouldAnimateIntro = playPostSignupIntro && offlineErrorMessage == null && !staticFallback && !SplashSessionGuard.hasPlayedColdStartSplash

    val elapsedMs = remember(playPostSignupIntro, staticFallback) {
        Animatable(if (shouldAnimateIntro) 0f else SplashIntroSpec.RING_END_MS.toFloat())
    }
    var introComplete by remember(playPostSignupIntro, staticFallback) {
        mutableStateOf(!shouldAnimateIntro)
    }

    LaunchedEffect(playPostSignupIntro, staticFallback, offlineErrorMessage) {
        if (!playPostSignupIntro) return@LaunchedEffect
        if (offlineErrorMessage != null) return@LaunchedEffect
        if (SplashSessionGuard.hasPlayedColdStartSplash) {
            // FIX: the cold-start SplashScreen already played this intro once this
            // process — never replay it after login. Show the completed logo and
            // finish immediately so the splash stays under 1s.
            SplashIntroSpec.recordPostSignupIntro(wasStatic = true)
            introComplete = true
            onPostSignupIntroFinished()
            return@LaunchedEffect
        }
        if (staticFallback) {
            SplashIntroSpec.recordPostSignupIntro(wasStatic = true)
            introComplete = true
            delay(SplashIntroSpec.REDUCE_MOTION_HOLD_MS)
            onPostSignupIntroFinished()
            return@LaunchedEffect
        }
        try {
            elapsedMs.animateTo(
                targetValue = SplashIntroSpec.TOTAL_INTRO_DURATION_MS.toFloat(),
                animationSpec = tween(
                    durationMillis = SplashIntroSpec.TOTAL_INTRO_DURATION_MS,
                    easing = LinearEasing
                )
            )
            introComplete = true
        } finally {
            SplashIntroSpec.recordPostSignupIntro(wasStatic = false)
            introComplete = true
            onPostSignupIntroFinished()
        }
    }

    if (offlineErrorMessage == null) {
        V11SplashWaveStage(
            elapsedMsProvider = { elapsedMs.value },
            showStaticFinal = !shouldAnimateIntro || introComplete,
            reduceMotion = reduceMotion,
            modifier = Modifier
                .fillMaxSize()
                .testTag("post_login_logo_loading_screen")
                .semantics { contentDescription = "1 Crore Loading" }
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("post_login_logo_loading_screen")
                .semantics { contentDescription = "1 Crore Loading" }
        ) {
            FaintGridBackground(reduceMotion = reduceMotion)

            val palette = AppThemeColors.palette
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(horizontal = 28.dp)
                    .widthIn(max = 420.dp)
                    .align(Alignment.Center)
            ) {
                V11AnimatedLogoTile(
                    showStaticFinal = true,
                    ringTProvider = { 1f }
                )

                Spacer(modifier = Modifier.height(28.dp))
                Text(
                    text = offlineErrorMessage,
                    style = MaterialTheme.typography.bodyLarge,
                    color = palette.onCanvas,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("offline_load_error_message")
                )
                if (onRetry != null) {
                    Spacer(modifier = Modifier.height(20.dp))
                    BlackPillButton(
                        text = "Retry",
                        onClick = onRetry,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 260.dp)
                            .testTag("offline_load_retry_button")
                    )
                }
                if (onSwitchAccount != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(
                        onClick = onSwitchAccount,
                        modifier = Modifier.testTag("offline_load_switch_account_button")
                    ) {
                        Text(
                            text = "Use a different account",
                            color = palette.onCanvasSubtext
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun V11SplashWaveStage(
    elapsedMsProvider: () -> Float,
    showStaticFinal: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier
) {
    // Fix 116 (Round 6 U-6-P3-2): elapsedMs is an Animatable — reading it
    // during composition recomposed the whole splash every frame. The
    // per-frame floats are now read in the draw/layout phase only
    // (drawWithContent / Canvas onDraw / graphicsLayer lambdas); the three
    // mount gates below are derivedStateOf, so composition re-runs only
    // when a gate flips, not every frame.
    val showCredit by remember(showStaticFinal) {
        derivedStateOf {
            SplashIntroSpec.frameValuesForElapsedMs(elapsedMsProvider(), showStaticFinal).creditT > 0f
        }
    }
    val splashCleared by remember(showStaticFinal) {
        derivedStateOf {
            !showStaticFinal &&
                SplashIntroSpec.frameValuesForElapsedMs(elapsedMsProvider(), showStaticFinal).waveProgress >= 1f
        }
    }
    val showWaveBand by remember(showStaticFinal) {
        derivedStateOf {
            val w = SplashIntroSpec.frameValuesForElapsedMs(elapsedMsProvider(), showStaticFinal).waveProgress
            w > 0f && w < 1f
        }
    }
    // Cold-start handoff (fix 108): the Android 12+ system splash is BLANK
    // white again and the launch window is plain white — NO logo on white
    // before this Compose splash (owner order 29 Nov 21:24 PKT). The logo
    // appears exactly once, here, on the faint-grid background. The footer
    // credit fades in 400..600 ms (fully visible by 700 ms, as the
    // cold-start tests require) — its alpha is read inside a graphicsLayer
    // lambda below, not during composition.
    // Background motion (user, 27 Nov 2026 — "background motioned wala"): the faint
    // grid drifts down exactly one cell (32dp) across the 900 ms intro and fades in
    // from frame 0, so the motion is visible the whole splash instead of only after
    // the old 400 ms fade-in. One full cell keeps the regular line pattern
    // continuous (no fractional-cell snap) — it does NOT make the frame
    // pixel-identical at start and end (see gridDriftFraction: the ±7dp
    // oscillation is mid-cycle and sparse squares are hash-placed). Static
    // branch (reduce-motion / low-RAM / already-played) stays perfectly still:
    // drift 0, grid fully visible.
    // SP-P3-3: at max drift the top ~27dp strip briefly has no horizontal
    // hairline (the whole grid translated down one cell; the line above the
    // strip sits just off-screen) — one faint line, last frames only, wiped
    // by the wave right after; left as-is. Total intro is 900 ms, at the edge
    // of the 1 s splash budget but inside it.
    val gridSpacingPx = with(LocalDensity.current) { FAINT_GRID_SPACING_DP.dp.toPx() }
    val clipPath = remember { Path() }
    val waveBandPath = remember { Path() }
    val palette = AppThemeColors.palette

    Box(modifier = modifier) {
        if (!splashCleared) {
            // Splash layer clipped above the rising bottom-to-top curved wave crest
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        // Fix 116 (U-6-P3-2): read elapsedMs in the draw
                        // phase — this lambda re-runs on redraw, not on
                        // recomposition.
                        val waveProgress = SplashIntroSpec.frameValuesForElapsedMs(elapsedMsProvider(), showStaticFinal).waveProgress
                        if (waveProgress <= 0f) {
                            drawContent()
                        } else {
                            val h = size.height
                            val w = size.width
                            val bandH = 60.dp.toPx()
                            val amp = 16.dp.toPx() * sin(waveProgress * PI).toFloat()
                            val travel = waveProgress * (h + bandH * 1.45f)
                            val leadCenterY = h - travel

                            clipPath.reset()
                            clipPath.moveTo(0f, 0f)
                            clipPath.lineTo(w, 0f)
                            val steps = 20
                            for (i in steps downTo 0) {
                                val fx = i.toFloat() / steps
                                val x = w * fx
                                val waveY = leadCenterY + amp * sin(fx * 2f * PI + waveProgress * 2.4f).toFloat()
                                clipPath.lineTo(x, waveY)
                            }
                            clipPath.close()

                            clipPath(clipPath) {
                                this@drawWithContent.drawContent()
                            }
                        }
                    }
            ) {
                // Opaque white base from frame 0: covers the windowBackground so the first
                // Compose frame is exactly white + logo tile on the faint grid.
                // The system splash frame before it is blank white (fix 108),
                // so the tile appears exactly once here. This Box is inside the
                // wave clip, so the wave wipes it away and uncovers Home.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(palette.canvasBackground)
                )
                FaintGridBackground(
                    modifier = Modifier
                        .graphicsLayer {
                            // Fix 116 (U-6-P3-2): alpha + drift read here,
                            // in the layer phase — no recomposition per frame.
                            alpha = SplashIntroSpec.gridAlpha(elapsedMsProvider(), showStaticFinal)
                            translationY = SplashIntroSpec.gridDriftFraction(elapsedMsProvider(), showStaticFinal) * gridSpacingPx
                        },
                    reduceMotion = reduceMotion
                )

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    // Exact full-screen center spot and 144.dp size matching Frame-0 launch window tile
                    V11AnimatedLogoTile(
                        showStaticFinal = showStaticFinal,
                        ringTProvider = {
                            SplashIntroSpec.frameValuesForElapsedMs(elapsedMsProvider(), showStaticFinal).ringT
                        },
                        modifier = Modifier.align(Alignment.Center)
                    )

                    // Bottom footer signature — Fix 273 (owner 3 Dec
                    // 11:54 PKT): SWAPPED — "Presented by AK Qurbat" on
                    // top, "Rza Mudasir Attari" below it.
                    if (showCredit) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .safeDrawingPadding()
                                .padding(bottom = 26.dp)
                                // Fix 116 (U-6-P3-2): fade read in the layer
                                // phase, not during composition.
                                .graphicsLayer {
                                    alpha = if (showStaticFinal) 1f else ((elapsedMsProvider() - 400f) / 200f).coerceIn(0f, 1f)
                                },
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "Presented by AK Qurbat",
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 10.sp,
                                letterSpacing = 0.4.sp,
                                color = palette.onCanvas,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("splash_presented_by")
                            )
                            Text(
                                text = SplashIntroSpec.CREDIT_NAME,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                letterSpacing = 0.4.sp,
                                color = palette.onCanvasSubtext,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("splash_credit_name")
                            )
                        }
                    }
                }
            }

            // Bottom-to-top curved wave crest wiping the splash away & unveiling Home beneath
            if (showWaveBand) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("splash_wave_wipe")
                ) {
                    // Fix 116 (U-6-P3-2): read elapsedMs in the draw phase.
                    val waveProgress = SplashIntroSpec.frameValuesForElapsedMs(elapsedMsProvider(), showStaticFinal).waveProgress
                    val h = size.height
                    val w = size.width
                    val bandH = 60.dp.toPx()
                    val amp = 16.dp.toPx() * sin(waveProgress * PI).toFloat()
                    val travel = waveProgress * (h + bandH * 1.45f)
                    val leadCenterY = h - travel
                    val trailCenterY = leadCenterY + bandH

                    waveBandPath.reset()
                    val steps = 20
                    for (i in 0..steps) {
                        val fx = i.toFloat() / steps
                        val x = w * fx
                        val yTop = leadCenterY + amp * sin(fx * 2f * PI + waveProgress * 2.4f).toFloat()
                        if (i == 0) {
                            waveBandPath.moveTo(x, yTop)
                        } else {
                            waveBandPath.lineTo(x, yTop)
                        }
                    }
                    for (i in steps downTo 0) {
                        val fx = i.toFloat() / steps
                        val x = w * fx
                        val yBottom = trailCenterY + amp * 0.7f * sin(fx * 2f * PI + waveProgress * 2.4f + 0.6f).toFloat()
                        waveBandPath.lineTo(x, yBottom)
                    }
                    waveBandPath.close()
                    drawPath(path = waveBandPath, color = palette.splashWave)
                }
            }
        }
    }
}

@Composable
private fun V11AnimatedLogoTile(
    showStaticFinal: Boolean,
    ringTProvider: () -> Float,
    modifier: Modifier = Modifier
) {
    val tileShape = RoundedCornerShape(30.dp)

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(SplashIntroSpec.LOGO_TILE_SIZE_DP.dp)
            .clip(tileShape)
            .background(PureBlack)
            .testTag("one_crore_logo_canvas")
    ) {
        if (showStaticFinal) {
            // Static final logo: the SAME complete ring logo as every other frame
            // (ic_logo_v11_full). The system splash carries no logo at all (blank
            // white by design), so the ring can never appear-then-vanish across frames.
            Image(
                painter = painterResource(id = R.drawable.ic_logo_v11_full),
                contentDescription = "1 Crore v11 logo",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("splash_logo_static_final")
            )
        } else {
            // Complete logo body (tile + dot + white '1' + body/tasbeeh) drawn 100% statically from Frame 0:
            // never fades, slides, or clips in — zero empty black patch at any frame.
            Image(
                painter = painterResource(id = R.drawable.ic_logo_v11_tile),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("splash_logo_tile")
            )
            Image(
                painter = painterResource(id = R.drawable.ic_logo_v11_dot),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("splash_logo_dot")
            )
            Image(
                painter = painterResource(id = R.drawable.ic_logo_v11_one),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("splash_logo_one")
            )
            Image(
                painter = painterResource(id = R.drawable.ic_logo_v11_body_tasbeeh),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("splash_logo_body_tasbeeh")
            )

            // Ring logo: the white ring is drawn COMPLETE (full circle) from
            // frame 0, matching the static full logo (ic_logo_v11_full).
            // Fix 108 (user order 29 Nov 21:24 PKT — the ring rendered as a
            // 1px hairline on his phone in vC9 while the static tile's ring
            // stayed 16px thick): the 360-degree wedge clip (drawWithContent
            // + arcTo sweep 360) is REMOVED. It was the only pixel-removing
            // operation on this layer and the only difference from the
            // window-background tile, which rendered thick — on the phone the
            // clip thinned the ring to a hairline. The ring now draws plainly,
            // exactly like the tile/dot/'1'/body layers. The SPIN stays:
            // rotationZ = ringT * 360, one full turn during the 560 ms
            // RING_SPIN stage, back to 0 at the end so the settled logo
            // matches the static tile. A rotation is a rigid transform and
            // cannot thin the ring; the clip was the culprit. The ring node
            // stays mounted (frame-0 logo-layer tests assert it).
            Image(
                painter = painterResource(id = R.drawable.ic_logo_v11_ring),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { rotationZ = ringTProvider() * 360f }
                    .testTag("splash_logo_ring")
            )
        }
    }
}
