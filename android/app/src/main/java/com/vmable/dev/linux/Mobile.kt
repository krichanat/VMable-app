package com.vmable.dev.linux

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.util.Log
import java.util.Locale

/** For the bar on top: the generation ("" on Wi-Fi, as Android does it), more words about it, the bars (0..4) of each SIM, and the data on its way (1 in, 2 out, 3 both). */
data class Signal(val generation: String = "", val words: String = "", val bars: List<Int> = emptyList(), val flow: Int = 0)

/**
 * The mobile network of one SIM as Android sees it (Networks.kt): 4G or 5G, how strong, and
 * where the modem tells it, how far away the mast is. Of the operator only the name is used, on the screen; nothing goes into a log.
 */
internal class Mobile(private val linux: LinuxSession, val sim: Int, private val told: (Mobile) -> Unit) {
    private val phone = linux.context.getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim)
    var bars = 0; private set
    var flow = 0; private set
    /** "5G+", "5G", "4G"...; "": not known. */
    var generation = ""; private set
    /** 0..100, as GNOME's bars want it. */
    var quality = 0; private set
    private var dbm: Int? = null
    val operator: String get() = phone.networkOperatorName.orEmpty()
    val operatorCode: String get() = phone.networkOperator.orEmpty()

    /** As it stands under the button among the quick settings. */
    val words get() = measure().let { metres -> listOfNotNull(generation.ifEmpty { null }, dbm?.let { "$it dBm" }, metres?.let { if (it < 1000) "≈ $it m" else String.format(Locale.ROOT, "≈ %.1f km", it / 1000f) }).joinToString(" · ") }

    private val strength = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
        override fun onSignalStrengthsChanged(s: SignalStrength) {
            // Inside of each of GNOME's five pictures: up to 20, 40, 50, 80 (signalToIcon in its ui/status/network.js)
            val rsrp = s.cellSignalStrengths.mapNotNull { c -> when (c) { is CellSignalStrengthNr -> c.ssRsrp; is CellSignalStrengthLte -> c.rsrp; else -> null } }.filter { it in -150..-20 }.maxOrNull()
            bars = if (OPLUS && rsrp != null) barsOplus(rsrp) else s.level.coerceIn(0, 4)
            quality = BARS[bars]
            // With 5G beside 4G there are two: the one that Android counts is the first that says something
            dbm = s.cellSignalStrengths.map { it.dbm }.firstOrNull { it in -150..-20 }
            told(this@Mobile)
        }
    }
    private val kind = object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
        override fun onDisplayInfoChanged(d: TelephonyDisplayInfo) {
            generation = generation(d.networkType, d.overrideNetworkType)
            told(this@Mobile)
        }
    }

    private val data = object : TelephonyCallback(), TelephonyCallback.DataActivityListener {
        override fun onDataActivity(direction: Int) {
            flow = if (direction in 1..3) direction else 0      // DATA_ACTIVITY_IN, _OUT, _INOUT
            told(this@Mobile)
        }
    }

    fun begin() {
        val here = { r: Runnable -> linux.handler.post(r); Unit }
        for (c in listOf(strength, kind, data)) runCatching { phone.registerTelephonyCallback(here, c) }.onFailure { Log.w("VMable", "the mobile network: ${it.javaClass.simpleName}") }
    }

    fun end() { for (c in listOf(strength, kind, data)) runCatching { phone.unregisterTelephonyCallback(c) } }

    /** How long the signal takes there and back, which the network tells a phone so that it speaks in time. Many modems keep it to themselves. */
    @SuppressLint("MissingPermission")
    private fun measure(): Int? {
        if (!linux.allowed(Manifest.permission.ACCESS_FINE_LOCATION)) return null
        return runCatching {
            phone.allCellInfo.orEmpty().filter { it.isRegistered }.firstNotNullOfOrNull { c ->
                when {
                    c is CellInfoLte -> metresLte(c.cellSignalStrength.timingAdvance)
                    Build.VERSION.SDK_INT >= 34 && c is CellInfoNr -> metresNr((c.cellSignalStrength as CellSignalStrengthNr).timingAdvanceMicros)
                    else -> null
                }
            }
        }.getOrNull()
    }

    companion object {
        private val BARS = intArrayOf(0, 30, 45, 65, 90)

        private val OPLUS get() = Build.MANUFACTURER.uppercase(Locale.ROOT) in listOf("OPPO", "ONEPLUS", "REALME")
        /** ColorOS's own bars go by the signal's strength alone; the level that it gives to apps is often lower. These are its steps, for 4G and 5G. */
        fun barsOplus(rsrp: Int) = listOf(-128, -118, -108, -98).count { rsrp >= it }

        /** One step is 16 of LTE's smallest units of time (1 / 30.72 MHz), there and back: 78 m. */
        fun metresLte(steps: Int) = if (steps in 1..1282) (steps * 78.07).toInt() else null
        /** Microseconds there and back. */
        fun metresNr(micros: Int) = if (micros in 1..1282) (micros * 149.9).toInt() else null

        /** The SIMs that are in and ready, in the order of their slots. */
        fun sims(context: Context): List<Int> {
            val all = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
            return (0 until context.getSystemService(TelephonyManager::class.java).activeModemCount).mapNotNull { slot ->
                if (Build.VERSION.SDK_INT >= 34) SubscriptionManager.getSubscriptionId(slot)
                else @Suppress("DEPRECATION") all.getSubscriptionIds(slot)?.firstOrNull()
            }.filter { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
        }

        @Suppress("DEPRECATION")
        fun generation(type: Int, override: Int) = when {
            override == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "5G+"
            override == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA || override == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE ||
                type == TelephonyManager.NETWORK_TYPE_NR -> "5G"
            type == TelephonyManager.NETWORK_TYPE_LTE || type == TelephonyManager.NETWORK_TYPE_IWLAN -> "4G"
            type in listOf(TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA, TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_TD_SCDMA, TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A,
                TelephonyManager.NETWORK_TYPE_EVDO_B, TelephonyManager.NETWORK_TYPE_EHRPD) -> "3G"
            type in listOf(TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT) -> "2G"
            else -> ""
        }
    }
}
