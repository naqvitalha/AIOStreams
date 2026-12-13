package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.tv.ui.FocusMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusMemoryTest {

    @Test
    fun remembersAndClampsRowFocusPositions() {
        val memory = FocusMemory()
        assertEquals(0, memory.positionFor("movies", 10))

        memory.record("movies", 7)
        assertEquals(7, memory.positionFor("movies", 10))
        // Clamps safely if a catalog shrinks after refresh.
        assertEquals(3, memory.positionFor("movies", 4))
        assertEquals(0, memory.positionFor("movies", 0))

        memory.record("movies", -1)
        assertEquals(7, memory.positionFor("movies", 10))

        memory.clear()
        assertEquals(0, memory.positionFor("movies", 10))
    }

    @Test
    fun imageBudgetStaysWithinFirestickLowRamEnvelope() {
        assertTrue(ImageBudget.MEMORY_CACHE_BYTES in (12L * 1024 * 1024)..(24L * 1024 * 1024))
        assertTrue(ImageBudget.DISK_CACHE_BYTES <= 64L * 1024 * 1024)
    }
}
