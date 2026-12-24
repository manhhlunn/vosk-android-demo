package com.example.aitranslator.settings

enum class TranslationMode(
    val code: String,
    val displayName: String,
    val inputCorrectionGuidance: String
) {
    AUDIO(
        code = "AUDIO",
        displayName = "Audio",
        inputCorrectionGuidance = "Input is from offline Audio ASR and may have phonetic/homophone mishearings or missing punctuation. Repair only clear sound-alike word errors supported by CONTEXT; if a fragment is garbled or uncertain, translate conservatively and NEVER invent new facts, names, or sentences."
    ),
    OCR(
        code = "OCR",
        displayName = "OCR",
        inputCorrectionGuidance = "Input is from screen OCR and may have visually confused characters (e.g. I/l/1, rn/m, similar CJK/Kana strokes), clipped letters, or stray noise symbols. Repair only obvious character-level OCR typos clear from CONTEXT; if text is cut off or unclear, keep it minimal and NEVER invent missing clauses or sentences."
    ),
    LIVE_CAPTION(
        code = "LIVE_CAPTION",
        displayName = "Live Caption",
        inputCorrectionGuidance = "Input is from real-time Live Caption ASR and may have occasional homophone slips or cut-off endings. Fix only obvious mishearings supported by CONTEXT; if a line is incomplete or ambiguous, translate only what is actually present and NEVER guess or invent new sentences."
    );

    companion object {
        fun fromCode(code: String?): TranslationMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: AUDIO
    }
}

enum class MovieGenre(
    val code: String,
    val displayName: String,
    val subtitle: String,
    val promptGuidance: String
) {
    CASUAL(
        code = "casual",
        displayName = "Đời thường / Hội thoại tự nhiên",
        subtitle = "Xưng hô linh hoạt theo quan hệ (anh/em, tôi/cậu, mày/tao)",
        promptGuidance = "Use natural modern conversational Vietnamese (anh/em, tôi/cậu, mày/tao, ông/tôi depending on speaker relationship and emotion)."
    ),
    MULTI_SPEAKER(
        code = "multi_speaker",
        displayName = "Hội thoại nhóm / 2–3+ người",
        subtitle = "Tách rõ lượt nói, giữ chuẩn xưng hô từng cặp nhân vật",
        promptGuidance = "Multi-character dialogue (2-3+ speakers): clearly distinguish speaker turns (preserve '- '), infer who is addressing whom from CONTEXT, and keep each pair's Vietnamese pronouns (anh/em, cậu/tớ, ông/tôi, mày/tao, cô/chú) strictly consistent without mixing speakers."
    ),
    ACTION_CRIME(
        code = "action",
        displayName = "Hành động / Hình sự / Băng đảng",
        subtitle = "Gọn, sắc, khẩu ngữ mạnh (mày/tao, ông/tôi, sếp, đại ca)",
        promptGuidance = "Action/crime/thriller tone: punchy, terse, high-tension Vietnamese subtitles. Use gritty colloquial pronouns (mày/tao, ông/tôi, sếp/tôi, đại ca/em, hắn/gã) and natural street slang or tactical commands."
    ),
    ROMANCE_FAMILY(
        code = "romance",
        displayName = "Tình cảm / Gia đình / Tâm lý",
        subtitle = "Ấm áp, giàu cảm xúc (anh/em, bố mẹ/con, chị/em, cháu/bác)",
        promptGuidance = "Romance/family/drama tone: warm, emotionally nuanced Vietnamese subtitles. Use affectionate or family-accurate pronouns (anh/em, mình/em, bố/mẹ/con, ông/bà/cháu, chị/em) matching intimacy and mood."
    ),
    COMEDY_SITCOM(
        code = "comedy",
        displayName = "Hài hước / Sitcom / Talkshow",
        subtitle = "Dí dỏm, bắt nhịp tự nhiên, dịch chơi chữ theo ý",
        promptGuidance = "Comedy/sitcom/talkshow tone: witty, lively, playful Vietnamese subtitles. Adapt jokes, sarcasm, banter, and wordplay into natural Vietnamese humor rather than literal translation; use relaxed pronouns (cậu/tớ, mày/tao, ông/bà, anh/em)."
    ),
    HORROR_MYSTERY(
        code = "horror",
        displayName = "Kinh dị / Trinh thám / Bí ẩn",
        subtitle = "Căng thẳng, dè chừng, thuật ngữ điều tra sắc gọn",
        promptGuidance = "Horror/mystery/detective tone: suspenseful, eerie, tightly paced Vietnamese subtitles. Use tense, cautious phrasing, sharp investigative terms, and natural pronouns (tôi/anh, cậu/tôi, hắn/nó, mày/tao in panic)."
    ),
    SCI_FI_FANTASY(
        code = "scifi",
        displayName = "Viễn tưởng / Giả tưởng (Sci-Fi)",
        subtitle = "Nhất quán thuật ngữ sci-fi/ma thuật, giọng chiến thuật/trang trọng",
        promptGuidance = "Sci-fi/fantasy tone: vivid, immersive Vietnamese subtitles. Keep sci-fi/magic/military terminology consistent across lines and use fitting formal or tactical pronouns (tôi/ngài, chỉ huy/tôi, ta/ngươi, anh/tôi)."
    ),
    HISTORICAL(
        code = "historical",
        displayName = "Cổ trang / Kiếm hiệp / Cung đấu",
        subtitle = "Văn phong cổ điển (ta/ngươi, huynh/muội, bệ hạ/thần, tại hạ)",
        promptGuidance = "Use historical/period-drama Vietnamese tone and pronouns (ta/ngươi, huynh/muội, sư huynh/sư muội, công tử/tiểu thư, bệ hạ/thần, tại hạ/các hạ) with dignified classical wording."
    ),
    ANIME(
        code = "anime",
        displayName = "Anime / Học đường / Hoạt hình",
        subtitle = "Trẻ trung, biểu cảm (cậu/tớ, tiền bối/hậu bối, mày/tao)",
        promptGuidance = "Use expressive youthful Vietnamese anime subtitle style (cậu/tớ, anh/em, tiền bối/hậu bối, thầy/em, mày/tao for close friends or rivals) with natural exclamations."
    ),
    DOCUMENTARY_NEWS(
        code = "documentary",
        displayName = "Tài liệu / Phỏng vấn / Thời sự",
        subtitle = "Trang trọng, trung lập, chính xác (tôi/quý vị, ông/bà, chúng tôi)",
        promptGuidance = "Documentary/interview/news tone: clear, accurate, objective Vietnamese subtitles. Use polite neutral pronouns (tôi/bạn, ông/bà, chúng tôi, quý vị) and preserve factual names, numbers, and domain terms faithfully."
    ),
    TECH_DOC(
        code = "tech",
        displayName = "Công nghệ / Lập trình / AI",
        subtitle = "Giữ chuẩn thuật ngữ chuyên ngành (API, LLM, token, SDK...)",
        promptGuidance = "Use clear, accurate Vietnamese (tôi/bạn) and preserve standard technical terms like API, LLM, token, prompt, AI, SDK."
    );

    companion object {
        fun fromCode(code: String?): MovieGenre =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: CASUAL
    }
}

enum class AiSpeedProfile(
    val code: String,
    val displayName: String,
    val buttonLabel: String,
    val cooldownMs: Long,
    val minBatchWaitMs: Long,
    val fastBatchWaitMs: Long
) {
    FAST(
        code = "fast",
        displayName = "Mượt phim (~3s)",
        buttonLabel = "Mượt phim\n(~3s)",
        cooldownMs = 3_000L,
        minBatchWaitMs = 1_000L,
        fastBatchWaitMs = 350L
    ),
    BALANCED(
        code = "balanced",
        displayName = "Cân bằng (~9s)",
        buttonLabel = "Cân bằng\n(~9s)",
        cooldownMs = 9_000L,
        minBatchWaitMs = 2_400L,
        fastBatchWaitMs = 700L
    ),
    SAVER(
        code = "saver",
        displayName = "Tiết kiệm (~15s)",
        buttonLabel = "Tiết kiệm\n(~15s)",
        cooldownMs = 15_000L,
        minBatchWaitMs = 4_000L,
        fastBatchWaitMs = 800L
    );

    companion object {
        fun fromCode(code: String?): AiSpeedProfile =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: BALANCED
    }
}

enum class LiveCaptionDisplayStyle(
    val code: String,
    val displayName: String
) {
    ADJACENT("adjacent", "Đặt bên dưới / trên"),
    FULL_COVER("cover", "Che đè (Full Cover)");

    companion object {
        fun fromCode(code: String?): LiveCaptionDisplayStyle =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ADJACENT
    }
}

enum class AiProviderMode(
    val code: String,
    val displayName: String,
    val buttonLabel: String
) {
    GEMINI_ONLY("gemini", "Gemini AI (Cloud)", "Gemini\nCloud"),
    GOOGLE_HTTP("google_http", "Google Dịch (HTTP)", "Google\nHTTP"),
    AUTO("auto", "Tự động (Gemini → Local/HTTP)", "Tự động\n(Fallback)"),
    LOCAL_ONLY("local", "AI Local (Offline)", "AI Local\n(Offline)");

    companion object {
        fun fromCode(code: String?): AiProviderMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: GEMINI_ONLY
    }
}

enum class LocalLlmBackendPreference(
    val code: String,
    val displayName: String
) {
    GPU("gpu", "GPU (Nhanh nhất)"),
    CPU("cpu", "CPU (Tương thích rộng)");

    companion object {
        fun fromCode(code: String?): LocalLlmBackendPreference =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: GPU
    }
}
