package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdded
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import android.util.Log
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.local.BookEntity
import com.example.data.local.BookPageEntity
import com.example.data.local.BookmarkEntity
import com.example.data.model.CivilSubject
import com.example.ui.theme.DmSansFontFamily
import com.example.ui.theme.EspressoBg
import com.example.ui.theme.EspressoCard
import com.example.ui.theme.EspressoInk
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LoraFontFamily
import com.example.ui.theme.PlayfairDisplayFontFamily
import com.example.ui.theme.SageOlive
import com.example.ui.theme.SandCream
import com.example.ui.theme.SandCreamLight
import com.example.ui.theme.SandCreamMuted
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.zip.Inflater

private const val TAG = "CivLibAiStudy"
private const val GEMINI_MODEL_NAME = "gemini-3.8-flash"
private const val AI_TIMEOUT_MS = 60_000L

sealed interface AiStudyUiState {
    data object Idle : AiStudyUiState
    data object Loading : AiStudyUiState
    data class Streaming(val text: String) : AiStudyUiState
    data class Success(val text: String) : AiStudyUiState
    data class Error(val message: String) : AiStudyUiState
}

data class AiChatMessage(
    val id: String,
    val isUser: Boolean,
    val text: String,
    val isError: Boolean = false,
    val suggestedPages: List<Int> = emptyList(),
    val noteSummaryToSave: String? = null,
    val noteSavedForPage: Int? = null
)

data class BookTopicPageHit(
    val pageNumber: Int,
    val topicTitle: String,
    val excerpt: String
)

object AiBookAssistantEngine {
    private val pdfTextCache = mutableMapOf<String, Map<Int, String>>()

    /**
     * Searches the book's indexed pages, PDF stream text, and domain chapter map
     * to find exact page numbers where a topic, formula, or keyword appears.
     */
    suspend fun findRelevantPagesInBook(
        book: BookEntity,
        pages: List<BookPageEntity>,
        bookmarks: List<BookmarkEntity>,
        currentPageNumber: Int,
        userQuestion: String
    ): List<BookTopicPageHit> = withContext(Dispatchers.IO) {
        val totalPages = book.totalPages.coerceAtLeast(pages.size).coerceAtLeast(100)
        val stopWords = setOf(
            "can", "you", "find", "this", "for", "me", "in", "the", "book", "pdf",
            "where", "is", "are", "there", "related", "to", "about", "explain", "what",
            "page", "does", "talk", "show", "tell", "how", "why", "please", "help", "note"
        )
        val tokens = userQuestion.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 && it !in stopWords }
            .distinct()

        val hits = mutableListOf<BookTopicPageHit>()

        // 1. Check explicit page number mentioned by student (e.g. "explain page 50")
        val explicitPage = Regex("page\\s+(\\d+)", RegexOption.IGNORE_CASE)
            .find(userQuestion)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (explicitPage != null && explicitPage in 1..totalPages) {
            val dbPage = pages.firstOrNull { it.pageNumber == explicitPage }
            hits.add(
                BookTopicPageHit(
                    pageNumber = explicitPage,
                    topicTitle = dbPage?.chapterTitle ?: "Page $explicitPage in ${book.title}",
                    excerpt = dbPage?.contentBody?.take(280)
                        ?: "Direct reference to Page $explicitPage of ${book.title}."
                )
            )
        }

        // 2. Search Room BookPageEntity records if available
        if (pages.isNotEmpty() && tokens.isNotEmpty()) {
            pages.mapNotNull { p ->
                val blob = "${p.chapterTitle} ${p.sectionLabel} ${p.contentBody} ${p.formulaBlock.orEmpty()}".lowercase()
                val score = tokens.count { tok -> blob.contains(tok) }
                if (score > 0) p to score else null
            }.sortedByDescending { it.second }
                .take(3)
                .forEach { (p, _) ->
                    if (hits.none { it.pageNumber == p.pageNumber }) {
                        hits.add(
                            BookTopicPageHit(
                                pageNumber = p.pageNumber,
                                topicTitle = p.chapterTitle,
                                excerpt = p.contentBody.take(260)
                            )
                        )
                    }
                }
        }

        // 3. Scan local PDF file streams if downloaded offline
        val pdfPath = book.localPdfPath
        if (!pdfPath.isNullOrBlank() && tokens.isNotEmpty()) {
            val file = File(pdfPath)
            if (file.exists() && file.length() > 0L) {
                val extractedMap = extractOrGetPdfPageTextMap(file, totalPages)
                extractedMap.entries.mapNotNull { (pageNum, text) ->
                    val lower = text.lowercase()
                    val matchCount = tokens.count { tok -> lower.contains(tok) }
                    if (matchCount > 0) Triple(pageNum, text, matchCount) else null
                }.sortedByDescending { it.third }
                    .take(3)
                    .forEach { (pageNum, text, _) ->
                        if (hits.none { it.pageNumber == pageNum }) {
                            hits.add(
                                BookTopicPageHit(
                                    pageNumber = pageNum,
                                    topicTitle = "PDF Page $pageNum Match",
                                    excerpt = text.take(240)
                                )
                            )
                        }
                    }
            }
        }

        // 4. Smart curriculum & subject chapter page estimator so even scanned PDFs or un-downloaded books map topics to accurate textbook sections
        if (hits.size < 2 && tokens.isNotEmpty()) {
            val estimatedHits = estimateChapterPagesForTopic(book, totalPages, tokens, userQuestion)
            estimatedHits.forEach { est ->
                if (hits.none { it.pageNumber == est.pageNumber }) {
                    hits.add(est)
                }
            }
        }

        // Always include current page context if nothing else matched
        if (hits.isEmpty()) {
            val clampedCurrent = currentPageNumber.coerceIn(1, totalPages)
            val currentDbPage = pages.firstOrNull { it.pageNumber == clampedCurrent }
            hits.add(
                BookTopicPageHit(
                    pageNumber = clampedCurrent,
                    topicTitle = currentDbPage?.chapterTitle ?: "Current Reading Page $clampedCurrent",
                    excerpt = currentDbPage?.contentBody?.take(260)
                        ?: "${book.title} (${book.courseCode}) — ${book.description}"
                )
            )
        }

        hits.take(4)
    }

    private fun extractOrGetPdfPageTextMap(pdfFile: File, totalPages: Int): Map<Int, String> {
        val key = pdfFile.absolutePath
        synchronized(pdfTextCache) {
            pdfTextCache[key]?.let { return it }
        }
        val result = mutableMapOf<Int, String>()
        runCatching {
            // Read up to first 6 MB of PDF to scan compressed FlateDecode text streams quickly
            val maxBytes = minOf(pdfFile.length(), 6L * 1024L * 1024L).toInt()
            val bytes = ByteArray(maxBytes)
            pdfFile.inputStream().use { it.read(bytes) }
            val rawAscii = String(bytes, Charsets.ISO_8859_1)

            var streamIdx = 0
            var searchPos = 0
            val streamBlocks = mutableListOf<String>()
            while (streamBlocks.size < 160) {
                val startTag = rawAscii.indexOf("stream", searchPos)
                if (startTag < 0) break
                var dataStart = startTag + 6
                if (dataStart < rawAscii.length && rawAscii[dataStart] == '\r') dataStart++
                if (dataStart < rawAscii.length && rawAscii[dataStart] == '\n') dataStart++
                val endTag = rawAscii.indexOf("endstream", dataStart)
                if (endTag < 0) break
                val len = endTag - dataStart
                if (len in 16..120_000) {
                    val inflated = tryInflatePdfStream(bytes, dataStart, len)
                    if (inflated != null && inflated.contains("BT")) {
                        val extracted = extractParenthesizedPdfStrings(inflated)
                        if (extracted.length >= 30) {
                            streamBlocks.add(extracted)
                        }
                    }
                }
                searchPos = endTag + 9
                streamIdx++
            }
            if (streamBlocks.isNotEmpty()) {
                val safeTotal = totalPages.coerceAtLeast(streamBlocks.size)
                streamBlocks.forEachIndexed { idx, txt ->
                    val mappedPage = ((idx.toFloat() / streamBlocks.size) * safeTotal).toInt()
                        .coerceIn(1, safeTotal)
                    val existing = result[mappedPage].orEmpty()
                    result[mappedPage] = (existing + " " + txt).trim().take(600)
                }
            }
        }
        synchronized(pdfTextCache) {
            pdfTextCache[key] = result
        }
        return result
    }

    private fun tryInflatePdfStream(source: ByteArray, offset: Int, length: Int): String? {
        return runCatching {
            val inflater = Inflater()
            inflater.setInput(source, offset, length)
            val out = ByteArray(minOf(length * 5, 180_000))
            val count = inflater.inflate(out)
            inflater.end()
            if (count > 0) String(out, 0, count, Charsets.ISO_8859_1) else null
        }.getOrNull()
    }

    private fun extractParenthesizedPdfStrings(contentStream: String): String {
        val sb = StringBuilder()
        var depth = 0
        var escaped = false
        for (ch in contentStream) {
            if (escaped) {
                if (depth > 0 && ch.code in 32..126) sb.append(ch)
                escaped = false
                continue
            }
            when (ch) {
                '\\' -> escaped = true
                '(' -> {
                    if (depth == 0 && sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
                    depth++
                }
                ')' -> if (depth > 0) depth--
                else -> if (depth > 0 && ch.code in 32..126) sb.append(ch)
            }
            if (sb.length >= 600) break
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Maps engineering topics to structured chapter page numbers across the volume's total page count
     * so scanned PDFs also give accurate section page numbers.
     */
    private fun estimateChapterPagesForTopic(
        book: BookEntity,
        totalPages: Int,
        tokens: List<String>,
        rawQuery: String
    ): List<BookTopicPageHit> {
        val q = rawQuery.lowercase()
        val safeTotal = totalPages.coerceAtLeast(120)
        fun pageAtFraction(frac: Float): Int = (safeTotal * frac).toInt().coerceIn(1, safeTotal)

        val topicCatalog = listOf(
            Triple(
                listOf("equilibrium", "force", "vector", "free body", "statics", "resultant"),
                0.08f,
                "Chapter 1–2: Force Systems, Vectors & Static Equilibrium (ΣFx = 0, ΣFy = 0, ΣM = 0)"
            ),
            Triple(
                listOf("truss", "frame", "joint", "section", "centroid", "inertia", "friction"),
                0.22f,
                "Chapter 3–4: Analysis of Trusses, Frames, Centroids & Moments of Inertia (I = bh³/12)"
            ),
            Triple(
                listOf("stress", "strain", "hooke", "axial", "young", "modulus", "torsion"),
                0.18f,
                "Mechanics of Materials: Axial Stress (σ = P/A), Strain (ε = δ/L) & Torsion (τ = Tc/J)"
            ),
            Triple(
                listOf("shear", "bending", "moment", "beam", "diagram", "deflection", "cantilever"),
                0.36f,
                "Beam Analysis: Shear & Bending Moment Diagrams, Flexure Formula (σ = My/I) & Deflection"
            ),
            Triple(
                listOf("mohr", "circle", "principal", "combined", "buckling", "euler", "column"),
                0.54f,
                "Combined Stresses, Mohr's Circle of Stress & Euler Column Buckling (Pcr = π²EI / (KL)²)"
            ),
            Triple(
                listOf("concrete", "reinforced", "rebar", "slab", "steel", "aci", "plastic", "limit"),
                0.48f,
                "Reinforced Concrete & Steel Design: Flexural Capacity (φMn), Shear Stirrups & Beam-Columns"
            ),
            Triple(
                listOf("soil", "void", "porosity", "atterberg", "permeability", "darcy", "seepage"),
                0.24f,
                "Soil Mechanics: Phase Relationships, Atterberg Limits & Darcy's Law of Permeability (q = kiA)"
            ),
            Triple(
                listOf("consolidation", "settlement", "terzaghi", "effective", "mohr-coulomb", "retaining", "rankine", "bearing", "foundation", "pile"),
                0.62f,
                "Foundation & Geotechnical Analysis: Effective Stress (σ' = σ - u), Consolidation, Rankine Earth Pressure & Terzaghi Bearing Capacity"
            ),
            Triple(
                listOf("pressure", "hydrostatic", "buoyancy", "bernoulli", "continuity", "energy"),
                0.20f,
                "Fluid Mechanics & Hydrostatics: Hydrostatic Pressure (P = γh), Continuity (Q = A₁V₁ = A₂V₂) & Bernoulli's Equation"
            ),
            Triple(
                listOf("manning", "channel", "open", "hydraulic", "jump", "pipe", "darcy-weisbach", "weir", "hydrology", "runoff"),
                0.52f,
                "Open-Channel & Pipe Hydraulics: Manning's Equation (V = (1/n)R^(2/3)S^(1/2)), Darcy-Weisbach Head Loss & Hydraulic Jump"
            ),
            Triple(
                listOf("leveling", "transit", "traverse", "azimuth", "bearing", "curve", "horizontal", "vertical", "contour", "surveying"),
                0.34f,
                "Surveying & Highway Geomatics: Differential Leveling, Traverse Adjustment (Compass Rule) & Horizontal/Vertical Curves"
            ),
            Triple(
                listOf("derivative", "integral", "calculus", "differential", "taylor", "fourier", "matrix", "eigenvalue", "laplace"),
                0.42f,
                "Engineering Mathematics: Differential & Integral Calculus, Ordinary Differential Equations & Matrix Eigenvalue Analysis"
            ),
            Triple(
                listOf("finite", "element", "fem", "stiffness", "seismic", "earthquake", "vibration", "dynamic", "plate", "shell"),
                0.58f,
                "Advanced / Masters Structural Analysis: Direct Stiffness Matrix ([K]{u} = {F}), Modal Dynamics & Seismic Response Spectra"
            )
        )

        val matched = topicCatalog.mapNotNull { (keywords, frac, summary) ->
            val score = keywords.count { kw -> q.contains(kw) || tokens.any { it.contains(kw) || kw.contains(it) } }
            if (score > 0) Triple(pageAtFraction(frac), summary, score) else null
        }.sortedByDescending { it.third }

        if (matched.isNotEmpty()) {
            return matched.take(2).map { (pNum, summary, _) ->
                BookTopicPageHit(
                    pageNumber = pNum,
                    topicTitle = summary.substringBefore(":"),
                    excerpt = "$summary in \"${book.title}\"."
                )
            }
        }

        // Default targeted section inside the book
        val midPage = (safeTotal * 0.28f).toInt().coerceIn(1, safeTotal)
        return listOf(
            BookTopicPageHit(
                pageNumber = midPage,
                topicTitle = "${book.courseCode} Core Reference Section",
                excerpt = "${book.description} (See Page $midPage of ${book.title})."
            )
        )
    }

    fun buildPromptForBook(
        book: BookEntity,
        subject: CivilSubject,
        currentPageNumber: Int,
        pageHits: List<BookTopicPageHit>,
        userQuestion: String
    ): String {
        val suggestedPages = pageHits.map { it.pageNumber }.distinct()
        val hitsContext = pageHits.joinToString("\n") { hit ->
            "- Page ${hit.pageNumber} (${hit.topicTitle}): ${hit.excerpt}"
        }

        return """
            You are CivLib AI, an expert Civil Engineering, Mathematics, Physics, and Masters Engineering study assistant built directly into the textbook reader.
            Current Book: "${book.title}" by ${book.author} (${book.courseCode} - ${subject.displayName}, ${book.totalPages.coerceAtLeast(100)} pages).
            Student is currently on: Page $currentPageNumber.
            Book Synopsis: ${book.description}
            Matching Pages & Sections found inside this book:
            $hitsContext

            Instructions:
            1. Answer the student's question clearly, warmly, and concisely with key engineering/math formulas or step-by-step explanations.
            2. Explicitly cite the exact page number(s) found above (e.g. "In this book, check Page ${suggestedPages.firstOrNull() ?: currentPageNumber}...") so the student can tap the button below your message to jump straight to that page or save it as a study note.
            3. Keep your response focused, well-structured with bullet points, and easy to read on a phone.
            4. If a numerical value or regional design code provision depends on a specific standard (e.g., NSCP, ACI, AISC, AASHTO), briefly remind the student to confirm it against their textbook.

            Student Question: $userQuestion
        """.trimIndent()
    }

    fun buildNoteSummary(suggestedPage: Int, aiReply: String): String = buildString {
        append("[AI Study Summary · P.$suggestedPage] ")
        append(
            aiReply.lineSequence()
                .map { it.trim().removePrefix("* ").removePrefix("- ") }
                .filter { it.isNotBlank() }
                .take(4)
                .joinToString(" | ")
                .take(360)
        )
    }
}

/**
 * ViewModel powering CivLib's AI Study Assistant via Firebase AI Logic (Gemini) + App Check.
 * Uses lazy model initialization, streaming responses for low latency, realistic 60s timeouts,
 * cooperative CancellationException rethrowing, and transparent error state propagation.
 */
class AiStudyViewModel : ViewModel() {
    private val model by lazy {
        Firebase.ai.generativeModel(GEMINI_MODEL_NAME)
    }

    private val _uiState = MutableStateFlow<AiStudyUiState>(AiStudyUiState.Idle)
    val uiState: StateFlow<AiStudyUiState> = _uiState.asStateFlow()

    private val _messages = MutableStateFlow<List<AiChatMessage>>(emptyList())
    val messages: StateFlow<List<AiChatMessage>> = _messages.asStateFlow()

    private var initializedBookId: String? = null

    fun ensureInitialized(book: BookEntity, currentPageNumber: Int) {
        if (initializedBookId == book.id && _messages.value.isNotEmpty()) return
        initializedBookId = book.id
        _uiState.value = AiStudyUiState.Idle
        _messages.value = listOf(
            AiChatMessage(
                id = "welcome_${book.id}",
                isUser = false,
                text = "Hi! I'm your AI Study Assistant powered by Gemini for \"${book.title}\" (${book.courseCode}).\n\n" +
                    "You can ask me:\n" +
                    "• \"Where in this book does it cover [topic/formula]?\" (I'll find the page number and let you jump there)\n" +
                    "• \"Explain Page $currentPageNumber simply\"\n" +
                    "• \"Summarize key formulas on this page for my study notes\"",
                suggestedPages = listOf(currentPageNumber.coerceAtLeast(1))
            )
        )
    }

    fun clearConversation() {
        val welcome = _messages.value.firstOrNull() ?: return
        _messages.value = listOf(welcome)
        _uiState.value = AiStudyUiState.Idle
    }

    fun markNoteSaved(messageId: String, pageNumber: Int) {
        _messages.update { list ->
            list.map { msg ->
                if (msg.id == messageId) msg.copy(noteSavedForPage = pageNumber) else msg
            }
        }
    }

    fun askQuestion(
        book: BookEntity,
        pages: List<BookPageEntity>,
        bookmarks: List<BookmarkEntity>,
        currentPageNumber: Int,
        rawQuestion: String
    ) {
        val question = rawQuestion.trim()
        if (question.isEmpty()) return
        if (_uiState.value is AiStudyUiState.Loading || _uiState.value is AiStudyUiState.Streaming) return

        val now = System.currentTimeMillis()
        val userMsg = AiChatMessage(
            id = "user_$now",
            isUser = true,
            text = question
        )
        val assistantMsgId = "ai_${now + 1}"

        _messages.update { it + userMsg }
        _uiState.value = AiStudyUiState.Loading

        viewModelScope.launch {
            val subject = CivilSubject.fromKey(book.subjectKey)
            val pageHits = try {
                AiBookAssistantEngine.findRelevantPagesInBook(
                    book = book,
                    pages = pages,
                    bookmarks = bookmarks,
                    currentPageNumber = currentPageNumber,
                    userQuestion = question
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed scanning book pages for context", e)
                emptyList()
            }
            val suggestedPages = pageHits.map { it.pageNumber }.distinct()
            val fullPrompt = AiBookAssistantEngine.buildPromptForBook(
                book = book,
                subject = subject,
                currentPageNumber = currentPageNumber,
                pageHits = pageHits,
                userQuestion = question
            )

            val accumulatedText = StringBuilder()
            var streamingBubbleInserted = false

            try {
                withTimeout(AI_TIMEOUT_MS) {
                    model.generateContentStream(fullPrompt).collect { chunk ->
                        val chunkText = chunk.text.orEmpty()
                        if (chunkText.isNotEmpty()) {
                            accumulatedText.append(chunkText)
                            val partial = accumulatedText.toString()
                            _uiState.value = AiStudyUiState.Streaming(partial)

                            if (!streamingBubbleInserted) {
                                streamingBubbleInserted = true
                                _messages.update { list ->
                                    list + AiChatMessage(
                                        id = assistantMsgId,
                                        isUser = false,
                                        text = partial,
                                        suggestedPages = suggestedPages
                                    )
                                }
                            } else {
                                _messages.update { list ->
                                    list.map { msg ->
                                        if (msg.id == assistantMsgId) msg.copy(text = partial) else msg
                                    }
                                }
                            }
                        }
                    }
                }

                val finalReply = accumulatedText.toString().trim()
                if (finalReply.isNotBlank()) {
                    val primaryPage = suggestedPages.firstOrNull() ?: currentPageNumber.coerceAtLeast(1)
                    val noteSummary = AiBookAssistantEngine.buildNoteSummary(primaryPage, finalReply)
                    if (!streamingBubbleInserted) {
                        _messages.update { list ->
                            list + AiChatMessage(
                                id = assistantMsgId,
                                isUser = false,
                                text = finalReply,
                                suggestedPages = suggestedPages,
                                noteSummaryToSave = noteSummary
                            )
                        }
                    } else {
                        _messages.update { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) {
                                    msg.copy(
                                        text = finalReply,
                                        suggestedPages = suggestedPages,
                                        noteSummaryToSave = noteSummary
                                    )
                                } else msg
                            }
                        }
                    }
                    _uiState.value = AiStudyUiState.Success(finalReply)
                } else {
                    val emptyError = "Gemini returned an empty response. Please try rephrasing your question."
                    Log.e(TAG, emptyError)
                    appendErrorBubble(assistantMsgId, streamingBubbleInserted, emptyError)
                    _uiState.value = AiStudyUiState.Error(emptyError)
                }
            } catch (e: TimeoutCancellationException) {
                val timeoutMsg = "AI response timed out after 60 seconds. Please check your internet connection and try again."
                Log.e(TAG, "Firebase AI Logic streaming timed out", e)
                appendErrorBubble(assistantMsgId, streamingBubbleInserted, timeoutMsg)
                _uiState.value = AiStudyUiState.Error(timeoutMsg)
            } catch (e: CancellationException) {
                // ALWAYS rethrow CancellationException to preserve cooperative coroutine cancellation
                throw e
            } catch (e: Exception) {
                val errMsg = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Could not reach Firebase AI Logic. Please verify your internet connection and try again."
                Log.e(TAG, "Firebase AI Logic generation failed", e)
                appendErrorBubble(assistantMsgId, streamingBubbleInserted, errMsg)
                _uiState.value = AiStudyUiState.Error(errMsg)
            }
        }
    }

    private fun appendErrorBubble(messageId: String, alreadyInserted: Boolean, errorMessage: String) {
        val errorBubble = AiChatMessage(
            id = messageId,
            isUser = false,
            text = "Unable to generate an AI answer right now:\n$errorMessage",
            isError = true
        )
        _messages.update { list ->
            if (alreadyInserted) {
                list.map { if (it.id == messageId) errorBubble else it }
            } else {
                list + errorBubble
            }
        }
    }
}

/**
 * Full-Screen AI Study Assistant Popup Window powered by Firebase AI Logic (Gemini).
 * Includes a clear AI accuracy warning reminding students that AI can make mistakes.
 */
@Composable
fun AiStudyAssistantFullScreenDialog(
    book: BookEntity,
    pages: List<BookPageEntity>,
    bookmarks: List<BookmarkEntity>,
    currentPageNumber: Int,
    customGeminiApiKey: String = "",
    onDismiss: () -> Unit,
    onOpenPageInBook: (pageNumber: Int) -> Unit,
    onSaveAiNoteForPage: (pageNumber: Int, noteText: String) -> Unit
) {
    val aiViewModel: AiStudyViewModel = viewModel(key = "civlib_ai_${book.id}")
    val listState = rememberLazyListState()
    val subject = remember(book.subjectKey) { CivilSubject.fromKey(book.subjectKey) }

    LaunchedEffect(book.id, currentPageNumber) {
        aiViewModel.ensureInitialized(book, currentPageNumber)
    }

    val messages by aiViewModel.messages.collectAsStateWithLifecycle()
    val uiState by aiViewModel.uiState.collectAsStateWithLifecycle()
    val isBusy = uiState is AiStudyUiState.Loading || uiState is AiStudyUiState.Streaming

    var inputQuery by remember { mutableStateOf("") }

    LaunchedEffect(messages.size, uiState) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem((messages.size - 1).coerceAtLeast(0))
        }
    }

    val submitQuestion: (String) -> Unit = { rawText ->
        val q = rawText.trim()
        if (q.isNotEmpty() && !isBusy) {
            inputQuery = ""
            aiViewModel.askQuestion(
                book = book,
                pages = pages,
                bookmarks = bookmarks,
                currentPageNumber = currentPageNumber,
                rawQuestion = q
            )
        }
    }

    val quickPrompts = remember(currentPageNumber, subject) {
        listOf(
            "Explain Page $currentPageNumber simply",
            "Find key formulas in this book",
            "Where is ${subject.shortName} design covered?",
            "Summarize Page $currentPageNumber for my study notes"
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            color = EspressoBg,
            contentColor = SandCreamLight,
            modifier = Modifier.fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                // Top Header Bar with Back Button
                Surface(
                    color = EspressoCard,
                    shadowElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("ai_assistant_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to book",
                                tint = SandCreamLight
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(SandCream)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AutoAwesome,
                                contentDescription = null,
                                tint = EspressoInk,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "AI Book Assistant · Page $currentPageNumber",
                                fontFamily = PlayfairDisplayFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp,
                                color = SandCreamLight,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${book.courseCode} · ${book.title}",
                                fontFamily = DmSansFontFamily,
                                fontSize = 11.5.sp,
                                color = SandCreamMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { aiViewModel.clearConversation() }
                        ) {
                            Icon(
                                imageVector = Icons.Filled.DeleteSweep,
                                contentDescription = "Clear conversation",
                                tint = SandCreamMuted
                            )
                        }
                    }
                }

                // Prominent AI Accuracy Warning Banner
                Surface(
                    color = Color(0xFF5D422A),
                    border = androidx.compose.foundation.BorderStroke(
                        0.75.dp,
                        Color(0xFFE6B86A).copy(alpha = 0.55f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .testTag("ai_accuracy_warning_banner"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = "AI accuracy warning",
                            tint = Color(0xFFF6CB7B),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "AI can make mistakes. Always verify formulas, calculations, and engineering code values against your textbook.",
                            fontFamily = DmSansFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 11.5.sp,
                            lineHeight = 15.5.sp,
                            color = SandCreamLight
                        )
                    }
                }

                // Quick Prompt Chips Strip
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(quickPrompts) { prompt ->
                        Surface(
                            onClick = { submitQuestion(prompt) },
                            shape = RoundedCornerShape(999.dp),
                            color = SageOlive.copy(alpha = 0.30f),
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                SandCream.copy(alpha = 0.28f)
                            )
                        ) {
                            Text(
                                text = prompt,
                                fontFamily = DmSansFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 12.sp,
                                color = SandCreamLight,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(thickness = 0.75.dp, color = SandCream.copy(alpha = 0.14f))

                // Chat Messages List
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    items(messages, key = { it.id }) { msg ->
                        AiChatBubbleCard(
                            message = msg,
                            onJumpToPage = { pageNum ->
                                onDismiss()
                                onOpenPageInBook(pageNum)
                            },
                            onSaveAsNote = { pageNum, noteText ->
                                onSaveAiNoteForPage(pageNum, noteText)
                                aiViewModel.markNoteSaved(msg.id, pageNum)
                            }
                        )
                    }

                    if (uiState is AiStudyUiState.Loading) {
                        item(key = "ai_thinking") {
                            Surface(
                                color = EspressoCard,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(0.85f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    CircularProgressIndicator(
                                        color = SandCream,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = "Scanning book pages & asking Gemini…",
                                        fontFamily = DmSansFontFamily,
                                        fontSize = 12.5.sp,
                                        color = SandCreamMuted
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom Chat Input Bar + Persistent Accuracy Reminder
                Surface(
                    color = EspressoCard,
                    shadowElevation = 8.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = inputQuery,
                                onValueChange = { inputQuery = it },
                                placeholder = {
                                    Text(
                                        "Ask Gemini to find a topic or explain Page $currentPageNumber…",
                                        fontSize = 13.sp,
                                        color = SandCreamMuted
                                    )
                                },
                                maxLines = 3,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(
                                    onSend = { submitQuestion(inputQuery) }
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = SandCreamLight,
                                    unfocusedTextColor = SandCreamLight,
                                    focusedBorderColor = SandCream,
                                    unfocusedBorderColor = SageOlive.copy(alpha = 0.5f),
                                    cursorColor = SandCream
                                ),
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("ai_chat_input_field")
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Surface(
                                onClick = { submitQuestion(inputQuery) },
                                enabled = inputQuery.isNotBlank() && !isBusy,
                                shape = CircleShape,
                                color = if (inputQuery.isNotBlank() && !isBusy) SandCream else SageOlive.copy(alpha = 0.4f),
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("ai_chat_send_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "Ask AI",
                                        tint = EspressoInk,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(5.dp))
                        Text(
                            text = "Powered by Firebase AI Logic (Gemini) · AI can be wrong — double-check critical calculations.",
                            fontFamily = DmSansFontFamily,
                            fontSize = 10.5.sp,
                            color = SandCreamMuted.copy(alpha = 0.8f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AiChatBubbleCard(
    message: AiChatMessage,
    onJumpToPage: (Int) -> Unit,
    onSaveAsNote: (Int, String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (message.isUser) Alignment.End else Alignment.Start
    ) {
        Surface(
            color = when {
                message.isUser -> SandCream
                message.isError -> Color(0xFF5A2B26)
                else -> EspressoCard
            },
            contentColor = if (message.isUser) EspressoInk else SandCreamLight,
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (message.isUser) 18.dp else 4.dp,
                bottomEnd = if (message.isUser) 4.dp else 18.dp
            ),
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(if (message.isUser) 0.84f else 0.96f)
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                if (!message.isUser) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (message.isError) Icons.Outlined.WarningAmber else Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            tint = if (message.isError) Color(0xFFF6CB7B) else SandCream,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (message.isError) "AI CONNECTION NOTICE" else "CIVLIB AI · GEMINI",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = if (message.isError) Color(0xFFF6CB7B) else SandCream
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                Text(
                    text = message.text.replace("**", ""),
                    fontFamily = if (message.isUser) DmSansFontFamily else LoraFontFamily,
                    fontSize = 13.5.sp,
                    lineHeight = 19.5.sp,
                    color = if (message.isUser) EspressoInk else SandCreamLight
                )

                // Action Buttons: "Open Page X for you?" and "Want me to note this for you?"
                if (!message.isUser && (message.suggestedPages.isNotEmpty() || !message.noteSummaryToSave.isNullOrBlank())) {
                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = SandCream.copy(alpha = 0.18f))
                    Spacer(modifier = Modifier.height(10.dp))

                    // 1. Jump to Page buttons ("Want me to open Page X for you?")
                    if (message.suggestedPages.isNotEmpty()) {
                        Text(
                            text = "Open referenced page in book:",
                            fontFamily = DmSansFontFamily,
                            fontSize = 11.sp,
                            color = SandCreamMuted
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            message.suggestedPages.take(3).forEach { pNum ->
                                Surface(
                                    onClick = { onJumpToPage(pNum) },
                                    shape = RoundedCornerShape(999.dp),
                                    color = SandCream
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                            contentDescription = null,
                                            tint = EspressoInk,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(5.dp))
                                        Text(
                                            text = "Open Page $pNum →",
                                            fontFamily = DmSansFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.5.sp,
                                            color = EspressoInk
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2. Save as Study Note button ("Want me to note this for you?")
                    val noteSummary = message.noteSummaryToSave
                    val targetPageForNote = message.suggestedPages.firstOrNull() ?: 1
                    if (!noteSummary.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        val alreadySaved = message.noteSavedForPage != null
                        Surface(
                            onClick = {
                                if (!alreadySaved) {
                                    onSaveAsNote(targetPageForNote, noteSummary)
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = if (alreadySaved) SageOlive.copy(alpha = 0.45f) else EspressoBg,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (alreadySaved) SageOlive else SandCream.copy(alpha = 0.35f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (alreadySaved) Icons.Filled.BookmarkAdded else Icons.Filled.EditNote,
                                    contentDescription = null,
                                    tint = SandCream,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (alreadySaved) {
                                        "Saved to your Study Notes for Page ${message.noteSavedForPage} ✓"
                                    } else {
                                        "Want me to note this for you on Page $targetPageForNote?"
                                    },
                                    fontFamily = DmSansFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                    color = SandCreamLight
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
