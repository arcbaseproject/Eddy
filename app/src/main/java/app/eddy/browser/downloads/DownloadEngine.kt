package app.eddy.browser.downloads

import app.eddy.browser.R
import app.eddy.browser.util.str
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.http.HttpEngine
import android.os.Build
import android.os.Environment
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import android.util.Base64
import androidx.annotation.RequiresExtension
import app.eddy.browser.data.database.DownloadDao
import app.eddy.browser.data.database.DownloadEntity
import app.eddy.browser.data.database.DownloadStatus
import app.eddy.browser.data.models.DownloadLocation
import app.eddy.browser.data.models.Settings
import app.eddy.browser.network.SecureDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

class DownloadRequest(
    val url: String,
    val userAgent: String,
    val referer: String,
    val contentDisposition: String,
    val mimeType: String,
    val contentLength: Long,
    val incognito: Boolean = false,
    /** Cookie header for [url], taken from the tab's own jar. Incognito has a separate one. */
    val cookie: String = "",
    val second: Boolean = false,
)

/** Momentary progress that is too chatty to write to the database. */
data class LiveProgress(val downloaded: Long, val total: Long, val bytesPerSecond: Long)

/**
 * Resumable HTTP downloader. Data is streamed to a private ".part" file (so pause/resume works with
 * Range requests) and published to the public Downloads collection through MediaStore when complete.
 */
class DownloadEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dao: DownloadDao,
    private val settings: () -> Settings,
    /** Cookie header for a URL from the normal or second account jar, so a download resumed after a restart still signs in. */
    private val profileCookie: (url: String, second: Boolean) -> String = { _, _ -> "" },
) {
    private val partDir = File(context.filesDir, "downloads").apply { mkdirs() }
    private class Transfer(val job: Job, val settled: CompletableDeferred<Unit> = CompletableDeferred())
    private val jobs = ConcurrentHashMap<Long, Transfer>()
    private val intents = ConcurrentHashMap<Long, DownloadStatus>()
    private val privateDownloads = Mutex()
    /** id -> (host the cookie was read for, Cookie header). Never sent to a different host. */
    private val cookies = ConcurrentHashMap<Long, Pair<String, String>>()
    private val slots = Semaphore(MAX_PARALLEL)
    @get:RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
    private var httpEngine: HttpEngine? = null
        // HttpEngine reads the proxy only when built, so one from before Secure DNS was turned on would bypass it.
        @Synchronized get() {
            if (field == null || SecureDns.active && !engineUsesRelay) {
                engineUsesRelay = SecureDns.active
                field = HttpEngine.Builder(context).build()
            }
            return field
        }
    private var engineUsesRelay = false

    private val _live = MutableStateFlow<Map<Long, LiveProgress>>(emptyMap())
    val live: StateFlow<Map<Long, LiveProgress>> = _live

    private val _active = MutableStateFlow(0)
    /** Number of downloads currently running or waiting for a slot. */
    val active: StateFlow<Int> = _active

    private val _events = MutableSharedFlow<DownloadEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<DownloadEvent> = _events

    init {
        scope.launch { dao.pauseInterrupted() }
    }

    suspend fun enqueue(request: DownloadRequest, sessionOpen: () -> Boolean = { true }): Long =
        withPrivateSession(request.incognito, sessionOpen) {
            if (request.url.startsWith("data:", ignoreCase = true)) return@withPrivateSession saveDataUri(request)
            val name = sanitize(DownloadNames.forDownload(request.url, request.contentDisposition, request.mimeType))
            val id = dao.insert(
                DownloadEntity(
                    url = request.url, fileName = name, mimeType = DownloadNames.typeFor(name, request.mimeType),
                    totalBytes = request.contentLength, userAgent = request.userAgent, referer = request.referer,
                    incognito = request.incognito, second = request.second,
                ),
            )
            if (request.cookie.isNotEmpty()) cookies[id] = hostOf(request.url) to request.cookie
            start(id)
            id
        }

    private suspend fun <T> withPrivateSession(incognito: Boolean, sessionOpen: () -> Boolean, block: suspend () -> T): T =
        if (incognito) privateDownloads.withLock {
            if (!sessionOpen()) throw CancellationException("Private session ended")
            block()
        } else block()

    fun pause(id: Long) {
        intents[id] = DownloadStatus.PAUSED
        jobs[id]?.job?.cancel(CancellationException("paused"))
    }

    fun resume(id: Long) {
        val transfer = jobs[id]
        if (transfer == null) start(id) else scope.launch {
            transfer.settled.await()
            privateDownloads.withLock {
                val status = dao.get(id)?.status
                if (status == DownloadStatus.PAUSED || status == DownloadStatus.FAILED) start(id)
            }
        }
    }

    fun retry(id: Long) = resume(id)

    fun cancel(id: Long) {
        intents[id] = DownloadStatus.CANCELED
        val job = jobs[id]?.job
        if (job != null) job.cancel(CancellationException("canceled")) else scope.launch { finishCanceled(id) }
    }

    fun delete(id: Long, deleteFile: Boolean) { scope.launch { deleteNow(id, deleteFile) } }

    /** An incognito session that ends takes its downloads with it; the saved files themselves stay. */
    suspend fun clearIncognito() = privateDownloads.withLock {
        dao.incognitoIds().forEach { deleteNow(it, deleteFile = false) }
    }

    private suspend fun deleteNow(id: Long, deleteFile: Boolean) {
        jobs[id]?.let {
            intents[id] = DownloadStatus.CANCELED
            it.job.cancel()
            it.settled.await()
        }
        val d = dao.get(id)
        if (d != null && deleteFile && d.contentUri.isNotEmpty()) {
            runCatching { context.contentResolver.delete(Uri.parse(d.contentUri), null, null) }
        }
        File(partDir, "$id.part").delete()
        cookies.remove(id)
        dao.delete(id)
    }

    /** Drops finished entries together with the partial file and cookie a failed one kept for retrying. */
    suspend fun clearFinishedNow() { dao.finishedIds().forEach { deleteNow(it, deleteFile = false) } }

    fun clearFinished() { scope.launch { clearFinishedNow() } }

    /** The system ran out of background time: stop every transfer where it is, so each can resume later. */
    fun pauseAll() { jobs.keys.forEach(::pause) }

    private fun start(id: Long) {
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            slots.withPermit { run(id) }
        }
        val transfer = Transfer(job)
        if (jobs.putIfAbsent(id, transfer) != null) { job.cancel(); return }
        _active.update { it + 1 }
        job.invokeOnCompletion { cause ->
            // Even a job cancelled before its body starts needs a terminal database state.
            scope.launch(Dispatchers.IO) {
                try {
                    if (cause is CancellationException) {
                        if (intents[id] == DownloadStatus.CANCELED) finishCanceled(id)
                        else dao.get(id)?.let { dao.update(it.copy(status = DownloadStatus.PAUSED)) }
                    }
                } finally {
                    intents.remove(id)
                    _live.update { it - id }
                    jobs.remove(id, transfer)
                    _active.update { it - 1 }
                    transfer.settled.complete(Unit)
                }
            }
        }
        try {
            DownloadService.start(context)
            job.start()
        } catch (e: Exception) {
            job.cancel()
            throw e
        }
    }

    /**
     * Fetches [request] into [target] without a list entry, notification or saved file, and returns the file name.
     * The negative id matches no database row, so the progress writes in [transfer] change nothing.
     */
    suspend fun fetch(request: DownloadRequest, target: File): String = withContext(Dispatchers.IO) {
        val id = -System.nanoTime()
        val d = DownloadEntity(
            id = id, url = request.url, mimeType = request.mimeType, userAgent = request.userAgent, referer = request.referer,
            fileName = sanitize(DownloadNames.forDownload(request.url, request.contentDisposition, request.mimeType)),
            incognito = request.incognito, second = request.second,
        )
        if (request.cookie.isNotEmpty()) cookies[id] = hostOf(request.url) to request.cookie
        try {
            DownloadPolicy.retryDropped { transfer(d, target) }.fileName
        } finally {
            cookies.remove(id)
            _live.update { it - id }
        }
    }

    private suspend fun run(id: Long) {
        val entity = dao.get(id) ?: return
        var d = entity.copy(status = DownloadStatus.RUNNING, error = "")
        dao.update(d)
        val part = File(partDir, "$id.part")
        try {
            // Reloaded each time: a dropped transfer has stored what the next attempt needs to resume.
            d = DownloadPolicy.retryDropped { transfer(dao.get(id) ?: d, part) }
            publish(d, part)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable) {
                dao.get(id)?.let { dao.update(it.copy(status = DownloadStatus.FAILED, error = e.message ?: e.javaClass.simpleName)) }
                _events.tryEmit(DownloadEvent(id, entity.fileName, success = false))
            }
        }
    }

    private suspend fun transfer(start: DownloadEntity, part: File): DownloadEntity {
        var d = start
        // Without a validator the server could send a newer file's tail, so start again instead of splicing.
        var offset = if (d.resumable && d.etag.isNotEmpty() && part.exists()) part.length() else 0L
        if (offset == 0L) part.delete()
        // Redirected responses store the URL that issued the validator on the first line.
        val rangeUrl = d.etag.substringBefore('\n', d.url)
        val rangeValidator = d.etag.substringAfter('\n')
        var conn = open(d, d.url, if (d.url == rangeUrl) offset else 0, rangeValidator)
        try {
            var redirects = 0
            while (conn.responseCode in 300..399 && redirects++ < MAX_REDIRECTS) {
                val from = conn.url
                val next = URL(from, conn.getHeaderField("Location") ?: throw IOException("Bad redirect"))
                if (next.protocol != "http" && next.protocol != "https") throw IOException("Unsupported redirect")
                if (from.protocol == "https" && next.protocol == "http") throw IOException("Insecure redirect")
                conn.disconnect()
                val url = next.toString()
                conn = open(d, url, if (url == rangeUrl) offset else 0, rangeValidator)
            }
            val responseUrl = conn.url.toString()
            if (offset > 0 && responseUrl != rangeUrl) { part.delete(); offset = 0 }
            val code = conn.responseCode
            when {
                code == 206 -> Unit
                code == 200 -> if (offset > 0) { part.delete(); offset = 0 }
                code == 416 -> { part.delete(); throw IOException(str(R.string.server_rejected_resume_retry_to_restart)) }
                else -> throw IOException("HTTP $code")
            }
            val total = when {
                code == 206 -> DownloadRanges.total(conn.getHeaderField("Content-Range"), offset, conn.contentLengthLong)
                else -> conn.contentLengthLong
            }
            val disposition = conn.getHeaderField("Content-Disposition").orEmpty()
            val served = conn.contentType?.substringBefore(';')?.trim().orEmpty().ifBlank { d.mimeType }
            // A resumed download that gets a web page back was most likely sent to a sign-in page.
            if (offset > 0 || start.downloadedBytes > 0) {
                if (served.equals("text/html", true) && !d.mimeType.equals("text/html", true)) {
                    throw IOException(str(R.string.the_site_sent_a_web_page_instead_of_the))
                }
            }
            val responseName = DownloadNames.responseName(disposition) ?: if (d.fileName.startsWith("downloadfile")) {
                DownloadNames.forDownload(responseUrl, "", served)
            } else d.fileName
            // The user was only asked about installers under the first name; a later response cannot turn it into one.
            val name = sanitize(responseName)
                .takeUnless { DownloadNames.isExecutable(it) && !DownloadNames.isExecutable(d.fileName) } ?: d.fileName
            val mime = DownloadNames.typeFor(name, served)
            val validator = validator(conn)
            d = d.copy(
                totalBytes = total, mimeType = mime, fileName = name, downloadedBytes = offset,
                etag = if (validator.isNotEmpty() && responseUrl != d.url) "$responseUrl\n$validator" else validator,
                resumable = code == 206 || conn.getHeaderField("Accept-Ranges") == "bytes",
            )
            dao.update(d)
            copyStream(conn, d, part, offset)
            return d.copy(downloadedBytes = part.length())
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun copyStream(conn: HttpURLConnection, d: DownloadEntity, part: File, offset: Long) {
        val ctx = currentCoroutineContext()
        var downloaded = offset
        var lastEmit = System.nanoTime()
        var lastPersist = lastEmit
        var windowBytes = 0L
        var speed = 0L
        val buf = ByteArray(BUFFER)
        java.io.FileOutputStream(part, offset > 0).use { out ->
            conn.inputStream.use { input ->
                while (true) {
                    ctx.ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    downloaded += n
                    windowBytes += n
                    val now = System.nanoTime()
                    if (now - lastEmit >= EMIT_NANOS) {
                        val seconds = (now - lastEmit) / 1e9
                        speed = if (speed == 0L) (windowBytes / seconds).toLong() else ((speed * 0.6) + (windowBytes / seconds) * 0.4).toLong()
                        _live.update { it + (d.id to LiveProgress(downloaded, d.totalBytes, speed)) }
                        windowBytes = 0
                        lastEmit = now
                        if (now - lastPersist >= PERSIST_NANOS) {
                            dao.update(d.copy(downloadedBytes = downloaded))
                            lastPersist = now
                        }
                    }
                }
            }
        }
        if (d.totalBytes > 0 && downloaded < d.totalBytes) throw IOException(str(R.string.connection_closed_early))
    }

    private fun open(d: DownloadEntity, url: String, offset: Long, rangeValidator: String): HttpURLConnection {
        val target = URL(url)
        // Some file hosts answer 403 to anything older than HTTP/2, which URL.openConnection cannot speak.
        // shortcut: Android 11 and older, and 12-13 without Play system updates, stay on HTTP/1.1; bundle an HTTP/2 client if users there report 403s.
        val conn = (if (target.protocol == "https" && Build.VERSION.SDK_INT >= 31 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7) httpEngine!!.openConnection(target) else target.openConnection()) as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (d.userAgent.isNotBlank()) conn.setRequestProperty("User-Agent", d.userAgent)
        DownloadPolicy.referrerFor(d.referer, url)?.let { conn.setRequestProperty("Referer", it) }
        val cookie = cookies[d.id]?.takeIf { it.first == hostOf(url) }?.second
            ?: if (!d.incognito) runCatching { profileCookie(url, d.second) }.getOrNull().orEmpty() else ""
        if (cookie.isNotEmpty()) conn.setRequestProperty("Cookie", cookie)
        if (offset > 0) {
            conn.setRequestProperty("Range", "bytes=$offset-")
            // If-Range takes a strong ETag or an HTTP date; a changed file then comes back whole, as a 200.
            conn.setRequestProperty("If-Range", rangeValidator)
        }
        return conn
    }

    private suspend fun publish(d: DownloadEntity, part: File) {
        val resolver = context.contentResolver
        val folder = Environment.DIRECTORY_DOWNLOADS +
            if (settings().downloadLocation == DownloadLocation.EDDY_FOLDER) "/Eddy" else ""
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, d.fileName)
            put(MediaStore.Downloads.MIME_TYPE, d.mimeType.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, folder)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException(str(R.string.cannot_create_file))
        try {
            resolver.openOutputStream(uri)!!.use { out -> part.inputStream().use { it.copyTo(out, BUFFER) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        part.delete()
        cookies.remove(d.id)
        dao.update(d.copy(status = DownloadStatus.COMPLETED, contentUri = uri.toString(), totalBytes = d.downloadedBytes))
        _events.tryEmit(DownloadEvent(d.id, d.fileName, success = true, contentUri = uri.toString(), mimeType = d.mimeType))
    }

    /** Adds an already complete local file (a blob the page handed over) to Downloads and the list. */
    suspend fun importFile(source: File, name: String, mime: String, incognito: Boolean = false, sessionOpen: () -> Boolean = { true }): Long =
        withPrivateSession(incognito, sessionOpen) {
            withContext(Dispatchers.IO) {
                val id = dao.insert(
                    DownloadEntity(url = "blob", fileName = sanitize(name), mimeType = DownloadNames.typeFor(name, mime), totalBytes = source.length(), downloadedBytes = source.length(), incognito = incognito),
                )
                val part = File(partDir, "$id.part")
                source.copyTo(part, overwrite = true)
                source.delete()
                val d = dao.get(id)!!
                try {
                    publish(d, part)
                } catch (e: Exception) {
                    dao.update(d.copy(status = DownloadStatus.FAILED, error = e.message.orEmpty()))
                    throw e
                }
                id
            }
        }

    private suspend fun saveDataUri(request: DownloadRequest): Long = withContext(Dispatchers.IO) {
        val header = request.url.substringBefore(',')
        val payload = request.url.substringAfter(',')
        if (payload.length > MAX_DATA_URI) throw IOException(str(R.string.data_download_too_large))
        val bytes = if (header.endsWith(";base64")) Base64.decode(payload, Base64.DEFAULT) else DownloadPolicy.percentDecode(payload)
        val mime = header.removePrefix("data:").substringBefore(';').ifBlank { request.mimeType.ifBlank { "application/octet-stream" } }
        val name = sanitize(DownloadNames.forResponse(request.contentDisposition, mime))
        val id = dao.insert(DownloadEntity(url = "data-uri", fileName = name, mimeType = mime, totalBytes = bytes.size.toLong(), downloadedBytes = bytes.size.toLong(), incognito = request.incognito))
        val part = File(partDir, "$id.part")
        val d = dao.get(id)!!
        try {
            part.writeBytes(bytes)
            publish(d, part)
        } catch (e: Exception) {
            dao.update(d.copy(status = DownloadStatus.FAILED, error = e.message.orEmpty()))
            throw e
        }
        id
    }

    private suspend fun finishCanceled(id: Long) {
        File(partDir, "$id.part").delete()
        cookies.remove(id)
        dao.get(id)?.let { dao.update(it.copy(status = DownloadStatus.CANCELED, downloadedBytes = 0)) }
    }

    /** What proves the next range belongs to the same file: a strong ETag, else Last-Modified. Stored in the etag column. */
    private fun validator(conn: HttpURLConnection): String {
        val etag = conn.getHeaderField("ETag").orEmpty()
        if (etag.isNotEmpty() && !etag.startsWith("W/")) return etag
        return conn.getHeaderField("Last-Modified").orEmpty()
    }

    private fun hostOf(url: String) = runCatching { URL(url).host.lowercase() }.getOrDefault("")

    private fun sanitize(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().ifEmpty { "download" }

    private companion object {
        const val MAX_PARALLEL = 3
        /** Data URIs arrive whole from the page; anything bigger is refused before it is decoded a second time. */
        const val MAX_DATA_URI = 64 * 1024 * 1024
        const val MAX_REDIRECTS = 8
        const val BUFFER = 64 * 1024
        const val EMIT_NANOS = 400_000_000L
        const val PERSIST_NANOS = 2_000_000_000L
    }
}

data class DownloadEvent(
    val id: Long,
    val fileName: String,
    val success: Boolean,
    val contentUri: String = "",
    val mimeType: String = "",
)
