package com.example

import com.example.data.local.OpenAccessCivilCatalog
import com.example.data.model.BookSourceType
import com.example.data.model.CivilSubject
import com.example.data.remote.isBotWalledPdfHost
import com.example.data.remote.parseOpenAlexBookResults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CatalogVerificationTest {

    @Test
    fun starterCatalogHasOver200VerifiedDirectPdfBooksAcrossAllDisciplines() {
        val starters = OpenAccessCivilCatalog.starterVolumes()
        assertTrue("Expected at least 230 curated starter books, found ${starters.size}", starters.size >= 230)

        val uniqueIds = starters.map { it.id }.toSet()
        assertEquals("Duplicate starter book IDs detected", starters.size, uniqueIds.size)

        starters.forEach { book ->
            assertFalse(
                "Blocked sourceType ${book.sourceType} found on ${book.id}",
                book.sourceType == BookSourceType.OAPEN.name || book.sourceType == BookSourceType.DOAB.name
            )
            val url = book.pdfDownloadUrl
            assertFalse("Missing direct pdfDownloadUrl on ${book.id}", url.isNullOrBlank())
            assertTrue("Non-HTTPS pdfDownloadUrl on ${book.id}: $url", url!!.startsWith("https://"))
            assertFalse("Bot-walled PDF host found on ${book.id}: $url", isBotWalledPdfHost(url))
        }

        val countBySubject = starters.groupingBy { it.subjectKey }.eachCount()
        CivilSubject.entries.forEach { subject ->
            val count = countBySubject[subject.name] ?: 0
            assertTrue(
                "Subject ${subject.name} should have at least 10 verified books, found $count",
                count >= 10
            )
        }
    }

    @Test
    fun openAlexParserSkipsBotWalledHostsAndSelectsUnrestrictedMirror() {
        assertTrue(isBotWalledPdfHost("https://library.oapen.org/bitstream/handle/20.500.12657/12345/book.pdf"))
        assertTrue(isBotWalledPdfHost("https://directory.doabooks.org/bitstream/1234/book.pdf"))
        assertTrue(isBotWalledPdfHost("https://link.springer.com/content/pdf/10.1007/978-3-030-00000-0.pdf"))
        assertFalse(isBotWalledPdfHost("https://archive.org/download/item/book.pdf"))
        assertFalse(isBotWalledPdfHost("https://arxiv.org/pdf/2101.00001.pdf"))

        val sampleJson = """
            {
              "results": [
                {
                  "id": "https://openalex.org/W1001",
                  "display_name": "Blocked Only Book",
                  "publication_year": 2023,
                  "best_oa_location": { "pdf_url": "https://library.oapen.org/bitstream/1/book.pdf" },
                  "locations": [
                    { "pdf_url": "https://link.springer.com/content/pdf/10.1007/test.pdf" }
                  ]
                },
                {
                  "id": "https://openalex.org/W1002",
                  "display_name": "Structural Hydraulics Handbook",
                  "publication_year": 2024,
                  "best_oa_location": { "pdf_url": "https://library.oapen.org/bitstream/2/book.pdf" },
                  "locations": [
                    { "pdf_url": "https://openknowledge.worldbank.org/bitstreams/abc/download" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = parseOpenAlexBookResults(sampleJson, emptySet(), emptySet())
        assertEquals(1, parsed.size)
        assertEquals("oa_W1002", parsed.first().id)
        assertEquals("https://openknowledge.worldbank.org/bitstreams/abc/download", parsed.first().pdfDownloadUrl)
    }
}
