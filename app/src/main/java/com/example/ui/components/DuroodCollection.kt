package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.qa.LocalDataSync
import com.example.ui.theme.AppThemeColors
import java.util.Locale

// Durood Collection (owner order 18 Dec 2026): browse the Durood
// entries without searching. Data comes from the durood data file
// (local-data/durood-vN.json.gz, imported into local_qa under
// category "Durood") — to add a new Durood later, add one entry to
// that file, bump its version in local-data/manifest.json, and
// phones pick it up on their own; no app update needed.
// Arabic tab = entries with an Arabic formula (duroodTextAr set);
// Fazilat tab = fazilat-only entries. Favourites are local only
// (SharedPreferences ids), never synced.

internal val DUROOD_COLLECTION_GREEN = Color(0xFF009646)

internal enum class DuroodCollectionTab { ARABIC, FAZILAT, FAVOURITE }

// Owner shape 18 Dec 2026: baray Durood/wazaif EK entry honge,
// tap par neeche saare hisse tartib se khulenge. Dalail-ul-Khairat
// ke hisse data mein alag rows hain (har hizb bara hai) lekin UI
// mein ek hi "دلائل الخیرات" entry dikhti hai.
internal val DALAIL_SECTION_ORDER = listOf(
    "dalail_tariqa", "dalail_muqaddama", "dalail_fazl",
    "dalail_rawda", "dalail_asma",
    "dalail_hizb1", "dalail_hizb2", "dalail_hizb3", "dalail_hizb4",
    "dalail_hizb5", "dalail_hizb6", "dalail_hizb7", "dalail_hizb8",
    "dalail_salat_bir"
)

internal fun duroodCollectionDalailSections(
    entries: List<LocalQaEntity>
): List<LocalQaEntity> {
    val byId = entries.associateBy { it.id }
    return DALAIL_SECTION_ORDER.mapNotNull { byId[it] }
}

// Owner order 26 Dec 2026: Qasida Burda ek hi lambi entry mein
// na khule — Dalail ki tarah tap par faslein alag alag list mein
// aayein (Fasl 1, 2, 3... 10), har fasl alag khule taake doosri
// fasl jaldi mile. Data wohi ek entry hai; arabicText ke andar
// "اَلْفَصْلُ ..." headings se faslein banti hain, ash'aar ek lafz
// bhi nahi badalta.
internal data class DuroodFaslSection(val title: String, val body: String)

internal fun duroodCollectionFaslSections(text: String): List<DuroodFaslSection> {
    val sections = mutableListOf<DuroodFaslSection>()
    var title: String? = null
    val body = StringBuilder()
    fun flush() {
        val t = title ?: return
        sections += DuroodFaslSection(t, body.toString().trim())
        body.clear()
    }
    for (line in text.lines()) {
        val trimmed = line.trim()
        if (trimmed.startsWith("اَلْفَصْلُ")) {
            flush()
            title = trimmed
        } else if (title != null) {
            body.appendLine(line)
        }
    }
    flush()
    return if (sections.size >= 2) sections else emptyList()
}

internal fun duroodCollectionTabEntries(
    entries: List<LocalQaEntity>,
    tab: DuroodCollectionTab,
    favouriteIds: Set<String>
): List<LocalQaEntity> = when (tab) {
    // Dalail sections bahar alag entries nahi — ek group entry
    // ke andar hain (DuroodCollectionDalailRow).
    DuroodCollectionTab.ARABIC -> entries.filter {
        it.duroodTextAr.isNotBlank() && it.id !in DALAIL_SECTION_ORDER
    }
    DuroodCollectionTab.FAZILAT -> entries.filter {
        it.duroodTextAr.isBlank() && it.id !in DALAIL_SECTION_ORDER
    }
    DuroodCollectionTab.FAVOURITE -> entries
        .filter { it.id in favouriteIds }
        .sortedWith(
            compareBy(
                { DALAIL_SECTION_ORDER.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } },
                { it.id }
            )
        )
}

internal fun duroodCollectionFold(text: String): String =
    text.lowercase(Locale.ROOT)
        // Audit 20 Dec 2026: strip ALL Arabic vowel/Quranic marks
        // (064B-065F, 0670, 06D6-06ED, tatweel) — the old range
        // missed marks present in the data, so airaab-less queries
        // like "اللهم صل على محمد" found nothing.
        .filterNot {
            it.code in 0x064B..0x065F || it.code == 0x0670 ||
                it.code in 0x06D6..0x06ED || it.code == 0x0640
        }
        // Poster text mixes Arabic/Urdu letter forms — fold both
        // spellings to one so either keyboard finds it.
        .replace('ي', 'ی')
        .replace('ى', 'ی')
        .replace('ك', 'ک')
        .replace('ة', 'ۃ')
        .replace('ه', 'ہ')
        .replace('ھ', 'ہ')
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace(Regex("\\s+"), " ")
        .trim()

internal fun duroodCollectionSearch(
    entries: List<LocalQaEntity>,
    query: String
): List<LocalQaEntity> {
    val q = duroodCollectionFold(query)
    if (q.isEmpty()) return entries
    // Audit 20 Dec 2026: keywords bhi search hon ("darood",
    // "salaat" pehle 0 dete thay) aur har lafz alag match ho
    // ("durood taj" pehle 0 deta tha).
    val tokens = q.split(" ").filter { it.isNotEmpty() }
    return entries.filter { entry ->
        val haystack = duroodCollectionFold(
            entry.title + " " + entry.titleEn + " " + entry.answer +
                " " + entry.reference + " " + entry.keywordsText +
                " " + entry.keywordsNormText
        )
        tokens.all { haystack.contains(it) }
    }
}

// The stored answer is Arabic + fazilat + riwayat joined; the detail
// view shows the Arabic separately, so strip that exact prefix.
internal fun duroodCollectionBody(entry: LocalQaEntity): String {
    val arabic = entry.duroodTextAr.trim()
    var body = entry.answer.trim()
    if (arabic.isNotEmpty() && body.startsWith(arabic)) {
        body = body.removePrefix(arabic).trim()
    }
    return body.replace("**", "")
}

// Owner order 18 Dec 2026: list title on top — the Durood's name
// when it has one; when the poster heading is only generic
// ("درود شریف"), its fazilat becomes the title, e.g.
// "چھ لاکھ درود شریف پڑھنے کا ثواب".
internal val DUROOD_GENERIC_TITLES = setOf("درود شریف", "درود پاک", "Durood Sharif")

internal fun duroodCollectionDisplayTitle(entry: LocalQaEntity): String {
    val title = entry.title.trim()
    if (title.isNotEmpty() && title !in DUROOD_GENERIC_TITLES) return title
    val fazilat = duroodCollectionBody(entry)
        .removePrefix("فضیلت:").trim()
        .lineSequence().firstOrNull()?.trim().orEmpty()
    val firstSentence = fazilat.substringBefore("۔").trim()
    val candidate = firstSentence.ifEmpty { fazilat }
    return if (candidate.isEmpty()) title
    else if (candidate.length <= 90) candidate
    else candidate.take(90).substringBeforeLast(" ").trim() + "…"
}

// Import strips the poster's "حوالہ:" label (Ask card adds its own
// "Source:"); here the label is shown so the line reads as hawala.
internal fun duroodCollectionHawala(entry: LocalQaEntity): String {
    val ref = entry.reference.trim()
    return if (ref.isEmpty() || ref.startsWith("حوالہ")) ref else "حوالہ: $ref"
}

internal fun duroodCollectionCopyText(entry: LocalQaEntity): String {
    val parts = mutableListOf(duroodCollectionDisplayTitle(entry))
    if (entry.duroodTextAr.isNotBlank()) parts.add(entry.duroodTextAr.trim())
    val body = duroodCollectionBody(entry)
    if (body.isNotBlank()) parts.add(body)
    if (entry.reference.isNotBlank()) {
        parts.add(duroodCollectionHawala(entry))
    }
    return parts.joinToString("\n\n")
}

private const val FAVOURITE_PREFS = "durood_collection_favourites"
private const val FAVOURITE_KEY = "favourite_ids"

internal fun loadDuroodFavouriteIds(context: Context): Set<String> =
    context.getSharedPreferences(FAVOURITE_PREFS, Context.MODE_PRIVATE)
        .getStringSet(FAVOURITE_KEY, emptySet())?.toSet() ?: emptySet()

internal fun saveDuroodFavouriteIds(context: Context, ids: Set<String>) {
    context.getSharedPreferences(FAVOURITE_PREFS, Context.MODE_PRIVATE)
        .edit().putStringSet(FAVOURITE_KEY, ids).apply()
}

@Composable
fun DuroodCollectionButton(expanded: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White)
            .border(1.5.dp, DUROOD_COLLECTION_GREEN, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
            .testTag("home_durood_collection_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = "Durood Collection",
            color = Color.Black,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Icon(
            imageVector = if (expanded) Icons.Filled.KeyboardArrowUp
            else Icons.Filled.KeyboardArrowDown,
            contentDescription = if (expanded) "Close Durood Collection"
            else "Open Durood Collection",
            tint = DUROOD_COLLECTION_GREEN,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
fun DuroodCollectionSection() {
    val context = LocalContext.current
    val palette = AppThemeColors.palette
    var entries by remember { mutableStateOf<List<LocalQaEntity>?>(null) }
    var tab by remember { mutableStateOf(DuroodCollectionTab.ARABIC) }
    var query by remember { mutableStateOf("") }
    var openId by remember { mutableStateOf<String?>(null) }
    var dalailOpen by remember { mutableStateOf(false) }
    var favouriteIds by remember { mutableStateOf(loadDuroodFavouriteIds(context)) }

    LaunchedEffect(Unit) {
        val db = AppDatabase.getInstance(context)
        suspend fun load(): List<LocalQaEntity> =
            db.localQaDao().getByCategory(LocalDataSync.DUROOD_CATEGORY)
                .filter { it.active }
                .sortedBy { it.id }
        entries = load()
        if (entries.isNullOrEmpty()) {
            // Data file has not landed yet — nudge the normal sync
            // and keep re-checking while the section stays open, so
            // the list fills by itself once the download lands
            // (audit 18 Dec: before, it only filled on reopen).
            LocalDataSync.refresh(context)
            repeat(20) {
                kotlinx.coroutines.delay(3_000)
                val reloaded = load()
                if (reloaded.isNotEmpty()) {
                    entries = reloaded
                    return@LaunchedEffect
                }
            }
        }
    }

    val all = entries ?: emptyList()
    // Audit 20 Dec 2026 (smoothness): fold/search har recomposition
    // par dobara na chale — sirf entries/tab/query/favourites badle
    // par. Slow phone par search keystroke jank isi se tha.
    val visible = remember(all, tab, favouriteIds, query) {
        duroodCollectionSearch(
            duroodCollectionTabEntries(all, tab, favouriteIds), query
        )
    }
    val dalailSections = remember(all) { duroodCollectionDalailSections(all) }
    val arabicCount = remember(all) {
        duroodCollectionTabEntries(all, DuroodCollectionTab.ARABIC, emptySet()).size +
            if (duroodCollectionDalailSections(all).isNotEmpty()) 1 else 0
    }
    val fazilatCount = remember(all) {
        duroodCollectionTabEntries(all, DuroodCollectionTab.FAZILAT, emptySet()).size
    }
    val favouriteCount = remember(all, favouriteIds) {
        duroodCollectionTabEntries(all, DuroodCollectionTab.FAVOURITE, favouriteIds).size
    }
    // Group entry Arabic tab mein sab se upar; search mein tab
    // dikhe jab query kisi hisse se match kare.
    val showDalail = remember(dalailSections, tab, query) {
        dalailSections.isNotEmpty() &&
            tab == DuroodCollectionTab.ARABIC &&
            (query.isBlank() ||
                duroodCollectionSearch(dalailSections, query).isNotEmpty() ||
                duroodCollectionFold("دلائل الخیرات Dalail-ul-Khairat")
                    .contains(duroodCollectionFold(query)))
    }

    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            .testTag("home_durood_collection_section")
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DuroodCollectionTabChip(
                    label = "Arabic",
                    count = arabicCount,
                    selected = tab == DuroodCollectionTab.ARABIC,
                    modifier = Modifier.weight(1f)
                ) { tab = DuroodCollectionTab.ARABIC; openId = null }
                DuroodCollectionTabChip(
                    label = "Fazilat",
                    count = fazilatCount,
                    selected = tab == DuroodCollectionTab.FAZILAT,
                    modifier = Modifier.weight(1f)
                ) { tab = DuroodCollectionTab.FAZILAT; openId = null }
                DuroodCollectionTabChip(
                    label = "Favourite",
                    count = favouriteCount,
                    selected = tab == DuroodCollectionTab.FAVOURITE,
                    modifier = Modifier.weight(1f)
                ) { tab = DuroodCollectionTab.FAVOURITE; openId = null }
            }

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(200) },
                singleLine = true,
                placeholder = { Text(text = "Search Durood") },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_durood_collection_search")
            )

            Spacer(modifier = Modifier.height(12.dp))

            when {
                entries == null -> Text(
                    text = "Loading…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext
                )
                all.isEmpty() -> Text(
                    text = "Durood are downloading. Please open again in a little while.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext
                )
                visible.isEmpty() && !showDalail -> Text(
                    text = if (tab == DuroodCollectionTab.FAVOURITE && query.isBlank())
                        "No favourite Durood yet. Tap the star on any Durood to add it here."
                    else "No Durood found.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext
                )
                else -> LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .testTag("home_durood_collection_list")
                ) {
                    if (showDalail) {
                        item(key = "dalail_group") {
                            DuroodCollectionDalailRow(
                                sections = dalailSections,
                                open = dalailOpen,
                                openSectionId = openId,
                                favouriteIds = favouriteIds,
                                onToggleOpen = { dalailOpen = !dalailOpen },
                                onToggleSection = { id ->
                                    openId = if (openId == id) null else id
                                },
                                onToggleFavourite = { id ->
                                    favouriteIds = if (id in favouriteIds)
                                        favouriteIds - id
                                    else favouriteIds + id
                                    saveDuroodFavouriteIds(context, favouriteIds)
                                }
                            )
                            HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                        }
                    }
                    items(visible, key = { it.id }) { entry ->
                        DuroodCollectionRow(
                            entry = entry,
                            open = openId == entry.id,
                            favourite = entry.id in favouriteIds,
                            onToggleOpen = {
                                openId = if (openId == entry.id) null else entry.id
                            },
                            onToggleFavourite = {
                                favouriteIds = if (entry.id in favouriteIds)
                                    favouriteIds - entry.id
                                else favouriteIds + entry.id
                                saveDuroodFavouriteIds(context, favouriteIds)
                            }
                        )
                        HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun DuroodCollectionDalailRow(
    sections: List<LocalQaEntity>,
    open: Boolean,
    openSectionId: String?,
    favouriteIds: Set<String>,
    onToggleOpen: () -> Unit,
    onToggleSection: (String) -> Unit,
    onToggleFavourite: (String) -> Unit
) {
    val palette = AppThemeColors.palette
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleOpen)
                .padding(vertical = 12.dp)
                .testTag("durood_dalail_group"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "دلائل الخیرات",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Dalail-ul-Khairat · ${sections.size} hisse, din ba din tartib se",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext
                )
            }
            Icon(
                imageVector = if (open) Icons.Filled.KeyboardArrowUp
                else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = palette.onCardSubtext,
                modifier = Modifier.size(20.dp)
            )
        }
        if (open) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, bottom = 8.dp)
            ) {
                sections.forEach { section ->
                    DuroodCollectionRow(
                        entry = section,
                        open = openSectionId == section.id,
                        favourite = section.id in favouriteIds,
                        onToggleOpen = { onToggleSection(section.id) },
                        onToggleFavourite = { onToggleFavourite(section.id) }
                    )
                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                }
            }
        }
    }
}

@Composable
private fun DuroodCollectionTabChip(
    label: String,
    count: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val palette = AppThemeColors.palette
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) palette.accent else palette.cardSurface)
            .border(
                1.dp,
                if (selected) palette.accent else palette.hairline,
                RoundedCornerShape(999.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "$label $count",
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) palette.onAccent else palette.onCard,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun DuroodCollectionRow(
    entry: LocalQaEntity,
    open: Boolean,
    favourite: Boolean,
    onToggleOpen: () -> Unit,
    onToggleFavourite: () -> Unit
) {
    val context = LocalContext.current
    val palette = AppThemeColors.palette
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleOpen)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = duroodCollectionDisplayTitle(entry),
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
                if (entry.titleEn.isNotBlank()) {
                    Text(
                        text = entry.titleEn,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onToggleFavourite)
                    .testTag("durood_favourite_${entry.id}"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (favourite) Icons.Filled.Star
                    else Icons.Outlined.StarBorder,
                    contentDescription = if (favourite) "Remove from favourite"
                    else "Add to favourite",
                    tint = if (favourite) DUROOD_COLLECTION_GREEN else palette.onCardSubtext,
                    modifier = Modifier.size(24.dp)
                )
            }
            Icon(
                imageVector = if (open) Icons.Filled.KeyboardArrowUp
                else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = palette.onCardSubtext,
                modifier = Modifier.size(20.dp)
            )
        }

        if (open) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val faslSections = remember(entry.id, entry.duroodTextAr) {
                    duroodCollectionFaslSections(entry.duroodTextAr)
                }
                if (faslSections.isNotEmpty()) {
                    var openFasl by remember(entry.id) {
                        mutableStateOf<Int?>(null)
                    }
                    faslSections.forEachIndexed { index, section ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        openFasl =
                                            if (openFasl == index) null else index
                                    }
                                    .padding(vertical = 10.dp)
                                    .testTag("durood_fasl_${entry.id}_${index + 1}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Fasl ${index + 1}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = section.title,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        textDirection = TextDirection.Rtl
                                    ),
                                    color = palette.onCardSubtext,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (openFasl == index)
                                        Icons.Filled.KeyboardArrowUp
                                    else Icons.Filled.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = palette.onCardSubtext,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            if (openFasl == index) {
                                Text(
                                    text = section.body,
                                    style = MaterialTheme.typography.titleLarge.copy(
                                        textDirection = TextDirection.Rtl,
                                        lineHeight = 38.sp
                                    ),
                                    color = palette.onCard,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 10.dp)
                                )
                            }
                            HorizontalDivider(
                                color = palette.hairline, thickness = 1.dp
                            )
                        }
                    }
                } else if (entry.duroodTextAr.isNotBlank()) {
                    Text(
                        text = entry.duroodTextAr.trim(),
                        style = MaterialTheme.typography.titleLarge.copy(
                            textDirection = TextDirection.Rtl,
                            lineHeight = 38.sp
                        ),
                        color = palette.onCard,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val body = duroodCollectionBody(entry)
                if (body.isNotBlank()) {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            textDirection = TextDirection.Rtl,
                            lineHeight = 30.sp
                        ),
                        color = palette.onCard,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (entry.reference.isNotBlank()) {
                    Text(
                        text = duroodCollectionHawala(entry),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            textDirection = TextDirection.Rtl
                        ),
                        color = palette.onCardSubtext,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DuroodCollectionActionChip(label = "Copy") {
                        val clipboard = context.getSystemService(
                            Context.CLIPBOARD_SERVICE
                        ) as? ClipboardManager
                        clipboard?.setPrimaryClip(
                            ClipData.newPlainText(
                                "Durood", duroodCollectionCopyText(entry)
                            )
                        )
                        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                    }
                    DuroodCollectionActionChip(label = "Share") {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(
                                Intent.EXTRA_TEXT,
                                duroodCollectionCopyText(entry)
                            )
                        }
                        runCatching {
                            context.startActivity(
                                Intent.createChooser(sendIntent, "Share Durood")
                            )
                        }
                    }
                    DuroodCollectionActionChip(
                        label = if (favourite) "Favourite ✓" else "Favourite"
                    ) { onToggleFavourite() }
                }
            }
        }
    }
}

@Composable
private fun DuroodCollectionActionChip(label: String, onClick: () -> Unit) {
    val palette = AppThemeColors.palette
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.accent)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = palette.onAccent,
            fontWeight = FontWeight.Bold
        )
    }
}
