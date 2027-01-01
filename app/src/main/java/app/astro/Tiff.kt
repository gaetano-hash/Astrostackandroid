package app.astro
import java.io.*

// baseline TIFF, little endian, 16 bit per channel, uncompressed: keeps the
// full stretched data for further editing without loss
object Tiff {
  // a plain TIFF starts with II/MM and has no DNGVersion tag (that would be a DNG),
  // no CR marker at offset 8 (that would be a Canon CR2) and no raw markers:
  // compressed data, a CFA pattern or CFA photometric (that would be a PEF etc.)
  fun isPlain(b: ByteArray): Boolean {
    if (b.size < 8) return false
    val le = b[0] == 0x49.toByte() && b[1] == 0x49.toByte() && b[2] == 0x2A.toByte() && b[3] == 0.toByte()
    val be = b[0] == 0x4D.toByte() && b[1] == 0x4D.toByte() && b[2] == 0.toByte() && b[3] == 0x2A.toByte()
    if (!le && !be) return false
    if (b.size > 10 && b[8] == 'C'.code.toByte() && b[9] == 'R'.code.toByte()) return false
    fun u16(o: Int) = if (le) (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
      else ((b[o].toInt() and 255) shl 8) or (b[o + 1].toInt() and 255)
    fun u32(o: Int): Int { val hi = u16(o).toLong(); val lo = u16(o + 2).toLong()
      return (if (le) hi or (lo shl 16) else (hi shl 16) or lo).toInt() }
    val ifd = u32(4)
    if (ifd < 8 || ifd + 2 >= b.size) return false
    val n = u16(ifd)
    for (i in 0 until n) { val o = ifd + 2 + i * 12
      if (o + 12 > b.size) break
      val t = u16(o); val v = u16(o + 8)
      if (t == 50706) return false                     // DNGVersion: a DNG
      if (t == 33422) return false                     // CFA pattern: a raw
      if (t == 259 && v != 1) return false             // compressed: a raw
      if (t == 262 && v == 32803) return false }       // CFA photometric: a raw
    return true
  }

  // baseline TIFF reader: uncompressed, 8 or 16 bit unsigned or 32 bit float,
  // greyscale or RGB, chunky or planar, little or big endian
  fun read(b: ByteArray): Img {
    val le = b[0] == 0x49.toByte() && b[1] == 0x49.toByte()
    fun u16(o: Int) = if (le) (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
      else ((b[o].toInt() and 255) shl 8) or (b[o + 1].toInt() and 255)
    fun u32(o: Int): Int { val hi = u16(o).toLong(); val lo = u16(o + 2).toLong()
      return (if (le) hi or (lo shl 16) else (hi shl 16) or lo).toInt() }
    val ifd = u32(4)
    val n = u16(ifd)
    val tags = HashMap<Int, IntArray>()
    for (i in 0 until n) { val o = ifd + 2 + i * 12
      if (o + 12 > b.size) break
      tags[u16(o)] = intArrayOf(u16(o + 2), u32(o + 4), o + 8) }
    fun values(tag: Int): LongArray? { val e = tags[tag] ?: return null
      val ty = e[0]; val count = e[1]; val pos = e[2]
      val size = when (ty) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9 -> 4; 5, 10 -> 8; else -> 4 }
      val base = if (count * size <= 4) pos else u32(pos)
      return LongArray(count) { i -> when (ty) {
        1, 2 -> b[base + i].toLong() and 255
        3, 8 -> u16(base + i * 2).toLong()
        else -> u32(base + i * 4).toLong().let { if (it < 0) it + 4294967296L else it } } } }
    val w = values(256)?.get(0)?.toInt() ?: error("TIFF: no width")
    val h = values(257)?.get(0)?.toInt() ?: error("TIFF: no height")
    require(w > 0 && h > 0) { "TIFF: bad size" }
    val comp = values(259)?.get(0)?.toInt() ?: 1
    require(comp == 1) { "TIFF: only uncompressed files are supported" }
    val photo = values(262)?.get(0)?.toInt() ?: 1
    require(photo == 0 || photo == 1 || photo == 2) { "TIFF: unsupported photometric $photo" }
    val spp = values(277)?.get(0)?.toInt() ?: 1
    val bits = values(258)?.get(0)?.toInt() ?: 8
    val fmt = values(339)?.get(0)?.toInt() ?: 1
    val planar = values(284)?.get(0)?.toInt() ?: 1
    val rps = (values(278)?.get(0)?.toInt() ?: h).coerceAtLeast(1)
    val offs = values(273) ?: error("TIFF: no strip offsets")
    val bps = bits / 8
    require(bits == 8 || bits == 16 || bits == 32) { "TIFF: $bits bits per sample not supported" }
    val ch = if (photo == 2) minOf(3, spp) else 1
    val full = when { bits == 8 -> 255f; bits == 16 -> 65535f; fmt == 3 -> 1f; else -> 4294967295f }
    fun sample(x: Int, y: Int, p: Int): Float {
      val s = (if (planar == 2) p * ((h + rps - 1) / rps) + y / rps else y / rps).coerceIn(0, offs.size - 1)
      val o = offs[s].toInt() + (y % rps) * (if (planar == 2) w else w * spp) * bps +
        (if (planar == 2) x else x * spp + p) * bps
      if (o < 0 || o + bps > b.size) return 0f
      return when {
        bits == 8 -> (b[o].toInt() and 255) / full
        bits == 16 -> u16(o) / full
        fmt == 3 -> Float.fromBits(u32(o))
        else -> (u32(o).toLong().let { if (it < 0) it + 4294967296L else it } / 4294967295.0).toFloat() } }
    val planes = Array(ch) { FloatArray(w * h) }
    var big = false
    for (y in 0 until h) { val i = y * w
      for (x in 0 until w) for (p in 0 until ch) { val v = sample(x, y, p)
        if (v > 10f) big = true
        planes[p][i + x] = v } }
    if (bits == 32 && fmt == 3 && big) for (a in planes) for (i in a.indices) a[i] /= 65535f
    if (photo == 0) for (a in planes) for (i in a.indices) a[i] = 1f - a[i]
    return Img(w, h, planes)
  }

  fun write(m: Img, o: OutputStream, curve: ((Float) -> Float)? = null) {
    val d = DataOutputStream(BufferedOutputStream(o))
    val rgb = m.p.size >= 3
    val ch = if (rgb) 3 else 1
    fun le16(v: Int) { d.write(v and 255); d.write(v shr 8 and 255) }
    fun le32(v: Int) { for (i in 0 until 4) d.write(v shr (8 * i) and 255) }
    val n = 11                                          // number of IFD entries
    val ifd = 8                                         // header is 8 bytes
    val extra = ifd + 2 + n * 12 + 4                    // space for the out-of-line arrays
    val bps = if (rgb) extra else -1                    // BitsPerSample array offset
    val fmt = if (rgb) extra + 6 else -1                // SampleFormat array offset
    val data = if (rgb) extra + 12 else extra           // pixel data offset
    val pixels = m.w * m.h * ch * 2
    fun entry(t: Int, ty: Int, count: Int, value: Int) {
      le16(t); le16(ty); le32(count)
      if (ty == 3 && count == 1) { le16(value); le16(0) } else le32(value) }
    d.write(0x49); d.write(0x49); le16(42); le32(ifd)
    le16(n)
    entry(256, 4, 1, m.w)                               // ImageWidth
    entry(257, 4, 1, m.h)                               // ImageLength
    entry(258, 3, ch, if (rgb) bps else 16)             // BitsPerSample
    entry(259, 3, 1, 1)                                 // Compression: none
    entry(262, 3, 1, if (rgb) 2 else 1)                 // Photometric: RGB / black and white
    entry(273, 4, 1, data)                              // StripOffsets
    entry(277, 3, 1, ch)                                // SamplesPerPixel
    entry(278, 4, 1, m.h)                               // RowsPerStrip
    entry(279, 4, 1, pixels)                            // StripByteCounts
    entry(284, 3, 1, 1)                                 // PlanarConfiguration: chunky
    entry(339, 3, ch, if (rgb) fmt else 1)              // SampleFormat: unsigned
    le32(0)                                             // no next IFD
    if (rgb) { for (k in 0..2) le16(16); for (k in 0..2) le16(1) }
    val row = ByteArray(m.w * ch * 2)
    for (y in 0 until m.h) {
      for (x in 0 until m.w) for (c in 0 until ch) {
        val v = m.p[if (rgb) c else 0][y * m.w + x]
        val s = if (curve == null) v else curve.invoke(v)
        val u = (s.coerceIn(0f, 1f) * 65535f).toInt()
        val i = (x * ch + c) * 2; row[i] = (u and 255).toByte(); row[i + 1] = (u shr 8).toByte() }
      d.write(row) }
    d.flush()
  }
}
