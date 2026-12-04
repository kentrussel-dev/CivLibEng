package com.example.data.repository

import android.content.Context
import android.net.Uri
import com.example.data.local.BookEntity
import com.example.data.local.BookPageEntity
import com.example.data.local.BookmarkEntity
import com.example.data.local.CivLibDao
import com.example.data.local.OpenAccessCivilCatalog
import com.example.data.model.BookFormat
import com.example.data.model.BookSourceType
import com.example.data.model.CivilSubject
import com.example.data.model.DiscoverBookResult
import com.example.data.model.DownloadProgress
import com.example.data.model.IsbnValidator
import com.example.data.pdf.PdfStorageHelper
import com.example.data.remote.FreeBookNetworkClient
import com.example.data.remote.GutendexBook
import com.example.data.remote.OpenLibraryDoc
import com.example.data.remote.PdfAvailabilityCheck
import com.example.data.remote.ResolvedPdfResource
import com.example.data.remote.UnrestrictedPdfUnavailableException
import com.example.data.remote.isBotWalledPdfHost
import com.example.data.remote.parseArxivEngineeringResults
import com.example.data.remote.parseInternetArchiveSearchResults
import com.example.data.remote.parseOpenAlexBookResults
import com.example.data.remote.parseOpenLibraryWorkSummary
import com.example.data.remote.resolveAllDSpacePdfCandidates
import com.example.data.remote.resolveAllInternetArchivePdfCandidates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.File
import java.util.UUID

data class CombinedSearchResults(
    val localMatches: List<BookEntity>,
    val remoteResults: List<DiscoverBookResult>,
    val usedNetwork: Boolean,
    val errorMessage: String? = null
)

class BookRepository(
    private val context: Context,
    private val dao: CivLibDao
) {
    val allBooks: Flow<List<BookEntity>> = dao.observeAllBooks()
    val offlineBooks: Flow<List<BookEntity>> = dao.observeOfflineBooks()
    val lastOpenedBook: Flow<BookEntity?> = dao.observeLastOpenedBook()
    val allBookmarks: Flow<List<BookmarkEntity>> = dao.observeAllBookmarks()

    private val auditPrefs by lazy {
        context.getSharedPreferences("civlib_catalog_audit_prefs", Context.MODE_PRIVATE)
    }

    private fun getUnavailableBookIds(): Set<String> {
        return auditPrefs.getStringSet("unavailable_book_ids", emptySet())?.toSet() ?: emptySet()
    }

    private fun markBookUnavailable(bookId: String) {
        synchronized(auditPrefs) {
            val current = getUnavailableBookIds().toMutableSet()
            if (current.add(bookId)) {
                auditPrefs.edit().putStringSet("unavailable_book_ids", current).apply()
            }
        }
    }

    private fun clearUnavailableIfPresent(bookId: String) {
        synchronized(auditPrefs) {
            val current = getUnavailableBookIds().toMutableSet()
            if (current.remove(bookId)) {
                auditPrefs.edit().putStringSet("unavailable_book_ids", current).apply()
            }
        }
    }

    private sealed interface PdfVerificationResult {
        data class Verified(val resource: ResolvedPdfResource) : PdfVerificationResult
        data object Unavailable : PdfVerificationResult
        data object NetworkError : PdfVerificationResult
    }

    private sealed interface CandidateListResult {
        data class Found(val candidates: List<ResolvedPdfResource>) : CandidateListResult
        data object Unavailable : CandidateListResult
        data object NetworkError : CandidateListResult
    }

    suspend fun ensureStarterCatalog() = withContext(Dispatchers.IO) {
        val unavailableIds = getUnavailableBookIds()
        val freshStarters = OpenAccessCivilCatalog.starterVolumes()
            .filter { it.id !in unavailableIds }
        val freshStarterIds = freshStarters.map { it.id }.toSet()

        // Remove any legacy non-offline starter books whose identifiers were retired or previously failed
        val existingStarters = dao.getNonOfflineStarterBooks()
        val retiredIds = existingStarters
            .filter { it.id !in freshStarterIds || it.id in unavailableIds }
            .map { it.id }
        if (retiredIds.isNotEmpty()) {
            dao.deleteNonOfflineBooksByIds(retiredIds)
        }
        if (unavailableIds.isNotEmpty()) {
            dao.deleteNonOfflineBooksByIds(unavailableIds.toList())
        }

        // Remove legacy non-offline DOAB/OAPEN or bot-walled records that fail with HTTP 403 / anti-bot walls
        dao.pruneUnresolvedDSpaceBooks()
        val blockedNonOfflineIds = dao.getNonOfflineBooks()
            .filter { book ->
                book.sourceType == BookSourceType.OAPEN.name ||
                    book.sourceType == BookSourceType.DOAB.name ||
                    isBotWalledPdfHost(book.pdfDownloadUrl)
            }
            .map { it.id }
        if (blockedNonOfflineIds.isNotEmpty()) {
            dao.deleteNonOfflineBooksByIds(blockedNonOfflineIds)
        }

        // Upsert verified starter catalog records (preserving already-downloaded offline copies)
        for (starter in freshStarters) {
            val existing = dao.getBookById(starter.id)
            if (existing == null) {
                dao.insertBook(starter)
            } else if (!existing.isOfflineAvailable) {
                val idChanged = existing.archiveIdentifier != starter.archiveIdentifier ||
                    existing.externalKey != starter.externalKey ||
                    existing.sourceType != starter.sourceType
                dao.insertBook(
                    starter.copy(
                        currentPage = existing.currentPage,
                        lastOpenedAt = existing.lastOpenedAt,
                        pdfDownloadUrl = if (idChanged) starter.pdfDownloadUrl else (existing.pdfDownloadUrl ?: starter.pdfDownloadUrl),
                        fileSizeBytes = if (idChanged) 0L else existing.fileSizeBytes
                    )
                )
            }
        }
    }

    /**
     * Deeply hydrates the Engineering Library shelves with verified, unrestricted full-length PDFs
     * across Internet Archive, OAPEN, OpenAlex Open Books, arXiv Engineering, and DOAB.
     * Supports pagination (`page = 1, 2, 3...`) so users can pull hundreds of additional free PDFs,
     * and inserts verified books incrementally so shelves update live during sync.
     */
    suspend fun syncOpenAccessCatalog(
        isOnline: Boolean,
        page: Int = 1
    ): Int = withContext(Dispatchers.IO) {
        if (!isOnline) return@withContext 0
        val safePage = page.coerceAtLeast(1)

        val unavailableIds = getUnavailableBookIds()
        val existingIds = dao.getAllBookIds().toSet()
        var totalInserted = 0
        val insertMutex = Mutex()
        val pendingBatch = mutableListOf<BookEntity>()

        coroutineScope {
            // Run starter audit concurrently with live discovery on page 1 so fresh verified PDFs stream in immediately
            val auditJob = if (safePage == 1) {
                async { auditAndPruneExistingCatalogBooks() }
            } else {
                null
            }
            val iaSubjects = listOf(
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"engineering mechanics\" OR \"statics\" OR \"dynamics\" OR \"theoretical mechanics\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"surveying\" OR \"geodesy\" OR \"topographic surveying\" OR \"photogrammetry\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"strength of materials\" OR \"mechanics of materials\" OR \"concrete technology\" OR \"building materials\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"structural analysis\" OR \"reinforced concrete\" OR \"prestressed concrete\" OR \"steel structures\" OR \"bridge engineering\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"soil mechanics\" OR \"foundation engineering\" OR \"geotechnical engineering\" OR \"rock mechanics\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"open channel hydraulics\" OR \"fluid mechanics\" OR \"engineering hydrology\" OR \"hydraulic engineering\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"highway engineering\" OR \"transportation engineering\" OR \"pavement design\" OR \"railway engineering\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"water supply\" OR \"wastewater engineering\" OR \"environmental engineering\" OR \"sanitary engineering\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"construction management\" OR \"construction planning\" OR \"building construction\" OR \"cost estimating\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"engineering mathematics\" OR \"differential and integral calculus\" OR \"differential equations\" OR \"numerical methods\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"engineering physics\" OR \"applied physics\" OR \"classical mechanics\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"finite element\" OR \"earthquake engineering\" OR \"structural dynamics\" OR \"plates and shells\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"mechanical engineering\" OR \"machine design\" OR \"engineering thermodynamics\" OR \"heat transfer\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"electrical engineering\" OR \"circuit analysis\" OR \"power systems\" OR \"control systems\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"electronics engineering\" OR \"chemical engineering\" OR \"materials science\" OR \"metallurgy\")",
                "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND (\"Corps of Engineers\" OR \"FHWA\" OR \"Bureau of Reclamation\") AND (\"engineering manual\" OR \"design manual\" OR \"handbook\")"
            )

            val openAlexQueries = listOf(
                "civil engineering structural analysis concrete steel",
                "geotechnical soil mechanics foundation engineering",
                "hydraulics fluid mechanics hydrology water engineering",
                "transportation highway pavement construction management",
                "mechanical engineering thermodynamics heat transfer",
                "electrical engineering circuits power control robotics",
                "chemical engineering materials science mechanics",
                "engineering mathematics finite element earthquake dynamics"
            )

            val arxivQueries = listOf(
                "(cat:cs.CE OR cat:physics.flu-dyn) AND (all:textbook OR all:\"lecture notes\" OR all:handbook OR all:engineering)",
                "(cat:eess.SY OR cat:eess.SP) AND (all:textbook OR all:\"lecture notes\" OR all:control OR all:circuits)",
                "(cat:math.NA OR cat:physics.class-ph) AND (all:\"finite element\" OR all:\"mechanics\" OR all:\"numerical methods\" OR all:structural)",
                "all:\"civil engineering\" OR all:\"structural engineering\" OR all:\"fluid mechanics\" OR all:\"thermodynamics\"",
                "all:\"soil mechanics\" OR all:\"geotechnical\" OR all:\"earthquake engineering\" OR all:\"continuum mechanics\"",
                "all:\"control theory\" OR all:\"signal processing\" OR all:\"power systems\" OR all:\"robotics\"",
                "all:\"heat transfer\" OR all:\"solid mechanics\" OR all:\"elasticity\" OR all:\"vibration\"",
                "all:\"engineering mathematics\" OR all:\"linear algebra\" OR all:\"differential equations\" OR all:\"optimization\""
            )

            val fetchGate = Semaphore(8)

            val iaDeferreds = iaSubjects.map { query ->
                async {
                    fetchGate.withPermit {
                        runCatching {
                            val raw = FreeBookNetworkClient.internetArchiveApi
                                .advancedSearchRaw(query = query, rows = 14, page = safePage)
                                .string()
                            parseInternetArchiveSearchResults(raw, emptySet(), existingIds)
                        }.getOrDefault(emptyList())
                    }
                }
            }

            val openAlexDeferreds = openAlexQueries.map { q ->
                async {
                    fetchGate.withPermit {
                        runCatching {
                            val raw = FreeBookNetworkClient.openAlexApi
                                .searchOpenAccessBooksRaw(search = q, perPage = 24, page = safePage)
                                .string()
                            parseOpenAlexBookResults(raw, emptySet(), existingIds)
                        }.getOrDefault(emptyList())
                    }
                }
            }

            val arxivStart = (safePage - 1) * 18
            val arxivDeferreds = arxivQueries.map { q ->
                async {
                    fetchGate.withPermit {
                        runCatching {
                            val raw = FreeBookNetworkClient.arxivApi
                                .searchEngineeringRaw(searchQuery = q, start = arxivStart, maxResults = 18)
                                .string()
                            parseArxivEngineeringResults(raw, emptySet(), existingIds)
                        }.getOrDefault(emptyList())
                    }
                }
            }

            val rawCandidates = (
                arxivDeferreds.flatMap { it.await() } +
                    iaDeferreds.flatMap { it.await() } +
                    openAlexDeferreds.flatMap { it.await() }
                )
                .distinctBy { it.id }
                .distinctBy { it.title.lowercase().replace(Regex("[^a-z0-9]"), "").take(48) }
                .filter { it.id !in existingIds && it.id !in unavailableIds }

            // Step 2: Verify every candidate actually serves a real %PDF- stream and flush live in small batches
            val verifyGate = Semaphore(12)
            rawCandidates.map { candidate ->
                async {
                    verifyGate.withPermit {
                        val verifiedItem = when (
                            val check = resolveAndVerifyPdf(
                                sourceType = candidate.sourceType,
                                archiveIdentifier = candidate.archiveIdentifier,
                                externalKey = candidate.externalKey,
                                existingPdfUrl = candidate.pdfDownloadUrl,
                                existingCoverUrl = candidate.coverUrl
                            )
                        ) {
                            is PdfVerificationResult.Verified -> candidate.copy(
                                pdfDownloadUrl = check.resource.downloadUrl,
                                coverUrl = candidate.coverUrl ?: check.resource.coverUrl,
                                fileSizeBytes = check.resource.fileSizeBytes.takeIf { it > 0L }
                                    ?: candidate.fileSizeBytes
                            )
                            else -> null
                        }
                        if (verifiedItem != null) {
                            val entity = verifiedItem.toCatalogBookEntity()
                            var batchToFlush: List<BookEntity>? = null
                            insertMutex.withLock {
                                pendingBatch.add(entity)
                                if (pendingBatch.size >= 6) {
                                    batchToFlush = pendingBatch.toList()
                                    pendingBatch.clear()
                                }
                            }
                            batchToFlush?.let { batch ->
                                dao.insertBooksIgnore(batch)
                                insertMutex.withLock { totalInserted += batch.size }
                            }
                        }
                    }
                }
            }.awaitAll()

            auditJob?.await()
        }

        if (pendingBatch.isNotEmpty()) {
            dao.insertBooksIgnore(pendingBatch)
            totalInserted += pendingBatch.size
        }
        totalInserted
    }

    /**
     * Checks existing non-offline PDF catalog records that have not yet been verified with a direct
     * pdfDownloadUrl. Updates valid entries immediately with their resolved URL and immediately
     * deletes + remembers any entry whose remote repository confirms no free PDF exists.
     */
    private suspend fun auditAndPruneExistingCatalogBooks() = coroutineScope {
        val unverified = dao.getNonOfflineBooks().filter { book ->
            book.formatType == BookFormat.PDF.name &&
                book.sourceType != BookSourceType.LOCAL_IMPORT.name &&
                book.pdfDownloadUrl.isNullOrBlank()
        }
        if (unverified.isEmpty()) return@coroutineScope

        val gate = Semaphore(12)
        unverified.map { book ->
            async {
                gate.withPermit {
                    val source = BookSourceType.entries.firstOrNull { it.name == book.sourceType }
                        ?: BookSourceType.INTERNET_ARCHIVE
                    when (
                        val check = resolveAndVerifyPdf(
                            sourceType = source,
                            archiveIdentifier = book.archiveIdentifier,
                            externalKey = book.externalKey,
                            existingPdfUrl = book.pdfDownloadUrl,
                            existingCoverUrl = book.coverUrl
                        )
                    ) {
                        is PdfVerificationResult.Verified -> {
                            clearUnavailableIfPresent(book.id)
                            dao.updateResolvedPdfMetadata(
                                bookId = book.id,
                                pdfDownloadUrl = check.resource.downloadUrl,
                                coverUrl = check.resource.coverUrl,
                                fileSizeBytes = check.resource.fileSizeBytes
                            )
                        }
                        PdfVerificationResult.Unavailable -> {
                            markBookUnavailable(book.id)
                            dao.deleteNonOfflineBookById(book.id)
                        }
                        PdfVerificationResult.NetworkError -> {
                            // Never delete books on transient network/timeout errors
                        }
                    }
                }
            }
        }.awaitAll()
    }

    private suspend fun resolveAndVerifyPdf(
        sourceType: BookSourceType,
        archiveIdentifier: String?,
        externalKey: String?,
        existingPdfUrl: String?,
        existingCoverUrl: String?
    ): PdfVerificationResult {
        val triedUrls = mutableSetOf<String>()
        var sawNetworkError = false

        // 1. If we already have a direct PDF URL, verify it first
        if (!existingPdfUrl.isNullOrBlank()) {
            triedUrls.add(existingPdfUrl)
            when (FreeBookNetworkClient.verifyUnrestrictedPdfUrl(existingPdfUrl)) {
                PdfAvailabilityCheck.AVAILABLE -> {
                    return PdfVerificationResult.Verified(
                        ResolvedPdfResource(downloadUrl = existingPdfUrl, coverUrl = existingCoverUrl)
                    )
                }
                PdfAvailabilityCheck.NETWORK_ERROR -> sawNetworkError = true
                PdfAvailabilityCheck.UNAVAILABLE -> Unit
            }
        }

        // 2. Fetch all candidate URLs from the host metadata / handle API and probe until one works
        return when (val fresh = resolveFreshPdfCandidates(sourceType, archiveIdentifier, externalKey)) {
            is CandidateListResult.Found -> {
                for (candidate in fresh.candidates) {
                    if (!triedUrls.add(candidate.downloadUrl)) continue
                    when (FreeBookNetworkClient.verifyUnrestrictedPdfUrl(candidate.downloadUrl)) {
                        PdfAvailabilityCheck.AVAILABLE -> {
                            return PdfVerificationResult.Verified(
                                candidate.copy(coverUrl = candidate.coverUrl ?: existingCoverUrl)
                            )
                        }
                        PdfAvailabilityCheck.NETWORK_ERROR -> sawNetworkError = true
                        PdfAvailabilityCheck.UNAVAILABLE -> Unit
                    }
                }
                if (sawNetworkError) PdfVerificationResult.NetworkError else PdfVerificationResult.Unavailable
            }
            CandidateListResult.NetworkError -> PdfVerificationResult.NetworkError
            CandidateListResult.Unavailable -> {
                if (sawNetworkError) PdfVerificationResult.NetworkError else PdfVerificationResult.Unavailable
            }
        }
    }

    private suspend fun resolveFreshPdfCandidates(
        sourceType: BookSourceType,
        archiveIdentifier: String?,
        externalKey: String?
    ): CandidateListResult {
        if (sourceType == BookSourceType.ARXIV && !externalKey.isNullOrBlank()) {
            val cleanCode = externalKey.trim()
            return CandidateListResult.Found(
                listOf(
                    ResolvedPdfResource(downloadUrl = "https://arxiv.org/pdf/$cleanCode.pdf"),
                    ResolvedPdfResource(downloadUrl = "https://export.arxiv.org/pdf/$cleanCode.pdf")
                )
            )
        }

        if (!archiveIdentifier.isNullOrBlank()) {
            return try {
                val rawMeta = FreeBookNetworkClient.internetArchiveApi
                    .getItemMetadataRaw(archiveIdentifier)
                    .string()
                val candidates = resolveAllInternetArchivePdfCandidates(archiveIdentifier, rawMeta)
                if (candidates.isNotEmpty()) {
                    CandidateListResult.Found(candidates)
                } else {
                    CandidateListResult.Unavailable
                }
            } catch (http: HttpException) {
                if (http.code() in listOf(401, 403, 404, 410)) {
                    CandidateListResult.Unavailable
                } else {
                    CandidateListResult.NetworkError
                }
            } catch (_: Exception) {
                CandidateListResult.NetworkError
            }
        }

        if ((sourceType == BookSourceType.OAPEN || sourceType == BookSourceType.DOAB) &&
            !externalKey.isNullOrBlank()
        ) {
            val parts = externalKey.trim('/').split("/", limit = 2)
            if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                return CandidateListResult.Unavailable
            }
            val api = if (sourceType == BookSourceType.OAPEN) {
                FreeBookNetworkClient.oapenApi
            } else {
                FreeBookNetworkClient.doabApi
            }
            val baseUrl = if (sourceType == BookSourceType.OAPEN) {
                "https://library.oapen.org"
            } else {
                "https://directory.doabooks.org"
            }
            return try {
                val rawHandle = api.getHandleRaw(parts[0], parts[1]).string()
                val candidates = resolveAllDSpacePdfCandidates(baseUrl, rawHandle)
                if (candidates.isNotEmpty()) {
                    CandidateListResult.Found(candidates)
                } else {
                    CandidateListResult.Unavailable
                }
            } catch (http: HttpException) {
                if (http.code() in listOf(401, 403, 404, 410)) {
                    CandidateListResult.Unavailable
                } else {
                    CandidateListResult.NetworkError
                }
            } catch (_: Exception) {
                CandidateListResult.NetworkError
            }
        }

        return CandidateListResult.Unavailable
    }

    fun observeBookById(bookId: String): Flow<BookEntity?> = dao.observeBookById(bookId)

    fun observePagesForBook(bookId: String): Flow<List<BookPageEntity>> = dao.observePagesForBook(bookId)

    fun observeBookmarksForBook(bookId: String): Flow<List<BookmarkEntity>> = dao.observeBookmarksForBook(bookId)

    suspend fun recordReadingProgress(bookId: String, pageNumber: Int) = withContext(Dispatchers.IO) {
        dao.updateReadingProgress(
            bookId = bookId,
            pageNumber = pageNumber.coerceAtLeast(1),
            timestamp = System.currentTimeMillis()
        )
    }

    suspend fun toggleBookmark(
        bookId: String,
        bookTitle: String,
        pageNumber: Int,
        chapterTitle: String
    ): Boolean = withContext(Dispatchers.IO) {
        val existing = dao.getBookmarkForPage(bookId, pageNumber)
        if (existing != null) {
            dao.deleteBookmarkForPage(bookId, pageNumber)
            false
        } else {
            dao.insertBookmark(
                BookmarkEntity(
                    bookId = bookId,
                    bookTitle = bookTitle,
                    pageNumber = pageNumber,
                    chapterTitle = chapterTitle
                )
            )
            true
        }
    }

    suspend fun saveReviewNote(
        bookId: String,
        bookTitle: String,
        pageNumber: Int,
        chapterTitle: String,
        noteText: String
    ) = withContext(Dispatchers.IO) {
        val existing = dao.getBookmarkForPage(bookId, pageNumber)
        val trimmed = noteText.trim()
        if (existing != null) {
            dao.insertBookmark(
                existing.copy(
                    noteText = trimmed,
                    chapterTitle = chapterTitle,
                    createdAt = System.currentTimeMillis()
                )
            )
        } else {
            dao.insertBookmark(
                BookmarkEntity(
                    bookId = bookId,
                    bookTitle = bookTitle,
                    pageNumber = pageNumber,
                    chapterTitle = chapterTitle,
                    noteText = trimmed
                )
            )
        }
    }

    suspend fun deleteBookmark(bookmarkId: Long) = withContext(Dispatchers.IO) {
        dao.deleteBookmarkById(bookmarkId)
    }

    suspend fun removeOfflineDownload(book: BookEntity) = withContext(Dispatchers.IO) {
        book.localPdfPath?.let { path -> runCatching { File(path).delete() } }
        if (book.sourceType == BookSourceType.LOCAL_IMPORT.name) {
            book.localCoverPath?.let { path -> runCatching { File(path).delete() } }
            dao.deleteBookById(book.id)
        } else if (book.isCuratedStarter) {
            dao.clearDownloadedPdf(book.id)
        } else {
            book.localCoverPath?.let { path -> runCatching { File(path).delete() } }
            dao.deleteBookById(book.id)
        }
    }

    /**
     * Zero-permission Storage Access Framework import of a local PDF textbook from the user's device.
     */
    suspend fun importLocalPdfTextbook(
        uri: Uri,
        title: String,
        author: String,
        isbn: String,
        subject: CivilSubject
    ): Result<BookEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val bookId = "local_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val destPdf = PdfStorageHelper.pdfFileForBook(context, bookId)
            val destCover = PdfStorageHelper.coverFileForBook(context, bookId)

            PdfStorageHelper.copyUriToPrivatePdf(context, uri, destPdf).getOrThrow()
            val inspection = PdfStorageHelper.inspectPdfAndExtractCover(destPdf, destCover).getOrThrow()

            val cleanTitle = title.trim().ifBlank { PdfStorageHelper.resolveDisplayName(context, uri) }
            val cleanAuthor = author.trim().ifBlank { "Personal Reference" }
            val cleanIsbn = isbn.trim().ifBlank { "LOCAL-${bookId.takeLast(6).uppercase()}" }

            val entity = BookEntity(
                id = bookId,
                title = cleanTitle,
                author = cleanAuthor,
                isbn = cleanIsbn,
                subjectKey = subject.name,
                courseCode = subject.courseCode,
                publisher = "Device Imported PDF",
                publishYear = 2026,
                edition = "Full Local PDF",
                description = "Imported full-length PDF textbook (${inspection.pageCount} pages) saved in CivLib's offline vault for ${subject.courseCode} — ${subject.displayName}.",
                sourceType = BookSourceType.LOCAL_IMPORT.name,
                formatType = BookFormat.PDF.name,
                localCoverPath = inspection.coverPath,
                coverArtKey = subject.defaultCoverArtKey,
                isOfflineAvailable = true,
                isCuratedStarter = false,
                totalPages = inspection.pageCount,
                currentPage = 1,
                lastOpenedAt = System.currentTimeMillis(),
                fileSizeBytes = inspection.fileSizeBytes,
                localPdfPath = destPdf.absolutePath
            )
            dao.insertBook(entity)
            entity
        }
    }

    suspend fun searchAcrossRepositories(
        rawQuery: String,
        isOnline: Boolean,
        page: Int = 1
    ): CombinedSearchResults = withContext(Dispatchers.IO) {
        val query = rawQuery.trim()
        val safePage = page.coerceAtLeast(1)
        if (query.isEmpty()) {
            return@withContext CombinedSearchResults(emptyList(), emptyList(), usedNetwork = false)
        }

        val normalized = IsbnValidator.normalize(query)
        val localMatches = if (safePage == 1) dao.searchLocalBooks(query, normalized) else emptyList()
        val allLocalIds = dao.getAllBookIds().toSet()
        val offlineIds = localMatches.filter { it.isOfflineAvailable }.map { it.id }.toSet()
        val localIsbns = localMatches.map { IsbnValidator.normalize(it.isbn) }.toSet()

        if (!isOnline) {
            return@withContext CombinedSearchResults(
                localMatches = localMatches,
                remoteResults = emptyList(),
                usedNetwork = false,
                errorMessage = "You are offline. Showing instant matches from your local Engineering repository."
            )
        }

        val isIsbn = IsbnValidator.isIsbnQuery(query)
        val remoteList = mutableListOf<DiscoverBookResult>()
        var anySucceeded = false

        coroutineScope {
            val iaDeferred = async {
                runCatching {
                    val iaQuery = if (isIsbn) {
                        "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND isbn:$normalized"
                    } else {
                        "mediatype:texts AND format:\"Text PDF\" AND -access-restricted-item:true AND -collection:inlibrary AND -collection:printdisabled AND ($query)"
                    }
                    val raw = FreeBookNetworkClient.internetArchiveApi
                        .advancedSearchRaw(query = iaQuery, rows = 20, page = safePage)
                        .string()
                    parseInternetArchiveSearchResults(raw, offlineIds, allLocalIds)
                }
            }

            val openAlexDeferred = async {
                runCatching {
                    val q = if (isIsbn) normalized else query
                    val raw = FreeBookNetworkClient.openAlexApi
                        .searchOpenAccessBooksRaw(search = q, perPage = 20, page = safePage)
                        .string()
                    parseOpenAlexBookResults(raw, offlineIds, allLocalIds)
                }
            }

            val arxivDeferred = async {
                if (isIsbn) {
                    Result.success(emptyList())
                } else {
                    runCatching {
                        val arxivQuery = "all:\"$query\" OR all:$query"
                        val raw = FreeBookNetworkClient.arxivApi
                            .searchEngineeringRaw(
                                searchQuery = arxivQuery,
                                start = (safePage - 1) * 14,
                                maxResults = 14
                            )
                            .string()
                        parseArxivEngineeringResults(raw, offlineIds, allLocalIds)
                    }
                }
            }

            val openLibDeferred = async {
                if (safePage > 1) {
                    Result.success(emptyList())
                } else {
                    runCatching {
                        val response = if (isIsbn) {
                            FreeBookNetworkClient.openLibraryApi.searchByIsbn(normalized)
                        } else {
                            FreeBookNetworkClient.openLibraryApi.searchByQuery(query)
                        }
                        response.docs
                            .mapNotNull { doc -> doc.toDiscoverResult(allLocalIds, offlineIds, localIsbns) }
                            .filter { !it.archiveIdentifier.isNullOrBlank() }
                    }
                }
            }

            val gutenbergDeferred = async {
                if (isIsbn || safePage > 1) {
                    Result.success(emptyList())
                } else {
                    runCatching {
                        val response = FreeBookNetworkClient.gutendexApi.searchBooks(query)
                        response.results
                            .take(10)
                            .map { it.toDiscoverResult(allLocalIds, offlineIds) }
                            .filter { !it.fullTextUrl.isNullOrBlank() }
                    }
                }
            }

            val rawCandidates = mutableListOf<DiscoverBookResult>()
            listOf(
                iaDeferred.await(),
                arxivDeferred.await(),
                openAlexDeferred.await(),
                openLibDeferred.await(),
                gutenbergDeferred.await()
            ).forEach { res ->
                res.onSuccess { items ->
                    anySucceeded = true
                    rawCandidates.addAll(items)
                }
            }

            // Filter out restricted / borrow-only PDFs so only genuinely downloadable titles appear
            val gate = Semaphore(10)
            val verifiedRemote = rawCandidates
                .distinctBy { it.id }
                .map { item ->
                    async {
                        if (item.sourceType == BookSourceType.GUTENBERG) {
                            return@async item
                        }
                        gate.withPermit {
                            when (
                                val check = resolveAndVerifyPdf(
                                    sourceType = item.sourceType,
                                    archiveIdentifier = item.archiveIdentifier,
                                    externalKey = item.externalKey,
                                    existingPdfUrl = item.pdfDownloadUrl,
                                    existingCoverUrl = item.coverUrl
                                )
                            ) {
                                is PdfVerificationResult.Verified -> item.copy(
                                    pdfDownloadUrl = check.resource.downloadUrl,
                                    coverUrl = item.coverUrl ?: check.resource.coverUrl,
                                    fileSizeBytes = check.resource.fileSizeBytes.takeIf { it > 0L }
                                        ?: item.fileSizeBytes,
                                    format = BookFormat.PDF
                                )
                                PdfVerificationResult.Unavailable -> null
                                PdfVerificationResult.NetworkError -> {
                                    if (!item.pdfDownloadUrl.isNullOrBlank()) item else null
                                }
                            }
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()

            remoteList.addAll(verifiedRemote)
        }

        CombinedSearchResults(
            localMatches = localMatches,
            remoteResults = remoteList.distinctBy { it.id },
            usedNetwork = true,
            errorMessage = if (!anySucceeded) {
                "Could not reach online repositories right now. Showing local library results."
            } else null
        )
    }

    /**
     * Downloads a real full-length PDF (or full Gutenberg text) for an existing catalog BookEntity.
     */
    suspend fun downloadBookEntityOffline(
        book: BookEntity,
        onProgress: (DownloadProgress) -> Unit
    ): Result<BookEntity> = withContext(Dispatchers.IO) {
        val resultModel = DiscoverBookResult(
            id = book.id,
            title = book.title,
            author = book.author,
            isbn = book.isbn,
            subject = CivilSubject.fromKey(book.subjectKey),
            publishYear = book.publishYear,
            publisher = book.publisher,
            description = book.description,
            coverUrl = book.coverUrl,
            sourceType = BookSourceType.entries.firstOrNull { it.name == book.sourceType }
                ?: BookSourceType.INTERNET_ARCHIVE,
            format = BookFormat.entries.firstOrNull { it.name == book.formatType } ?: BookFormat.PDF,
            externalKey = book.externalKey,
            archiveIdentifier = book.archiveIdentifier,
            pdfDownloadUrl = book.pdfDownloadUrl,
            fullTextUrl = book.fullTextUrl,
            estimatedPages = book.totalPages.takeIf { it > 0 },
            fileSizeBytes = book.fileSizeBytes,
            isAlreadyInLibrary = true,
            isOfflineDownloaded = book.isOfflineAvailable
        )
        downloadRemoteResultOffline(resultModel, preserveStarterFlag = book.isCuratedStarter, onProgress = onProgress)
    }

    /**
     * Resolves and streams a real full-length PDF from Internet Archive / OAPEN / DOAB / Open Library,
     * or downloads full Project Gutenberg text, saving it offline into Room + app-private storage.
     */
    suspend fun downloadRemoteResultOffline(
        result: DiscoverBookResult,
        preserveStarterFlag: Boolean = false,
        onProgress: (DownloadProgress) -> Unit
    ): Result<BookEntity> = withContext(Dispatchers.IO) {
        runCatching {
            onProgress(DownloadProgress(result.id, statusText = "Resolving full book link…"))

            if (result.sourceType == BookSourceType.GUTENBERG) {
                return@runCatching downloadGutenbergFullText(result, onProgress)
            }

            // Step 1: Collect all candidate free PDF URLs (cached direct link + fresh host mirrors)
            val candidateQueue = LinkedHashSet<String>()
            result.pdfDownloadUrl?.takeIf { it.isNotBlank() }?.let { candidateQueue.add(it) }
            var resolvedCover = result.coverUrl

            if (candidateQueue.isEmpty()) {
                when (val fresh = resolveFreshPdfCandidates(result.sourceType, result.archiveIdentifier, result.externalKey)) {
                    is CandidateListResult.Found -> {
                        fresh.candidates.forEach { c ->
                            candidateQueue.add(c.downloadUrl)
                            if (resolvedCover.isNullOrBlank() && !c.coverUrl.isNullOrBlank()) {
                                resolvedCover = c.coverUrl
                            }
                        }
                    }
                    CandidateListResult.Unavailable -> {
                        if (result.sourceType == BookSourceType.OPEN_LIBRARY) {
                            return@runCatching saveOpenLibraryStudyReference(result)
                        }
                        markBookUnavailable(result.id)
                        dao.deleteNonOfflineBookById(result.id)
                        throw UnrestrictedPdfUnavailableException(
                            "That mirror went offline and was cleared from your shelf. Pick any other textbook to download."
                        )
                    }
                    CandidateListResult.NetworkError -> {
                        throw IllegalStateException("Could not reach the book archive right now. Please check your connection and try again.")
                    }
                }
            }

            // Step 2: Stream real full-length PDF to app-private offline storage, trying fallback mirrors automatically
            if (candidateQueue.isNotEmpty()) {
                val pdfFile = PdfStorageHelper.pdfFileForBook(context, result.id)
                val coverFile = PdfStorageHelper.coverFileForBook(context, result.id)

                val triedUrls = mutableSetOf<String>()
                var activeUrl = ""
                var downloadAttempt: Result<File> = Result.failure(
                    UnrestrictedPdfUnavailableException("No working PDF mirror found.")
                )

                suspend fun tryDownloadFrom(url: String): Boolean {
                    if (!triedUrls.add(url)) return false
                    activeUrl = url
                    downloadAttempt = FreeBookNetworkClient.downloadPdfToFile(
                        url = url,
                        destinationFile = pdfFile,
                        onProgress = { dl, total ->
                            onProgress(
                                DownloadProgress(
                                    bookId = result.id,
                                    downloadedBytes = dl,
                                    totalBytes = total,
                                    statusText = "Downloading PDF…"
                                )
                            )
                        }
                    )
                    return downloadAttempt.isSuccess
                }

                var succeeded = false
                for (url in candidateQueue) {
                    if (tryDownloadFrom(url)) {
                        succeeded = true
                        break
                    }
                    if (downloadAttempt.exceptionOrNull() !is UnrestrictedPdfUnavailableException) {
                        break
                    }
                }

                // If the initial cached URL failed, resolve all fresh mirror URLs from host metadata and try each one
                if (!succeeded &&
                    downloadAttempt.exceptionOrNull() is UnrestrictedPdfUnavailableException
                ) {
                    val fresh = resolveFreshPdfCandidates(
                        result.sourceType,
                        result.archiveIdentifier,
                        result.externalKey
                    )
                    if (fresh is CandidateListResult.Found) {
                        for (c in fresh.candidates) {
                            if (resolvedCover.isNullOrBlank() && !c.coverUrl.isNullOrBlank()) {
                                resolvedCover = c.coverUrl
                            }
                            if (tryDownloadFrom(c.downloadUrl)) {
                                succeeded = true
                                break
                            }
                            if (downloadAttempt.exceptionOrNull() !is UnrestrictedPdfUnavailableException) {
                                break
                            }
                        }
                    }
                }

                if (succeeded) {
                    onProgress(DownloadProgress(result.id, statusText = "Indexing PDF pages…"))
                    val inspection = PdfStorageHelper.inspectPdfAndExtractCover(pdfFile, coverFile).getOrThrow()
                    clearUnavailableIfPresent(result.id)

                    val entity = BookEntity(
                        id = result.id,
                        title = result.title,
                        author = result.author,
                        isbn = result.isbn.ifBlank { "OPEN-${result.id.takeLast(6).uppercase()}" },
                        subjectKey = result.subject.name,
                        courseCode = result.subject.courseCode,
                        publisher = result.publisher.ifBlank { result.sourceType.displayLabel },
                        publishYear = result.publishYear ?: 2024,
                        edition = "Full Open-Access PDF",
                        description = result.description,
                        sourceType = result.sourceType.name,
                        formatType = BookFormat.PDF.name,
                        coverUrl = resolvedCover,
                        localCoverPath = inspection.coverPath,
                        coverArtKey = result.subject.defaultCoverArtKey,
                        isOfflineAvailable = true,
                        isCuratedStarter = preserveStarterFlag,
                        totalPages = inspection.pageCount,
                        currentPage = 1,
                        lastOpenedAt = System.currentTimeMillis(),
                        fileSizeBytes = inspection.fileSizeBytes,
                        localPdfPath = pdfFile.absolutePath,
                        pdfDownloadUrl = activeUrl,
                        archiveIdentifier = result.archiveIdentifier,
                        externalKey = result.externalKey
                    )
                    dao.insertBook(entity)
                    return@runCatching entity
                } else if (result.sourceType != BookSourceType.OPEN_LIBRARY) {
                    val cause = downloadAttempt.exceptionOrNull()
                    if (cause is UnrestrictedPdfUnavailableException) {
                        markBookUnavailable(result.id)
                        dao.deleteNonOfflineBookById(result.id)
                        throw UnrestrictedPdfUnavailableException(
                            "That mirror went offline and was cleared from your shelf. Pick any other textbook to download."
                        )
                    }
                    throw cause ?: IllegalStateException("PDF download failed. Please try again.")
                }
            }

            // Fallback strictly for Open Library catalog-only records
            if (result.sourceType == BookSourceType.OPEN_LIBRARY) {
                return@runCatching saveOpenLibraryStudyReference(result)
            }

            markBookUnavailable(result.id)
            dao.deleteNonOfflineBookById(result.id)
            throw UnrestrictedPdfUnavailableException(
                "That mirror went offline and was cleared from your shelf. Pick any other textbook to download."
            )
        }
    }

    private suspend fun downloadGutenbergFullText(
        result: DiscoverBookResult,
        onProgress: (DownloadProgress) -> Unit
    ): BookEntity {
        onProgress(DownloadProgress(result.id, statusText = "Downloading full public-domain text…"))
        val rawText = result.fullTextUrl?.let { FreeBookNetworkClient.downloadPlainText(it) }
            ?: throw IllegalStateException("Plain-text book URL not available")

        val cleaned = rawText
            .substringAfter("*** START OF", rawText)
            .substringAfter("\n\n", rawText)
            .substringBefore("*** END OF", rawText)
            .replace("\r\n", "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        val paragraphs = cleaned.split("\n\n").map { it.trim() }.filter { it.isNotEmpty() }
        val pages = mutableListOf<BookPageEntity>()
        val buffer = StringBuilder()
        var pageNum = 1

        for (para in paragraphs) {
            if (buffer.length + para.length > 1350 && buffer.isNotEmpty()) {
                pages.add(
                    BookPageEntity(
                        bookId = result.id,
                        pageNumber = pageNum,
                        chapterTitle = "Page $pageNum · ${result.title.take(36)}",
                        sectionLabel = "PROJECT GUTENBERG FULL TEXT",
                        contentBody = buffer.toString().trim()
                    )
                )
                buffer.clear()
                pageNum++
                if (pageNum > 350) break
            }
            if (buffer.isNotEmpty()) buffer.append("\n\n")
            buffer.append(para)
        }
        if (buffer.isNotEmpty() && pageNum <= 350) {
            pages.add(
                BookPageEntity(
                    bookId = result.id,
                    pageNumber = pageNum,
                    chapterTitle = "Page $pageNum · ${result.title.take(36)}",
                    sectionLabel = "PROJECT GUTENBERG FULL TEXT",
                    contentBody = buffer.toString().trim()
                )
            )
        }

        val entity = BookEntity(
            id = result.id,
            title = result.title,
            author = result.author,
            isbn = result.isbn,
            subjectKey = result.subject.name,
            courseCode = result.subject.courseCode,
            publisher = "Project Gutenberg",
            publishYear = result.publishYear ?: 1920,
            edition = "Public Domain Full Text",
            description = result.description,
            sourceType = BookSourceType.GUTENBERG.name,
            formatType = BookFormat.TEXT.name,
            coverUrl = result.coverUrl,
            coverArtKey = result.subject.defaultCoverArtKey,
            isOfflineAvailable = true,
            isCuratedStarter = false,
            totalPages = pages.size,
            currentPage = 1,
            lastOpenedAt = System.currentTimeMillis(),
            fileSizeBytes = cleaned.length.toLong(),
            fullTextUrl = result.fullTextUrl
        )
        dao.insertBook(entity)
        dao.deletePagesForBook(entity.id)
        dao.insertPages(pages)
        return entity
    }

    private suspend fun saveOpenLibraryStudyReference(result: DiscoverBookResult): BookEntity {
        val workId = result.externalKey?.removePrefix("/works/")?.trim()
        val summary = if (!workId.isNullOrBlank()) {
            runCatching {
                val raw = FreeBookNetworkClient.openLibraryApi.getWorkDetailRaw(workId).string()
                parseOpenLibraryWorkSummary(raw)
            }.getOrNull()
        } else null

        val desc = summary?.description?.takeIf { it.isNotBlank() } ?: result.description
        val topics = summary?.subjects?.take(14).orEmpty()

        val pages = buildList {
            add(
                BookPageEntity(
                    bookId = result.id,
                    pageNumber = 1,
                    chapterTitle = "Open Library Catalog Record",
                    sectionLabel = "ISBN REFERENCE DOSSIER",
                    contentBody = buildString {
                        append(desc.ifBlank { "${result.title} by ${result.author}." })
                        append("\n\nNote: This specific ISBN does not host an unrestricted open-access PDF on Internet Archive. You can import your own PDF copy via '+ Import PDF' on the Library screen or search Internet Archive / OAPEN for full open-access PDFs.")
                    },
                    formulaBlock = "ISBN: ${result.isbn.ifBlank { "N/A" }}\nSubject: ${result.subject.courseCode} · ${result.subject.displayName}\nPublisher: ${result.publisher}"
                )
            )
            if (topics.isNotEmpty()) {
                add(
                    BookPageEntity(
                        bookId = result.id,
                        pageNumber = 2,
                        chapterTitle = "Indexed Engineering Subjects",
                        sectionLabel = "CURRICULUM TAGS",
                        contentBody = topics.joinToString("\n") { "• $it" }
                    )
                )
            }
        }

        val entity = BookEntity(
            id = result.id,
            title = result.title,
            author = result.author,
            isbn = result.isbn.ifBlank { "OL-${result.id.takeLast(6).uppercase()}" },
            subjectKey = result.subject.name,
            courseCode = result.subject.courseCode,
            publisher = result.publisher,
            publishYear = result.publishYear ?: 2024,
            edition = "Open Library Record",
            description = desc,
            sourceType = BookSourceType.OPEN_LIBRARY.name,
            formatType = BookFormat.TEXT.name,
            coverUrl = result.coverUrl,
            coverArtKey = result.subject.defaultCoverArtKey,
            isOfflineAvailable = true,
            totalPages = pages.size,
            currentPage = 1,
            lastOpenedAt = System.currentTimeMillis(),
            externalKey = result.externalKey,
            archiveIdentifier = result.archiveIdentifier
        )
        dao.insertBook(entity)
        dao.deletePagesForBook(entity.id)
        dao.insertPages(pages)
        return entity
    }

    private fun DiscoverBookResult.toCatalogBookEntity(): BookEntity {
        return BookEntity(
            id = id,
            title = title,
            author = author,
            isbn = isbn.ifBlank { "OPEN-${id.takeLast(6).uppercase()}" },
            subjectKey = subject.name,
            courseCode = subject.courseCode,
            publisher = publisher.ifBlank { sourceType.displayLabel },
            publishYear = publishYear ?: 2024,
            edition = if (format == BookFormat.PDF) "Full Open PDF" else "Public Domain Text",
            description = description,
            sourceType = sourceType.name,
            formatType = format.name,
            coverUrl = coverUrl,
            coverArtKey = subject.defaultCoverArtKey,
            isOfflineAvailable = false,
            isCuratedStarter = false,
            totalPages = estimatedPages ?: 0,
            fileSizeBytes = fileSizeBytes,
            pdfDownloadUrl = pdfDownloadUrl,
            archiveIdentifier = archiveIdentifier,
            externalKey = externalKey,
            fullTextUrl = fullTextUrl
        )
    }

    private fun OpenLibraryDoc.toDiscoverResult(
        allLocalIds: Set<String>,
        offlineIds: Set<String>,
        localIsbns: Set<String>
    ): DiscoverBookResult? {
        val safeTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val safeAuthor = authorName?.firstOrNull()?.trim().orEmpty().ifBlank { "Unknown Author" }
        val chosenIsbn = isbn?.firstOrNull { it.length == 13 }
            ?: isbn?.firstOrNull { it.length == 10 }
            ?: isbn?.firstOrNull().orEmpty()
        val workKey = key ?: "/works/${safeTitle.hashCode()}"
        val id = "ol_${workKey.replace("/", "_")}"
        val subjectText = (subject.orEmpty().joinToString(" ") + " " + safeTitle)
        val inferredSubject = CivilSubject.inferFromText(subjectText)
        val coverUrl = coverId?.let { "https://covers.openlibrary.org/b/id/$it-L.jpg" }
        val iaId = internetArchiveIds?.firstOrNull()
        val alreadySaved = id in allLocalIds ||
            (chosenIsbn.isNotBlank() && IsbnValidator.normalize(chosenIsbn) in localIsbns)

        return DiscoverBookResult(
            id = id,
            title = safeTitle,
            author = safeAuthor,
            isbn = chosenIsbn,
            subject = inferredSubject,
            publishYear = firstPublishYear,
            publisher = publisher?.firstOrNull().orEmpty().ifBlank { "Open Library" },
            description = firstSentence?.firstOrNull()
                ?: "Open Library ISBN catalog entry in ${inferredSubject.displayName}.",
            coverUrl = coverUrl,
            sourceType = BookSourceType.OPEN_LIBRARY,
            format = if (iaId != null) BookFormat.PDF else BookFormat.TEXT,
            externalKey = workKey,
            archiveIdentifier = iaId,
            estimatedPages = medianPages,
            isAlreadyInLibrary = alreadySaved,
            isOfflineDownloaded = id in offlineIds
        )
    }

    private fun GutendexBook.toDiscoverResult(
        allLocalIds: Set<String>,
        offlineIds: Set<String>
    ): DiscoverBookResult {
        val id = "pg_$id"
        val authorName = authors.firstOrNull()?.name ?: "Public Domain Author"
        val subjectText = (subjects + bookshelves + title).joinToString(" ")
        val inferredSubject = CivilSubject.inferFromText(subjectText)
        val plainTextUrl = formats.entries.firstOrNull { (mime, url) ->
            mime.startsWith("text/plain") && !url.endsWith(".zip")
        }?.value
        val coverUrl = formats["image/jpeg"]

        return DiscoverBookResult(
            id = id,
            title = title,
            author = authorName,
            isbn = "PG-$id",
            subject = inferredSubject,
            publishYear = null,
            publisher = "Project Gutenberg",
            description = subjects.take(3).joinToString(" · ").ifBlank {
                "Free public-domain full-length book via Project Gutenberg."
            },
            coverUrl = coverUrl,
            sourceType = BookSourceType.GUTENBERG,
            format = BookFormat.TEXT,
            externalKey = "/gutenberg/$id",
            fullTextUrl = plainTextUrl,
            isAlreadyInLibrary = id in allLocalIds,
            isOfflineDownloaded = id in offlineIds
        )
    }
}
