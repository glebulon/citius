package com.citius

/**
 * The pinned model table. URLs use `/resolve/<commit>/`, never `main`, so a
 * repo update cannot silently swap the model and the SHA-256 stays valid.
 * Hashes read from the Hugging Face file API on 2026-12-12.
 */
object ModelCatalog {
    data class Model(
        val id: String,
        val repo: String,
        val commit: String,
        val file: String,
        val sizeBytes: Long,
        val sha256: String,
        val displayName: String,
        val gpu: Boolean,
        val qwen: Boolean
    ) {
        val url get() = "https://huggingface.co/$repo/resolve/$commit/$file"
    }

    val GEMMA4_E2B = Model(
        id = "gemma4-e2b",
        repo = "litert-community/gemma-4-E2B-it-litert-lm",
        commit = "0cf3bf1bda4b23e529296ca85ea8ba97807e027c",
        file = "gemma-4-E2B-it.litertlm",
        sizeBytes = 2_588_147_712L,
        sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        displayName = "Gemma 4 E2B",
        gpu = false, qwen = false
    )

    val GEMMA4_E2B_GPU = Model(
        id = "gemma4-e2b-gpu",
        repo = "litert-community/gemma-4-E2B-it-litert-lm",
        commit = "0cf3bf1bda4b23e529296ca85ea8ba97807e027c",
        file = "gemma-4-E2B-it-gpu.litertlm",
        sizeBytes = 2_340_870_772L,
        sha256 = "d3cfec6ae2e027a994e51366d44dbf522ec7531a4a35fbbfcd3e9cc9b927afc1",
        displayName = "Gemma 4 E2B (GPU)",
        gpu = true, qwen = false
    )

    val QWEN3_1_7B = Model(
        id = "qwen3-1.7b",
        repo = "litert-community/Qwen3-1.7B",
        commit = "3e71fdc616e563401dead2e0992fbf39c79390f6",
        file = "Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
        sizeBytes = 977_184_032L,
        sha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
        displayName = "Qwen3 1.7B",
        gpu = false, qwen = true
    )

    val all = listOf(GEMMA4_E2B, GEMMA4_E2B_GPU, QWEN3_1_7B)

    fun forId(id: String) = all.firstOrNull { it.id == id }
}
