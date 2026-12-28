package com.nexa.soundbox

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewSwitcher
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private companion object {
        private const val REQ_POST_NOTIFICATIONS = 1001
        private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"
        private const val TEST_SPEECH_HI = "नेक्सा साउंड बॉक्स पर 100 रुपये प्राप्त हुए"
        private const val TEST_SPEECH_EN = "Received 100 rupees on Nexa Sound Box"
    }

    private lateinit var tvVerifyMode: TextView
    private lateinit var switchVoiceLive: SwitchMaterial
    private lateinit var cardSoundBox: MaterialCardView
    private lateinit var tvLiveBadge: TextView
    private lateinit var tvLastAmount: TextView
    private lateinit var tvLastStatus: TextView
    private lateinit var toggleLangGroup: MaterialButtonToggleGroup
    private lateinit var tvTodayLabel: TextView
    private lateinit var tvTodayTotal: TextView
    private lateinit var btnNotificationAccess: MaterialButton
    private lateinit var tvHistoryTitle: TextView
    private lateinit var btnClearHistory: MaterialButton
    private lateinit var historySwitcher: ViewSwitcher
    private lateinit var tvEmptyPayments: TextView
    private lateinit var rvPayments: RecyclerView

    private lateinit var paymentAdapter: PaymentAdapter
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var isReceiverRegistered: Boolean = false
    private var isBindingControls: Boolean = false
    private var latestRecord: PaymentRecord? = null
    private var currentVoiceLive: Boolean = true
    private var currentLang: String = "hi"
    private var activeDialog: AlertDialog? = null

    private val ttsLock = Any()
    private var fallbackTts: TextToSpeech? = null
    private var fallbackTtsReady: Boolean = false
    private var fallbackTtsInitializing: Boolean = false
    private var activeFallbackUtteranceId: String? = null
    private var pendingFallbackSpeech: Triple<String, String, String>? = null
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
                try {
                    fallbackTts?.stop()
                } catch (_: Exception) {
                    // Ignore stop failures during focus loss
                }
            }
        }
    }

    private val scrollToTopObserver = object : RecyclerView.AdapterDataObserver() {
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
            if (positionStart == 0 && itemCount > 0) {
                rvPayments.scrollToPosition(0)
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
        setContentView(R.layout.activity_main)

        bindViews()
        setupRecyclerView()
        setupControls()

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
        try {
            paymentAdapter.unregisterAdapterDataObserver(scrollToTopObserver)
        } catch (_: Exception) {
            // Ignore if already unregistered
        }
        ioExecutor.shutdownNow()
        shutdownFallbackTts()
        super.onDestroy()
    }

    private fun bindViews() {
        tvVerifyMode = findViewById(R.id.tvVerifyMode)
        switchVoiceLive = findViewById(R.id.switchVoiceLive)
        cardSoundBox = findViewById(R.id.cardSoundBox)
        tvLiveBadge = findViewById(R.id.tvLiveBadge)
        tvLastAmount = findViewById(R.id.tvLastAmount)
        tvLastStatus = findViewById(R.id.tvLastStatus)
        toggleLangGroup = findViewById(R.id.toggleLangGroup)
        tvTodayLabel = findViewById(R.id.tvTodayLabel)
        tvTodayTotal = findViewById(R.id.tvTodayTotal)
        btnNotificationAccess = findViewById(R.id.btnNotificationAccess)
        tvHistoryTitle = findViewById(R.id.tvHistoryTitle)
        btnClearHistory = findViewById(R.id.btnClearHistory)
        historySwitcher = findViewById(R.id.historySwitcher)
        tvEmptyPayments = findViewById(R.id.tvEmptyPayments)
        rvPayments = findViewById(R.id.rvPayments)
    }

    private fun setupRecyclerView() {
        paymentAdapter = PaymentAdapter(
            onReplayClick = { record -> replayPayment(record) },
            onLongClick = { record -> copyPaymentDetails(record) }
        )
        paymentAdapter.registerAdapterDataObserver(scrollToTopObserver)
        rvPayments.adapter = paymentAdapter
        val gapPx = resources.getDimensionPixelSize(R.dimen.nexa_gap_sm)
        rvPayments.addItemDecoration(PaymentSpacingDecoration(gapPx))
    }

    private fun setupControls() {
        switchVoiceLive.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingControls) return@setOnCheckedChangeListener
            currentVoiceLive = isChecked
            PaymentStore.setVoiceLive(applicationContext, isChecked)
            updateAccessAndLiveUi(
                newest = latestRecord,
                voiceLive = currentVoiceLive,
                lang = currentLang,
                nowMs = System.currentTimeMillis()
            )
        }

        toggleLangGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isBindingControls || !isChecked) return@addOnButtonCheckedListener
            val newLang = if (checkedId == R.id.btnLangEn) "en" else "hi"
            if (currentLang != newLang) {
                currentLang = newLang
                PaymentStore.setVoiceLang(applicationContext, newLang)
                refreshDashboard()
            }
        }

        cardSoundBox.setOnClickListener {
            val newest = latestRecord
            if (newest != null) {
                replayPayment(newest)
            } else {
                speakAnnouncement(TEST_SPEECH_HI, TEST_SPEECH_EN, currentLang)
            }
        }

        btnNotificationAccess.setOnClickListener {
            when {
                !isNotificationListenerEnabled() -> handleEnableListenerClick()
                !isListenerServiceRunning() -> {
                    requestListenerRebindIfPossible()
                    openNotificationListenerSettings()
                }
                !isIgnoringBatteryOptimizations() -> requestBatteryOptimizationExemption()
                else -> openNotificationListenerSettings()
            }
        }

        btnClearHistory.setOnClickListener {
            confirmClearHistory()
        }
    }

    private fun syncControlsFromStore(voiceLive: Boolean, lang: String) {
        isBindingControls = true
        try {
            if (switchVoiceLive.isChecked != voiceLive) {
                switchVoiceLive.isChecked = voiceLive
            }
            val targetBtnId = if (lang == "en") R.id.btnLangEn else R.id.btnLangHi
            if (toggleLangGroup.checkedButtonId != targetBtnId) {
                toggleLangGroup.check(targetBtnId)
            }
        } finally {
            isBindingControls = false
        }
    }

    private fun refreshDashboard() {
        if (ioExecutor.isShutdown) return
        val appCtx = applicationContext
        try {
            ioExecutor.execute {
                val nowMs = System.currentTimeMillis()
                val records = PaymentStore.getPayments(appCtx)
                val todayTotalPaise = calculateTodayTotalPaise(records, nowMs)
                val voiceLive = PaymentStore.isVoiceLive(appCtx)
                val lang = PaymentStore.getVoiceLang(appCtx)

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    applyDashboardState(records, todayTotalPaise, voiceLive, lang, nowMs)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Activity destroying
        }
    }

    private fun calculateTodayTotalPaise(records: List<PaymentRecord>, nowMs: Long): Long {
        val today = Calendar.getInstance().apply { timeInMillis = nowMs }
        val year = today.get(Calendar.YEAR)
        val dayOfYear = today.get(Calendar.DAY_OF_YEAR)
        val itemCal = Calendar.getInstance()
        var total = 0L
        for (item in records) {
            itemCal.timeInMillis = item.timestamp
            if (itemCal.get(Calendar.YEAR) == year &&
                itemCal.get(Calendar.DAY_OF_YEAR) == dayOfYear
            ) {
                total += item.amountPaise
            }
        }
        return total
    }

    private fun applyDashboardState(
        records: List<PaymentRecord>,
        todayTotalPaise: Long,
        voiceLive: Boolean,
        lang: String,
        nowMs: Long
    ) {
        currentVoiceLive = voiceLive
        currentLang = lang
        latestRecord = records.firstOrNull()

        syncControlsFromStore(voiceLive, lang)
        applyLocalizedStaticLabels(lang)

        tvTodayTotal.text = PaymentVerifier.formatRupees(todayTotalPaise)

        val newest = latestRecord
        tvLastAmount.text = if (newest != null) {
            PaymentVerifier.formatRupees(newest.amountPaise)
        } else {
            getString(R.string.zero_rupees)
        }

        paymentAdapter.submitRecords(records, lang, nowMs)

        val targetChild = if (records.isEmpty()) 0 else 1
        if (historySwitcher.displayedChild != targetChild) {
            historySwitcher.displayedChild = targetChild
        }

        btnClearHistory.isEnabled = records.isNotEmpty()
        btnClearHistory.alpha = if (records.isNotEmpty()) 1.0f else 0.4f

        updateAccessAndLiveUi(newest, voiceLive, lang, nowMs)
    }

    private fun applyLocalizedStaticLabels(lang: String) {
        val isEnglish = lang == "en"
        tvVerifyMode.text = if (isEnglish) {
            "Verified UPI Alerts • Fake Blocked"
        } else {
            getString(R.string.verify_mode_label)
        }
        tvTodayLabel.text = if (isEnglish) {
            "Today's Verified Total"
        } else {
            getString(R.string.today_total_label)
        }
        tvHistoryTitle.text = if (isEnglish) {
            "Recent Verified Payments"
        } else {
            getString(R.string.recent_payments_title)
        }
        btnClearHistory.text = if (isEnglish) {
            "Clear"
        } else {
            getString(R.string.clear_history_button)
        }
        tvEmptyPayments.text = if (isEnglish) {
            "No payments yet. Tap the SoundBox card above to test voice."
        } else {
            "अभी तक कोई पेमेंट नहीं। आवाज़ टेस्ट करने के लिए ऊपर कार्ड पर टैप करें।"
        }
    }

    private fun updateAccessAndLiveUi(
        newest: PaymentRecord?,
        voiceLive: Boolean,
        lang: String,
        nowMs: Long
    ) {
        val listenerEnabled = isNotificationListenerEnabled()
        val listenerRunning = listenerEnabled && isListenerServiceRunning()
        val batteryIgnored = isIgnoringBatteryOptimizations()
        val isEnglish = lang == "en"

        tvLiveBadge.text = when {
            !listenerEnabled -> if (isEnglish) "● Listener Off" else "● Listener बंद है"
            !listenerRunning -> if (isEnglish) "● Reconnecting..." else "● रीकनेक्ट हो रहा है..."
            voiceLive -> if (isEnglish) "● Voice Alert Live" else getString(R.string.voice_active_badge)
            else -> if (isEnglish) "● Voice Paused" else "● आवाज़ अलर्ट बंद"
        }
        tvLiveBadge.alpha = if (listenerRunning && voiceLive) 1.0f else 0.65f

        btnNotificationAccess.text = when {
            !listenerEnabled -> if (isEnglish) "Enable Listener" else getString(R.string.set_listener_button)
            !listenerRunning -> if (isEnglish) "Reconnect Service" else "सर्विस रीकनेक्ट करें"
            !batteryIgnored -> if (isEnglish) "Allow Background" else "बैकग्राउंड चालू करें"
            else -> if (isEnglish) "Listener Active" else "Listener चालू ✓"
        }

        tvLastStatus.text = when {
            !listenerEnabled -> {
                if (isEnglish) {
                    "Enable Notification Access to hear live UPI alerts • Tap card to test voice"
                } else {
                    "लाइव UPI अलर्ट के लिए Notification Access चालू करें • टेस्ट के लिए कार्ड टैप करें"
                }
            }
            !listenerRunning -> {
                if (isEnglish) {
                    "Service paused by phone — tap Reconnect or toggle Notification Access"
                } else {
                    "फ़ोन ने सर्विस रोक दी है — रीकनेक्ट करें या Notification Access बंद-चालू करें"
                }
            }
            newest != null -> {
                val time = PaymentVerifier.formatTime(newest.timestamp, nowMs)
                val badge = if (newest.verified) {
                    if (isEnglish) " • Verified" else " • वेरिफाइड"
                } else {
                    ""
                }
                "${newest.sender} (${newest.appName}) • $time$badge"
            }
            !voiceLive -> {
                if (isEnglish) {
                    "Voice alert is muted — turn LIVE on to speak payments"
                } else {
                    "आवाज़ अलर्ट बंद है — बोलने के लिए LIVE चालू करें"
                }
            }
            else -> {
                if (isEnglish) {
                    "Waiting for payment — tap card to test voice"
                } else {
                    getString(R.string.waiting_payment_status)
                }
            }
        }
    }

    private fun replayPayment(record: PaymentRecord) {
        val hiText = PaymentVerifier.buildSpeechText(record, "hi")
        val enText = PaymentVerifier.buildSpeechText(record, "en")
        speakAnnouncement(hiText, enText, currentLang)
    }

    private fun speakAnnouncement(hiText: String, enText: String, lang: String) {
        if (isNotificationListenerEnabled() && isListenerServiceRunning()) {
            val intent = Intent(PaymentNotificationListener.ACTION_SPEAK_TEXT).apply {
                setPackage(packageName)
                putExtra(PaymentNotificationListener.EXTRA_SPEECH_HI, hiText)
                putExtra(PaymentNotificationListener.EXTRA_SPEECH_EN, enText)
                putExtra(PaymentNotificationListener.EXTRA_SPEECH_LANG, lang)
            }
            sendBroadcast(intent)
        } else {
            speakWithFallbackTts(hiText, enText, lang)
        }
    }

    private fun speakWithFallbackTts(hiText: String, enText: String, lang: String) {
        synchronized(ttsLock) {
            val engine = fallbackTts
            if (fallbackTtsReady && engine != null) {
                speakNowFallbackLocked(engine, hiText, enText, lang)
                return
            }

            pendingFallbackSpeech = Triple(hiText, enText, lang)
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
                                readyEngine.setSpeechRate(0.95f)
                                readyEngine.setOnUtteranceProgressListener(
                                    object : UtteranceProgressListener() {
                                        override fun onStart(utteranceId: String?) = Unit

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
        lang: String
    ) {
        val effectiveText = if (lang == "hi") {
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
            abandonFallbackAudioFocusLocked()
        }
    }

    private fun onFallbackUtteranceFinished(utteranceId: String?) {
        synchronized(ttsLock) {
            if (utteranceId != null && utteranceId == activeFallbackUtteranceId) {
                activeFallbackUtteranceId = null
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

    private fun copyPaymentDetails(record: PaymentRecord) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val isEnglish = currentLang == "en"
        val copyValue = record.utr
            ?: "${PaymentVerifier.formatRupees(record.amountPaise)} - ${record.sender} (${record.appName})"
        val label = if (record.utr != null) "Payment UTR" else "Payment Details"
        clipboard.setPrimaryClip(ClipData.newPlainText(label, copyValue))

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val message = if (record.utr != null) {
                if (isEnglish) "UTR copied: ${record.utr}" else "UTR कॉपी हुआ: ${record.utr}"
            } else {
                if (isEnglish) "Payment details copied" else "पेमेंट विवरण कॉपी हुआ"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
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

    private fun confirmClearHistory() {
        val isEnglish = currentLang == "en"
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isEnglish) "Clear Payment History?" else "पेमेंट हिस्ट्री साफ़ करें?")
            .setMessage(
                if (isEnglish) {
                    "This will remove all saved payments and reset today's total."
                } else {
                    "इससे सभी सेव पेमेंट्स हट जाएँगे और आज की कुल कमाई ₹ 0 हो जाएगी।"
                }
            )
            .setNegativeButton(if (isEnglish) "Cancel" else "रद्द करें", null)
            .setPositiveButton(if (isEnglish) "Clear" else "साफ़ करें") { _, _ ->
                if (ioExecutor.isShutdown) return@setPositiveButton
                val appCtx = applicationContext
                try {
                    ioExecutor.execute {
                        PaymentStore.clearPayments(appCtx)
                        refreshDashboard()
                    }
                } catch (_: RejectedExecutionException) {
                    // Activity destroying
                }
            }
            .create()
        showManagedDialog(dialog)
    }

    private fun handleEnableListenerClick() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            openNotificationListenerSettings()
            return
        }
        val isEnglish = currentLang == "en"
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
                val msg = if (currentLang == "en") "Settings unavailable" else "सेटिंग्स उपलब्ध नहीं हैं"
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
