package app.astro
import java.io.*

// baseline TIFF, little endian, 16 bit per channel, uncompressed: keeps the
// full stretched data for further editing without loss
object Tiff {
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
