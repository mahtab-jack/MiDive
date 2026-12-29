package com.midive.agent.accessibility

/**
 * Converts model tap coordinates into real screen pixels accurately across
 * coordinate spaces (`screen`, `image`, or normalized `0..1000`).
 */
object CoordinateMapper {

    fun toScreenPx(
        x: Int,
        y: Int,
        coordSpace: String,
        screenWidth: Int,
        screenHeight: Int,
        imageWidth: Int = 0,
        imageHeight: Int = 0
    ): Pair<Int, Int> {
        val safeScreenW = screenWidth.coerceAtLeast(1)
        val safeScreenH = screenHeight.coerceAtLeast(1)
        val space = coordSpace.trim().lowercase()

        val (mappedX, mappedY) = when (space) {
            "norm", "normalized", "0-1000", "percent1000" -> {
                val fx = x.coerceIn(0, 1000) / 1000f
                val fy = y.coerceIn(0, 1000) / 1000f
                (fx * safeScreenW).toInt() to (fy * safeScreenH).toInt()
            }
            "image", "screenshot", "scaled" -> {
                if (imageWidth > 0 && imageHeight > 0) {
                    val sx = safeScreenW.toFloat() / imageWidth.toFloat()
                    val sy = safeScreenH.toFloat() / imageHeight.toFloat()
                    (x * sx).toInt() to (y * sy).toInt()
                } else {
                    x to y
                }
            }
            else -> x to y
        }

        return mappedX.coerceIn(1, (safeScreenW - 1).coerceAtLeast(1)) to
            mappedY.coerceIn(1, (safeScreenH - 1).coerceAtLeast(1))
    }
}
