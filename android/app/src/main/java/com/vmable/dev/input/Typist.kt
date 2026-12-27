package com.vmable.dev.input

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * What Android's on-screen keyboard types, one thing after the other. Ubuntu takes text as text ([asText]), whatever
 * layout is chosen there; a virtual machine, and Ubuntu when that fails, gets the keys of a US keyboard: Latin letters only.
 */
class Typist(
    private val key: (code: Int, down: Boolean) -> Unit,
    private val keyOf: (Char) -> Pair<Int, Boolean>?,
    private val queue: Executor = Executors.newSingleThreadExecutor(),
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    /** Enters text, or shows a word that is still being composed; returns when that is done. False: nobody took it. */
    @Volatile var asText: ((text: String, composing: Boolean) -> Boolean)? = null
    private var keyBefore = false

    fun text(text: String) = queue.execute {
        for (part in text.split(BREAKS)) when (part) {
            "" -> Unit
            "\n" -> stroke(KeyMap.KEY_ENTER)
            "\t" -> stroke(KeyMap.KEY_TAB)
            else -> if (!offer(part, false)) for (c in part) keyOf(c)?.let { (code, shift) -> stroke(code, shift) }
        }
    }

    fun compose(word: String) = queue.execute { offer(word, true) }
    fun press(code: Int, down: Boolean) = queue.execute { edge(code, down) }
    fun stroke(code: Int, times: Int) = queue.execute { repeat(times) { stroke(code) } }

    private fun offer(text: String, composing: Boolean): Boolean {
        val take = asText ?: return false
        if (keyBefore) pause(KEY_WAY_MS)
        keyBefore = false
        return take(text, composing)
    }

    private fun stroke(code: Int, shift: Boolean = false) {
        if (shift) edge(KeyMap.KEY_LEFTSHIFT, true)
        edge(code, true)
        edge(code, false)
        if (shift) edge(KeyMap.KEY_LEFTSHIFT, false)
    }

    /** Paced, so that the poll of a virtual USB keyboard sees every press: down and up inside one poll would be lost. */
    private fun edge(code: Int, down: Boolean) {
        key(code, down)
        keyBefore = true
        pause(EDGE_MS)
    }

    private companion object {
        val BREAKS = Regex("(?<=[\n\t])|(?=[\n\t])")
        const val EDGE_MS = 12L
        /** A key goes a longer way through GNOME (its input thread, IBus) than text does, and must not be overtaken. */
        const val KEY_WAY_MS = 40L
    }
}

/** What Android's keyboard talks to. Ubuntu has the text; only a word that is still being composed is kept here. */
class TypistConnection(view: View, private val typist: Typist) : BaseInputConnection(view, false) {
    private var word = ""

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
        word = ""
        typist.text(text.toString())
        return true
    }
    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
        word = text.toString()
        typist.compose(word)
        return true
    }
    override fun finishComposingText(): Boolean {
        if (word.isNotEmpty()) typist.text(word)
        word = ""
        return true
    }
    override fun deleteSurroundingText(before: Int, after: Int): Boolean {
        typist.stroke(KeyMap.KEY_BACKSPACE, before)
        typist.stroke(KeyMap.KEY_DELETE, after)
        return true
    }
    override fun deleteSurroundingTextInCodePoints(before: Int, after: Int) = deleteSurroundingText(before, after)
    override fun sendKeyEvent(event: KeyEvent): Boolean {
        val code = KeyMap.linuxCode(event)
        if (code == 0) return false
        typist.press(code, event.action == KeyEvent.ACTION_DOWN)
        return true
    }
}
