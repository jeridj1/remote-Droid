package com.jeridj1.remotedroid.core.tailscale

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Reader for the `tar.gz` archives Tailscale publishes at `pkgs.tailscale.com`.
 *
 * The device app has to turn one downloaded archive into two executable files with no help
 * from the platform (Android ships no `tar`), so this is deliberately small: it walks the
 * tar stream, understands the ustar name/prefix split plus GNU/PAX long names, and copies
 * only the entries it was asked for. Everything is streamed and capped, so a truncated or
 * hostile archive fails with an [ArchiveException] instead of filling the phone.
 */
object TailscaleArchive {

    const val BLOCK = 512
    const val MAX_ENTRY_BYTES = 96L * 1024 * 1024

    class ArchiveException(message: String) : Exception(message)

    data class Entry(val path: String, val size: Long)

    /** Lowercase hex SHA-256 of a whole file, streamed. */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    }

    /** Regular-file entries in the archive, without extracting anything. */
    fun entries(archive: File): List<Entry> {
        val found = mutableListOf<Entry>()
        open(archive).use { reader ->
            while (true) {
                val header = reader.next() ?: break
                if (header.regular) found += Entry(header.path, header.size)
            }
        }
        return found
    }

    /**
     * Extracts the regular-file entries whose base name is in [wanted] into [destination],
     * keyed by base name. Entries are written as `<destination>/<base name>`, never at a path
     * taken from the archive, so a crafted `../` name cannot escape.
     */
    fun extract(
        archive: File,
        wanted: Set<String>,
        destination: File,
        maxEntryBytes: Long = MAX_ENTRY_BYTES
    ): Map<String, File> {
        require(wanted.isNotEmpty()) { "nothing to extract" }
        val extracted = mutableMapOf<String, File>()
        open(archive).use { reader ->
            while (true) {
                val header = reader.next() ?: break
                val base = header.path.substringAfterLast('/')
                if (!header.regular || base !in wanted || base in extracted) continue
                if (header.size > maxEntryBytes) {
                    throw ArchiveException("${header.path} is ${header.size} bytes, over the cap")
                }
                destination.mkdirs()
                val target = File(destination, base)
                FileOutputStream(target).use { output -> reader.copyTo(output) }
                extracted[base] = target
            }
        }
        return extracted
    }

    private fun open(archive: File): Reader =
        Reader(GZIPInputStream(BufferedInputStream(FileInputStream(archive), 128 * 1024)))

    private class Header(val path: String, val size: Long, val regular: Boolean)

    /** Sequential tar reader; [next] consumes the previous entry's body and padding. */
    private class Reader(private val input: InputStream) : AutoCloseable {

        private val block = ByteArray(BLOCK)
        private var remaining = 0L
        private var entrySize = 0L
        private var pendingLongName: String? = null
        private var pendingPaxPath: String? = null

        fun next(): Header? {
            finishEntry()
            while (true) {
                if (!readBlock()) return null
                if (block.all { it == 0.toByte() }) return null
                verifyChecksum()

                val size = numberAt(124, 12)
                val type = block[156].toInt().toChar()
                var name = textAt(0, 100)
                val prefix = textAt(345, 155)
                if (prefix.isNotEmpty()) name = "$prefix/$name"

                when (type) {
                    // GNU long name and PAX extended headers are meta entries: read them,
                    // skip their block padding, then keep looking for the real entry. Without
                    // the padding skip the next header is read from the wrong offset and the
                    // whole archive looks corrupt.
                    'L' -> {
                        pendingLongName = readString(size).trimEnd('\u0000')
                        finishEntry()
                        continue
                    }
                    'x' -> {
                        pendingPaxPath = paxPath(readString(size))
                        finishEntry()
                        continue
                    }
                    'g' -> {
                        readString(size)
                        finishEntry()
                        continue
                    }
                }

                pendingLongName?.let { name = it; pendingLongName = null }
                pendingPaxPath?.let { name = it; pendingPaxPath = null }

                entrySize = size
                remaining = size
                return Header(name, size, type == '0' || type == '\u0000' || type == '7')
            }
        }

        fun copyTo(output: OutputStream) {
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                val wanted = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, wanted)
                if (read < 0) throw ArchiveException("archive ended inside an entry")
                output.write(buffer, 0, read)
                remaining -= read
            }
        }

        override fun close() {
            input.close()
        }

        private fun finishEntry() {
            if (remaining > 0) {
                skip(remaining)
                remaining = 0
            }
            val padding = ((BLOCK - (entrySize % BLOCK)) % BLOCK).toInt()
            if (padding > 0) skip(padding.toLong())
            entrySize = 0
        }

        private fun readBlock(): Boolean {
            var offset = 0
            while (offset < BLOCK) {
                val read = input.read(block, offset, BLOCK - offset)
                if (read < 0) {
                    if (offset == 0) return false
                    throw ArchiveException("archive ended in the middle of a header")
                }
                offset += read
            }
            return true
        }

        private fun readString(size: Long): String {
            if (size > 4L * 1024 * 1024) throw ArchiveException("metadata entry is $size bytes")
            entrySize = size
            remaining = size
            val out = java.io.ByteArrayOutputStream(size.toInt())
            copyTo(out)
            return out.toString(Charsets.UTF_8.name())
        }

        private fun skip(count: Long) {
            var left = count
            val scratch = ByteArray(8 * 1024)
            while (left > 0) {
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
                if (read < 0) throw ArchiveException("archive ended inside an entry")
                left -= read
            }
        }

        private fun verifyChecksum() {
            val recorded = numberAt(148, 8)
            var sum = 0L
            for (index in block.indices) {
                sum += if (index in 148..155) ' '.code.toLong() else (block[index].toLong() and 0xFF)
            }
            if (recorded != sum) {
                throw ArchiveException("bad header checksum: recorded $recorded, computed $sum")
            }
        }

        private fun textAt(offset: Int, length: Int): String {
            var end = offset
            while (end < offset + length && block[end] != 0.toByte()) end++
            return String(block, offset, end - offset, Charsets.UTF_8)
        }

        /** Octal, or base-256 for values that do not fit (tar's large-size encoding). */
        private fun numberAt(offset: Int, length: Int): Long {
            if (block[offset].toInt() and 0x80 != 0) {
                var value = (block[offset].toLong() and 0x7F)
                for (index in offset + 1 until offset + length) {
                    value = (value shl 8) or (block[index].toLong() and 0xFF)
                }
                return value
            }
            val text = textAt(offset, length).trim()
            if (text.isEmpty()) return 0
            return text.toLongOrNull(8) ?: throw ArchiveException("bad octal field '$text'")
        }

        private fun paxPath(payload: String): String? =
            payload.lineSequence().mapNotNull { line ->
                val record = line.substringAfter(' ', "")
                if (record.startsWith("path=")) record.removePrefix("path=") else null
            }.firstOrNull()
    }
}
