package com.example.smoothplayer.engine.impl.interp

import android.content.res.AssetManager
import android.opengl.GLES30
import android.opengl.GLES31
import com.example.smoothplayer.engine.impl.threading.GlThread
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val COARSE_SHADER_ASSET = "shaders/motion_coarse.comp"
private const val SEARCH_SHADER_ASSET = "shaders/motion_search.comp"
private const val MEDIAN_SHADER_ASSET = "shaders/motion_median.comp"
private const val STATS_SHADER_ASSET = "shaders/motion_stats.comp"
private const val SELECT_SHADER_ASSET = "shaders/vector_select.comp"
private const val SEARCH_WORKGROUP_SIZE = 64
private const val MEDIAN_WORKGROUP_SIDE = 8
private const val SELECT_WORKGROUP_SIDE = 8
// The GLES 3.1 minimum for invocations per work group is 128, so one group of 128 runs everywhere.
private const val STATS_WORKGROUP_SIZE = 128
private const val MIN_GLES_MAJOR = 3
private const val MIN_GLES_MINOR = 1
private const val MAX_LUMA = 255
private const val UINT_BITS = 32
// std430 layout of one block: ivec2 vector, vec2 subpixel, float residual, float deviation.
private const val BYTES_PER_BLOCK = 24
// std430 layout of one coarse vector: ivec2.
private const val BYTES_PER_COARSE_BLOCK = 8
private const val BINDING_PREV_LUMA = 0
private const val BINDING_NEXT_LUMA = 1
private const val BINDING_SELECT_FIELD = 2
private const val BINDING_RAW_FIELD = 0
private const val BINDING_FILTERED_FIELD = 1
private const val BINDING_COARSE_FIELD = 2
private const val BINDING_STATS = 3
private const val BINDING_MOTION_IMAGE = 0
private const val BINDING_VERDICT_IMAGE = 1
private const val LOC_PLANE_SIZE = 0
private const val LOC_GRID = 1
private const val LOC_PHASE = 2

/**
 * The GPU form of [estimateMotion], as three GLES 3.1 compute passes, each one dispatch over every block: the coarse
 * search at 1/8, the refinement at 1/4 (with its subpixel fit and residual), and the 3x3 median. [estimateMotion]
 * defines the result. Integer vectors match it exactly; subpixel offsets and residuals match to float rounding.
 * An optional fourth pass, one work group, writes the pair's stats ([pairStats] defines them) for the warp's decisions.
 *
 * The median pass writes the field texture the caller passes, or [motionTexture]. Before each warped draw,
 * [selectVectors] turns a pair's block field into one vector per luma pixel for the draw's phase, in [vectorTexture],
 * which the warp samples.
 *
 * Only the GL thread may use this class, with a GLES 3.1 context current. [close] frees its buffers and programs.
 */
@GlThread
internal class GpuMotionSearch private constructor(
    private val coarseProgram: Int,
    private val searchProgram: Int,
    private val medianProgram: Int,
    private val statsProgram: Int,
    private val selectProgram: Int,
) : AutoCloseable {
    private val buffers = IntArray(BUFFER_COUNT)
    private var planeWidth = 0
    private var planeHeight = 0

    var columns: Int = 0
        private set
    var rows: Int = 0
        private set

    /** Motion-luma pixels per block side. */
    val blockSize: Int get() = BLOCK_SIZE

    /** The largest vector the search can return, per axis, in motion-luma pixels. */
    val maxVector: Int get() = CONFIG.maxVector

    /**
     * RGBA16F, one texel per block: the total vector in luma pixels in x and y, the residual in z, the deviation in w.
     * 0 before [run].
     */
    var motionTexture: Int = 0
        private set

    /**
     * RGBA16F, one texel per fine luma pixel: the vector [selectVectors] chose in luma pixels in x and y, its block's
     * residual in z, its patch difference in w. 0 before the first [run] or [selectVectors].
     */
    var vectorTexture: Int = 0
        private set

    /**
     * Estimates the motion from the previous frame to the next. [prevLuma] and [nextLuma] are R8 textures of [width] by
     * [height]; [prevCoarse] and [nextCoarse] are the same frames at half that size, rounded up. The result is in
     * [fieldTexture] for later GL commands, and in [readBack] for the CPU. [fieldTexture] must be an immutable RGBA16F
     * texture of [columnsFor] by [rowsFor] texels. With a [statsBuffer] (an SSBO of [STATS_BYTES]), the stats pass
     * writes the pair's stats there as four uints: textured blocks, low-confidence textured blocks, histogram pixels,
     * histogram difference, and its scene-cut verdict to [verdictTexture] (an immutable 1x1 R32F texture: 1 when the
     * pair may be interpolated, 0 for a cut). The two go together.
     */
    fun run(
        prevLuma: Int,
        nextLuma: Int,
        prevCoarse: Int,
        nextCoarse: Int,
        width: Int,
        height: Int,
        fieldTexture: Int = 0,
        statsBuffer: Int = 0,
        verdictTexture: Int = 0,
    ) {
        require((statsBuffer == 0) == (verdictTexture == 0)) { "The stats buffer and verdict texture go together" }
        ensureSize(width, height)
        val target = if (fieldTexture != 0) fieldTexture else motionTexture

        GLES31.glUseProgram(coarseProgram)
        bindLuma(prevCoarse, nextCoarse)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_COARSE_FIELD, buffers[COARSE])
        GLES31.glUniform2i(LOC_PLANE_SIZE, ceilDiv(width, 2), ceilDiv(height, 2))
        GLES31.glUniform2i(LOC_GRID, columns, rows)
        GLES31.glDispatchCompute(columns, rows, 1)
        // The refinement reads the coarse vectors for its predictors.
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)

        GLES31.glUseProgram(searchProgram)
        bindLuma(prevLuma, nextLuma)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_RAW_FIELD, buffers[RAW])
        GLES31.glUniform2i(LOC_PLANE_SIZE, width, height)
        GLES31.glUniform2i(LOC_GRID, columns, rows)
        GLES31.glDispatchCompute(columns, rows, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)

        GLES31.glUseProgram(medianProgram)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_FILTERED_FIELD, buffers[FILTERED])
        GLES31.glBindImageTexture(
            BINDING_MOTION_IMAGE, target, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES31.GL_RGBA16F,
        )
        GLES31.glUniform2i(LOC_GRID, columns, rows)
        GLES31.glDispatchCompute(ceilDiv(columns, MEDIAN_WORKGROUP_SIDE), ceilDiv(rows, MEDIAN_WORKGROUP_SIDE), 1)
        GLES31.glMemoryBarrier(
            GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or
                GLES31.GL_SHADER_STORAGE_BARRIER_BIT,
        )

        if (statsBuffer != 0) {
            GLES31.glUseProgram(statsProgram)
            bindLuma(prevLuma, nextLuma)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_STATS, statsBuffer)
            GLES31.glBindImageTexture(
                BINDING_VERDICT_IMAGE, verdictTexture, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES31.GL_R32F,
            )
            GLES31.glUniform2i(LOC_PLANE_SIZE, width, height)
            GLES31.glUniform2i(LOC_GRID, columns, rows)
            GLES31.glDispatchCompute(1, 1, 1)
            // The warp samples the verdict; the CPU maps the buffer once a fence after this pass has signalled.
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_STATS, 0)
            GLES31.glBindImageTexture(BINDING_VERDICT_IMAGE, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES31.GL_R32F)
        }

        // Nothing is left bound for the passes that follow.
        GLES31.glBindImageTexture(BINDING_MOTION_IMAGE, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES31.GL_RGBA16F)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_COARSE_FIELD, 0)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_RAW_FIELD, 0)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, BINDING_FILTERED_FIELD, 0)
    }

    /**
     * Picks one vector per luma pixel of a [width] by [height] plane for the in-between at phase [t] (0 = [prevLuma]'s
     * frame, 1 = [nextLuma]'s), from the pair's block [fieldTexture] as [run] wrote it. Each pixel takes the bilinear
     * field or one of the whole-block vectors up to two blocks away, whichever lines up a patch of the two frames best
     * (see vector_select.comp). The result is in [vectorTexture] for later GL commands.
     */
    fun selectVectors(prevLuma: Int, nextLuma: Int, fieldTexture: Int, width: Int, height: Int, t: Float) {
        ensureSize(width, height)
        GLES31.glUseProgram(selectProgram)
        bindLuma(prevLuma, nextLuma)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + BINDING_SELECT_FIELD)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, fieldTexture)
        GLES31.glBindImageTexture(
            BINDING_MOTION_IMAGE, vectorTexture, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES31.GL_RGBA16F,
        )
        GLES31.glUniform2i(LOC_PLANE_SIZE, width, height)
        GLES31.glUniform1f(LOC_PHASE, t)
        GLES31.glDispatchCompute(ceilDiv(width, SELECT_WORKGROUP_SIDE), ceilDiv(height, SELECT_WORKGROUP_SIDE), 1)
        // The warp samples the vectors next.
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        GLES31.glBindImageTexture(BINDING_MOTION_IMAGE, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES31.GL_RGBA16F)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
    }

    private fun bindLuma(prev: Int, next: Int) {
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + BINDING_PREV_LUMA)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, prev)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + BINDING_NEXT_LUMA)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, next)
    }

    /**
     * Copies the last [run]'s filtered field to the CPU. It waits for the GPU and allocates, so it is for tests and
     * debugging, never the per-frame path.
     */
    fun readBack(): MotionField {
        val field = MotionField(columns, rows)
        val size = columns * rows * BYTES_PER_BLOCK
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[FILTERED])
        val mapped = GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, size, GLES31.GL_MAP_READ_BIT)
        check(mapped is ByteBuffer) { "motion field map failed (GL error 0x${GLES31.glGetError().toString(16)})" }
        val bytes = mapped.order(ByteOrder.nativeOrder())
        for (index in 0 until columns * rows) {
            field.dx[index] = bytes.getInt()
            field.dy[index] = bytes.getInt()
            field.subX[index] = bytes.getFloat()
            field.subY[index] = bytes.getFloat()
            field.residual[index] = bytes.getFloat()
            field.deviation[index] = bytes.getFloat()
        }
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
        return field
    }

    override fun close() {
        releaseFieldStorage()
        GLES31.glDeleteProgram(coarseProgram)
        GLES31.glDeleteProgram(searchProgram)
        GLES31.glDeleteProgram(medianProgram)
        GLES31.glDeleteProgram(statsProgram)
        GLES31.glDeleteProgram(selectProgram)
    }

    /** Sizes the field buffers and texture for a [width] by [height] plane. Only a new size reallocates. */
    private fun ensureSize(width: Int, height: Int) {
        if (width == planeWidth && height == planeHeight) return
        releaseFieldStorage()
        planeWidth = width
        planeHeight = height
        columns = columnsFor(width)
        rows = rowsFor(height)

        GLES31.glGenBuffers(buffers.size, buffers, 0)
        for ((index, buffer) in buffers.withIndex()) {
            val bytesPerBlock = if (index == COARSE) BYTES_PER_COARSE_BLOCK else BYTES_PER_BLOCK
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffer)
            GLES31.glBufferData(
                GLES31.GL_SHADER_STORAGE_BUFFER, columns * rows * bytesPerBlock, null, GLES31.GL_DYNAMIC_COPY,
            )
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)

        // Linear, so the warp and the vector selection can sample the block field bilinearly.
        motionTexture = createFieldTexture(columns, rows)
        vectorTexture = createFieldTexture(width, height)
    }

    /** An immutable RGBA16F texture, linear with clamped edges. */
    private fun createFieldTexture(width: Int, height: Int): Int {
        val ids = IntArray(1)
        GLES31.glGenTextures(1, ids, 0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, ids[0])
        GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GLES31.GL_RGBA16F, width, height)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
        return ids[0]
    }

    private fun releaseFieldStorage() {
        if (motionTexture == 0) return
        GLES31.glDeleteBuffers(buffers.size, buffers, 0)
        GLES31.glDeleteTextures(2, intArrayOf(motionTexture, vectorTexture), 0)
        buffers.fill(0)
        motionTexture = 0
        vectorTexture = 0
        planeWidth = 0
        planeHeight = 0
    }

    companion object {
        private const val COARSE = 0
        private const val RAW = 1
        private const val FILTERED = 2
        private const val BUFFER_COUNT = 3
        private val CONFIG = MotionSearchConfig()
        private val BLOCK_SIZE = CONFIG.blockSize
        private val SHADER_ASSETS = listOf(
            COARSE_SHADER_ASSET, SEARCH_SHADER_ASSET, MEDIAN_SHADER_ASSET, STATS_SHADER_ASSET, SELECT_SHADER_ASSET,
        )

        /** Motion-luma pixels per block side, for callers without an instance. */
        val BLOCK_SIDE: Int = BLOCK_SIZE

        /** Size of the stats buffer [run] writes: four uints. */
        const val STATS_BYTES = 16

        /** Field columns for a fine luma plane [width] pixels wide. */
        fun columnsFor(width: Int): Int = ceilDiv(width, BLOCK_SIZE)

        /** Field rows for a fine luma plane [height] pixels high. */
        fun rowsFor(height: Int): Int = ceilDiv(height, BLOCK_SIZE)

        /**
         * Builds the programs for the default [MotionSearchConfig]. Null when the context is older than GLES 3.1.
         * Throws when a shader does not compile or link, with the driver's log.
         */
        fun createIfSupported(assets: AssetManager): GpuMotionSearch? {
            val version = IntArray(2)
            GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, version, 0)
            GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, version, 1)
            if (version[0] < MIN_GLES_MAJOR || (version[0] == MIN_GLES_MAJOR && version[1] < MIN_GLES_MINOR)) {
                return null
            }
            val defines = defines(CONFIG)
            val programs = mutableListOf<Int>()
            try {
                for (asset in SHADER_ASSETS) programs += linkCompute(withDefines(loadAsset(assets, asset), defines))
            } catch (e: IllegalStateException) {
                programs.forEach(GLES31::glDeleteProgram)
                throw e
            }
            return GpuMotionSearch(programs[0], programs[1], programs[2], programs[3], programs[4])
        }

        /** The shader constants. Kotlin is their only source, so the two sides cannot drift. */
        private fun defines(config: MotionSearchConfig): String {
            val coarseCandidates = (2 * config.coarseRange + 1) * (2 * config.coarseRange + 1)
            val refineCandidates = REFINE_CENTRES * (2 * config.refineRange + 1) * (2 * config.refineRange + 1)
            val cut = WarpPolicyConfig()
            val candidateBits = UINT_BITS - Integer.numberOfLeadingZeros(maxOf(coarseCandidates, refineCandidates) - 1)
            // Each pass packs (cost, candidate index) into one uint, so its largest cost must fit above the index.
            val maxCoarseCost = config.coarseBlockSize * config.coarseBlockSize * MAX_LUMA +
                config.coarseWeight * 2 * config.coarseRange
            // A candidate around the block's own coarse vector can lie up to 2 * maxVector from the predictor per axis.
            val maxRefineCost = config.blockSize * config.blockSize * MAX_LUMA +
                config.smoothnessWeight * 2 * 2 * config.maxVector
            require(maxOf(maxCoarseCost, maxRefineCost).toLong() shl candidateBits < (1L shl UINT_BITS)) {
                "cost does not fit beside the index"
            }
            return """
                #define BLOCK_SIZE ${config.blockSize}
                #define COARSE_RANGE ${config.coarseRange}
                #define REFINE_RANGE ${config.refineRange}
                #define REFINE_CENTRES $REFINE_CENTRES
                #define COARSE_WEIGHT ${config.coarseWeight}
                #define SMOOTHNESS_WEIGHT ${config.smoothnessWeight}
                #define CANDIDATE_BITS $candidateBits
                #define SEARCH_WORKGROUP_SIZE $SEARCH_WORKGROUP_SIZE
                #define MEDIAN_WORKGROUP_SIDE $MEDIAN_WORKGROUP_SIDE
                #define SELECT_WORKGROUP_SIDE $SELECT_WORKGROUP_SIDE
                #define STATS_WORKGROUP_SIZE $STATS_WORKGROUP_SIZE
                #define LOW_CONFIDENCE_RESIDUAL $LOW_CONFIDENCE_RESIDUAL
                #define FLAT_DEVIATION $FLAT_DEVIATION
                #define HISTOGRAM_BINS $HISTOGRAM_BINS
                #define HISTOGRAM_STEP $HISTOGRAM_STEP
                #define BINDING_STATS $BINDING_STATS
                #define BINDING_PREV_LUMA $BINDING_PREV_LUMA
                #define BINDING_NEXT_LUMA $BINDING_NEXT_LUMA
                #define BINDING_SELECT_FIELD $BINDING_SELECT_FIELD
                #define BINDING_RAW_FIELD $BINDING_RAW_FIELD
                #define BINDING_FILTERED_FIELD $BINDING_FILTERED_FIELD
                #define BINDING_COARSE_FIELD $BINDING_COARSE_FIELD
                #define BINDING_MOTION_IMAGE $BINDING_MOTION_IMAGE
                #define BINDING_VERDICT_IMAGE $BINDING_VERDICT_IMAGE
                #define CUT_HISTOGRAM_DISTANCE ${cut.cutHistogramDistance}
                #define CUT_LOW_CONFIDENCE ${cut.cutLowConfidence}
                #define CUT_HISTOGRAM_ALONE ${cut.cutHistogramAlone}
                #define CUT_NONE_MATCHED ${cut.cutNoneMatched}
                #define CUT_NONE_MATCHED_HISTOGRAM ${cut.cutNoneMatchedHistogram}
                #define LOC_PLANE_SIZE $LOC_PLANE_SIZE
                #define LOC_GRID $LOC_GRID
                #define LOC_PHASE $LOC_PHASE
            """.trimIndent()
        }

        /** Inserts [defines] after the `#version` line, which must stay first. */
        private fun withDefines(source: String, defines: String): String =
            source.substringBefore('\n') + "\n" + defines + "\n" + source.substringAfter('\n')

        private fun loadAsset(assets: AssetManager, path: String): String =
            assets.open(path).bufferedReader().use { it.readText() }

        private fun linkCompute(source: String): Int {
            val shader = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER)
            GLES31.glShaderSource(shader, source)
            GLES31.glCompileShader(shader)
            val status = IntArray(1)
            GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES31.glGetShaderInfoLog(shader)
                GLES31.glDeleteShader(shader)
                error("compute shader compile failed: $log")
            }
            val program = GLES31.glCreateProgram()
            GLES31.glAttachShader(program, shader)
            GLES31.glLinkProgram(program)
            GLES31.glDeleteShader(shader)
            GLES31.glGetProgramiv(program, GLES31.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES31.glGetProgramInfoLog(program)
                GLES31.glDeleteProgram(program)
                error("compute program link failed: $log")
            }
            return program
        }

        private fun ceilDiv(value: Int, divisor: Int): Int = (value + divisor - 1) / divisor
    }
}
