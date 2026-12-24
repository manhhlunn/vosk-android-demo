package com.example.aitranslator.settings

import com.google.mlkit.nl.translate.TranslateLanguage

enum class SourceLanguage(
    val code: String,
    val displayName: String,
    val voskModelDir: String,
    val mlKitCode: String,
    val googleTranslateCode: String,
    val promptLanguageName: String,
    val usesSpaceSeparatedWords: Boolean
) {
    ENGLISH(
        code = "en",
        displayName = "Tiếng Anh (EN)",
        voskModelDir = "model-en",
        mlKitCode = TranslateLanguage.ENGLISH,
        googleTranslateCode = "en",
        promptLanguageName = "English",
        usesSpaceSeparatedWords = true
    ),
    CHINESE(
        code = "zh",
        displayName = "Tiếng Trung (ZH)",
        voskModelDir = "model-cn",
        mlKitCode = TranslateLanguage.CHINESE,
        googleTranslateCode = "zh-CN",
        promptLanguageName = "Chinese",
        usesSpaceSeparatedWords = false
    ),
    JAPANESE(
        code = "ja",
        displayName = "Tiếng Nhật (JA)",
        voskModelDir = "model-ja",
        mlKitCode = TranslateLanguage.JAPANESE,
        googleTranslateCode = "ja",
        promptLanguageName = "Japanese",
        usesSpaceSeparatedWords = false
    );

    companion object {
        fun fromCode(code: String?): SourceLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ENGLISH

        fun fromVoskModel(modelDir: String?): SourceLanguage =
            entries.firstOrNull { it.voskModelDir.equals(modelDir, ignoreCase = true) } ?: ENGLISH
    }
}
