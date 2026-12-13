package com.citius

/**
 * Device capability inputs for tier selection, abstracted so the logic is
 * JVM-testable. Read once per launch on Android.
 */
data class DeviceCapability(
    val totalMemBytes: Long,
    val lowRamDevice: Boolean,
    val arm64: Boolean,
    val freeStorageBytes: Long,
    val performanceClass: Int = 0,
    val socModel: String = ""
)

enum class Tier(val label: String) {
    A("Gemma 4 E2B on GPU"),
    B("Gemma 4 E2B"),
    C("Qwen3 1.7B"),
    D("rule-based tips");

    /** Report and chat need a model; D shows template cards. */
    val hasModel get() = this != D
}

/**
 * Picks a model mainly by total RAM, with ABI, low-RAM, and storage checks.
 * The user can always pick a smaller tier or turn AI off; never a larger one
 * than the phone qualifies for.
 */
object TierSelector {
    const val TIER_A_RAM = 12L * 1024 * 1024 * 1024
    const val TIER_B_RAM = (7.5 * 1024 * 1024 * 1024).toLong()
    const val TIER_C_RAM = (5.5 * 1024 * 1024 * 1024).toLong()
    /** Free storage must cover the model plus a 1 GB margin. */
    const val STORAGE_MARGIN = 1024L * 1024 * 1024

    data class Selection(
        val tier: Tier,
        val model: ModelCatalog.Model?,
        val reason: String
    )

    fun select(cap: DeviceCapability, gpuBenchmarkPassed: Boolean = false): Selection {
        if (!cap.arm64) return Selection(Tier.D, null, "AI coach needs a 64-bit ARM phone")
        if (cap.lowRamDevice) return Selection(Tier.D, null, "Android marks this as a low-memory phone")
        val totalGb = cap.totalMemBytes / (1024.0 * 1024 * 1024)
        when {
            cap.totalMemBytes >= TIER_A_RAM && gpuBenchmarkPassed -> {
                val model = ModelCatalog.GEMMA4_E2B_GPU
                if (!storageOk(cap, model)) return storageShort(cap, model, Tier.A)
                return Selection(Tier.A, model, "12 GB+ RAM and GPU benchmark passed")
            }
            cap.totalMemBytes >= TIER_B_RAM -> {
                val model = ModelCatalog.GEMMA4_E2B
                if (!storageOk(cap, model)) return storageShort(cap, model, Tier.B)
                return Selection(Tier.B, model, "%.1f GB RAM".format(totalGb))
            }
            cap.totalMemBytes >= TIER_C_RAM -> {
                val model = ModelCatalog.QWEN3_1_7B
                if (!storageOk(cap, model)) return storageShort(cap, model, Tier.C)
                return Selection(Tier.C, model, "%.1f GB RAM: the smaller, faster model".format(totalGb))
            }
            else -> return Selection(Tier.D, null,
                "AI coach needs about 6 GB RAM; this phone has %.1f GB. Rule-based tips are still available."
                    .format(totalGb))
        }
    }

    /** A 12 GB+ phone falls back to tier B on CPU until its GPU benchmark passes. */
    fun effectiveTier(cap: DeviceCapability, gpuBenchmarkPassed: Boolean): Selection {
        val sel = select(cap, gpuBenchmarkPassed)
        if (!gpuBenchmarkPassed && cap.totalMemBytes >= TIER_A_RAM && cap.arm64 && !cap.lowRamDevice) {
            val model = ModelCatalog.GEMMA4_E2B
            if (storageOk(cap, model)) return Selection(Tier.B, model, "GPU not yet proven; using CPU")
        }
        return sel
    }

    /** The tier one step down, for the benchmark-driven downgrade offer. */
    fun tierBelow(tier: Tier): Tier = when (tier) {
        Tier.A -> Tier.B; Tier.B -> Tier.C; Tier.C -> Tier.D; Tier.D -> Tier.D
    }

    fun modelFor(tier: Tier): ModelCatalog.Model? = when (tier) {
        Tier.A -> ModelCatalog.GEMMA4_E2B_GPU
        Tier.B -> ModelCatalog.GEMMA4_E2B
        Tier.C -> ModelCatalog.QWEN3_1_7B
        Tier.D -> null
    }

    private fun storageOk(cap: DeviceCapability, model: ModelCatalog.Model) =
        cap.freeStorageBytes >= model.sizeBytes + STORAGE_MARGIN

    private fun storageShort(cap: DeviceCapability, model: ModelCatalog.Model, tier: Tier): Selection {
        val needGb = (model.sizeBytes + STORAGE_MARGIN - cap.freeStorageBytes) / (1024.0 * 1024 * 1024)
        // Not a hard no: the tier is capable but the download must wait for space.
        return Selection(tier, model,
            "free %.1f GB more storage for the model".format(needGb + 0.1))
    }

    // Per-tier generation settings (plan section 11.1).
    data class GenerationSettings(
        val maxOutputTokensReport: Int,
        val maxOutputTokensChat: Int,
        val maxCards: Int,
        val packTokenBudget: Int,
        val chatFactBudget: Int
    )

    fun settings(tier: Tier) = when (tier) {
        Tier.A, Tier.B -> GenerationSettings(400, 160, 4, 2000, 1200)
        Tier.C -> GenerationSettings(300, 160, 3, 1400, 900)
        Tier.D -> GenerationSettings(0, 0, 4, 0, 0)
    }
}
