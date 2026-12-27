package com.nexa.soundbox

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ऑटो-अपडेट चेक
        AppUpdater.checkAndUpdate(this, "ramkhima051-png", "NEXA-SoundBox-")

        tts = TextToSpeech(this, this)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        val title = TextView(this).apply {
            text = "NEXA SOUND BOX"
            textSize = 24f
        }

        val amountInput = EditText(this).apply {
            hint = "राशि डालें (जैसे: 500)"
        }

        val hindiBtn = Button(this).apply {
            text = "हिंदी आवाज़ टेस्ट करें"
            setOnClickListener {
                val amt = amountInput.text.toString().ifBlank { "100" }
                tts.language = Locale("hi", "IN")
                tts.speak("नेक्सा साउंड बॉक्स पर $amt रुपये प्राप्त हुए", TextToSpeech.QUEUE_FLUSH, null, null)
            }
        }

        val englishBtn = Button(this).apply {
            text = "English Voice Test"
            setOnClickListener {
                val amt = amountInput.text.toString().ifBlank { "100" }
                tts.language = Locale.US
                tts.speak("Received $amt rupees on Nexa Sound Box", TextToSpeech.QUEUE_FLUSH, null, null)
            }
        }

        layout.addView(title)
        layout.addView(amountInput)
        layout.addView(hindiBtn)
        layout.addView(englishBtn)

        setContentView(layout)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale("hi", "IN")
        }
    }

    override fun onDestroy() {
        tts.stop()
        tts.shutdown()
        super.onDestroy()
    }
}
