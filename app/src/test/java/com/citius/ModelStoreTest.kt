package com.citius

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelStoreTest {
    private val root = Files.createTempDirectory("modelstore").toFile()

    @After fun cleanup() { root.deleteRecursively() }

    @Test fun `download file renames into place and writes installed state`() {
        val model = ModelCatalog.QWEN3_1_7B
        val partial = ModelStore.downloadFile(root, model)
        ModelStore.dir(root).mkdirs()
        partial.writeBytes(ByteArray(10) { it.toByte() })
        // install() requires the catalog size; use a fake model copy for size testing
        val small = model.copy(sizeBytes = 10, sha256 = ModelStore.sha256(partial))
        val installed = ModelStore.install(root, small)
        assertFalse(partial.exists())
        assertTrue(ModelStore.modelFile(root, small).isFile)
        assertEquals(installed, ModelStore.installed(root))
        assertEquals(10, ModelStore.installed(root)!!.sizeBytes)
    }

    @Test fun `sha256 matches known content`() {
        val f = File(root, "x.bin")
        f.writeBytes(byteArrayOf(1, 2, 3))
        // sha256 of 01 02 03
        assertEquals("039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81",
            ModelStore.sha256(f))
    }

    @Test fun `installed is null when the model file was deleted`() {
        val model = ModelCatalog.QWEN3_1_7B.copy(sizeBytes = 3)
        ModelStore.dir(root).mkdirs()
        val partial = ModelStore.downloadFile(root, model)
        partial.writeBytes(byteArrayOf(1, 2, 3))
        ModelStore.install(root, model.copy(sha256 = ModelStore.sha256(partial)))
        ModelStore.modelFile(root, model).delete()
        assertNull(ModelStore.installed(root))
    }

    @Test fun `install rejects size mismatch`() {
        val model = ModelCatalog.QWEN3_1_7B.copy(sizeBytes = 99)
        ModelStore.dir(root).mkdirs()
        ModelStore.downloadFile(root, model).writeBytes(byteArrayOf(1, 2, 3))
        try {
            ModelStore.install(root, model)
            org.junit.Assert.fail("expected size mismatch")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("size"))
        }
    }

    @Test fun `cleanStale removes orphaned partial downloads`() {
        ModelStore.dir(root).mkdirs()
        File(ModelStore.dir(root), "leftover.download").writeBytes(byteArrayOf(1))
        ModelStore.cleanStale(root, downloadInProgress = false)
        assertFalse(File(ModelStore.dir(root), "leftover.download").exists())
    }

    @Test fun `cleanStale keeps partial downloads while one is in progress`() {
        ModelStore.dir(root).mkdirs()
        File(ModelStore.dir(root), "leftover.download").writeBytes(byteArrayOf(1))
        ModelStore.cleanStale(root, downloadInProgress = true)
        assertTrue(File(ModelStore.dir(root), "leftover.download").exists())
    }

    @Test fun `benchmarks append and peak rss lookup`() {
        ModelStore.appendBenchmark(root, ModelStore.Benchmark("gemma4-e2b", 9000, 1400, 7.2, 3_500_000_000L, false))
        ModelStore.appendBenchmark(root, ModelStore.Benchmark("gemma4-e2b", 8000, 1300, 7.5, 3_600_000_000L, false))
        val peak = ModelStore.peakRss(root, "gemma4-e2b")
        assertNotNull(peak)
        assertEquals(3_600_000_000L / (1024 * 1024) * 1024 * 1024, peak)
        assertNull(ModelStore.peakRss(root, "qwen3-1.7b"))
    }

    @Test fun `gpu crash marker survives across launches`() {
        val marker = ModelStore.gpuCrashMarkerFile(root)
        ModelStore.dir(root).mkdirs()
        marker.writeText("running")
        assertTrue(ModelStore.gpuCrashMarkerFile(root).exists())
    }

    @Test fun `catalog models pin commits in resolve urls`() {
        for (m in ModelCatalog.all) {
            assertTrue(m.url, m.url.contains("/resolve/" + m.commit + "/"))
            assertFalse(m.url.contains("/main/"))
            assertEquals(64, m.sha256.length)
            assertTrue(m.sizeBytes > 100_000_000)
        }
    }
}

class TierSelectorTest {
    private fun cap(ramBytes: Long, lowRam: Boolean = false, arm64: Boolean = true,
                    freeBytes: Long = 30L * 1024 * 1024 * 1024) =
        DeviceCapability(ramBytes, lowRam, arm64, freeBytes)

    @Test fun `12 gb phone with proven gpu gets tier a`() {
        val sel = TierSelector.select(cap(12L * 1024 * 1024 * 1024), gpuBenchmarkPassed = true)
        assertEquals(Tier.A, sel.tier)
        assertEquals(ModelCatalog.GEMMA4_E2B_GPU, sel.model)
    }

    @Test fun `12 gb phone without proven gpu falls back to tier b`() {
        val sel = TierSelector.effectiveTier(cap(12L * 1024 * 1024 * 1024), gpuBenchmarkPassed = false)
        assertEquals(Tier.B, sel.tier)
        assertEquals(ModelCatalog.GEMMA4_E2B, sel.model)
    }

    @Test fun `8 gb phone reports 7 point 5 and gets tier b`() {
        val sel = TierSelector.select(cap((7.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals(Tier.B, sel.tier)
    }

    @Test fun `6 gb phone gets the qwen tier`() {
        val sel = TierSelector.select(cap(6L * 1024 * 1024 * 1024))
        assertEquals(Tier.C, sel.tier)
        assertEquals(ModelCatalog.QWEN3_1_7B, sel.model)
    }

    @Test fun `small phone gets rule-based tier with an explanation`() {
        val sel = TierSelector.select(cap(4L * 1024 * 1024 * 1024))
        assertEquals(Tier.D, sel.tier)
        assertNull(sel.model)
        assertTrue(sel.reason.contains("6 GB"))
    }

    @Test fun `x86 phone is tier d regardless of ram`() {
        val sel = TierSelector.select(cap(16L * 1024 * 1024 * 1024, arm64 = false))
        assertEquals(Tier.D, sel.tier)
    }

    @Test fun `low-ram flag overrides memory`() {
        val sel = TierSelector.select(cap(12L * 1024 * 1024 * 1024, lowRam = true))
        assertEquals(Tier.D, sel.tier)
    }

    @Test fun `short storage keeps the tier but explains the blocker`() {
        val sel = TierSelector.select(cap(8L * 1024 * 1024 * 1024, freeBytes = 1024L * 1024 * 1024))
        assertEquals(Tier.B, sel.tier)
        assertTrue(sel.reason.contains("storage"))
    }

    @Test fun `tier below chains down`() {
        assertEquals(Tier.B, TierSelector.tierBelow(Tier.A))
        assertEquals(Tier.C, TierSelector.tierBelow(Tier.B))
        assertEquals(Tier.D, TierSelector.tierBelow(Tier.C))
    }

    @Test fun `generation settings match the plan`() {
        assertEquals(400, TierSelector.settings(Tier.B).maxOutputTokensReport)
        assertEquals(300, TierSelector.settings(Tier.C).maxOutputTokensReport)
        assertEquals(3, TierSelector.settings(Tier.C).maxCards)
        assertEquals(4, TierSelector.settings(Tier.A).maxCards)
    }
}
