package com.vmable.dev.linux

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.vmable.dev.R
import com.vmable.dev.VmableApp
import com.vmable.dev.engine.NativeBridge
import com.vmable.dev.input.Slide
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

/**
 * What the touchpad's zones do (input/TouchMapper.kt finds out which), and their switch in Ubuntu's top bar. Keys and buttons go in the
 * way of a keyboard on the table; the rest is done by our extension in GNOME Shell (mapping.js).
 */
class Mapping(private val linux: LinuxSession) : Service {
    private val app = linux.context.applicationContext as VmableApp
    private val maps = app.touchMaps
    private val thread = HandlerThread("touch-mapping").apply { start() }
    private val hands = Handler(thread.looper)
    private var bus: Bus? = null
    private var watch: Job? = null
    /** Counts up when the shell asks, as after a start of its own. */
    private val asked = MutableStateFlow(0)

    /** The program whose window is in use. */
    val program = MutableStateFlow("")
    /** "4G" or "5G" while Android is online with it, and more words about it (Networks.kt). */
    val signal = MutableStateFlow("" to "")

    override fun start(system: Bus, session: Bus) {
        bus = session
        session.export(PATH) {
            iface(NAME) {
                method("Ready") { asked.value++; emptyList() }
                method("Program", "s") { program.value = it.arg(0); emptyList() }
                method("Switch", "b") { c -> maps.change { it.switched(c.arg(0)) }; emptyList() }
                method("SwitchZone", "sb") { c ->
                    maps.change { m -> m.copy(zones = m.zones.map { if (it.id == c.arg<String>(0)) it.copy(on = c.arg(1)) else it }) }
                    emptyList()
                }
            }
        }
        val scope = app.controller.scope
        watch = scope.launch {
            launch {
                combine(maps.map, asked) { m, _ -> m }.collect { m ->
                    tell("Show", "sba(ssb)", listOf(app.getString(R.string.mapping_tile), m.on, m.zones.map { listOf(it.id, it.name, it.on) }))
                }
            }
            launch { combine(signal, asked) { s, _ -> s }.collect { (what, more) -> tell("Signal", "ss", listOf(what, more)) } }
        }
    }

    override fun stop() { watch?.cancel(); bus?.unexport(PATH); bus = null; thread.quitSafely() }

    fun run(action: String) { hands.post { now(action) } }

    private var volume = 0f
    private var light = 0f
    /** Many small moves become one while the last is still under way. */
    fun slide(what: Slide, mm: Float) = synchronized(this) {
        if (volume == 0f && light == 0f) hands.post(slid)
        if (what == Slide.VOLUME) volume += mm / FULL else light += mm / FULL
    }
    private val slid = Runnable {
        val (v, l) = synchronized(this) { (volume to light).also { volume = 0f; light = 0f } }
        if (v != 0f) tellNow("Slide", "sd", listOf("volume", v.toDouble()))
        if (l != 0f) tellNow("Slide", "sd", listOf("brightness", l.toDouble()))
    }

    private fun now(action: String) {
        val what = action.substringAfter(':')
        when (action.substringBefore(':')) {
            "key" -> press(what.split('+').mapNotNull { it.toIntOrNull() }) {}
            "mouse" -> what.split(',').mapNotNull { it.toIntOrNull() }.forEach { NativeBridge.button(it, true); Thread.sleep(STEP); NativeBridge.button(it, false); Thread.sleep(STEP) }
            // GNOME turns every wheel round with "natural scrolling"
            "wheel" -> press(listOf(CTRL)) { NativeBridge.fineWheel(if ((what == "in") != linux.text.wheelTurned) 120 else -120, 0) }
            else -> tellNow("Run", "s", listOf(action))
        }
    }

    private fun press(keys: List<Int>, meanwhile: () -> Unit) {
        keys.forEach { NativeBridge.key(it, true) }
        Thread.sleep(STEP)
        meanwhile()
        Thread.sleep(STEP)
        keys.asReversed().forEach { NativeBridge.key(it, false) }
    }

    private fun tell(member: String, sig: String, args: List<Any>) { hands.post { tellNow(member, sig, args) } }
    private fun tellNow(member: String, sig: String, args: List<Any>) {
        runCatching { bus?.call("org.gnome.Shell", PATH, NAME, member, sig, args, timeoutMs = 2000) }.onFailure { Log.i("VMableMapping", "$member: ${it.message}") }
    }

    private companion object {
        const val NAME = "com.vmable.Mapping"
        const val PATH = "/com/vmable/Mapping"
        const val CTRL = 29
        const val STEP = 12L        // ms: programs see a key go down and up
        const val FULL = 60f        // mm from silent to loud
    }
}
