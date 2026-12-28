package com.vmable.dev.linux

import android.content.Context
import android.system.Os
import android.system.OsConstants.SIGTERM
import android.util.Log
import androidx.annotation.StringRes
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.IsoDownloadService
import com.vmable.dev.engine.id
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Programs that the app installs in Ubuntu if the user wants them, during the set-up or later. How is up to a script in Ubuntu
 * (usr/local/bin/vmable-apps); this class knows which ones and when. The work goes on in the download service, which keeps the app
 * alive. Ubuntu's desktop need not run, but may.
 */
class Apps(private val app: VmableApp) {
    /** [id]: its name for the script. [size]: space it takes, with everything that comes with it; measured in December 2026.
     *  [usual]: chosen at the set-up unless the user says no; the others are for some people only. */
    enum class App(val id: String, val title: String, @param:StringRes val about: Int, val size: Long, val usual: Boolean = true) {
        STORE("store", "GNOME Software", R.string.app_store, 30_000_000),
        CHROME("chrome", "Google Chrome", R.string.app_chrome, 470_000_000),
        CAMERA("camera", "Camera", R.string.app_camera, 24_000_000),
        WPS("wps", "WPS Office", R.string.app_wps, 3_500_000_000),
        OBS("obs", "OBS Studio", R.string.app_obs, 420_000_000),
        TRAYSCALE("trayscale", "Trayscale", R.string.app_trayscale, 2_450_000_000),
        KDENLIVE("kdenlive", "Kdenlive", R.string.app_kdenlive, 1_050_000_000, false),
        RUSTDESK("rustdesk", "RustDesk", R.string.app_rustdesk, 900_000_000, false),
        HUGIN("hugin", "Hugin", R.string.app_hugin, 150_000_000, false),
        XPANO("xpano", "Xpano", R.string.app_xpano, 850_000_000, false),
        CODE("code", "Visual Studio Code", R.string.app_code, 950_000_000, false),
        CLAUDE("claude", "Claude", R.string.app_claude, 700_000_000, false),
        ANTIGRAVITY("antigravity", "Antigravity", R.string.app_antigravity, 600_000_000, false),
        STUDIO("studio", "Android Studio", R.string.app_studio, 4_500_000_000, false),
        GIT("git", "Git", R.string.app_git, 50_000_000, false),
        GHQ("ghq", "ghq", R.string.app_ghq, 12_000_000, false),
        RUSTUP("rustup", "rustup", R.string.app_rustup, 260_000_000, false),
        ADB("adb", "adb", R.string.app_adb, 10_000_000, false),
        SCRCPY("scrcpy", "scrcpy", R.string.app_scrcpy, 60_000_000, false),
        YT_DLP("yt-dlp", "yt-dlp", R.string.app_yt_dlp, 40_000_000, false),
        STARSHIP("starship", "Starship", R.string.app_starship, 10_000_000, false),
        FASTFETCH("fastfetch", "fastfetch", R.string.app_fastfetch, 3_000_000, false),
    }

    sealed interface State {
        data object Absent : State
        data object Here : State
        /** Its turn comes, or if [working] is false: when the user says so. */
        data object Waiting : State
        /** The first half of [part] is the download. */
        data class Busy(val part: Float?) : State
        data class Failed(val why: String) : State
        /** To be removed, or that is going on. */
        data object Going : State
        /** It should have been removed, and is still there. */
        data class Stays(val why: String) : State
    }
    /** It works in Ubuntu. */
    val State?.isHere get() = this == State.Here || this is State.Stays

    private val prefs = app.getSharedPreferences("ubuntu", Context.MODE_PRIVATE)
    private val _all = MutableStateFlow<Map<App, State>>(emptyMap())
    private val _working = MutableStateFlow(false)
    @Volatile private var process: Process? = null

    /** Empty: there is no Ubuntu yet, or it has not been asked. */
    val all: StateFlow<Map<App, State>> = _all
    val working: StateFlow<Boolean> = _working

    /** What the user asked for and does not have yet. Kept: Android may end the app in the middle. */
    private var wishes: Set<App>
        get() = prefs.getStringSet("apps", emptySet()).orEmpty().mapNotNullTo(LinkedHashSet()) { id -> App.entries.firstOrNull { it.id == id } }
        set(apps) = prefs.edit().putStringSet("apps", apps.mapTo(HashSet()) { it.id }).apply()

    /** To be installed as soon as Ubuntu is there. */
    fun wish(apps: Set<App>) { wishes = apps }

    /** Asks Ubuntu which of them it has. */
    fun look() {
        if (!LinuxSession.installed(app)) { _all.value = emptyMap(); return }
        app.ubuntu.refresh()
        val here = app.ubuntu.run(SCRIPT).filter { it.startsWith("@have ") }.map { it.substringAfter(' ') }
        wishes = wishes.filterTo(HashSet()) { it.id !in here }
        val wanted = wishes
        _all.update { old ->
            App.entries.associateWith { a ->
                when {
                    old[a] == State.Going -> State.Going
                    a.id in here -> old[a] as? State.Stays ?: State.Here
                    old[a] is State.Busy || old[a] is State.Failed -> old.getValue(a)
                    a in wanted -> State.Waiting
                    else -> State.Absent
                }
            }
        }
    }

    /** Also: again, after a failure, and on, after the app was closed. */
    fun install(apps: Collection<App>) {
        wishes += apps
        _all.update { it + apps.filter { a -> it[a] !is State.Busy }.associateWith { State.Waiting } }
        IsoDownloadService.start(app)
    }

    /** Takes one away. What the user made with it, and its settings, stay. */
    fun remove(a: App) {
        _all.update { if (it[a].isHere) it + (a to State.Going) else it }
        IsoDownloadService.start(app)
    }

    /** Nothing more, and no word about what failed. Only a download stops in the middle: a package that is half installed would be broken. */
    fun cancel() {
        val busy = _all.value.filterValues { it is State.Busy }
        val stays = busy.filterValues { ((it as State.Busy).part ?: 0f) >= 0.5f }.keys
        wishes = stays
        _all.update { it.mapValues { (a, s) -> if (s.isHere || s == State.Going || a in stays) s else State.Absent } }
        if (busy.size > stays.size) process?.let { runCatching { Os.kill(-it.id, SIGTERM) } }
    }

    val waiting: Boolean get() = _all.value.run { containsValue(State.Waiting) || containsValue(State.Going) }

    /** Installs what is wanted. Runs in the download service. */
    suspend fun work(note: (App, Float?) -> Unit) = withContext(Dispatchers.IO) {
        if (wishes.isEmpty() && !waiting || !LinuxSession.installed(app)) return@withContext
        _working.value = true
        try {
            look()
            while (waiting) {
                _all.value.entries.firstOrNull { it.value == State.Going }?.let { off(it.key, note) }
                _all.value.entries.firstOrNull { it.value == State.Waiting }?.let { one(it.key, note) }
            }
            look()
        } catch (e: Exception) {
            Log.w(TAG, "installing programs", e)
            _all.update { it.mapValues { (_, s) -> if (s == State.Waiting || s is State.Busy) State.Failed("${e.message}") else if (s == State.Going) State.Stays("${e.message}") else s } }
        } finally { _working.value = false }
    }

    private fun off(a: App, note: (App, Float?) -> Unit) {
        note(a, null)
        var why = ""
        var gone = false
        val said = ArrayDeque<String>()
        val p = app.ubuntu.start("/usr/bin/setsid", SCRIPT, "remove", a.id)
        p.inputStream.bufferedReader().forEachLine { line ->
            when (line.substringBefore(' ')) {
                "@progress" -> note(a, line.substringAfter(' ').toFloat() / 100)
                "@gone" -> gone = true
                "@failed" -> why = line.split(' ', limit = 3).getOrElse(2) { "" }
                else -> { said += line; if (said.size > 20) said.removeFirst() }
            }
        }
        val code = p.waitFor()
        if (!gone) Log.w(TAG, "removing ${a.id}: $why\n${said.joinToString("\n")}")
        _all.update { it + (a to if (gone) State.Absent else State.Stays(why.ifEmpty { "exit code $code" })) }
    }

    private fun one(a: App, note: (App, Float?) -> Unit) {
        val begun = System.currentTimeMillis()
        val said = ArrayDeque<String>()
        var end: State = State.Failed("")
        fun show(part: Float?) { _all.update { if (it[a] == State.Absent) it else it + (a to State.Busy(part)) }; note(a, part) }
        show(null)
        // A session of its own: cancel() ends all of it, and the end of a desktop that runs meanwhile does not touch it.
        val p = app.ubuntu.start("/usr/bin/setsid", SCRIPT, a.id).also { process = it }
        p.inputStream.bufferedReader().forEachLine { line ->
            when (line.substringBefore(' ')) {
                "@progress" -> show(line.substringAfter(' ').toFloat() / 100)
                "@have" -> end = State.Here
                "@failed" -> end = State.Failed(line.split(' ', limit = 3).getOrElse(2) { "" })
                else -> { said += line; if (said.size > LINES) said.removeFirst() }
            }
        }
        val code = p.waitFor()
        process = null
        if (_all.value[a] == State.Absent) return            // cancelled
        (end as? State.Failed)?.let { f ->
            if (f.why.isEmpty()) end = State.Failed("exit code $code")
            app.reports.notSetUp(a.title, begun, java.io.IOException((end as State.Failed).why), said.toList())
        }
        if (end == State.Here) wishes -= a
        _all.update { it + (a to end) }
    }

    companion object {
        private const val TAG = "VMableLinux"
        private const val SCRIPT = "/usr/local/bin/vmable-apps"
        private const val LINES = 1000
    }
}
