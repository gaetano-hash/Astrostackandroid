package app.astro
import java.io.*
import kotlin.math.*

// Star removal in the spirit of StarXterminator: stars are looked for on a
// high-pass image (the plane minus a large box blur), so the nebulosity is gone
// before the threshold and even the small stars inside it are found; the sky
// under each disc is then rebuilt by harmonic inpainting anchored to a ring of
// boundary samples that is cleaned of other stars and smoothed around the
// circle, so the patch follows the nebulosity gradient instead of stamping a
// flat disc with wedges
object Stars {
  class Blob(val x: Int, val y: Int, val r: Float)

  private fun medOf(a: FloatArray): Float { val t = a.copyOf(); t.sort(); val n = t.size
    return if (n % 2 == 0) (t[n / 2 - 1] + t[n / 2]) / 2 else t[n / 2] }
  private fun sigOf(a: FloatArray, med: Float): Float { val t = FloatArray(a.size) { abs(a[it] - med) }
    t.sort(); val n = t.size; val s = if (n % 2 == 0) (t[n / 2 - 1] + t[n / 2]) / 2 else t[n / 2]
    return 1.4826f * s }

  // separable box blur with running sums, edges clamped
  private fun boxBlur(a: FloatArray, w: Int, h: Int, rad: Int): FloatArray {
    val n = 2 * rad + 1
    val t = FloatArray(a.size)
    for (y in 0 until h) { val row = y * w
      var s = 0f
      for (k in -rad..rad) s += a[row + k.coerceIn(0, w - 1)]
      for (x in 0 until w) { t[row + x] = s / n
        s += a[row + (x + rad + 1).coerceIn(0, w - 1)] - a[row + (x - rad).coerceIn(0, w - 1)] } }
    val o = FloatArray(a.size)
    for (x in 0 until w) { var s = 0f
      for (k in -rad..rad) s += t[k.coerceIn(0, h - 1) * w + x]
      for (y in 0 until h) { o[y * w + x] = s / n
        s += t[(y + rad + 1).coerceIn(0, h - 1) * w + x] - t[(y - rad).coerceIn(0, h - 1) * w + x] } }
    return o }

  fun detect(m: Img): List<Blob> {
    val a = m.p[if (m.p.size > 1) 1 else 0]
    val w = m.w; val h = m.h
    val maxR = min(32f, max(4f, min(w, h) / 50f))
    // high pass: stars stand out and nebulosity smooth at this scale vanishes,
    // so the threshold no longer fights the nebulosity texture
    val blur = boxBlur(a, w, h, maxR.toInt().coerceAtLeast(2))
    val hp = FloatArray(a.size) { a[it] - blur[it] }
    val noise = max(1e-6f, sigma(hp, median(hp)))
    val th = 4.5f * noise
    val out = ArrayList<Blob>()
    val dir = intArrayOf(1, 0, -1, 0, 0, 1, 0, -1, 1, 1, 1, -1, -1, 1, -1, -1)
    val skyR = maxR * 1.5f + 4f
    val sky = FloatArray(24)
    for (y in 8 until h - 8) {
      if (y % 64 == 0) Progress.at(0.5f * y / h, "Finding stars")
      for (x in 8 until w - 8) {
        val j = y * w + x; val v = hp[j]
        if (v <= th) continue
        var peak = true
        for (dy in -1..1) for (dx in -1..1) { val u = hp[j + dy * w + dx]
          if (u > v || (u == v && j + dy * w + dx < j)) peak = false }
        if (!peak) continue
        // the star must fall back to the noise in most directions: ridges and
        // nebular filaments stay high along their own direction and are kept
        var cnt = 0; var sum = 0f
        for (k in 0 until 16 step 2) { val dx = dir[k]; val dy = dir[k + 1]
          for (r in 1..maxR.toInt()) {
            val ny = y + dy * r; val nx = x + dx * r
            if (ny < 0 || ny >= h || nx < 0 || nx >= w) break
            if (hp[ny * w + nx] <= 2.5f * noise) { sum += r; cnt++; break } } }
        if (cnt < 6) continue
        val hpR = 1.6f * sum / cnt
        // radius on the original plane: walk out to the local sky; stars sitting
        // on bright nebulosity never reach it and keep the high-pass radius
        for (k in 0 until 24) { val an = k * PI / 12
          val sx = (x + skyR * cos(an)).roundToInt().coerceIn(0, w - 1)
          val sy = (y + skyR * sin(an)).roundToInt().coerceIn(0, h - 1)
          sky[k] = a[sy * w + sx] }
        val skyMed = medOf(sky); val lsd = max(sigOf(sky, skyMed), noise)
        var cnt2 = 0; var sum2 = 0f
        for (k in 0 until 16 step 2) { val dx = dir[k]; val dy = dir[k + 1]
          for (r in 1..(maxR * 1.5f).toInt()) {
            val ny = y + dy * r; val nx = x + dx * r
            if (ny < 0 || ny >= h || nx < 0 || nx >= w) break
            if (a[ny * w + nx] <= skyMed + 2f * lsd) { sum2 += r; cnt2++; break } } }
        var r = (if (cnt2 >= 6) 1.35f * sum2 / cnt2 else hpR).coerceIn(1.2f, maxR * 1.5f)
        // the visible wing: a median over 16 azimuthal samples is about four times
        // quieter than single pixels, so it follows the glow around the core that
        // the single pixel walk cuts off too early; that leftover glow was the thin
        // bright ring around each patch. It stops as soon as the ring median rises
        // again, so a nebulosity edge behind the star cannot inflate the disc
        val ring = FloatArray(16); var prev = Float.MAX_VALUE
        for (s in 1..(maxR * 2f).toInt()) {
          for (k in 0 until 16) { val an = 2.0 * PI * k / 16
            val sx = (x + s * cos(an)).roundToInt().coerceIn(0, w - 1)
            val sy = (y + s * sin(an)).roundToInt().coerceIn(0, h - 1)
            ring[k] = a[sy * w + sx] }
          val med = medOf(ring)
          if (med <= skyMed + lsd || med > prev + 0.5f * lsd) break
          prev = med; r = max(r, (s + 2).toFloat()) }
        out += Blob(x, y, r.coerceIn(1.2f, maxR * 2f)) } }
    Progress.at(.5f, "Stars found: ${out.size}")
    return out }

  // original pixels under the discs with their mask value, so Restore stars can
  // put the stars back after further edits; only the disc pixels are stored
  fun writeLayer(m: Img, blobs: List<Blob>, f: File) {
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

  // the sky under each disc is rebuilt by harmonic inpainting: the boundary is
  // sampled on three rings, cleaned of samples inside other stars and of
  // outliers above the local scatter, smoothed around the circle, and the
  // interior relaxes to the smoothest surface matching it
  fun remove(m: Img, layer: File? = null): Int {
    val blobs = detect(m).sortedByDescending { it.r }
    if (layer != null) writeLayer(m, blobs, layer)
    return erase(m, blobs) }

  // harmonic inpainting sky rebuild for the given discs, public so the neural
  // star removal can save its layer and fall back here when the model is missing
  fun erase(m: Img, blobs: List<Blob>): Int {
    if (blobs.isEmpty()) return 0
    val w = m.w; val h = m.h
    // blob grid: the boundary samples of a star must skip the discs of the others
    val cell = (blobs.maxOf { it.r } * 2f + 12f).toInt().coerceAtLeast(16)
    val grid = HashMap<Long, ArrayList<Int>>()
    for ((i, b) in blobs.withIndex())
      grid.getOrPut((b.x / cell).toLong() * 0x100000L + (b.y / cell).toLong()) { ArrayList() }.add(i)
    fun inside(x: Int, y: Int, self: Int): Boolean {
      val cx = (x / cell).toLong(); val cy = (y / cell).toLong()
      for (dy in -1L..1L) for (dx in -1L..1L) {
        val l = grid[(cx + dx) * 0x100000L + cy + dy] ?: continue
        for (i in l) { if (i == self) continue; val b = blobs[i]
          if (hypot((x - b.x).toDouble(), (y - b.y).toDouble()) < b.r + 4f) return true } }
      return false }
    for ((n, b) in blobs.withIndex()) {
      if (n % 16 == 0) Progress.at(.5f + .5f * n / blobs.size, "Removing stars")
      val edge = b.r + 2f
      val rB = edge + 2f
      val na = max(24, (6.2832f * rB / 2f).toInt())      // one sample about every 2 px of arc
      val cosA = FloatArray(na) { k -> cos(2.0 * PI * k / na).toFloat() }
      val sinA = FloatArray(na) { k -> sin(2.0 * PI * k / na).toFloat() }
      val bad = IntArray(na)                              // bit q: ring q blocked by another star
      for (k in 0 until na) for (q in 0..2) {
        val rr = rB + 2f * q
        val sx = (b.x + rr * cosA[k]).roundToInt().coerceIn(0, w - 1)
        val sy = (b.y + rr * sinA[k]).roundToInt().coerceIn(0, h - 1)
        if (inside(sx, sy, n)) bad[k] = bad[k] or (1 shl q) }
      val box = (edge + 2f).toInt()
      val x0 = (b.x - box).coerceAtLeast(0); val x1 = (b.x + box).coerceAtMost(w - 1)
      val y0 = (b.y - box).coerceAtLeast(0); val y1 = (b.y + box).coerceAtMost(h - 1)
      if (x1 - x0 < 4 || y1 - y0 < 4) continue
      val pw = x1 - x0 + 1; val ph = y1 - y0 + 1
      for (plane in m.p) {
        val raw = FloatArray(na) { Float.NaN }
        val buf = FloatArray(3)
        for (k in 0 until na) { var cnt = 0
          for (q in 0..2) { if (bad[k] and (1 shl q) != 0) continue
            val rr = rB + 2f * q
            val sx = (b.x + rr * cosA[k]).roundToInt().coerceIn(0, w - 1)
            val sy = (b.y + rr * sinA[k]).roundToInt().coerceIn(0, h - 1)
            buf[cnt++] = plane[sy * w + sx] }
          if (cnt > 0) raw[k] = medOf(buf.copyOf(cnt)) }
        val vals = FloatArray(na); var nv = 0
        for (k in 0 until na) if (!raw[k].isNaN()) vals[nv++] = raw[k]
        if (nv == 0) continue
        if (nv >= 8) {   // drop angles contaminated by halos or missed stars
          val skyB = medOf(vals.copyOf(nv)); val sdB = max(1e-6f, sigOf(vals.copyOf(nv), skyB))
          for (k in 0 until na) if (!raw[k].isNaN() && raw[k] > skyB + 2.5f * sdB) raw[k] = Float.NaN }
        // fill the dropped angles from their neighbours, then smooth around the
        // circle: no wedges even where samples were removed
        for (k in 0 until na) if (raw[k].isNaN()) {
          var l = -1; var rr = -1
          var q = k - 1; while (q >= 0 && raw[q].isNaN()) q--
          if (q >= 0) l = q
          q = k + 1; while (q < na && raw[q].isNaN()) q++
          if (q < na) rr = q
          raw[k] = when { l >= 0 && rr >= 0 -> (raw[l] + raw[rr]) / 2
            rr >= 0 -> raw[rr]; l >= 0 -> raw[l]; else -> vals[0] } }
        fun smooth(src: FloatArray): FloatArray { val o = FloatArray(na)
          val k2 = floatArrayOf(1f, 4f, 6f, 4f, 1f)
          for (q in 0 until na) { var s = 0f
            for (d in -2..2) s += k2[d + 2] * src[(q + d + na) % na]
            o[q] = s / 16f }
          return o }
        val bnd = smooth(smooth(raw))
        fun bndAt(an: Double): Float { val pos = an / (2 * PI) * na
          val k0 = ((floor(pos).toInt()) % na + na) % na; val fr = (pos - floor(pos)).toFloat()
          return bnd[k0] * (1f - fr) + bnd[(k0 + 1) % na] * fr }
        // harmonic inpainting: the interior relaxes to the smoothest surface
        // that matches the cleaned boundary
        val patch = FloatArray(pw * ph); val interior = BooleanArray(pw * ph)
        for (yy in y0..y1) { val row = (yy - y0) * pw
          for (xx in x0..x1) { val dx = xx - b.x; val dy = yy - b.y
            val q = row + (xx - x0)
            patch[q] = bndAt(atan2(dy.toDouble(), dx.toDouble()))
            if (hypot(dx.toDouble(), dy.toDouble()) <= edge - 2f) interior[q] = true } }
        val iters = min(60, (4f * edge).toInt().coerceAtLeast(8))
        repeat(iters) {
          for (yy in y0..y1) { val row = (yy - y0) * pw
            for (xx in x0..x1) { val q = row + (xx - x0)
              if (!interior[q]) continue
              val l = patch[if (xx > x0) q - 1 else q]
              val rr = patch[if (xx < x1) q + 1 else q]
              val u = patch[if (yy > y0) q - pw else q]
              val d2 = patch[if (yy < y1) q + pw else q]
              patch[q] = (l + rr + u + d2) / 4f } } }
        // write back, feathered over the last 4 px so the seam is invisible
        for (yy in y0..y1) for (xx in x0..x1) {
          val d = hypot((xx - b.x).toDouble(), (yy - b.y).toDouble()).toFloat()
          if (d > edge + 2f) continue
          val q = (yy - y0) * pw + (xx - x0); val i = yy * w + xx
          if (d <= edge - 2f) plane[i] = patch[q]
          else { val t = ((d - (edge - 2f)) / 4f).coerceIn(0f, 1f)
            plane[i] = patch[q] * (1f - t) + plane[i] * t } } } }
    return blobs.size }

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
    return m }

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
    return out }
}
