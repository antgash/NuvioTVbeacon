package com.nuvio.tv.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import java.util.UUID

/**
 * beacon: a NavController whose saved back stack is only ever restored for the profile that opened it.
 *
 * Android can close Nuvio while beacon's Home is showing, keeping the open pages as saved state. If the
 * profile is then switched from beacon, a title opened from there used to start on top of the previous
 * profile's restored pages, so leaving the player landed on one of them. A switch while Nuvio is still
 * running already starts a fresh back stack; this does the same for a switch while it was closed.
 *
 * The controller is saved under a one-off session name, so a dropped back stack can't come back later,
 * even if its profile is chosen again.
 */
@Composable
fun rememberProfileNavController(profileId: Int): NavHostController {
    val session = rememberSaveable(profileId, saver = navSessionSaver(profileId)) { newNavSession(profileId) }
    return key(session) { rememberNavController() }
}

internal fun newNavSession(profileId: Int): String = "$profileId:${UUID.randomUUID()}"

/** The saved session if [profileId] opened it, otherwise null (start a new one). */
internal fun restoreNavSession(saved: String, profileId: Int): String? =
    saved.takeIf { it.substringBefore(':') == profileId.toString() }

private fun navSessionSaver(profileId: Int) = Saver<String, String>(
    save = { it },
    restore = { restoreNavSession(it, profileId) }
)
