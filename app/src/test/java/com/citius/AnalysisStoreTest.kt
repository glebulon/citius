package com.citius

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AnalysisStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `import copies sanitize names and keep labels`() {
        val root = tmp.newFolder("analysis")
        val dir = AnalysisStore.importFiles(
            root, listOf("My Lap A.csv", "weird/../name.csv")
        ) { index -> "data-$index".byteInputStream() }

        val entries = AnalysisStore.readIndex(dir)
        assertEquals(listOf("lap-000.csv", "lap-001.csv"), entries.map { it.fileName })
        assertEquals(listOf("My Lap A.csv", "weird/../name.csv"), entries.map { it.label })
        assertEquals("data-0", File(dir, "lap-000.csv").readText())
        assertTrue(File(dir, "lap-000.csv").canonicalFile.path.startsWith(root.canonicalPath))
    }

    @Test fun `import is deterministic and selection order preserved`() {
        val root = tmp.newFolder("analysis")
        val first = AnalysisStore.importFiles(root, listOf("a.csv")) { "1".byteInputStream() }
        val second = AnalysisStore.importFiles(root, listOf("b.csv", "c.csv")) { "x".byteInputStream() }
        assertTrue(first.name != second.name)
        assertEquals(second, AnalysisStore.current(root))
        assertEquals(listOf("b.csv", "c.csv"), AnalysisStore.readIndex(second).map { it.label })
    }

    @Test fun `oversized import fails and leaves no partial folder`() {
        val root = tmp.newFolder("analysis")
        val big = ByteArray(1024 * 1024)
        try {
            AnalysisStore.importFiles(root, listOf("big.csv")) {
                object : java.io.InputStream() {
                    private var left = AnalysisStore.MAX_FILE_BYTES + 1
                    override fun read() = -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (left <= 0) return -1
                        val n = minOf(len.toLong(), left).toInt()
                        big.copyInto(b, off, 0, n)
                        left -= n
                        return n
                    }
                }
            }
            fail("expected ImportTooLargeException")
        } catch (expected: AnalysisStore.ImportTooLargeException) {
            assertTrue(expected.message!!.contains("32 MB"))
        }
        assertNull(AnalysisStore.current(root))
        assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun `append recopies old files first then new in order`() {
        val root = tmp.newFolder("analysis")
        val first = AnalysisStore.importFiles(root, listOf("old-a.csv", "old-b.csv")) {
            "old-$it".byteInputStream()
        }
        val merged = AnalysisStore.appendFiles(root, listOf("new-c.csv")) {
            "new-$it".byteInputStream()
        }

        assertTrue(first != merged)
        // Superseded folder is preserved until an explicit clear.
        assertTrue(first.isDirectory)
        assertEquals(listOf("old-a.csv", "old-b.csv"), AnalysisStore.readIndex(first).map { it.label })
        assertEquals(merged, AnalysisStore.current(root))
        val entries = AnalysisStore.readIndex(merged)
        assertEquals(listOf("old-a.csv", "old-b.csv", "new-c.csv"), entries.map { it.label })
        assertEquals(listOf("lap-000.csv", "lap-001.csv", "lap-002.csv"), entries.map { it.fileName })
        assertEquals("old-0", File(merged, "lap-000.csv").readText())
        assertEquals("new-0", File(merged, "lap-002.csv").readText())
    }

    @Test fun `failed append keeps the previous selection current`() {
        val root = tmp.newFolder("analysis")
        val first = AnalysisStore.importFiles(root, listOf("old.csv")) { "keep".byteInputStream() }
        try {
            AnalysisStore.appendFiles(root, listOf("broken.csv")) {
                throw java.io.IOException("stream gone")
            }
            fail("expected IOException")
        } catch (expected: java.io.IOException) {
        }
        assertEquals(first, AnalysisStore.current(root))
        assertEquals(listOf("old.csv"), AnalysisStore.readIndex(first).map { it.label })
        assertEquals("keep", File(first, "lap-000.csv").readText())
    }

    @Test fun `clear removes all store folders and pointer but nothing else`() {
        val root = tmp.newFolder("analysis")
        AnalysisStore.importFiles(root, listOf("a.csv")) { "1".byteInputStream() }
        AnalysisStore.appendFiles(root, listOf("b.csv")) { "2".byteInputStream() }
        assertEquals(2, root.listFiles { f -> f.isDirectory }!!.size)
        val unrelated = File(root, "import-notours").apply { mkdirs() } // no index.csv
        val other = File(root, "keep").apply { mkdirs() }
        assertEquals(2, AnalysisStore.clearAll(root))
        assertNull(AnalysisStore.current(root))
        assertEquals(setOf("import-notours", "keep"),
            root.listFiles { f -> f.isDirectory }!!.map { it.name }.toSet())
        assertTrue(unrelated.isDirectory && other.isDirectory)
    }

    @Test fun `session dir resolution rejects paths and missing folders`() {
        val root = tmp.newFolder("sessions")
        File(root, "autox-20260101-120000").mkdirs()
        assertEquals(File(root, "autox-20260101-120000"),
            AnalysisStore.resolveSessionDir(root, "autox-20260101-120000"))
        assertNull(AnalysisStore.resolveSessionDir(root, "../autox-20260101-120000"))
        assertNull(AnalysisStore.resolveSessionDir(root, ".."))
        assertNull(AnalysisStore.resolveSessionDir(root, "missing"))
        assertNull(AnalysisStore.resolveSessionDir(root, null))
        assertNull(AnalysisStore.resolveSessionDir(root, "a/b"))
    }
}
