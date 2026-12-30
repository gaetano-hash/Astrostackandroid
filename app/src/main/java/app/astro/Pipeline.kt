package app.astro
import java.io.*
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import kotlin.math.*

object Progress { @Volatile var sink: (Float, String) -> Unit = { _, _ -> }; fun at(f: Float, s: String) = sink(f, s) }

// planar float files, so that only what is being processed sits in memory
object Disk {
  fun write(r: RandomAccessFile, off: Long, a: FloatArray, from: Int, len: Int) {
    val b = ByteBuffer.allocate(1 shl 18); var i = 0; r.seek(off * 4)
    while (i < len) { val n = min(len - i, 1 shl 16); b.clear(); b.asFloatBuffer().put(a, from + i, n); r.write(b.array(), 0, n * 4); i += n } }
  fun read(r: RandomAccessFile, off: Long, a: FloatArray, len: Int = a.size) {
    val b = ByteBuffer.allocate(1 shl 18); var i = 0; r.seek(off * 4)
    while (i < len) { val n = min(len - i, 1 shl 16); r.readFully(b.array(), 0, n * 4); b.clear(); b.asFloatBuffer().get(a, i, n); i += n } }
  fun save(m: Img, f: File) = RandomAccessFile(f, "rw").use { r -> r.setLength(0)
    m.p.forEachIndexed { c, a -> write(r, c.toLong() * a.size, a, 0, a.size) } }
  fun plane(f: File, c: Int, n: Int) = FloatArray(n).also { a -> RandomAccessFile(f, "r").use { read(it, c.toLong() * n, a) } }
  fun load(f: File, w: Int, h: Int, c: Int) = Img(w, h, Array(c) { plane(f, it, w * h) })
}

class Master(val file: File, val w: Int, val h: Int, val c: Int)
class Size(val w: Int, val h: Int, val c: Int)

object Pipeline {
  fun fits(w: Int, h: Int) = w.toLong() * h * 18 <= Runtime.getRuntime().maxMemory()

  // in place, masters are streamed from disk
  fun calibrate(m: Img, dark: Master?, flat: Master?) {
    for (x in listOfNotNull(dark, flat)) require(x.w == m.w && x.h == m.h && x.c == m.p.size) { "Calibration size mismatch" }
    val k = if (m.cfa != null) 2 else 1; val buf = FloatArray(m.w * 128)
    fun scan(x: Master, c: Int, use: (Int, Float) -> Unit) = RandomAccessFile(x.file, "r").use { r ->
      var i = 0; val n = m.w * m.h
      while (i < n) { val len = min(buf.size, n - i); Disk.read(r, c.toLong() * n + i, buf, len)
        for (j in 0 until len) use(i + j, buf[j]); i += len } }
    for ((c, a) in m.p.withIndex()) {
      if (dark != null) scan(dark, c) { i, v -> a[i] -= v }
      if (flat != null) { val sum = DoubleArray(k * k)
        fun pos(i: Int) = (i / m.w % k) * k + i % m.w % k
        scan(flat, c) { i, v -> sum[pos(i)] += v.toDouble() }
        val mean = FloatArray(k * k) { (sum[it] * k * k / a.size).toFloat() }
        scan(flat, c) { i, v -> a[i] = a[i] * mean[pos(i)] / max(v, 1e-4f) } } }
  }

  private fun gain(m: Img, g: DoubleArray?) { if (g != null && m.p.size == 3) for (c in 0..2) for (i in m.p[c].indices) m.p[c][i] *= g[c].toFloat() }

  // demosaic strip by strip, straight to disk
  fun develop(m: Img, full: Boolean, out: File): Size {
    val pat = m.cfa
    if (pat == null || !full || !fits(m.w, m.h)) {
      val d = if (pat == null) m else Fits.debayer(m, pat); gain(d, m.gain); Disk.save(d, out); return Size(d.w, d.h, d.p.size) }
    val w = m.w; val h = m.h
    RandomAccessFile(out, "rw").use { r -> r.setLength(0)
      for (y0 in 0 until h step 384) { val a = max(0, y0 - 16); val b = min(h, y0 + 400)
        val rgb = Demosaic.rcd(Img(w, b - a, arrayOf(m.p[0].copyOfRange(a * w, b * w))), pat); gain(rgb, m.gain)
        for (c in 0..2) Disk.write(r, (c.toLong() * h + y0) * w, rgb.p[c], (y0 - a) * w, min(384, h - y0) * w) } }
    return Size(w, h, 3)
  }

  // where the last stack spent its time, shown in the status line when it ends
  var timing = ""
  fun stack(count: Int, load: (Int) -> Img, norm: Norm, dark: Master?, flat: Master?, full: Boolean, dir: File): Img {
    val light = norm == Norm.ADDITIVE_SCALING; val files = ArrayList<File>(); val stats = ArrayList<List<Pair<Float, Float>>>()
    var ref = emptyList<Star>(); var size: Size? = null
    var tLoad = 0L; var tStars = 0L; var tMatch = 0L; var tWarp = 0L; var lastMs = 0L; val t0 = System.currentTimeMillis()
    // decoding is single-core (sequential Huffman) while stars and warp use all
    // cores, so the next frame is decoded while the current one is registered:
    // the load phase hides behind the warp phase instead of adding to it
    class Frame(val i: Int, val f: File, val s: Size, val ms: Long)
    fun decode(i: Int): Frame { val fT = System.currentTimeMillis(); val f = File(dir, "f$i.raw")
      val s = load(i).let { m -> if (light) { calibrate(m, dark, flat); develop(m, full, f) } else { Disk.save(m, f); Size(m.w, m.h, m.p.size) } }
      return Frame(i, f, s, System.currentTimeMillis() - fT) }
    val end = Any(); val q = ArrayBlockingQueue<Any>(2); val decided = CountDownLatch(1); var allow = false
    val worker = Thread {
      try { q.put(decode(0))
        decided.await(); if (!allow) return@Thread
        for (i in 1 until count) { if (Thread.currentThread().isInterrupted) return@Thread; q.put(decode(i)) }
        q.put(end) }
      catch (e: InterruptedException) { }
      catch (e: Throwable) { q.clear(); q.offer(e) } }
    fun process(fr: Frame) {
      val i = fr.i; val f = fr.f; val s = fr.s; tLoad += fr.ms; files += f
      Progress.at(i * .7f / count, "Frame " + (i + 1) + "/" + count + (if (lastMs > 0) " · last " + lastMs / 1000.0 + " s" else ""))
      val pT = System.currentTimeMillis()
      val first = size ?: s.also { size = it }
      require(s.w == first.w && s.h == first.h && s.c == first.c) { "Frame sizes differ" }
      if (i == 0) require(dir.usableSpace > f.length() * count) { "Not enough free storage (${f.length() * count shr 20} MB needed)" }
      val n = s.w * s.h
      val gi = if (s.c > 1) 1 else 0
      val level = Array(s.c) { 0f to 0f }
      if (light) {
        // the green plane is read once, for its stats and star detection; the
        // scope of detect() releases it before the warp, which holds two planes
        fun detect(): List<Star> { val g = Disk.plane(f, gi, n)
          val gmed = median(g); level[gi] = gmed to sigma(g, gmed)
          val sT = System.currentTimeMillis()
          val st = Register.stars(Img(s.w, s.h, arrayOf(g)))
          tStars += System.currentTimeMillis() - sT
          return st }
        val st = detect()
        if (i == 0) { require(st.size >= 6) { "Too few stars in first frame" }; ref = st
          for (c in 0 until s.c) if (c != gi) { val a = Disk.plane(f, c, n)
            val med = median(a); level[c] = med to sigma(a, med) } }
        else { val mT = System.currentTimeMillis(); val t = Register.match(ref, st); tMatch += System.currentTimeMillis() - mT
          if (t == null) { files.remove(f); f.delete(); return }
          val wT = System.currentTimeMillis()
          // the other planes are measured on the same read that feeds the warp,
          // so no plane is read from disk twice just to measure it
          RandomAccessFile(f, "rw").use { r -> for (c in 0 until s.c) {
            val a = Disk.plane(f, c, n)
            if (c != gi) { val med = median(a); level[c] = med to sigma(a, med) }
            val wp = Register.warp(Img(s.w, s.h, arrayOf(a)), t).p[0]; Disk.write(r, c.toLong() * n, wp, 0, n) } }
          tWarp += System.currentTimeMillis() - wT } }
      else for (c in 0 until s.c) { val a = Disk.plane(f, c, n)
        val med = median(a); level[c] = med to sigma(a, med) }
      lastMs = System.currentTimeMillis() - pT
      stats += level.toList()
    }
    try {
      if (count == 0) error("No frames")
      worker.start()
      val head = q.take(); if (head is Throwable) throw head
      val fr = head as Frame; process(fr)
      // two planes for the warp plus one for the concurrent decode must fit
      allow = fits(fr.s.w, fr.s.h)
      decided.countDown()
      if (allow) while (true) { val it = q.take()
        if (it === end) break
        if (it is Throwable) throw it
        process(it as Frame) }
      else for (i in 1 until count) process(decode(i))
      val s = size ?: error("No frames")
      val cT = System.currentTimeMillis()
      val img = Stacker.combine(files, stats, s.w, s.h, s.c, norm)
      timing = " · stack " + (System.currentTimeMillis() - t0) / 1000 + " s: load " + tLoad / 1000 + (if (allow) " (overlapped)" else "") + ", stars " + tStars / 1000 + ", match " + tMatch / 1000 + ", warp " + tWarp / 1000 + ", combine " + (System.currentTimeMillis() - cT) / 1000
      return img
    } finally { worker.interrupt(); for (i in 0 until count) File(dir, "f$i.raw").delete() }
  }
}
