package org.smartiscan.filemanager

import kotlin.math.abs

// PdfViewerActivity's ViewPager commits a slow drag after 60% of the page.
// A short fling must exceed both R2 thresholds, and a reversal cancels it.
internal fun pageDelta(dx: Float, dy: Float, vx: Float, width: Int, scale: Float): Int {
    if (width <= 0 || abs(dx) <= abs(dy)) return 0
    val fling = abs(dx) > (62.5f * scale).toInt() && abs(vx) > 1000f * scale
    if (fling && dx * vx < 0f) return 0
    if (!fling && abs(dx) < width * 0.6f) return 0
    return if (dx < 0f) 1 else -1
}
