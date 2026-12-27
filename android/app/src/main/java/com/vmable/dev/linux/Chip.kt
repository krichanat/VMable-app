package com.vmable.dev.linux

import android.os.Build
import java.io.File

/** What the device's processor and GPU are called, for Ubuntu (vmable-devices). Linux only knows the cores, one by one. */
object Chip {
    // Android gives the part number only. The names are Qualcomm's.
    private val snapdragon = mapOf(
        "SM8750" to "8 Elite", "SM8735" to "8s Gen 4", "SM8650" to "8 Gen 3", "SM8635" to "8s Gen 3", "SM8550" to "8 Gen 2", "SM8475" to "8+ Gen 1",
        "SM8450" to "8 Gen 1", "SM8350" to "888", "SM8250" to "865", "SM8150" to "855", "SM7750" to "7 Gen 4", "SM7675" to "7+ Gen 3", "SM7550" to "7 Gen 3", "SM7475" to "7+ Gen 2",
    )

    fun cpu(): String {
        val model = Build.SOC_MODEL
        if (model == Build.UNKNOWN) return ""
        val maker = when (Build.SOC_MANUFACTURER) { "QTI", "Qualcomm" -> "Qualcomm"; Build.UNKNOWN -> ""; else -> Build.SOC_MANUFACTURER }
        val name = snapdragon[model.take(6)] ?: return "$maker $model".trim()
        // The faster SM8650 has a core at 3.4 GHz, the usual one 3.3.
        val leading = model == "SM8650" && fastest() >= 3_390_000
        return "$maker Snapdragon $name${if (leading) " Leading Version" else ""} ($model${if (leading) "-AC" else ""})"
    }

    fun gpu(): String {
        val name = runCatching { File("/sys/class/kgsl/kgsl-3d0/gpu_model").readText() }.getOrDefault("")
        return Regex("Adreno(\\d+)").find(name)?.let { "Adreno ${it.groupValues[1]}" }.orEmpty()
    }

    /** A Mali: Ubuntu's OpenGL then goes to Android's own driver, through a server in this app (GpuServer). */
    fun isMali() = File("/dev/mali0").canWrite() && !File("/dev/kgsl-3d0").exists()

    /** Is there a GPU we can use: a Mali, or an Adreno of the 600 series or later? (The name may be hidden; then hope.) */
    fun canDraw() = isMali() || File("/dev/kgsl-3d0").exists() && gpu().substringAfter(' ', "").let { it.length != 3 || it >= "600" }

    private fun fastest() = (0 until Runtime.getRuntime().availableProcessors()).maxOf {
        runCatching { File("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq").readText().trim().toInt() }.getOrDefault(0)
    }
}
