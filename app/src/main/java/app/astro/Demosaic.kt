package app.astro
import kotlin.math.*

// RCD by Luis Sanz Rodriguez, ported from librtprocess rcd.cc (GPL-3.0-or-later)
object Demosaic {
  private fun rows(lo: Int, hi: Int, f: (Int) -> Unit) {
    val n = Runtime.getRuntime().availableProcessors()
    (0 until n).map { t -> kotlin.concurrent.thread { for (y in lo + t until hi step n) f(y) } }.forEach { it.join() } }

  fun rcd(m: Img, pat: String): Img {
    val w = m.w; val h = m.h; val c = m.p[0]
    for (i in c.indices) if (c[i] < 0f) c[i] = 0f
    fun fc(x: Int, y: Int) = "RGB".indexOf(pat[(y and 1) * 2 + (x and 1)])
    val rgb = Array(3) { FloatArray(w * h) }; val g = rgb[1]
    rows(0, h) { y -> val s = FloatArray(3); val n = IntArray(3)  // simple fill, kept at the borders
      for (x in 0 until w) { s.fill(0f); n.fill(0)
        for (v in max(0, y - 1)..min(h - 1, y + 1)) for (u in max(0, x - 1)..min(w - 1, x + 1)) { val k = fc(u, v); s[k] += c[v * w + u]; n[k]++ }
        for (k in 0..2) rgb[k][y * w + x] = if (k == fc(x, y)) c[y * w + x] else s[k] / max(1, n[k]) } }
    fun hp(i: Int, d: Int): Float { val v = c[i - 3 * d] - c[i - d] - c[i + d] + c[i + 3 * d] - 3 * (c[i - 2 * d] + c[i + 2 * d]) + 6 * c[i]; return v * v }
    fun stat(i: Int, d: Int) = max(1e-10f, hp(i - d, d) + hp(i, d) + hp(i + d, d))
    val vh = FloatArray(w * h) { .5f }
    rows(4, h - 4) { y -> for (x in 4 until w - 4) { val i = y * w + x; val v = stat(i, w); vh[i] = v / (v + stat(i, 1)) } }
    fun disc(a: Float, i: Int, d: FloatArray): Float {
      val n = .25f * (d[i - w - 1] + d[i - w + 1] + d[i + w - 1] + d[i + w + 1])
      return if (abs(.5f - a) < abs(.5f - n)) n else a }
    fun lp(i: Int) = c[i] + .5f * (c[i - w] + c[i + w] + c[i - 1] + c[i + 1]) +
      .25f * (c[i - w - 1] + c[i - w + 1] + c[i + w - 1] + c[i + w + 1])
    val eps = 1e-5f
    // green at red and blue sites
    rows(4, h - 4) { y -> for (x in 4 until w - 4) { if (fc(x, y) == 1) continue
      val i = y * w + x; val l = lp(i)
      fun grad(d: Int, o: Int) = eps + abs(c[i + d] - c[i - d]) + abs(c[i] - c[i + 2 * d]) + abs(c[i + d] - c[i + 3 * d]) + abs(c[i + 2 * d] - c[i + 4 * d])
      fun est(d: Int) = c[i + d] * (l + l) / (eps + l + lp(i + 2 * d))
      val gn = grad(-w, 0); val gs = grad(w, 0); val gw = grad(-1, 0); val ge = grad(1, 0)
      val v = (gs * est(-w) + gn * est(w)) / (gn + gs); val hz = (gw * est(1) + ge * est(-1)) / (ge + gw)
      val a = disc(vh[i], i, vh); g[i] = a * hz + (1 - a) * v } }
    // red at blue, blue at red (diagonals)
    val pq = FloatArray(w * h) { .5f }
    rows(4, h - 4) { y -> for (x in 4 until w - 4) if (fc(x, y) != 1) { val i = y * w + x
      val p = stat(i, w + 1); pq[i] = p / (p + stat(i, w - 1)) } }
    rows(4, h - 4) { y -> for (x in 4 until w - 4) { if (fc(x, y) == 1) continue
      val i = y * w + x; val t = rgb[2 - fc(x, y)]
      fun grad(d: Int) = eps + abs(t[i + d] - t[i - d]) + abs(t[i + d] - t[i + 3 * d]) + abs(g[i] - g[i + 2 * d])
      fun est(d: Int) = t[i + d] - g[i + d]
      val nw = grad(-w - 1); val ne = grad(-w + 1); val sw = grad(w - 1); val se = grad(w + 1)
      val p = (nw * est(w + 1) + se * est(-w - 1)) / (nw + se); val q = (ne * est(w - 1) + sw * est(-w + 1)) / (ne + sw)
      val a = disc(pq[i], i, pq); t[i] = g[i] + a * q + (1 - a) * p } }
    // red and blue at green sites
    rows(4, h - 4) { y -> for (x in 4 until w - 4) { if (fc(x, y) != 1) continue
      val i = y * w + x; val a = disc(vh[i], i, vh)
      for (k in 0..2 step 2) { val t = rgb[k]
        fun grad(d: Int) = eps + abs(g[i] - g[i + 2 * d]) + abs(t[i + d] - t[i - d]) + abs(t[i + d] - t[i + 3 * d])
        fun est(d: Int) = t[i + d] - g[i + d]
        val gn = grad(-w); val gs = grad(w); val gw = grad(-1); val ge = grad(1)
        val v = (gn * est(w) + gs * est(-w)) / (gn + gs); val hz = (ge * est(-1) + gw * est(1)) / (ge + gw)
        t[i] = g[i] + a * hz + (1 - a) * v } } }
    return Img(w, h, rgb)
  }

}
