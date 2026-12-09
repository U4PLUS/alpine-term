package com.u4plus.alpterm

import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Minimal streaming tar.gz extractor.
 *
 * The Android framework has no tar API and relying on toybox behaviour varies between
 * vendors, so the two small archives we ship are unpacked here. Supports ustar, GNU long
 * names and pax extended headers (path/linkpath), symlinks and hardlinks.
 */
object TarGzExtractor {

    private const val BLOCK = 512

    fun extract(input: InputStream, dest: File) {
        if (!dest.exists() && !dest.mkdirs()) {
            throw IllegalStateException("cannot create ${dest.absolutePath}")
        }
        val destPath = dest.canonicalPath
        val header = ByteArray(BLOCK)
        var pendingName: String? = null
        var pendingLink: String? = null
        val dirModes = ArrayList<Pair<File, Int>>()

        while (true) {
            if (!readFully(input, header, BLOCK)) break
            if (header.all { it.toInt() == 0 }) break

            var size = parseOctal(header, 124, 12)
            var name = readCString(header, 0, 100)
            val prefix = readCString(header, 345, 155)
            if (prefix.isNotEmpty()) name = "$prefix/$name"
            var linkName = readCString(header, 157, 100)
            val mode = (parseOctal(header, 100, 8).toInt() and 0x0FFF)
            val type = header[156].toInt().toChar()

            when (type) {
                'L' -> { // GNU long name
                    pendingName = readData(input, size).toString(Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                'K' -> { // GNU long link target
                    pendingLink = readData(input, size).toString(Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                'x', 'X' -> {
                    val pax = parsePax(readData(input, size))
                    pax["path"]?.let { pendingName = it }
                    pax["linkpath"]?.let { pendingLink = it }
                    continue
                }
                'g' -> {
                    skipData(input, size)
                    continue
                }
            }

            pendingName?.let { name = it; pendingName = null }
            pendingLink?.let { linkName = it; pendingLink = null }

            name = name.removePrefix("./")
            if (name.isEmpty() || name == ".") {
                skipData(input, size)
                continue
            }

            val out = File(dest, name)
            val canonical = out.canonicalPath
            if (canonical != destPath && !canonical.startsWith(destPath + File.separator)) {
                throw SecurityException("tar entry escapes destination: $name")
            }

            when (type) {
                '5' -> {
                    out.mkdirs()
                    dirModes.add(out to mode)
                    skipData(input, size)
                }
                '2' -> {
                    out.parentFile?.mkdirs()
                    out.delete()
                    Os.symlink(linkName, out.absolutePath)
                    skipData(input, size)
                }
                '1' -> {
                    out.parentFile?.mkdirs()
                    out.delete()
                    val target = File(dest, linkName.removePrefix("./"))
                    try {
                        Os.link(target.absolutePath, out.absolutePath)
                    } catch (e: Exception) {
                        target.copyTo(out, overwrite = true)
                    }
                    skipData(input, size)
                }
                '0', '\u0000', '7' -> {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos -> copyN(input, fos, size) }
                    try {
                        Os.chmod(out.absolutePath, mode and 0x01FF)
                    } catch (_: Exception) {
                        out.setExecutable(mode and 0x49 != 0, false)
                    }
                    skipPadding(input, size)
                }
                else -> skipData(input, size)
            }
        }

        // Directory modes are applied last: some directories are read-only (0555) and
        // applying their mode before their children would break extraction.
        for (i in dirModes.indices.reversed()) {
            val (dir, m) = dirModes[i]
            try {
                Os.chmod(dir.absolutePath, m)
            } catch (_: Exception) {
            }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun readData(input: InputStream, size: Long): ByteArray {
        if (size > Int.MAX_VALUE) throw IllegalStateException("tar entry too large: $size")
        val data = ByteArray(size.toInt())
        var off = 0
        while (off < data.size) {
            val n = input.read(data, off, data.size - off)
            if (n <= 0) throw IllegalStateException("unexpected end of tar stream")
            off += n
        }
        skipPadding(input, size)
        return data
    }

    private fun copyN(input: InputStream, out: FileOutputStream, size: Long) {
        var left = size
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val want = minOf(left, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n <= 0) throw IllegalStateException("unexpected end of tar stream")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skipData(input: InputStream, size: Long) {
        skipExact(input, size)
        skipPadding(input, size)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
        if (pad > 0) skipExact(input, pad.toLong())
    }

    private fun skipExact(input: InputStream, count: Long) {
        var left = count
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n <= 0) throw IllegalStateException("unexpected end of tar stream")
            left -= n
        }
    }

    private fun readCString(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val max = offset + length
        while (end < max && buf[end].toInt() != 0) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        var value = 0L
        var i = offset
        val end = offset + length
        while (i < end) {
            val c = buf[i].toInt() and 0xFF
            if (c == 0 || c == ' '.code) {
                if (value > 0) break
                i++
                continue
            }
            if (c < '0'.code || c > '7'.code) break
            value = value * 8 + (c - '0'.code)
            i++
        }
        return value
    }

    private fun parsePax(data: ByteArray): Map<String, String> {
        val result = HashMap<String, String>()
        var i = 0
        while (i < data.size) {
            var space = i
            while (space < data.size && data[space] != ' '.code.toByte()) space++
            if (space >= data.size) break
            val len = String(data, i, space - i, Charsets.US_ASCII).toIntOrNull() ?: break
            if (len <= 0 || i + len > data.size) break
            val bodyStart = space + 1
            val bodyEnd = i + len
            var end = bodyEnd
            if (end > bodyStart && data[end - 1] == '\n'.code.toByte()) end--
            val record = String(data, bodyStart, end - bodyStart, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq > 0) result[record.substring(0, eq)] = record.substring(eq + 1)
            i = bodyEnd
        }
        return result
    }
}
