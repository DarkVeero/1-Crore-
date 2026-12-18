package com.example

import com.example.data.local.LocalQaEntity
import com.example.ui.components.DuroodCollectionTab
import com.example.ui.components.duroodCollectionBody
import com.example.ui.components.duroodCollectionCopyText
import com.example.ui.components.duroodCollectionDisplayTitle
import com.example.ui.components.duroodCollectionSearch
import com.example.ui.components.duroodCollectionTabEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DuroodCollectionTest {

    private fun entry(
        id: String,
        title: String,
        titleEn: String = "",
        arabic: String = "",
        answer: String = "",
        reference: String = ""
    ) = LocalQaEntity(
        id = id,
        title = title,
        titleEn = titleEn,
        answer = answer,
        reference = reference,
        category = "Durood",
        duroodTextAr = arabic
    )

    private val arabicEntry = entry(
        id = "durood_001",
        title = "درودِ تاج",
        titleEn = "Durood-e-Taj",
        arabic = "اَللّٰہُمَّ صَلِّ عَلٰی مُحَمَّدٍ",
        answer = "اَللّٰہُمَّ صَلِّ عَلٰی مُحَمَّدٍ\n\n**فضیلت:**\nروزی میں برکت",
        reference = "درود شریف کی برکتیں، صفحہ 10"
    )
    private val fazilatEntry = entry(
        id = "durood_002",
        title = "فضیلت والا",
        titleEn = "Fazilat Wala",
        answer = "**فضیلت:**\nبہت ثواب ہے"
    )
    private val all = listOf(arabicEntry, fazilatEntry)

    @Test
    fun tabsSplitArabicFazilatFavourite() {
        assertEquals(
            listOf(arabicEntry),
            duroodCollectionTabEntries(all, DuroodCollectionTab.ARABIC, emptySet())
        )
        assertEquals(
            listOf(fazilatEntry),
            duroodCollectionTabEntries(all, DuroodCollectionTab.FAZILAT, emptySet())
        )
        assertEquals(
            listOf(fazilatEntry),
            duroodCollectionTabEntries(
                all, DuroodCollectionTab.FAVOURITE, setOf("durood_002", "missing_id")
            )
        )
        assertTrue(
            duroodCollectionTabEntries(
                all, DuroodCollectionTab.FAVOURITE, emptySet()
            ).isEmpty()
        )
    }

    @Test
    fun searchMatchesRomanUrduAndBodyWithoutAiraab() {
        assertEquals(all, duroodCollectionSearch(all, "  "))
        assertEquals(
            listOf(arabicEntry), duroodCollectionSearch(all, "taj")
        )
        assertEquals(
            listOf(arabicEntry), duroodCollectionSearch(all, "درود تاج")
        )
        assertEquals(
            listOf(fazilatEntry), duroodCollectionSearch(all, "ثواب")
        )
        assertTrue(duroodCollectionSearch(all, "nonexistent").isEmpty())
    }

    @Test
    fun bodyStripsArabicPrefixAndBoldMarkers() {
        assertEquals("فضیلت:\nروزی میں برکت", duroodCollectionBody(arabicEntry))
        assertEquals("فضیلت:\nبہت ثواب ہے", duroodCollectionBody(fazilatEntry))
    }

    @Test
    fun displayTitleUsesNameOrFazilatWhenGeneric() {
        assertEquals("درودِ تاج", duroodCollectionDisplayTitle(arabicEntry))
        val generic = entry(
            id = "durood_095",
            title = "درود شریف",
            answer = "**فضیلت:**\nچھ لاکھ درود شریف پڑھنے کا ثواب ملتا ہے۔ مزید تفصیل"
        )
        assertEquals(
            "چھ لاکھ درود شریف پڑھنے کا ثواب ملتا ہے",
            duroodCollectionDisplayTitle(generic)
        )
    }

    @Test
    fun copyTextCarriesNameArabicBodyAndHawala() {
        val text = duroodCollectionCopyText(arabicEntry)
        assertTrue(text.startsWith("درودِ تاج"))
        assertTrue(text.contains("اَللّٰہُمَّ صَلِّ عَلٰی مُحَمَّدٍ"))
        assertTrue(text.contains("روزی میں برکت"))
        assertTrue(text.endsWith("حوالہ: درود شریف کی برکتیں، صفحہ 10"))
        // No blank hawala line invented for entries without one.
        assertTrue(!duroodCollectionCopyText(fazilatEntry).endsWith("\n"))
    }
}
