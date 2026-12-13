package io.github.viren070.aiostreams.tv.ui

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Horizontal TV row LayoutManager that traps D-pad Left/Right inside the row so fast scrolling
 * or hitting the end of a row never escapes focus to another row (e.g. next Home row or Similar).
 * When [allowLeftEscapeAtStart] is true, pressing Left on item 0 returns null so focus can enter
 * the left navigation rail cleanly.
 */
class TvHorizontalLayoutManager(
    context: Context,
    private val allowLeftEscapeAtStart: Boolean = false,
) : LinearLayoutManager(context, RecyclerView.HORIZONTAL, false) {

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
