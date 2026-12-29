package com.nuvio.app.features.usenet

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.local_nzb_error_7z
import nuvio.composeapp.generated.resources.local_nzb_error_bad_root
import nuvio.composeapp.generated.resources.local_nzb_error_cannot_read
import nuvio.composeapp.generated.resources.local_nzb_error_empty
import nuvio.composeapp.generated.resources.local_nzb_error_gzip
import nuvio.composeapp.generated.resources.local_nzb_error_no_segments
import nuvio.composeapp.generated.resources.local_nzb_error_pdf
import nuvio.composeapp.generated.resources.local_nzb_error_rar
import nuvio.composeapp.generated.resources.local_nzb_error_too_large
import nuvio.composeapp.generated.resources.local_nzb_error_xml
import nuvio.composeapp.generated.resources.local_nzb_error_zip
import org.jetbrains.compose.resources.StringResource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalNzbDesktopTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleNzb(marker: String = "sample-1"): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <!DOCTYPE nzb PUBLIC "-//newzBin//DTD NZB 1.1//EN" "http://www.newzbin.com/DTD/nzb/nzb-1.1.dtd">
        <nzb xmlns="http://www.newzbin.com/DTD/2003/nzb">
            <file poster="user@example.com" date="1700000000" subject="Movie ($marker)">
                <groups><group>alt.binaries.test</group></groups>
                <segments>
                    <segment bytes="1024" number="1">$marker@example.com</segment>
                </segments>
            </file>
        </nzb>
    """.trimIndent()

    private fun gzipBytes(data: ByteArray): ByteArray = ByteArrayOutputStream().use { baos ->
        GZIPOutputStream(baos).use { gz -> gz.write(data) }
        baos.toByteArray()
    }

    private fun assertImportFailsWith(
        store: DesktopLocalNzbStore,
        file: File,
        expectedRes: StringResource,
        expectedArg: String? = null,
    ) {
        val result = store.importFromFile(file)
        assertTrue("Expected failure for ${file.name}", result.isFailure)
        val err = result.exceptionOrNull()
        assertTrue("Expected LocalNzbUserError, got ${err?.javaClass?.simpleName}", err is LocalNzbUserError)
        err as LocalNzbUserError
        assertEquals(expectedRes, err.messageRes)
        assertEquals(expectedArg, err.arg)
    }

    @Test
    fun importsValidNzbWithDoctypeAndDeduplicates() {
        val storeDir = tempFolder.newFolder("store1")
        val inputDir = tempFolder.newFolder("input1")
        val store = DesktopLocalNzbStore(storeDir)

        val bytes = sampleNzb("dup").toByteArray(StandardCharsets.UTF_8)
        val first = File(inputDir, "First.nzb").apply { writeBytes(bytes) }
        val second = File(inputDir, "Second.nzb").apply { writeBytes(bytes) }

        val e1 = store.importFromFile(first).getOrThrow()
        val e2 = store.importFromFile(second).getOrThrow()

        assertEquals(e1.id, e2.id)
        assertEquals(e1.fileName, e2.fileName)
        assertEquals(1, store.listRecent().size)
        assertTrue(store.resolveFile(e2).isFile)
    }

    @Test
    fun importsNzbGzAndDeduplicatesWithPlainNzb() {
        val storeDir = tempFolder.newFolder("store2")
        val inputDir = tempFolder.newFolder("input2")
        val store = DesktopLocalNzbStore(storeDir)

        val plainBytes = sampleNzb("gz-match").toByteArray(StandardCharsets.UTF_8)
        val gzFile = File(inputDir, "Release.nzb.gz").apply { writeBytes(gzipBytes(plainBytes)) }
        val plainFile = File(inputDir, "Release.nzb").apply { writeBytes(plainBytes) }

        val gzEntry = store.importFromFile(gzFile).getOrThrow()
        assertEquals("Release.nzb", gzEntry.displayName)
        assertArrayEquals(plainBytes, store.resolveFile(gzEntry).readBytes())

        val plainEntry = store.importFromFile(plainFile).getOrThrow()
        assertEquals(gzEntry.id, plainEntry.id)
        assertEquals(1, store.listRecent().size)
    }

    @Test
    fun rejectsInvalidFilesArchivesXmlAndGzipBomb() {
        val storeDir = tempFolder.newFolder("store3")
        val inputDir = tempFolder.newFolder("input3")
        val store = DesktopLocalNzbStore(storeDir)

        assertImportFailsWith(store, File(inputDir, "missing.nzb"), Res.string.local_nzb_error_cannot_read)

        val emptyFile = File(inputDir, "empty.nzb").apply { writeBytes(ByteArray(0)) }
        assertImportFailsWith(store, emptyFile, Res.string.local_nzb_error_empty)

        val zipFile = File(inputDir, "arch.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)) }
        assertImportFailsWith(store, zipFile, Res.string.local_nzb_error_zip)

        val rarFile = File(inputDir, "arch.rar").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A)) }
        assertImportFailsWith(store, rarFile, Res.string.local_nzb_error_rar)

        val sevenZFile = File(inputDir, "arch.7z").apply {
            writeBytes(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C))
        }
        assertImportFailsWith(store, sevenZFile, Res.string.local_nzb_error_7z)

        val pdfFile = File(inputDir, "doc.pdf").apply { writeBytes("%PDF-1.7".toByteArray()) }
        assertImportFailsWith(store, pdfFile, Res.string.local_nzb_error_pdf)

        val doubleGz = File(inputDir, "double.nzb.gz").apply {
            writeBytes(gzipBytes(gzipBytes(sampleNzb("nested").toByteArray())))
        }
        assertImportFailsWith(store, doubleGz, Res.string.local_nzb_error_gzip)

        val htmlFile = File(inputDir, "wrong-root.nzb").apply {
            writeText("<html><body>nope</body></html>", StandardCharsets.UTF_8)
        }
        assertImportFailsWith(store, htmlFile, Res.string.local_nzb_error_bad_root, expectedArg = "html")

        val brokenXml = File(inputDir, "broken.nzb").apply {
            writeText("<nzb><file>", StandardCharsets.UTF_8)
        }
        assertImportFailsWith(store, brokenXml, Res.string.local_nzb_error_xml)

        val noSegments = File(inputDir, "no-seg.nzb").apply {
            writeText("<nzb><file subject=\"a\"/></nzb>", StandardCharsets.UTF_8)
        }
        assertImportFailsWith(store, noSegments, Res.string.local_nzb_error_no_segments)

        val bombFile = File(inputDir, "bomb.nzb.gz")
        ByteArrayOutputStream().use { baos ->
            GZIPOutputStream(baos).use { gz ->
                val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
                repeat(51) { gz.write(chunk) }
            }
            bombFile.writeBytes(baos.toByteArray())
        }
        assertImportFailsWith(store, bombFile, Res.string.local_nzb_error_too_large)
        assertTrue(store.listRecent().isEmpty())
        assertTrue(storeDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())
    }

    @Test
    fun enforcesMaxEntriesAndRemovesFiles() {
        val storeDir = tempFolder.newFolder("store4")
        val inputDir = tempFolder.newFolder("input4")
        val store = DesktopLocalNzbStore(storeDir)

        var lastEntry: LocalNzbEntry? = null
        repeat(31) { idx ->
            val file = File(inputDir, "item-$idx.nzb").apply {
                writeText(sampleNzb("entry-$idx"), StandardCharsets.UTF_8)
            }
            lastEntry = store.importFromFile(file).getOrThrow()
        }

        val recent = store.listRecent()
        assertEquals(30, recent.size)
        val nzbFilesOnDisk = storeDir.listFiles { f -> f.isFile && f.name.endsWith(".nzb") }.orEmpty()
        assertEquals(30, nzbFilesOnDisk.size)

        val target = lastEntry!!
        store.remove(target)
        assertEquals(29, store.listRecent().size)
        assertFalse(store.resolveFile(target).exists())
    }

    @Test
    fun localServerServesExpectedTokenAndRejectsInvalidRequests() {
        val inputDir = tempFolder.newFolder("server-in")
        val payload = sampleNzb("http-test").toByteArray(StandardCharsets.UTF_8)
        val nzbFile = File(inputDir, "serve.nzb").apply { writeBytes(payload) }

        val server = DesktopLocalNzbServer(nzbFile)
        val uri = URI(server.url)
        try {
            val getConn = (uri.toURL().openConnection() as HttpURLConnection).apply { requestMethod = "GET" }
            assertEquals(200, getConn.responseCode)
            assertEquals("no-store", getConn.getHeaderField("Cache-Control"))
            assertArrayEquals(payload, getConn.inputStream.use { it.readBytes() })
            getConn.disconnect()

            val headConn = (uri.toURL().openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
            assertEquals(200, headConn.responseCode)
            assertEquals(payload.size.toString(), headConn.getHeaderField("Content-Length"))
            headConn.disconnect()

            val wrongUrl = URI("http://127.0.0.1:${uri.port}/wrong-token.nzb").toURL()
            val notFoundConn = (wrongUrl.openConnection() as HttpURLConnection).apply { requestMethod = "GET" }
            assertEquals(404, notFoundConn.responseCode)
            notFoundConn.disconnect()

            val postConn = (uri.toURL().openConnection() as HttpURLConnection).apply { requestMethod = "POST" }
            assertEquals(405, postConn.responseCode)
            postConn.disconnect()
        } finally {
            server.close()
        }

        val closedFailed = runCatching {
            (uri.toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 500
                readTimeout = 500
            }.responseCode
        }.isFailure
        assertTrue(closedFailed)
    }
}