package com.citius

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.StatFs
import java.io.File

/**
 * App-level glue for the coach: reads device capability, resolves the tier
 * (with the user's smaller-tier override), owns the single LiteRtCoachModel
 * instance, and records the first-load benchmark. Android-bound; the logic
 * it calls is all JVM-tested.
 */
object CoachRuntime {
    private const val PREFS = "coach"
    const val KEY_AI_ENABLED = "ai_enabled"          // default true
    const val KEY_TIER_OVERRIDE = "tier_override"    // "", "C", or "D"
    const val KEY_DONT_ASK = "dont_ask_model"
    const val KEY_MOBILE_DATA = "mobile_data"
    const val KEY_GPU_PROVEN = "gpu_proven"
    const val KEY_ACTIVE_CAR = "active_car"

    private var model: LiteRtCoachModel? = null
    private var modelTier: Tier? = null

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun aiEnabled(context: Context) = prefs(context).getBoolean(KEY_AI_ENABLED, true)
    fun setAiEnabled(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_AI_ENABLED, on).apply()
    fun dontAsk(context: Context) = prefs(context).getBoolean(KEY_DONT_ASK, false)
    fun setDontAsk(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_DONT_ASK, on).apply()
    fun mobileData(context: Context) = prefs(context).getBoolean(KEY_MOBILE_DATA, false)
    fun setMobileData(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_MOBILE_DATA, on).apply()
    fun gpuProven(context: Context) = prefs(context).getBoolean(KEY_GPU_PROVEN, false)

    /** Smaller-only override: "C" or "D". Never lets the user pick up. */
    fun tierOverride(context: Context): Tier? =
        prefs(context).getString(KEY_TIER_OVERRIDE, null)?.let {
            runCatching { Tier.valueOf(it) }.getOrNull()
        }
    fun setTierOverride(context: Context, tier: Tier?) =
        prefs(context).edit().putString(KEY_TIER_OVERRIDE, tier?.name).apply()

    fun capability(context: Context): DeviceCapability {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val root = context.getExternalFilesDir(null) ?: context.filesDir
        val stat = StatFs(root.absolutePath)
        return DeviceCapability(
            totalMemBytes = info.totalMem,
            lowRamDevice = am.isLowRamDevice,
            arm64 = Build.SUPPORTED_ABIS.any { it.contains("arm64") },
            freeStorageBytes = stat.availableBytes,
            performanceClass = if (Build.VERSION.SDK_INT >= 31) Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0,
            socModel = Build.HARDWARE
        )
    }

    /**
     * The tier the phone qualifies for, capped downward by the user's
     * override. A tier D phone stays D regardless of override.
     */
    fun resolveTier(context: Context): Tier {
        if (!aiEnabled(context)) return Tier.D
        val cap = capability(context)
        val qualified = TierSelector.effectiveTier(cap, gpuProven(context)).tier
        val override = tierOverride(context)
        if (override == null) return qualified
        // Tier ordinals grow downward: a larger ordinal is the smaller tier.
        return if (override.ordinal > qualified.ordinal) override else qualified
    }

    fun selection(context: Context): TierSelector.Selection {
        val cap = capability(context)
        val sel = TierSelector.effectiveTier(cap, gpuProven(context))
        return sel
    }

    fun installedModel(context: Context): Pair<ModelCatalog.Model, File>? {
        val root = context.getExternalFilesDir(null) ?: return null
        val installed = ModelStore.installed(root) ?: return null
        val catalog = ModelCatalog.forId(installed.id) ?: return null
        return catalog to File(ModelStore.dir(root), installed.file)
    }

    /** True when the installed model is the one this tier wants. */
    fun modelReady(context: Context): Boolean {
        val tier = resolveTier(context)
        val want = TierSelector.modelFor(tier) ?: return false
        val got = installedModel(context) ?: return false
        // The CPU Gemma build satisfies tier A phones whose GPU is unproven.
        if (tier == Tier.A && got.first.id == ModelCatalog.GEMMA4_E2B.id) return true
        return got.first.id == want.id
    }

    /**
     * The shared model instance, or null when no model is installed for the
     * tier. Created lazily; loading blocks on first use, inside the model's
     * own executor. Never created while a session records.
     */
    @Synchronized
    fun model(context: Context): LiteRtCoachModel? {
        val tier = resolveTier(context)
        if (!tier.hasModel) return null
        val installed = installedModel(context) ?: return null
        val gpu = installed.first.gpu && gpuProven(context)
        model?.let { if (modelTier == tier) return it else { it.close(); model = null } }
        val created = LiteRtCoachModel(installed.second, gpu, installed.first.qwen)
        model = created
        modelTier = tier
        return created
    }

    /**
     * First-load benchmark: time the first short generation and persist load
     * time, TTFT, decode rate, and peak RSS. Runs off the main thread. Also
     * answers the GPU crash question via the marker file.
     */
    fun benchmark(context: Context, model: LiteRtCoachModel, gpu: Boolean) {
        val root = context.getExternalFilesDir(null) ?: return
        val installed = ModelStore.installed(root) ?: return
        val marker = ModelStore.gpuCrashMarkerFile(root)
        if (gpu) marker.writeText("running")
        val loadStart = SystemClock_elapsedRealtime()
        try {
            kotlinx.coroutines.runBlocking {
                val t0 = SystemClock_elapsedRealtime()
                model.generate("You are a test.", "Reply with the word ok.", 0.0, 8)
                val ttft = SystemClock_elapsedRealtime() - t0
                val genStart = SystemClock_elapsedRealtime()
                val out = model.generate("You are a test.",
                    "Count from one to twenty, separated by commas.", 0.0, 60)
                val genMs = SystemClock_elapsedRealtime() - genStart
                val tokens = out.split(Regex("[\\s,]+")).count { it.isNotBlank() }.coerceAtLeast(1)
                val decode = if (genMs > 0) tokens / (genMs / 1000.0) else 0.0
                val rss = Debug.getPss() * 1024L
                ModelStore.appendBenchmark(root, ModelStore.Benchmark(
                    installed.id, SystemClock_elapsedRealtime() - loadStart, ttft, decode, rss, gpu))
            }
            if (gpu) {
                marker.delete()
                prefs(context).edit().putBoolean(KEY_GPU_PROVEN, true).apply()
            }
        } catch (t: Throwable) {
            // Leave the marker: a hard crash here means the GPU build is unsafe.
            if (!gpu) marker.delete()
        }
    }

    /** The GPU crashed during a past benchmark; never try it again. */
    fun gpuCrashedBefore(context: Context): Boolean {
        val root = context.getExternalFilesDir(null) ?: return false
        return ModelStore.gpuCrashMarkerFile(root).exists()
    }

    private fun SystemClock_elapsedRealtime() = android.os.SystemClock.elapsedRealtime()

    @Synchronized
    fun closeModel() {
        model?.close()
        model = null
        modelTier = null
    }
}
