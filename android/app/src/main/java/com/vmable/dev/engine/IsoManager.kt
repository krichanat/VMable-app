package com.vmable.dev.engine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import com.vmable.dev.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

@Serializable
enum class IsoState { QUEUED, DOWNLOADING, PAUSED, VERIFYING, READY, FAILED }

@Serializable
data class IsoItem(
    val id: String,
    val name: String,               // "Ubuntu Desktop 26.04.1"
    val fileName: String,
    val osId: String? = null,
    val arch: GuestArch? = null,
    val version: String = "",
    val url: String? = null,         // null = imported from a file
    val sha256: String? = null,
    val totalBytes: Long = -1,
    val doneBytes: Long = 0,
    val state: IsoState = IsoState.QUEUED,
    val error: String? = null,
    val addedAt: Long = System.currentTimeMillis(),
    /** Parallel download: [start, end) of each range and how far each has got (for resume). */
    val segStarts: List<Long> = emptyList(),
    val segEnds: List<Long> = emptyList(),
    val segDone: List<Long> = emptyList(),
    val speedBps: Long = 0,
)

/**
 * ISO library ("ISO manager"): installer images live in app storage (files/isos), downloads run in a
 * foreground service so they continue in the background, resume after interruptions (HTTP Range),
 * and are verified against the vendor's SHA-256 when one is published.
 */
class IsoManager(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    val dir = File(context.filesDir, "isos").apply { mkdirs() }
    private val index = File(dir, "library.json")
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<IsoItem>> = _items
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile internal var worker: Job? = null

    fun file(item: IsoItem) = File(dir, item.fileName)
    private fun partFile(item: IsoItem) = File(dir, item.fileName + ".part")

    private fun load(): List<IsoItem> = runCatching {
        json.decodeFromString<List<IsoItem>>(index.readText())
            .map { if (it.state == IsoState.DOWNLOADING || it.state == IsoState.VERIFYING) it.copy(state = IsoState.PAUSED) else it }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun update(id: String, f: (IsoItem) -> IsoItem) {
        _items.value = _items.value.map { if (it.id == id) f(it) else it }
        persist()
    }

    @Synchronized
    private fun persist() {
        val tmp = File(dir, "library.json.tmp")
        tmp.writeText(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(IsoItem.serializer()), _items.value))
        tmp.renameTo(index)
    }

    /** Queue an official release; returns the existing item if that file is already in the library. */
    fun enqueue(r: IsoRelease, displayName: String): IsoItem {
        _items.value.firstOrNull { it.fileName == r.fileName }?.let { existing ->
            if (existing.state == IsoState.FAILED || existing.state == IsoState.PAUSED) resume(existing.id)
            return existing
        }
        val item = IsoItem(UUID.randomUUID().toString().take(8), "$displayName ${r.version}".trim(), r.fileName,
            r.osId, r.arch, r.version, r.url, r.sha256)
        add(item)
        return item
    }

    /** Queue a URL handed over by the in-app browser (e.g. Microsoft's time-limited ISO link). */
    fun enqueueUrl(url: String, fileName: String, osId: String?, arch: GuestArch?, displayName: String): IsoItem {
        val safe = fileName.replace(Regex("""[^\w.\-]"""), "_").ifBlank { "download.iso" }
        val item = IsoItem(UUID.randomUUID().toString().take(8), displayName, safe, osId, arch, "", url)
        add(item)
        return item
    }

    private fun add(item: IsoItem) {
        synchronized(this) { _items.value = _items.value + item; persist() }
        kick()
    }

    fun pause(id: String) {
        update(id) { if (it.state == IsoState.DOWNLOADING || it.state == IsoState.QUEUED) it.copy(state = IsoState.PAUSED) else it }
    }

    fun resume(id: String) {
        update(id) { it.copy(state = IsoState.QUEUED, error = null) }
        kick()
    }

    fun delete(id: String) {
        val item = _items.value.firstOrNull { it.id == id } ?: return
        synchronized(this) { _items.value = _items.value.filterNot { it.id == id }; persist() }
        file(item).delete(); partFile(item).delete()
    }

    /** Copy an ISO the user already has (Storage Access Framework) into the library. */
    suspend fun import(uri: Uri, onProgress: (Float) -> Unit): Result<IsoItem> = withContext(Dispatchers.IO) {
        runCatching {
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: "imported.iso"
            val total = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            val item = IsoItem(UUID.randomUUID().toString().take(8), name.substringBeforeLast('.'), name,
                totalBytes = total, state = IsoState.VERIFYING)
            synchronized(this@IsoManager) { _items.value = _items.value + item; persist() }
            context.contentResolver.openInputStream(uri)!!.use { input ->
                file(item).outputStream().use { out ->
                    val buf = ByteArray(4 shl 20); var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) onProgress(done.toFloat() / total)
                    }
                }
            }
            val done = item.copy(state = IsoState.READY, totalBytes = file(item).length(), doneBytes = file(item).length())
            update(item.id) { done }
            done
        }
    }

    /** Start the background download service if anything is queued. */
    fun kick() {
        if (_items.value.none { it.state == IsoState.QUEUED }) return
        IsoDownloadService.start(context)
    }

    // ---- Download loop (runs inside IsoDownloadService) ----------------------------------------
    internal suspend fun runQueue(progress: (IsoItem) -> Unit) {
        while (true) {
            val next = _items.value.firstOrNull { it.state == IsoState.QUEUED } ?: return
            runCatching { download(next, progress) }.onFailure { e ->
                update(next.id) { if (it.state == IsoState.PAUSED) it else it.copy(state = IsoState.FAILED, error = e.message ?: e.toString()) }
            }
        }
    }

    private fun open(url: String, range: String? = null, head: Boolean = false): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "VMable/1.0 (Android)")
            setRequestProperty("Accept-Encoding", "identity")
            if (head) requestMethod = "HEAD"
            if (range != null) setRequestProperty("Range", range)
        }

    private fun state(id: String) = _items.value.firstOrNull { it.id == id }?.state

    /**
     * Downloads with up to [PARALLEL] HTTP range requests at once: one TCP stream to a far-away mirror
     * is limited by latency (a single connection tops out at a few MB/s across continents), several
     * streams fill a fast link. Each range resumes where it stopped; servers without range support
     * fall back to one stream.
     */
    private suspend fun download(start: IsoItem, progress: (IsoItem) -> Unit) = withContext(Dispatchers.IO) {
        val part = partFile(start)
        update(start.id) { it.copy(state = IsoState.DOWNLOADING, error = null) }

        // Resolve redirects once (mirror selection) and learn the size / range support.
        val probe = open(start.url!!, range = "bytes=0-0")
        val code = probe.responseCode
        val finalUrl = probe.url.toString()
        val total = probe.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            ?: probe.contentLengthLong.takeIf { code == 200 } ?: -1L
        val ranges = code == 206 && total > 0
        probe.disconnect()
        if (code !in 200..299) error(context.getString(R.string.isos_refused, code))

        var item = _items.value.first { it.id == start.id }
        if (ranges && total >= 32L shl 20) {
            val fresh = item.segStarts.isEmpty() || item.totalBytes != total || !part.isFile || part.length() != total
            if (fresh) {
                val n = PARALLEL
                val size = (total + n - 1) / n
                val starts = (0 until n).map { it * size }.filter { it < total }
                val ends = starts.map { minOf(it + size, total) }
                RandomAccessFile(part, "rw").use { it.setLength(total) }
                update(start.id) { it.copy(totalBytes = total, segStarts = starts, segEnds = ends, segDone = starts.map { 0L }, doneBytes = 0) }
                item = _items.value.first { it.id == start.id }
            }
            val done = java.util.concurrent.atomic.AtomicLongArray(item.segDone.toLongArray())
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val ch = RandomAccessFile(part, "rw").channel
            try {
                kotlinx.coroutines.coroutineScope {
                    val jobs = item.segStarts.indices.map { i ->
                        launch {
                            var attempt = 0
                            while (isActive && state(start.id) == IsoState.DOWNLOADING) {
                                val from = item.segStarts[i] + done.get(i)
                                val to = item.segEnds[i]
                                if (from >= to) break
                                try {
                                    val c = open(finalUrl, range = "bytes=$from-${to - 1}")
                                    if (c.responseCode != 206) error(context.getString(R.string.isos_refused, c.responseCode))
                                    c.inputStream.use { input ->
                                        val buf = java.nio.ByteBuffer.allocate(1 shl 20)
                                        val arr = buf.array()
                                        var pos = from
                                        while (pos < to && state(start.id) == IsoState.DOWNLOADING) {
                                            val n = input.read(arr, 0, minOf(arr.size.toLong(), to - pos).toInt())
                                            if (n < 0) break
                                            var off = 0
                                            while (off < n) off += ch.write(java.nio.ByteBuffer.wrap(arr, off, n - off), pos + off)
                                            pos += n
                                            done.addAndGet(i, n.toLong())
                                        }
                                    }
                                    c.disconnect()
                                    attempt = 0
                                } catch (e: Exception) {
                                    if (++attempt > 5) { failure.compareAndSet(null, e); break }
                                    kotlinx.coroutines.delay(1000L * attempt)
                                }
                            }
                        }
                    }
                    // progress + persistence for resume
                    launch {
                        var lastBytes = done.sum(); var lastT = System.currentTimeMillis()
                        while (jobs.any { it.isActive }) {
                            kotlinx.coroutines.delay(500)
                            val now = System.currentTimeMillis(); val bytes = done.sum()
                            val bps = ((bytes - lastBytes) * 1000 / (now - lastT).coerceAtLeast(1))
                            lastBytes = bytes; lastT = now
                            update(start.id) { it.copy(doneBytes = bytes, segDone = done.toList(), speedBps = bps) }
                            _items.value.firstOrNull { it.id == start.id }?.let(progress)
                        }
                    }
                }
            } finally {
                ch.close()
                update(start.id) { it.copy(doneBytes = done.sum(), segDone = done.toList(), speedBps = 0) }
            }
            failure.get()?.let { throw it }
            if (state(start.id) != IsoState.DOWNLOADING) return@withContext       // paused
            if (done.sum() < total) error(context.getString(R.string.isos_incomplete))
        } else {
            // Single stream (no range support): resume by appending
            var have = if (part.isFile && item.segStarts.isEmpty()) part.length() else 0L
            val c = open(finalUrl, range = if (have > 0) "bytes=$have-" else null)
            if (c.responseCode == 200) have = 0
            if (c.responseCode != 200 && c.responseCode != 206) error(context.getString(R.string.isos_refused, c.responseCode))
            val len = if (c.responseCode == 206) have + c.contentLengthLong else c.contentLengthLong
            update(start.id) { it.copy(totalBytes = len, doneBytes = have, segStarts = emptyList(), segEnds = emptyList(), segDone = emptyList()) }
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(have); out.seek(have)
                c.inputStream.use { input ->
                    val buf = ByteArray(1 shl 20); var last = 0L; var lastBytes = have
                    while (state(start.id) == IsoState.DOWNLOADING) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); have += n
                        val now = System.currentTimeMillis()
                        if (now - last > 500) {
                            val bps = (have - lastBytes) * 1000 / (now - last).coerceAtLeast(1)
                            last = now; lastBytes = have
                            update(start.id) { it.copy(doneBytes = have, speedBps = bps) }
                            _items.value.firstOrNull { it.id == start.id }?.let(progress)
                        }
                    }
                }
            }
            if (state(start.id) != IsoState.DOWNLOADING) return@withContext
            if (len > 0 && have < len) error(context.getString(R.string.isos_incomplete))
        }

        update(start.id) { it.copy(state = IsoState.VERIFYING, speedBps = 0) }
        start.sha256?.let { want ->
            val md = MessageDigest.getInstance("SHA-256")
            part.inputStream().use { i -> val b = ByteArray(4 shl 20); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (!got.equals(want, ignoreCase = true)) {
                part.delete()
                update(start.id) { it.copy(segStarts = emptyList(), segEnds = emptyList(), segDone = emptyList()) }
                error(context.getString(R.string.isos_damaged))
            }
        }
        part.renameTo(file(start))
        val size = file(start).length()
        update(start.id) { it.copy(state = IsoState.READY, totalBytes = size, doneBytes = size, segStarts = emptyList(), segEnds = emptyList(), segDone = emptyList()) }
    }

    companion object { const val PARALLEL = 16 }
}

/** Keeps ISO downloads running while the app is in the background. */
class IsoDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    @Volatile private var latest = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latest = startId
        val isos = (application as com.vmable.dev.VmableApp).isos
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, note(getString(R.string.downloads_preparing), 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (synchronized(isos) { isos.worker }?.isActive == true) return START_NOT_STICKY        // it finds what is new by itself
        val ubuntu = (application as com.vmable.dev.VmableApp).ubuntu
        val apps = (application as com.vmable.dev.VmableApp).apps
        val camera = (application as com.vmable.dev.VmableApp).camera
        val looks = (application as com.vmable.dev.VmableApp).looks
        val languages = (application as com.vmable.dev.VmableApp).languages
        // With the screen off the processor would sleep in the middle of unpacking.
        val awake = getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "vmable:download").apply { acquire(6 * 3600_000L) }
        isos.worker = isos.scope.launch {
            do {
                isos.runQueue { item ->
                    val pct = if (item.totalBytes > 0) (item.doneBytes * 100 / item.totalBytes).toInt() else 0
                    nm.notify(ID, note(getString(R.string.apps_downloading, item.name), pct, item.totalBytes))
                }
                fun show(text: String, part: Float?) = nm.notify(ID, note(text, ((part ?: 0f) * 100).toInt(), if (part == null) 0 else 1))
                ubuntu.finish { show(getString(R.string.ubuntu_setting_up), it) }
                apps.work { a, part -> show(getString(if (apps.all.value[a] == com.vmable.dev.linux.Apps.State.Going) R.string.apps_removing else R.string.apps_installing, a.title), part) }
                looks.work { l, part -> show(getString(R.string.apps_installing, l.title), part) }
                languages.work { l, part -> show(getString(R.string.apps_installing, l.name(resources.configuration.locales[0])), part) }
                camera.work { show(getString(R.string.camera_ai_downloading), it) }
                val more = synchronized(isos) { (isos.items.value.any { it.state == IsoState.QUEUED } || apps.waiting || looks.waiting || languages.waiting || camera.waiting).also { if (!it) isos.worker = null } }
            } while (more)
            if (awake.isHeld) awake.release()
            if (synchronized(isos) { isos.worker } == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(latest) }        // else the next one has begun
        }
        return START_NOT_STICKY
    }

    private fun note(text: String, pct: Int, total: Long) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("VMable")
        .setContentText(text)
        .setOngoing(true)
        .setProgress(100, pct, total <= 0)
        .build()

    companion object {
        private const val CHANNEL = "iso_downloads"
        private const val ID = 42
        fun start(context: Context) { context.startForegroundService(Intent(context, IsoDownloadService::class.java)) }
    }
}

private fun java.util.concurrent.atomic.AtomicLongArray.sum(): Long { var t = 0L; for (i in 0 until length()) t += get(i); return t }
private fun java.util.concurrent.atomic.AtomicLongArray.toList(): List<Long> = (0 until length()).map { get(it) }
