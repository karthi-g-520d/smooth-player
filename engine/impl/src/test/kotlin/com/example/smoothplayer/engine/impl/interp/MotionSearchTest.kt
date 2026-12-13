package com.example.smoothplayer.engine.impl.interp

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The plan's Step 6 bar: median vector error under 0.5 px on a synthetic pan. Worst case is held to the same bar here. */
private const val PLAN_BAR_PX = 0.5
private const val MEDIAN_BAR_PX = 0.05
private const val PLANE_WIDTH = 128
private const val PLANE_HEIGHT = 96
private const val PAN_DX = 3
private const val PAN_DY = -2
private const val BLOCK = 8

private const val CELL = 4
/** Blocks to leave out along each edge when the search reaches past two blocks. */
private const val WIDE_MARGIN = 3
/** Moves the object's texture away from the background's, so the two never match. */
private const val OBJECT_TEXTURE_OFFSET = 1000

private fun lattice(x: Int, y: Int): Int {
    val h = (x * 73_856_093L) xor (y * 19_349_663L) xor ((x * y) * 83_492_791L)
    return ((h * 2_654_435_761L) ushr 24 and 0xFF).toInt()
}

/**
 * A deterministic, non-repeating texture: random values on a 4 px lattice, interpolated bilinearly. Like real video it
 * has no detail finer than a few pixels, so it survives the 1/8 level, and each block still has one clear best match.
 */
private fun texture(x: Int, y: Int): Int {
    val cx = Math.floorDiv(x, CELL)
    val cy = Math.floorDiv(y, CELL)
    val fx = Math.floorMod(x, CELL)
    val fy = Math.floorMod(y, CELL)
    val top = lattice(cx, cy) * (CELL - fx) + lattice(cx + 1, cy) * fx
    val bottom = lattice(cx, cy + 1) * (CELL - fx) + lattice(cx + 1, cy + 1) * fx
    return (top * (CELL - fy) + bottom * fy) / (CELL * CELL)
}

/** Source pixels per motion-luma pixel for 1080p (see motionLumaDivisor), and the plan's synthetic pan speed. */
private const val LUMA_DIVISOR_1080P = 6
private const val PAN_SOURCE_PX = 4
/** The plan's bar is 0.5 px at 1/4 resolution, which is 2 source pixels. */
private const val PLAN_BAR_SOURCE_PX = PLAN_BAR_PX * 4
private const val SOURCE_CELL = CELL * LUMA_DIVISOR_1080P
/** The 1080p pan's median error with the V fit is about 0.24 source px; this catches a return of the 0.5 px bias. */
private const val V_FIT_MEDIAN_SOURCE_PX = 0.35
private const val V_SLOPE = 1000f
private const val V_FLOOR = 200f
private const val V_FIT_TOLERANCE = 0.002f

/** [texture] at source scale: the same lattice, [LUMA_DIVISOR_1080P] times larger. */
private fun sourceTexture(x: Int, y: Int): Int {
    val cx = Math.floorDiv(x, SOURCE_CELL)
    val cy = Math.floorDiv(y, SOURCE_CELL)
    val fx = Math.floorMod(x, SOURCE_CELL).toLong()
    val fy = Math.floorMod(y, SOURCE_CELL).toLong()
    val top = lattice(cx, cy) * (SOURCE_CELL - fx) + lattice(cx + 1, cy) * fx
    val bottom = lattice(cx, cy + 1) * (SOURCE_CELL - fx) + lattice(cx + 1, cy + 1) * fx
    return ((top * (SOURCE_CELL - fy) + bottom * fy) / (SOURCE_CELL * SOURCE_CELL)).toInt()
}

/** Motion luma the way the renderer makes it: each pixel the rounded mean of a divisor-sized block of the source. */
private fun lumaOfSource(shiftX: Int): LumaPlane = plane { x, y ->
    var sum = 0
    for (sy in 0 until LUMA_DIVISOR_1080P) {
        for (sx in 0 until LUMA_DIVISOR_1080P) {
            sum += sourceTexture(x * LUMA_DIVISOR_1080P + sx - shiftX, y * LUMA_DIVISOR_1080P + sy)
        }
    }
    val count = LUMA_DIVISOR_1080P * LUMA_DIVISOR_1080P
    (sum + count / 2) / count
}

private fun plane(sample: (Int, Int) -> Int): LumaPlane =
    LumaPlane(PLANE_WIDTH, PLANE_HEIGHT, IntArray(PLANE_WIDTH * PLANE_HEIGHT) { i -> sample(i % PLANE_WIDTH, i / PLANE_WIDTH) })

/** Blocks whose search window stays inside the plane, so the true vector is the only exact match. */
private fun isInterior(bx: Int, by: Int, columns: Int, rows: Int): Boolean {
    val margin = 2
    return bx in margin until columns - margin && by in margin until rows - margin
}

class MotionSearchTest {
    @Test
    fun `a rigid pan gives the true vector in every interior block`() {
        val prev = plane { x, y -> texture(x, y) }
        // The content moved by (PAN_DX, PAN_DY), so next(p) = prev(p - v).
        val next = plane { x, y -> texture(x - PAN_DX, y - PAN_DY) }

        val field = estimateMotion(prev, next, MotionSearchConfig(blockSize = BLOCK))

        for (by in 0 until field.rows) {
            for (bx in 0 until field.columns) {
                if (!isInterior(bx, by, field.columns, field.rows)) continue
                val index = by * field.columns + bx
                assertEquals("dx at block ($bx, $by)", PAN_DX, field.dx[index])
                assertEquals("dy at block ($bx, $by)", PAN_DY, field.dy[index])
            }
        }
    }

    @Test
    fun `a pan beyond the old search range is found through the coarse level`() {
        // 9 px is past what a 1/4-resolution search of ±8 reaches; the 1/8 level sees it as 4.5 px.
        val panDx = 9
        val panDy = -6
        val prev = plane { x, y -> texture(x, y) }
        val next = plane { x, y -> texture(x - panDx, y - panDy) }

        val field = estimateMotion(prev, next, MotionSearchConfig(blockSize = BLOCK))

        for (by in 0 until field.rows) {
            for (bx in 0 until field.columns) {
                if (!isInterior(bx, by, field.columns, field.rows)) continue
                val index = by * field.columns + bx
                assertEquals("dx at block ($bx, $by)", panDx, field.dx[index])
                assertEquals("dy at block ($bx, $by)", panDy, field.dy[index])
            }
        }
    }

    @Test
    fun `a pan of 16 px, past the reach of 10 px before the coarse range was widened, is found`() {
        val panDx = 16
        val panDy = -5
        val prev = plane { x, y -> texture(x, y) }
        val next = plane { x, y -> texture(x - panDx, y - panDy) }

        val field = estimateMotion(prev, next, MotionSearchConfig(blockSize = BLOCK))

        // The window reaches 18 px, so blocks within three blocks of an edge can see past the plane.
        for (by in WIDE_MARGIN until field.rows - WIDE_MARGIN) {
            for (bx in WIDE_MARGIN until field.columns - WIDE_MARGIN) {
                val index = by * field.columns + bx
                assertEquals("dx at block ($bx, $by)", panDx, field.dx[index])
                assertEquals("dy at block ($bx, $by)", panDy, field.dy[index])
            }
        }
    }

    @Test
    fun `a fast object a few blocks wide keeps its own vector over a still background`() {
        // A 24 px square, three blocks on a side, moves 12 px right over a still texture. Its edge blocks' coarse
        // neighbourhoods are mostly background, so their median predictor is still; the search around each block's own
        // coarse vector finds the object's motion anyway.
        val objectDx = 12
        val left = 44
        val top = 40
        val side = 24
        fun frame(shift: Int) = plane { x, y ->
            val inside = x - shift in left until left + side && y in top until top + side
            if (inside) texture(x - shift + OBJECT_TEXTURE_OFFSET, y + OBJECT_TEXTURE_OFFSET) else texture(x, y)
        }

        val field = estimateMotion(frame(0), frame(objectDx), MotionSearchConfig(blockSize = BLOCK))

        // In the next frame the square covers blocks 7..9 across and 5..7 down. The final 3x3 median gives its corner
        // blocks to the background (four of nine neighbours), so the centre and the middle of each side are checked.
        val plus = listOf(8 to 6, 7 to 6, 9 to 6, 8 to 5, 8 to 7)
        for ((bx, by) in plus) {
            val index = by * field.columns + bx
            assertEquals("dx at block ($bx, $by)", objectDx, field.dx[index])
            assertEquals("dy at block ($bx, $by)", 0, field.dy[index])
        }
        val farIndex = 1 * field.columns + 1
        assertEquals("background dx", 0, field.dx[farIndex])
        assertEquals("background dy", 0, field.dy[farIndex])
    }

    @Test
    fun `identical frames give zero motion everywhere`() {
        val frame = plane { x, y -> texture(x, y) }

        val field = estimateMotion(frame, frame, MotionSearchConfig(blockSize = BLOCK))

        assertEquals(true, field.dx.all { it == 0 })
        assertEquals(true, field.dy.all { it == 0 })
    }

    @Test
    fun `flat content keeps zero vectors, because the smoothness penalty breaks every tie`() {
        val prev = plane { _, _ -> 128 }
        val next = plane { _, _ -> 128 }

        val field = estimateMotion(prev, next, MotionSearchConfig(blockSize = BLOCK))

        assertEquals(true, field.dx.all { it == 0 })
        assertEquals(true, field.dy.all { it == 0 })
    }

    @Test
    fun `an exact whole-pixel pan has no subpixel offset and zero residual`() {
        val prev = plane { x, y -> texture(x, y) }
        val next = plane { x, y -> texture(x - PAN_DX, y - PAN_DY) }

        val field = estimateMotion(prev, next, MotionSearchConfig(blockSize = BLOCK))

        for (by in 0 until field.rows) {
            for (bx in 0 until field.columns) {
                if (!isInterior(bx, by, field.columns, field.rows)) continue
                val index = by * field.columns + bx
                assertEquals("subX at ($bx, $by)", 0.0, field.subX[index].toDouble(), 0.0)
                assertEquals("subY at ($bx, $by)", 0.0, field.subY[index].toDouble(), 0.0)
                assertEquals("residual at ($bx, $by)", 0.0, field.residual[index].toDouble(), 0.0)
            }
        }
    }

    @Test
    fun `a half-pixel pan gives a total vector near one half, within the plan bar of half a pixel`() {
        val prev = plane { x, y -> texture(x, y) }
        // next(p) = prev(p - 0.5): the average of the two texels either side of p.
        val next = plane { x, y -> (texture(x - 1, y) + texture(x, y) + 1) / 2 }

        val field = estimateMotion(prev, next, MotionSearchConfig(blockSize = BLOCK))

        // Integer search ties at 0 and 1, so the split between dx and subX varies; the total must not.
        // Measured with this code: median error 0.003 px, worst 0.008 px.
        val errors = mutableListOf<Double>()
        for (by in 0 until field.rows) {
            for (bx in 0 until field.columns) {
                if (!isInterior(bx, by, field.columns, field.rows)) continue
                val index = by * field.columns + bx
                val total = (field.dx[index] + field.subX[index]).toDouble()
                errors.add(abs(total - 0.5))
            }
        }
        val sorted = errors.sorted()
        assertTrue("median error ${sorted[sorted.size / 2]} px", sorted[sorted.size / 2] < MEDIAN_BAR_PX)
        assertTrue("worst error ${sorted.last()} px", sorted.last() < PLAN_BAR_PX)
    }

    @Test
    fun `the plan's synthetic pan, 4 source px per frame at 1080p, stays within half a pixel at quarter resolution`() {
        // At 1080p the motion luma is 1/6, so the true vector is 4 / 6 of a luma pixel: a subpixel-only motion.
        val prev = lumaOfSource(shiftX = 0)
        val next = lumaOfSource(shiftX = PAN_SOURCE_PX)

        val field = estimateMotion(prev, next)

        val errors = mutableListOf<Double>()
        for (by in 0 until field.rows) {
            for (bx in 0 until field.columns) {
                if (!isInterior(bx, by, field.columns, field.rows)) continue
                val index = by * field.columns + bx
                val sourceX = (field.dx[index] + field.subX[index]).toDouble() * LUMA_DIVISOR_1080P
                val sourceY = (field.dy[index] + field.subY[index]).toDouble() * LUMA_DIVISOR_1080P
                errors.add(Math.hypot(sourceX - PAN_SOURCE_PX, sourceY))
            }
        }
        val sorted = errors.sorted()
        // Measured with this code: median 0.24, p90 0.64, worst 0.74 source px. The bar is 2. The parabola fit this
        // replaced gave a median of 0.50, because it pulled every vector towards the nearest whole luma pixel.
        assertTrue("median error ${sorted[sorted.size / 2]} source px", sorted[sorted.size / 2] < PLAN_BAR_SOURCE_PX)
        assertTrue("median error ${sorted[sorted.size / 2]} source px", sorted[sorted.size / 2] < V_FIT_MEDIAN_SOURCE_PX)
    }

    @Test
    fun `the V fit returns the exact offset of a V-shaped SAD`() {
        // SAD(k) = SLOPE * |k - offset| + FLOOR around the best whole vector k = 0.
        for (offset in listOf(-0.45f, -0.3f, -0.1f, 0f, 0.2f, 0.33f, 0.49f)) {
            fun sad(k: Int) = Math.round(V_SLOPE * abs(k - offset) + V_FLOOR)
            assertEquals("offset $offset", offset, subpixelOffset(sad(-1), sad(0), sad(1)), V_FIT_TOLERANCE)
        }
    }

    @Test
    fun `the V fit leaves a sample set that is not a minimum unmoved`() {
        assertEquals(0f, subpixelOffset(10, 20, 30), 0f)
        assertEquals(0f, subpixelOffset(50, 50, 50), 0f)
        assertEquals(0f, subpixelOffset(30, 0, 50), 0f)
    }

    @Test
    fun `a single wrong block is replaced by the median of its neighbours`() {
        // Interior vectors all agree, so the 3x3 median must restore a lone outlier in the middle.
        val columns = 5
        val rows = 5
        val field = MotionField(columns, rows)
        field.dx.fill(PAN_DX)
        field.dy.fill(PAN_DY)
        val centre = 2 * columns + 2
        field.dx[centre] = -7
        field.dy[centre] = 6

        val filtered = medianFiltered(field)

        assertEquals(PAN_DX, filtered.dx[centre])
        assertEquals(PAN_DY, filtered.dy[centre])
    }
}
