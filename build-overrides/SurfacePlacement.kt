package com.orthostudio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Surface-attached 2D design geometry for OrthoStudio.
 *
 * Mesh coordinates are model units. mmPerModelUnit converts millimetres
 * to the coordinate system used by the imported mesh.
 */
enum class SurfaceShapeKind { CIRCLE, RECTANGLE, SQUARE, DIAMOND }

data class Vec3(
    val x: Float,
    val y: Float,
    val z: Float
) {
    operator fun plus(b: Vec3) = Vec3(x + b.x, y + b.y, z + b.z)
    operator fun minus(b: Vec3) = Vec3(x - b.x, y - b.y, z - b.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    operator fun div(s: Float) = Vec3(x / s, y / s, z / s)
    fun dot(b: Vec3) = x * b.x + y * b.y + z * b.z
    fun cross(b: Vec3) = Vec3(
        y * b.z - z * b.y,
        z * b.x - x * b.z,
        x * b.y - y * b.x
    )
    fun lengthSquared() = dot(this)
    fun normalized(): Vec3 {
        val length = sqrt(lengthSquared())
        return if (length > 1e-12f) this / length else Vec3(0f, 0f, 1f)
    }
}

data class SurfaceAnchor(
    val point: Vec3,
    val normal: Vec3,
    val triangleIndex: Int,
    /** Barycentric coordinates relative to triangle vertices A, B and C. */
    val barycentric: Vec3
)

data class SurfaceShapeSpec(
    val kind: SurfaceShapeKind,
    val widthMm: Float = 40f,
    val heightMm: Float = 25f,
    val diameterMm: Float = 30f,
    val rotationDegrees: Float = 0f,
    val offsetMm: Float = 0f,
    /** Preferred in-plane direction; projected onto the local tangent plane. */
    val tangentHint: Vec3 = Vec3(1f, 0f, 0f),
    val circleSegments: Int = 64
)

data class SurfaceShapeResult(
    val anchor: SurfaceAnchor,
    /** Closed contour, with the first point repeated at the end. */
    val contour: List<Vec3>,
    val warnings: List<String>
)

object SurfacePlacement {
    private const val EPS = 1e-10f

    /**
     * Finds the closest point on any triangle in a non-indexed triangle mesh.
     * vertices must contain xyz triples, nine floats per triangle.
     */
    fun closestPoint(mesh: FloatArray, query: Vec3): SurfaceAnchor? {
        if (mesh.size < 9 || mesh.size % 9 != 0) return null
        var bestDistance = Float.POSITIVE_INFINITY
        var best: SurfaceAnchor? = null

        var triangle = 0
        var i = 0
        while (i + 8 < mesh.size) {
            val a = Vec3(mesh[i], mesh[i + 1], mesh[i + 2])
            val b = Vec3(mesh[i + 3], mesh[i + 4], mesh[i + 5])
            val c = Vec3(mesh[i + 6], mesh[i + 7], mesh[i + 8])
            if (isFinite(a) && isFinite(b) && isFinite(c)) {
                val hit = closestPointOnTriangle(query, a, b, c)
                val distance = (query - hit.first).lengthSquared()
                if (distance < bestDistance) {
                    val rawNormal = (b - a).cross(c - a)
                    if (rawNormal.lengthSquared() > EPS) {
                        val normal = rawNormal.normalized()
                        bestDistance = distance
                        best = SurfaceAnchor(hit.first, normal, triangle, hit.second)
                    }
                }
            }
            triangle++
            i += 9
        }
        return best
    }

    /**
     * Creates a contour in a local tangent frame, then projects each contour
     * point onto the nearest mesh surface. Offset is applied along each
     * projected triangle's normal, so positive offset moves outward.
     */
    fun createOnSurface(
        mesh: FloatArray,
        seed: Vec3,
        spec: SurfaceShapeSpec,
        mmPerModelUnit: Float
    ): SurfaceShapeResult? {
        if (!mmPerModelUnit.isFinite() || mmPerModelUnit <= 0f) return null
        if (!spec.widthMm.isFinite() || !spec.heightMm.isFinite() ||
            !spec.diameterMm.isFinite() || !spec.offsetMm.isFinite()) return null
        if (spec.widthMm <= 0f || spec.heightMm <= 0f || spec.diameterMm <= 0f) return null

        val anchor = closestPoint(mesh, seed) ?: return null
        val normal = anchor.normal.normalized()
        var tangent = spec.tangentHint - normal * spec.tangentHint.dot(normal)
        if (tangent.lengthSquared() < EPS) {
            val fallback = if (kotlin.math.abs(normal.x) < 0.8f)
                Vec3(1f, 0f, 0f) else Vec3(0f, 1f, 0f)
            tangent = fallback - normal * fallback.dot(normal)
        }
        val u = tangent.normalized()
        val v = normal.cross(u).normalized()

        val localPoints = makeLocalContour(spec)
        if (localPoints.size < 3) return null

        val angle = spec.rotationDegrees * (PI.toFloat() / 180f)
        val c = cos(angle)
        val s = sin(angle)
        val offset = spec.offsetMm / mmPerModelUnit
        val warnings = mutableListOf<String>()
        val contour = ArrayList<Vec3>(localPoints.size + 1)

        for (p in localPoints) {
            val rx = p.x * c - p.y * s
            val ry = p.x * s + p.y * c
            val target = anchor.point +
                u * (rx / mmPerModelUnit) +
                v * (ry / mmPerModelUnit)

            val projected = closestPoint(mesh, target)
            if (projected == null) return null
            contour += projected.point + projected.normal.normalized() * offset
        }
        contour += contour.first()

        if (contour.any { !isFinite(it) }) return null
        if (offset < 0f) warnings += "شکل به داخل سطح منتقل شده است؛ احتمال برخورد با بخش پشتی مش وجود دارد."
        if (anchor.triangleIndex < 0) warnings += "شناسه مثلث لنگر معتبر نیست."
        return SurfaceShapeResult(anchor, contour, warnings)
    }

    private fun makeLocalContour(spec: SurfaceShapeSpec): List<Vec3> {
        val width = if (spec.kind == SurfaceShapeKind.SQUARE) spec.widthMm else spec.widthMm
        val height = if (spec.kind == SurfaceShapeKind.SQUARE) spec.widthMm else spec.heightMm
        return when (spec.kind) {
            SurfaceShapeKind.CIRCLE -> {
                val segments = spec.circleSegments.coerceIn(12, 256)
                val radius = spec.diameterMm / 2f
                (0 until segments).map { index ->
                    val a = 2f * PI.toFloat() * index / segments
                    Vec3(radius * cos(a), radius * sin(a), 0f)
                }
            }
            SurfaceShapeKind.SQUARE, SurfaceShapeKind.RECTANGLE -> listOf(
                Vec3(-width / 2f, -height / 2f, 0f),
                Vec3(width / 2f, -height / 2f, 0f),
                Vec3(width / 2f, height / 2f, 0f),
                Vec3(-width / 2f, height / 2f, 0f)
            )
            SurfaceShapeKind.DIAMOND -> listOf(
                Vec3(0f, -height / 2f, 0f),
                Vec3(width / 2f, 0f, 0f),
                Vec3(0f, height / 2f, 0f),
                Vec3(-width / 2f, 0f, 0f)
            )
        }
    }

    private fun closestPointOnTriangle(
        p: Vec3, a: Vec3, b: Vec3, c: Vec3
    ): Pair<Vec3, Vec3> {
        val ab = b - a
        val ac = c - a
        val ap = p - a
        val d1 = ab.dot(ap)
        val d2 = ac.dot(ap)
        if (d1 <= 0f && d2 <= 0f) return a to Vec3(1f, 0f, 0f)

        val bp = p - b
        val d3 = ab.dot(bp)
        val d4 = ac.dot(bp)
        if (d3 >= 0f && d4 <= d3) return b to Vec3(0f, 1f, 0f)

        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
            val t = d1 / (d1 - d3)
            return (a + ab * t) to Vec3(1f - t, t, 0f)
        }

        val cp = p - c
        val d5 = ab.dot(cp)
        val d6 = ac.dot(cp)
        if (d6 >= 0f && d5 <= d6) return c to Vec3(0f, 0f, 1f)

        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
            val t = d2 / (d2 - d6)
            return (a + ac * t) to Vec3(1f - t, 0f, t)
        }

        val va = d3 * d6 - d5 * d4
        if (va <= 0f && (d4 - d3) >= 0f && (d5 - d6) >= 0f) {
            val t = (d4 - d3) / ((d4 - d3) + (d5 - d6))
            return (b + (c - b) * t) to Vec3(0f, 1f - t, t)
        }

        val denominator = 1f / (va + vb + vc)
        val y = vb * denominator
        val z = vc * denominator
        val x = 1f - y - z
        return (a * x + b * y + c * z) to Vec3(x, y, z)
    }

    private fun isFinite(v: Vec3) =
        v.x.isFinite() && v.y.isFinite() && v.z.isFinite()
}
