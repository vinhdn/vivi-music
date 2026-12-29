package com.x7.music.ui

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.x7.music.R

/** Listens for a song name in Vietnamese while it is attached to the window. */
@SuppressLint("ViewConstructor")
class VoiceOverlay(
    context: Context, private val u: Units, private val onHeard: (String) -> Unit, private val onClose: () -> Unit,
) : FrameLayout(context) {
    private val heard = context.text(u, 32, bold = true, lines = 3).apply { gravity = Gravity.CENTER }
    private val again = context.pill(u, R.string.voice_again) { listen() }
    private var recognizer: SpeechRecognizer? = null

    init {
        setBackgroundColor(0xF20E0F12.toInt())
        isClickable = true
        setOnClickListener { onClose() }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_mic)
                setColorFilter(Palette.TEXT)
                background = box(Palette.ACCENT, u(70))
                setPadding(u(36), u(36), u(36), u(36))
            }, u(140), u(140))
            addView(heard, LinearLayout.LayoutParams(u(800), WRAP_CONTENT).apply { topMargin = u(32) })
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER
                addView(context.pill(u, R.string.cancel) { onClose() }, WRAP_CONTENT, u(72))
                addView(again, LinearLayout.LayoutParams(WRAP_CONTENT, u(72)).apply { marginStart = u(20) })
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = u(36) })
        }, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        listen()
    }

    override fun onDetachedFromWindow() {
        recognizer?.destroy()
        recognizer = null
        super.onDetachedFromWindow()
    }

    private fun listen() {
        recognizer?.destroy()
        heard.setText(R.string.voice_listening)
        again.visibility = INVISIBLE
        recognizer = SpeechRecognizer.createSpeechRecognizer(context, googleRecognizer(context)).apply {
            setRecognitionListener(listener)
            // Online on purpose: on the car EXTRA_PREFER_OFFLINE fails (no Vietnamese pack) and delays the start.
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            )
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults.transcript()?.let { heard.text = it }
        }

        override fun onResults(results: Bundle?) {
            val text = results.transcript()
            if (text == null) failed(R.string.voice_no_match) else onHeard(text)
        }

        override fun onError(error: Int) = failed(
            when (error) {
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> R.string.voice_network
                else -> R.string.voice_no_match
            }
        )
    }

    private fun failed(message: Int) {
        heard.setText(message)
        again.visibility = VISIBLE
    }

    private fun Bundle?.transcript(): String? =
        this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() }

    /** Google's recogniser when installed (the car's own may not know Vietnamese); null = the system's default. */
    private fun googleRecognizer(context: Context): ComponentName? = context.packageManager
        .queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE).setPackage("com.google.android.googlequicksearchbox"), 0)
        .firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
}
