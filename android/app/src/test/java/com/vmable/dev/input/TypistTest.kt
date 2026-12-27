package com.vmable.dev.input

import org.junit.Assert.assertEquals
import org.junit.Test

class TypistTest {
    private val log = ArrayList<String>()
    private fun typist(takes: Boolean?) = Typist({ code, down -> log += (if (down) "+" else "-") + code }, { if (it in 'a'..'z') 100 + (it - 'a') to false else if (it in 'A'..'Z') 100 + (it - 'A') to true else null },
        { it.run() }, { if (it > 12) log += "wait" }).apply {
        if (takes != null) asText = { text, composing -> log += (if (composing) "~" else "=") + text; takes }
    }

    @Test fun `Ubuntu gets text as text, Thai too`() {
        typist(true).text("สวัสดี ab")
        assertEquals(listOf("=สวัสดี ab"), log)
    }

    @Test fun `line ends and tabs are keys, and the text after a key waits for it`() {
        typist(true).text("ก\nข\t")
        assertEquals(listOf("=ก", "+28", "-28", "wait", "=ข", "+15", "-15"), log)
    }

    @Test fun `backspace before new text does not come after it`() {
        typist(true).run { stroke(KeyMap.KEY_BACKSPACE, 2); text("กา") }
        assertEquals(listOf("+14", "-14", "+14", "-14", "wait", "=กา"), log)
    }

    @Test fun `a composed word is shown, then entered once`() {
        typist(true).run { compose("ก"); compose("กำ"); text("กำ") }
        assertEquals(listOf("~ก", "~กำ", "=กำ"), log)
    }

    @Test fun `a virtual machine gets keys`() {
        typist(null).text("aB")
        assertEquals(listOf("+100", "-100", "+42", "+101", "-101", "-42"), log)
    }

    @Test fun `keys too when nobody took the text`() {
        typist(false).text("a")
        assertEquals(listOf("=a", "+100", "-100"), log)
    }
}
