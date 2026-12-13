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
 * 3. Only applies a horizontal lookahead scroll margin during Left/Right moves — landing on a
 *    visible card via Up/Down never randomly scrolls the row horizontally.
 */
class TvHorizontalLayoutManager(
    context: Context,
    private val allowLeftEscapeAtStart: Boolean = false,
) : LinearLayoutManager(context, RecyclerView.HORIZONTAL, false) {

    private var horizontalFocusMove = false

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
        val applyMargin = horizontalFocusMove
        horizontalFocusMove = false

        val parentLeft = paddingLeft
        val parentRight = width - paddingRight
        val childLeft = child.left + rect.left - child.scrollX
        val childRight = childLeft + rect.width()
        val margin = if (applyMargin) (width * 0.14f).toInt() else 0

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
            horizontalFocusMove = false
            return super.onInterceptFocusSearch(focused, direction)
        }
        val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
        val pos = getPosition(itemView)
        if (pos == RecyclerView.NO_POSITION) return super.onInterceptFocusSearch(focused, direction)

        horizontalFocusMove = true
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

/**
 * Vertical TV rows LayoutManager that clamps D-pad Up at row 0 and D-pad Down at the last row
 * so scrolling vertically never leaks focus into the side navigation rail.
 */
class TvVerticalLayoutManager(context: Context) : LinearLayoutManager(context, RecyclerView.VERTICAL, false) {

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        extraLayoutSpace[0] = 320
        extraLayoutSpace[1] = 320
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        if (direction != View.FOCUS_UP && direction != View.FOCUS_DOWN) {
            return super.onInterceptFocusSearch(focused, direction)
        }
        val rowView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
        val pos = getPosition(rowView)
        if (pos == RecyclerView.NO_POSITION) return super.onInterceptFocusSearch(focused, direction)

        return when (direction) {
            View.FOCUS_UP -> {
                if (pos <= 0) {
                    focused
                } else if (findViewByPosition(pos - 1) == null) {
                    scrollToPosition(pos - 1)
                    focused
                } else {
                    super.onInterceptFocusSearch(focused, direction)
                }
            }
            View.FOCUS_DOWN -> {
                if (pos >= itemCount - 1) {
                    focused
                } else if (findViewByPosition(pos + 1) == null) {
                    scrollToPosition(pos + 1)
                    focused
                } else {
                    super.onInterceptFocusSearch(focused, direction)
                }
            }
            else -> super.onInterceptFocusSearch(focused, direction)
        }
    }
}
