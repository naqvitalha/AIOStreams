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
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * True-black (#000000) OLED burn-in-safe screensaver shown when the app is idle (browsing or
 * paused) for the user's configured delay. Slowly shifts a dim clock + label across the screen
 * every 20s so no OLED pixel stays lit in one place, while keeping FLAG_KEEP_SCREEN_ON so Fire TV won't sleep.
 */
class OledScreensaverOverlay(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val is24Hour = DateFormat.is24HourFormat(context)
    private val dateFmt = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

    private val clockView = TextView(context).apply {
        setTextColor(0x55FFFFFF)
        textSize = 42f
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        gravity = Gravity.CENTER_HORIZONTAL
        isSingleLine = true
    }

    private val titleView = TextView(context).apply {
        setTextColor(0x38FFFFFF)
        textSize = 14f
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private val contentBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        minimumWidth = dp(220)
        addView(
            clockView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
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
    private var returnFocus: WeakReference<View>? = null
    val isShowing: Boolean get() = root.visibility == View.VISIBLE

    fun show(currentFocus: View? = null) {
        if (currentFocus != null && currentFocus !== root) {
            returnFocus = WeakReference(currentFocus)
        }
        updateClock()
        root.bringToFront()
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
            returnFocus?.get()?.takeIf { it.isAttachedToWindow && it.isShown }?.requestFocus()
            returnFocus = null
        }
    }

    private fun updateClock() {
        val now = System.currentTimeMillis()
        clockView.text = PlayerLogic.formatCurrentClock(now, is24Hour)
        titleView.text = dateFmt.format(Date(now))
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
