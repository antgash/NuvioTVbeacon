package com.nuvio.tv.core.sync.androidtv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RealTitleTest {
    @Test
    fun `an id is not a title`() {
        assertNull(realTitleOrNull("tt32544507", "tt32544507"))
        assertNull(realTitleOrNull("tmdb:245703", "tmdb:245703"))
        assertNull(realTitleOrNull("tt32544507", "tmdb:245703"))
        assertNull(realTitleOrNull("  ", "tt32544507"))
        assertNull(realTitleOrNull(null, "tt32544507"))
    }

    @Test
    fun `titles are kept`() {
        assertEquals("The Creep Tapes", realTitleOrNull(" The Creep Tapes ", "tt32544507"))
        assertEquals("1923", realTitleOrNull("1923", "tt18335752"))
    }
}
