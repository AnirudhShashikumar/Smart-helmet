package com.example.smarthelmet.navigation

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/** Navigation media audio follows Android's active output, including paired audio headsets. */
class VoiceGuidance(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ change -> if (change < 0) stop() }, main)
        .build()
    private var engine: TextToSpeech? = null
    private var ready = false
    private var serial = 0
    private var playing: String? = null
    private val mutedState = MutableStateFlow(false)
    val muted = mutedState.asStateFlow()
    private val unavailableState = MutableStateFlow(false)
    val unavailable = unavailableState.asStateFlow()

    fun prepare() {
        if (engine != null) return
        engine = TextToSpeech(context) { status ->
            main.post {
                val tts = engine ?: return@post
                if (status != TextToSpeech.SUCCESS) {
                    unavailableState.value = true
                    return@post
                }
                // Instructions are currently generated in English. Preserve regional pronunciation.
                val locale = Locale.getDefault()
                val locales = listOf(locale.takeIf { it.language == "en" }, Locale.forLanguageTag("en-IN"),
                    Locale.US, Locale.UK).filterNotNull().distinct()
                val supported = locales.firstOrNull { tts.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE }
                ready = supported != null && tts.setLanguage(supported) >= TextToSpeech.LANG_AVAILABLE
                if (supported != null && ready) {
                    tts.voices.orEmpty().filter { !it.isNetworkConnectionRequired && it.locale.language == "en" }
                        .maxByOrNull { (if (it.locale.country == supported.country) 1_000 else 0) + it.quality }
                        ?.let { tts.voice = it }
                }
                unavailableState.value = !ready
                tts.setAudioAttributes(attributes)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = Unit
                    override fun onDone(id: String?) { finish(id) }
                    @Deprecated("Legacy TTS callback")
                    override fun onError(id: String?) { finish(id) }
                    override fun onError(id: String?, errorCode: Int) { finish(id) }
                    override fun onStop(id: String?, interrupted: Boolean) { finish(id) }
                })
            }
        }
    }

    fun speak(message: String) {
        val tts = engine ?: return
        if (!ready || muted.value) return
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        val id = "shelmet-${++serial}"
        playing = id
        if (tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) finish(id)
        main.postDelayed({ if (playing == id) stop() }, 15_000L)
    }

    private fun finish(id: String?) {
        main.post {
            if (playing == id && id != null) {
                playing = null
                audio.abandonAudioFocusRequest(focus)
            }
        }
    }

    fun toggleMute() {
        mutedState.value = !muted.value
        if (muted.value) stop()
    }

    fun stop() {
        playing = null
        engine?.stop()
        audio.abandonAudioFocusRequest(focus)
    }

    fun close() {
        stop()
        engine?.shutdown()
        engine = null
        main.removeCallbacksAndMessages(null)
    }
}
