package com.nuvio.app.features.usenet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.streams.StreamItem
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary
import java.awt.FileDialog
import java.awt.Frame
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilenameFilter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.local_nzb_error_7z
import nuvio.composeapp.generated.resources.local_nzb_error_bad_root
import nuvio.composeapp.generated.resources.local_nzb_error_cannot_read
import nuvio.composeapp.generated.resources.local_nzb_error_empty
import nuvio.composeapp.generated.resources.local_nzb_error_file_missing
import nuvio.composeapp.generated.resources.local_nzb_error_gzip
import nuvio.composeapp.generated.resources.local_nzb_error_import_failed
import nuvio.composeapp.generated.resources.local_nzb_error_no_provider
import nuvio.composeapp.generated.resources.local_nzb_error_no_root
import nuvio.composeapp.generated.resources.local_nzb_error_no_segments
import nuvio.composeapp.generated.resources.local_nzb_error_open_failed
import nuvio.composeapp.generated.resources.local_nzb_error_pdf
import nuvio.composeapp.generated.resources.local_nzb_error_player_unavailable
import nuvio.composeapp.generated.resources.local_nzb_error_rar
import nuvio.composeapp.generated.resources.local_nzb_error_too_large
import nuvio.composeapp.generated.resources.local_nzb_error_xml
import nuvio.composeapp.generated.resources.local_nzb_error_zip
import nuvio.composeapp.generated.resources.local_nzb_open_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal actual object LocalNzbPlatform {
    actual val isSupported: Boolean
        get() = DesktopUsenetEngineBinary.isAvailable
}

internal class LocalNzbUserError(val messageRes: StringResource, val arg: String? = null) : Exception()

private suspend fun Throwable.toLocalNzbMessage(fallback: StringResource): String = when (this) {
    is LocalNzbUserError -> if (arg != null) getString(messageRes, arg) else getString(messageRes)
    else -> message?.takeIf { it.isNotBlank() } ?: getString(fallback)
}

@Composable
internal actual fun rememberLocalNzbController(): LocalNzbController {
    val scope = rememberCoroutineScope()
    val store = remember { DesktopLocalNzbStore() }

    var entries by remember { mutableStateOf(store.listRecent()) }
    var isLoading by remember { mutableStateOf(false) }
    var isPicking by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    suspend fun playFileLocked(displayName: String, file: File, servers: List<String>) {
        var server: DesktopLocalNzbServer? = null
        var localUrl: String? = null
        try {
            server = withContext(Dispatchers.IO) { DesktopLocalNzbServer(file) }
            localUrl = server.url
            LocalNzbBridge.registerLocalUrl(localUrl)
            val stream = StreamItem(
                name = displayName,
                title = displayName,
                addonName = LOCAL_NZB_ADDON_NAME,
                addonId = LOCAL_NZB_ADDON_ID,
                nzbUrl = localUrl,
                nzbServers = servers,
            )
            val resolved = UsenetPlayback.prepare(stream, season = null, episode = null)
            val opener = LocalNzbBridge.onLaunchPlayer
            if (opener != null) {
                opener(displayName, resolved)
            } else {
                UsenetPlayback.release(resolved.url)
                errorMessage = getString(Res.string.local_nzb_error_player_unavailable)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            errorMessage = runCatching { UsenetPlayback.failureMessage(err) }
                .getOrElse { err.toLocalNzbMessage(Res.string.local_nzb_error_open_failed) }
        } finally {
            localUrl?.let(LocalNzbBridge::unregisterLocalUrl)
            server?.close()
        }
    }

    return remember(entries, isLoading, isPicking, errorMessage) {
        object : LocalNzbController {
            override val entries: List<LocalNzbEntry> = entries
            override val isLoading: Boolean = isLoading
            override val errorMessage: String? = errorMessage

            override fun openPicker() {
                if (isLoading || isPicking) return
                scope.launch {
                    if (!LocalNzbPlatform.isSupported) {
                        errorMessage = getString(Res.string.local_nzb_error_open_failed)
                        return@launch
                    }
                    isPicking = true
                    errorMessage = null
                    try {
                        val dialogTitle = getString(Res.string.local_nzb_open_title)
                        val selected = pickWindowsNzbFile(dialogTitle) ?: return@launch
                        isLoading = true
                        val result = withContext(Dispatchers.IO) { store.importFromFile(selected) }
                        val entry = result.getOrElse { err ->
                            errorMessage = err.toLocalNzbMessage(Res.string.local_nzb_error_import_failed)
                            return@launch
                        }
                        entries = store.listRecent()
                        val servers = UsenetRepository.sources().servers()
                        if (servers.isEmpty()) {
                            errorMessage = getString(Res.string.local_nzb_error_no_provider)
                            return@launch
                        }
                        playFileLocked(entry.displayName, store.resolveFile(entry), servers)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        errorMessage = err.toLocalNzbMessage(Res.string.local_nzb_error_import_failed)
                    } finally {
                        isPicking = false
                        isLoading = false
                    }
                }
            }

            override fun play(entry: LocalNzbEntry) {
                if (isLoading || isPicking) return
                scope.launch {
                    if (!LocalNzbPlatform.isSupported) {
                        errorMessage = getString(Res.string.local_nzb_error_open_failed)
                        return@launch
                    }
                    isLoading = true
                    errorMessage = null
                    try {
                        val file = store.resolveFile(entry)
                        if (!file.isFile) {
                            entries = store.listRecent()
                            errorMessage = getString(Res.string.local_nzb_error_file_missing)
                            return@launch
                        }
                        val servers = UsenetRepository.sources().servers()
                        if (servers.isEmpty()) {
                            errorMessage = getString(Res.string.local_nzb_error_no_provider)
                            return@launch
                        }
                        store.touch(entry)
                        entries = store.listRecent()
                        playFileLocked(entry.displayName, file, servers)
                    } finally {
                        isLoading = false
                    }
                }
            }

            override fun remove(entry: LocalNzbEntry) {
                store.remove(entry)
                entries = store.listRecent()
            }
        }
    }
}

private suspend fun pickWindowsNzbFile(dialogTitle: String): File? {
    if (!Platform.isWindows()) {
        return withContext(Dispatchers.IO) { pickAwtFallbackBlocking(dialogTitle) }
    }
    val ownerHwnd = withContext(Dispatchers.Main) {
        val activeFrame = Frame.getFrames().firstOrNull { it.isShowing }
        activeFrame?.let { runCatching { Native.getWindowPointer(it) }.getOrNull() }
    }
    return suspendCancellableCoroutine { cont ->
        thread(isDaemon = true, name = "local-nzb-win-picker") {
            val result = runCatching { openModernWindowsNzbDialog(ownerHwnd, dialogTitle) }
            if (result.isSuccess) {
                cont.resume(result.getOrNull())
            } else {
                runCatching { pickAwtFallbackBlocking(dialogTitle) }
                    .onSuccess { cont.resume(it) }
                    .onFailure { cont.resume(null) }
            }
        }
    }
}

private fun pickAwtFallbackBlocking(dialogTitle: String): File? {
    val activeFrame = Frame.getFrames().firstOrNull { it.isShowing }
    val dialog = FileDialog(activeFrame, dialogTitle, FileDialog.LOAD).apply {
        file = "*.nzb;*.nzb.gz"
        filenameFilter = FilenameFilter { _, name ->
            val lower = name.lowercase(Locale.ROOT)
            lower.endsWith(".nzb") || lower.endsWith(".nzb.gz")
        }
        isVisible = true
    }
    val dir = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(dir, name).takeIf { it.isFile }
}

@Structure.FieldOrder(
    "lStructSize",
    "hwndOwner",
    "hInstance",
    "lpstrFilter",
    "lpstrCustomFilter",
    "nMaxCustFilter",
    "nFilterIndex",
    "lpstrFile",
    "nMaxFile",
    "lpstrFileTitle",
    "nMaxFileTitle",
    "lpstrInitialDir",
    "lpstrTitle",
    "Flags",
    "nFileOffset",
    "nFileExtension",
    "lpstrDefExt",
    "lCustData",
    "lpfnHook",
    "lpTemplateName",
    "pvReserved",
    "dwReserved",
    "FlagsEx",
)
internal class OpenFileNameW : Structure() {
    @JvmField var lStructSize: Int = 0
    @JvmField var hwndOwner: Pointer? = null
    @JvmField var hInstance: Pointer? = null
    @JvmField var lpstrFilter: Pointer? = null
    @JvmField var lpstrCustomFilter: Pointer? = null
    @JvmField var nMaxCustFilter: Int = 0
    @JvmField var nFilterIndex: Int = 0
    @JvmField var lpstrFile: Pointer? = null
    @JvmField var nMaxFile: Int = 0
    @JvmField var lpstrFileTitle: Pointer? = null
    @JvmField var nMaxFileTitle: Int = 0
    @JvmField var lpstrInitialDir: Pointer? = null
    @JvmField var lpstrTitle: Pointer? = null
    @JvmField var Flags: Int = 0
    @JvmField var nFileOffset: Short = 0
    @JvmField var nFileExtension: Short = 0
    @JvmField var lpstrDefExt: Pointer? = null
    @JvmField var lCustData: Pointer? = null
    @JvmField var lpfnHook: Pointer? = null
    @JvmField var lpTemplateName: Pointer? = null
    @JvmField var pvReserved: Pointer? = null
    @JvmField var dwReserved: Int = 0
    @JvmField var FlagsEx: Int = 0
}

private interface ComDlg32 : StdCallLibrary {
    fun GetOpenFileNameW(lpofn: OpenFileNameW): Boolean
    fun CommDlgExtendedError(): Int

    companion object {
        val INSTANCE: ComDlg32 = Native.load("comdlg32", ComDlg32::class.java)
    }
}

private fun openModernWindowsNzbDialog(ownerHwnd: Pointer?, dialogTitle: String): File? {
    val filterChars = "NZB (*.nzb, *.nzb.gz)\u0000*.nzb;*.gz\u0000*.*\u0000*.*\u0000\u0000".toCharArray()
    val filterMem = Memory(filterChars.size * 2L).apply { write(0L, filterChars, 0, filterChars.size) }

    val titleChars = (dialogTitle + "\u0000").toCharArray()
    val titleMem = Memory(titleChars.size * 2L).apply { write(0L, titleChars, 0, titleChars.size) }

    val defExtChars = "nzb\u0000".toCharArray()
    val defExtMem = Memory(defExtChars.size * 2L).apply { write(0L, defExtChars, 0, defExtChars.size) }

    val maxChars = 4096
    val fileBuf = Memory(maxChars * 2L).apply { clear() }

    val ofn = OpenFileNameW().apply {
        lStructSize = size()
        hwndOwner = ownerHwnd
        lpstrFilter = filterMem
        nFilterIndex = 1
        lpstrFile = fileBuf
        nMaxFile = maxChars
        lpstrTitle = titleMem
        lpstrDefExt = defExtMem
        // OFN_EXPLORER | OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR (ohne OFN_ENABLEHOOK -> moderner Win11-Explorer)
        Flags = 0x00080000 or 0x00001000 or 0x00000800 or 0x00000008
    }

    val ok = ComDlg32.INSTANCE.GetOpenFileNameW(ofn)
    val selectedPath = if (ok) fileBuf.getWideString(0L) else null
    if (!ok) {
        val err = ComDlg32.INSTANCE.CommDlgExtendedError()
        if (err != 0) error("CommDlgExtendedError=$err")
        return null
    }
    check(filterMem.size() > 0 && titleMem.size() > 0 && defExtMem.size() > 0)
    return selectedPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
}

internal class DesktopLocalNzbServer(private val nzbFile: File) : Closeable {
    private val running = AtomicBoolean(true)
    private val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val expectedPath = "/$token.nzb"
    private val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))

    val url: String
        get() = "http://127.0.0.1:${serverSocket.localPort}$expectedPath"

    init {
        thread(isDaemon = true, name = "local-nzb-http") {
            while (running.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true, name = "local-nzb-conn") { handleClient(socket) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return

                val method = parts[0]
                val path = parts[1].substringBefore('?')
                val out = s.getOutputStream()

                if (method != "GET" && method != "HEAD") {
                    writeStatus(out, "405 Method Not Allowed")
                    return
                }
                val matches = MessageDigest.isEqual(
                    path.toByteArray(StandardCharsets.UTF_8),
                    expectedPath.toByteArray(StandardCharsets.UTF_8),
                )
                if (!matches || !nzbFile.isFile) {
                    writeStatus(out, "404 Not Found")
                    return
                }
                val fileLength = nzbFile.length()
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/x-nzb\r\n")
                    append("Content-Length: $fileLength\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(StandardCharsets.US_ASCII))
                if (method == "GET") {
                    FileInputStream(nzbFile).use { input ->
                        input.copyTo(out, bufferSize = STREAM_BUFFER_BYTES)
                    }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Client closed early or timed out.
        } catch (_: SecurityException) {
            // File became unavailable mid-response.
        }
    }

    private fun writeStatus(out: OutputStream, status: String) {
        val body = "$status\n".toByteArray(StandardCharsets.US_ASCII)
        val header = "HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    override fun close() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket.close() }
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 32 * 1024
    }
}

@Serializable
private data class StoredLocalNzbEntry(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val lastOpenedAt: Long,
)

internal class DesktopLocalNzbStore(
    private val dir: File = DesktopStorage.rootDir.resolve("local_nzbs").toFile(),
) {
    private val lock = Any()
    private val indexFile: File
    private val json = Json { ignoreUnknownKeys = true }

    init {
        dir.mkdirs()
        indexFile = File(dir, "entries.json")
    }

    companion object {
        private const val MAX_BYTES = 50L * 1024L * 1024L
        private const val MAX_TOTAL_BYTES = 150L * 1024L * 1024L
        private const val MAX_ENTRIES = 30
        private const val STALE_TEMP_MS = 10L * 60L * 1000L

        private val MAGIC_GZIP = byteArrayOf(0x1F, 0x8B.toByte())
        private val MAGIC_ZIP = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        private val MAGIC_ZIP_EMPTY = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
        private val MAGIC_RAR = byteArrayOf(0x52, 0x61, 0x72, 0x21)
        private val MAGIC_7Z = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        private val MAGIC_PDF = byteArrayOf(0x25, 0x50, 0x44, 0x46)
    }

    fun listRecent(): List<LocalNzbEntry> = synchronized(lock) {
        if (!indexFile.isFile) return emptyList()
        val raw = runCatching { indexFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyList()
        val stored = runCatching { json.decodeFromString<List<StoredLocalNzbEntry>>(raw) }.getOrNull()
            ?: return emptyList()
        return stored
            .map {
                LocalNzbEntry(
                    id = it.id,
                    displayName = it.displayName,
                    fileName = File(it.fileName).name,
                    sizeBytes = it.sizeBytes,
                    lastOpenedAt = it.lastOpenedAt,
                )
            }
            .filter { it.id.isNotBlank() && it.fileName.isNotBlank() && resolveFile(it).isFile }
            .sortedByDescending { it.lastOpenedAt }
    }

    fun importFromFile(sourceFile: File): Result<LocalNzbEntry> = runCatching {
        if (!sourceFile.isFile) throw LocalNzbUserError(Res.string.local_nzb_error_cannot_read)
        val compressedSize = sourceFile.length()
        if (compressedSize <= 0L) throw LocalNzbUserError(Res.string.local_nzb_error_empty)
        if (compressedSize > MAX_BYTES) throw LocalNzbUserError(Res.string.local_nzb_error_too_large)

        val probe = ByteArray(16)
        val probeLen = FileInputStream(sourceFile).use { it.read(probe) }
        if (probeLen <= 0) throw LocalNzbUserError(Res.string.local_nzb_error_empty)
        val isGzip = probe.startsWith(MAGIC_GZIP, probeLen)

        val tempFile = File(dir, "import-${System.nanoTime()}.tmp")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val head = ByteArray(16)
            var headLen = 0

            val rawStream = FileInputStream(sourceFile)
            val inputStream: InputStream = if (isGzip) {
                try {
                    GZIPInputStream(BufferedInputStream(rawStream, 32 * 1024))
                } catch (_: IOException) {
                    runCatching { rawStream.close() }
                    throw LocalNzbUserError(Res.string.local_nzb_error_xml)
                }
            } else {
                rawStream
            }

            try {
                inputStream.use { stream ->
                    FileOutputStream(tempFile).use { out ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                            if (totalBytes > MAX_BYTES) {
                                throw LocalNzbUserError(Res.string.local_nzb_error_too_large)
                            }
                            if (headLen < head.size) {
                                val toCopy = minOf(read, head.size - headLen)
                                System.arraycopy(buffer, 0, head, headLen, toCopy)
                                headLen += toCopy
                            }
                            digest.update(buffer, 0, read)
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
            } catch (e: LocalNzbUserError) {
                throw e
            } catch (_: ZipException) {
                throw LocalNzbUserError(Res.string.local_nzb_error_xml)
            } catch (_: EOFException) {
                throw LocalNzbUserError(Res.string.local_nzb_error_xml)
            }

            if (totalBytes <= 0L) throw LocalNzbUserError(Res.string.local_nzb_error_empty)
            checkUnsupportedFormat(head, headLen)
            validateNzbXml(tempFile)

            val id = digest.digest().take(12).joinToString("") { "%02x".format(it) }
            val fileName = "$id.nzb"
            val target = File(dir, fileName)
            val displayName = sourceFile.name.let { rawName ->
                if (rawName.lowercase(Locale.ROOT).endsWith(".nzb.gz")) rawName.dropLast(3) else rawName
            }.ifBlank { fileName }

            synchronized(lock) {
                if (target.isFile) {
                    tempFile.delete()
                } else {
                    moveAtomically(tempFile, target)
                }
                val entry = LocalNzbEntry(
                    id = id,
                    displayName = displayName,
                    fileName = fileName,
                    sizeBytes = target.length(),
                    lastOpenedAt = System.currentTimeMillis(),
                )
                upsertLocked(entry)
                entry
            }
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun touch(entry: LocalNzbEntry) = synchronized(lock) {
        upsertLocked(entry.copy(lastOpenedAt = System.currentTimeMillis()))
    }

    fun remove(entry: LocalNzbEntry) = synchronized(lock) {
        resolveFile(entry).delete()
        val remaining = listRecent().filterNot { it.id == entry.id }
        saveLocked(remaining)
        cleanupOrphansLocked(remaining.map { it.fileName }.toSet())
    }

    fun resolveFile(entry: LocalNzbEntry): File = File(dir, File(entry.fileName).name)

    private fun checkUnsupportedFormat(head: ByteArray, length: Int) {
        when {
            head.startsWith(MAGIC_GZIP, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_gzip)
            head.startsWith(MAGIC_ZIP, length) || head.startsWith(MAGIC_ZIP_EMPTY, length) ->
                throw LocalNzbUserError(Res.string.local_nzb_error_zip)
            head.startsWith(MAGIC_RAR, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_rar)
            head.startsWith(MAGIC_7Z, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_7z)
            head.startsWith(MAGIC_PDF, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_pdf)
        }
    }

    private fun validateNzbXml(file: File) {
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }

        var sawRoot = false
        var hasFile = false
        var hasSegment = false

        val handler = object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                InputSource(StringReader(""))

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = localName?.takeIf { it.isNotBlank() } ?: qName.orEmpty().substringAfter(':')
                if (!sawRoot) {
                    sawRoot = true
                    if (!tag.equals("nzb", ignoreCase = true)) {
                        throw SAXException("INVALID_ROOT:$tag")
                    }
                } else if (tag.equals("file", ignoreCase = true)) {
                    hasFile = true
                } else if (tag.equals("segment", ignoreCase = true)) {
                    hasSegment = true
                }
            }
        }

        try {
            val reader = factory.newSAXParser().xmlReader.apply {
                entityResolver = EntityResolver { _, _ -> InputSource(StringReader("")) }
                contentHandler = handler
                errorHandler = handler
            }
            BufferedInputStream(FileInputStream(file), 32 * 1024).use { stream ->
                reader.parse(InputSource(stream))
            }
        } catch (e: SAXException) {
            val msg = e.message.orEmpty()
            if (msg.startsWith("INVALID_ROOT:")) {
                throw LocalNzbUserError(Res.string.local_nzb_error_bad_root, msg.removePrefix("INVALID_ROOT:"))
            }
            throw LocalNzbUserError(Res.string.local_nzb_error_xml)
        }

        if (!sawRoot) throw LocalNzbUserError(Res.string.local_nzb_error_no_root)
        if (!hasFile || !hasSegment) throw LocalNzbUserError(Res.string.local_nzb_error_no_segments)
    }

    private fun moveAtomically(tempFile: File, target: File) {
        try {
            Files.move(tempFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tempFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun upsertLocked(entry: LocalNzbEntry) {
        val sorted = (listOf(entry) + listRecent().filterNot { it.id == entry.id })
            .sortedByDescending { it.lastOpenedAt }
        val kept = mutableListOf<LocalNzbEntry>()
        var totalBytes = 0L

        for (item in sorted) {
            val withinCount = kept.size < MAX_ENTRIES
            val withinBudget = totalBytes + item.sizeBytes <= MAX_TOTAL_BYTES
            if (kept.isEmpty() || (withinCount && withinBudget)) {
                kept += item
                totalBytes += item.sizeBytes
            } else {
                resolveFile(item).delete()
            }
        }
        saveLocked(kept)
        cleanupOrphansLocked(kept.map { it.fileName }.toSet())
    }

    private fun cleanupOrphansLocked(keptFileNames: Set<String>) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { file ->
            when {
                file.name.endsWith(".nzb") && file.name !in keptFileNames -> file.delete()
                file.name.endsWith(".tmp") && now - file.lastModified() > STALE_TEMP_MS -> file.delete()
            }
        }
    }

    private fun saveLocked(entries: List<LocalNzbEntry>) {
        val encoded = json.encodeToString(
            entries.map {
                StoredLocalNzbEntry(
                    id = it.id,
                    displayName = it.displayName,
                    fileName = it.fileName,
                    sizeBytes = it.sizeBytes,
                    lastOpenedAt = it.lastOpenedAt,
                )
            },
        )
        val tmp = File(dir, "entries-${System.nanoTime()}.tmp")
        try {
            tmp.writeText(encoded, StandardCharsets.UTF_8)
            moveAtomically(tmp, indexFile)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray, length: Int): Boolean {
        if (length < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }
}