package app.astro
import java.io.*
import kotlin.math.*

// classical star removal: peaks are found, the radius of each star is measured from
// its brightness profile, and the sky under the disc is rebuilt from a ring around
// it; the mask marks the same discs so stars can be recovered or edited elsewhere
object Stars {
  class Blob(val x: Int, val y: Int, val r: Float)

  private fun ringSamples(m: Img, b: Blob, plane: FloatArray, radius: Float): FloatArray {
    val w = m.w; val h = m.h; val ring = FloatArray(24)
    for (k in ring.indices) { val an = k * PI / 12
      val x = (b.x + radius * cos(an)).roundToInt().coerceIn(0, w - 1)
      val y = (b.y + radius * sin(an)).roundToInt().coerceIn(0, h - 1)
      ring[k] = plane[y * w + x] }
    return ring
  }
  private fun medOf(a: FloatArray): Float { val t = a.copyOf(); t.sort(); val n = t.size
    return if (n % 2 == 0) (t[n / 2 - 1] + t[n / 2]) / 2 else t[n / 2] }
  private fun sigOf(a: FloatArray, med: Float): Float { val t = FloatArray(a.size) { abs(a[it] - med) }
    t.sort(); val n = t.size; val s = if (n % 2 == 0) (t[n / 2 - 1] + t[n / 2]) / 2 else t[n / 2]
    return 1.4826f * s }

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
        // local sky: bright nebulosity raises the threshold, so its texture is
        // not mistaken for stars and removed
        val ring = ringSamples(m, Blob(x, y, 0f), a, maxR * 1.5f + 4f)
        val sky = medOf(ring); val lsd = max(sigOf(ring, sky), sd)
        if (v <= sky + 4f * lsd) continue
        var cnt = 0; var sum = 0f
        for (k in 0 until 16 step 2) {
          val dx = dir[k]; val dy = dir[k + 1]
          for (r in 1..maxR.toInt()) {
            val ny = y + dy * r; val nx = x + dx * r
            if (ny < 0 || ny >= h || nx < 0 || nx >= w) break
            if (a[ny * w + nx] <= sky + 2f * lsd) { sum += r; cnt++; break } } }
        if (cnt < 6) continue
        val r = 1.6f * sum / cnt                       // a little past the visible core
        if (r >= 2f) out += Blob(x, y, min(r, maxR * 1.5f)) } }
    Progress.at(.5f, "Stars found: ${out.size}")
    return out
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

  // the sky under each disc is interpolated from a smoothed ring around it, so
  // nebulosity keeps its brightness variations instead of being flattened
  fun remove(m: Img, layer: File? = null): Img {
    val blobs = detect(m).sortedByDescending { it.r }
    if (layer != null) writeLayer(m, blobs, layer)
    val w = m.w; val h = m.h
    for ((n, b) in blobs.withIndex()) {
      Progress.at(.5f + .5f * n / max(1, blobs.size), "Removing stars")
      val edge = b.r + 2f
      val rMax = (edge + 2).toInt()
      for (plane in m.p) {
        val ring = ringSamples(m, b, plane, edge + 3f)
        val smooth = FloatArray(24) { k ->
          val t = floatArrayOf(ring[(k + 23) % 24], ring[k], ring[(k + 1) % 24]); t.sort(); t[1] }
        for (dy in -rMax..rMax) { val y = b.y + dy; if (y < 0 || y >= h) continue
          for (dx in -rMax..rMax) { val x = b.x + dx; if (x < 0 || x >= w) continue
            val d = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (d > edge + 2) continue
            val i = y * w + x
            val t = ((d - edge) / 2f).coerceIn(0f, 1f)  // 0 in the core, 1 at the rim
            val an = atan2(dy.toDouble(), dx.toDouble())
            val an2 = if (an < 0) an + 2 * PI else an
            val pos = (an2 * 12 / PI).toFloat()
            val k0 = min(23, pos.toInt()); val fr = pos - k0
            val bg = smooth[k0] * (1f - fr) + smooth[(k0 + 1) % 24] * fr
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
