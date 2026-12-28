package com.vmable.dev.linux

import android.graphics.RectF
import android.text.InputType
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Android's on-screen keyboard for Ubuntu's text fields. The other end is our extension in GNOME Shell
 * (native/guest/usr/local/share/gnome-shell/extensions): it enters the text and says when a field wants a keyboard.
 */
class TextInput : Service {
    enum class Want { NOTHING, KEYBOARD, TOGGLE }           // as Clutter.InputPanelState

    /** A finger touched a text field, or the field is gone. */
    val wanted = MutableSharedFlow<Want>(extraBufferCapacity = 8)
    /** Where the caret is, as parts of the screen; null until a field has told. */
    val caret = MutableStateFlow<RectF?>(null)
    /** What is to be typed there, as Android's InputType. */
    @Volatile var type = TEXT; private set

    /** "Natural scrolling" is on for mice in Ubuntu's settings: it turns every wheel round. */
    @Volatile var wheelTurned = false; private set

    /** Caps Lock as Ubuntu has it; null: not known, or the key does something else there. */
    @Volatile var capsLock: Boolean? = null; private set

    /** The window in use belongs to a program for drawing or writing by hand. */
    @Volatile var drawing = false; private set

    @Volatile private var bus: Bus? = null       // from when Ubuntu's session is up

    override fun start(system: Bus, session: Bus) {
        bus = session
        session.export("/com/vmable/Keyboard") {
            iface("com.vmable.Keyboard") {
                method("Want", "uu") {
                    type = typeFor(it.arg<Long>(1).toInt())
                    wanted.tryEmit(Want.entries[it.arg<Long>(0).toInt().coerceIn(0, 2)])
                    emptyList()
                }
                method("Caret", "dddd") {
                    val (x, y, width, height) = List(4) { i -> it.arg<Double>(i).toFloat() }
                    caret.value = RectF(x, y, x + width, y + height)
                    emptyList()
                }
                method("Wheel", "b") { wheelTurned = it.arg(0); emptyList() }
                method("Drawing", "b") { drawing = it.arg(0); emptyList() }
                method("CapsLock", "u") { capsLock = when (it.arg<Long>(0)) { 0L -> false; 1L -> true; else -> null }; emptyList() }
            }
        }
        session.own("com.vmable.Desktop")
    }

    /**
     * Enters [text] where the caret is; [composing]: it is a word that is not finished and may still be taken back.
     * Waits until it is done, so that a key after it comes after it. False: nobody there to take it.
     */
    fun enter(text: String, composing: Boolean): Boolean {
        val bus = bus ?: return false
        return try {
            bus.call("org.gnome.Shell", "/com/vmable/Typing", "com.vmable.Typing", if (composing) "Compose" else "Commit", "s", listOf(text), timeoutMs = 2000)
            true
        } catch (_: java.util.concurrent.TimeoutException) {
            true        // GNOME is busy and will still do it: not a second time
        } catch (e: Exception) {
            Log.w("VMableText", "not entered: $e")      // no word of what was typed
            false
        }
    }

    companion object {
        const val TEXT = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

        /** Clutter.InputContentPurpose (clutter-enums.h) in Android's words. */
        fun typeFor(purpose: Int) = when (purpose) {
            2 -> InputType.TYPE_CLASS_NUMBER                                                            // DIGITS
            3 -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED     // NUMBER
            4 -> InputType.TYPE_CLASS_PHONE
            5 -> TEXT or InputType.TYPE_TEXT_VARIATION_URI
            6 -> TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            7 -> TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            8 -> TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else -> TEXT
        }
    }
}
