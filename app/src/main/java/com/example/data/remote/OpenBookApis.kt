package com.example.data.remote

import com.example.data.model.BookFormat
import com.example.data.model.BookSourceType
import com.example.data.model.CivilSubject
import com.example.data.model.DiscoverBookResult
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

@JsonClass(generateAdapter = true)
data class OpenLibrarySearchResponse(
    @Json(name = "numFound") val numFound: Int = 0,
    @Json(name = "docs") val docs: List<OpenLibraryDoc> = emptyList()
)

@JsonClass(generateAdapter = true)
data class OpenLibraryDoc(
    @Json(name = "key") val key: String? = null,
    @Json(name = "title") val title: String? = null,
    @Json(name = "author_name") val authorName: List<String>? = null,
    @Json(name = "isbn") val isbn: List<String>? = null,
    @Json(name = "first_publish_year") val firstPublishYear: Int? = null,
    @Json(name = "publisher") val publisher: List<String>? = null,
    @Json(name = "subject") val subject: List<String>? = null,
    @Json(name = "cover_i") val coverId: Int? = null,
    @Json(name = "ia") val internetArchiveIds: List<String>? = null,
    @Json(name = "first_sentence") val firstSentence: List<String>? = null,
    @Json(name = "number_of_pages_median") val medianPages: Int? = null
)

data class OpenLibraryWorkSummary(
    val description: String?,
    val subjects: List<String>
)

@JsonClass(generateAdapter = true)
data class GutendexResponse(
    @Json(name = "count") val count: Int = 0,
    @Json(name = "results") val results: List<GutendexBook> = emptyList()
)

@JsonClass(generateAdapter = true)
data class GutendexBook(
    @Json(name = "id") val id: Int,
    @Json(name = "title") val title: String,
    @Json(name = "authors") val authors: List<GutendexAuthor> = emptyList(),
    @Json(name = "subjects") val subjects: List<String> = emptyList(),
    @Json(name = "bookshelves") val bookshelves: List<String> = emptyList(),
    @Json(name = "formats") val formats: Map<String, String> = emptyMap(),
    @Json(name = "download_count") val downloadCount: Int = 0
)

@JsonClass(generateAdapter = true)
data class GutendexAuthor(
    @Json(name = "name") val name: String
)

data class ResolvedPdfResource(
    val downloadUrl: String,
    val fileSizeBytes: Long = 0L,
    val coverUrl: String? = null
)

enum class PdfAvailabilityCheck {
    AVAILABLE,
    UNAVAILABLE,
    NETWORK_ERROR
}

class UnrestrictedPdfUnavailableException(message: String) : IllegalStateException(message)

interface OpenLibraryApi {
    @GET("search.json")
    suspend fun searchByQuery(
        @Query("q") query: String,
        @Query("limit") limit: Int = 14,
        @Query("fields") fields: String = "key,title,author_name,isbn,first_publish_year,publisher,subject,cover_i,ia,first_sentence,number_of_pages_median"
    ): OpenLibrarySearchResponse

    @GET("search.json")
    suspend fun searchByIsbn(
        @Query("isbn") isbn: String,
        @Query("limit") limit: Int = 10,
        @Query("fields") fields: String = "key,title,author_name,isbn,first_publish_year,publisher,subject,cover_i,ia,first_sentence,number_of_pages_median"
    ): OpenLibrarySearchResponse

    @GET("works/{workId}.json")
    suspend fun getWorkDetailRaw(@Path("workId") workId: String): ResponseBody
}

interface GutendexApi {
    @GET("books/")
    suspend fun searchBooks(
        @Query("search") search: String,
        @Query("languages") languages: String = "en"
    ): GutendexResponse
}

interface InternetArchiveApi {
    @GET("advancedsearch.php")
    suspend fun advancedSearchRaw(
        @Query("q") query: String,
        @Query("fl[]") fields: List<String> = listOf(
            "identifier", "title", "creator", "year", "subject",
            "description", "isbn", "publisher", "downloads", "imagecount"
        ),
        @Query("sort[]") sort: List<String> = listOf("downloads desc"),
        @Query("rows") rows: Int = 16,
        @Query("page") page: Int = 1,
        @Query("output") output: String = "json"
    ): ResponseBody

    @GET("metadata/{identifier}")
    suspend fun getItemMetadataRaw(@Path("identifier") identifier: String): ResponseBody
}

interface DSpaceOpenBookApi {
    @GET("rest/search")
    suspend fun searchRaw(
        @Query("query") query: String,
        @Query("expand") expand: String = "metadata,bitstreams",
        @Query("limit") limit: Int = 12,
        @Query("offset") offset: Int = 0
    ): ResponseBody

    @GET("rest/handle/{prefix}/{suffix}")
    suspend fun getHandleRaw(
        @Path("prefix") prefix: String,
        @Path("suffix") suffix: String,
        @Query("expand") expand: String = "metadata,bitstreams"
    ): ResponseBody
}

interface OpenAlexApi {
    @GET("works")
    suspend fun searchOpenAccessBooksRaw(
        @Query("search") search: String,
        @Query("filter") filter: String = "type:book,has_pdf_url:true",
        @Query("sort") sort: String = "cited_by_count:desc",
        @Query("per-page") perPage: Int = 20,
        @Query("page") page: Int = 1
    ): ResponseBody
}

interface ArxivApi {
    @GET("api/query")
    suspend fun searchEngineeringRaw(
        @Query("search_query") searchQuery: String,
        @Query("start") start: Int = 0,
        @Query("max_results") maxResults: Int = 14,
        @Query("sortBy") sortBy: String = "relevance"
    ): ResponseBody
}

object FreeBookNetworkClient {
    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(18, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", "CivLib-Android/2.0 (Open-Access Civil Engineering Library; mailto:civlib@open-engineering.org)")
                .build()
            chain.proceed(request)
        }
        .build()

    private val probeHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    val openLibraryApi: OpenLibraryApi = Retrofit.Builder()
        .baseUrl("https://openlibrary.org/")
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(OpenLibraryApi::class.java)

    val gutendexApi: GutendexApi = Retrofit.Builder()
        .baseUrl("https://gutendex.com/")
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(GutendexApi::class.java)

    val internetArchiveApi: InternetArchiveApi = Retrofit.Builder()
        .baseUrl("https://archive.org/")
        .client(okHttpClient)
        .build()
        .create(InternetArchiveApi::class.java)

    val oapenApi: DSpaceOpenBookApi = Retrofit.Builder()
        .baseUrl("https://library.oapen.org/")
        .client(okHttpClient)
        .build()
        .create(DSpaceOpenBookApi::class.java)

    val doabApi: DSpaceOpenBookApi = Retrofit.Builder()
        .baseUrl("https://directory.doabooks.org/")
        .client(okHttpClient)
        .build()
        .create(DSpaceOpenBookApi::class.java)

    val openAlexApi: OpenAlexApi = Retrofit.Builder()
        .baseUrl("https://api.openalex.org/")
        .client(okHttpClient)
        .build()
        .create(OpenAlexApi::class.java)

    val arxivApi: ArxivApi = Retrofit.Builder()
        .baseUrl("https://export.arxiv.org/")
        .client(okHttpClient)
        .build()
        .create(ArxivApi::class.java)

    fun downloadPlainText(url: String, maxChars: Int = 420_000): String? {
        return runCatching {
            val request = Request.Builder().url(url).build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                if (body.length > maxChars) body.substring(0, maxChars) else body
            }
        }.getOrNull()
    }

    /**
     * Lightweight ranged probe (first 1024 bytes per ISO 32000) to verify that a candidate URL
     * actually serves an unrestricted %PDF- bitstream instead of a borrow or login wall.
     * Falls back to a normal GET (reading only the first 1024 bytes) if a mirror rejects Range headers.
     */
    fun verifyUnrestrictedPdfUrl(url: String): PdfAvailabilityCheck {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-1023")
                .header("Accept", "application/pdf,application/octet-stream,*/*")
                .build()
            probeHttpClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 401 || code == 404 || code == 410 || code == 451) {
                    return PdfAvailabilityCheck.UNAVAILABLE
                }
                if (code == 400 || code == 403 || code == 405 || code == 416) {
                    // Some OA CDNs / publisher mirrors reject Range headers with 400/403/405/416.
                    // Retry once with a plain GET and inspect only the first 1024 bytes.
                    return verifyUnrestrictedPdfUrlPlainGet(url)
                }
                if (!response.isSuccessful) {
                    return PdfAvailabilityCheck.NETWORK_ERROR
                }
                checkPdfStreamHeader(response.body)
            }
        } catch (_: Exception) {
            PdfAvailabilityCheck.NETWORK_ERROR
        }
    }

    private fun verifyUnrestrictedPdfUrlPlainGet(url: String): PdfAvailabilityCheck {
        return try {
            val fallbackReq = Request.Builder()
                .url(url)
                .header("Accept", "application/pdf,application/octet-stream,*/*")
                .build()
            probeHttpClient.newCall(fallbackReq).execute().use { fb ->
                if (fb.code in listOf(401, 403, 404, 410, 451)) {
                    return PdfAvailabilityCheck.UNAVAILABLE
                }
                if (!fb.isSuccessful) return PdfAvailabilityCheck.NETWORK_ERROR
                checkPdfStreamHeader(fb.body)
            }
        } catch (_: Exception) {
            PdfAvailabilityCheck.NETWORK_ERROR
        }
    }

    private fun checkPdfStreamHeader(body: ResponseBody?): PdfAvailabilityCheck {
        val stream = body?.byteStream() ?: return PdfAvailabilityCheck.UNAVAILABLE
        return stream.use { input ->
            val buf = ByteArray(1024)
            var totalRead = 0
            while (totalRead < buf.size) {
                val r = input.read(buf, totalRead, buf.size - totalRead)
                if (r <= 0) break
                totalRead += r
                if (totalRead >= 8) {
                    val partial = String(buf, 0, totalRead, Charsets.ISO_8859_1)
                    if (partial.contains("%PDF-")) {
                        return@use PdfAvailabilityCheck.AVAILABLE
                    }
                }
            }
            if (totalRead < 4) return@use PdfAvailabilityCheck.UNAVAILABLE
            val magic = String(buf, 0, totalRead, Charsets.ISO_8859_1)
            if (magic.contains("%PDF")) {
                PdfAvailabilityCheck.AVAILABLE
            } else {
                PdfAvailabilityCheck.UNAVAILABLE
            }
        }
    }

    /**
     * Streams a real PDF file to disk with live progress updates and %PDF- signature validation.
     */
    fun downloadPdfToFile(
        url: String,
        destinationFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> {
        return runCatching {
            destinationFile.parentFile?.mkdirs()
            val tempFile = File(destinationFile.parentFile, "${destinationFile.name}.part")
            if (tempFile.exists()) tempFile.delete()

            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/pdf,application/octet-stream,*/*")
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (response.code in listOf(401, 403, 404, 410, 451)) {
                    throw UnrestrictedPdfUnavailableException(
                        "This title is restricted or no longer hosted as a free PDF (HTTP ${response.code})."
                    )
                }
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server returned HTTP ${response.code} while downloading PDF.")
                }
                val body = response.body ?: throw IllegalStateException("Empty PDF response body")
                val totalBytes = body.contentLength()
                var downloaded = 0L
                var headerChecked = false
                val headerAccum = ByteArray(1024)
                var headerBytes = 0

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var lastReportAt = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            if (!headerChecked) {
                                val toCopy = minOf(read, headerAccum.size - headerBytes)
                                if (toCopy > 0) {
                                    System.arraycopy(buffer, 0, headerAccum, headerBytes, toCopy)
                                    headerBytes += toCopy
                                }
                                val magic = String(headerAccum, 0, headerBytes, Charsets.ISO_8859_1)
                                if (magic.contains("%PDF")) {
                                    headerChecked = true
                                } else if (headerBytes >= headerAccum.size) {
                                    throw UnrestrictedPdfUnavailableException(
                                        "Host did not return a direct PDF stream."
                                    )
                                }
                            }
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportAt >= 120L) {
                                onProgress(downloaded, totalBytes)
                                lastReportAt = now
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(downloaded, totalBytes.takeIf { it > 0 } ?: downloaded)

                if (downloaded < 1024L || !headerChecked) {
                    tempFile.delete()
                    throw UnrestrictedPdfUnavailableException("PDF file is incomplete or unavailable on host.")
                }

                if (destinationFile.exists()) destinationFile.delete()
                if (!tempFile.renameTo(destinationFile)) {
                    tempFile.copyTo(destinationFile, overwrite = true)
                    tempFile.delete()
                }
                destinationFile
            }
        }
    }
}

fun parseOpenLibraryWorkSummary(rawJson: String): OpenLibraryWorkSummary {
    return runCatching {
        val obj = JSONObject(rawJson)
        val descValue = obj.opt("description")
        val description = when (descValue) {
            is String -> descValue
            is JSONObject -> descValue.optString("value").takeIf { it.isNotBlank() }
            else -> null
        }
        val subjectsArr = obj.optJSONArray("subjects")
        val subjects = buildList {
            if (subjectsArr != null) {
                for (i in 0 until subjectsArr.length()) {
                    val s = subjectsArr.optString(i)
                    if (s.isNotBlank()) add(s)
                }
            }
        }
        OpenLibraryWorkSummary(description = description, subjects = subjects)
    }.getOrDefault(OpenLibraryWorkSummary(null, emptyList()))
}

fun parseInternetArchiveSearchResults(
    rawJson: String,
    existingOfflineIds: Set<String>,
    existingLibraryIds: Set<String>
): List<DiscoverBookResult> {
    return runCatching {
        val root = JSONObject(rawJson)
        val docs = root.optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()
        buildList {
            for (i in 0 until docs.length()) {
                val doc = docs.optJSONObject(i) ?: continue
                val identifier = doc.optString("identifier").trim()
                val title = firstStringField(doc, "title")?.trim().orEmpty()
                if (identifier.isBlank() || title.isBlank()) continue

                val author = firstStringField(doc, "creator")?.trim().orEmpty().ifBlank { "Engineering Author" }
                val year = firstStringField(doc, "year")?.take(4)?.toIntOrNull()
                val isbn = firstStringField(doc, "isbn")?.trim().orEmpty()
                val publisher = firstStringField(doc, "publisher")?.trim().orEmpty()
                    .ifBlank { "Internet Archive Open Texts" }
                val description = firstStringField(doc, "description")?.trim().orEmpty()
                    .replace(Regex("<[^>]*>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .take(420)
                val subjects = joinStringField(doc, "subject")
                val pages = doc.optInt("imagecount", 0).takeIf { it > 0 }
                val id = "ia_${identifier.replace(Regex("[^a-zA-Z0-9_]"), "_")}"
                val subject = CivilSubject.inferFromText("$title $subjects $description")

                add(
                    DiscoverBookResult(
                        id = id,
                        title = title,
                        author = author,
                        isbn = isbn,
                        subject = subject,
                        publishYear = year,
                        publisher = publisher,
                        description = description.ifBlank {
                            "Full-length open-access civil engineering PDF available on Internet Archive."
                        },
                        coverUrl = "https://archive.org/services/img/$identifier",
                        sourceType = BookSourceType.INTERNET_ARCHIVE,
                        format = BookFormat.PDF,
                        archiveIdentifier = identifier,
                        estimatedPages = pages,
                        isAlreadyInLibrary = id in existingLibraryIds,
                        isOfflineDownloaded = id in existingOfflineIds
                    )
                )
            }
        }
    }.getOrDefault(emptyList())
}

fun resolveInternetArchivePdfFromMetadata(identifier: String, rawJson: String): ResolvedPdfResource? {
    return resolveAllInternetArchivePdfCandidates(identifier, rawJson).firstOrNull()
}

fun resolveAllInternetArchivePdfCandidates(identifier: String, rawJson: String): List<ResolvedPdfResource> {
    return runCatching {
        val root = JSONObject(rawJson)
        if (root.optBoolean("is_dark", false)) return emptyList()

        val metadata = root.optJSONObject("metadata")
        if (metadata != null) {
            val restricted = metadata.optString("access-restricted-item").equals("true", ignoreCase = true)
            if (restricted) return emptyList()
            val collections = joinStringField(metadata, "collection").lowercase()
            val isLendingOnly = (collections.contains("inlibrary") || collections.contains("printdisabled")) &&
                !collections.contains("opensource") &&
                !collections.contains("digitallibraryindia")
            if (isLendingOnly && metadata.optString("lending___status").isNotBlank()) {
                return emptyList()
            }
        }

        val files = root.optJSONArray("files") ?: return emptyList()
        data class ScoredPdf(val name: String, val size: Long, val score: Int)
        val candidates = mutableListOf<ScoredPdf>()

        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val name = f.optString("name").trim()
            if (!name.endsWith(".pdf", ignoreCase = true)) continue
            val lowerName = name.lowercase()
            if (lowerName.contains("_encrypted") || lowerName.contains("_lcp") || lowerName.contains("borrow")) {
                continue
            }
            val isPrivate = f.optBoolean("private", false) ||
                f.optString("private").equals("true", ignoreCase = true)
            if (isPrivate) continue
            val format = f.optString("format").lowercase()
            if (format.contains("encrypted") || format.contains("lcp")) continue

            val size = f.optString("size").toLongOrNull() ?: f.optLong("size", 0L)
            if (size in 1L..10_239L) continue

            val score = when {
                format == "text pdf" -> 100
                format == "additional text pdf" -> 85
                format.contains("pdf") && !lowerName.contains("_bw") -> 75
                else -> 45
            }
            candidates.add(ScoredPdf(name = name, size = size, score = score))
        }

        candidates
            .sortedWith(compareByDescending<ScoredPdf> { it.score }.thenByDescending { it.size })
            .take(3)
            .map { chosen ->
                val encodedFile = URLEncoder.encode(chosen.name, "UTF-8").replace("+", "%20").replace("%2F", "/")
                ResolvedPdfResource(
                    downloadUrl = "https://archive.org/download/$identifier/$encodedFile",
                    fileSizeBytes = chosen.size,
                    coverUrl = "https://archive.org/services/img/$identifier"
                )
            }
    }.getOrDefault(emptyList())
}

fun parseDSpaceSearchResults(
    rawJson: String,
    baseUrl: String,
    sourceType: BookSourceType,
    existingOfflineIds: Set<String>,
    existingLibraryIds: Set<String>
): List<DiscoverBookResult> {
    return runCatching {
        val arr = JSONArray(rawJson)
        buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val parsed = parseSingleDSpaceItem(
                    item = item,
                    baseUrl = baseUrl,
                    sourceType = sourceType,
                    existingOfflineIds = existingOfflineIds,
                    existingLibraryIds = existingLibraryIds
                )
                if (parsed != null) add(parsed)
            }
        }
    }.getOrDefault(emptyList())
}

fun resolveDSpacePdfFromHandleJson(baseUrl: String, rawJson: String): ResolvedPdfResource? {
    return resolveAllDSpacePdfCandidates(baseUrl, rawJson).firstOrNull()
}

fun resolveAllDSpacePdfCandidates(baseUrl: String, rawJson: String): List<ResolvedPdfResource> {
    return runCatching {
        val obj = JSONObject(rawJson)
        extractAllPdfCandidates(obj, baseUrl)
    }.getOrDefault(emptyList())
}

private fun parseSingleDSpaceItem(
    item: JSONObject,
    baseUrl: String,
    sourceType: BookSourceType,
    existingOfflineIds: Set<String>,
    existingLibraryIds: Set<String>
): DiscoverBookResult? {
    val handle = item.optString("handle").trim()
    val uuid = item.optString("uuid").ifBlank { item.optString("id") }.trim()
    val metadataArr = item.optJSONArray("metadata")

    val metaMap = mutableMapOf<String, MutableList<String>>()
    if (metadataArr != null) {
        for (i in 0 until metadataArr.length()) {
            val entry = metadataArr.optJSONObject(i) ?: continue
            val key = entry.optString("key")
            val value = entry.optString("value").trim()
            if (key.isNotBlank() && value.isNotBlank()) {
                metaMap.getOrPut(key) { mutableListOf() }.add(value)
            }
        }
    }

    val title = metaMap["dc.title"]?.firstOrNull()
        ?: item.optString("name").takeIf { it.isNotBlank() }
        ?: return null
    val author = metaMap["dc.contributor.author"]?.take(2)?.joinToString(", ")
        ?: metaMap["dc.contributor.editor"]?.take(2)?.joinToString(", ")
        ?: "Open Access Author"
    val isbn = metaMap["dc.identifier.isbn"]?.firstOrNull().orEmpty()
    val publisher = metaMap["dc.publisher"]?.firstOrNull()
        ?: metaMap["oapen.imprint"]?.firstOrNull()
        ?: sourceType.displayLabel
    val year = metaMap["dc.date.issued"]?.firstOrNull()?.take(4)?.toIntOrNull()
    val abstractText = metaMap["dc.description.abstract"]?.firstOrNull()
        ?: metaMap["dc.description"]?.firstOrNull()
        ?: "Peer-reviewed open-access textbook available as a full downloadable PDF."
    val subjectsText = (metaMap["dc.subject"].orEmpty() + title).joinToString(" ")
    val pages = metaMap["dc.format.extent"]?.firstOrNull()
        ?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() }

    // Strictly require a real hosted PDF bitstream; reject metadata-only / external-link-only DOAB & OAPEN items
    val pdfResource = extractBestPdfBitstream(item, baseUrl) ?: return null

    val prefix = if (sourceType == BookSourceType.OAPEN) "oapen" else "doab"
    val rawKey = handle.ifBlank { uuid }.replace(Regex("[^a-zA-Z0-9_]"), "_")
    val id = "${prefix}_$rawKey"
    val subject = CivilSubject.inferFromText("$title $subjectsText $abstractText")

    return DiscoverBookResult(
        id = id,
        title = title,
        author = author,
        isbn = isbn,
        subject = subject,
        publishYear = year,
        publisher = publisher,
        description = abstractText.take(450),
        coverUrl = pdfResource.coverUrl,
        sourceType = sourceType,
        format = BookFormat.PDF,
        externalKey = handle.ifBlank { null },
        pdfDownloadUrl = pdfResource.downloadUrl,
        estimatedPages = pages,
        fileSizeBytes = pdfResource.fileSizeBytes,
        isAlreadyInLibrary = id in existingLibraryIds,
        isOfflineDownloaded = id in existingOfflineIds
    )
}

private fun extractBestPdfBitstream(item: JSONObject, baseUrl: String): ResolvedPdfResource? {
    return extractAllPdfCandidates(item, baseUrl).firstOrNull()
}

private fun extractAllPdfCandidates(item: JSONObject, baseUrl: String): List<ResolvedPdfResource> {
    val cleanBase = baseUrl.trimEnd('/')
    val handle = item.optString("handle").trim()
    val bitstreams = item.optJSONArray("bitstreams")
    var coverUrl: String? = null

    val excludedBundles = setOf("THUMBNAIL", "LICENSE", "CC_LICENSE", "TEXT", "BRANDED_PREVIEW")
    data class ScoredCandidate(val url: String, val size: Long, val score: Int)
    val scored = mutableListOf<ScoredCandidate>()

    if (bitstreams != null) {
        for (i in 0 until bitstreams.length()) {
            val bs = bitstreams.optJSONObject(i) ?: continue
            val mime = bs.optString("mimeType").lowercase()
            val format = bs.optString("format").lowercase()
            val rawName = bs.optString("name").trim()
            val name = rawName.lowercase()
            val bundle = bs.optString("bundleName").uppercase()
            val retrieveLink = bs.optString("retrieveLink").trim()
            val bitstreamId = bs.optString("uuid").ifBlank { bs.optString("id") }.trim()
            val sequenceId = bs.optInt("sequenceId", -1)
            val sizeBytes = bs.optLong("sizeBytes", 0L)

            val normalizedRetrieve = when {
                retrieveLink.startsWith("http", ignoreCase = true) -> retrieveLink
                retrieveLink.startsWith("/bitstreams/") -> "$cleanBase/rest$retrieveLink"
                retrieveLink.startsWith("/") -> "$cleanBase$retrieveLink"
                retrieveLink.startsWith("bitstreams/") -> "$cleanBase/rest/$retrieveLink"
                retrieveLink.isNotBlank() -> "$cleanBase/$retrieveLink"
                bitstreamId.isNotBlank() -> "$cleanBase/rest/bitstreams/$bitstreamId/retrieve"
                else -> ""
            }
            if (normalizedRetrieve.isBlank()) continue

            if (bundle == "THUMBNAIL" || mime.startsWith("image/") || name.endsWith(".jpg") || name.endsWith(".png")) {
                if (coverUrl == null) coverUrl = normalizedRetrieve
                continue
            }

            if (bundle in excludedBundles) continue

            val isPdf = mime.contains("pdf") || format.contains("pdf") || name.endsWith(".pdf")
            if (!isPdf) continue
            // Skip tiny cover sheets or license notices (<10 KB) when size is known
            if (sizeBytes in 1L..10_239L) continue

            val baseScore = if (bundle == "ORIGINAL" || bundle.isBlank()) 100 else 50
            // Prefer public handle bitstream URL first when available (often avoids REST proxy 403s)
            if (handle.isNotBlank() && rawName.isNotBlank()) {
                val encodedName = URLEncoder.encode(rawName, "UTF-8").replace("+", "%20")
                val seqPart = if (sequenceId > 0) "?sequence=$sequenceId&isAllowed=y" else "?isAllowed=y"
                val publicHandleUrl = "$cleanBase/bitstream/handle/$handle/$encodedName$seqPart"
                scored.add(ScoredCandidate(publicHandleUrl, sizeBytes, baseScore + 10))
            }
            scored.add(ScoredCandidate(normalizedRetrieve, sizeBytes, baseScore))
        }
    }

    // Also inspect metadata for direct OA publisher PDF links (e.g., Springer Open / IntechOpen / IWA)
    val metadataArr = item.optJSONArray("metadata")
    if (metadataArr != null) {
        for (i in 0 until metadataArr.length()) {
            val entry = metadataArr.optJSONObject(i) ?: continue
            val key = entry.optString("key").lowercase()
            val value = entry.optString("value").trim()
            if (value.isBlank()) continue

            if (value.startsWith("http", ignoreCase = true) && value.lowercase().contains(".pdf")) {
                scored.add(ScoredCandidate(value, 0L, 40))
            } else if (key.contains("doi") || value.contains("10.1007/")) {
                val doiMatch = Regex("10\\.1007/[^\\s,;]+").find(value)?.value?.trimEnd('.')
                if (!doiMatch.isNullOrBlank()) {
                    scored.add(ScoredCandidate("https://link.springer.com/content/pdf/$doiMatch.pdf", 0L, 35))
                }
            }
        }
    }

    return scored
        .sortedWith(compareByDescending<ScoredCandidate> { it.score }.thenByDescending { it.size })
        .distinctBy { it.url }
        .take(5)
        .map { ResolvedPdfResource(it.url, it.size, coverUrl) }
}

private fun firstStringField(obj: JSONObject, key: String): String? {
    val value = obj.opt(key) ?: return null
    return when (value) {
        is String -> value
        is Number -> value.toString()
        is JSONArray -> (0 until value.length()).firstNotNullOfOrNull { idx ->
            value.optString(idx).takeIf { it.isNotBlank() }
        }
        else -> null
    }
}

private fun joinStringField(obj: JSONObject, key: String): String {
    val value = obj.opt(key) ?: return ""
    return when (value) {
        is String -> value
        is JSONArray -> buildList {
            for (i in 0 until value.length()) {
                val s = value.optString(i)
                if (s.isNotBlank()) add(s)
            }
        }.joinToString(" ")
        else -> ""
    }
}

private val BOT_WALLED_PDF_HOSTS = listOf(
    "library.oapen.org",
    "directory.doabooks.org",
    "link.springer.com",
    "direct.mit.edu",
    "rand.org"
)

fun isBotWalledPdfHost(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val lower = url.lowercase()
    return BOT_WALLED_PDF_HOSTS.any { lower.contains(it) }
}

/**
 * Parses OpenAlex open-access scholarly books (/works?filter=type:book,has_pdf_url:true)
 * extracting only entries that expose a direct open-access PDF URL from non-bot-walled hosts.
 */
fun parseOpenAlexBookResults(
    rawJson: String,
    existingOfflineIds: Set<String>,
    existingLibraryIds: Set<String>
): List<DiscoverBookResult> {
    return runCatching {
        val root = JSONObject(rawJson)
        val results = root.optJSONArray("results") ?: return emptyList()
        buildList {
            for (i in 0 until results.length()) {
                val work = results.optJSONObject(i) ?: continue
                val title = work.optString("display_name")
                    .ifBlank { work.optString("title") }
                    .replace(Regex("<[^>]*>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (title.isBlank()) continue

                // Locate direct PDF URL from best_oa_location or locations[], skipping bot-walled hosts
                var pdfUrl = work.optJSONObject("best_oa_location")
                    ?.optString("pdf_url")
                    ?.takeIf { it.startsWith("http", ignoreCase = true) && !isBotWalledPdfHost(it) }

                if (pdfUrl == null) {
                    val locations = work.optJSONArray("locations")
                    if (locations != null) {
                        for (j in 0 until locations.length()) {
                            val loc = locations.optJSONObject(j) ?: continue
                            val candidate = loc.optString("pdf_url")
                            if (candidate.startsWith("http", ignoreCase = true) && !isBotWalledPdfHost(candidate)) {
                                pdfUrl = candidate
                                break
                            }
                        }
                    }
                }
                if (pdfUrl.isNullOrBlank()) continue

                val workIdRaw = work.optString("id")
                    .substringAfterLast('/')
                    .replace(Regex("[^a-zA-Z0-9_]"), "_")
                    .ifBlank { title.hashCode().toString().replace("-", "n") }
                val id = "oa_$workIdRaw"

                val authorships = work.optJSONArray("authorships")
                val authors = buildList {
                    if (authorships != null) {
                        for (a in 0 until minOf(authorships.length(), 3)) {
                            val name = authorships.optJSONObject(a)
                                ?.optJSONObject("author")
                                ?.optString("display_name")
                                ?.trim()
                            if (!name.isNullOrBlank()) add(name)
                        }
                    }
                }.joinToString(", ").ifBlank { "Open-Access Engineering Author" }

                val year = work.optInt("publication_year", 0).takeIf { it in 1850..2030 }
                val publisher = work.optJSONObject("primary_location")
                    ?.optJSONObject("source")
                    ?.optString("display_name")
                    ?.takeIf { it.isNotBlank() }
                    ?: work.optJSONObject("primary_location")
                        ?.optJSONObject("source")
                        ?.optString("host_organization_name")
                        ?.takeIf { it.isNotBlank() }
                    ?: "OpenAlex Open Books"

                val doi = work.optString("doi")
                    .removePrefix("https://doi.org/")
                    .trim()
                val abstractText = reconstructOpenAlexAbstract(work.optJSONObject("abstract_inverted_index"))
                    .ifBlank { "Peer-reviewed open-access engineering book indexed by OpenAlex with direct PDF download." }

                val conceptsArr = work.optJSONArray("concepts")
                val conceptNames = buildList {
                    if (conceptsArr != null) {
                        for (c in 0 until minOf(conceptsArr.length(), 6)) {
                            val cname = conceptsArr.optJSONObject(c)?.optString("display_name")
                            if (!cname.isNullOrBlank()) add(cname)
                        }
                    }
                }.joinToString(" ")

                val subject = CivilSubject.inferFromText("$title $conceptNames $abstractText")

                add(
                    DiscoverBookResult(
                        id = id,
                        title = title,
                        author = authors,
                        isbn = doi.take(32),
                        subject = subject,
                        publishYear = year,
                        publisher = publisher,
                        description = abstractText.take(450),
                        coverUrl = null,
                        sourceType = BookSourceType.OPENALEX,
                        format = BookFormat.PDF,
                        externalKey = work.optString("id").takeIf { it.isNotBlank() },
                        pdfDownloadUrl = pdfUrl,
                        isAlreadyInLibrary = id in existingLibraryIds,
                        isOfflineDownloaded = id in existingOfflineIds
                    )
                )
            }
        }
    }.getOrDefault(emptyList())
}

private fun reconstructOpenAlexAbstract(inverted: JSONObject?): String {
    if (inverted == null || inverted.length() == 0) return ""
    return runCatching {
        val pairs = mutableListOf<Pair<Int, String>>()
        val keys = inverted.keys()
        while (keys.hasNext()) {
            val word = keys.next()
            val positions = inverted.optJSONArray(word) ?: continue
            for (i in 0 until positions.length()) {
                val pos = positions.optInt(i, -1)
                if (pos in 0..120) pairs.add(pos to word)
            }
        }
        pairs.sortBy { it.first }
        pairs.joinToString(" ") { it.second }.trim()
    }.getOrDefault("")
}

/**
 * Parses arXiv Atom XML feeds into direct, guaranteed-unrestricted engineering PDFs.
 */
fun parseArxivEngineeringResults(
    rawXml: String,
    existingOfflineIds: Set<String>,
    existingLibraryIds: Set<String>
): List<DiscoverBookResult> {
    return runCatching {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(rawXml))

        val results = mutableListOf<DiscoverBookResult>()
        var inEntry = false
        var currentTag = ""
        var inAuthor = false

        var entryId = ""
        var title = ""
        var summary = ""
        var published = ""
        val authors = mutableListOf<String>()
        val categories = mutableListOf<String>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name.orEmpty()
                    when (currentTag) {
                        "entry" -> {
                            inEntry = true
                            entryId = ""
                            title = ""
                            summary = ""
                            published = ""
                            authors.clear()
                            categories.clear()
                        }
                        "author" -> if (inEntry) inAuthor = true
                        "category" -> if (inEntry) {
                            parser.getAttributeValue(null, "term")?.let { categories.add(it) }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text.orEmpty()
                    if (inEntry && text.isNotBlank()) {
                        when {
                            inAuthor && currentTag == "name" -> authors.add(text.trim())
                            currentTag == "id" -> entryId += text.trim()
                            currentTag == "title" -> title += text
                            currentTag == "summary" -> summary += text
                            currentTag == "published" -> published += text.trim()
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.orEmpty()
                    if (tag == "author") inAuthor = false
                    if (tag == "entry" && inEntry) {
                        inEntry = false
                        val cleanTitle = title.replace(Regex("\\s+"), " ").trim()
                        val cleanSummary = summary.replace(Regex("\\s+"), " ").trim()
                        val arxivCode = entryId.substringAfter("/abs/").trim()
                        if (cleanTitle.isNotBlank() && arxivCode.isNotBlank()) {
                            val safeKey = arxivCode.replace(Regex("[^a-zA-Z0-9_]"), "_")
                            val id = "arxiv_$safeKey"
                            val pdfUrl = "https://arxiv.org/pdf/$arxivCode.pdf"
                            val year = published.take(4).toIntOrNull()
                            val authorText = authors.take(3).joinToString(", ").ifBlank { "arXiv Engineering Author" }
                            val subject = CivilSubject.inferFromText("$cleanTitle ${categories.joinToString(" ")} $cleanSummary")
                            results.add(
                                DiscoverBookResult(
                                    id = id,
                                    title = cleanTitle,
                                    author = authorText,
                                    isbn = "arXiv:$arxivCode",
                                    subject = subject,
                                    publishYear = year,
                                    publisher = "arXiv Open Engineering Archive",
                                    description = cleanSummary.take(450).ifBlank {
                                        "Open-access engineering textbook, course notes, or technical monograph on arXiv."
                                    },
                                    coverUrl = null,
                                    sourceType = BookSourceType.ARXIV,
                                    format = BookFormat.PDF,
                                    externalKey = arxivCode,
                                    pdfDownloadUrl = pdfUrl,
                                    isAlreadyInLibrary = id in existingLibraryIds,
                                    isOfflineDownloaded = id in existingOfflineIds
                                )
                            )
                        }
                    }
                    currentTag = ""
                }
            }
            eventType = parser.next()
        }
        results
    }.getOrDefault(emptyList())
}
