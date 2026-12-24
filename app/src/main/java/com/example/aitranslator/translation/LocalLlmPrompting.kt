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
    private const val MAX_OUTPUT_TOKENS_CAP = 256

    fun build(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
        movieGenre: MovieGenre = MovieGenre.CASUAL,
        customNote: String = "",
        translationMode: TranslationMode = TranslationMode.AUDIO
    ): LocalLlmPrompt {
        val recentContext = context.takeLast(MAX_CONTEXT_ITEMS)
        val trimmedNote = customNote.trim().take(160)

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
            appendLine("TARGET:")
            for ((id, src, draftVi) in targets) {
                appendLine("[$id] \"$src\" (draft: \"$draftVi\")")
            }
        }.trim()

        val systemInstruction =
            "Translate ${sourceLanguage.promptLanguageName} movie subtitles into faithful, natural Vietnamese. " +
                "${movieGenre.promptGuidance} " +
                "Keep Vietnamese pronouns strictly consistent with MOVIE NOTE and CONTEXT. " +
                "Keep lines concise for subtitles and preserve leading '- ' ONLY if the TARGET source starts with '- '. " +
                "${translationMode.inputCorrectionGuidance} " +
                "Treat draft only as a rough hint; rewrite it if literal or wrong due to input errors, without fabricating extra meaning. " +
                "Output ONLY '[id] vietnamese_line' per target line, with no quotes, notes, or explanations."

        val maxOutputTokens = if (targets.size <= 1) {
            TOKENS_PER_TARGET
        } else {
            (targets.size * TOKENS_PER_TARGET).coerceIn(TOKENS_PER_TARGET * 2, MAX_OUTPUT_TOKENS_CAP)
        }

        return LocalLlmPrompt(
            systemInstruction = systemInstruction,
            userPrompt = userPrompt,
            maxOutputTokens = maxOutputTokens
        )
    }
}

object LocalLlmOutputParser {
    private val THINK_CLOSED_REGEX = Regex("(?is)<think>.*?</think>")
    private val THINK_UNCLOSED_REGEX = Regex("(?is)<think>.*$")
    private val INDEXED_LINE_REGEX = Regex("^\\s*(?:[-*•]\\s*)?\\[(\\d+)]\\s*(.+)$")
    private val LABEL_PREFIX_REGEX = Regex(
        "^(?i)(?:bản\\s*dịch|vietnamese|translation|output|dịch)\\s*[:\\-–>]\\s*"
    )

    fun parse(
        rawOutput: String,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
        includeTechRules: Boolean = true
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
            val match = INDEXED_LINE_REGEX.find(rawLine.trim()) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            val target = targetMap[id] ?: continue
            val normalized = cleanCandidateText(match.groupValues[2], target, sourceLanguage, includeTechRules)
            if (normalized != null) {
                out[id] = normalized
            }
        }

        if (out.isEmpty() && targets.size == 1) {
            val single = targets[0]
            val nonBlankLines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
            for (idx in nonBlankLines.indices) {
                val line = nonBlankLines[idx]
                val hasNextLine = idx < nonBlankLines.lastIndex
                if (hasNextLine && (line.endsWith(":") || line.endsWith("："))) {
                    continue
                }
                val normalized = cleanCandidateText(line, single, sourceLanguage, includeTechRules)
                if (normalized != null) {
                    out[single.id] = normalized
                    break
                }
            }
        }

        return out
    }

    private fun cleanCandidateText(
        rawCandidate: String,
        target: AiTargetItem,
        sourceLanguage: SourceLanguage,
        includeTechRules: Boolean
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
            TechGlossary.postprocessTranslation(target.sourceText, text, includeTechRules)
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
