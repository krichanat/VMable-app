package com.vmable.dev.linux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordTest {
    private fun shadow(field: String) = listOf("root:*:20000:0:99999:7:::", "ubuntu:$field:20000:0:99999:7:::")

    @Test fun `only a hash is a password`() {
        assertTrue(Password.isSet(shadow("\$y\$j9T\$abc\$def")))
        for (none in listOf("*", "!", "!*", "")) assertFalse(none, Password.isSet(shadow(none)))
        assertFalse(Password.isSet(emptyList()))
    }
}
