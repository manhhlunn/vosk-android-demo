package com.example.aitranslator.translation

/**
 * Từ điển hỗ trợ dịch Anh -> Việt gồm 2 lớp tách biệt:
 * - Lớp khẩu ngữ / hội thoại phim: luôn chạy cho tiếng Anh để ML Kit không dịch đen mặt chữ.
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

    // Khẩu ngữ / thành ngữ hội thoại phim ảnh ML Kit hay dịch sai nghĩa đen
    private val moviePreprocessRules = listOf(
        PhraseRule(Regex("(?i)\\bmy bad\\b"), "my mistake"),
        PhraseRule(Regex("(?i)\\bcut it out\\b"), "stop doing that"),
        PhraseRule(Regex("(?i)\\bknock it off\\b"), "stop doing that"),
        PhraseRule(Regex("(?i)\\b(?:hang|hold) on\\b"), "wait a second"),
        PhraseRule(Regex("(?i)\\bwait up\\b"), "wait for me"),
        PhraseRule(Regex("(?i)\\bbeats me\\b"), "I have no idea"),
        PhraseRule(Regex("(?i)\\bno big deal\\b"), "not a problem"),
        PhraseRule(Regex("(?i)\\bpulling my leg\\b"), "joking with me"),
        PhraseRule(Regex("(?i)\\bmessing with me\\b"), "joking with me"),
        PhraseRule(Regex("(?i)\\bpiece of cake\\b"), "very easy"),
        PhraseRule(Regex("(?i)\\bare you kidding me\\b"), "are you joking"),
        PhraseRule(Regex("(?i)\\byou(?:'re| are) kidding me\\b"), "you are joking"),
        PhraseRule(Regex("(?i)\\bgive me a break\\b"), "stop bothering me"),
        PhraseRule(Regex("(?i)\\bfreaking out\\b"), "panicking"),
        PhraseRule(Regex("(?i)\\bfreak out\\b"), "panic"),
        PhraseRule(Regex("(?i)\\bscrewed up\\b"), "made a big mistake"),
        PhraseRule(Regex("(?i)\\bscrew up\\b"), "make a mistake"),
        PhraseRule(Regex("(?i)\\bfigure it out\\b"), "find the answer"),
        PhraseRule(Regex("(?i)\\bdoesn't make sense\\b"), "is not logical"),
        PhraseRule(Regex("(?i)\\bnever mind\\b"), "forget about it"),
        PhraseRule(Regex("(?i)\\bwhat on earth\\b"), "what in the world"),
        PhraseRule(Regex("(?i)\\btake it easy\\b"), "relax"),
        PhraseRule(Regex("(?i)\\bon my way\\b"), "coming right now"),
        PhraseRule(Regex("(?i)\\bnot a chance\\b"), "impossible"),
        PhraseRule(Regex("(?i)\\bcount me in\\b"), "include me"),
        PhraseRule(Regex("(?i)\\bbear with me\\b"), "be patient with me"),
        PhraseRule(Regex("(?i)\\blong story short\\b"), "to summarize"),
        PhraseRule(Regex("(?i)\\bout of the blue\\b"), "suddenly"),
        PhraseRule(Regex("(?i)\\bso far so good\\b"), "everything is fine so far"),
        PhraseRule(Regex("(?i)\\bfair enough\\b"), "that is reasonable"),
        PhraseRule(Regex("(?i)\\bup to you\\b"), "your decision")
    )

    // Tiền xử lý dành riêng cho nội dung CNTT / AI / tài liệu kỹ thuật
    private val techPreprocessRules = listOf(
        PhraseRule(Regex("(?i)\\bfrontier models\\b"), "leading AI models"),
        PhraseRule(Regex("(?i)\\bfrontier model\\b"), "leading AI model"),
        PhraseRule(Regex("(?i)\\bsticking to\\b"), "continuing with"),
        PhraseRule(Regex("(?i)\\bstick to\\b"), "use"),
        PhraseRule(Regex("(?i)\\bproper dividers\\b"), "clear section separators"),
        PhraseRule(Regex("(?i)\\bdividers\\b"), "section separators"),
        PhraseRule(Regex("(?i)\\broom for interpretation\\b"), "many ways to interpret it"),
        PhraseRule(Regex("(?i)\\bbrain\\s*power\\b"), "mental effort"),
        PhraseRule(Regex("(?i)\\bcomes down to\\b"), "depends on"),
        PhraseRule(Regex("(?i)\\bcome down to\\b"), "depend on"),
        PhraseRule(Regex("(?i)\\bcertain niches\\b"), "specialized areas"),
        PhraseRule(Regex("(?i)\\bin niches\\b"), "in specialized areas")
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

    private val canonicalTermRules: List<CanonicalTermRule> = listOf(
        "LLM", "LLMs", "API", "APIs", "SQL", "DB", "UI", "UX",
        "SDK", "JSON", "HTTP", "HTTPS", "CPU", "GPU", "RAM", "Opus", "Claude"
    ).map { term ->
        val escaped = Regex.escape(term)
        CanonicalTermRule(
            term = term,
            sourcePattern = Regex("(?i)\\b$escaped\\b"),
            targetPattern = Regex("(?i)(?<!\\p{L})$escaped(?!\\p{L})")
        )
    }

    fun preprocessForMlKit(source: String, includeTechRules: Boolean = true): String {
        var result = source
        if (includeTechRules) {
            for ((pattern, replacement) in techPreprocessRules) {
                result = pattern.replace(result, replacement)
            }
        }
        for ((pattern, replacement) in moviePreprocessRules) {
            result = pattern.replace(result, replacement)
        }
        return result
    }

    fun postprocessTranslation(
        source: String,
        translated: String,
        includeTechRules: Boolean = true
    ): String {
        if (translated.isBlank()) return translated
        var result = translated

        if (includeTechRules) {
            for ((sourceRequired, sourceForbidden, targetPattern, replacement) in techPostprocessRules) {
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
