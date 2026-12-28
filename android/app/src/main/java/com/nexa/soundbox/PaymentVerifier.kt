package com.nexa.soundbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

data class PaymentRecord(
    val id: String,
    val amountPaise: Long,
    val sender: String,
    val appName: String,
    val timestamp: Long,
    val verified: Boolean,
    val utr: String? = null
)

object PaymentVerifier {

    const val ACTION_PAYMENT_UPDATED = "com.nexa.soundbox.ACTION_PAYMENT_UPDATED"

    private const val MAX_AMOUNT_PAISE = 1_000_000_000L // ₹ 1,00,00,000
    private const val DEDUP_WINDOW_MS = 15_000L
    private const val MAX_DEDUP_ENTRIES = 60

    private val TRUSTED_APPS = mapOf(
        "com.phonepe.app" to "PhonePe",
        "com.phonepe.app.business" to "PhonePe Business",
        "com.google.android.apps.nbu.paisa.user" to "Google Pay",
        "com.google.android.apps.nbu.paisa.merchant" to "GPay Business",
        "net.one97.paytm" to "Paytm",
        "com.paytm.business" to "Paytm Business",
        "in.org.npci.upiapp" to "BHIM UPI",
        "com.bharatpe.app" to "BharatPe",
        "in.amazon.mShop.android.shopping" to "Amazon Pay",
        "com.dreamplug.androidapp" to "CRED"
    )

    private val MERCHANT_PACKAGES = setOf(
        "com.phonepe.app.business",
        "com.google.android.apps.nbu.paisa.merchant",
        "com.paytm.business",
        "com.bharatpe.app"
    )

    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val HARD_BLOCKED_REGEX = Regex(
        """(?:\b(?:not\s+received|not\s+credited|unsuccessful|reversed|debited|sent\s+to|paid\s+to|you\s+paid|you\s+sent|transferred\s+to|withdrawn|spent|deducted|requested|collect\s+request|requesting|pay\s+request|failed|declined|expired|cancell?ed|pending|processing|otp|one\s+time\s+password|cashback|scratch\s+card|win\s+up\s+to|voucher|coupon|bonus|reward|loan|credit\s+limit|autopay|mandate|bill\s+due|due\s+date)\b|(?:कटे|भेजे|डेबिट|अनुरोध|विफल|प्राप्त\s+नहीं|नहीं\s+मिले))""",
        RegexOption.IGNORE_CASE
    )

    private val PROMO_ACTION_BLOCKED_REGEX = Regex(
        """\b(?:mobile\s+recharge\s+of|recharge\s+(?:successful|done|completed|of)|special\s+offer|promo\s+offer|offer\s+unlocked)\b""",
        RegexOption.IGNORE_CASE
    )

    private val CREDIT_REGEX = Regex(
        """(?:\b(?:received|credited|paid\s+you|sent\s+you|deposited|money\s+received|payment\s+of\s+(?:₹|rs\.?|inr))\b|(?:प्राप्त|मिले|जमा))""",
        RegexOption.IGNORE_CASE
    )

    private val PREFIX_AMOUNT_REGEX = Regex(
        """(?:₹\.?|\b(?:rs\.?|inr))\s*([0-9]{1,3}(?:,[0-9]{2})*,[0-9]{3}|[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.([0-9]{1,2}))?(?![0-9,])""",
        RegexOption.IGNORE_CASE
    )

    private val SUFFIX_AMOUNT_REGEX = Regex(
        """(?<![0-9,])([0-9]{1,3}(?:,[0-9]{2})*,[0-9]{3}|[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.([0-9]{1,2}))?\s*(?:₹|(?:rs\.?|inr|rupees?)\b|रुपये|रुपए|रु\.?)""",
        RegexOption.IGNORE_CASE
    )

    private val UTR_REGEX = Regex(
        """\b(?:utr|upi\s*ref(?:\s*no)?|ref(?:\s*no|\s*id)?|txn(?:\s*id)?|transaction\s*id)\s*[:#-]?\s*([A-Z0-9]{8,24})\b""",
        RegexOption.IGNORE_CASE
    )

    private val APP_PREFIX_REGEX = Regex(
        """^(?:phonepe(?:\s+business)?|google\s+pay|gpay(?:\s+business)?|paytm(?:\s+business)?|bhim(?:\s+upi)?|bharatpe|amazon\s+pay|cred)\s*[:|-]\s*""",
        RegexOption.IGNORE_CASE
    )

    private val SENDER_BEFORE_VERB_REGEX = Regex(
        """^([\p{L}\p{M}0-9@._-](?:[\p{L}\p{M}0-9@ ._-]{0,34}?))\s+(?:has\s+)?(?:paid\s+you|sent\s+you)\b""",
        RegexOption.IGNORE_CASE
    )

    private val SENDER_AFTER_FROM_REGEX = Regex(
        """\b(?:from|by)\s+([\p{L}\p{M}0-9@._-](?:[\p{L}\p{M}0-9@ ._-]{0,34}))""",
        RegexOption.IGNORE_CASE
    )

    private val SENDER_HINDI_FROM_REGEX = Regex(
        """([\p{L}\p{M}0-9@._-](?:[\p{L}\p{M}0-9@ ._-]{0,34}?))\s+से\s+(?:₹|rs\.?|inr|[0-9])""",
        RegexOption.IGNORE_CASE
    )

    private val SENDER_STOP_WORDS_REGEX = Regex(
        """\b(?:via|on|using|for|to|upi|ref|utr|txn|id|into|in)\b.*""",
        RegexOption.IGNORE_CASE
    )

    private data class DedupEntry(
        val packageName: String,
        val amountPaise: Long,
        val senderKey: String,
        val utr: String?,
        val timestamp: Long
    )

    private val recentEntries = ArrayDeque<DedupEntry>()

    private val indianLocale: Locale = Locale.Builder()
        .setLanguage("en")
        .setRegion("IN")
        .build()

    fun isTrustedPackage(packageName: String): Boolean {
        return TRUSTED_APPS.containsKey(packageName)
    }

    fun verifyAndParse(
        packageName: String,
        title: String,
        body: String,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null
    ): PaymentRecord? {
        val appName = TRUSTED_APPS[packageName] ?: return null
        val combined = "$title $body".trim().replace(WHITESPACE_REGEX, " ")
        if (combined.isBlank()) return null

        val extractedSender = extractSender(title, body)
        val textForBlockCheck = if (extractedSender != null) {
            combined.replace(extractedSender, " ", ignoreCase = true)
        } else {
            combined
        }

        if (HARD_BLOCKED_REGEX.containsMatchIn(textForBlockCheck)) return null
        if (PROMO_ACTION_BLOCKED_REGEX.containsMatchIn(textForBlockCheck)) return null
        if (!CREDIT_REGEX.containsMatchIn(combined)) return null

        val amountPaise = extractAmountPaise(combined) ?: return null
        if (amountPaise <= 0L || amountPaise > MAX_AMOUNT_PAISE) return null

        val utr = extractUtr(combined)
        val sender = extractedSender ?: appName
        val senderKey = if (extractedSender != null) {
            extractedSender.lowercase(Locale.ROOT)
        } else {
            ""
        }

        if (isDuplicate(packageName, amountPaise, senderKey, utr, nowMs, context)) {
            return null
        }

        val isVerified = utr != null || MERCHANT_PACKAGES.contains(packageName)
        return PaymentRecord(
            id = utr ?: UUID.randomUUID().toString(),
            amountPaise = amountPaise,
            sender = sender,
            appName = appName,
            timestamp = nowMs,
            verified = isVerified,
            utr = utr
        )
    }

    private fun extractAmountPaise(text: String): Long? {
        val match = PREFIX_AMOUNT_REGEX.find(text) ?: SUFFIX_AMOUNT_REGEX.find(text) ?: return null
        val wholePart = match.groupValues.getOrNull(1)?.replace(",", "") ?: return null
        val fracPart = match.groupValues.getOrNull(2).orEmpty()
        val normalized = if (fracPart.isEmpty()) wholePart else "$wholePart.$fracPart"
        return try {
            BigDecimal(normalized)
                .multiply(BigDecimal(100))
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
        } catch (_: Exception) {
            null
        }
    }

    private fun extractUtr(text: String): String? {
        return UTR_REGEX.find(text)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT)
    }

    private fun extractSender(title: String, body: String): String? {
        val candidates = listOf(body.trim(), title.trim())
        for (rawText in candidates) {
            if (rawText.isEmpty()) continue
            val stripped = rawText.replace(APP_PREFIX_REGEX, "").trim()

            SENDER_BEFORE_VERB_REGEX.find(stripped)?.groupValues?.getOrNull(1)?.let {
                val cleaned = cleanSenderName(it)
                if (cleaned.isNotEmpty()) return cleaned
            }
            SENDER_AFTER_FROM_REGEX.find(stripped)?.groupValues?.getOrNull(1)?.let {
                val cleaned = cleanSenderName(it)
                if (cleaned.isNotEmpty()) return cleaned
            }
            SENDER_HINDI_FROM_REGEX.find(stripped)?.groupValues?.getOrNull(1)?.let {
                val cleaned = cleanSenderName(it)
                if (cleaned.isNotEmpty()) return cleaned
            }
        }
        return null
    }

    private fun cleanSenderName(raw: String): String {
        return raw.replace(SENDER_STOP_WORDS_REGEX, "")
            .trim(' ', '.', '-', ':', ',', '|')
            .take(32)
    }

    @Synchronized
    private fun isDuplicate(
        packageName: String,
        amountPaise: Long,
        senderKey: String,
        utr: String?,
        nowMs: Long,
        context: Context?
    ): Boolean {
        while (recentEntries.isNotEmpty() && nowMs - recentEntries.first().timestamp > DEDUP_WINDOW_MS) {
            recentEntries.removeFirst()
        }

        val matchesInMemory = recentEntries.any { entry ->
            isSamePayment(entry, packageName, amountPaise, senderKey, utr, nowMs)
        }
        if (matchesInMemory) return true

        if (context != null) {
            val appName = TRUSTED_APPS[packageName].orEmpty()
            val persisted = PaymentStore.getPayments(context)
            val matchesPersisted = persisted.any { rec ->
                if (utr != null && rec.utr != null && rec.utr.equals(utr, ignoreCase = true)) {
                    return@any true
                }
                if (nowMs - rec.timestamp > DEDUP_WINDOW_MS) return@any false
                if (rec.appName != appName || rec.amountPaise != amountPaise) return@any false
                val recSenderKey = if (rec.sender.equals(rec.appName, ignoreCase = true)) {
                    ""
                } else {
                    rec.sender.lowercase(Locale.ROOT)
                }
                senderKey.isEmpty() || recSenderKey.isEmpty() || senderKey == recSenderKey
            }
            if (matchesPersisted) return true
        }

        if (recentEntries.size >= MAX_DEDUP_ENTRIES) {
            recentEntries.removeFirst()
        }
        recentEntries.addLast(
            DedupEntry(
                packageName = packageName,
                amountPaise = amountPaise,
                senderKey = senderKey,
                utr = utr,
                timestamp = nowMs
            )
        )
        return false
    }

    private fun isSamePayment(
        entry: DedupEntry,
        packageName: String,
        amountPaise: Long,
        senderKey: String,
        utr: String?,
        nowMs: Long
    ): Boolean {
        if (utr != null && entry.utr != null) {
            return entry.utr.equals(utr, ignoreCase = true)
        }
        if (nowMs - entry.timestamp > DEDUP_WINDOW_MS) return false
        if (entry.packageName != packageName || entry.amountPaise != amountPaise) return false
        if (senderKey.isNotEmpty() && entry.senderKey.isNotEmpty() && senderKey != entry.senderKey) {
            return false
        }
        return true
    }

    fun formatRupees(amountPaise: Long): String {
        val exactAmount = BigDecimal.valueOf(amountPaise, 2)
        val formatter = NumberFormat.getNumberInstance(indianLocale).apply {
            val hasPaise = amountPaise % 100L != 0L
            minimumFractionDigits = if (hasPaise) 2 else 0
            maximumFractionDigits = 2
        }
        return "₹ ${formatter.format(exactAmount)}"
    }

    fun formatTime(timestamp: Long, nowMs: Long = System.currentTimeMillis()): String {
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val itemCal = Calendar.getInstance().apply { timeInMillis = timestamp }
        val isToday = nowCal.get(Calendar.YEAR) == itemCal.get(Calendar.YEAR) &&
            nowCal.get(Calendar.DAY_OF_YEAR) == itemCal.get(Calendar.DAY_OF_YEAR)
        val pattern = if (isToday) "hh:mm a" else "dd MMM, hh:mm a"
        return SimpleDateFormat(pattern, indianLocale).format(Date(timestamp))
    }

    fun buildSpeechText(record: PaymentRecord, lang: String): String {
        val rupees = record.amountPaise / 100L
        val paise = record.amountPaise % 100L
        return if (lang == "en") {
            val rupeeWord = if (rupees == 1L) "rupee" else "rupees"
            val paisaWord = if (paise == 1L) "paisa" else "paise"
            if (paise == 0L) {
                "Received $rupees $rupeeWord on ${record.appName}"
            } else {
                "Received $rupees $rupeeWord and $paise $paisaWord on ${record.appName}"
            }
        } else {
            val rupeeWord = if (rupees == 1L) "रुपया" else "रुपये"
            val paisaWord = if (paise == 1L) "पैसा" else "पैसे"
            if (paise == 0L) {
                "${record.appName} पर $rupees $rupeeWord प्राप्त हुए"
            } else {
                "${record.appName} पर $rupees $rupeeWord $paise $paisaWord प्राप्त हुए"
            }
        }
    }
}

object PaymentStore {
    private const val PREFS_NAME = "nexa_soundbox_prefs"
    private const val KEY_VOICE_LIVE = "voice_live"
    private const val KEY_VOICE_LANG = "voice_lang"
    private const val KEY_PAYMENTS = "payments_json"
    private const val MAX_HISTORY = 100

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isVoiceLive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOICE_LIVE, true)

    fun setVoiceLive(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_LIVE, enabled).apply()
    }

    fun getVoiceLang(context: Context): String =
        prefs(context).getString(KEY_VOICE_LANG, "hi") ?: "hi"

    fun setVoiceLang(context: Context, lang: String) {
        prefs(context).edit().putString(KEY_VOICE_LANG, lang).apply()
    }

    @Synchronized
    fun addPayment(context: Context, record: PaymentRecord) {
        if (record.amountPaise <= 0L) return
        val list = getPayments(context).toMutableList()
        val alreadyExists = list.any { existing ->
            existing.id == record.id ||
                (record.utr != null && existing.utr.equals(record.utr, ignoreCase = true))
        }
        if (alreadyExists) return
        list.add(0, record)
        saveList(context, list.take(MAX_HISTORY))
    }

    @Synchronized
    fun getPayments(context: Context): List<PaymentRecord> {
        val raw = prefs(context).getString(KEY_PAYMENTS, null) ?: return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val result = ArrayList<PaymentRecord>(arr.length())
        for (i in 0 until arr.length()) {
            try {
                val obj = arr.getJSONObject(i)
                val amountPaise = obj.optLong("amountPaise", 0L)
                if (amountPaise <= 0L) continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val appName = obj.optString("appName").ifBlank { "UPI" }
                val sender = obj.optString("sender").ifBlank { appName }
                val timestamp = obj.optLong("timestamp", 0L)
                val verified = obj.optBoolean("verified", false)
                val utr = obj.optString("utr").ifBlank { null }
                result.add(
                    PaymentRecord(
                        id = id,
                        amountPaise = amountPaise,
                        sender = sender,
                        appName = appName,
                        timestamp = timestamp,
                        verified = verified,
                        utr = utr
                    )
                )
            } catch (_: Exception) {
                // Skip only the corrupted entry without wiping valid history
            }
        }
        return result
    }

    @Synchronized
    fun clearPayments(context: Context) {
        prefs(context).edit().remove(KEY_PAYMENTS).apply()
    }

    fun getTodayTotalPaise(context: Context): Long {
        val today = Calendar.getInstance()
        val year = today.get(Calendar.YEAR)
        val dayOfYear = today.get(Calendar.DAY_OF_YEAR)
        val itemCal = Calendar.getInstance()
        var total = 0L
        for (item in getPayments(context)) {
            itemCal.timeInMillis = item.timestamp
            if (itemCal.get(Calendar.YEAR) == year &&
                itemCal.get(Calendar.DAY_OF_YEAR) == dayOfYear
            ) {
                total += item.amountPaise
            }
        }
        return total
    }

    private fun saveList(context: Context, items: List<PaymentRecord>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("amountPaise", item.amountPaise)
                    put("sender", item.sender)
                    put("appName", item.appName)
                    put("timestamp", item.timestamp)
                    put("verified", item.verified)
                    if (item.utr != null) put("utr", item.utr)
                }
            )
        }
        prefs(context).edit().putString(KEY_PAYMENTS, arr.toString()).apply()
    }
}
