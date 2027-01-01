package app.astro
import java.io.*
import kotlin.math.*

class Img(val w: Int, val h: Int, val p: Array<FloatArray>) {
  var cfa: String? = null; var gain: DoubleArray? = null
  // replaces planes one at a time to save memory
  fun map(f: (FloatArray) -> FloatArray): Img { for (i in p.indices) p[i] = f(p[i]); return this }
}
fun median(a: FloatArray): Float { val s = max(1, a.size / 100000)
  val t = FloatArray((a.size + s - 1) / s) { a[it * s] }; t.sort(); return t[t.size / 2] }
fun sigma(a: FloatArray, m: Float): Float { val s = max(1, a.size / 100000)
  return 1.4826f * median(FloatArray((a.size + s - 1) / s) { abs(a[it * s] - m) }) }

// runs f on chunk indices 0..n-1 using all cores; the chunks are small, so on
// big.LITTLE phones the fast cores simply take more of them instead of every
// core waiting for the slowest one with an equal share
internal fun parallel(n: Int, f: (Int) -> Unit) {
  val cores = Runtime.getRuntime().availableProcessors()
  if (cores <= 1 || n <= 0) { for (i in 0 until n) f(i); return }
  val next = java.util.concurrent.atomic.AtomicInteger()
  (0 until cores).map { kotlin.concurrent.thread {
    while (true) { val i = next.getAndIncrement(); if (i >= n) break; f(i) } } }.forEach { it.join() } }

object Fits {
  fun read(input: InputStream): Img {
    val d = DataInputStream(BufferedInputStream(input)); val k = HashMap<String, String>()
    var end = false; val card = ByteArray(80); var n = 0
    while (!end || n % 36 != 0) { d.readFully(card); n++; val s = String(card)
      if (s.startsWith("END ")) end = true
      else if (!end && s[8] == '=') k[s.take(8).trim()] = s.drop(10).substringBefore('/').trim().trim('\'').trim() }
    val w = k["NAXIS1"]!!.toInt(); val h = k["NAXIS2"]!!.toInt(); val c = k["NAXIS3"]?.toInt() ?: 1
    val bits = k["BITPIX"]!!.toInt()
    val zero = k["BZERO"]?.toDouble() ?: 0.0; val scale = k["BSCALE"]?.toDouble() ?: 1.0
    val full = when (bits) { 8 -> 255.0; 16 -> 65535.0; 32 -> 4294967295.0; else -> 1.0 }
    val p = Array(c) { FloatArray(w * h) { val v = when (bits) {
      8 -> d.readUnsignedByte().toDouble(); 16 -> d.readShort().toDouble(); 32 -> d.readInt().toDouble()
      -32 -> d.readFloat().toDouble(); else -> d.readDouble() }
      ((v * scale + zero) / full).toFloat() } }
    if (bits < 0 && p.maxOf { it.maxOrNull()!! } > 10f) p.forEach { a -> for (i in a.indices) a[i] /= 65535f }
    val img = Img(w, h, p); val bayer = k["BAYERPAT"]
    if (c == 1) img.cfa = bayer
    return img
  }
  // superpixel debayer: half resolution, no interpolation
  fun debayer(m: Img, pat: String): Img {
    val w = m.w / 2; val h = m.h / 2; val out = Array(3) { FloatArray(w * h) }
    for (y in 0 until h) for (x in 0 until w) for (q in 0..3) {
      val c = "RGB".indexOf(pat[q]); val v = m.p[0][(2 * y + q / 2) * m.w + 2 * x + q % 2]
      out[c][y * w + x] += if (c == 1) v / 2 else v }
    return Img(w, h, out)
  }
  fun write(m: Img, o: OutputStream, curve: ((Float) -> Float)? = null) {
    val d = DataOutputStream(BufferedOutputStream(o))
    val cards = mutableListOf("SIMPLE" to "T", "BITPIX" to "-32", "NAXIS" to if (m.p.size > 1) "3" else "2",
      "NAXIS1" to "${m.w}", "NAXIS2" to "${m.h}")
    if (m.p.size > 1) cards += "NAXIS3" to "${m.p.size}"
    var head = cards.joinToString("") { "%-8s= %20s".format(it.first, it.second).padEnd(80) } + "END".padEnd(80)
    head = head.padEnd((head.length + 2879) / 2880 * 2880); d.writeBytes(head)
    m.p.forEach { a -> a.forEach { d.writeFloat(if (curve == null) it else curve.invoke(it)) } }
    repeat((2880 - m.w * m.h * m.p.size * 4 % 2880) % 2880) { d.write(0) }; d.flush()
  }
}

object Ops {
  // MTF autostretch, linked channels
  fun stretch(m: Img, target: Float): Img { val f = curve(m, target); for (a in m.p) for (i in a.indices) a[i] = f(a[i]); return m }
  // arcsinh stretch: like MTF it places the sky background at the slider target,
  // but its curve lifts faint nebulosity far more without crushing the shadows
  fun stretchAsinh(m: Img, target: Float): Img { val f = asinhCurve(m, target); for (a in m.p) for (i in a.indices) a[i] = f(a[i]); return m }
  // curve parameters are computed once, so an inverse step uses exactly the same curve
  private fun asinhParams(m: Img, target: Float): DoubleArray {
    val med = m.p.map { median(it) }.average()
    val sd = m.p.map { sigma(it, median(it)) }.average().let { if (it == 0.0) .001 else it }
    val lo = (med - 2.8 * sd).coerceIn(0.0, 1.0)
    val mid = ((med - lo) / (1 - lo)).coerceIn(1e-4, 1.0)
    var a = -7.0; var b = 14.0                       // ln k: the search for the curve slope
    repeat(60) { val k = exp((a + b) / 2)
      if (asinh(k * mid) / asinh(k) > target.toDouble()) b = (a + b) / 2 else a = (a + b) / 2 }
    val k = exp((a + b) / 2)
    return doubleArrayOf(lo, k, asinh(k))
  }
  fun asinhCurve(m: Img, target: Float): (Float) -> Float {
    val p = asinhParams(m, target); val lo = p[0].toFloat(); val k = p[1].toFloat(); val norm = p[2].toFloat()
    return { x -> if (x <= lo) 0f else (asinh(k * (x - lo) / (1 - lo)) / norm).coerceIn(0f, 1f) }
  }
  // inverse arcsinh: brings the background back down after a forward stretch
  fun asinhInverse(m: Img, target: Float): (Float) -> Float {
    val p = asinhParams(m, target); val lo = p[0].toFloat(); val k = p[1].toFloat(); val norm = p[2].toFloat()
    return { y -> if (y <= 0f) 0f else (lo + (1 - lo) * sinh(y * norm) / k).coerceIn(0f, 1f) }
  }
  private fun mtfParams(m: Img, target: Float): FloatArray {
    val med = m.p.map { median(it) }.average().toFloat()
    val sd = m.p.map { sigma(it, median(it)) }.average().toFloat().let { if (it == 0f) .001f else it }
    val lo = (med - 2.8f * sd).coerceIn(0f, 1f)
    fun mtf(x: Float, b: Float) = if (x <= 0f) 0f else if (x >= 1f) 1f else (b - 1) * x / ((2 * b - 1) * x - b)
    val mid = mtf(((med - lo) / (1 - lo)).coerceIn(1e-6f, 1f), target)
    return floatArrayOf(lo, mid)
  }
  fun curve(m: Img, target: Float): (Float) -> Float {
    val p = mtfParams(m, target); val lo = p[0]; val mid = p[1]
    fun mtf(x: Float, b: Float) = if (x <= 0f) 0f else if (x >= 1f) 1f else (b - 1) * x / ((2 * b - 1) * x - b)
    return { x -> mtf((x - lo) / (1 - lo), mid) }
  }
  // inverse MTF, the exact backwards curve for the same parameters
  fun mtfInverse(m: Img, target: Float): (Float) -> Float {
    val p = mtfParams(m, target); val lo = p[0]; val mid = p[1]
    return { y ->
      if (y <= 0f) 0f else if (y >= 1f) 1f else {
        val u = y * mid / (y * (2 * mid - 1) - mid + 1)
        (lo + (1 - lo) * u.coerceIn(0f, 1f)).coerceIn(0f, 1f) } }
  }
  // spot fix: the disk around the tapped point is replaced by the local sky sampled
  // in a ring around it, feathered at the edge and with matching noise
  fun spot(m: Img, cx: Int, cy: Int, frac: Float): Img {
    val r = (minOf(m.w, m.h) * frac).toInt().coerceAtLeast(3)
    val ring = (r * 2.4f).toInt()
    val bg = FloatArray(m.p.size); val sd = FloatArray(m.p.size)
    for (c in m.p.indices) {
      val s = FloatArray(512); var n = 0
      for (k in 0 until 4096) { val a = 2.0 * PI * k / 4096
        val x = (cx + ring * cos(a)).toInt(); val y = (cy + ring * sin(a)).toInt()
        if (x < 0 || y < 0 || x >= m.w || y >= m.h) continue
        if (n < s.size) s[n++] = m.p[c][y * m.w + x] }
      require(n >= 8) { "Move the spot inside the image" }
      bg[c] = median(s.copyOf(n)); sd[c] = sigma(s.copyOf(n), bg[c]) }
    val feather = r * 0.6f
    for (y in cy - r - 1 until cy + r + 2) { if (y < 0 || y >= m.h) continue
      for (x in cx - r - 1 until cx + r + 2) { if (x < 0 || x >= m.w) continue
        val d = Math.hypot((x - cx).toDouble(), (y - cy).toDouble()).toFloat()
        if (d > r) continue
        val w = if (d < r - feather) 1f else ((r - d) / feather).coerceIn(0f, 1f)
        for (c in m.p.indices) { val i = y * m.w + x
          val fill = bg[c] + (kotlin.random.Random.nextFloat() * 2f - 1f) * sd[c]
          m.p[c][i] = m.p[c][i] * (1f - w) + fill * w } } }
    return m }
  // ---- detail tools: one à trous wavelet core ----
  // Siril's wavelet tool and the Snapseed-style presets all live here: each of
  // the five levels' detail goes back multiplied by flat[level] plus a term
  // weighted by the pixel's brightness (shadows, midtones, highlights weights
  // relative to the image's own range); stride 1 runs the full image in strips
  // with a 64 row overlap like denoise (the five levels reach 62 rows),
  // stride > 1 runs whole planes
  private val detKern = floatArrayOf(.0625f, .25f, .375f, .25f, .0625f)
  private fun detBlur(src: FloatArray, w: Int, horiz: Boolean, s: Int) = FloatArray(src.size) { i -> var v = 0f
    val h = src.size / w
    val x = i % w; val y = i / w
    for (n in -2..2) v += detKern[n + 2] * src[if (horiz) y * w + (x + n * s).coerceIn(0, w - 1) else (y + n * s).coerceIn(0, h - 1) * w + x]
    v }
  // the five detail planes plus the residual they leave behind
  private fun atrous(a: FloatArray, w: Int, stride: Int): Array<FloatArray> {
    var cur = a
    val out = Array(6) { FloatArray(a.size) }
    for (level in 0..4) { val s = stride shl level
      val next = detBlur(detBlur(cur, w, true, s), w, false, s)
      for (i in a.indices) out[level][i] = cur[i] - next[i]
      cur = next }
    out[5] = cur
    return out }
  fun detail(m: Img, flat: FloatArray, tone: FloatArray? = null, stride: Int = 1): Img {
    val w = m.w; val h = m.h
    for ((c, a) in m.p.withIndex()) {
      Progress.at(c.toFloat() / m.p.size, "Detail")
      // the tone weights and the clip floor are anchored to the plane's own
      // range: the image is linear, where the sky sits at a few thousandths,
      // so an absolute 0..1 brightness makes every pixel a shadow and the
      // midtones and highlights sliders do nothing; the tonal span comes from
      // the residual of a downscaled copy, because the plane's own top
      // percentiles are star cores, which would push the nebulosity into the
      // shadows too
      val st = max(1, a.size / 100000)
      val smp = FloatArray((a.size + st - 1) / st) { a[it * st] }; smp.sort()
      val med = smp[smp.size / 2]
      val floor = max(med - 2.5f * sigma(a, med), 0f)
      val k = max(1, max(w, h) / 256); val sw = max(1, w / k); val sh = max(1, h / k)
      val sres = atrous(FloatArray(sw * sh) { i -> a[(i / sw) * k * w + (i % sw) * k] }, sw, 1)[5]
      val sst = max(1, sres.size / 100000)
      val ss = FloatArray((sres.size + sst - 1) / sst) { sres[it * sst] }; ss.sort()
      val span = max(ss[(ss.size * 99) / 100] - med, 1e-4f)
      if (stride > 1) { waveGain(a, w, flat, tone, stride, med, span, floor).copyInto(a); continue }
      var tail = FloatArray(0)
      for (y0 in 0 until h step 256) {
        Progress.at((c + y0.toFloat() / h) / m.p.size, "Detail")
        val above = tail.size / w; val rows = min(256, h - y0); val end = min(h, y0 + 320)
        val tile = FloatArray((above + end - y0) * w); tail.copyInto(tile); a.copyInto(tile, above * w, y0 * w, end * w)
        val res = waveGain(tile, w, flat, tone, 1, med, span, floor)
        tail = a.copyOfRange(max(0, y0 + rows - 64) * w, (y0 + rows) * w)
        res.copyInto(a, y0 * w, above * w, (above + rows) * w) } }
    return m }

  private fun waveGain(a: FloatArray, w: Int, flat: FloatArray, tone: FloatArray?, stride: Int,
                       med: Float, span: Float, floor: Float): FloatArray {
    val lv = atrous(a, w, stride); val res = lv[5]
    val out = FloatArray(a.size)
    val sS = tone?.get(0) ?: 0f; val sM = tone?.get(1) ?: 0f; val sH = tone?.get(2) ?: 0f
    for (i in a.indices) {
      // the pixel's brightness relative to the image's own range, 0 at the sky
      val r = ((a[i] - med) / span).coerceIn(0f, 1f)
      val wS = (1f - r) * (1f - r); val wH = r * r
      val add = sS * wS + sM * (1f - wS - wH) + sH * wH
      var v = res[i]
      for (l in 0..4) v += (flat[l] + add) * lv[l][i]
      // amplifying noise on the linear image digs dips under the display's
      // black point, which shows as a field of black dots: nothing goes below
      // the floor, and a pixel that was already below it keeps its original
      // value, so 100% stays a true no-op
      out[i] = max(v, min(a[i], floor)) }
    return out }

  // Snapseed's Ambience: local contrast in every scale weighted towards the
  // shadows, plus a touch of saturation; the shadow lift of the original is
  // gone: on the linear image the autostretch re-anchors the sky, so the lift
  // only flattened the nebulosity into it
  fun ambience(m: Img, s: Float, stride: Int = 1): Img {
    detail(m, floatArrayOf(1f + .9f * s, 1f + .7f * s, 1f + .5f * s, 1f + .3f * s, 1f + .15f * s),
      floatArrayOf(.6f * s, .3f * s, 0f), stride)
    if (m.p.size == 3) { val p0 = m.p[0]; val p1 = m.p[1]; val p2 = m.p[2]; val k = 1f + .5f * s
      for (i in p0.indices) {
        val l = (p0[i] + p1[i] + p2[i]) / 3f
        p0[i] = (l + (p0[i] - l) * k).coerceIn(0f, 1f)
        p1[i] = (l + (p1[i] - l) * k).coerceIn(0f, 1f)
        p2[i] = (l + (p2[i] - l) * k).coerceIn(0f, 1f) } }
    return m }
  // crop to a rectangle
  fun crop(m: Img, x0: Int, y0: Int, x1: Int, y1: Int): Img {
    val w = x1 - x0; val h = y1 - y0
    require(w >= 8 && h >= 8) { "Crop area too small" }
    val out = Array(m.p.size) { c -> FloatArray(w * h) }
    for (c in m.p.indices) for (y in 0 until h) for (x in 0 until w) out[c][y * w + x] = m.p[c][(y0 + y) * m.w + x0 + x]
    return Img(w, h, out) }
  // 2x2 binning: average of each block, quarter size, about double SNR per pixel
  fun bin(m: Img, k: Int = 2): Img {
    val w = m.w / k; val h = m.h / k
    val out = Array(m.p.size) { c -> FloatArray(w * h) }
    for (c in m.p.indices) for (y in 0 until h) for (x in 0 until w) {
      var s = 0f
      for (j in 0 until k) for (i in 0 until k) s += m.p[c][(y * k + j) * m.w + x * k + i]
      out[c][y * w + x] = s / (k * k) }
    return Img(w, h, out) }
  // sky fit: polynomial (degree 1 or 2) or radial basis functions (degree 3, on a
  // denser grid); bright samples are rejected repeatedly, protected areas are never sampled
  fun background(m: Img, degree: Int = 1, skip: (Float, Float) -> Boolean = { _, _ -> false }): Img {
    val b = max(4, min(25, min(m.w, m.h) / 20)); val terms = if (degree == 1) 3 else 6
    val gx = if (degree == 3) 36 else 24; val gy = if (degree == 3) 24 else 16
    val at = ArrayList<IntArray>(); val cell = ArrayList<Int>()
    for (j in 0 until gy) for (i in 0 until gx) { val x = i * (m.w - b) / (gx - 1); val y = j * (m.h - b) / (gy - 1)
      if (!skip((x + b / 2f) / m.w, (y + b / 2f) / m.h)) { at += intArrayOf(x, y); cell += j * gx + i } }
    require(at.size >= 4 * terms) { "Protected area too large" }
    fun basis(x: Int, y: Int) = (x.toDouble() / m.w - .5).let { u -> (y.toDouble() / m.h - .5).let { v -> doubleArrayOf(1.0, u, v, u * u, u * v, v * v) } }
    // sample every colour first, then reject bright samples once on the channel
    // average: all colours keep the same samples, so the fitted surfaces differ
    // only in level and never in shape (differently kept samples per colour made
    // the RBF fit differently shaped surfaces, and subtracting those left the
    // large colour patches in the sky)
    val all = Array(m.p.size) { c -> FloatArray(at.size) { k -> val (x0, y0) = at[k]
      median(FloatArray(b * b) { m.p[c][(y0 + it / b) * m.w + x0 + it % b] }) } }
    val avg = FloatArray(at.size) { k -> var s = 0f; for (c in all.indices) s += all[c][k]; s / all.size }
    var keep = avg.indices.toList()
    fun polyfit(v: FloatArray): DoubleArray {
      val e = Array(terms) { DoubleArray(terms + 1) }
      for (k in keep) { val t = basis(at[k][0] + b / 2, at[k][1] + b / 2)
        for (r in 0 until terms) { for (n in 0 until terms) e[r][n] += t[r] * t[n]; e[r][terms] += t[r] * v[k] } }
      for (n in 0 until terms) for (r in 0 until terms) if (r != n) { val f = e[r][n] / e[n][n]; for (z in n..terms) e[r][z] -= f * e[n][z] }
      return DoubleArray(terms) { e[it][terms] / e[it][it] } }
    repeat(6) {
      val q = polyfit(avg)
      val res = FloatArray(avg.size) { k -> val t = basis(at[k][0] + b / 2, at[k][1] + b / 2)
        var v = 0.0; for (r in 0 until terms) v += q[r] * t[r]; avg[k] - v.toFloat() }
      val mid = median(res); val sd = sigma(res, mid)
      val next = avg.indices.filter { res[it] <= mid + 2 * sd && res[it] >= mid - 3 * sd }
      if (next.size >= 3 * terms) keep = next }
    // smooth the kept samples over the sample grid: the RBF follows its samples
    // almost exactly, so any sample to sample scatter (faint texture, unresolved
    // stars) came back as a quilt of dimples as wide as the RBF radius; one 3x3
    // pass over the grid removes the scatter and keeps the real gradients
    val ofCell = IntArray(gx * gy) { -1 }
    for (k in at.indices) ofCell[cell[k]] = k
    val inK = BooleanArray(at.size); for (k in keep) inK[k] = true
    val kern = intArrayOf(1, 2, 1)
    fun smoothed(v: FloatArray): FloatArray { val o = v.copyOf()
      for (k in keep) { val ci = cell[k] % gx; val cj = cell[k] / gx
        var s = 0f; var wt = 0f
        for (dj in -1..1) for (di in -1..1) { val jj = cj + dj; val ii = ci + di
          if (jj < 0 || jj >= gy || ii < 0 || ii >= gx) continue
          val q = ofCell[jj * gx + ii]; if (q < 0 || !inK[q]) continue
          val wq = (kern[di + 1] * kern[dj + 1]).toFloat()
          s += wq * v[q]; wt += wq }
        if (wt > 0f) o[k] = s / wt }
      return o }
    var sky = 0f  // one common sky level for all colours = neutral background
    for ((c, a) in m.p.withIndex()) {
      Progress.at(c.toFloat() / m.p.size, "Fitting sky")
      val vals = smoothed(all[c])
      val level = median(FloatArray(keep.size) { vals[keep[it]] })
      if (degree == 3) {
        // radial basis functions on the common kept samples, multiquadric with
        // constant and linear terms like Siril's RBF; evaluated on a coarse grid, bilinear per pixel
        val n = keep.size
        val cu = DoubleArray(n); val cv = DoubleArray(n)
        for (k in 0 until n) { cu[k] = (at[keep[k]][0] + b / 2).toDouble() / m.w - .5; cv[k] = (at[keep[k]][1] + b / 2).toDouble() / m.h - .5 }
        // stiffer basis (epsilon 3x the sample spacing of the denser grid) plus
        // a small ridge: the surface stays smooth instead of following the noise
        // of the samples, like Siril's RBF smoothing parameter
        fun phi(dx: Double, dy: Double) = sqrt(dx * dx + dy * dy + .00694)
        val g = Array(n + 3) { r -> DoubleArray(n + 3) { k ->
          if (r < n && k < n) phi(cu[r] - cu[k], cv[r] - cv[k]) + (if (r == k) 1e-3 else 0.0)
          else if (r < n) if (k == n) 1.0 else if (k == n + 1) cu[r] else cv[r]
          else if (k < n) if (r == n) 1.0 else if (r == n + 1) cu[k] else cv[k]
          else 0.0 } }
        val rhs = DoubleArray(n + 3)
        for (i in 0 until n) rhs[i] = vals[keep[i]].toDouble()
        for (col in 0 until n + 3) {
          var piv = col
          for (r in col + 1 until n + 3) if (abs(g[r][col]) > abs(g[piv][col])) piv = r
          if (abs(g[piv][col]) < 1e-12) continue
          if (piv != col) { val t = g[piv]; g[piv] = g[col]; g[col] = t; val tr = rhs[piv]; rhs[piv] = rhs[col]; rhs[col] = tr }
          for (r in col + 1 until n + 3) { if (g[r][col] == 0.0) continue
            val f = g[r][col] / g[col][col]
            for (z in col until n + 3) g[r][z] -= f * g[col][z]
            rhs[r] -= f * rhs[col] } }
        val w = DoubleArray(n + 3)
        for (r in n + 2 downTo 0) { var s = rhs[r]
          for (z in r + 1 until n + 3) s -= g[r][z] * w[z]
          w[r] = if (abs(g[r][r]) > 1e-12) s / g[r][r] else 0.0 }
        val gw = 128; val gh = 128; val grid = FloatArray(gw * gh)
        for (gy in 0 until gh) for (gx in 0 until gw) { val uu = (gx + .5) / gw - .5; val vv = (gy + .5) / gh - .5
          var s = w[n] + w[n + 1] * uu + w[n + 2] * vv; for (i in 0 until n) s += w[i] * phi(uu - cu[i], vv - cv[i])
          grid[gy * gw + gx] = s.toFloat() }
        for (y in 0 until m.h) { val fy = (y + .5f) / m.h * (gh - 1); val y0 = fy.toInt().coerceIn(0, gh - 2); val ty = fy - y0
          for (x in 0 until m.w) { val fx = (x + .5f) / m.w * (gw - 1); val x0 = fx.toInt().coerceIn(0, gw - 2); val tx = fx - x0
            val v00 = grid[y0 * gw + x0]; val v10 = grid[y0 * gw + x0 + 1]
            val v01 = grid[(y0 + 1) * gw + x0]; val v11 = grid[(y0 + 1) * gw + x0 + 1]
            a[y * m.w + x] -= (v00 * (1 - tx) + v10 * tx) * (1 - ty) + (v01 * (1 - tx) + v11 * tx) * ty } } }
      else { val q = polyfit(vals)
        for (y in 0 until m.h) for (x in 0 until m.w) { val t = basis(x, y)
          var v = 0.0; for (k in 0 until terms) v += q[k] * t[k]; a[y * m.w + x] -= v.toFloat() } }
      sky += level / m.p.size
    }
    for (a in m.p) for (i in a.indices) a[i] += sky
    return m
  }
  // SCNR average neutral, as in Siril
  fun removeGreen(m: Img): Img { if (m.p.size == 3) for (i in m.p[1].indices) m.p[1][i] = min(m.p[1][i], (m.p[0][i] + m.p[2][i]) / 2); return m }
  // a trous wavelet on one tile; measure = only fill in the thresholds
  private fun wave(a: FloatArray, w: Int, th: FloatArray, measure: Boolean): FloatArray {
    val h = a.size / w; var cur = a; val out = FloatArray(a.size)
    val kern = floatArrayOf(.0625f, .25f, .375f, .25f, .0625f)
    for (level in 0..4) { val s = 1 shl level
      fun blur(src: FloatArray, horiz: Boolean) = FloatArray(src.size) { i -> var v = 0f
        val x = i % w; val y = i / w
        for (n in -2..2) v += kern[n + 2] * src[if (horiz) y * w + (x + n * s).coerceIn(0, w - 1) else (y + n * s).coerceIn(0, h - 1) * w + x]
        v }
      val next = blur(blur(cur, true), false)
      // non-negative garrote: noise below the threshold goes to zero, strong
      // coefficients (star cores, edges) pass through almost untouched
      for (i in out.indices) { val det = cur[i] - next[i]; val ad = abs(det)
        if (ad > th[level]) out[i] += sign(det) * (ad - th[level] * th[level] / ad) }
      if (measure) th[level] = 2f / s * sigma(FloatArray(a.size) { cur[it] - next[it] }, 0f)
      cur = next }
    for (i in out.indices) out[i] += cur[i]
    return out
  }
  // strips with a 64 row overlap keep memory low; strength scales the thresholds,
  // five levels reach the grain scales without eating star cores and edges
  // (the overlap is 64 because the five wavelet levels reach 62 rows in total)
  fun denoise(m: Img, strength: Float = 1f): Img {
    val w = m.w; val h = m.h
    for ((c, a) in m.p.withIndex()) {
      val cw = min(w, 1024); val ch = min(h, 1024); val th = FloatArray(5)
      wave(FloatArray(cw * ch) { a[((h - ch) / 2 + it / cw) * w + (w - cw) / 2 + it % cw] }, cw, th, true)
      for (i in th.indices) th[i] *= strength
      var tail = FloatArray(0)
      for (y0 in 0 until h step 256) {
        Progress.at((c + y0.toFloat() / h) / m.p.size, "Denoising")
        val above = tail.size / w; val rows = min(256, h - y0); val end = min(h, y0 + 320)
        val tile = FloatArray((above + end - y0) * w); tail.copyInto(tile); a.copyInto(tile, above * w, y0 * w, end * w)
        val res = wave(tile, w, th, false)
        tail = a.copyOfRange(max(0, y0 + rows - 64) * w, (y0 + rows) * w)
        res.copyInto(a, y0 * w, above * w, (above + rows) * w) } }
    return m
  }

  // guided filter, self-guided: a second denoiser; it flattens grain in the sky
  // and inside nebulosity while star cores and edges stay sharp; strips keep memory low
  // and overlap 2r rows, because the output reaches two box radii into the input
  fun guided(m: Img, strength: Float = 1f): Img {
    val w = m.w; val h = m.h; val r = 4
    val eps = (0.012f * strength) * (0.012f * strength)
    for ((c, a) in m.p.withIndex()) {
      for (y0 in 0 until h step 256) {
        Progress.at((c + y0.toFloat() / h) / m.p.size, "Smoothing")
        val yA = max(0, y0 - 2 * r); val yB = min(h, y0 + 256 + 2 * r); val rows = yB - yA
        val n = rows * w
        val I = FloatArray(n) { a[(yA + it / w) * w + it % w] }
        fun hbox(src: FloatArray): FloatArray { val out = FloatArray(n); val pre = FloatArray(w + 1)
          for (y in 0 until rows) { pre[0] = 0f
            for (x in 0 until w) pre[x + 1] = pre[x] + src[y * w + x]
            for (x in 0 until w) { val lo = max(0, x - r); val hi = min(w, x + r + 1)
              out[y * w + x] = (pre[hi] - pre[lo]) / (hi - lo) } }
          return out }
        fun vbox(src: FloatArray): FloatArray { val out = FloatArray(n)
          for (x in 0 until w) { var s = 0f
            for (y in 0 until rows) {
              if (y == 0) { for (k in -r..r) s += src[max(0, min(rows - 1, k)) * w + x] }
              else { s += src[min(rows - 1, y + r) * w + x] - src[max(0, y - r - 1) * w + x] }
              out[y * w + x] = s / (min(rows - 1, y + r) - max(0, y - r) + 1) } }
          return out }
        val mI = vbox(hbox(I))
        val mII = vbox(hbox(FloatArray(n) { I[it] * I[it] }))
        val A = FloatArray(n); val B = FloatArray(n)
        for (i in 0 until n) { val v = mII[i] - mI[i] * mI[i]; A[i] = v / (v + eps); B[i] = mI[i] * (1f - A[i]) }
        val mA = vbox(hbox(A)); val mB = vbox(hbox(B))
        for (i in 0 until n) I[i] = mA[i] * I[i] + mB[i]
        val rowsOut = min(256, h - y0)
        I.copyInto(a, y0 * w, (y0 - yA) * w, (y0 - yA + rowsOut) * w) } }
    return m
  }

  // salt-and-pepper filter: a pixel much darker than all eight of its
  // neighbours is a cold pixel or a dark-subtraction residual, and a much
  // brighter one is a hot pixel or a cosmic ray hit; both are replaced by the
  // neighbour median; the image is linear, where the sky sits at a few
  // thousandths, so the thresholds are relative to the local noise and never
  // absolute: a pixel darker than the darkest neighbour by k MADs, or darker
  // than 15% of it, is a defect full stop; bright outliers only fire when the
  // neighbourhood is flat sky at the image's own background level, so star
  // cores and nebulosity are never touched; strength lowers k (1x: 6, 3x: 2)
  fun despeckle(m: Img, strength: Float = 1f): Img {
    val w = m.w; val h = m.h; val k = 6f / strength
    for ((c, a) in m.p.withIndex()) {
      val gMed = median(a); val gSig = sigma(a, gMed)
      val nb = FloatArray(8); val dv = FloatArray(8)
      for (y0 in 0 until h step 256) {
        Progress.at((c + y0.toFloat() / h) / m.p.size, "Despeckle")
        val yA = max(0, y0 - 1); val yB = min(h, y0 + 257); val rows = yB - yA
        val yEnd = min(h, y0 + 256)
        val t = FloatArray(rows * w) { a[(yA + it / w) * w + it % w] }
        val out = FloatArray((yEnd - y0) * w)
        for (y in y0 until yEnd) {
          val ty = y - yA
          val r0 = (if (ty > 0) ty - 1 else 0) * w; val r1 = ty * w; val r2 = min(rows - 1, ty + 1) * w
          for (x in 0 until w) {
            val xm = if (x > 0) x - 1 else 0; val xp = if (x < w - 1) x + 1 else w - 1
            nb[0] = t[r0 + xm]; nb[1] = t[r0 + x]; nb[2] = t[r0 + xp]
            nb[3] = t[r1 + xm]; nb[4] = t[r1 + xp]
            nb[5] = t[r2 + xm]; nb[6] = t[r2 + x]; nb[7] = t[r2 + xp]
            for (q in 1..7) { val v = nb[q]; var j = q - 1
              while (j >= 0 && nb[j] > v) { nb[j + 1] = nb[j]; j-- }
              nb[j + 1] = v }
            val med = (nb[3] + nb[4]) / 2f; val lo = nb[0]; val hi = nb[7]
            for (q in 0..7) dv[q] = abs(nb[q] - med)
            for (q in 1..7) { val v = dv[q]; var j = q - 1
              while (j >= 0 && dv[j] > v) { dv[j + 1] = dv[j]; j-- }
              dv[j + 1] = v }
            val thr = max(k * (dv[3] + dv[4]) / 2f, 1e-4f)
            val v = t[r1 + x]
            out[(y - y0) * w + x] = when {
              v < lo - thr || (lo > 0f && v < .15f * lo) -> med
              v > hi + thr && med < gMed + 5f * gSig -> med
              else -> v } } }
        out.copyInto(a, y0 * w) } }
    return m }
}

class Star(val x: Double, val y: Double, val f: Float)
// similarity transform, reference -> frame: u = a*x - b*y + tx, v = b*x + a*y + ty
class Xf(val a: Double, val b: Double, val tx: Double, val ty: Double) {
  fun x(x: Double, y: Double) = a * x - b * y + tx
  fun y(x: Double, y: Double) = b * x + a * y + ty
}

object Register {
  fun stars(m: Img, max: Int = 40): List<Star> {
    val a = m.p[if (m.p.size > 1) 1 else 0]; val med = median(a); val th = med + 5 * sigma(a, med)
    // contiguous row bands with work stealing: fast cores take more bands, and
    // each band streams its own rows instead of striding over the whole plane
    val bands = maxOf(1, Runtime.getRuntime().availableProcessors() * 4)
    val parts = Array(bands) { ArrayList<Star>() }
    parallel(bands) { b -> val out = parts[b]
      val yLo = 5 + (m.h - 10) * b / bands; val yHi = 5 + (m.h - 10) * (b + 1) / bands
      for (y in yLo until yHi) for (x in 5 until m.w - 5) {
        val j0 = y * m.w + x; val v = a[j0]; if (v <= th || v < a[j0 - 1] || v < a[j0 + 1] || v < a[j0 - m.w] || v < a[j0 + m.w]) continue
        var peak = true; var sx = 0.0; var sy = 0.0; var s = 0.0; var lit = 0
        for (dy in -4..4) for (dx in -4..4) { val j = (y + dy) * m.w + x + dx; val u = a[j]
          if (u > v || (u == v && j < y * m.w + x)) peak = false
          val f = max(0f, u - med); sx += f * dx; sy += f * dy; s += f; if (u > th) lit++ }
        if (peak && lit >= 5 && round(a, m.w, j0, med, th) >= .35) out += Star(x + sx / s, y + sy / s, s.toFloat()) } }
    return parts.flatMap { it }.sortedByDescending { it.f }.take(max)
  }
  // minor / major axis of the pixels above threshold: 1 = round, near 0 = streak or cosmic ray
  private fun round(a: FloatArray, w: Int, centre: Int, med: Float, th: Float): Double {
    var n = 0.0; var x = 0.0; var y = 0.0; var xx = 0.0; var yy = 0.0; var xy = 0.0
    for (dy in -4..4) for (dx in -4..4) { val u = a[centre + dy * w + dx]; if (u <= th) continue
      val f = (u - med).toDouble(); n += f; x += f * dx; y += f * dy; xx += f * dx * dx; yy += f * dy * dy; xy += f * dx * dy }
    x /= n; y /= n; xx = xx / n - x * x; yy = yy / n - y * y; xy = xy / n - x * y
    val mid = (xx + yy) / 2; val d = hypot((xx - yy) / 2, xy)
    return if (mid + d <= 0) 0.0 else sqrt(max(0.0, mid - d) / (mid + d))
  }
  private class Tri(val v: List<Star>, val r1: Double, val r2: Double)
  private fun tris(s: List<Star>, m: Int): List<Tri> {
    val t = ArrayList<Tri>(); val n = min(s.size, m)
    for (i in 0 until n) for (j in i + 1 until n) for (k in j + 1 until n) {
      val p = listOf(s[i], s[j], s[k])
      // each vertex paired with its opposite side, longest first
      val e = (0..2).map { q -> val u = p[(q + 1) % 3]; val w = p[(q + 2) % 3]; p[q] to hypot(u.x - w.x, u.y - w.y) }
        .sortedByDescending { it.second }
      if (e[2].second > 10) t += Tri(e.map { it.first }, e[1].second / e[0].second, e[2].second / e[0].second) }
    return t
  }
  private fun fit(p: List<Pair<Star, Star>>): Xf {
    val x = p.sumOf { it.first.x } / p.size; val y = p.sumOf { it.first.y } / p.size
    val u = p.sumOf { it.second.x } / p.size; val v = p.sumOf { it.second.y } / p.size
    var a = 0.0; var b = 0.0; var d = 0.0
    for ((r, f) in p) { val dx = r.x - x; val dy = r.y - y; val du = f.x - u; val dv = f.y - v
      a += dx * du + dy * dv; b += dx * dv - dy * du; d += dx * dx + dy * dy }
    a /= d; b /= d; return Xf(a, b, u - a * x + b * y, v - b * x - a * y)
  }
  fun match(ref: List<Star>, frm: List<Star>, tol: Double = .02, n: Int = 20, hit: Double = 2.5, need: Int = 6): Xf? {
    var best = emptyList<Pair<Star, Star>>(); val ft = tris(frm, n).sortedBy { it.r1 }; val keys = DoubleArray(ft.size) { ft[it].r1 }
    // the frame stars go into cells of side hit, so the hit test looks only at
    // the 3x3 neighbourhood instead of scanning the whole star list for every
    // reference star of every candidate triangle pair
    val cells = HashMap<Long, ArrayList<Star>>()
    for (s in frm) cells.getOrPut((s.x / hit).toLong() * 0x100000L + (s.y / hit).toLong()) { ArrayList() }.add(s)
    fun hit1(ux: Double, uy: Double): Star? { var b: Star? = null; var bd = hit * hit
      val cx = (ux / hit).toLong(); val cy = (uy / hit).toLong()
      for (dy in -1L..1L) for (dx in -1L..1L) { val l = cells[(cx + dx) * 0x100000L + cy + dy] ?: continue
        for (s in l) { val d = (s.x - ux) * (s.x - ux) + (s.y - uy) * (s.y - uy)
          if (d < bd) { bd = d; b = s } } }
      return b }
    for (r in tris(ref, n)) {
      var k = keys.binarySearch(r.r1 - .004).let { if (it < 0) -it - 1 else it }
      while (k < ft.size && keys[k] <= r.r1 + .004) { val f = ft[k++]
      if (abs(r.r2 - f.r2) > .004) continue
      val t = fit(r.v.zip(f.v)); if (abs(hypot(t.a, t.b) - 1) > tol) continue
      val hits = ref.mapNotNull { s -> val ux = t.x(s.x, s.y); val uy = t.y(s.x, s.y)
        hit1(ux, uy)?.let { s to it } }
      if (hits.size > best.size) best = hits
      if (best.size >= min(ref.size, frm.size) * .7 && best.size >= 8) return fit(best) } }
    return if (best.size >= need) fit(best) else null
  }
  // bilinear resample; each thread gets a contiguous block of pixels so reads
  // and writes stream through cache, and the affine transform advances by fixed
  // steps per pixel and per row instead of being recomputed for every pixel
  fun warp(m: Img, t: Xf): Img {
    val w = m.w; val h = m.h
    val total = w * h; val chunks = maxOf(1, Runtime.getRuntime().availableProcessors() * 4); val step = (total + chunks - 1) / chunks
    for (c in m.p.indices) { val a = m.p[c]; val out = FloatArray(a.size)
      parallel(chunks) { ch -> val lo = ch * step; val hi = minOf(total, lo + step)
        var i = lo; var y = lo / w; var x = lo - y * w
        var u = t.x(x.toDouble(), y.toDouble()); var v = t.y(x.toDouble(), y.toDouble())
        while (i < hi) {
          val x0 = floor(u).toInt(); val y0 = floor(v).toInt()
          out[i] = if (x0 < 0 || y0 < 0 || x0 >= w - 1 || y0 >= h - 1) Float.NaN else {
            val fx = (u - x0).toFloat(); val fy = (v - y0).toFloat(); val j = y0 * w + x0
            (a[j] * (1 - fx) + a[j + 1] * fx) * (1 - fy) + (a[j + w] * (1 - fx) + a[j + w + 1] * fx) * fy }
          i++
          if (x == w - 1) { x = 0; y++; u = t.x(0.0, y.toDouble()); v = t.y(0.0, y.toDouble()) }
          else { x++; u += t.a; v += t.b } } }
      m.p[c] = out }
    return m }
}

// Parts below follow Siril (GPL-3.0-or-later): normalization.c, rejection_float.c
enum class Norm { NONE, MULTIPLICATIVE, ADDITIVE_SCALING }
// frames are cached on disk and combined strip by strip to save RAM
object Stacker {
  fun save(m: Img, f: File) = Disk.save(m, f)
  // location and scale of each channel, measured before registration
  fun stats(m: Img) = m.p.map { a -> val med = median(a); med to sigma(a, med) }
  private fun sd(a: FloatArray, n: Int): Float { var s = 0.0; var q = 0.0
    for (i in 0 until n) { s += a[i]; q += a[i].toDouble() * a[i] }
    return sqrt(max(0.0, (q - s * s / n) / (n - 1))).toFloat() }
  // winsorized sigma clipping, then mean
  private fun reject(v: FloatArray, count: Int, w: FloatArray): Float {
    var n = count
    while (n > 3) {
      if (n > 32) v.sort(0, n)
      else for (q in 1 until n) { val x = v[q]; var j = q - 1
        while (j >= 0 && v[j] > x) { v[j + 1] = v[j]; j-- }
        v[j + 1] = x }
      val med = (v[(n - 1) / 2] + v[n / 2]) / 2
      v.copyInto(w, 0, 0, n); var s = sd(w, n); var it = 0
      do { val s0 = s; for (i in 0 until n) w[i] = w[i].coerceIn(med - 1.5f * s, med + 1.5f * s)
        s = 1.134f * sd(w, n) } while (abs(s - s0) > s0 * .0005f && ++it < 50)
      var kept = 0; var rejected = 0
      for (i in 0 until n) if (n - rejected > 4 && abs(v[i] - med) > 3 * s) rejected++ else v[kept++] = v[i]
      if (kept == n) break
      n = kept }
    var sum = 0f; for (i in 0 until n) sum += v[i]; return sum / n
  }
  fun combine(files: List<File>, st: List<List<Pair<Float, Float>>>, w: Int, h: Int, c: Int, norm: Norm): Img {
    val out = Array(c) { FloatArray(w * h) }; val src = files.map { RandomAccessFile(it, "r") }
    val cores = Runtime.getRuntime().availableProcessors()
    for (ch in 0 until c) {
      val ref = st[0][ch]
      val gain = FloatArray(files.size) { val (loc, sc) = st[it][ch]; when (norm) {
        Norm.NONE -> 1f
        Norm.MULTIPLICATIVE -> if (loc == 0f) 1f else ref.first / loc
        Norm.ADDITIVE_SCALING -> if (sc == 0f || ref.second == 0f) 1f else ref.second / sc } }
      val off = FloatArray(files.size) { if (norm == Norm.ADDITIVE_SCALING) gain[it] * st[it][ch].first - ref.first else 0f }
      for (y0 in 0 until h step 32) {
        val rows = min(32, h - y0)
        Progress.at(.7f + .3f * (ch * h + y0) / (c * h), "Combining ${files.size} frames")
        val strips = src.map { f -> val b = ByteArray(rows * w * 4); f.seek((ch.toLong() * h + y0) * w * 4); f.readFully(b)
          java.nio.ByteBuffer.wrap(b).asFloatBuffer() }
        val total = rows * w; val chunks = cores * 4
        parallel(chunks) { b -> val lo = total * b / chunks; val hi = total * (b + 1) / chunks; val len = hi - lo
          val v = FloatArray(files.size); val tmp = FloatArray(files.size)
          // one bulk read per frame into a cache-resident block: the per-pixel
          // loop then works on small local arrays instead of scattering one
          // read across every frame's buffer for every single pixel
          val buf = Array(files.size) { k -> val d = strips[k].duplicate(); d.position(lo)
            val a = FloatArray(len); d.get(a, 0, len); a }
          for (i in lo until hi) { val o = i - lo
            var n = 0; for (k in buf.indices) { val x = buf[k][o]; if (!x.isNaN()) v[n++] = x * gain[k] - off[k] }
            if (n > 0) out[ch][y0 * w + i] = reject(v, n, tmp) } }
      }
    }
    src.forEach { it.close() }; return Img(w, h, out)
  }
}
