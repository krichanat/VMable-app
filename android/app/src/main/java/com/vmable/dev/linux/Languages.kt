package com.vmable.dev.linux

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.IsoDownloadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * The language of Ubuntu: of GNOME, its programs and the formats of dates. English, unless the user chooses another one here or in
 * Ubuntu's own settings; both write it to the same place. What a language needs comes from Ubuntu's archive (usr/local/bin/vmable-apps).
 * Programs learn the language when they start, so a desktop that runs keeps the old one until it starts again.
 */
class Languages(private val app: VmableApp) {
    /** [id]: the name of its locale in Ubuntu, without the ".UTF-8". */
    data class Language(val id: String) {
        val locale: Locale = id.split('_').let { (l, c) -> Locale.Builder().setLanguage(l).setRegion(c).build() }

        /** Its name in [inside], by default in itself. The country only where there is more than one of the language. */
        fun name(inside: Locale = locale): String = when {
            locale.language == "zh" -> Locale.forLanguageTag(if (locale.country == "TW") "zh-Hant" else "zh-Hans").getDisplayName(inside)
            ALL.count { it.locale.language == locale.language } > 1 -> locale.getDisplayName(inside)
            else -> locale.getDisplayLanguage(inside)
        }.replaceFirstChar { it.titlecase(inside) }
    }

    sealed interface Doing {
        data class Busy(val part: Float?) : Doing
        data class Failed(val why: String) : Doing
    }

    /** [here]: those that Ubuntu has; null: it has not been asked. [chosen]: for the next start. [wanted]: is being installed, and chosen then.
     *  [used]: what the desktop was started with last. */
    data class State(val here: Set<String>? = null, val chosen: String = DEFAULT, val wanted: String? = null, val doing: Doing? = null, val used: String? = null)

    private val prefs = prefs(app)
    private val _state = MutableStateFlow(State(chosen = chosen(app), wanted = prefs.getString("wantedLanguage", null)))
    // Ubuntu's settings may change it, too. The preferences do not hold on to this, so it is kept here.
    private val follow = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == KEY) _state.update { it.copy(chosen = chosen(app)) } }.also(prefs::registerOnSharedPreferenceChangeListener)

    val state: StateFlow<State> = _state
    val waiting: Boolean get() = _state.value.let { it.wanted != null && it.doing !is Doing.Failed }

    /** For the desktop that starts now. */
    fun begin(): String = locale(app).also { l -> _state.update { it.copy(used = l.substringBefore('.')) } }

    /** Asks Ubuntu which it has. */
    fun look() {
        if (!LinuxSession.installed(app)) return _state.update { it.copy(here = null) }
        app.ubuntu.refresh()
        val here = app.ubuntu.run(SCRIPT, "languages").filter { it.startsWith("@have ") }.mapTo(HashSet()) { it.substringAfter(' ') }
        _state.update { it.copy(here = here) }
    }

    /** For the next start of Ubuntu; installed first if it is not here yet. */
    fun choose(l: Language) {
        if (_state.value.here?.contains(l.id) == true) { want(null); prefs.edit().putString(KEY, "${l.id}.UTF-8").apply() }
        else { want(l.id); IsoDownloadService.start(app) }
    }

    private fun want(id: String?) {
        prefs.edit().putString("wantedLanguage", id).apply()
        _state.update { it.copy(wanted = id, doing = if (id == null) null else Doing.Busy(null)) }
    }

    /** Installs what [choose] has asked for. Runs in the download service. */
    suspend fun work(note: (Language, Float?) -> Unit) = withContext(Dispatchers.IO) {
        while (waiting && LinuxSession.installed(app)) {
            val id = _state.value.wanted ?: break
            val l = Language(id)
            // The user may choose another one meanwhile: then this one is only installed.
            fun doing(d: Doing) = _state.update { if (it.wanted == id) it.copy(doing = d) else it }
            var why: String? = ""
            try {
                app.ubuntu.refresh()
                doing(Doing.Busy(null)); note(l, null)
                val said = ArrayDeque<String>()
                val p = app.ubuntu.start("/usr/bin/setsid", SCRIPT, id)
                p.inputStream.bufferedReader().forEachLine { line ->
                    when (line.substringBefore(' ')) {
                        "@progress" -> (line.substringAfter(' ').toFloat() / 100).let { doing(Doing.Busy(it)); note(l, it) }
                        "@have" -> why = null
                        "@failed" -> why = line.split(' ', limit = 3).getOrElse(2) { "" }
                        else -> { said += line; if (said.size > LINES) said.removeFirst() }
                    }
                }
                val code = p.waitFor()
                if (why != null) Log.w(TAG, "$id: $code\n${said.joinToString("\n")}")
                if (why?.isEmpty() == true) why = "exit code $code"
                look()
            } catch (e: Exception) {
                Log.w(TAG, id, e)
                why = "${e.message}"
            }
            if (_state.value.wanted != id) continue
            why?.let { doing(Doing.Failed(it)) } ?: choose(l)
        }
    }

    companion object {
        private const val TAG = "VMableLinux"
        private const val SCRIPT = "/usr/local/bin/vmable-apps"
        private const val LINES = 40
        const val DEFAULT = "en_US"
        /** What org.freedesktop.Accounts keeps for Ubuntu's settings (Machine.kt). */
        private const val KEY = "userLanguage"
        private fun prefs(context: Context) = context.getSharedPreferences("linux", Context.MODE_PRIVATE)

        /** As programs want it. Ubuntu's settings may have written one that is not in our list. */
        private fun locale(context: Context): String = prefs(context).getString(KEY, null).orEmpty().ifEmpty { "$DEFAULT.UTF-8" }
        private fun chosen(context: Context) = locale(context).substringBefore('.')

        /** Those with GNOME in them that Ubuntu 26.10 has a language pack for, and that many people speak. */
        val ALL = ("en_US en_GB th_TH ar_EG bg_BG bn_BD ca_ES cs_CZ da_DK de_DE el_GR es_ES es_MX et_EE fa_IR fi_FI fr_FR he_IL hi_IN hr_HR hu_HU id_ID it_IT ja_JP ka_GE " +
            "kk_KZ km_KH ko_KR lt_LT lv_LV ms_MY my_MM nb_NO ne_NP nl_NL pl_PL pt_BR pt_PT ro_RO ru_RU sk_SK sl_SI sr_RS sv_SE ta_IN te_IN tr_TR uk_UA vi_VN zh_CN zh_TW").split(' ').map(::Language)

        /** English and the languages of this device first, the others by their names in the app's language. */
        fun ordered(device: List<Locale>, inside: Locale): List<Language> {
            val near = device.map { it.language }
            val by = java.text.Collator.getInstance(inside)
            return ALL.sortedWith(compareBy<Language> { if (it.id == DEFAULT) -1 else near.indexOf(it.locale.language).let { n -> if (n < 0) near.size else n } }.thenBy(by) { it.name(inside) })
        }
    }
}
