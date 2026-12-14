package io.github.viren070.aiostreams.tv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import coil3.load
import coil3.request.crossfade
import coil3.size.Scale
import io.github.viren070.aiostreams.tv.R

/**
 * Compact, sleek dark contextual side-menu for TV (Home item actions, Player Audio/Subtitles/
 * Chapters/Speed, Discover filters, Settings choices). Anchored cleanly to the right edge with
 * subtle dim so the underlying artwork/video stays visible, with reliable D-pad focus trapping.
 */
object TvContextMenu {

    fun show(
        context: Context,
        title: String,
        items: List<String>,
        selectedIndex: Int = -1,
        thumbnails: List<Bitmap?>? = null,
        imageUrls: List<String?>? = null,
        anchor: View? = null,
        onDismiss: () -> Unit = {},
        onPick: (Int) -> Unit,
    ): Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val dialog = Dialog(context, R.style.Theme_AIOStreamsTv_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_tv_panel)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val header = TextView(context).apply {
            text = title
            setTextColor(context.getColor(R.color.tv_text_primary))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(4), dp(10), dp(10))
        }
        root.addView(header)

        val listBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        var initialFocus: View? = null
        val hasThumbs = thumbnails != null || imageUrls != null
        items.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val thumb = thumbnails?.getOrNull(index)
            val thumbUrl = imageUrls?.getOrNull(index)
            val rowView: View = if (hasThumbs) {
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_rail_item)
                    isFocusable = true
                    isClickable = true
                    isSelected = selected
                    setPadding(dp(8), dp(6), dp(10), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(4) }
                    val img = ImageView(context).apply {
                        setBackgroundResource(R.drawable.bg_poster_surface)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        outlineProvider = ViewOutlineProvider.BACKGROUND
                        clipToOutline = true
                        when {
                            thumb != null -> setImageBitmap(thumb)
                            !thumbUrl.isNullOrBlank() -> load(thumbUrl) {
                                size(160, 90)
                                scale(Scale.FILL)
                                crossfade(100)
                            }
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(72), dp(40)).apply {
                            marginEnd = dp(10)
                        }
                    }
                    addView(img)
                    val tv = TextView(context).apply {
                        text = if (selected) "✓  $label" else label
                        setTextColor(context.getColorStateList(R.color.tv_button_text))
                        textSize = 13f
                        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        isDuplicateParentStateEnabled = true
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    addView(tv)
                    setOnClickListener {
                        dialog.dismiss()
                        onPick(index)
                    }
                }
            } else {
                TextView(context).apply {
                    text = if (selected) "✓  $label" else label
                    setTextColor(context.getColorStateList(R.color.tv_button_text))
                    setBackgroundResource(R.drawable.bg_rail_item)
                    textSize = 14f
                    typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    isFocusable = true
                    isClickable = true
                    isSelected = selected
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = dp(2)
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        onPick(index)
                    }
                }
            }
            if (selected || (initialFocus == null && index == 0)) {
                initialFocus = rowView
            }
            listBox.addView(rowView)
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = ScrollView.OVER_SCROLL_NEVER
            addView(listBox)
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        dialog.setContentView(root)
        dialog.setOnDismissListener { onDismiss() }
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(0.28f)
            val dm = context.resources.displayMetrics
            val screenW = dm.widthPixels
            val screenH = dm.heightPixels
            val panelW = dp(340)
            val margin = dp(24)
            val maxH = (screenH * 0.80f).toInt()
            setLayout(panelW, WindowManager.LayoutParams.WRAP_CONTENT)
            scroll.layoutParams = scroll.layoutParams.apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }

            val validAnchor = anchor?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
            if (validAnchor != null) {
                // Measure panel upfront before show() so it opens at the exact final position with zero jump.
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(panelW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
                )
                val measuredH = root.measuredHeight.coerceIn(dp(64), maxH)
                if (root.measuredHeight > maxH) {
                    setLayout(panelW, maxH)
                }

                val loc = IntArray(2)
                validAnchor.getLocationInWindow(loc)
                val anchorX = loc[0]
                val anchorY = loc[1]
                val anchorW = validAnchor.width
                val anchorH = validAnchor.height
                val isBottomBar = anchorY > (screenH * 0.72f)
                setGravity(Gravity.TOP or Gravity.START)

                val targetX = if (isBottomBar) {
                    (anchorX + anchorW / 2 - panelW / 2).coerceIn(margin, (screenW - panelW - margin).coerceAtLeast(margin))
                } else {
                    val rightSpot = anchorX + anchorW + dp(12)
                    if (rightSpot + panelW + margin <= screenW) {
                        rightSpot
                    } else {
                        (anchorX - panelW - dp(12)).coerceIn(margin, (screenW - panelW - margin).coerceAtLeast(margin))
                    }
                }
                val targetY = if (isBottomBar) {
                    (anchorY - measuredH - dp(12)).coerceIn(margin, (screenH - measuredH - margin).coerceAtLeast(margin))
                } else {
                    (anchorY + (anchorH - measuredH).coerceAtMost(0) / 2)
                        .coerceIn(margin, (screenH - measuredH - margin).coerceAtLeast(margin))
                }
                attributes = attributes.apply {
                    x = targetX
                    y = targetY
                }
            } else {
                setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
                attributes = attributes.apply {
                    x = dp(28)
                }
                root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                    if (bottom - top > maxH) {
                        setLayout(panelW, maxH)
                    }
                }
            }
        }
        dialog.show()
        initialFocus?.let { target -> target.post { target.requestFocus() } }
        return dialog
    }
}
