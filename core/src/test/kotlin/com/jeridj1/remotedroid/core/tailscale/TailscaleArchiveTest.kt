package com.jeridj1.remotedroid.core.tailscale

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

class TailscaleArchiveTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun extractsOnlyTheWantedEntries() {
        val daemon = ByteArray(1500) { (it % 251).toByte() }
        val cli = ByteArray(700) { (it % 97).toByte() }
        val archive = gzip(
            tar(
                "tailscale_1.104.7_arm64/tailscaled" to daemon,
                "tailscale_1.104.7_arm64/systemd/tailscaled.service" to "[Unit]\n".toByteArray(),
                "tailscale_1.104.7_arm64/tailscale" to cli
            )
        )
        val destination = temporary.newFolder("out")

        val extracted = TailscaleArchive.extract(archive, setOf("tailscaled", "tailscale"), destination)

        assertEquals(setOf("tailscaled", "tailscale"), extracted.keys)
        assertArrayEquals(daemon, extracted.getValue("tailscaled").readBytes())
        assertArrayEquals(cli, extracted.getValue("tailscale").readBytes())
        assertEquals(listOf("tailscale", "tailscaled"), destination.list()!!.sorted())
    }

    @Test
    fun listsRegularEntriesOnly() {
        val archive = gzip(
            tar(
                "pkg/" to ByteArray(0),
                "pkg/tailscaled" to ByteArray(513),
                "pkg/tailscale" to ByteArray(1)
            )
        )

        val names = TailscaleArchive.entries(archive).map { it.path.substringAfterLast('/') }

        assertEquals(listOf("tailscaled", "tailscale"), names)
        assertEquals(513L, TailscaleArchive.entries(archive).first().size)
    }

    @Test
    fun readsTheUstarPrefixField() {
        val archive = gzip(tar("a-rather-long-directory-name/tailscaled" to ByteArray(3)))

        val entry = TailscaleArchive.entries(archive).single()

        assertEquals("a-rather-long-directory-name/tailscaled", entry.path)
    }

    @Test
    fun skipsPaddingAfterAGnuLongNameEntry() {
        val longName = "tailscale_1.104.7_arm64/" + "nested/".repeat(12) + "tailscaled"
        assertTrue("the name must be too long for a ustar field", longName.length > 100)
        val payload = ByteArray(700) { (it % 13).toByte() }
        val archive = gzip(tarWithLongName(longName, payload))

        val entry = TailscaleArchive.entries(archive).single()
        assertEquals(longName, entry.path)
        assertEquals(700L, entry.size)

        val extracted = TailscaleArchive.extract(archive, setOf("tailscaled"), temporary.newFolder())
        assertArrayEquals(payload, extracted.getValue("tailscaled").readBytes())
    }

    @Test
    fun honorsTheEntrySizeCap() {
        val archive = gzip(tar("pkg/tailscaled" to ByteArray(4096)))

        val failure = runCatching {
            TailscaleArchive.extract(archive, setOf("tailscaled"), temporary.newFolder(), maxEntryBytes = 1024)
        }.exceptionOrNull()

        assertTrue("expected an ArchiveException, got $failure", failure is TailscaleArchive.ArchiveException)
    }

    @Test
    fun failsOnATruncatedArchive() {
        val full = gzip(tar("pkg/tailscaled" to ByteArray(4096)))
        val truncated = File(temporary.newFolder(), "truncated.tgz")
        truncated.writeBytes(full.readBytes().copyOf(full.length().toInt() / 2))

        val failure = runCatching {
            TailscaleArchive.extract(truncated, setOf("tailscaled"), temporary.newFolder())
        }.exceptionOrNull()

        assertTrue("expected an ArchiveException, got $failure", failure != null)
    }

    @Test
    fun hashesAFileWithSha256() {
        val file = temporary.newFile("abc.txt").apply { writeText("abc") }

        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            TailscaleArchive.sha256Hex(file)
        )
    }

    @Test
    fun ignoresEntriesWithTheSameBaseNameTwice() {
        val first = ByteArray(32) { 1 }
        val archive = gzip(
            tar(
                "one/tailscaled" to first,
                "two/tailscaled" to ByteArray(32) { 2 }
            )
        )

        val extracted = TailscaleArchive.extract(archive, setOf("tailscaled"), temporary.newFolder())

        assertArrayEquals(first, extracted.getValue("tailscaled").readBytes())
        assertNull(extracted["tailscale"])
    }

    // ------------------------------------------------------------------ helpers

    private fun gzip(payload: ByteArray): File {
        val file = temporary.newFile("tailscale.tgz")
        GZIPOutputStream(file.outputStream()).use { it.write(payload) }
        return file
    }

    /** Minimal ustar writer; only what the reader is expected to understand. */
    private fun tar(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, data) in entries) {
            val directory = name.substringBeforeLast('/', "")
            if (directory.length > 100) error("prefix too long for this test writer")
            val type = if (name.endsWith('/')) '5' else '0'
            out.write(header(name.substringAfterLast('/'), directory, data.size.toLong(), type))
            out.write(data)
            out.write(ByteArray(padding(data.size)))
        }
        out.write(ByteArray(TailscaleArchive.BLOCK * 2))
        return out.toByteArray()
    }

    /**
     * A GNU long-name (`L`) meta entry followed by the real entry. The meta body is sized so
     * it needs block padding, which is exactly what a reader that forgets the padding trips on.
     */
    private fun tarWithLongName(name: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val longBody = (name + "\u0000").toByteArray(Charsets.UTF_8)
        require(longBody.size % TailscaleArchive.BLOCK != 0) { "padding would not be exercised" }
        out.write(header("././@LongLink", "", longBody.size.toLong(), 'L'))
        out.write(longBody)
        out.write(ByteArray(padding(longBody.size)))
        out.write(header(name.substringAfterLast('/'), "", data.size.toLong(), '0'))
        out.write(data)
        out.write(ByteArray(padding(data.size)))
        out.write(ByteArray(TailscaleArchive.BLOCK * 2))
        return out.toByteArray()
    }

    private fun padding(size: Int): Int =
        (TailscaleArchive.BLOCK - size % TailscaleArchive.BLOCK) % TailscaleArchive.BLOCK

    private fun header(name: String, directory: String, size: Long, type: Char): ByteArray {
        val header = ByteArray(TailscaleArchive.BLOCK)
        putText(header, 0, 100, name)
        putText(header, 345, 155, directory)
        putOctal(header, 100, 8, 0b110100100)   // 0644
        putOctal(header, 108, 8, 0)
        putOctal(header, 116, 8, 0)
        putOctal(header, 124, 12, size)
        putOctal(header, 136, 12, 0)
        header[156] = type.code.toByte()
        putText(header, 257, 6, "ustar")
        header[262] = '0'.code.toByte()
        header[263] = '0'.code.toByte()
        for (index in 148..155) header[index] = ' '.code.toByte()
        var sum = 0L
        for (byte in header) sum += byte.toLong() and 0xFF
        // Canonical checksum layout: six octal digits, NUL, space.
        putText(header, 148, 6, sum.toString(8).padStart(6, '0'))
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
    }

    private fun putText(target: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= length) { "$value does not fit in $length bytes" }
        System.arraycopy(bytes, 0, target, offset, bytes.size)
    }

    private fun putOctal(target: ByteArray, offset: Int, length: Int, value: Long) {
        val text = value.toString(8).padStart(length - 1, '0')
        putText(target, offset, length - 1, text)
        target[offset + length - 1] = 0
    }
}
