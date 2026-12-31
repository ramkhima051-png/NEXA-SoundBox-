package com.nexa.soundbox.core

import java.util.concurrent.ConcurrentHashMap

data class PaymentEvent(
    val id: String,
    val amount: Double,
    val sender: String,
    val appSource: String, // PhonePe, GPay, Paytm, BHIM, Webhook
    val timestamp: Long = System.currentTimeMillis(),
    val verifiedBy: String = "NOTIFICATION" // NOTIFICATION / SMS / WEBHOOK
)

object PaymentGuard {
    private val seenIds = ConcurrentHashMap<String, Long>()
    private const val DEDUP_WINDOW_MS = 12_000L

    fun shouldAnnounce(event: PaymentEvent): Boolean {
        val now = System.currentTimeMillis()
        // पुरानी एंट्री साफ़ करें
        seenIds.entries.removeIf { now - it.value > 60_000L }

        val key = "${event.id}_${event.amount}_${event.appSource}"
        val lastSeen = seenIds[key]
        if (lastSeen != null && (now - lastSeen) < DEDUP_WINDOW_MS) {
            return false // डुप्लिकेट अलर्ट ब्लॉक
        }
        seenIds[key] = now
        return event.amount > 0.0
    }

    fun formatHindiSpeech(amount: Double, source: String, template: String): String {
        val cleanAmt = if (amount % 1.0 == 0.0) amount.toInt().toString() else String.format("%.2f", amount)
        return template
            .replace("{amount}", cleanAmt)
            .replace("{source}", source)
    }
}
