package com.vmable.dev.input

import android.content.Context
import androidx.core.content.edit
import kotlin.math.hypot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What the user has made of the touchpad: zones, and what fingers do in them. All places and sizes are parts of the touchpad, 0..1. */
@Serializable
data class TouchMap(
    val on: Boolean = true,
    /** The one on top is first: where zones lie over each other, that one counts. */
    val zones: List<Zone> = emptyList(),
) {
    /** The master switch, as Ubuntu's top bar has it: with nothing switched on it would do nothing, so then all of them go on. */
    fun switched(to: Boolean) = if (to && zones.none { it.on }) copy(on = true, zones = zones.map { it.copy(on = true) }) else copy(on = to)
    fun with(z: Zone) = copy(zones = zones.map { if (it.id == z.id) z else it })
}

enum class ZoneShape { RECTANGLE, ROUNDED, ELLIPSE, DRAWN }

/** What VMable's zone may keep from Ubuntu. */
enum class Usual { POINTER, CLICK, SCROLL, GESTURES }

enum class Move(val slides: Boolean = false) { TAP, DOUBLE_TAP, HOLD, UP(true), DOWN(true), LEFT(true), RIGHT(true) }

@Serializable
data class Rule(val fingers: Int, val move: Move, val action: String)

@Serializable
data class Zone(
    val id: String,
    val name: String,
    val shape: ZoneShape = ZoneShape.RECTANGLE,
    val x: Float, val y: Float, val w: Float, val h: Float,
    val on: Boolean = true,
    /** Ubuntu's ids of programs (org.gnome.Nautilus.desktop); empty: in all of them. */
    val apps: List<String> = emptyList(),
    val rules: List<Rule> = emptyList(),
    /** Does not work here, besides what [rules] say. */
    val blocked: Set<Usual> = emptySet(),
    /** Of a [ZoneShape.DRAWN] one: a [Mask], as text. It fills the zone, however large that is made. */
    val drawn: String = "",
) {
    @Transient val mask: Mask? = if (drawn.isEmpty()) null else Mask.of(drawn)

    fun rule(fingers: Int, move: Move) = rules.firstOrNull { it.fingers == fingers && it.move == move && Commands.allowed(it.move, it.action) }

    /** One for each move: a new one takes the place of the old. [action] null: none. */
    fun with(fingers: Int, move: Move, action: String?) =
        copy(rules = rules.filterNot { it.fingers == fingers && it.move == move } + listOfNotNull(action?.let { Rule(fingers, move, it) }))

    /** [wide], [high]: the touchpad in mm, as round corners are round there. */
    fun contains(px: Float, py: Float, wide: Float, high: Float): Boolean {
        if (px < x || px > x + w || py < y || py > y + h) return false
        val halfW = w * wide / 2; val halfH = h * high / 2
        val dx = kotlin.math.abs(px - x - w / 2) * wide; val dy = kotlin.math.abs(py - y - h / 2) * high
        return when (shape) {
            ZoneShape.RECTANGLE -> true
            ZoneShape.DRAWN -> mask?.contains((px - x) / w, (py - y) / h) ?: true
            ZoneShape.ELLIPSE -> halfW > 0 && halfH > 0 && hypot(dx / halfW, dy / halfH) <= 1
            ZoneShape.ROUNDED -> {
                val r = ROUND * 2 * minOf(halfW, halfH)
                val cx = dx - (halfW - r); val cy = dy - (halfH - r)
                cx <= 0 || cy <= 0 || hypot(cx, cy) <= r
            }
        }
    }

    companion object {
        /** Of the shorter side. */
        const val ROUND = 0.25f
        /** Smaller cannot be hit, and not be taken hold of in the editor. */
        const val LEAST = 0.02f
    }
}

/** The map as it is kept in the app's settings. */
class TouchMaps(context: Context) {
    private val prefs = context.getSharedPreferences("touchmap", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; coerceInputValues = true }
    private val _map = MutableStateFlow(prefs.getString("map", null)?.let { runCatching { json.decodeFromString<TouchMap>(it) }.getOrNull() } ?: TouchMap())
    val map: StateFlow<TouchMap> = _map

    fun change(how: (TouchMap) -> TouchMap) = synchronized(this) {
        val now = how(_map.value)
        if (now != _map.value) {
            _map.value = now
            prefs.edit { putString("map", json.encodeToString(now)) }
        }
    }
}
