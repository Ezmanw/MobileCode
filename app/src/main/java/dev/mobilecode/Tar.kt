package dev.mobilecode

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.GZIPInputStream

/** Just enough tar to unpack the Alpine root filesystem and npm packages. */
object Tar {
    private const val BLOCK = 512

    /** [rename] maps an entry name to its destination, or null to skip it. */
    fun extractGz(input: InputStream, root: Path, rename: (String) -> String? = { it }) {
        val tar = GZIPInputStream(input, 1 shl 16)
        val header = ByteArray(BLOCK)
        while (true) {
            readFully(tar, header, BLOCK)
            if (header.all { it == 0.toByte() }) return
            val size = octal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val link = text(header, 157, 100)
            val prefix = if (text(header, 257, 5) == "ustar") text(header, 345, 155) else ""
            val name = if (prefix.isEmpty()) text(header, 0, 100) else "$prefix/${text(header, 0, 100)}"
            val padded = (size + BLOCK - 1) / BLOCK * BLOCK

            if (type == 'L' || type == 'K') throw IOException("Unsupported tar entry: $type")
            val mapped = if (type in "\u0000025") rename(name) else null
            if (mapped == null) {
                skip(tar, padded)
                continue
            }
            val target = resolve(root, mapped)
            when (type) {
                '5' -> Files.createDirectories(target)
                '2' -> {
                    Files.createDirectories(target.parent)
                    Files.deleteIfExists(target)
                    Files.createSymbolicLink(target, Paths.get(link))
                }
                else -> {
                    Files.createDirectories(target.parent)
                    Files.deleteIfExists(target)
                    Files.newOutputStream(target).use { copy(tar, it, size) }
                    if (octal(header, 100, 8) and 0b001_000_000L != 0L) target.toFile().setExecutable(true, false)
                    skip(tar, padded - size)
                }
            }
        }
    }

    /** Refuses names that leave [root], directly or through a symlink already unpacked. */
    private fun resolve(root: Path, name: String): Path {
        val target = root.resolve(name.trimStart('/')).normalize()
        if (!target.startsWith(root)) throw IOException("Unsafe path in archive: $name")
        var parent = target.parent
        while (parent != null && parent.startsWith(root) && parent != root) {
            if (Files.exists(parent, NOFOLLOW_LINKS) && Files.isSymbolicLink(parent)) throw IOException("Unsafe path in archive: $name")
            parent = parent.parent
        }
        return target
    }

    private fun text(b: ByteArray, at: Int, len: Int): String {
        var end = at
        while (end < at + len && b[end] != 0.toByte()) end++
        return String(b, at, end - at, Charsets.UTF_8)
    }

    private fun octal(b: ByteArray, at: Int, len: Int) = text(b, at, len).trim().ifEmpty { "0" }.toLong(8)

    private fun readFully(input: InputStream, buffer: ByteArray, count: Int) {
        var done = 0
        while (done < count) {
            val n = input.read(buffer, done, count - done)
            if (n < 0) throw IOException("Archive is truncated")
            done += n
        }
    }

    private fun copy(input: InputStream, out: java.io.OutputStream, count: Long) {
        val buffer = ByteArray(1 shl 16)
        var left = count
        while (left > 0) {
            val n = minOf(left, buffer.size.toLong()).toInt()
            readFully(input, buffer, n)
            out.write(buffer, 0, n)
            left -= n
        }
    }

    private fun skip(input: InputStream, count: Long) = copy(input, object : java.io.OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }, count)
}
