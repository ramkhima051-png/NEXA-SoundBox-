package com.nexa.soundbox

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class PaymentNotificationListener : NotificationListenerService(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_SPEAK_TEXT = "com.nexa.soundbox.ACTION_SPEAK_TEXT"
        const val EXTRA_SPEECH_HI = "extra_speech_hi"
        const val EXTRA_SPEECH_EN = "extra_speech_en"
        const val EXTRA_SPEECH_LANG = "extra_speech_lang"

        private const val MAX_NOTIFICATION_AGE_MS = 60_000L
        private const val MAX_PENDING_SPEECH = 10
        private const val WAKE_LOCK_TIMEOUT_MS = 15_000L
        private const val SPEECH_WATCHDOG_MS = 12_000L
        private const val BLUETOOTH_PRE_SILENCE_MS = 250L
        private const val MIN_VOLUME_RATIO = 0.65f
        private const val SILENCE_UTTERANCE_ID = "nexa_bt_wakeup_silence"
        private const val WAKE_LOCK_TAG = "NexaSoundBox:VoiceAlert"
    }

    private data class SpeechTask(
        val hiText: String,
        val enText: String,
        val preferredLang: String
    )

    private val speechLock = Any()
    private val pendingQueue = ArrayDeque<SpeechTask>()
    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var ttsInitializing: Boolean = false
    private var isSpeaking: Boolean = false
    private var currentUtteranceId: String? = null
    private var watchdogRunnable: Runnable? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus: Boolean = false
    private var previousStreamVolume: Int = -1
    private var isReceiverRegistered: Boolean = false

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

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
            focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            synchronized(speechLock) {
                hasAudioFocus = false
                cancelWatchdogLocked()
                try {
                    tts?.stop()
                } catch (_: Exception) {
                    // Ignore stop failures during focus loss
                }
                isSpeaking = false
                currentUtteranceId = null
                pendingQueue.clear()
                restoreVolumeLocked()
                releaseWakeLockLocked()
            }
        }
    }

    private val replayReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_SPEAK_TEXT) return
            val hiText = intent.getStringExtra(EXTRA_SPEECH_HI)?.trim().orEmpty()
            val enText = intent.getStringExtra(EXTRA_SPEECH_EN)?.trim().orEmpty()
            if (hiText.isEmpty() && enText.isEmpty()) return
            val lang = intent.getStringExtra(EXTRA_SPEECH_LANG)
                ?: PaymentStore.getVoiceLang(applicationContext)
            enqueueSpeech(
                SpeechTask(
                    hiText = hiText.ifEmpty { enText },
                    enText = enText.ifEmpty { hiText },
                    preferredLang = lang
                )
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReplayReceiver()
        ensureTtsInitialized()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        ensureTtsInitialized()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                requestRebind(ComponentName(this, PaymentNotificationListener::class.java))
            } catch (_: Exception) {
                // System will rebind when eligible
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val sourcePackage = sbn.packageName ?: return
        if (!PaymentVerifier.isTrustedPackage(sourcePackage)) return

        val notification = sbn.notification ?: return
        if (sbn.isOngoing) return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val nowMs = System.currentTimeMillis()
        if (sbn.postTime > 0L && nowMs - sbn.postTime > MAX_NOTIFICATION_AGE_MS) return

        val extras = notification.extras ?: return
        val title = buildNotificationTitle(extras)
        val primaryBody = buildPrimaryBody(extras)
        val textLines = extractTextLines(extras)
        if (title.isEmpty() && primaryBody.isEmpty() && textLines.isEmpty()) return

        if (workerExecutor.isShutdown) return
        try {
            workerExecutor.execute {
                processNotificationData(
                    sourcePackage = sourcePackage,
                    title = title,
                    primaryBody = primaryBody,
                    textLines = textLines,
                    nowMs = nowMs
                )
            }
        } catch (_: RejectedExecutionException) {
            // Service shutting down
        }
    }

    private fun processNotificationData(
        sourcePackage: String,
        title: String,
        primaryBody: String,
        textLines: List<String>,
        nowMs: Long
    ) {
        var record = if (title.isNotEmpty() || primaryBody.isNotEmpty()) {
            PaymentVerifier.verifyAndParse(
                packageName = sourcePackage,
                title = title,
                body = primaryBody,
                nowMs = nowMs,
                context = applicationContext
            )
        } else {
            null
        }

        if (record == null && textLines.isNotEmpty()) {
            val candidateLines = linkedSetOf(textLines.last(), textLines.first())
            for (line in candidateLines) {
                record = PaymentVerifier.verifyAndParse(
                    packageName = sourcePackage,
                    title = title,
                    body = line,
                    nowMs = nowMs,
                    context = applicationContext
                )
                if (record != null) break
            }
        }

        val verifiedRecord = record ?: return
        PaymentStore.addPayment(applicationContext, verifiedRecord)
        notifyUiUpdated()

        if (PaymentStore.isVoiceLive(applicationContext)) {
            val lang = PaymentStore.getVoiceLang(applicationContext)
            enqueueSpeech(
                SpeechTask(
                    hiText = PaymentVerifier.buildSpeechText(verifiedRecord, "hi"),
                    enText = PaymentVerifier.buildSpeechText(verifiedRecord, "en"),
                    preferredLang = lang
                )
            )
        }
    }

    private fun buildNotificationTitle(extras: Bundle): String {
        val parts = LinkedHashSet<String>()
        extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        return parts.joinToString(" ")
    }

    private fun buildPrimaryBody(extras: Bundle): String {
        val parts = LinkedHashSet<String>()
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        return parts.joinToString(" ")
    }

    private fun extractTextLines(extras: Bundle): List<String> {
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) ?: return emptyList()
        return lines.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    private fun notifyUiUpdated() {
        val intent = Intent(PaymentVerifier.ACTION_PAYMENT_UPDATED).apply {
            setPackage(applicationContext.packageName)
        }
        sendBroadcast(intent)
    }

    private fun registerReplayReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter(ACTION_SPEAK_TEXT)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(replayReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(replayReceiver, filter)
            }
            isReceiverRegistered = true
        } catch (_: Exception) {
            isReceiverRegistered = false
        }
    }

    private fun ensureTtsInitialized() {
        synchronized(speechLock) {
            if (ttsReady || ttsInitializing) return
            ttsInitializing = true
            try {
                tts = TextToSpeech(applicationContext, this)
            } catch (_: Exception) {
                ttsInitializing = false
                ttsReady = false
                tts = null
            }
        }
    }

    override fun onInit(status: Int) {
        synchronized(speechLock) {
            ttsInitializing = false
            val engine = tts
            if (status == TextToSpeech.SUCCESS && engine != null) {
                engine.setAudioAttributes(speechAudioAttributes)
                engine.setSpeechRate(0.95f)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        onUtteranceFinished(utteranceId)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        onUtteranceFinished(utteranceId)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        onUtteranceFinished(utteranceId)
                    }
                })
                ttsReady = true
                if (!isSpeaking) {
                    startNextLocked()
                }
            } else {
                ttsReady = false
                isSpeaking = false
                currentUtteranceId = null
                pendingQueue.clear()
                try {
                    engine?.shutdown()
                } catch (_: Exception) {
                    // Ignore shutdown errors
                }
                tts = null
                releaseAudioAndWakeLockLocked()
            }
        }
    }

    private fun enqueueSpeech(task: SpeechTask) {
        var shouldInit = false
        synchronized(speechLock) {
            if (pendingQueue.size >= MAX_PENDING_SPEECH) {
                pendingQueue.removeFirst()
            }
            pendingQueue.addLast(task)
            if (ttsReady && tts != null) {
                if (!isSpeaking) {
                    startNextLocked()
                }
            } else if (!ttsInitializing) {
                shouldInit = true
            }
        }
        if (shouldInit) {
            ensureTtsInitialized()
        }
    }

    private fun startNextLocked() {
        while (true) {
            if (isSpeaking) return
            val engine = tts
            if (!ttsReady || engine == null) return

            if (isInCall()) {
                pendingQueue.clear()
                releaseAudioAndWakeLockLocked()
                return
            }

            val task = pendingQueue.removeFirstOrNull()
            if (task == null) {
                releaseAudioAndWakeLockLocked()
                return
            }

            val effectiveText = applyLanguageAndSelectText(engine, task)
            val utteranceId = UUID.randomUUID().toString()
            isSpeaking = true
            currentUtteranceId = utteranceId

            acquireWakeLockLocked()
            requestAudioFocusLocked()
            boostVolumeIfNeededLocked()
            scheduleWatchdogLocked(utteranceId)

            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }

            engine.playSilentUtterance(
                BLUETOOTH_PRE_SILENCE_MS,
                TextToSpeech.QUEUE_FLUSH,
                SILENCE_UTTERANCE_ID
            )
            val result = engine.speak(effectiveText, TextToSpeech.QUEUE_ADD, params, utteranceId)
            if (result == TextToSpeech.SUCCESS) {
                return
            }

            cancelWatchdogLocked()
            isSpeaking = false
            currentUtteranceId = null
        }
    }

    private fun applyLanguageAndSelectText(engine: TextToSpeech, task: SpeechTask): String {
        if (task.preferredLang == "hi") {
            val hiStatus = engine.setLanguage(hindiLocale)
            if (hiStatus != TextToSpeech.LANG_MISSING_DATA &&
                hiStatus != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return task.hiText
            }
        }
        val enInStatus = engine.setLanguage(englishIndiaLocale)
        if (enInStatus == TextToSpeech.LANG_MISSING_DATA ||
            enInStatus == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            engine.setLanguage(Locale.US)
        }
        return task.enText
    }

    private fun onUtteranceFinished(utteranceId: String?) {
        synchronized(speechLock) {
            if (utteranceId == null || utteranceId != currentUtteranceId) return
            cancelWatchdogLocked()
            isSpeaking = false
            currentUtteranceId = null
            startNextLocked()
        }
    }

    private fun scheduleWatchdogLocked(expectedUtteranceId: String) {
        cancelWatchdogLocked()
        val runnable = Runnable {
            synchronized(speechLock) {
                if (expectedUtteranceId != currentUtteranceId) return@Runnable
                watchdogRunnable = null
                try {
                    tts?.stop()
                } catch (_: Exception) {
                    // Ignore stop failures on watchdog timeout
                }
                isSpeaking = false
                currentUtteranceId = null
                startNextLocked()
            }
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, SPEECH_WATCHDOG_MS)
    }

    private fun cancelWatchdogLocked() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun isInCall(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val mode = audioManager.mode
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
    }

    private fun boostVolumeIfNeededLocked() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (maxVol <= 0) return
            val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val targetVol = (maxVol * MIN_VOLUME_RATIO).toInt().coerceAtLeast(1)
            if (currentVol < targetVol) {
                if (previousStreamVolume < 0) {
                    previousStreamVolume = currentVol
                }
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
            }
        } catch (_: Exception) {
            // Safe fallback if DND or policy restricts volume change
        }
    }

    private fun restoreVolumeLocked() {
        if (previousStreamVolume < 0) return
        val volToRestore = previousStreamVolume
        previousStreamVolume = -1
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volToRestore, 0)
        } catch (_: Exception) {
            // Safe fallback
        }
    }

    private fun acquireWakeLockLocked() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (_: Exception) {
            // Safe fallback
        }
    }

    private fun releaseWakeLockLocked() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
            // Ignore release errors
        }
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocusLocked() {
        if (hasAudioFocus) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(speechAudioAttributes)
                    .setOnAudioFocusChangeListener(audioFocusListener)
                    .build()
                audioFocusRequest = request
                audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                audioManager.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            hasAudioFocus = granted
        } catch (_: Exception) {
            hasAudioFocus = false
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseAudioAndWakeLockLocked() {
        restoreVolumeLocked()
        if (hasAudioFocus) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
                } else {
                    audioManager?.abandonAudioFocus(audioFocusListener)
                }
            } catch (_: Exception) {
                // Ignore focus release errors
            }
            hasAudioFocus = false
        }
        releaseWakeLockLocked()
    }

    override fun onDestroy() {
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(replayReceiver)
            } catch (_: Exception) {
                // Ignore unregister errors
            }
            isReceiverRegistered = false
        }
        workerExecutor.shutdownNow()
        synchronized(speechLock) {
            cancelWatchdogLocked()
            pendingQueue.clear()
            isSpeaking = false
            currentUtteranceId = null
            ttsReady = false
            ttsInitializing = false
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Exception) {
                // Ignore shutdown errors
            }
            tts = null
            releaseAudioAndWakeLockLocked()
        }
        super.onDestroy()
    }
}
