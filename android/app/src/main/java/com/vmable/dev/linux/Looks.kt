package com.vmable.dev.linux

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.IsoDownloadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * How Ubuntu looks: pointers, icons and GNOME extensions, for the "Customize" page. Where each comes from and how it is put in place is
 * up to a script in Ubuntu (usr/local/bin/vmable-look); this class knows which there are, and what goes on. Ubuntu's desktop need not run.
 * If it does, it changes at once.
 */
class Looks(private val app: VmableApp) {
    /** [key]: the script's name for Ubuntu's own of this kind. */
    enum class Kind(val key: String) { POINTER("pointer"), ICONS("icons"), EXTENSION("") }

    /** [id]: its name for the script. [size]: space it takes, measured in December 2026. [picture]: made by scripts/look-pictures.py. */
    enum class Look(
        val id: String, val kind: Kind, val title: String, val maker: String, val license: String = "GPL-3.0", val size: Long = 0,
        @param:DrawableRes val picture: Int = 0, @param:StringRes val about: Int = 0, val page: String = "",
        /** What the script mends in it. */
        @param:StringRes val bugs: Int = 0,
    ) {
        BIBATA_ICE("bibata-ice", Kind.POINTER, "Bibata Modern Ice", "ful1e5", size = 27_000_000, picture = R.drawable.look_bibata_ice),
        BIBATA_CLASSIC("bibata-classic", Kind.POINTER, "Bibata Modern Classic", "ful1e5", size = 27_000_000, picture = R.drawable.look_bibata_classic),
        BIBATA_AMBER("bibata-amber", Kind.POINTER, "Bibata Modern Amber", "ful1e5", size = 27_000_000, picture = R.drawable.look_bibata_amber),
        MACOS("macos", Kind.POINTER, "Apple Cursor", "ful1e5", size = 41_000_000, picture = R.drawable.look_macos),
        WHITESUR_POINTER("whitesur-pointer", Kind.POINTER, "WhiteSur", "vinceliuice", size = 5_000_000, picture = R.drawable.look_whitesur_pointer),
        PHINGER("phinger", Kind.POINTER, "Phinger", "phisch", "CC BY-SA 4.0", 37_000_000, R.drawable.look_phinger),
        BREEZEX("breezex", Kind.POINTER, "BreezeX Dark", "ful1e5", size = 28_000_000, picture = R.drawable.look_breezex),
        CATPPUCCIN("catppuccin", Kind.POINTER, "Catppuccin Mocha Mauve", "catppuccin", "GPL-2.0", 12_000_000, R.drawable.look_catppuccin),
        FUCHSIA("fuchsia", Kind.POINTER, "Fuchsia", "ful1e5", size = 27_000_000, picture = R.drawable.look_fuchsia),

        COLLOID("colloid", Kind.ICONS, "Colloid", "vinceliuice", size = 88_000_000, picture = R.drawable.look_colloid),
        PAPIRUS("papirus", Kind.ICONS, "Papirus", "PapirusDevelopmentTeam", size = 246_000_000, picture = R.drawable.look_papirus),
        WHITESUR("whitesur", Kind.ICONS, "WhiteSur", "vinceliuice", size = 99_000_000, picture = R.drawable.look_whitesur),
        MACTAHOE("mactahoe", Kind.ICONS, "MacTahoe", "vinceliuice", size = 124_000_000, picture = R.drawable.look_mactahoe),
        FLUENT("fluent", Kind.ICONS, "Fluent", "vinceliuice", size = 81_000_000, picture = R.drawable.look_fluent),

        DASH_TO_DOCK("dash-to-dock@micxgx.gmail.com", Kind.EXTENSION, "Dash to Dock", "michele_g", about = R.string.ext_dash_to_dock, page = "307/dash-to-dock"),
        MEDIA("advanced-media-controller@sanjai.com", Kind.EXTENSION, "Advanced Media Controller", "sanjai", about = R.string.ext_media, page = "9184/advanced-media-controller"),
        GSCONNECT("gsconnect@andyholmes.github.io", Kind.EXTENSION, "GSConnect", "dlandau", "GPL-2.0", about = R.string.ext_gsconnect, page = "1319/gsconnect", bugs = R.string.ext_gsconnect_bugs),
        BURN_MY_WINDOWS("burn-my-windows@schneegans.github.com", Kind.EXTENSION, "Burn My Windows", "Simon Schneegans", about = R.string.ext_burn_my_windows, page = "4679/burn-my-windows"),
        COVERFLOW("CoverflowAltTab@palatis.blogspot.com", Kind.EXTENSION, "Coverflow Alt-Tab", "dsheeler", about = R.string.ext_coverflow, page = "97/coverflow-alt-tab", bugs = R.string.ext_coverflow_bugs),
        CLIPBOARD("clipboard-indicator@tudmotu.com", Kind.EXTENSION, "Clipboard Indicator", "Tudmotu", about = R.string.ext_clipboard, page = "779/clipboard-indicator"),
        MAGIC_LAMP("compiz-alike-magic-lamp-effect@hermes83.github.com", Kind.EXTENSION, "Compiz alike magic lamp effect", "hermes83", about = R.string.ext_magic_lamp, page = "3740/compiz-alike-magic-lamp-effect"),
        WOBBLY("compiz-windows-effect@hermes83.github.com", Kind.EXTENSION, "Compiz windows effect", "hermes83", about = R.string.ext_wobbly, page = "3210/compiz-windows-effect"),
        DDTERM("ddterm@amezin.github.com", Kind.EXTENSION, "ddterm", "amezin", about = R.string.ext_ddterm, page = "3780/ddterm"),
        ADD_TO_DESKTOP("add-to-desktop@tommimon.github.com", Kind.EXTENSION, "Add to Desktop", "Tommimon", about = R.string.ext_add_to_desktop, page = "3240/add-to-desktop"),
        USER_THEMES("user-theme@gnome-shell-extensions.gcampax.github.com", Kind.EXTENSION, "User Themes", "fmuellner", about = R.string.ext_user_themes, page = "19/user-themes"),
    }

    sealed interface Doing {
        data object Waiting : Doing
        data class Busy(val part: Float?) : Doing
        data class Failed(val why: String) : Doing
    }

    /**
     * [here]: with their versions. [using]: a pointer's or icons' id; none: Ubuntu's own; "?": something that the user chose in Ubuntu.
     * [later]: extensions with a newer or mended version, which GNOME takes when it starts.
     * [broken]: extensions with known bugs that [fix] mends; [fixed]: those where it has. [known]: Ubuntu was asked; [why]: it could not be.
     */
    data class State(
        val known: Boolean = false, val here: Map<Look, String> = emptyMap(), val using: Map<Kind, String> = emptyMap(),
        val on: Set<Look> = emptySet(), val later: Set<Look> = emptySet(),
        val broken: Set<Look> = emptySet(), val fixed: Set<Look> = emptySet(), val doing: Map<Look, Doing> = emptyMap(), val why: String? = null,
    )

    private val prefs = app.getSharedPreferences("looks", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(State())
    private val _auto = MutableStateFlow(prefs.getBoolean("auto", true))
    private val _checked = MutableStateFlow(prefs.getLong("checked", 0))
    private val one = Mutex()                   // the script changes the same folders and settings each time

    val state: StateFlow<State> = _state
    /** Newer versions are installed by themselves. */
    val auto: StateFlow<Boolean> = _auto
    /** When all was last seen to be the newest; 0: never. */
    val checked: StateFlow<Long> = _checked
    val waiting: Boolean get() = _state.value.doing.containsValue(Doing.Waiting)

    /** Asks Ubuntu what it has. */
    fun look() {
        if (!LinuxSession.installed(app)) return _state.update { State() }
        try {
            app.ubuntu.refresh()
            val said = app.ubuntu.run(SCRIPT)
            _state.update { read(said, it.doing).copy(known = true) }
        } catch (e: Exception) {
            Log.w(TAG, "look", e)
            _state.update { it.copy(why = "${e.message}") }
        }
    }

    /** Installs it in its newest version and puts it in use. In the download service, which Android lets go on. */
    fun get(l: Look) {
        _state.update { it.copy(doing = it.doing + (l to Doing.Waiting)) }
        IsoDownloadService.start(app)
    }

    /** What [get] has asked for. Runs in the download service. */
    suspend fun work(note: (Look, Float?) -> Unit) = withContext(Dispatchers.IO) {
        while (true) {
            val l = _state.value.doing.entries.firstOrNull { it.value == Doing.Waiting }?.key ?: break
            one.withLock { run("get", l) { note(l, it) } }
        }
    }

    fun use(l: Look) = now(l, "use") { it.copy(using = it.using + (l.kind to l.id)) }
    fun plain(kind: Kind) = now(null, "use", kind.key) { it.copy(using = it.using - kind) }
    fun switch(l: Look, on: Boolean) = now(l, if (on) "on" else "off") { it.copy(on = if (on) it.on + l else it.on - l) }
    /** Mends the bugs that the script knows. Where GNOME has the extension in use already, from Ubuntu's next start. */
    fun fix(l: Look) = now(l, "fix") { it.copy(broken = it.broken - l) }
    fun remove(l: Look) = now(l, "remove") { s -> s.copy(here = s.here - l, on = s.on - l, using = s.using.filterValues { it != l.id }) }

    /** Something quick: the page shows it as [then] at once, and afterwards how it is. */
    private fun now(l: Look?, what: String, id: String = l!!.id, then: (State) -> State) {
        _state.update { then(it).copy(doing = if (l == null) it.doing else it.doing - l) }
        app.controller.scope.launch(Dispatchers.IO) {
            one.withLock { run(what, l, id) {} }
        }
    }

    private fun run(what: String, l: Look?, id: String = l!!.id, show: (Float?) -> Unit) {
        fun doing(d: Doing?) { if (l != null) _state.update { it.copy(doing = if (d == null) it.doing - l else it.doing + (l to d)) } }
        try {
            if (what == "get") { doing(Doing.Busy(null)); show(null) }
            var failed: String? = "?"
            val said = follow(what, id) { line ->
                when (line.substringBefore(' ')) {
                    "@progress" -> { val part = line.substringAfter(' ').toFloat() / 100; doing(Doing.Busy(part)); show(part) }
                    "@done" -> failed = null
                    "@failed" -> failed = line.split(' ', limit = 3).getOrElse(2) { "" }
                }
            }
            failed?.let { Log.w(TAG, "$what $id: ${said.joinToString("\n")}") }
            look()
            doing(failed?.let { Doing.Failed(if (it == "?") said.lastOrNull().orEmpty() else it) })
        } catch (e: Exception) {
            Log.w(TAG, "$what $id", e)
            doing(Doing.Failed("${e.message}"))
        }
    }

    /** Gives the last lines that are not for the app. */
    private fun follow(vararg what: String, hear: (String) -> Unit): List<String> {
        app.ubuntu.refresh()
        val said = ArrayDeque<String>()
        val p = app.ubuntu.start("/usr/bin/setsid", SCRIPT, *what)
        p.inputStream.bufferedReader().forEachLine { if (it.startsWith("@")) hear(it) else if (it.isNotBlank()) { said += it; if (said.size > LINES) said.removeFirst() } }
        p.waitFor()
        return said
    }

    fun auto(on: Boolean) {
        prefs.edit().putBoolean("auto", on).apply()
        _auto.value = on
        if (on) keepNew()
    }

    /** Once a day, when the app is opened, and not over a network that costs money: installs newer versions of what is here. */
    fun keepNew() {
        app.controller.scope.launch(Dispatchers.IO) {
            if (one.isLocked) return@launch                                                  // the next time then
            one.withLock {
                val metered = app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered          // also: there is none
                if (!_auto.value || metered || !LinuxSession.installed(app) || System.currentTimeMillis() - _checked.value in 0 until DAY) return@launch
                runCatching {
                    look()
                    if (_state.value.here.isEmpty()) return@launch
                    var failed = false
                    val said = follow("update", *Look.entries.filter { it.kind == Kind.EXTENSION }.map { it.id }.toTypedArray()) {
                        if (it.startsWith("@failed")) failed = true
                        if (!it.startsWith("@progress")) Log.i(TAG, it)
                    }
                    if (failed || said.any { "Traceback" in it }) Log.w(TAG, "update: ${said.joinToString("\n")}")
                    else { _checked.value = System.currentTimeMillis(); prefs.edit().putLong("checked", _checked.value).apply() }
                    look()
                }.onFailure { Log.w(TAG, "update", it) }
            }
        }
    }

    companion object {
        private const val TAG = "VMableLooks"
        private const val SCRIPT = "/usr/local/bin/vmable-look"
        private const val LINES = 40
        private const val DAY = 24 * 3600_000L

        /** What the script says about how things are. */
        fun read(lines: List<String>, doing: Map<Look, Doing> = emptyMap()): State {
            val words = lines.filter { it.startsWith("@") }.map { it.drop(1).split(' ') }
            fun looks(what: String) = words.filter { it[0] == what }.mapNotNull { w -> Look.entries.firstOrNull { it.id == w.getOrNull(1) }?.let { it to w.getOrElse(2) { "" } } }
            return State(
                here = looks("here").toMap(), on = looks("on").mapTo(HashSet()) { it.first }, later = looks("later").mapTo(HashSet()) { it.first },
                broken = looks("fix").mapTo(HashSet()) { it.first }, fixed = looks("fixed").mapTo(HashSet()) { it.first }, doing = doing,
                using = words.filter { it[0] == "using" && it.size == 3 }.mapNotNull { w -> Kind.entries.firstOrNull { it.key == w[1] }?.let { it to w[2] } }.toMap(),
            )
        }
    }
}
