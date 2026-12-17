package org.lumiax.runtimes.silverlight.xaml

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Geometry for Microsoft.Expression.Shapes (Blend) shapes that have no Compose equivalent. Pure functions so they can
 * be unit-tested on the JVM; the Android host only converts the returned points to a path.
 */
object ShapeGeometry {
    data class Pt(val x: Float, val y: Float)

    /**
     * `RegularPolygon` / star. [pointCount] defaults to 5 and is clamped to 3..64. [innerRadius] is the inner/outer
     * radius ratio: 1 (default) is a regular polygon, below 1 it alternates inner and outer vertices (a star).
     * The shape is stretched to fill [width] x [height] and has its first vertex at the top.
     */
    fun regularPolygon(width: Float, height: Float, pointCount: Int = 5, innerRadius: Float = 1f): List<Pt> {
        val n = pointCount.coerceIn(3, 64)
        val ratio = innerRadius.coerceIn(0f, 1f)
        val vertices = if (ratio < 0.999f) n * 2 else n
        val raw = List(vertices) { i ->
            val r = if (vertices == n || i % 2 == 0) 1f else ratio
            val a = -PI / 2 + 2 * PI * i / vertices
            Pt((r * cos(a)).toFloat(), (r * sin(a)).toFloat())
        }
        // Stretch the unit-circle polygon to its own bounding box, then to the target size.
        val minX = raw.minOf { it.x }; val maxX = raw.maxOf { it.x }
        val minY = raw.minOf { it.y }; val maxY = raw.maxOf { it.y }
        val sx = if (maxX > minX) width / (maxX - minX) else 1f
        val sy = if (maxY > minY) height / (maxY - minY) else 1f
        return raw.map { Pt((it.x - minX) * sx, (it.y - minY) * sy) }
    }

    /**
     * `BlockArrow` outline (7 vertices), pointing in [orientation] (`Left`, `Right`, `Up`, `Down`; Blend's default is
     * `Left`). [arrowheadAngle] (degrees, default 90) sets how long the head is relative to its width.
     */
    fun blockArrow(width: Float, height: Float, orientation: String = "Left", arrowheadAngle: Float = 90f): List<Pt> {
        val horizontal = !(orientation.equals("Up", true) || orientation.equals("Down", true))
        val length = if (horizontal) width else height   // along the arrow
        val cross = if (horizontal) height else width    // across the arrow
        val half = cross / 2f
        val angle = arrowheadAngle.coerceIn(10f, 170f)
        val head = min(length, (half / tan(Math.toRadians(angle / 2.0)).toFloat()).coerceAtLeast(0f))
        val shaft = cross * 0.5f
        val s0 = (cross - shaft) / 2f
        val s1 = s0 + shaft
        // Built pointing "Right" in (along, across) space, then mapped to the real orientation.
        val along = listOf(0f, length - head, length - head, length, length - head, length - head, 0f)
        val across = listOf(s0, s0, 0f, half, cross, s1, s1)
        val pts = along.indices.map { Pair(along[it], across[it]) }
        return pts.map { (a, c) ->
            when {
                orientation.equals("Right", true) -> Pt(a, c)
                orientation.equals("Left", true) -> Pt(length - a, c)
                orientation.equals("Down", true) -> Pt(c, a)
                orientation.equals("Up", true) -> Pt(c, length - a)
                else -> Pt(length - a, c)
            }
        }.let { list -> if (max(width, height) <= 0f) emptyList() else list }
    }
}
