package io.github.viren070.aiostreams.tv.ui

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Horizontal TV row LayoutManager that:
 * 1. Keeps ~half a screen of extra cards pre-laid-out off-screen so holding D-pad Left/Right
 *    moves strictly monotonically (pos -> pos+1) without FocusFinder bouncing or jumping backward.
 * 2. Traps Left/Right at row ends so focus never escapes to another row (allowing Left at item 0
 *    to enter the side navigation rail when [allowLeftEscapeAtStart] is true).
 * 3. Keeps a breathing-room margin ahead of the focused card so the next card is always visible.
 */
class TvHorizontalLayoutManager(
    context: Context,
    private val allowLeftEscapeAtStart: Boolean = false,
) : LinearLayoutManager(context, RecyclerView.HORIZONTAL, false) {

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        val extra = (width / 2).coerceAtLeast(300)
        extraLayoutSpace[0] = extra
        extraLayoutSpace[1] = extra
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean,
    ): Boolean {
        val parentLeft = paddingLeft
        val parentRight = width - paddingRight
        val childLeft = child.left + rect.left - child.scrollX
        val childRight = childLeft + rect.width()
        val margin = (width * 0.14f).toInt()

        val offScreenLeft = minOf(0, childLeft - (parentLeft + margin))
        val offScreenRight = maxOf(0, childRight - (parentRight - margin))
        val dx = if (offScreenLeft != 0) offScreenLeft else offScreenRight
        if (dx == 0 || !parent.canScrollHorizontally(dx)) return false

        if (immediate) {
            parent.scrollBy(dx, 0)
        } else {
            parent.smoothScrollBy(dx, 0)
        }
        return true
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        if (direction != View.FOCUS_LEFT && direction != View.FOCUS_RIGHT) {
            return super.onInterceptFocusSearch(focused, direction)
        }
        val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
        val pos = getPosition(itemView)
        if (pos == RecyclerView.NO_POSITION) return super.onInterceptFocusSearch(focused, direction)

        return when (direction) {
            View.FOCUS_RIGHT -> {
                if (pos >= itemCount - 1) {
                    focused
                } else {
                    findViewByPosition(pos + 1) ?: run {
                        scrollToPosition(pos + 1)
                        focused
                    }
                }
            }
            View.FOCUS_LEFT -> {
                if (pos <= 0) {
                    if (allowLeftEscapeAtStart) null else focused
                } else {
                    findViewByPosition(pos - 1) ?: run {
                        scrollToPosition(pos - 1)
                        focused
                    }
                }
            }
            else -> super.onInterceptFocusSearch(focused, direction)
        }
    }
}
