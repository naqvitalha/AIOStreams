package io.github.viren070.aiostreams.tv.player

import android.app.PendingIntent
import android.content.Intent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.tv.TvMainActivity

/** MediaSessionService for Fire TV remote media keys & OS playback state. */
class TvPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val activePlayer = player
        if (activePlayer == null) {
            stopSelf()
            return
        }
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, TvMainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        session = MediaSession.Builder(this, activePlayer)
            .setSessionActivity(open)
            .setCallback(
                object : MediaSession.Callback {
                    // Fire OS sends a virtual KEYCODE_MEDIA_PAUSE when HDMI relinks after a display mode switch.
                    override fun onMediaButtonEvent(
                        session: MediaSession,
                        controllerInfo: MediaSession.ControllerInfo,
                        intent: Intent,
                    ): Boolean {
                        val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        val system = key != null && key.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD
                        val ignored = system && key.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE && expectedDrop()
                        if (ignored && key.action == KeyEvent.ACTION_DOWN) {
                            AppLog.i(TAG, "ignored Fire OS virtual pause during HDMI relink")
                        }
                        return ignored || super.onMediaButtonEvent(session, controllerInfo, intent)
                    }
                },
            )
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "tv-session"
        var player: Player? = null
        var expectedDrop: () -> Boolean = { false }
    }
}
