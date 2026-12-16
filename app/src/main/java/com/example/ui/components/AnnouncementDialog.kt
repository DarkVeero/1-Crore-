package com.example.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.ImageLoader
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.example.announcements.AnnouncementItem
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.httpsUrlForOpening
import com.example.announcements.percentEncodeNonAsciiUrlSuffix
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.PureBlack

// Round 16 Area C (P3-6): https only, and each match must
// pass the strict rule (real host, no userinfo) before it
// becomes a tappable link — http and
// https://trusted@evil body links stay plain text.
// Round 26 Area C (P3): a link wrapped in quotes/backticks or
// followed by Urdu punctuation (، ؟ ۔ ؛) swallowed that
// trailing character into the match — a quote/backtick made
// the strict validator reject the whole link (dead plain
// text), Urdu punctuation and a trailing colon stayed in
// the opened URL. Quote/backtick
// and Urdu punctuation are never valid unencoded in a URL,
// so the regex stops before them (even with no space after);
// colon and apostrophe CAN occur inside a URL (port, path),
// so those are only trimmed when trailing (below). This
// builder is shared by the dialog, Messages history and
// Scheduled announcements, so all three surfaces agree.
// Round 27 Area C (P3-1/P3-2): \s is ASCII-only, so a link
// followed by Unicode whitespace (NBSP, U+2028, U+3000...)
// swallowed that char + the next word and the validator
// (Kotlin isWhitespace) rejected the whole match — dead
// plain text. ZWSP/BOM passed the validator and rode
// inside the opened URL. []{}|\^ made java.net.URI reject
// the match the same way, and …—–• stayed in the opened
// URL as a wrong path. None of these is valid unencoded
// in a URL, so the match stops before all of them.
// Round 28 Area C (P3): invisible/format characters
// (ZWNJ/ZWJ, soft hyphen, Arabic letter mark, LRM/RLM,
// word joiner, combining grapheme joiner) and fullwidth
// punctuation/brackets (，。？！；：）］｝｜＼＾、) also
// rode inside the opened URL — a link pasted next to CJK
// text or carrying a bidi mark opened a wrong path.
// They stop the match too; real non-ASCII path letters
// (IDN-style paths) are NOT banned and stay in the match.
// Round 29 Area C (P3): the fullwidth OPENING brackets
// （［｛ were missing (only the closers stopped the
// match), so https://example.com（note） linkified
// through （note; the remaining format characters
// U+2061-U+2064 and U+206A-U+206F rode inside too.
// Round 30 Area C (P3): the remaining fullwidth
// punctuation ．＠＃＝～｀ (U+FF0E/U+FF20/U+FF03/U+FF1D/
// U+FF5E/U+FF40) rode inside the same way — a link
// followed by ．next opened a wrong path (or died on
// the validator). They stop the match too.
// Round 31 Area C (P3-1): the class is closed
// systematically instead of one round of leftovers at
// a time. Every fullwidth PUNCTUATION range stops the
// match (U+FF01-U+FF0F, U+FF1A-U+FF20, U+FF3B-U+FF40,
// U+FF5B-U+FF65 — ＜＞＂＇／＿－＋％＆＄＊｟｠｡､･ and
// their sisters), plus the CJK brackets/quotes
// U+3008-U+3011 and U+3014-U+301B (〈〉《》「」『』〔〕
// 〖〗〘〙〚〛), the small-form variants U+FE50-U+FE6B,
// and the remaining ride-inside singles · (U+00B7),
// ․/‥ (U+2024/U+2025), 〜 (U+301C), ‹› (U+2039/U+203A),
// ‚/„ (U+201A/U+201E), †/‡ (U+2020/U+2021) and ⁄
// (U+2044). Fullwidth LETTERS/DIGITS (U+FF10-U+FF19,
// U+FF21-U+FF3A, U+FF41-U+FF5A) deliberately stay in
// the match: in a path they are IRI letters the browser
// percent-encodes (excluding them would truncate a
// real path to the bare host), and in a host they are
// invalid either way (the validator rejects the whole
// match, exactly as an excluded stop would leave it
// unlinked). Because the stops are excluded from the
// match itself, no trailing-trim entries are needed
// for them below.
// Round 37 Area C (F7): parentheses are IN the match
// now, judged balanced at trim time
// (trimLinkifiedUrl). Excluding them truncated a
// Wikipedia-style URL at its first '('
// (…/X_(disambiguation) linked as …/X_ — a wrong
// path), and the trimEnd(')') entry was dead code.
// Round 41 Area C (NEW5): the bidi embedding/
// override (U+202A-U+202E) and isolate
// (U+2066-U+2069) controls, U+180E and the
// interlinear annotation anchors U+FFF9-U+FFFB
// rode inside the match and reordered the
// DISPLAYED link text — spoofable. They stop the
// match like the older format ranges, and both
// https validators reject them outright
// (containsUrlBidiControl).
// Round 51 Area C (F7): the stop class mirrors
// the ONE invisible/format predicate
// (isInvisibleFormatCodePoint) whole — tag
// characters U+E0001 / U+E0020-U+E007F rode
// inside the match, passed the validator and
// percent-encoded into the opened path;
// U+180B-U+180D, U+0610-U+0615, U+070F,
// U+0890/U+0891, U+08E2, U+2065 and the rest
// of Cf (U+0600-U+0605, U+06DD, supplementary
// Cf, variation-selector supplement) stop
// the match too. Stops bite only inside a
// URL match — legit Urdu announcement text
// around the link is untouched.
// Round 53 Area C (F10): ANY unassigned
// (Cn) code point stops the match like
// the tag plane did, and a lone surrogate
// (Cs) too — a non-tag Cn rode inside
// the match, the validator then refused
// the WHOLE link, while its tag twin
// linked the clean prefix. Displayed
// text is the destination, always.
// Round 57 Area C (F9): the closers
// ⦘⸣⸩ and ⟦⟧⟨⟩⦃⦄⁅⁆ stop the match
// like their openers ⦗⸢⸨ already did
// (the validator rejects them too).
// Round 58 Area C (F2/F12): every
// remaining hawala bracket — ⟪⟫,
// ⦅⦆, ⦉-⦚, ⌈⌉⌊⌋, ⸂-⸅, ⸉⸊,
// ⸌⸍, ⸜⸝, ⸠⸡, ﴾﴿, ⸤-⸧,
// ⧘⧙, ⧼⧽, ⟅⟆, ᚛᚜ — stops the
// match too, so a bracketed hawala
// after a URL never rides into the
// destination (validator parity).
// Round 60 Area C (F2): ︗︘ 〝〞
// ‚„ (already here) and ⹂ stop too.
// Round 61 Area C (F2): \u201B /
// \u201F / \u301F stop too.
// Round 62 Area C (F2):
// \u275B-\u2767 stop too
// (Round 63 Area C F2: the
// \u2761-\u2767 hearts too).
// Round 64 Area C (F1): the
// Tibetan brackets \u0F3A-\u0F3D
// stop too (hawala wraps in
// them, validator rejects).
// Round 59 Area C (F2): ⟬⟭ ⁽⁾ ₍₎
// (shared hawala, absent here) and
// the new 〈〉 ⟮⟯ ⧚⧛ ⹕-⹜ plus the
// vertical FE35-FE48 forms stop too.
// Round 54 Area C (F9): Cc controls
// (BEL/BS/DEL/C1 — \s covers only
// tab/LF/VT/FF/CR) and private-use Co
// stop the match too — a Cc rode inside
// and the validator refused the whole
// link instead of linking the clean
// prefix, and a Co percent-encoded into
// a destination the display never showed.
private val URL_REGEX = Regex(
    """https://[^\s<>"`\[\]{}|\\^\u060C\u061F\u06D4\u061B\u201C\u201D\u2018\u2019\u00AB\u00BB\u00A0\u1680\u2000-\u200A\u200B-\u200F\u2028\u2029\u202F\u205F\u3000\uFEFF\u2026\u2014\u2013\u2022\u00AD\u061C\u2060-\u2064\u206A-\u206F\u034F\u3001\u3002\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF65\u3008-\u3011\u3014-\u301B\u301C\uFE50-\uFE6B\u00B7\u2024\u2025\u2039\u203A\u201A\u201E\u2020\u2021\u2044\u180E\u202A-\u202E\u2066-\u2069\u115F\u1160\u3164\uFFA0\uFE00-\uFE0F\uFFF0-\uFFFC\u0600-\u0605\u0610-\u0615\u06DD\u070F\u0890\u0891\u08E2\u180B-\u180D\u180F\u17B4\u17B5\u2065\x{110BD}\x{110CD}\x{13430}-\x{1343F}\x{1BCA0}-\x{1BCA3}\x{1D173}-\x{1D17A}\x{E0000}-\x{E0FFF}\x{E0100}-\x{E01EF}\u2768-\u2775\u2987\u2E22\u2E28\u2988\u2E23\u2E29\u27E6\u27E7\u27E8\u27E9\u2983\u2984\u2045\u2046\u27EA\u27EB\u2985\u2986\u2989-\u299A\u2308-\u230B\u2E02-\u2E05\u2E09\u2E0A\u2E0C\u2E0D\u2E1C\u2E1D\u2E20\u2E21\uFD3E\uFD3F\u2E24-\u2E27\u29D8\u29D9\u29FC\u29FD\u27C5\u27C6\u169B\u169C\u27EC\u27ED\u207D\u207E\u208D\u208E\u2329\u232A\u27EE\u27EF\u29DA\u29DB\u2E55-\u2E5C\uFE35-\uFE48\uFE17\uFE18\u301D\u301E\u2E42\u201B\u201F\u301F\u275B-\u2767\u0F3A-\u0F3D\p{Cn}\p{Cs}\p{Cc}\p{Co}]+""",
    RegexOption.IGNORE_CASE
)

// Round 37 Area C (F7): trailing sentence
// punctuation trims as before; a trailing paren
// trims only when UNBALANCED in the match —
// "…/X_(disambiguation)" keeps its pair, a wrapped
// "(https://…/X_(disambiguation))" loses only the
// outer closer, "(see https://example.com/a)" loses
// its wrapper closer, and a stray trailing '('
// (opened, never closed) is not part of the URL.
internal fun trimLinkifiedUrl(rawUrl: String): String {
    var end = rawUrl.length
    // Round 43 Area C: emoji BEFORE punctuation
    // (x🔥. / x🔥) / x🔥**)
    // kept the emoji — the emoji pass ran once,
    // before the punctuation pass. Loop both
    // passes until stable.
    while (true) {
        val before = end
        // Round 42 Area C (F25): trailing emoji/
        // symbol decoration is not part of the URL.
        while (end > 0) {
            val cp = Character.codePointBefore(rawUrl, end)
            val isEmoji = cp in 0x1F000..0x1FAFF ||
                cp in 0x2600..0x27BF ||
                cp == 0xFE0F || cp == 0x200D ||
                Character.getType(cp) ==
                Character.OTHER_SYMBOL.toInt()
            if (!isEmoji) break
            end -= Character.charCount(cp)
        }
        var opens = 0
        var closes = 0
        for (i in 0 until end) {
            if (rawUrl[i] == '(') opens++
            if (rawUrl[i] == ')') closes++
        }
        punct@ while (end > 0) {
            when (rawUrl[end - 1]) {
                '.', ',', ';', '!', '?', ':', '\'', '"', '`',
                // Round 39 Area C (F10): trailing
                // markdown emphasis — "**https://…**"
                // opened "https://…**", "_url_" /
                // "~url~" alike. Trailing only.
                '*', '_', '~',
                '،', '؟', '۔', '؛', '“', '”', '‘', '’',
                '«', '»' ->
                    end--
                ')' -> if (closes > opens) {
                    closes--
                    end--
                } else {
                    break@punct
                }
                '(' -> if (opens > closes) {
                    opens--
                    end--
                } else {
                    break@punct
                }
                else -> break@punct
            }
        }
        if (end == before) break
    }
    return rawUrl.substring(0, end)
}

internal fun buildLinkifiedAnnouncementBody(
    body: String,
    linkColor: Color = PureBlack
): AnnotatedString {
    return buildAnnotatedString {
        append(body)
        URL_REGEX.findAll(body).forEach { match ->
            val trimmedUrl = trimLinkifiedUrl(match.value)
            if (trimmedUrl.isNotEmpty() && isValidHttpUrlWithHost(trimmedUrl)) {
                val start = match.range.first
                val end = start + trimmedUrl.length
                addLink(
                    url = LinkAnnotation.Url(
                        // Round 40 Area C (NEW9): open
                        // the encoded form; the body
                        // text keeps the original IRI.
                        url = percentEncodeNonAsciiUrlSuffix(
                            trimmedUrl
                        ) ?: trimmedUrl,
                        styles = TextLinkStyles(
                            style = SpanStyle(
                                color = linkColor,
                                fontWeight = FontWeight.SemiBold,
                                textDecoration = TextDecoration.Underline
                            )
                        )
                    ),
                    start = start,
                    end = end
                )
            }
        }
    }
}

/**
 * Round 42 Area C (F18): Coil fetches never follow
 * a redirect to a private/reserved host and never
 * accept a non-image content type — the initial
 * URL was validated, its redirect target was not.
 */
// Round 43 Area C: ONE shared loader (and its
// OkHttp client/pools) for every card/dialog —
// BookCard's unkeyed remember built a fresh
// loader + client per card. Application context
// only, so the singleton never leaks an Activity.
@Volatile
private var sharedSafeImageLoader: ImageLoader? = null

internal fun safeAnnouncementImageLoader(
    context: android.content.Context
): ImageLoader {
    sharedSafeImageLoader?.let { return it }
    return synchronized(
        AnnouncementDialogImageLoaderLock
    ) {
        sharedSafeImageLoader?.let { return@synchronized it }
        val built = buildSafeAnnouncementImageLoader(
            context.applicationContext
        )
        sharedSafeImageLoader = built
        built
    }
}

private object AnnouncementDialogImageLoaderLock

private fun buildSafeAnnouncementImageLoader(
    context: android.content.Context
): ImageLoader {
    val client = okhttp3.OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
            val request = chain.request()
            if (!isValidHttpUrlWithHost(
                    request.url.toString()
                )
            ) {
                throw java.io.IOException("blocked host")
            }
            val response = chain.proceed(request)
            val type = response.header("Content-Type")
                ?.substringBefore(';')?.trim()
                ?.lowercase()
            if (type != null &&
                !type.startsWith("image/")
            ) {
                response.close()
                throw java.io.IOException("not an image")
            }
            response
        }
        .build()
    return ImageLoader.Builder(context)
        .okHttpClient(client)
        .build()
}

@Composable
fun AnnouncementDialog(
    announcement: AnnouncementItem,
    onDismiss: () -> Unit,
    onActionClick: (AnnouncementItem) -> Unit
) {
    val context = LocalContext.current
    val palette = AppThemeColors.palette
    val linkifiedBody = remember(announcement.body, palette.accent) {
        buildLinkifiedAnnouncementBody(announcement.body, linkColor = palette.accent)
    }
    // P3-6: a stored http/userinfo banner (older build, cloud
    // doc) never loads — same strict rule as the parser.
    val bannerUrl = announcement.imageUrl?.trim()
        ?.takeIf { isValidHttpUrlWithHost(it) }
    var imageLoadFailed by remember(bannerUrl) { mutableStateOf(false) }
    val showBanner = bannerUrl != null && !imageLoadFailed

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        )
    ) {
        val scrimInteraction = remember { MutableInteractionSource() }
        val cardInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.scrim)
                .clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    onClick = onDismiss
                )
                .testTag("announcement_dialog_scrim"),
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
                    // Round 13 Area C (P3-9): the card consumes
                    // its own taps — without this, tapping the
                    // card (not a button) fell through to the
                    // scrim's dismiss. cardInteraction existed
                    // for exactly this and was never wired.
                    .clickable(
                        interactionSource = cardInteraction,
                        indication = null,
                        onClick = {}
                    )
                    .testTag("announcement_dialog_card")
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (showBanner) {
                        val imageRequest = remember(bannerUrl, context) {
                            ImageRequest.Builder(context)
                                .data(httpsUrlForOpening(bannerUrl) ?: bannerUrl)
                                .crossfade(true)
                                .build()
                        }
                        val imageLoader = remember(context) {
                            safeAnnouncementImageLoader(context)
                        }
                        val bannerPainter = rememberAsyncImagePainter(
                            model = imageRequest,
                            imageLoader = imageLoader,
                            onError = { imageLoadFailed = true }
                        )
                        // Fix 291: show the WHOLE picture in its own aspect ratio
                        // (1:1, 9:16, 16:9, anything) — no crop. Height follows the
                        // image, capped at 420 dp (taller pictures letterbox inside
                        // the cap, still fully visible).
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                                .background(palette.subtleSurface)
                                .testTag("announcement_dialog_image")
                        ) {
                            Image(
                                painter = bannerPainter,
                                contentDescription = announcement.title.ifBlank { "Announcement banner" },
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 168.dp, max = 420.dp)
                            )
                        }
                        HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = 22.dp,
                                end = 14.dp,
                                top = if (showBanner) 12.dp else 16.dp,
                                bottom = 22.dp
                            ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(top = 6.dp, end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (announcement.isUrgent) {
                                    Surface(
                                        color = palette.accent,
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .semantics(mergeDescendants = true) {}
                                            .testTag("announcement_dialog_urgent_badge")
                                    ) {
                                        Text(
                                            text = "URGENT",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.onAccent,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                                if (announcement.title.isNotBlank()) {
                                    Text(
                                        text = announcement.title,
                                        style = MaterialTheme.typography.titleLarge,
                                        color = palette.onCard,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .testTag("announcement_dialog_title")
                                    )
                                }
                            }

                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("announcement_close_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "Close announcement",
                                    tint = palette.onCard,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        if (announcement.body.isNotBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                Text(
                                    text = linkifiedBody,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.onCard,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 8.dp)
                                        .testTag("announcement_dialog_body")
                                )
                            }
                        }

                        if (announcement.hasActionButton && !announcement.buttonText.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            BlackPillButton(
                                text = announcement.buttonText,
                                onClick = { onActionClick(announcement) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = 8.dp)
                                    .testTag("announcement_action_button")
                            )
                        }
                    }
                }
            }
        }
    }
}
