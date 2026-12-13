package io.github.viren070.aiostreams.tv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
        var initialFocus: TextView? = null
        items.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val row = TextView(context).apply {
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
            if (selected || (initialFocus == null && index == 0)) {
                initialFocus = row
            }
            listBox.addView(row)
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
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            val maxH = (context.resources.displayMetrics.heightPixels * 0.84f).toInt()
            setLayout(dp(340), WindowManager.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply {
                x = dp(28)
            }
            scroll.layoutParams = scroll.layoutParams.apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                if (bottom - top > maxH) {
                    setLayout(dp(340), maxH)
                }
            }
        }
        dialog.show()
        initialFocus?.let { target -> target.post { target.requestFocus() } }
        return dialog
    }
}
