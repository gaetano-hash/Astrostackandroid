package app.astro
import java.io.*
import kotlin.math.*

// classical star removal: peaks are found, the radius of each star is measured from
// its brightness profile, and the sky under the disc is rebuilt from a ring around
// it; the mask marks the same discs so stars can be recovered or edited elsewhere
object Stars {
  class Blob(val x: Int, val y: Int, val r: Float)

  fun detect(m: Img): List<Blob> {
    val a = m.p[if (m.p.size > 1) 1 else 0]
    val w = m.w; val h = m.h
    val med = median(a); val sd = sigma(a, med); val th = med + 4f * sd
    val maxR = min(32f, max(4f, min(w, h) / 50f))
    val out = ArrayList<Blob>()
    // 8 directions, profile walked until it falls back to the sky
    val dir = intArrayOf(1, 0, -1, 0, 0, 1, 0, -1, 1, 1, 1, -1, -1, 1, -1, -1)
    for (y in 8 until h - 8) {
      if (y % 64 == 0) Progress.at(0.5f * y / h, "Finding stars")
      for (x in 8 until w - 8) {
        val j = y * w + x; val v = a[j]
        if (v <= th) continue
        var peak = true
        for (dy in -1..1) for (dx in -1..1) { val u = a[j + dy * w + dx]
          if (u > v || (u == v && j + dy * w + dx < j)) peak = false }
        if (!peak) continue
        var cnt = 0; var sum = 0f
        for (k in 0 until 16 step 2) {
          val dx = dir[k]; val dy = dir[k + 1]
          for (r in 1..maxR.toInt()) {
            val ny = y + dy * r; val nx = x + dx * r
            if (ny < 0 || ny >= h || nx < 0 || nx >= w) break
            if (a[ny * w + nx] <= med + 2f * sd) { sum += r; cnt++; break } } }
        if (cnt < 6) continue
        val r = 1.6f * sum / cnt                       // a little past the visible core
        if (r >= 2f) out += Blob(x, y, min(r, maxR * 1.5f)) } }
    Progress.at(.5f, "Stars found: ${out.size}")
    return out
  }

  private fun ring(m: Img, b: Blob, plane: FloatArray, radius: Float): Float {
    val w = m.w; val h = m.h; val ring = FloatArray(24)
    for (k in ring.indices) { val an = k * PI / 12
      val x = (b.x + radius * cos(an)).roundToInt().coerceIn(0, w - 1)
      val y = (b.y + radius * sin(an)).roundToInt().coerceIn(0, h - 1)
      ring[k] = plane[y * w + x] }
    ring.sort(); return (ring[11] + ring[12]) / 2
  }

  // original pixels under the discs with their mask value, so Restore stars can
  // put the stars back after further edits; only the disc pixels are stored
  private fun writeLayer(m: Img, blobs: List<Blob>, f: File) {
    DataOutputStream(BufferedOutputStream(FileOutputStream(f))).use { d ->
      d.writeInt(blobs.size)
      for (b in blobs) {
        val w = m.w; val h = m.h; val rMax = (b.r + 2).toInt()
        d.writeInt(b.x); d.writeInt(b.y); d.writeFloat(b.r)
        for (dy in -rMax..rMax) { val y = b.y + dy; if (y < 0 || y >= h) continue
          for (dx in -rMax..rMax) { val x = b.x + dx; if (x < 0 || x >= w) continue
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist >= b.r + 2f) continue
            val i = y * w + x
            d.writeFloat((1f - dist / (b.r + 2f)).coerceIn(0f, 1f))
            for (plane in m.p) d.writeFloat(plane[i]) } } } } }

  // the sky under each disc is the median of a ring around it; the rim blends back
  // into the original so no edge is left
  fun remove(m: Img, layer: File? = null): Img {
    val blobs = detect(m).sortedByDescending { it.r }
    if (layer != null) writeLayer(m, blobs, layer)
    val w = m.w; val h = m.h
    for ((n, b) in blobs.withIndex()) {
      Progress.at(.5f + .5f * n / max(1, blobs.size), "Removing stars")
      val edge = b.r + 2f
      for (plane in m.p) {
        val bg = ring(m, b, plane, edge + 3f)
        val rMax = (edge + 2).toInt()
        for (dy in -rMax..rMax) { val y = b.y + dy; if (y < 0 || y >= h) continue
          for (dx in -rMax..rMax) { val x = b.x + dx; if (x < 0 || x >= w) continue
            val d = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (d > edge + 2) continue
            val i = y * w + x
            val t = ((d - edge) / 2f).coerceIn(0f, 1f)  // 0 in the core, 1 at the rim
            plane[i] = bg + (plane[i] - bg) * t } } } }
    return m
  }

  // blend the saved original star pixels back over the current image
  fun restore(m: Img, f: File): Img {
    val w = m.w; val h = m.h; val c = m.p.size
    DataInputStream(BufferedInputStream(FileInputStream(f))).use { d ->
      val n = d.readInt()
      repeat(n) {
        val bx = d.readInt(); val by = d.readInt(); val br = d.readFloat()
        val rMax = (br + 2).toInt()
        for (dy in -rMax..rMax) { val y = by + dy; if (y < 0 || y >= h) continue
          for (dx in -rMax..rMax) { val x = bx + dx; if (x < 0 || x >= w) continue
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist >= br + 2f) continue
            val v = d.readFloat(); val i = y * w + x
            val orig = FloatArray(c) { d.readFloat() }
            for (k in 0 until c) { val plane = m.p[k]; plane[i] = orig[k] * v + plane[i] * (1f - v) } } } } }
    return m
  }

  // a mono image, bright where the stars are: save it like any other image
  fun mask(m: Img): Img {
    val blobs = detect(m)
    val w = m.w; val h = m.h
    val out = Img(w, h, Array(1) { FloatArray(w * h) }); val p = out.p[0]
    for ((n, b) in blobs.withIndex()) {
      Progress.at(.5f + .5f * n / max(1, blobs.size), "Star mask")
      val rMax = (b.r + 2).toInt()
      for (dy in -rMax..rMax) { val y = b.y + dy; if (y < 0 || y >= h) continue
        for (dx in -rMax..rMax) { val x = b.x + dx; if (x < 0 || x >= w) continue
          val d = hypot(dx.toDouble(), dy.toDouble()).toFloat()
          val v = (1f - d / (b.r + 2f)).coerceIn(0f, 1f)
          val i = y * w + x; if (v > p[i]) p[i] = v } } }
    return out
  }
}
