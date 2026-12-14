package com.pebblerecorder.app.ui

import androidx.core.graphics.ColorUtils

/** A tag chip's background and text colour. */
class TagColors(val background: Int, val text: Int)

/**
 * A muted colour for [tag], the same every time: the tag's text picks the hue, and saturation and
 * lightness stay low (and dark on a dark theme) so a row of tags reads as labels, not as alerts.
 * Two tags can land on similar hues, but the same tag never changes colour as others come and go.
 */
fun tagColors(tag: String, night: Boolean): TagColors {
    val hue = Math.floorMod(tag.fold(7) { h, c -> h * 31 + c.code }, 360).toFloat()
    val background = ColorUtils.HSLToColor(floatArrayOf(hue, 0.30f, if (night) 0.28f else 0.84f))
    val text = ColorUtils.HSLToColor(floatArrayOf(hue, 0.30f, if (night) 0.88f else 0.20f))
    return TagColors(background, text)
}
