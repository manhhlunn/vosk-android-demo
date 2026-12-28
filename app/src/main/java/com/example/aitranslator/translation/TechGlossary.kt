package com.example.aitranslator.translation

import com.example.aitranslator.settings.MovieGenre
import java.util.Locale

/**
 * Từ điển hỗ trợ dịch Anh -> Việt gồm 3 lớp tách biệt:
 * - Lớp khẩu ngữ / hội thoại phim: luôn chạy cho tiếng Anh để ML Kit không dịch đen mặt chữ.
 * - Lớp đặc thù theo thể loại phim ([MovieGenre]): sửa các lỗi dịch cứng phổ biến trong phim Hành động/Hình sự,
 *   Trinh thám, Hài/Đời thường... mà không làm ảnh hưởng nghĩa thông thường ở thể loại khác.
 * - Lớp thuật ngữ CNTT / AI: chỉ chạy khi [includeTechRules] = true (chế độ Công nghệ hoặc tắt Movie Mode),
 *   tránh sửa nhầm nghĩa bình thường trong phim (vd "frontier", "token", "dividers").
 */
object TechGlossary {

    private data class PhraseRule(
        val pattern: Regex,
        val replacement: String
    )

    private data class ConditionalPostRule(
        val sourceRequired: Regex,
        val sourceForbidden: Regex? = null,
        val targetPattern: Regex,
        val replacement: String
    )

    private data class CanonicalTermRule(
        val term: String,
        val sourcePattern: Regex,
        val targetPattern: Regex
    )

    private val multiSpaceRegex = Regex(" {2,}")
    private val spaceBeforePunctRegex = Regex("\\s+([,.!?;:])")

    private class CompiledPhraseReplacer(
        exactPhrases: Map<String, String>,
        private val fallbackRules: List<PhraseRule> = emptyList()
    ) {
        private val lookup: Map<String, String> = exactPhrases.entries.associate { (k, v) ->
            k.lowercase(Locale.ROOT) to v
        }
        private val combinedRegex: Regex? = if (lookup.isEmpty()) {
            null
        } else {
            val alternation = lookup.keys
                .sortedByDescending { it.length }
                .joinToString("|") { Regex.escape(it) }
            Regex("(?i)\\b(?:$alternation)\\b")
        }

        fun replaceAll(input: String): String {
            var result = combinedRegex?.replace(input) { match ->
                lookup[match.value.lowercase(Locale.ROOT)] ?: match.value
            } ?: input
            for ((pattern, replacement) in fallbackRules) {
                result = pattern.replace(result, replacement)
            }
            return result
        }
    }

    // Khẩu ngữ / thành ngữ hội thoại phim ảnh ML Kit hay dịch sai nghĩa đen (gộp 1 pass Regex thay vì ~50 pass)
    private val moviePreprocessReplacer = CompiledPhraseReplacer(
        exactPhrases = mapOf(
            "my bad" to "my mistake",
            "cut it out" to "stop doing that",
            "knock it off" to "stop doing that",
            "hang on" to "wait a second",
            "hold on" to "wait a second",
            "wait up" to "wait for me",
            "beats me" to "I have no idea",
            "no big deal" to "not a problem",
            "pulling my leg" to "joking with me",
            "messing with me" to "joking with me",
            "piece of cake" to "very easy",
            "are you kidding me" to "are you joking",
            "you're kidding me" to "you are joking",
            "you are kidding me" to "you are joking",
            "give me a break" to "stop bothering me",
            "freaking out" to "panicking",
            "freak out" to "panic",
            "screwed up" to "made a big mistake",
            "screw up" to "make a mistake",
            "figure it out" to "find the answer",
            "doesn't make sense" to "is not logical",
            "never mind" to "forget about it",
            "what on earth" to "what in the world",
            "take it easy" to "relax",
            "on my way" to "coming right now",
            "not a chance" to "impossible",
            "count me in" to "include me",
            "bear with me" to "be patient with me",
            "long story short" to "to summarize",
            "out of the blue" to "suddenly",
            "so far so good" to "everything is fine so far",
            "fair enough" to "that is reasonable",
            "up to you" to "your decision",
            "knock yourself out" to "go ahead and do it",
            "no hard feelings" to "no resentment",
            "watch your back" to "be careful of danger behind you",
            "on the same page" to "in agreement",
            "call it a day" to "stop working for today",
            "what's the catch" to "what is the hidden problem",
            "what is the catch" to "what is the hidden problem",
            "for crying out loud" to "oh come on",
            "give it a shot" to "try it",
            "keep it together" to "stay calm and composed",
            "snap out of it" to "wake up and regain control",
            "spill the beans" to "reveal the secret",
            "hit the road" to "start leaving now",
            "back off" to "step back",
            "get lost" to "go away",
            "you bet" to "of course",
            "dead serious" to "completely serious",
            "make up your mind" to "decide now"
        )
    )

    // Tiền xử lý đặc thù theo thể loại (chỉ kích hoạt khi chọn đúng thể loại)
    private val actionCrimePreprocessReplacer = CompiledPhraseReplacer(
        exactPhrases = mapOf(
            "copy that" to "understood",
            "roger that" to "understood",
            "stand down" to "lower your weapons",
            "call for backup" to "call for reinforcements",
            "need backup" to "need reinforcements",
            "send backup" to "send reinforcements",
            "wearing a wire" to "wearing a hidden microphone",
            "drop the gun" to "put down the gun",
            "hands up" to "raise your hands"
        )
    )

    // Hậu xử lý đặc thù cho Hành động / Hình sự / Trinh thám
    private val actionCrimePostprocessRules = listOf(
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bbackup\\b"),
            sourceForbidden = Regex("(?i)\\b(?:data|file|files|drive|cloud|server|system|database)\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:bản sao lưu|sao lưu)(?!\\p{L})"),
            replacement = "chi viện"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bcopy\\s+that\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:sao chép (?:điều )?(?:đó|nó)|chép lại điều đó)(?!\\p{L})"),
            replacement = "rõ rồi"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bstand\\s+down\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:đứng xuống|bước xuống)(?!\\p{L})"),
            replacement = "hạ vũ khí"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bwearing\\s+a\\s+wire\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:đeo|mang|mặc)\\s+(?:một\\s+)?(?:sợi\\s+)?dây(?: điện)?(?!\\p{L})"),
            replacement = "gắn máy nghe lén"
        )
    )

    private val mysteryPostprocessRules = listOf(
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\balibi\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})bằng chứng ngoại phạm(?!\\p{L})"),
            replacement = "chứng cứ ngoại phạm"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\b(?:a|any|new|solid|good)\\s+lead\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:chì|dẫn đầu|khách hàng tiềm năng)(?!\\p{L})"),
            replacement = "manh mối"
        )
    )

    // Tiền xử lý dành riêng cho nội dung CNTT / AI / tài liệu kỹ thuật
    private val techPreprocessReplacer = CompiledPhraseReplacer(
        exactPhrases = mapOf(
            "frontier models" to "leading AI models",
            "frontier model" to "leading AI model",
            "sticking to" to "continuing with",
            "stick to" to "use",
            "proper dividers" to "clear section separators",
            "dividers" to "section separators",
            "room for interpretation" to "many ways to interpret it",
            "comes down to" to "depends on",
            "come down to" to "depend on",
            "certain niches" to "specialized areas",
            "in niches" to "in specialized areas"
        ),
        fallbackRules = listOf(
            PhraseRule(Regex("(?i)\\bbrain\\s*power\\b"), "mental effort")
        )
    )

    // Hậu xử lý riêng cho nội dung CNTT / AI
    private val techPostprocessRules = listOf(
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bprompt\\s+engineering\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:kỹ thuật kịp thời|kỹ thuật dấu nhắc|kỹ thuật lời nhắc|kỹ thuật nhắc nhở)(?!\\p{L})"),
            replacement = "kỹ thuật viết prompt"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bprompts?\\b"),
            sourceForbidden = Regex("(?i)\\b(?:remind(?:er|ing|ed)?|quick(?:ly)?|fast|rapid(?:ly)?)\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:dấu nhắc nhở|lời nhắc nhở|dấu nhắc|lời nhắc|câu nhắc|sự nhanh chóng)(?!\\p{L})"),
            replacement = "prompt"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bprompts?\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:dấu nhắc|lời nhắc)(?!\\p{L})"),
            replacement = "prompt"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bprompt\\b"),
            sourceForbidden = Regex("(?i)\\bremind"),
            targetPattern = Regex("(?i)(?<!\\p{L})nhắc mã(?!\\p{L})"),
            replacement = "viết prompt cho mã"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\btokens?\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})mã thông báo(?!\\p{L})"),
            replacement = "token"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bcoding\\s+agents?\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:tác nhân|đại lý) mã hóa(?!\\p{L})"),
            replacement = "tác tử lập trình"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bfrontier\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:biên cương|biên giới)(?!\\p{L})"),
            replacement = "hàng đầu"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bdividers?\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})(?:những người chia tay|người chia tay|bộ chia)(?!\\p{L})"),
            replacement = "dấu phân cách"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bniches?\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})hốc(?!\\p{L})"),
            replacement = "lĩnh vực ngách"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bbrain\\s*power\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})sức mạnh não(?: bộ)?(?!\\p{L})"),
            replacement = "công sức suy nghĩ"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\broom for interpretation\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})phòng để giải thích(?!\\p{L})"),
            replacement = "chỗ để diễn giải"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bstick(?:ing)?\\s+to\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})dính vào(?!\\p{L})"),
            replacement = "gắn bó với"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bcomes?\\s+down\\s+to\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})xảy ra để(?!\\p{L})"),
            replacement = "quy về"
        ),
        ConditionalPostRule(
            sourceRequired = Regex("(?i)\\bcover\\s+here\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})bao gồm ở đây(?!\\p{L})"),
            replacement = "đề cập ở đây"
        )
    )

    private val ramTechContextSourceRegex = Regex(
        "(?:\\bRAM\\b|(?i)(?:\\b\\d+\\s*(?:gb|mb|tb)\\s+ram\\b|\\bram\\s*(?:\\d+\\s*(?:gb|mb|tb)|usage|memory|ddr\\d?|slot|stick|speed|capacity)\\b|\\b(?:memory|ddr\\d?|vram|cpu|gpu)\\b.{0,24}\\bram\\b))"
    )

    private val canonicalTermRules: List<CanonicalTermRule> = listOf(
        "LLM", "LLMs", "API", "APIs", "SQL", "DB", "UI", "UX",
        "SDK", "JSON", "HTTP", "HTTPS", "CPU", "GPU", "RAM", "Opus", "Claude"
    ).map { term ->
        val escaped = Regex.escape(term)
        CanonicalTermRule(
            term = term,
            sourcePattern = if (term == "RAM") ramTechContextSourceRegex else Regex("(?i)\\b$escaped\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})$escaped(?!\\p{L})")
        )
    }

    fun preprocessForMlKit(
        source: String,
        includeTechRules: Boolean = true,
        genre: MovieGenre? = null
    ): String {
        var result = source
        if (includeTechRules) {
            result = techPreprocessReplacer.replaceAll(result)
        }
        if (genre == MovieGenre.ACTION_CRIME || genre == MovieGenre.HORROR_MYSTERY || genre == MovieGenre.SCI_FI_FANTASY) {
            result = actionCrimePreprocessReplacer.replaceAll(result)
        }
        return moviePreprocessReplacer.replaceAll(result)
    }

    private fun applyConditionalPostRules(
        source: String,
        initial: String,
        rules: List<ConditionalPostRule>
    ): String {
        var result = initial
        for ((sourceRequired, sourceForbidden, targetPattern, replacement) in rules) {
            if (!sourceRequired.containsMatchIn(source)) continue
            if (sourceForbidden != null && sourceForbidden.containsMatchIn(source)) continue

            result = targetPattern.replace(result) { match ->
                val originalMatch = match.value
                if (match.range.first == 0 && originalMatch.firstOrNull()?.isUpperCase() == true) {
                    replacement.replaceFirstChar { it.uppercaseChar() }
                } else {
                    replacement
                }
            }
        }
        return result
    }

    fun postprocessTranslation(
        source: String,
        translated: String,
        includeTechRules: Boolean = true,
        genre: MovieGenre? = null
    ): String {
        if (translated.isBlank()) return translated
        var result = translated

        if (genre == MovieGenre.ACTION_CRIME || genre == MovieGenre.SCI_FI_FANTASY) {
            result = applyConditionalPostRules(source, result, actionCrimePostprocessRules)
        } else if (genre == MovieGenre.HORROR_MYSTERY) {
            result = applyConditionalPostRules(source, result, actionCrimePostprocessRules)
            result = applyConditionalPostRules(source, result, mysteryPostprocessRules)
        }

        if (includeTechRules) {
            result = applyConditionalPostRules(source, result, techPostprocessRules)

            for ((term, sourcePattern, targetPattern) in canonicalTermRules) {
                if (sourcePattern.containsMatchIn(source)) {
                    result = targetPattern.replace(result, term)
                }
            }
        }

        return result
            .replace("\u200B", "")
            .replace(spaceBeforePunctRegex, "$1")
            .replace(multiSpaceRegex, " ")
            .trim()
    }
}
