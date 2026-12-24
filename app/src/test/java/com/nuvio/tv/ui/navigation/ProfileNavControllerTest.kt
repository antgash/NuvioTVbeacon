package com.nuvio.tv.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ProfileNavControllerTest {
    @Test
    fun `a saved session is restored for the profile that opened it`() {
        val session = newNavSession(2)
        assertEquals(session, restoreNavSession(session, 2))
    }

    @Test
    fun `a saved session is dropped for any other profile`() {
        assertNull(restoreNavSession(newNavSession(2), 1))
        assertNull(restoreNavSession(newNavSession(12), 1))
        assertNull(restoreNavSession(newNavSession(1), 12))
    }

    @Test
    fun `sessions of one profile are never reused`() {
        assertNotEquals(newNavSession(1), newNavSession(1))
    }
}
