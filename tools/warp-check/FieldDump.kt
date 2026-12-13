// Warp check: runs the CPU reference motion search (which the GPU search matches) on two raw rgb24 frames and writes
// the field the warp samples, as little-endian float32 RGBA per block, rows top-down: x, y = vector in motion-luma
// pixels, z = residual, w = deviation. See run.sh.
package com.example.smoothplayer.engine.impl.interp

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Args: frame A rgb24, frame B rgb24, width, height, motion-luma divisor, output file. Prints "columns rows". */
fun main(args: Array<String>) {
    val w = args[2].toInt(); val h = args[3].toInt(); val d = args[4].toInt()
    val a = lumaOf(File(args[0]).readBytes(), w, h, d)
    val b = lumaOf(File(args[1]).readBytes(), w, h, d)
    val field = estimateMotion(a, b, half(a), half(b))
    val out = ByteBuffer.allocate(field.columns * field.rows * 16).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until field.columns * field.rows) {
        out.putFloat(field.dx[i] + field.subX[i]).putFloat(field.dy[i] + field.subY[i])
            .putFloat(field.residual[i]).putFloat(field.deviation[i])
    }
    File(args[5]).writeBytes(out.array())
    println("${field.columns} ${field.rows}")
}
