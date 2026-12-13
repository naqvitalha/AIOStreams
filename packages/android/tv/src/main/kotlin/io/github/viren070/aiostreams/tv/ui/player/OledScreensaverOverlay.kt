package io.github.viren070.aiostreams.tv.ui.player

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.viren070.aiostreams.tv.data.PlayerLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * True-black (#000000) OLED burn-in-safe screensaver shown after playback is paused for the
 * user's configured delay. Slowly shifts a dim clock + paused title across the screen every 20s
 * so no OLED pixel stays lit in one place, while keeping FLAG_KEEP_SCREEN_ON so Firestick won't sleep.
 */
class OledScreensaverOverlay(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val is24Hour = DateFormat.is24HourFormat(context)

    private val clockView = TextView(context).apply {
        setTextColor(0x55FFFFFF)
        textSize = 42f
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private val titleView = TextView(context).apply {
        setTextColor(0x38FFFFFF)
        textSize = 14f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private val contentBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(clockView)
        addView(
            titleView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )
    }

    val root: FrameLayout = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        addView(
            contentBox,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
    }

    private var driftJob: Job? = null
    val isShowing: Boolean get() = root.visibility == View.VISIBLE

    fun show(title: String) {
        titleView.text = if (title.isNotBlank()) "Paused  ·  $title" else "Paused"
        updateClock()
        root.visibility = View.VISIBLE
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(350L).start()
        root.requestFocus()
        positionRandomly(animate = false)

        driftJob?.cancel()
        driftJob = scope.launch {
            while (isActive) {
                delay(DRIFT_INTERVAL_MS)
                updateClock()
                positionRandomly(animate = true)
            }
        }
    }

    fun dismiss() {
        driftJob?.cancel()
        driftJob = null
        if (root.visibility != View.GONE) {
            root.animate().cancel()
            root.visibility = View.GONE
        }
    }

    private fun updateClock() {
        clockView.text = PlayerLogic.formatCurrentClock(System.currentTimeMillis(), is24Hour)
    }

    private fun positionRandomly(animate: Boolean) {
        val place = {
            val w = root.width
            val h = root.height
            val cw = contentBox.width.coerceAtLeast(dp(180))
            val ch = contentBox.height.coerceAtLeast(dp(80))
            val pad = dp(64)
            val maxX = (w - cw - pad * 2).coerceAtLeast(1)
            val maxY = (h - ch - pad * 2).coerceAtLeast(1)
            val nextX = (pad + Random.nextInt(maxX)).toFloat()
            val nextY = (pad + Random.nextInt(maxY)).toFloat()
            if (animate) {
                contentBox.animate().alpha(0f).setDuration(400L).withEndAction {
                    contentBox.translationX = nextX
                    contentBox.translationY = nextY
                    contentBox.animate().alpha(1f).setDuration(400L).start()
                }.start()
            } else {
                contentBox.translationX = nextX
                contentBox.translationY = nextY
                contentBox.alpha = 1f
            }
        }
        if (root.width > 0) place() else root.post(place)
    }

    private companion object {
        const val DRIFT_INTERVAL_MS = 20_000L
    }
}
