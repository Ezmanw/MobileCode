package dev.mobilecode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class TarTest {
    private class Entry(val name: String, val type: Char, val data: String = "", val link: String = "", val mode: String = "0000644")

    private fun archive(vararg entries: Entry): ByteArrayInputStream {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz ->
            for (e in entries) {
                val header = ByteArray(512)
                fun put(at: Int, s: String) = s.toByteArray().copyInto(header, at)
                put(0, e.name); put(100, e.mode); put(124, "%011o".format(e.data.length))
                header[156] = e.type.code.toByte()
                put(157, e.link); put(257, "ustar")
                gz.write(header)
                gz.write(e.data.toByteArray().copyOf((e.data.length + 511) / 512 * 512))
            }
            gz.write(ByteArray(1024))
        }
        return ByteArrayInputStream(out.toByteArray())
    }

    private val root = Files.createTempDirectory("tar")

    @Test fun unpacksFilesModesAndLinks() {
        val big = "x".repeat(70_000)
        Tar.extractGz(archive(
            Entry("./bin/", '5'),
            Entry("./bin/busybox", '0', big, mode = "0000755"),
            Entry("./bin/sh", '2', link = "/bin/busybox"),
            Entry("./etc/motd", '0', "hi"),
        ), root)
        assertEquals(big, root.resolve("bin/busybox").toFile().readText())
        assertTrue(Files.isExecutable(root.resolve("bin/busybox")))
        assertEquals("/bin/busybox", Files.readSymbolicLink(root.resolve("bin/sh")).toString())
        assertEquals("hi", root.resolve("etc/motd").toFile().readText())
    }

    @Test fun renamesAndSkips() {
        Tar.extractGz(archive(Entry("package/a", '0', "no"), Entry("package/b", '0', "yes")), root) {
            if (it == "package/b") "bin/b" else null
        }
        assertEquals("yes", root.resolve("bin/b").toFile().readText())
        assertFalse(Files.exists(root.resolve("package")))
    }

    @Test fun refusesToEscape() {
        assertThrows(IOException::class.java) { Tar.extractGz(archive(Entry("../evil", '0', "x")), root) }
        assertThrows(IOException::class.java) {
            Tar.extractGz(archive(Entry("out", '2', link = "/tmp"), Entry("out/evil", '0', "x")), root)
        }
    }

    @Test fun reportsTruncation() {
        val whole = archive(Entry("a", '0', "x".repeat(5000))).readBytes()
        assertThrows(IOException::class.java) { Tar.extractGz(ByteArrayInputStream(whole.copyOf(whole.size / 2)), root) }
    }
}
