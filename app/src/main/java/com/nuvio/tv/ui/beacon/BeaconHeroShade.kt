package com.nuvio.tv.ui.beacon

import kotlin.math.pow

/**
 * Nuvio Beacon: darker shading around hero backdrop art (Home hero, classic hero carousel, details page).
 *
 * Each gradient stop keeps its position, but its opacity is pushed towards solid: alpha -> 1 - (1 - alpha)^k.
 * Fully clear (0) and fully solid (1) stops stay as they are, so the art is still clear where Nuvio leaves it clear,
 * and the fade into the page background is the same shape, just deeper.
 */
private const val BEACON_HERO_SHADE_STRENGTH = 1.7f

fun beaconHeroShade(alpha: Float): Float {
    val a = alpha.coerceIn(0f, 1f)
    return 1f - (1f - a).pow(BEACON_HERO_SHADE_STRENGTH)
}
