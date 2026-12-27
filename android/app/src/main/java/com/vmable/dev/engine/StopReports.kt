package com.vmable.dev.engine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import com.vmable.dev.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/** Why a machine stopped, in words. Kept as this and not as text: the user may change the language. */
enum class Why(@param:StringRes val text: Int, @param:StringRes val title: Int = R.string.stop_title) {
    CRASHED(R.string.stop_crashed), KILLED(R.string.stop_killed), ENDED(R.string.stop_ended), ERROR(R.string.stop_error),
    APP_CRASHED(R.string.stop_app_crashed), LOW_MEMORY(R.string.stop_low_memory), APP_CLOSED(R.string.stop_app_closed),
    DEVICE_OFF(R.string.stop_device_off), SETUP(R.string.stop_error, R.string.stop_setup_title),
}

/** A machine that stopped although nobody told it to: what the log page shows and copies. [arg] completes the text of [why]. */
@Serializable
data class StopReport(val name: String, val why: Why, val arg: String, val parts: List<Part>, val seen: Boolean = false) {
    /** One log. The first part has no title: it says what happened, when and on what device. */
    @Serializable
    data class Part(val title: String?, val text: String)

    val text: String get() = parts.joinToString("\n\n") { p -> p.title?.let { "==== $it ====\n" }.orEmpty() + p.text }
}

/**
 * Finds out that a machine stopped by itself, and keeps the report of the last time.
 *
 * A machine that starts leaves a note in files/running.json; the note goes when the machine ends.
 * If the app finds one when it starts, the app itself was stopped with the machine still running,
 * and Android is asked why.
 */
class StopReports(private val context: Context, private val scope: CoroutineScope) {
    @Serializable
    private data class Note(val name: String, val since: Long, val logs: List<String>, val pid: Int, val boot: Int)

    private val json = Json { ignoreUnknownKeys = true }
    private val noteFile = File(context.filesDir, "running.json")
    private val reportFile = File(context.filesDir, "stopped.json")
    private var running: Note? = null

    private val _last = MutableStateFlow<StopReport?>(null)
    val last: StateFlow<StopReport?> = _last

    /** [logs]: the files this machine writes, the most telling first. */
    fun started(name: String, logs: List<File>) {
        running = Note(name, System.currentTimeMillis(), logs.map { it.path }, Process.myPid(), bootCount())
            .also { write(noteFile, json.encodeToString(it)) }
    }

    /** It ended because someone asked for it, in the machine or in the app. */
    fun ended() {
        running = null
        noteFile.delete()
    }

    /** It ended by itself. [code]: its exit status, 128 + n for signal n; null if [error] came first. */
    fun stopped(code: Int?, error: Throwable?): StopReport {
        val signal = SIGNALS[(code ?: 0) - 128]
        val why = when {
            code == null -> Why.ERROR
            signal == "SIGKILL" -> Why.KILLED
            signal != null -> Why.CRASHED
            else -> Why.ENDED
        }
        val detail = if (code == null) "${error?.stackTraceToString()}" else "exit code $code" + signal?.let { " ($it)" }.orEmpty()
        return report(checkNotNull(running), System.currentTimeMillis(), why, signal ?: "${code ?: error?.message ?: error}", detail).also { ended() }
    }

    /** Not a machine, but the same page tells it: [name] could not be set up. [said]: all that the set-up wrote. */
    fun notSetUp(name: String, since: Long, error: Throwable, said: List<String>) {
        val note = Note(name, since, emptyList(), Process.myPid(), 0)
        report(note, System.currentTimeMillis(), Why.SETUP, error.message ?: "$error", error.stackTraceToString(),
            listOf(StopReport.Part("setup", said.joinToString("\n").takeLast(LIMIT.toInt()))).filter { it.text.isNotBlank() })
    }

    /** When the app starts, before any machine can. */
    fun load() {
        _last.value = read(reportFile)
        val note = read<Note>(noteFile) ?: return
        val exit = context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, note.pid, 1).firstOrNull()
        val why = when (exit?.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> Why.LOW_MEMORY
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR -> Why.APP_CRASHED
            null -> if (note.boot != bootCount()) Why.DEVICE_OFF else Why.APP_CLOSED
            else -> Why.APP_CLOSED
        }
        val end = exit?.timestamp ?: note.logs.maxOf { File(it).lastModified() }
        report(note, end, why, "", "the app was stopped: ${exit ?: "Android does not know why"}")
        ended()
    }

    /** The user has closed the log page: it does not open by itself again. */
    fun seen() {
        val r = _last.value?.takeIf { !it.seen }?.copy(seen = true) ?: return
        _last.value = r
        scope.launch(Dispatchers.IO) { write(reportFile, json.encodeToString(r)) }
    }

    private fun report(note: Note, end: Long, why: Why, arg: String, detail: String, more: List<StopReport.Part> = emptyList()): StopReport {
        val logs = note.logs.map(::File).filter { it.lastModified() >= note.since && it.length() > 0 }     // older: from another run
            .map { StopReport.Part(it.name, tail(it)) }
        val app = StopReport.Part("logcat", appLog(note)).takeIf { it.text.isNotBlank() }
        val r = StopReport(note.name, why, arg, listOf(StopReport.Part(null, summary(note, end, why, detail))) + more + logs + listOfNotNull(app))
        write(reportFile, json.encodeToString(r))
        _last.value = r
        return r
    }

    private fun summary(note: Note, end: Long, why: Why, detail: String): String {
        val memory = ActivityManager.MemoryInfo().also(context.getSystemService(ActivityManager::class.java)::getMemoryInfo)
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        fun gb(bytes: Long) = "%.1f GB".format(Locale.US, bytes / 1e9)
        return listOf(
            "${note.name} " + if (why == Why.SETUP) "could not be set up" else "stopped unexpectedly",
            "Why: ${detail.trim()}",
            "When: ${time(end)}, ${(end - note.since).milliseconds} after it was started",
            "App: VMable ${app.versionName}, installed ${time(app.lastUpdateTime)}",
            "Device: ${Build.MANUFACTURER} ${Build.MODEL}, ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}, Android ${Build.VERSION.RELEASE} (${Build.DISPLAY}), Linux ${System.getProperty("os.version")}",
            "Free now: ${gb(memory.availMem)} of ${gb(memory.totalMem)} memory, ${gb(context.filesDir.usableSpace)} storage",
        ).joinToString("\n")
    }

    /** ISO 8601: the same in every language of the device. */
    private fun time(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toOffsetDateTime().truncatedTo(ChronoUnit.SECONDS).toString()

    /** The last [LIMIT] bytes; the clipboard refuses about 1 MB for everything together. */
    private fun tail(f: File): String = runCatching {
        RandomAccessFile(f, "r").use {
            val size = it.length()
            it.seek(maxOf(0, size - LIMIT))
            val text = ByteArray(minOf(size, LIMIT).toInt()).also(it::readFully).decodeToString()
            val run = text.lastIndexOf("\n====").coerceAtLeast(0)       // qemu.log goes on from one run to the next
            (if (size > LIMIT && run == 0) "(older lines left out)\n" + text.substringAfter('\n') else text.substring(run)).trim()
        }
    }.getOrElse { "$it" }

    /**
     * What the app logged meanwhile, and the warnings Android wrote about it. Android shows an app its
     * own lines only, and keeps them for a minute or so.
     */
    private fun appLog(note: Note): String = runCatching {
        // A machine from an earlier life of the app has nothing to do with what the app logs now.
        val now = "(%5d)".format(Locale.US, Process.myPid()).takeIf { note.pid != Process.myPid() }
        ProcessBuilder("logcat", "-d", "-b", "main,crash", "-v", "time", "-T", "${note.since / 1000}.0").redirectErrorStream(true).start()
            .inputStream.bufferedReader().readLines().filter { TELLING.containsMatchIn(it) && (now == null || now !in it) }
            .takeLast(200).joinToString("\n")
    }.getOrDefault("")

    private fun bootCount() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private inline fun <reified T> read(f: File): T? = runCatching { json.decodeFromString<T>(f.readText()) }.getOrNull()

    private fun write(f: File, text: String) {
        val fresh = File("$f.tmp")
        runCatching { fresh.writeText(text); fresh.renameTo(f) }.onFailure { Log.w("VMableStop", "$f", it) }
    }

    private companion object {
        const val LIMIT = 24_000L
        val TELLING = Regex("^\\S+ \\S+ ([WEF]/|./VMable)")          // date, time, level/tag
        val SIGNALS = mapOf(4 to "SIGILL", 5 to "SIGTRAP", 6 to "SIGABRT", 7 to "SIGBUS", 8 to "SIGFPE", 9 to "SIGKILL", 11 to "SIGSEGV")
    }
}
