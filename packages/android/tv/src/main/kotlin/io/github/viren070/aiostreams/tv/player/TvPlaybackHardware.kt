package io.github.viren070.aiostreams.tv.player

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.audio.AudioFocusRequestCompat
import androidx.media3.common.audio.AudioManagerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import io.github.viren070.aiostreams.logs.AppLog
import kotlin.math.abs
import kotlin.math.max

/** Holds audio focus while playing; ignores HDMI audio drop during Fire TV refresh-rate relink. */
@OptIn(UnstableApi::class)
class TvAudioFocus(
    private val context: Context,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
    private val expectedDrop: () -> Boolean,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
        )
        .setOnAudioFocusChangeListener(::onChange)
        .build()

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (expectedDrop()) {
                AppLog.i(TAG, "audio output dropped during display mode switch; playing on")
                return
            }
            AppLog.i(TAG, "audio output disconnected; pausing")
            pause()
        }
    }

    private var playing = false
    private var resumeOnGain = false
    private var noisyRegistered = false

    fun update(playing: Boolean) {
        if (playing == this.playing) return
        this.playing = playing
        if (playing) {
            resumeOnGain = false
            AudioManagerCompat.requestAudioFocus(audio, request)
            if (!noisyRegistered) {
                ContextCompat.registerReceiver(
                    context,
                    noisy,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                noisyRegistered = true
            }
        } else {
            if (!resumeOnGain) AudioManagerCompat.abandonAudioFocusRequest(audio, request)
            unregisterNoisy()
        }
    }

    fun release() {
        playing = false
        resumeOnGain = false
        unregisterNoisy()
        AudioManagerCompat.abandonAudioFocusRequest(audio, request)
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        noisyRegistered = false
        runCatching { context.unregisterReceiver(noisy) }
    }

    private fun onChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnGain = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnGain = playing
                pause()
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnGain) {
                resumeOnGain = false
                resume()
            }
        }
    }

    private companion object {
        const val TAG = "tv-audio"
    }
}

/** Matches TV HDMI display mode to the video's frame rate when enabled, restoring on stop. */
class TvFrameRateMatch(
    private val activity: Activity,
    private val hold: () -> Boolean,
    private val resume: () -> Unit,
) {
    var enabled = false
        set(value) {
            field = value
            if (!value) restore()
        }

    private val main = Handler(Looper.getMainLooper())
    private var matched = 0.0
    private var originalModeId: Int? = null
    private var waiting: Runnable? = null
    private var switchedAt = -RELINK_MS

    fun match(frameRate: Double?) {
        if (frameRate == null || !enabled) return restore()
        if (abs(frameRate - matched) < 0.01) return
        matched = frameRate
        val display = activity.window.decorView.display ?: return
        val active = display.mode
        val best = choose(display.supportedModes.filter { it.sameSize(active) }, frameRate.toFloat()) ?: return
        if (best.modeId == active.modeId) return
        if (originalModeId == null) originalModeId = activity.window.attributes.preferredDisplayModeId
        AppLog.i(TAG, "switching display ${active.refreshRate} -> ${best.refreshRate} Hz for $frameRate fps")
        prefer(best.modeId)
        val held = hold()
        waitForSwitch(display, best) {
            switchedAt = SystemClock.uptimeMillis()
            if (held) resume()
        }
    }

    /** Fire TV relinks HDMI after a mode switch, briefly dropping audio. */
    fun relinking(): Boolean = SystemClock.uptimeMillis() - switchedAt < RELINK_MS

    fun restore() {
        matched = 0.0
        cancelWait()
        val orig = originalModeId ?: return
        originalModeId = null
        prefer(orig)
        switchedAt = SystemClock.uptimeMillis()
    }

    fun release() {
        restore()
    }

    private fun prefer(modeId: Int) {
        val params = activity.window.attributes
        params.preferredDisplayModeId = modeId
        activity.window.attributes = params
    }

    private fun waitForSwitch(display: Display, mode: Display.Mode, then: () -> Unit) {
        cancelWait()
        val start = SystemClock.uptimeMillis()
        var stable = 0
        val poll = object : Runnable {
            override fun run() {
                stable = if (display.mode.refreshRate.near(mode.refreshRate)) stable + 1 else 0
                val waited = SystemClock.uptimeMillis() - start
                if (stable >= 2 || waited > SWITCH_TIMEOUT_MS) {
                    waiting = null
                    return then()
                }
                main.postDelayed(this, POLL_MS)
            }
        }
        waiting = poll
        main.postDelayed(poll, POLL_MS)
    }

    private fun cancelWait() {
        waiting?.let(main::removeCallbacks)
        waiting = null
    }

    private companion object {
        const val TAG = "tv-display"
        const val POLL_MS = 60L
        const val SWITCH_TIMEOUT_MS = 4000L
        const val RELINK_MS = 5000L

        fun Display.Mode.sameSize(other: Display.Mode) =
            physicalWidth == other.physicalWidth && physicalHeight == other.physicalHeight

        fun Float.near(target: Float) = abs(this - target) <= max(0.08f, target * 0.003f)

        fun choose(modes: List<Display.Mode>, fps: Float): Display.Mode? =
            listOf(1f, 2f, 2.5f).firstNotNullOfOrNull { mult ->
                val target = fps * mult
                modes.filter { it.refreshRate.near(target) }.minByOrNull { abs(it.refreshRate - target) }
            }
    }
}

/** Queries HDMI/system passthrough codec support (Dolby/DTS) in mpv `audio-spdif` format. */
@OptIn(UnstableApi::class)
class TvPassthrough(context: Context, changed: () -> Unit) {
    private var capabilities: AudioCapabilities
    private val receiver = AudioCapabilitiesReceiver(
        context,
        {
            capabilities = it
            changed()
        },
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
        null,
    )

    init {
        capabilities = receiver.register()
    }

    fun supported(wanted: List<String>): List<String> {
        val codecs = SPDIF.filter { (encodings) -> encodings.any(capabilities::supportsEncoding) }.map { it.second }
        return wanted.mapNotNull { name ->
            name.takeIf { it in codecs } ?: "dts".takeIf { name == "dts-hd" && it in codecs }
        }
    }

    fun release() {
        runCatching { receiver.unregister() }
    }

    private companion object {
        val SPDIF = listOf(
            listOf(C.ENCODING_AC3) to "ac3",
            listOf(C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC) to "eac3",
            listOf(C.ENCODING_DTS) to "dts",
            listOf(C.ENCODING_DTS_HD) to "dts-hd",
            listOf(C.ENCODING_DOLBY_TRUEHD) to "truehd",
        )
    }
}

/** Manages fullscreen immersive bars and FLAG_KEEP_SCREEN_ON during TV playback. */
class TvPlayerWindow(private val activity: Activity) {
    fun setImmersive(on: Boolean) {
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun keepAwake(on: Boolean) {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) activity.window.addFlags(flag) else activity.window.clearFlags(flag)
    }
}
