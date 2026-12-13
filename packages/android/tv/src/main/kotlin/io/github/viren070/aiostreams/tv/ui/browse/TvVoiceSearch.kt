package io.github.viren070.aiostreams.tv.ui.browse

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Pure-native voice search controller (SpeechRecognizer + system dialog fallback) for Fire TV. */
class TvVoiceSearch(private val activity: ComponentActivity) {

    interface Callback {
        fun onVoiceListening(partialText: String?)
        fun onVoiceResult(text: String)
        fun onVoiceEnded(errorMessage: String?)
    }

    private var recognizer: SpeechRecognizer? = null
    private var activeCallback: Callback? = null

    private val permissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (activeCallback == null) return@registerForActivityResult
        if (granted) startInlineRecognizer() else launchSystemDialog()
    }

    private val dialogLauncher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val heard = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val cb = activeCallback
        activeCallback = null
        if (result.resultCode == Activity.RESULT_OK && heard != null) {
            cb?.onVoiceResult(heard)
        } else {
            cb?.onVoiceEnded(null)
        }
    }

    val isAvailable: Boolean by lazy {
        SpeechRecognizer.isRecognitionAvailable(activity) || hasDialogActivity()
    }

    fun start(callback: Callback) {
        cancel()
        activeCallback = callback
        when {
            !SpeechRecognizer.isRecognitionAvailable(activity) -> launchSystemDialog()
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ->
                startInlineRecognizer()
            else -> permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun cancel() {
        activeCallback = null
        recognizer?.cancel()
        stopRecognizer()
    }

    fun release() {
        stopRecognizer()
        activeCallback = null
    }

    private fun speechIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Search movies and shows")
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

    private fun hasDialogActivity(): Boolean =
        activity.packageManager.queryIntentActivities(speechIntent(), 0).isNotEmpty()

    private fun launchSystemDialog() {
        try {
            dialogLauncher.launch(speechIntent())
        } catch (_: ActivityNotFoundException) {
            val cb = activeCallback
            activeCallback = null
            cb?.onVoiceEnded("Voice search is not available on this device")
        }
    }

    val isListening: Boolean get() = recognizer != null || activeCallback != null

    private fun startInlineRecognizer() {
        stopRecognizer()
        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (_: SecurityException) {
            launchSystemDialog()
            return
        }
        recognizer = sr
        var latestPartial: String? = null
        sr.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    activeCallback?.onVoiceListening(null)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = firstMatch(partialResults) ?: return
                    latestPartial = text
                    activeCallback?.onVoiceListening(text)
                }

                override fun onResults(results: Bundle?) {
                    val text = firstMatch(results) ?: latestPartial
                    val cb = activeCallback
                    activeCallback = null
                    stopRecognizer()
                    if (text != null) cb?.onVoiceResult(text) else cb?.onVoiceEnded("Didn't catch that")
                }

                override fun onError(error: Int) {
                    stopRecognizer()
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        launchSystemDialog()
                        return
                    }
                    val cb = activeCallback
                    activeCallback = null
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
                        else -> "Voice search failed"
                    }
                    cb?.onVoiceEnded(msg)
                }

                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            },
        )
        sr.startListening(speechIntent().putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
    }

    private fun stopRecognizer() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun firstMatch(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
}
