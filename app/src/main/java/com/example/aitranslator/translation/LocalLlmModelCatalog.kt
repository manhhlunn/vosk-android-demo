package com.example.aitranslator.translation

data class LocalLlmModelPreset(
    val id: String,
    val displayName: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val minRecommendedRamGb: Int,
    val description: String,
    val isRecommendedForFlagship: Boolean = false
) {
    val sizeDisplay: String
        get() {
            val gb = expectedSizeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) {
                String.format(java.util.Locale.US, "%.2f GB", gb)
            } else {
                val mb = expectedSizeBytes / (1024L * 1024L)
                "$mb MB"
            }
        }
}

object LocalLlmModelCatalog {
    const val DEFAULT_MODEL_ID = "gemma-4-e2b-it"
    const val CUSTOM_MODEL_ID = "custom"

    val presets: List<LocalLlmModelPreset> = listOf(
        LocalLlmModelPreset(
            id = "gemma-4-e2b-it",
            displayName = "Gemma 4 E2B (Nhanh nhất)",
            fileName = "gemma-4-E2B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            expectedSizeBytes = 2_481_871_258L,
            minRecommendedRamGb = 10,
            description = "Dịch thoại tiếng Việt mượt, siêu nhanh (~0.8s GPU), mát máy (10–12GB+ RAM).",
            isRecommendedForFlagship = true
        ),
        LocalLlmModelPreset(
            id = "gemma-4-e4b-it",
            displayName = "Gemma 4 E4B (Đỉnh · 12GB+ RAM)",
            fileName = "gemma-4-E4B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            expectedSizeBytes = 3_486_040_064L,
            minRecommendedRamGb = 12,
            description = "Gấp đôi tham số E2B (~3.25 GB), hiểu ngữ cảnh & sửa lỗi ASR tốt hơn, tối ưu GPU flagship.",
            isRecommendedForFlagship = true
        ),
        LocalLlmModelPreset(
            id = "qwen3-4b-int4",
            displayName = "Qwen 3 4B INT4 (Chất lượng cao)",
            fileName = "qwen3_4b_mixed_int4.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-4B/resolve/main/qwen3_4b_mixed_int4.litertlm",
            expectedSizeBytes = 2_272_890_000L,
            minRecommendedRamGb = 10,
            description = "Mạnh về phim Anh/Trung/Nhật → Việt và xưng hô cổ trang (12GB+ RAM).",
            isRecommendedForFlagship = true
        ),
        LocalLlmModelPreset(
            id = "qwen3-1.7b-int4",
            displayName = "Qwen 3 1.7B INT4 (Nhẹ · 8GB RAM)",
            fileName = "Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            expectedSizeBytes = 977_170_000L,
            minRecommendedRamGb = 6,
            description = "Rất nhẹ (~932 MB), phản hồi nhanh, an toàn cho máy 8GB RAM."
        ),
        LocalLlmModelPreset(
            id = "qwen2.5-1.5b-q8",
            displayName = "Qwen 2.5 1.5B Q8 (Ổn định)",
            fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            expectedSizeBytes = 1_597_930_000L,
            minRecommendedRamGb = 8,
            description = "Model không suy luận, ổn định, cân bằng cho máy 8–12GB RAM."
        )
    )

    fun findById(id: String): LocalLlmModelPreset? =
        presets.firstOrNull { it.id == id }

    fun recommendedForDeviceRamGb(totalRamGb: Int): LocalLlmModelPreset =
        if (totalRamGb >= 10) {
            presets.first { it.id == DEFAULT_MODEL_ID }
        } else {
            presets.first { it.id == "qwen3-1.7b-int4" }
        }
}
