package com.nexa.soundbox

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.nexa.soundbox.core.PaymentEvent
import com.nexa.soundbox.ui.NexaSoundBoxApp
import com.nexa.soundbox.ui.VoiceSettings
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private companion object {
        private const val REQ_POST_NOTIFICATIONS = 1001
        private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"
        private const val PREFS_UI = "nexa_ui_prefs"
        private const val KEY_UPI_ID = "merchant_upi_id"
        private const val KEY_MERCHANT_NAME = "merchant_name"
        private const val KEY_VOICE_LANG_LABEL = "voice_lang_label"
        private const val KEY_VOICE_SPEED = "voice_speed"
        private const val KEY_VOICE_PITCH = "voice_pitch"
        private const val KEY_QUIET_HOURS = "quiet_hours_enabled"
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var isReceiverRegistered: Boolean = false
    private var activeDialog: AlertDialog? = null

    // Compose UI State
    private var uiPayments by mutableStateOf<List<PaymentEvent>>(emptyList())
    private var uiBlockedCount by mutableIntStateOf(0)
    private var uiListenerActive by mutableStateOf(false)
    private var uiBatteryUnrestricted by mutableStateOf(true)
    private var uiAlertActive by mutableStateOf(false)
    private var uiMerchantUpiId by mutableStateOf("")
    private var uiMerchantName by mutableStateOf("NEXA STORE")
    private var uiVoiceSettings by mutableStateOf(VoiceSettings())
    private var currentLangCode: String = "hi"

    // Fallback TTS State
    private val ttsLock = Any()
    private var fallbackTts: TextToSpeech? = null
    private var fallbackTtsReady: Boolean = false
    private var fallbackTtsInitializing: Boolean = false
    private var activeFallbackUtteranceId: String? = null
    private var pendingFallbackSpeech: Triple<String, String, VoiceSettings>? = null
    private var fallbackAudioFocusRequest: AudioFocusRequest? = null
    private var hasFallbackAudioFocus: Boolean = false

    private val speechAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private val hindiLocale: Locale by lazy {
        Locale.Builder().setLanguage("hi").setRegion("IN").build()
    }

    private val englishIndiaLocale: Locale by lazy {
        Locale.Builder().setLanguage("en").setRegion("IN").build()
    }

    private val fallbackAudioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
            focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            synchronized(ttsLock) {
                hasFallbackAudioFocus = false
                activeFallbackUtteranceId = null
                uiAlertActive = false
                try {
                    fallbackTts?.stop()
                } catch (_: Exception) {
                    // Ignore stop failures during focus loss
                }
            }
        }
    }

    private val paymentUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == PaymentVerifier.ACTION_PAYMENT_UPDATED ||
                action == Intent.ACTION_DATE_CHANGED
            ) {
                refreshDashboard()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loadUiPrefs()

        setContent {
            NexaSoundBoxApp(
                payments = uiPayments,
                blockedCount = uiBlockedCount,
                isListenerActive = uiListenerActive,
                isBatteryUnrestricted = uiBatteryUnrestricted,
                isAlertActive = uiAlertActive,
                merchantUpiId = uiMerchantUpiId,
                merchantName = uiMerchantName,
                voiceSettings = uiVoiceSettings,
                onMerchantChange = { upi, name ->
                    saveMerchantPrefs(upi, name)
                },
                onVoiceSettingsChange = { settings ->
                    saveVoiceSettings(settings)
                },
                onOpenListenerSettings = {
                    when {
                        !isNotificationListenerEnabled() -> handleEnableListenerClick()
                        !isListenerServiceRunning() -> {
                            requestListenerRebindIfPossible()
                            openNotificationListenerSettings()
                        }
                        else -> openNotificationListenerSettings()
                    }
                },
                onOpenBatterySettings = {
                    if (!isIgnoringBatteryOptimizations()) {
                        requestBatteryOptimizationExemption()
                    } else {
                        openAppInfoSettings()
                    }
                },
                onTestVoice = { message, settings ->
                    speakAnnouncement(
                        hiText = message,
                        enText = message,
                        settings = settings
                    )
                }
            )
        }

        if (savedInstanceState == null) {
            requestNotificationPermissionIfNeeded()
            try {
                AppUpdater.checkAndUpdate(this, "ramkhima051-png", "NEXA-SoundBox-")
            } catch (_: Exception) {
                // Keep UI usable even if update check fails offline
            }
        }
    }

    override fun onStart() {
        super.onStart()
        registerPaymentReceiver()
    }

    override fun onResume() {
        super.onResume()
        val enabled = isNotificationListenerEnabled()
        val running = isListenerServiceRunning()
        if (enabled && !running) {
            requestListenerRebindIfPossible()
        }
        refreshDashboard()
    }

    override fun onStop() {
        unregisterPaymentReceiver()
        stopFallbackTtsSpeech()
        super.onStop()
    }

    override fun onDestroy() {
        dismissActiveDialog()
        ioExecutor.shutdownNow()
        shutdownFallbackTts()
        super.onDestroy()
    }

    private fun loadUiPrefs() {
        val prefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        uiMerchantUpiId = prefs.getString(KEY_UPI_ID, "").orEmpty()
        uiMerchantName = prefs.getString(KEY_MERCHANT_NAME, "NEXA STORE").orEmpty().ifBlank { "NEXA STORE" }
        val langLabel = prefs.getString(KEY_VOICE_LANG_LABEL, "हिंदी") ?: "हिंदी"
        val speed = prefs.getFloat(KEY_VOICE_SPEED, 1.0f).coerceIn(0.7f, 1.5f)
        val pitch = prefs.getFloat(KEY_VOICE_PITCH, 1.0f).coerceIn(0.7f, 1.4f)
        val quietHours = prefs.getBoolean(KEY_QUIET_HOURS, false)
        uiVoiceSettings = VoiceSettings(
            language = langLabel,
            speed = speed,
            pitch = pitch,
            quietHoursEnabled = quietHours
        )
        currentLangCode = if (langLabel == "English") "en" else "hi"
    }

    private fun saveMerchantPrefs(upiId: String, name: String) {
        val cleanUpi = upiId.trim()
        val cleanName = name.trim().ifBlank { "NEXA STORE" }
        uiMerchantUpiId = cleanUpi
        uiMerchantName = cleanName
        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).edit()
            .putString(KEY_UPI_ID, cleanUpi)
            .putString(KEY_MERCHANT_NAME, cleanName)
            .apply()
    }

    private fun saveVoiceSettings(settings: VoiceSettings) {
        uiVoiceSettings = settings
        currentLangCode = if (settings.language == "English") "en" else "hi"
        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).edit()
            .putString(KEY_VOICE_LANG_LABEL, settings.language)
            .putFloat(KEY_VOICE_SPEED, settings.speed)
            .putFloat(KEY_VOICE_PITCH, settings.pitch)
            .putBoolean(KEY_QUIET_HOURS, settings.quietHoursEnabled)
            .apply()
        PaymentStore.setVoiceLang(applicationContext, currentLangCode)
    }

    private fun refreshDashboard() {
        if (ioExecutor.isShutdown) return
        val appCtx = applicationContext
        try {
            ioExecutor.execute {
                val records = PaymentStore.getPayments(appCtx)
                val mappedEvents = records.mapIndexed { idx, rec ->
                    PaymentEvent(
                        id = rec.utr ?: "${rec.timestamp}_$idx",
                        amount = rec.amountPaise / 100.0,
                        sender = rec.sender,
                        appSource = rec.appName,
                        verifiedBy = if (rec.verified) "Verified" else "Notification",
                        timestamp = rec.timestamp
                    )
                }
                val listenerEnabled = isNotificationListenerEnabled()
                val listenerRunning = listenerEnabled && isListenerServiceRunning()
                val batteryIgnored = isIgnoringBatteryOptimizations()

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    uiPayments = mappedEvents
                    uiListenerActive = listenerEnabled && listenerRunning
                    uiBatteryUnrestricted = batteryIgnored
                }
            }
        } catch (_: RejectedExecutionException) {
            // Activity destroying
        }
    }

    private fun speakAnnouncement(hiText: String, enText: String, settings: VoiceSettings) {
        val langCode = if (settings.language == "English") "en" else "hi"
        if (isNotificationListenerEnabled() && isListenerServiceRunning()) {
            val intent = Intent(PaymentNotificationListener.ACTION_SPEAK_TEXT).apply {
                setPackage(packageName)
                putExtra(PaymentNotificationListener.EXTRA_SPEECH_HI, hiText)
                putExtra(PaymentNotificationListener.EXTRA_SPEECH_EN, enText)
                putExtra(PaymentNotificationListener.EXTRA_SPEECH_LANG, langCode)
            }
            sendBroadcast(intent)
        } else {
            speakWithFallbackTts(hiText, enText, settings)
        }
    }

    private fun speakWithFallbackTts(hiText: String, enText: String, settings: VoiceSettings) {
        synchronized(ttsLock) {
            val engine = fallbackTts
            if (fallbackTtsReady && engine != null) {
                speakNowFallbackLocked(engine, hiText, enText, settings)
                return
            }

            pendingFallbackSpeech = Triple(hiText, enText, settings)
            if (!fallbackTtsInitializing && fallbackTts == null) {
                fallbackTtsInitializing = true
                try {
                    fallbackTts = TextToSpeech(applicationContext) { status ->
                        synchronized(ttsLock) {
                            fallbackTtsInitializing = false
                            val readyEngine = fallbackTts
                            if (status == TextToSpeech.SUCCESS &&
                                readyEngine != null &&
                                !isFinishing &&
                                !isDestroyed
                            ) {
                                readyEngine.setAudioAttributes(speechAudioAttributes)
                                readyEngine.setOnUtteranceProgressListener(
                                    object : UtteranceProgressListener() {
                                        override fun onStart(utteranceId: String?) {
                                            runOnUiThread { uiAlertActive = true }
                                        }

                                        override fun onDone(utteranceId: String?) {
                                            onFallbackUtteranceFinished(utteranceId)
                                        }

                                        @Deprecated("Deprecated in Java")
                                        override fun onError(utteranceId: String?) {
                                            onFallbackUtteranceFinished(utteranceId)
                                        }

                                        override fun onError(utteranceId: String?, errorCode: Int) {
                                            onFallbackUtteranceFinished(utteranceId)
                                        }
                                    }
                                )
                                fallbackTtsReady = true
                                val pending = pendingFallbackSpeech
                                pendingFallbackSpeech = null
                                if (pending != null) {
                                    speakNowFallbackLocked(
                                        readyEngine,
                                        pending.first,
                                        pending.second,
                                        pending.third
                                    )
                                }
                            } else {
                                shutdownFallbackTtsLocked()
                            }
                        }
                    }
                } catch (_: Exception) {
                    fallbackTtsInitializing = false
                    fallbackTts = null
                }
            }
        }
    }

    private fun speakNowFallbackLocked(
        engine: TextToSpeech,
        hiText: String,
        enText: String,
        settings: VoiceSettings
    ) {
        engine.setSpeechRate(settings.speed.coerceIn(0.7f, 1.5f))
        engine.setPitch(settings.pitch.coerceIn(0.7f, 1.4f))

        val effectiveText = if (settings.language != "English") {
            val status = engine.setLanguage(hindiLocale)
            if (status != TextToSpeech.LANG_MISSING_DATA &&
                status != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                hiText
            } else {
                applyEnglishFallback(engine)
                enText
            }
        } else {
            applyEnglishFallback(engine)
            enText
        }

        requestFallbackAudioFocusLocked()
        val utteranceId = UUID.randomUUID().toString()
        activeFallbackUtteranceId = utteranceId
        val result = engine.speak(effectiveText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            activeFallbackUtteranceId = null
            uiAlertActive = false
            abandonFallbackAudioFocusLocked()
        }
    }

    private fun onFallbackUtteranceFinished(utteranceId: String?) {
        synchronized(ttsLock) {
            if (utteranceId != null && utteranceId == activeFallbackUtteranceId) {
                activeFallbackUtteranceId = null
                runOnUiThread { uiAlertActive = false }
                abandonFallbackAudioFocusLocked()
            }
        }
    }

    private fun applyEnglishFallback(engine: TextToSpeech) {
        val enInStatus = engine.setLanguage(englishIndiaLocale)
        if (enInStatus == TextToSpeech.LANG_MISSING_DATA ||
            enInStatus == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            engine.setLanguage(Locale.US)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestFallbackAudioFocusLocked() {
        if (hasFallbackAudioFocus) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(speechAudioAttributes)
                    .setOnAudioFocusChangeListener(fallbackAudioFocusListener)
                    .build()
                fallbackAudioFocusRequest = request
                audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                audioManager.requestAudioFocus(
                    fallbackAudioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            hasFallbackAudioFocus = granted
        } catch (_: Exception) {
            hasFallbackAudioFocus = false
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonFallbackAudioFocusLocked() {
        if (!hasFallbackAudioFocus) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                fallbackAudioFocusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
            } else {
                audioManager?.abandonAudioFocus(fallbackAudioFocusListener)
            }
        } catch (_: Exception) {
            // Ignore focus release errors
        }
        hasFallbackAudioFocus = false
    }

    private fun stopFallbackTtsSpeech() {
        synchronized(ttsLock) {
            pendingFallbackSpeech = null
            activeFallbackUtteranceId = null
            uiAlertActive = false
            try {
                fallbackTts?.stop()
            } catch (_: Exception) {
                // Ignore stop errors
            }
            abandonFallbackAudioFocusLocked()
        }
    }

    private fun shutdownFallbackTts() {
        synchronized(ttsLock) {
            shutdownFallbackTtsLocked()
        }
    }

    private fun shutdownFallbackTtsLocked() {
        pendingFallbackSpeech = null
        activeFallbackUtteranceId = null
        uiAlertActive = false
        fallbackTtsReady = false
        fallbackTtsInitializing = false
        try {
            fallbackTts?.stop()
            fallbackTts?.shutdown()
        } catch (_: Exception) {
            // Ignore shutdown errors
        }
        fallbackTts = null
        abandonFallbackAudioFocusLocked()
    }

    private fun showManagedDialog(dialog: AlertDialog) {
        if (isFinishing || isDestroyed) return
        if (activeDialog?.isShowing == true) return
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
            }
        }
        dialog.show()
    }

    private fun dismissActiveDialog() {
        try {
            activeDialog?.dismiss()
        } catch (_: Exception) {
            // Ignore dismiss errors during teardown
        }
        activeDialog = null
    }

    private fun handleEnableListenerClick() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            openNotificationListenerSettings()
            return
        }
        val isEnglish = currentLangCode == "en"
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isEnglish) "Enable Notification Access" else "Notification Access चालू करें")
            .setMessage(
                if (isEnglish) {
                    "Turn on NEXA SoundBox in Notification Access. If the switch is grayed out (Android 13+), tap App Info → ⋮ (top right) → Allow restricted settings first."
                } else {
                    "Notification Access में NEXA SoundBox चालू करें। अगर Android 13+ पर बटन बंद (ग्रे) दिखे, तो पहले App Info → ऊपर ⋮ → Allow restricted settings चालू करें।"
                }
            )
            .setNeutralButton(if (isEnglish) "App Info" else "App Info खोलें") { _, _ ->
                openAppInfoSettings()
            }
            .setPositiveButton(if (isEnglish) "Open Access" else "Access खोलें") { _, _ ->
                openNotificationListenerSettings()
            }
            .create()
        showManagedDialog(dialog)
    }

    private fun isNotificationListenerEnabled(): Boolean {
        return try {
            NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun isListenerServiceRunning(): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val target = ComponentName(this, PaymentNotificationListener::class.java)
            am.getRunningServices(Int.MAX_VALUE).any { info ->
                info.service == target
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun requestListenerRebindIfPossible() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(this, PaymentNotificationListener::class.java)
                )
            } catch (_: Exception) {
                // Ignore if system declines rebind
            }
        }
    }

    private fun openNotificationListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                val msg = if (currentLangCode == "en") "Settings unavailable" else "सेटिंग्स उपलब्ध नहीं हैं"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openAppInfoSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            openNotificationListenerSettings()
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                openNotificationListenerSettings()
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            POST_NOTIFICATIONS_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(POST_NOTIFICATIONS_PERMISSION),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    private fun registerPaymentReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(PaymentVerifier.ACTION_PAYMENT_UPDATED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(paymentUpdateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(paymentUpdateReceiver, filter)
            }
            isReceiverRegistered = true
        } catch (_: Exception) {
            isReceiverRegistered = false
        }
    }

    private fun unregisterPaymentReceiver() {
        if (!isReceiverRegistered) return
        try {
            unregisterReceiver(paymentUpdateReceiver)
        } catch (_: Exception) {
            // Ignore if already unregistered
        }
        isReceiverRegistered = false
    }
}
