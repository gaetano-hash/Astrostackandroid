package app.astro
import kotlin.math.*

class Cat(val ra: Double, val dec: Double, val bt: Double, val vt: Double)

object Astrometry {
  private val mirrors = listOf("vizier.cds.unistra.fr", "vizier.cfa.harvard.edu", "vizier.nao.ac.jp")
  private fun get(url: String) = java.net.URL(url).openConnection().run { connectTimeout = 15000; readTimeout = 45000; getInputStream().bufferedReader().readText() }
  // tries each server in turn and says why each one failed
  private fun <T : Any> first(what: String, urls: List<String>, parse: (String) -> T?): T {
    val errors = ArrayList<String>()
    for (u in urls) { val host = java.net.URL(u).host
      Progress.at(.05f, "$what: $host")
      try { val text = get(u); parse(text)?.let { return it }
        errors += "$host: " + (text.lines().firstOrNull { it.contains("error", true) }?.take(80) ?: "no data") }
      catch (e: Exception) { errors += "$host: ${e.message}" } }
    error("$what failed. " + errors.joinToString("; ")) }
  // object name through the offline Messier list, then CDS Sesame, or "ra dec" in degrees
  fun locate(name: String): Pair<Double, Double> {
    Messier.find(name)?.let { return it }
    val t = name.trim().split(Regex("[ ,]+"))
    if (t.size == 2) { val a = t[0].toDoubleOrNull(); val b = t[1].toDoubleOrNull(); if (a != null && b != null) return a to b }
    val q = "/nph-sesame/-oI/SNV?" + java.net.URLEncoder.encode(name.trim(), "UTF-8")
    return first("Name lookup", listOf("https://vizier.cfa.harvard.edu/viz-bin$q", "https://cds.unistra.fr/cgi-bin$q")) { text ->
      text.lines().firstOrNull { it.startsWith("%J ") }?.split(Regex("\\s+"))?.let { it[1].toDouble() to it[2].toDouble() } } }
  // Tycho-2, from the same servers as Siril: CDS through TAP, then the VizieR mirrors
  fun catalog(ra: Double, dec: Double, radius: Double): List<Cat> {
    val lim = (11.5 + ln(3000 / (PI * radius * radius) / 50) / ln(2.8)).coerceIn(7.0, 13.0)
    val tap = "https://tapvizier.u-strasbg.fr/TAPVizieR/tap/sync?REQUEST=doQuery&LANG=ADQL&FORMAT=csv&QUERY=SELECT+RAmdeg,DEmdeg,BTmag,VTmag" +
      "+FROM+%22I/259/tyc2%22+WHERE+CONTAINS(POINT('ICRS',RAmdeg,DEmdeg),CIRCLE('ICRS',$ra,$dec,$radius))=1+AND+VTmag%3C%3D$lim"
    // the mirrors first (IDIA is known to answer), Strasbourg last
    val asu = listOf("vizier.idia.ac.za", "vizier.cfa.harvard.edu", "vizier.nao.ac.jp", "vizier.china-vo.org").map {
      "https://$it/viz-bin/asu-tsv?-source=I/259/tyc2&-c.ra=$ra&-c.dec=$dec&-c.rd=$radius&-out.max=unlimited&VTmag=%3C$lim" }
    return first("Catalogue", asu + tap) { parse(it).ifEmpty { null } } }
  // TSV or CSV table, columns found by their names
  fun parse(text: String): List<Cat> {
    var cols: List<Int>? = null
    return text.lines().mapNotNull { l ->
      if (l.startsWith("#")) return@mapNotNull null
      val f = l.split('\t', ',').map { it.trim().trim('"') }
      val c = cols ?: run {
        fun find(vararg n: String) = f.indexOfFirst { it in n }
        val at = listOf(find("RA(ICRS)", "RAmdeg", "_RAJ2000"), find("DE(ICRS)", "DEmdeg", "_DEJ2000"), find("BTmag"), find("VTmag"))
        if (at.all { it >= 0 }) cols = at
        return@mapNotNull null }
      val v = c.mapNotNull { f.getOrNull(it)?.toDoubleOrNull() }
      if (v.size == 4) Cat(v[0], v[1], v[2], v[3]) else null }.sortedBy { it.vt } }

  // stars ranked by flux above their own surroundings, so nebulae do not count
  fun detect(m: Img): List<Star> {
    val g = m.p[1]; val med = median(g); val sd = sigma(g, med); val w = m.w
    return Register.stars(m, 6000).mapNotNull { s -> val x = s.x.roundToInt(); val y = s.y.roundToInt()
      if (x < 12 || y < 12 || x >= w - 12 || y >= m.h - 12) return@mapNotNull null
      val bg = median(FloatArray(16) { val a = it * PI / 8; g[(y + (10 * sin(a)).roundToInt()) * w + x + (10 * cos(a)).roundToInt()] })
      if (g[y * w + x] - bg < 5 * sd) return@mapNotNull null
      var f = 0f; for (dy in -5..5) for (dx in -5..5) f += max(0f, g[(y + dy) * w + x + dx] - bg)
      Star(s.x, s.y, f) }.sortedByDescending { it.f }
  }

  class Solution(val pairs: List<Pair<Cat, Star>>, val ra: Double, val dec: Double, val scale: Double)

  private fun lsq(rows: List<DoubleArray>, v: List<Double>): DoubleArray {
    val e = Array(3) { DoubleArray(4) }
    for ((t, y) in rows.zip(v)) for (r in 0..2) { for (c in 0..2) e[r][c] += t[r] * t[c]; e[r][3] += t[r] * y }
    for (c in 0..2) for (r in 0..2) if (r != c) { val f = e[r][c] / e[c][c]; for (k in c..3) e[r][k] -= f * e[c][k] }
    return DoubleArray(3) { e[it][3] / e[it][it] } }

  // focal length in mm, pixel size in micrometres; both may be 15 % off
  fun solve(stars: List<Star>, w: Int, h: Int, cat: List<Cat>, ra: Double, dec: Double, focal: Double, pixel: Double): Solution {
    val f = focal * 1000 / pixel; val d0 = Math.toRadians(dec); val half = hypot(w.toDouble(), h.toDouble()) / 2
    var attempt = 0; var best: Solution? = null; var most = 0
    // skip = how many of the brightest to leave out: saturated stars and nebula knots are badly ranked
    for (skip in listOf(0, 15)) for (area in listOf(.7, 1.0, .45)) for (flip in listOf(-1, 1)) {
      Progress.at(.35f + .035f * attempt++, "Matching stars, try $attempt of 12")
      val proj = cat.mapNotNull { c -> val d = Math.toRadians(c.dec); val a = Math.toRadians(c.ra - ra)
        val k = sin(d0) * sin(d) + cos(d0) * cos(d) * cos(a); if (k < .5) null else
        c to Star(w / 2 + f * cos(d) * sin(a) / k, h / 2 + flip * f * (cos(d0) * sin(d) - sin(d0) * cos(d) * cos(a)) / k, (-c.vt).toFloat()) }
      val near = proj.filter { hypot(it.second.x - w / 2, it.second.y - h / 2) < half * area }.drop(skip).take(30).map { it.second }
      val t = Register.match(near, stars.drop(skip).take(30), .15, 30, w * .005, 8) ?: continue
      // refine with an affine fit on many stars
      var x = doubleArrayOf(t.a, -t.b, t.tx); var y = doubleArrayOf(t.b, t.a, t.ty); var pairs = emptyList<Triple<Cat, Star, Star>>()
      for (tol in listOf(.006, .003, .002, .002)) {
        pairs = proj.take(1500).mapNotNull { (c, s) -> val u = x[0] * s.x + x[1] * s.y + x[2]; val v = y[0] * s.x + y[1] * s.y + y[2]
          if (u < 0 || v < 0 || u >= w || v >= h) null else
          stars.take(1500).minByOrNull { hypot(it.x - u, it.y - v) }?.takeIf { hypot(it.x - u, it.y - v) < tol * w }?.let { Triple(c, s, it) } }
          // one catalogue star per detected star, the closest one
          .groupBy { it.third }.values.map { g -> g.minByOrNull { (_, s, d) -> hypot(x[0] * s.x + x[1] * s.y + x[2] - d.x, y[0] * s.x + y[1] * s.y + y[2] - d.y) }!! }
        if (pairs.size < 10) break
        val rows = pairs.map { doubleArrayOf(it.second.x, it.second.y, 1.0) }
        x = lsq(rows, pairs.map { it.third.x }); y = lsq(rows, pairs.map { it.third.y }) }
      most = max(most, pairs.size)
      // chance coincidences give a dozen matches, a true solution many more
      val need = min(30, max(12, min(stars.size, cat.size) / 3))
      if (pairs.size < need || pairs.size <= (best?.pairs?.size ?: 0)) continue
      val det = x[0] * y[1] - x[1] * y[0]; val du = w / 2 - x[2]; val dv = h / 2 - y[2]
      val xi = ((y[1] * du - x[1] * dv) / det - w / 2) / f; val eta = flip * ((x[0] * dv - y[0] * du) / det - h / 2) / f
      val q = cos(d0) - eta * sin(d0)
      best = Solution(pairs.map { it.first to it.third }, (ra + Math.toDegrees(atan2(xi, q)) + 360) % 360,
        Math.toDegrees(atan2(sin(d0) + eta * cos(d0), hypot(xi, q))), 206265 / f / sqrt(abs(det)))
      if (pairs.size >= 100) return best
    }
    return best ?: error("No plate solution (best try: $most matches, ${stars.size} stars found, ${cat.size} in catalogue): check object, focal length and pixel size")
  }
}

object Pcc {
  // linear sRGB of a black body with the temperature of a star of colour B-V
  fun expected(bv: Double): DoubleArray {
    val t = 4600 * (1 / (.92 * bv + 1.7) + 1 / (.92 * bv + .62))
    val x = if (t <= 4000) -.2661239e9 / t.pow(3) - .2343589e6 / (t * t) + .8776956e3 / t + .179910
      else -3.0258469e9 / t.pow(3) + 2.1070379e6 / (t * t) + .2226347e3 / t + .240390
    val y = if (t <= 4000) -.9549476 * x.pow(3) - 1.37418593 * x * x + 2.09137015 * x - .16748867
      else 3.081758 * x.pow(3) - 5.8733867 * x * x + 3.75112997 * x - .37001483
    val cx = x / y; val cz = (1 - x - y) / y
    return doubleArrayOf(3.2406 * cx - 1.5372 - .4986 * cz, -.9689 * cx + 1.8758 + .0415 * cz, .0557 * cx - .204 + 1.057 * cz) }

  // scales R and B to match catalogue star colours, then neutralises the sky; returns the number of stars used
  fun calibrate(m: Img, pairs: List<Pair<Cat, Star>>): Int {
    val w = m.w; val r = max(3, w / 1000); val out = r + 7
    val top = m.p.map { a -> var t = 0f; for (v in a) if (v > t) t = v; t }
    val kr = ArrayList<Float>(); val kb = ArrayList<Float>()
    var edge = 0; var clipped = 0; var faint = 0
    for ((c, s) in pairs) { val x = s.x.roundToInt(); val y = s.y.roundToInt()
      if (x < out || y < out || x >= w - out || y >= m.h - out) { edge++; continue }
      var saturated = false
      val flux = m.p.mapIndexed { k, a -> val ring = ArrayList<Float>()
        for (dy in -out..out) for (dx in -out..out) if (dx * dx + dy * dy in (r + 3) * (r + 3)..out * out) ring += a[(y + dy) * w + x + dx]
        ring.sort(); val bg = ring[ring.size / 2]; var f = 0.0
        for (dy in -r..r) for (dx in -r..r) if (dx * dx + dy * dy <= r * r) { val v = a[(y + dy) * w + x + dx]; if (v > .92f * top[k]) saturated = true; f += v - bg }
        f }
      if (saturated) { clipped++; continue }
      if (flux.any { it <= 0 }) { faint++; continue }
      val e = expected((.85 * (c.bt - c.vt)).coerceIn(-.4, 2.0))
      kr += (e[0] / e[1] / (flux[0] / flux[1])).toFloat(); kb += (e[2] / e[1] / (flux[2] / flux[1])).toFloat() }
    require(kr.size >= 8) { "Only ${kr.size} usable stars for colour calibration (matched ${pairs.size}: $clipped saturated, $faint without flux, $edge at the edge)" }
    kr.sort(); kb.sort()
    for (i in m.p[0].indices) { m.p[0][i] *= kr[kr.size / 2]; m.p[2][i] *= kb[kb.size / 2] }
    val sky = m.p.map { median(it) }; val mean = sky.average().toFloat()
    for (c in 0..2) for (i in m.p[c].indices) m.p[c][i] += mean - sky[c]
    return kr.size
  }
}
