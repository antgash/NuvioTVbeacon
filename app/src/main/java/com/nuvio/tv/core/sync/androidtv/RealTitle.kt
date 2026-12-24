package com.nuvio.tv.core.sync.androidtv

private val IMDB_ID = Regex("tt\\d+")

/**
 * beacon: [name] when it is a title, or null when it is blank or only an ID.
 *
 * Trackers fill in the content ID (e.g. "tt32544507") when they have no title for something. Treated
 * as a title, it hid the real one from the add-on and showed on the launcher's Continue Watching.
 */
internal fun realTitleOrNull(name: String?, contentId: String): String? =
    name?.trim()?.takeIf { it.isNotEmpty() && it != contentId.trim() && !IMDB_ID.matches(it) }
