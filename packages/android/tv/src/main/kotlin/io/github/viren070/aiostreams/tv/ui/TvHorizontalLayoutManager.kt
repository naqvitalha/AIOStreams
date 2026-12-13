package io.github.viren070.aiostreams.tv.ui

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.R
import kotlin.math.abs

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

    var suppressScrollOnFocus: Boolean = false
    private var horizontalFocusMove = false

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        extraLayoutSpace[0] = 220
        extraLayoutSpace[1] = 220
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean,
    ): Boolean {
        if (suppressScrollOnFocus) return false
        val applyMargin = horizontalFocusMove
        horizontalFocusMove = false

        val parentLeft = paddingLeft
        val parentRight = width - paddingRight
        val childLeft = child.left + rect.left - child.scrollX
        val childRight = childLeft + rect.width()
        val margin = if (applyMargin) (width * 0.14f).toInt() else -12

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
                    val next = findViewByPosition(pos + 1)
                    when {
                        next == null -> {
                            scrollToPosition(pos + 1)
                            focused
                        }
                        !next.isFocusable -> focused
                        else -> next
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
 * TV GridLayoutManager that traps D-pad Right at the end of each row, traps Down at the bottom
 * row (holding focus during progressive loading instead of leaking to the side menu), and only
 * lets column 0 escape Left into the side navigation rail.
 */
class TvGridLayoutManager(
    context: Context,
    spanCount: Int,
) : GridLayoutManager(context, spanCount) {

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        extraLayoutSpace[0] = 240
        extraLayoutSpace[1] = 240
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
        val pos = getPosition(itemView)
        if (pos == RecyclerView.NO_POSITION) return super.onInterceptFocusSearch(focused, direction)

        return when (direction) {
            View.FOCUS_RIGHT -> {
                val atRowEnd = (pos + 1) % spanCount == 0 || pos >= itemCount - 1
                if (atRowEnd) focused else findViewByPosition(pos + 1) ?: focused
            }
            View.FOCUS_LEFT -> {
                if (pos % spanCount == 0) null else findViewByPosition(pos - 1) ?: focused
            }
            View.FOCUS_DOWN -> {
                val target = pos + spanCount
                if (target >= itemCount) {
                    val lastRowStart = ((itemCount - 1) / spanCount) * spanCount
                    if (pos < lastRowStart) {
                        findViewByPosition(itemCount - 1) ?: focused
                    } else {
                        focused
                    }
                } else {
                    findViewByPosition(target) ?: run {
                        scrollToPosition(target)
                        focused
                    }
                }
            }
            View.FOCUS_UP -> {
                val target = pos - spanCount
                if (target < 0) {
                    null // Let focus move up to filter bar / search bar cleanly.
                } else {
                    findViewByPosition(target) ?: run {
                        scrollToPosition(target)
                        focused
                    }
                }
            }
            else -> super.onInterceptFocusSearch(focused, direction)
        }
    }
}

/**
 * Vertical TV rows LayoutManager that:
 * - Clamps D-pad Up at [minFocusablePos] and Down at the last row so vertical scrolling never
 *   leaks focus into the side navigation rail.
 * - Resolves Up/Down targets directly inside the adjacent row's horizontal `row_cards` RecyclerView
 *   so moving from a right-hand card across a shorter row never skips the short row.
 * - Optionally clamps D-pad Right when [trapRight] is true (e.g. Settings list).
 */
class TvVerticalLayoutManager(
    context: Context,
    private val minFocusablePos: Int = 0,
    private val trapRight: Boolean = false,
) : LinearLayoutManager(context, RecyclerView.VERTICAL, false) {

    var suppressScrollOnFocus: Boolean = false

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        extraLayoutSpace[0] = 160
        extraLayoutSpace[1] = 160
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean,
    ): Boolean {
        if (suppressScrollOnFocus) return false
        val parentTop = paddingTop
        val parentBottom = height - paddingBottom
        val childTop = child.top + rect.top - child.scrollY
        val childBottom = childTop + rect.height()
        // Never nudge vertical scroll if the row is already visibly on screen (prevents Back misalignment).
        if (childTop >= parentTop - 16 && childBottom <= parentBottom + 16) return false
        return super.requestChildRectangleOnScreen(parent, child, rect, immediate, focusedChildVisible)
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        if (trapRight && direction == View.FOCUS_RIGHT) {
            return focused
        }
        if (direction != View.FOCUS_UP && direction != View.FOCUS_DOWN) {
            return super.onInterceptFocusSearch(focused, direction)
        }
        val rowView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
        val pos = getPosition(rowView)
        if (pos == RecyclerView.NO_POSITION) return super.onInterceptFocusSearch(focused, direction)

        val targetPos = if (direction == View.FOCUS_UP) pos - 1 else pos + 1
        if (targetPos < minFocusablePos || targetPos >= itemCount) {
            return focused
        }
        val targetRow = findViewByPosition(targetPos)
        if (targetRow == null) {
            scrollToPosition(targetPos)
            return focused
        }
        val targetCards = targetRow.findViewById<RecyclerView>(R.id.row_cards)
        if (targetCards != null && targetCards.childCount > 0) {
            return closestFocusableChild(targetCards, focused) ?: focused
        }
        return super.onInterceptFocusSearch(focused, direction)
    }

    private fun closestFocusableChild(rowCards: RecyclerView, from: View): View? {
        val fromLoc = IntArray(2)
        from.getLocationOnScreen(fromLoc)
        val fromCenterX = fromLoc[0] + from.width / 2
        val childLoc = IntArray(2)
        var best: View? = null
        var bestDist = Int.MAX_VALUE
        for (i in 0 until rowCards.childCount) {
            val child = rowCards.getChildAt(i) ?: continue
            if (!child.isFocusable || child.visibility != View.VISIBLE) continue
            child.getLocationOnScreen(childLoc)
            val centerX = childLoc[0] + child.width / 2
            val dist = abs(centerX - fromCenterX)
            if (dist < bestDist) {
                bestDist = dist
                best = child
            }
        }
        return best
    }
}
