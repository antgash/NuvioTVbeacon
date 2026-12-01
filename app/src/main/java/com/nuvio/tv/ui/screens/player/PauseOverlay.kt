package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.theme.NuvioTheme

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.tv.material3.Border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.domain.model.MetaCastMember
import android.text.format.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.ui.util.contentTextDirection
import com.nuvio.tv.ui.util.toAbsoluteAlignment
import com.nuvio.tv.ui.util.localizeEpisodeTitle

@Composable
fun PauseOverlay(
    visible: Boolean,
    onClose: () -> Unit,
    title: String,
    logo: String?,
    episodeTitle: String?,
    season: Int?,
    episode: Int?,
    year: String?,
    type: String?,
    description: String?,
    cast: List<MetaCastMember>,
    modifier: Modifier = Modifier,
    showClock: Boolean = true
) {
    var selectedCastMember by remember { mutableStateOf<MetaCastMember?>(null) }

    PlayerOverlayScaffold(
        visible = visible,
        onDismiss = onClose,
        modifier = modifier,
        captureKeys = false,
        dismissOnBackgroundClick = true,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = NuvioTheme.spacing.huge,
            end = NuvioTheme.spacing.huge,
            top = 40.dp,
            bottom = 32.dp
        ),
        topEndContent = {
            if (showClock) {
                PauseOverlayClock()
            }
        }
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Bottom
        ) {
            if (selectedCastMember != null) {
                CastDetailView(
                    member = selectedCastMember!!,
                    onBack = { selectedCastMember = null }
                )
            } else {
                PauseMetadataView(
                    title = title,
                    logo = logo,
                    episodeTitle = episodeTitle,
                    season = season,
                    episode = episode,
                    year = year,
                    type = type,
                    description = description,
                    cast = cast,
                    onCastSelected = { selectedCastMember = it }
                )
            }
        }
    }
}

@Composable
private fun PauseOverlayClock(modifier: Modifier = Modifier) {
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    val context = LocalContext.current
    val formatter = remember(context) { DateFormat.getTimeFormat(context) }

    LaunchedEffect(Unit) {
        while (true) {
            val current = System.currentTimeMillis()
            nowMillis = current
            val delayMs = (60_000L - (current % 60_000L)).coerceAtLeast(1_000L)
            delay(delayMs)
        }
    }

    Text(
        text = formatter.format(Date(nowMillis)),
        style = MaterialTheme.typography.headlineSmall.copy(
            fontWeight = FontWeight.Normal,
            fontSize = 34.sp
        ),
        color = Color.White.copy(alpha = 0.95f),
        modifier = modifier
    )
}

@Composable
private fun PauseMetadataView(
    title: String,
    logo: String?,
    episodeTitle: String?,
    season: Int?,
    episode: Int?,
    year: String?,
    type: String?,
    description: String?,
    cast: List<MetaCastMember>,
    onCastSelected: (MetaCastMember) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Bottom
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.pause_you_are_watching),
                style = MaterialTheme.typography.bodyLarge,
                color = NuvioTheme.colors.TextTertiary
            )

            Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))

            if (!logo.isNullOrBlank()) {
                var logoFailed by remember(logo) { mutableStateOf(false) }
                if (!logoFailed) {
                    val context = LocalContext.current
                    val logoRequest = remember(context, logo) {
                        ImageRequest.Builder(context)
                            .data(logo)
                            .memoryCacheKey(logo)
                            .crossfade(true)
                            .build()
                    }
                    AsyncImage(
                        model = logoRequest,
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.BottomStart,
                        modifier = Modifier.height(96.dp),
                        onError = { logoFailed = true }
                    )
                } else {
                    PauseFallbackTitle(title)
                }
            } else {
                PauseFallbackTitle(title)
            }

            if (!year.isNullOrBlank()) {
                val episodeLabel = if (type in listOf("series", "tv") && season != null && episode != null) {
                    " • " + stringResource(R.string.season_episode_format, season, episode)
                } else {
                    ""
                }

                Text(
                    text = "$year$episodeLabel",
                    style = MaterialTheme.typography.bodyLarge,
                    color = NuvioTheme.colors.TextSecondary,
                    modifier = Modifier.padding(top = NuvioTheme.spacing.sm)
                )
            }

            if (!episodeTitle.isNullOrBlank()) {
                val context = LocalContext.current
                val episodeName = episodeTitle.localizeEpisodeTitle(context)
                AutoScrollLine(
                    text = episodeName,
                    style = MaterialTheme.typography.titleLarge.copy(textDirection = episodeName.contentTextDirection()),
                    color = Color.White,
                    modifier = Modifier
                        .align(episodeName.contentTextDirection().toAbsoluteAlignment())
                        .padding(top = NuvioTheme.spacing.md)
                )
            }

            if (!description.isNullOrBlank()) {
                AutoScrollParagraph(
                    text = description,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        textDirection = description.contentTextDirection()
                    ),
                    color = NuvioTheme.colors.TextSecondary,
                    visibleLines = 3,
                    modifier = Modifier.padding(top = NuvioTheme.spacing.md)
                )
            }

            if (cast.isNotEmpty()) {
                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = stringResource(R.string.pause_cast_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = NuvioTheme.colors.TextTertiary
                )

                Spacer(modifier = Modifier.height(12.dp))

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    content = {
                        items(mergeCastCredits(cast).take(8)) { member ->
                            CastHeadshot(member = member, onClick = { onCastSelected(member) })
                        }
                    }
                )
            }
        }
    }
}

// beacon: title shown as text when there's no logo art. One slightly smaller
// line (instead of two big ones) so the cast row always fits; a title that's
// still too long scrolls like the episode title.
@Composable
private fun PauseFallbackTitle(title: String) {
    AutoScrollLine(
        text = title,
        style = MaterialTheme.typography.headlineMedium.copy(
            fontWeight = FontWeight.SemiBold,
            textDirection = title.contentTextDirection()
        ),
        color = Color.White
    )
}

// beacon: one line of text. If it doesn't fit, it waits, slides left until the
// end is visible, holds, then jumps back to the start and repeats.
@Composable
private fun AutoScrollLine(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.CenterStart
) {
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val distance = scroll.maxValue
    LaunchedEffect(text, distance) {
        scroll.scrollTo(0)
        if (distance <= 0 || distance == Int.MAX_VALUE) return@LaunchedEffect
        val durationMs = (distance / density.density * 25f).toInt().coerceIn(1_500, 15_000)
        while (true) {
            delay(2_500)
            scroll.animateScrollTo(distance, tween(durationMs, easing = LinearEasing))
            delay(2_000)
            scroll.scrollTo(0)
        }
    }
    // Text that fits sits at [alignment]; text that doesn't fills the width
    // and scrolls.
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = alignment
    ) {
        Text(
            text = text,
            style = style,
            color = color,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.horizontalScroll(scroll, enabled = false)
        )
    }
}

// beacon: shows [visibleLines] lines. Longer text slowly scrolls up to the end,
// holds, eases back to the top and repeats.
@Composable
private fun AutoScrollParagraph(
    text: String,
    style: TextStyle,
    color: Color,
    visibleLines: Int,
    modifier: Modifier = Modifier
) {
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val lineHeight = if (style.lineHeight.isSp) style.lineHeight else 24.sp
    val maxHeight = with(density) { lineHeight.toDp() } * visibleLines
    val distance = scroll.maxValue
    LaunchedEffect(text, distance) {
        scroll.scrollTo(0)
        if (distance <= 0 || distance == Int.MAX_VALUE) return@LaunchedEffect
        val durationMs = (distance / density.density * 80f).toInt().coerceIn(2_000, 30_000)
        while (true) {
            delay(5_000)
            scroll.animateScrollTo(distance, tween(durationMs, easing = LinearEasing))
            delay(4_000)
            scroll.animateScrollTo(0, tween(600))
        }
    }
    Text(
        text = text,
        style = style,
        color = color,
        modifier = modifier
            .heightIn(max = maxHeight)
            .verticalScroll(scroll, enabled = false)
    )
}

// beacon: one headshot per person. Someone credited more than once (say as
// writer, director and a character) is shown once, with every role joined
// by "/" under the photo. Crew roles come first, then character names.
private val crewRoleOrder = listOf("creator", "writer", "director")

private fun mergeCastCredits(cast: List<MetaCastMember>): List<MetaCastMember> {
    val groups = LinkedHashMap<String, MutableList<MetaCastMember>>()
    for (member in cast) {
        val key = member.tmdbId?.let { "id:$it" } ?: "name:${member.name.trim().lowercase()}"
        groups.getOrPut(key) { mutableListOf() }.add(member)
    }
    return groups.values.map { credits ->
        if (credits.size == 1) return@map credits.first()
        val roles = credits.mapNotNull { it.character?.trim()?.takeIf(String::isNotEmpty) }
            .distinctBy { it.lowercase() }
        val (crew, characters) = roles.partition { it.lowercase() in crewRoleOrder }
        val ordered = crew.sortedBy { crewRoleOrder.indexOf(it.lowercase()) } + characters
        credits.first().copy(
            character = ordered.joinToString("/").ifEmpty { null },
            photo = credits.firstNotNullOfOrNull { it.photo?.takeIf(String::isNotBlank) },
            tmdbId = credits.firstNotNullOfOrNull { it.tmdbId }
        )
    }
}

// beacon: round headshot with name and character under it (replaces the
// name-only chip). Actors with no photo get the bundled silhouette.
@Composable
private fun CastHeadshot(
    member: MetaCastMember,
    onClick: () -> Unit
) {
    val placeholder = painterResource(R.drawable.cast_placeholder)
    Column(
        modifier = Modifier.width(92.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Card(
            onClick = onClick,
            modifier = Modifier.size(68.dp),
            shape = CardDefaults.shape(shape = CircleShape),
            colors = CardDefaults.colors(
                containerColor = Color.White.copy(alpha = 0.1f),
                focusedContainerColor = Color.White.copy(alpha = 0.18f)
            ),
            border = CardDefaults.border(
                border = Border(
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    shape = CircleShape
                ),
                focusedBorder = Border(
                    border = BorderStroke(3.dp, Color.White),
                    shape = CircleShape
                )
            ),
            scale = CardDefaults.scale(focusedScale = 1.08f)
        ) {
            AsyncImage(
                model = if (member.photo.isNullOrBlank()) {
                    null
                } else {
                    ImageRequest.Builder(LocalContext.current)
                        .data(member.photo)
                        .crossfade(true)
                        .build()
                },
                contentDescription = member.name,
                placeholder = placeholder,
                error = placeholder,
                fallback = placeholder,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
            )
        }

        Text(
            text = member.name,
            // Tighter line height so a wrapped first/last name reads as one name.
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.Medium,
                lineHeight = 17.sp
            ),
            color = Color.White,
            textAlign = TextAlign.Center,
            // A name too long for one line wraps between first and last name.
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp)
        )

        if (!member.character.isNullOrBlank()) {
            // One line; roles that don't fit scroll like long episode titles.
            AutoScrollLine(
                text = member.character,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextTertiary,
                alignment = Alignment.Center
            )
        }
    }
}

@Composable
private fun CastDetailView(
    member: MetaCastMember,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onBack)
                .semantics { role = Role.Button }
                .padding(bottom = 28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = null,
                tint = NuvioTheme.colors.TextSecondary,
                modifier = Modifier.size(NuvioTheme.spacing.xl)
            )
            Spacer(modifier = Modifier.width(NuvioTheme.spacing.md))
            Text(
                text = stringResource(R.string.pause_back_to_details),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary
            )
        }

        Row(
            verticalAlignment = Alignment.Top
        ) {
            if (!member.photo.isNullOrBlank()) {
                val context = LocalContext.current
                val photoRequest = remember(context, member.photo) {
                    ImageRequest.Builder(context)
                        .data(member.photo)
                        .crossfade(true)
                        .build()
                }
                AsyncImage(
                    model = photoRequest,
                    contentDescription = member.name,
                    modifier = Modifier
                        .size(width = 160.dp, height = 240.dp)
                        .clip(RoundedCornerShape(NuvioTheme.radii.xl)),
                    contentScale = ContentScale.Crop
                )

                Spacer(modifier = Modifier.width(28.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = member.name,
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                if (!member.character.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.pause_as_character, member.character ?: ""),
                        style = MaterialTheme.typography.bodyLarge,
                        color = NuvioTheme.colors.TextSecondary,
                        modifier = Modifier.padding(top = NuvioTheme.spacing.sm),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Directors, writers and actors arrive as one list, so a person credited more than once (for example
 * a director who also acts) would get one chip per credit. Keep one entry per person, in first-seen
 * order, with their roles joined.
 */
internal fun mergePauseCast(cast: List<MetaCastMember>): List<MetaCastMember> {
    val merged = LinkedHashMap<String, MetaCastMember>()
    for (member in cast) {
        val key = member.tmdbId?.let { "tmdb:$it" } ?: "name:${member.name.trim().lowercase()}"
        val existing = merged[key]
        if (existing == null) {
            merged[key] = member
            continue
        }
        val roles = listOfNotNull(existing.character, member.character)
            .flatMap { it.split(" / ") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        merged[key] = existing.copy(
            character = roles.joinToString(" / ").ifEmpty { null },
            photo = existing.photo ?: member.photo
        )
    }
    return merged.values.toList()
}
