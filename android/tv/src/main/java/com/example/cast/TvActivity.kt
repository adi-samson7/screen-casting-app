package com.example.cast

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Base for the TV app's screens: makes every screen resolution look the same.
 *
 * The layouts are designed for a 960 x 540 dp screen (what a 1080p Fire TV reports). TVs and boxes differ a lot:
 * a 1080p box at mdpi reports 1920 x 1080 dp (everything tiny), some 4K TVs report other densities, and 16:10, 4:3 or
 * ultrawide screens have different shapes. Here the density is chosen so that a 960 x 540 dp canvas always fits the
 * screen exactly in one direction, with any extra room in the other; dp and sp sizes then scale with the screen, so
 * text, cards and spacing keep their proportions at 720p, 1080p, 4K or anything else. (The user's font-size setting
 * is still applied on top.) On a 1080p Fire TV this changes nothing: its density is already the right one.
 */
open class TvActivity : Activity() {
    companion object {
        private const val DESIGN_LONG = 960f      // design canvas, landscape
        private const val DESIGN_SHORT = 540f
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val dm = base.resources.displayMetrics
        val w = dm.widthPixels; val h = dm.heightPixels
        if (w <= 0 || h <= 0) return
        // landscape TVs use 960 x 540; a portrait screen (e.g. a phone) uses 540 x 960
        val (dw, dh) = if (w >= h) DESIGN_LONG to DESIGN_SHORT else DESIGN_SHORT to DESIGN_LONG
        val pxPerDp = min(w / dw, h / dh)
        val dpi = (pxPerDp * 160).roundToInt().coerceAtLeast(80)
        if (dpi == base.resources.configuration.densityDpi) return
        applyOverrideConfiguration(Configuration(base.resources.configuration).apply { densityDpi = dpi })
    }
}
