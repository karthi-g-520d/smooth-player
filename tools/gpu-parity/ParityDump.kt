// GPU parity check: writes two frames' motion luma (fine and coarse) and the CPU reference field for gpu_parity.py. See run.sh.
package com.example.smoothplayer.engine.impl.interp

import java.io.File

/** Args: a.rgb b.rgb width height divisor outDir. Writes fine/coarse luma planes and the CPU field as text. */
fun main(args: Array<String>) {
    val w = args[2].toInt(); val h = args[3].toInt(); val d = args[4].toInt(); val out = File(args[5])
    val a = lumaOf(File(args[0]).readBytes(), w, h, d)
    val b = lumaOf(File(args[1]).readBytes(), w, h, d)
    val ac = half(a); val bc = half(b)
    fun dump(p: LumaPlane, name: String) {
        val bytes = ByteArray(p.width * p.height) { i -> p.at(i % p.width, i / p.width).toByte() }
        File(out, name).writeBytes(bytes)
    }
    dump(a, "a.y"); dump(b, "b.y"); dump(ac, "ac.y"); dump(bc, "bc.y")
    val field = estimateMotion(a, b, ac, bc)
    val sb = StringBuilder("${a.width} ${a.height} ${field.columns} ${field.rows}\n")
    for (i in 0 until field.columns * field.rows) sb.append("${field.dx[i]} ${field.dy[i]} ${field.subX[i]} ${field.subY[i]} ${field.residual[i]}\n")
    File(out, "cpu.txt").writeText(sb.toString())
}
