package app.astro
import java.nio.ByteBuffer
import java.nio.ByteOrder

private class Bits(val b: ByteArray, var pos: Int, val jpeg: Boolean) {
  private var acc = 0L; private var n = 0
  fun peek(k: Int): Int {
    while (n < k) { var c = 0
      if (pos < b.size) { c = b[pos].toInt() and 255
        if (jpeg && c == 255) { if (pos + 1 < b.size && b[pos + 1].toInt() == 0) pos += 2 else c = 0 } else pos++ }
      acc = (acc shl 8) or c.toLong(); n += 8 }
    return ((acc ushr (n - k)) and ((1L shl k) - 1)).toInt() }
  fun get(k: Int): Int { if (k == 0) return 0; val v = peek(k); n -= k; return v }
  // Huffman coded difference; table entry = codeLength shl 8 or category
  fun diff(t: IntArray, size: Int): Int { val e = t[peek(size)]; n -= e shr 8; val len = e and 255
    if (len == 0) return 0; if (len == 16) return -32768
    val d = get(len); return if (d < (1 shl (len - 1))) d - (1 shl len) + 1 else d }
}

class RawData(val w: Int, val h: Int, val spp: Int, val data: IntArray)

class Raw(private val b: ByteArray) {
  private val le = if (b[0] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
  private val buf = ByteBuffer.wrap(b).order(le)
  private class E(val type: Int, val count: Int, val pos: Int)
  private fun ifd(off: Int, base: Int, d: ByteBuffer = buf) = HashMap<Int, E>().also { m ->
    for (i in 0 until (d.getShort(off).toInt() and 0xffff)) { val e = off + 2 + 12 * i
      val type = d.getShort(e + 2).toInt(); val n = d.getInt(e + 4)
      val size = n * intArrayOf(1, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4).getOrElse(type) { 1 }
      m[d.getShort(e).toInt() and 0xffff] = E(type, n, if (size <= 4) e + 8 else base + d.getInt(e + 8)) } }
  private fun vals(e: E?, d: ByteBuffer = buf): DoubleArray? = e?.let { DoubleArray(it.count) { i -> val p = it.pos
    when (it.type) { 3 -> (d.getShort(p + 2 * i).toInt() and 0xffff).toDouble()
      4, 13 -> (d.getInt(p + 4 * i).toLong() and 0xffffffffL).toDouble()
      5 -> (d.getInt(p + 8 * i).toLong() and 0xffffffffL).toDouble() / (d.getInt(p + 8 * i + 4).toLong() and 0xffffffffL)
      10 -> d.getInt(p + 8 * i).toDouble() / d.getInt(p + 8 * i + 4)
      else -> (d.get(p + i).toInt() and 255).toDouble() } } }

  private val all = ArrayList<HashMap<Int, E>>()
  private fun walk(off: Int) { if (off <= 0 || off >= b.size || all.size > 16) return
    val m = ifd(off, 0); all += m; vals(m[330])?.forEach { walk(it.toInt()) }
    walk(buf.getInt(off + 2 + 12 * (buf.getShort(off).toInt() and 0xffff))) }
  init { walk(buf.getInt(4)) }
  private val main = all.filter { vals(it[262])?.get(0).let { p -> p == 32803.0 || p == 34892.0 } }
    .maxByOrNull { vals(it[256])!![0] } ?: error("Not a supported RAW file")
  private fun tag(t: Int) = vals(main[t]) ?: all.firstNotNullOfOrNull { vals(it[t]) }
  private fun int(t: Int, def: Int) = vals(main[t])?.get(0)?.toInt() ?: def

  // Pentax maker note: its tags and byte order
  private val note: Pair<HashMap<Int, E>, ByteBuffer>? = run {
    val exif = vals(all[0][0x8769])?.get(0)?.toInt() ?: return@run null
    val mn = ifd(exif, 0)[0x927c]  ?: return@run null
    val p = mn.pos; val head = String(b, p, 7)
    val newer = head == "PENTAX "
    if (!newer && !head.startsWith("AOC")) return@run null
    val at = p + if (newer) 8 else 4
    val order = when (b[at].toInt()) { 'I'.code -> ByteOrder.LITTLE_ENDIAN; 'M'.code -> ByteOrder.BIG_ENDIAN; else -> le }
    val d = ByteBuffer.wrap(b).order(order)
    ifd(at + 2, if (newer) p else 0, d) to d }
  private fun mk(t: Int) = note?.let { vals(it.first[t], it.second) }

  fun decode(): RawData {
    val w = int(256, 0); val h = int(257, 0); val spp = int(277, 1); val bps = int(258, 16); val comp = int(259, 1)
    val out = IntArray(w * h * spp)
    if (comp == 65535) { pentax(out, w, h); return RawData(w, h, spp, out) }
    require(comp == 1 || comp == 7 || comp == 32773) { "Unsupported RAW compression $comp" }
    val tiled = main.containsKey(324)
    val cw = if (tiled) int(322, w) else w; val ch = if (tiled) int(323, h) else minOf(int(278, h), h)
    val offs = vals(main[if (tiled) 324 else 273])!!
    val across = (w + cw - 1) / cw
    for ((i, o) in offs.withIndex()) {
      val x0 = i % across * cw; val y0 = i / across * ch
      fun put(k: Int, v: Int) { val x = x0 * spp + k % (cw * spp); val y = y0 + k / (cw * spp)
        if (x < w * spp && y < h) out[y * w * spp + x] = v }
      if (comp == 7) ljpeg(o.toInt(), ::put) else {
        val rows = if (tiled) ch else minOf(ch, h - y0); val n = cw * spp
        val stride = (n * bps + 7) / 8
        for (y in 0 until rows) { val p = o.toInt() + y * stride
          if (bps == 16) for (x in 0 until n) put(y * n + x, buf.getShort(p + 2 * x).toInt() and 0xffff)
          else { val r = Bits(b, p, false); for (x in 0 until n) put(y * n + x, r.get(bps)) } } }
    }
    return RawData(w, h, spp, out)
  }

  // lossless JPEG (SOF3), as used inside DNG
  private fun ljpeg(start: Int, put: (Int, Int) -> Unit) {
    fun u8(i: Int) = b[i].toInt() and 255
    fun u16(i: Int) = u8(i) shl 8 or u8(i + 1)
    val tables = HashMap<Int, IntArray>(); var p = start + 2; var prec = 0; var jh = 0; var jw = 0; var nc = 0
    while (true) {
      val marker = u16(p); val len = u16(p + 2); var q = p + 4
      if (marker == 0xffc3) { prec = u8(q); jh = u16(q + 1); jw = u16(q + 3); nc = u8(q + 5) }
      if (marker == 0xffc4) while (q < p + 2 + len) {
        val id = u8(q) and 15; val t = IntArray(65536); var v = q + 17; var code = 0
        for (l in 1..16) repeat(u8(q + l)) { val span = 1 shl (16 - l)
          t.fill(l shl 8 or u8(v++), code, code + span); code += span }
        tables[id] = t; q = v }
      if (marker == 0xffda) break
      p += 2 + len
    }
    val use = Array(nc) { tables[u8(p + 6 + 2 * it) shr 4]!! }
    val pred = u8(p + 5 + 2 * nc); val pt = u8(p + 7 + 2 * nc) and 15
    val r = Bits(b, p + 2 + u16(p + 2), true); val row = jw * nc
    var prev = IntArray(row); var cur = IntArray(row)
    for (y in 0 until jh) {
      for (x in 0 until row) {
        val px = if (x < nc) { if (y == 0) 1 shl (prec - pt - 1) else prev[x] } else if (y == 0) cur[x - nc] else {
          val a = cur[x - nc]; val u = prev[x]; val c = prev[x - nc]
          when (pred) { 2 -> u; 3 -> c; 4 -> a + u - c; 5 -> a + ((u - c) shr 1); 6 -> u + ((a - c) shr 1); 7 -> (a + u) shr 1; else -> a } }
        cur[x] = (px + r.diff(use[x % nc], 16)) and 0xffff
        put(y * row + x, cur[x] shl pt) }
      val t = prev; prev = cur; cur = t }
  }

  private fun pentax(out: IntArray, w: Int, h: Int) {
    val (m, d) = note ?: error("PEF maker note missing")
    var p = (m[0x220] ?: error("PEF Huffman table missing")).pos
    val dep = ((d.getShort(p).toInt() and 0xffff) + 12) and 15; p += 14
    val first = IntArray(dep) { d.getShort(p + 2 * it).toInt() and 0xffff }; p += 2 * dep
    val table = IntArray(4096)
    for (c in 0 until dep) { val len = b[p + c].toInt() and 255
      var i = first[c]; val last = (first[c] + (4096 shr len) - 1) and 4095
      while (i <= last) table[i++] = len shl 8 or c }
    val r = Bits(b, vals(main[273])!![0].toInt(), false)
    val v = Array(2) { IntArray(2) }; val hp = IntArray(2)
    for (y in 0 until h) for (x in 0 until w) {
      val df = r.diff(table, 12)
      if (x < 2) { v[y and 1][x] += df; hp[x] = v[y and 1][x] } else hp[x and 1] += df
      out[y * w + x] = hp[x and 1] }
  }

  private fun exifCfa(): DoubleArray? {
    val exif = vals(all[0][0x8769])?.get(0)?.toInt() ?: return null
    val e = ifd(exif, 0)[0xa302] ?: return null
    return DoubleArray(4) { b[e.pos + 4 + it].toDouble() }
  }

  // linear data, black level removed, camera white balance, left as a mosaic
  fun image(): Img {
    val r = decode()
    val lin = tag(50712); val black = tag(50714) ?: mk(0x200) ?: doubleArrayOf(0.0)
    val white = tag(50717)?.get(0) ?: ((1 shl int(258, 16)) - 1).toDouble()
    val area = tag(50829); val top = area?.get(0)?.toInt() ?: 0; val left = area?.get(1)?.toInt() ?: 0
    val w = (area?.let { it[3].toInt() - left } ?: r.w) and 1.inv(); val h = (area?.let { it[2].toInt() - top } ?: r.h) and 1.inv()
    val planes = Array(r.spp) { c -> FloatArray(w * h) { i -> val x = i % w; val y = i / w
      var v = r.data[((y + top) * r.w + x + left) * r.spp + c]
      if (lin != null) v = lin[minOf(v, lin.size - 1)].toInt()
      val bl = if (r.spp == 1 && black.size == 4) black[(y and 1) * 2 + (x and 1)] else black[c % black.size]
      minOf(1.0, (v - bl) / (white - bl)).toFloat() } }
    val img = Img(w, h, planes)
    if (r.spp == 1) { val cfa = tag(33422) ?: exifCfa() ?: error("No Bayer pattern")
      img.cfa = cfa.joinToString("") { "RGB"[it.toInt()].toString() } }
    val neutral = tag(50728); val wp = mk(0x201)
    img.gain = if (neutral != null) doubleArrayOf(neutral[1] / neutral[0], 1.0, neutral[1] / neutral[2])
      else if (wp != null) doubleArrayOf(wp[0] / wp[1], 1.0, wp[3] / wp[2]) else null
    return img
  }
}
