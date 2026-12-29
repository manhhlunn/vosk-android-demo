package com.example.aitranslator.translation

import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode

data class LocalLlmPrompt(
    val systemInstruction: String,
    val userPrompt: String,
    val maxOutputTokens: Int
)

object LocalLlmPromptBuilder {
    private const val MAX_CONTEXT_ITEMS = 6
    private const val TOKENS_PER_TARGET = 72
    private const val MAX_OUTPUT_TOKENS_CAP = 320

    fun build(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
        movieGenre: MovieGenre = MovieGenre.CASUAL,
        customNote: String = "",
        translationMode: TranslationMode = TranslationMode.AUDIO,
        includeDraftHints: Boolean = false
    ): LocalLlmPrompt {
        val recentContext = context.filter { it.vietnamese.isNotBlank() }.takeLast(MAX_CONTEXT_ITEMS)
        val trimmedNote = customNote.trim().take(160)
        val hasDraftHints = includeDraftHints && targets.any { it.currentVietnamese.isNotBlank() }

        val userPrompt = buildString {
            if (trimmedNote.isNotEmpty()) {
                appendLine("MOVIE NOTE: $trimmedNote")
            }
            if (recentContext.isNotEmpty()) {
                appendLine("CONTEXT:")
                for ((src, vi) in recentContext) {
                    appendLine("- \"$src\" => \"$vi\"")
                }
            }
            append(buildTargetsBlock(targets, includeDraftHints = hasDraftHints))
        }.trim()

        val draftGuidance = if (hasDraftHints) {
            "Treat draft only as a rough hint; rewrite it if literal or wrong due to input errors, without fabricating extra meaning. "
        } else {
            ""
        }
        val systemInstruction =
            "Translate ${sourceLanguage.promptLanguageName} movie subtitles into faithful, vivid, natural Vietnamese. " +
                "${movieGenre.promptGuidance} " +
                "Keep Vietnamese pronouns and names strictly consistent with MOVIE NOTE and CONTEXT. " +
                "Translate idioms, slang, and exclamations by natural meaning rather than word-for-word. " +
                "Keep lines concise for subtitles and preserve leading '- ' ONLY if the TARGET source starts with '- '. " +
                "${translationMode.inputCorrectionGuidance} " +
                draftGuidance +
                "Output ONLY '[id] vietnamese_line' per target line, with no quotes, notes, or explanations."

        val maxOutputTokens = maxOutputTokensFor(targets.size)

        return LocalLlmPrompt(
            systemInstruction = systemInstruction,
            userPrompt = userPrompt,
            maxOutputTokens = maxOutputTokens
        )
    }

    /**
     * Tạo prompt gọn chỉ chứa khối TARGET khi tái sử dụng KV-cache của hội thoại Local LLM đang mở
     * (systemInstruction, MOVIE NOTE và ngữ cảnh các lượt trước đã nằm sẵn trong KV-cache).
     */
    fun buildContinuationUserPrompt(
        targets: List<AiTargetItem>,
        includeDraftHints: Boolean = false
    ): String = buildTargetsBlock(targets, includeDraftHints = includeDraftHints).trim()

    fun maxOutputTokensFor(targetCount: Int): Int =
        if (targetCount <= 1) {
            TOKENS_PER_TARGET
        } else {
            (targetCount * TOKENS_PER_TARGET).coerceIn(TOKENS_PER_TARGET * 2, MAX_OUTPUT_TOKENS_CAP)
        }

    private fun buildTargetsBlock(
        targets: List<AiTargetItem>,
        includeDraftHints: Boolean
    ): String = buildString {
        appendLine("TARGET:")
        for ((id, src, draftVi) in targets) {
            if (includeDraftHints && draftVi.isNotBlank()) {
                appendLine("[$id] \"$src\" (draft: \"$draftVi\")")
            } else {
                appendLine("[$id] \"$src\"")
            }
        }
    }
}

object LocalLlmOutputParser {
    private val THINK_CLOSED_REGEX = Regex("(?is)<think>.*?</think>")
    private val THINK_UNCLOSED_REGEX = Regex("(?is)<think>.*$")
    private val INDEXED_LINE_REGEX = Regex("^\\s*(?:[-*•]\\s*)?\\[(\\d+)]\\s*(.*)$")
    private val LABEL_PREFIX_REGEX = Regex(
        "^(?i)(?:bản\\s*dịch|vietnamese|translation|output|dịch)\\s*[:\\-–>]\\s*"
    )

    fun parse(
        rawOutput: String,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
        includeTechRules: Boolean = true,
        movieGenre: MovieGenre? = null
    ): Map<Int, String> {
        if (rawOutput.isBlank() || targets.isEmpty()) return emptyMap()

        val cleaned = rawOutput
            .replace(THINK_CLOSED_REGEX, "")
            .replace(THINK_UNCLOSED_REGEX, "")
            .lines()
            .filterNot { it.trim().startsWith("```") }
            .joinToString("\n")
            .trim()
        if (cleaned.isEmpty()) return emptyMap()

        val out = mutableMapOf<Int, String>()
        val targetMap = targets.associateBy { it.id }

        for (rawLine in cleaned.lines()) {
            val parsedLine = parseIndexedLine(rawLine, targetMap, sourceLanguage, includeTechRules, movieGenre)
            if (parsedLine != null) {
                out[parsedLine.first] = parsedLine.second
            }
        }

        // Chỉ dùng fallback cho phản hồi không đánh số. ID lạ không thuộc câu đang dịch.
        if (out.isEmpty() && targets.size == 1) {
            val single = targets[0]
            val nonBlankLines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (nonBlankLines.any { INDEXED_LINE_REGEX.matches(it.replace(LABEL_PREFIX_REGEX, "")) }) return emptyMap()
            for (idx in nonBlankLines.indices) {
                val line = nonBlankLines[idx]
                val hasNextLine = idx < nonBlankLines.lastIndex
                if (hasNextLine && (line.endsWith(":") || line.endsWith("："))) {
                    continue
                }
                val normalized = cleanCandidateText(line, single, sourceLanguage, includeTechRules, movieGenre)
                if (normalized != null) {
                    out[single.id] = normalized
                    break
                }
            }
        }

        return out
    }

    internal fun parseIndexedLine(
        rawLine: String,
        targetMap: Map<Int, AiTargetItem>,
        sourceLanguage: SourceLanguage,
        includeTechRules: Boolean,
        movieGenre: MovieGenre? = null
    ): Pair<Int, String>? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("```")) return null
        val match = INDEXED_LINE_REGEX.find(trimmed) ?: return null
        val id = match.groupValues[1].toIntOrNull() ?: return null
        val target = targetMap[id] ?: return null
        val normalized = cleanCandidateText(match.groupValues[2], target, sourceLanguage, includeTechRules, movieGenre)
            ?: return null
        return id to normalized
    }

    internal fun cleanCandidateText(
        rawCandidate: String,
        target: AiTargetItem,
        sourceLanguage: SourceLanguage,
        includeTechRules: Boolean,
        movieGenre: MovieGenre? = null
    ): String? {
        var text = rawCandidate.trim()
            .replace(LABEL_PREFIX_REGEX, "")
            .trim()

        if (text.length > 4 && text.startsWith("**") && text.endsWith("**")) {
            text = text.substring(2, text.length - 2).trim()
        }

        if (
            text.length > 2 &&
            ((text.startsWith("\"") && text.endsWith("\"")) ||
                (text.startsWith("'") && text.endsWith("'")) ||
                (text.startsWith("“") && text.endsWith("”")))
        ) {
            text = text.substring(1, text.length - 1).trim()
        }

        if (text.isEmpty()) return null
        if (!target.sourceText.trimStart().startsWith("-") && text.startsWith("- ")) {
            text = text.removePrefix("- ").trim()
        }
        if (text.isEmpty()) return null

        val polished = if (sourceLanguage == SourceLanguage.ENGLISH) {
            TechGlossary.postprocessTranslation(
                source = target.sourceText,
                translated = text,
                includeTechRules = includeTechRules,
                genre = movieGenre
            )
        } else {
            text
        }

        return if (GoogleHttpTranslator.isValidVietnamese(target.sourceText, polished)) {
            polished
        } else {
            null
        }
    }
}

/**
 * Bộ phân tích streaming theo từng dòng `[id] bản_dịch` cho cả Gemini SSE và LiteRT-LM:
 * - Bỏ qua khối `<think>...</think>` kể cả khi thẻ bị cắt qua nhiều chunk.
 * - Ngay khi gặp ký tự xuống dòng `\n`, trả về lập tức câu đã hoàn tất để cập nhật overlay sớm hơn.
 * - Không phát trùng ID đã phát.
 */
internal class IncrementalIndexedLineParser(
    targets: List<AiTargetItem>,
    private val sourceLanguage: SourceLanguage,
    private val includeTechRules: Boolean,
    private val movieGenre: MovieGenre? = null
) {
    private val targetMap = targets.associateBy { it.id }
    private val emittedIds = mutableSetOf<Int>()
    private val lineBuffer = StringBuilder()
    private var inThinkBlock = false
    private val thinkScanBuffer = StringBuilder()

    fun appendDelta(delta: String): List<Pair<Int, String>> {
        if (delta.isEmpty() || targetMap.isEmpty()) return emptyList()
        thinkScanBuffer.append(delta)
        drainVisibleText()

        val newlyCompleted = mutableListOf<Pair<Int, String>>()
        while (true) {
            val newlineIdx = lineBuffer.indexOf('\n')
            if (newlineIdx < 0) break
            val completedLine = lineBuffer.substring(0, newlineIdx)
            lineBuffer.delete(0, newlineIdx + 1)
            val parsed = LocalLlmOutputParser.parseIndexedLine(
                rawLine = completedLine,
                targetMap = targetMap,
                sourceLanguage = sourceLanguage,
                includeTechRules = includeTechRules,
                movieGenre = movieGenre
            )
            if (parsed != null && emittedIds.add(parsed.first)) {
                newlyCompleted.add(parsed)
            }
        }
        return newlyCompleted
    }

    fun finish(): List<Pair<Int, String>> {
        if (!inThinkBlock && thinkScanBuffer.isNotEmpty()) {
            lineBuffer.append(thinkScanBuffer)
            thinkScanBuffer.clear()
        } else {
            thinkScanBuffer.clear()
        }
        if (lineBuffer.isEmpty()) return emptyList()
        val tail = lineBuffer.toString()
        lineBuffer.clear()
        val results = mutableListOf<Pair<Int, String>>()
        for (line in tail.split('\n')) {
            val parsed = LocalLlmOutputParser.parseIndexedLine(
                rawLine = line,
                targetMap = targetMap,
                sourceLanguage = sourceLanguage,
                includeTechRules = includeTechRules,
                movieGenre = movieGenre
            )
            if (parsed != null && emittedIds.add(parsed.first)) {
                results.add(parsed)
            }
        }
        return results
    }

    private fun drainVisibleText() {
        while (thinkScanBuffer.isNotEmpty()) {
            val current = thinkScanBuffer.toString()
            if (inThinkBlock) {
                val closeIdx = current.indexOf("</think>", ignoreCase = true)
                if (closeIdx >= 0) {
                    thinkScanBuffer.delete(0, closeIdx + "</think>".length)
                    inThinkBlock = false
                } else {
                    // Giữ lại tối đa 8 ký tự cuối phòng thẻ </think> bị cắt ngang
                    if (thinkScanBuffer.length > 8) {
                        thinkScanBuffer.delete(0, thinkScanBuffer.length - 8)
                    }
                    break
                }
            } else {
                val openIdx = current.indexOf("<think>", ignoreCase = true)
                if (openIdx >= 0) {
                    if (openIdx > 0) {
                        lineBuffer.append(current, 0, openIdx)
                    }
                    thinkScanBuffer.delete(0, openIdx + "<think>".length)
                    inThinkBlock = true
                } else {
                    // Giữ lại đuôi tiềm năng bắt đầu bằng '<' phòng thẻ <think> bị cắt giữa chừng
                    val lastLt = current.lastIndexOf('<')
                    if (lastLt >= 0 && current.length - lastLt < "<think>".length) {
                        if (lastLt > 0) {
                            lineBuffer.append(current, 0, lastLt)
                            thinkScanBuffer.delete(0, lastLt)
                        }
                        break
                    } else {
                        lineBuffer.append(current)
                        thinkScanBuffer.clear()
                    }
                }
            }
        }
    }
}
