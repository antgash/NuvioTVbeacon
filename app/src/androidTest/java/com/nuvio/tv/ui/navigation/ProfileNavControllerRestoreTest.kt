package com.nuvio.tv.ui.navigation

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Android closes Nuvio in the background, then it comes back for the same or for another profile. */
class ProfileNavControllerRestoreTest {
    @get:Rule
    val rule = createComposeRule()

    private lateinit var controller: NavHostController
    private var profileId = MARIE
    private val restoration by lazy { StateRestorationTester(rule) }

    @Test
    fun samePagesComeBackForTheSameProfile() {
        openDetailsAsMarie()
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(listOf("home", "details"), openPages())
    }

    @Test
    fun anotherProfileStartsAtHome() {
        openDetailsAsMarie()
        profileId = ANTHONY
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(listOf("home"), openPages())

        rule.runOnUiThread { controller.navigate("player") }
        rule.waitForIdle()
        rule.runOnUiThread { controller.popBackStack() }
        assertEquals(listOf("home"), openPages())
    }

    @Test
    fun droppedPagesStayGoneWhenTheirProfileReturns() {
        openDetailsAsMarie()
        profileId = ANTHONY
        restoration.emulateSavedInstanceStateRestore()
        profileId = MARIE
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(listOf("home"), openPages())
    }

    private fun openDetailsAsMarie() {
        restoration.setContent {
            controller = rememberProfileNavController(profileId)
            NavHost(controller, startDestination = "home") {
                listOf("home", "details", "player").forEach { route -> composable(route) { BasicText(route) } }
            }
        }
        rule.runOnUiThread { controller.navigate("details") }
        rule.waitForIdle()
        assertEquals(listOf("home", "details"), openPages())
    }

    private fun openPages(): List<String> = rule.runOnIdle {
        // The first entry is the graph itself, which has no route.
        controller.currentBackStack.value.mapNotNull { it.destination.route }
    }

    private companion object {
        const val MARIE = 2
        const val ANTHONY = 1
    }
}
