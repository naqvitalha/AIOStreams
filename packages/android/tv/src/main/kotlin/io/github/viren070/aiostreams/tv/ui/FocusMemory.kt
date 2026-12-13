package io.github.viren070.aiostreams.tv.ui

/** Remembers the last focused card position per catalog row for smooth TV vertical navigation. */
class FocusMemory {
    private val lastByRow = HashMap<String, Int>()

    fun record(rowId: String, position: Int) {
        if (position >= 0) {
            lastByRow[rowId] = position
        }
    }

    fun positionFor(rowId: String, itemCount: Int): Int {
        if (itemCount <= 0) return 0
        val saved = lastByRow[rowId] ?: 0
        return saved.coerceIn(0, itemCount - 1)
    }

    fun clear() {
        lastByRow.clear()
    }
}
