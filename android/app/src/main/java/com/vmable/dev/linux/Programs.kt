package com.vmable.dev.linux

import android.content.Context
import java.io.File

/** Ubuntu's programs as its menu has them, read from their .desktop files. Ubuntu need not run. */
object Programs {
    data class Program(val id: String, val name: String)

    fun all(context: Context, language: String): List<Program> {
        val root = LinuxSession.root(context)
        // As GNOME looks for them: the first with a name counts, and one that is hidden hides the others.
        val places = listOf("home/ubuntu/.local/share", "home/ubuntu/.local/share/flatpak/exports/share", "var/lib/flatpak/exports/share", "usr/local/share", "usr/share", "var/lib/snapd/desktop")
        return places.flatMap { File(root, "$it/applications").listFiles { f -> f.name.endsWith(".desktop") }.orEmpty().toList() }
            .distinctBy { it.name }
            .mapNotNull { f -> runCatching { name(f.readLines(), language) }.getOrNull()?.let { Program(f.name, it) } }
            .sortedBy { it.name.lowercase() }
    }

    /** Null: not for the menu. */
    fun name(lines: List<String>, language: String): String? {
        val entry = lines.dropWhile { it.trim() != "[Desktop Entry]" }.drop(1).takeWhile { !it.startsWith("[") }
        fun value(key: String) = entry.firstOrNull { it.substringBefore('=').trim() == key }?.substringAfter('=')?.trim()
        if (value("NoDisplay") == "true" || value("Hidden") == "true" || value("Type").let { it != null && it != "Application" }) return null
        if (value("OnlyShowIn")?.split(';')?.none { it == "GNOME" || it == "ubuntu" } == true) return null
        return value("Name[$language]") ?: value("Name")
    }
}
