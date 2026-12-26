package com.example

import com.example.data.local.LocalQaEntity
import com.example.ui.components.DuroodCollectionTab
import com.example.ui.components.duroodCollectionBody
import com.example.ui.components.duroodCollectionCopyText
import com.example.ui.components.duroodCollectionDisplayTitle
import com.example.ui.components.duroodCollectionSearch
import com.example.ui.components.duroodCollectionDalailSections
import com.example.ui.components.duroodCollectionFaslSections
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
    fun dalailSectionsGroupedInTartibNotLooseEntries() {
        // Owner shape: ek Dalail entry, hisse andar tartib se,
        // bahar alag entries nahi.
        val hizb5 = entry(id = "dalail_hizb5", title = "حزب 5", arabic = "x")
        val hizb1 = entry(id = "dalail_hizb1", title = "حزب 1", arabic = "x")
        val muqaddama = entry(id = "dalail_muqaddama", title = "مقدمہ", arabic = "x")
        val withDalail = all + listOf(hizb5, hizb1, muqaddama)
        assertEquals(
            listOf(muqaddama, hizb1, hizb5),
            duroodCollectionDalailSections(withDalail)
        )
        assertEquals(
            listOf(arabicEntry),
            duroodCollectionTabEntries(
                withDalail, DuroodCollectionTab.ARABIC, emptySet()
            )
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

    @Test
    fun qasidaFaslSectionsSplitByHeading() {
        val text = "اَلْفَصْلُ الْأَوَّلُ\n\n(١) pehla sher\n\n" +
            "اَلْفَصْلُ الثَّانِي\n\n(١٣) doosra sher\n"
        val sections = duroodCollectionFaslSections(text)
        assertEquals(2, sections.size)
        assertEquals("اَلْفَصْلُ الْأَوَّلُ", sections[0].title)
        assertEquals("(١) pehla sher", sections[0].body)
        assertEquals("(١٣) doosra sher", sections[1].body)
        // Aam durood (heading nahi) par fasl list nahi banti.
        assertTrue(duroodCollectionFaslSections("اَللّٰهُمَّ صَلِّ").isEmpty())
    }
}
