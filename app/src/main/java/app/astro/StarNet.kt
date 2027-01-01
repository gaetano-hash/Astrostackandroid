package app.astro
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import kotlin.math.*

// neural star removal with the nox network (StarNet-like, MIT licence, code and
// trained weights by Christopher Harvey, github.com/charvey2718/nox), converted
// to ONNX by the Polaris astro controller project. Tiled exactly the way Polaris
// runs it: 512 px tiles with a 256 px stride, so each tile carries 128 px of
// context per edge and only its inner 256 px is kept; NHWC [1,512,512,3] float
// tensors in the [-1,1] domain (feed 2x-1, read (y+1)/2); and a per-channel MTF
// autostretch into the trained domain (black point at median - 3 MAD, midtone
// for a 15% background, the GraXpert recipe) whose inverse maps the starless
// output back to the source range, so linear stacks work directly. A mono image
// is fed to all three channels and the outputs are averaged back.
object StarNet {
  private const val TILE = 512
  private const val STRIDE = 256
  private const val MARGIN = (TILE - STRIDE) / 2

  private fun mtf(x: Float, m: Float): Float {
    if (x <= 0f) return 0f; if (x >= 1f) return 1f
    if (m <= 0f) return 1f; if (m >= 1f) return 0f
    return ((m - 1f) * x) / ((2f * m - 1f) * x - m) }

  fun available(ctx: Context): Boolean = try { ctx.assets.open("starnet.onnx").close(); true } catch (e: Throwable) { false }

  // the model is copied out of the apk assets once and kept in the cache
  private fun model(ctx: Context): File? {
    val f = File(ctx.cacheDir, "starnet.onnx")
    if (f.exists() && f.length() > 100000000L) return f
    try { ctx.assets.open("starnet.onnx").use { i -> FileOutputStream(f).use { o -> i.copyTo(o) } } }
    catch (e: Throwable) { f.delete(); return null }
    return f }

  // false when the runtime or the model is missing: the caller falls back
  // to the classical algorithm
  fun remove(m: Img, ctx: Context): Boolean {
    if (m.p.size != 1 && m.p.size != 3) return false
    val f = model(ctx) ?: return false
    val env = try { OrtEnvironment.getEnvironment() } catch (e: Throwable) { return false }
    val session = try { env.createSession(f.absolutePath, OrtSession.SessionOptions()) } catch (e: Throwable) { return false }
    session.use { s ->
      val inputName = s.inputNames.iterator().next()
      val w = m.w; val h = m.h; val c = m.p.size
      val sh = FloatArray(c); val scl = FloatArray(c); val mid = FloatArray(c)
      for (k in 0 until c) { val a = m.p[k]; val med = median(a)
        val mad = sigma(a, med) / 1.4826f
        val s0 = max(0f, med - 3f * mad); sh[k] = s0; scl[k] = 1f / max(1e-6f, 1f - s0)
        mid[k] = mtf(((med - s0) * scl[k]).coerceIn(0f, 1f), 0.15f).coerceIn(0.001f, 0.999f) }
      fun stretch(v: Float, k: Int) = mtf(((v - sh[k]) * scl[k]).coerceIn(0f, 1f), mid[k])
      fun unstretch(sv: Float, k: Int): Float {
        val x = mtf(sv.coerceIn(0f, 1f), 1f - mid[k])
        return (sh[k] + x * (1f - sh[k])).coerceIn(0f, 1f) }
      val itw = (w + STRIDE - 1) / STRIDE; val ith = (h + STRIDE - 1) / STRIDE
      val offX = (itw * STRIDE + 2 * MARGIN - w) / 2; val offY = (ith * STRIDE + 2 * MARGIN - h) / 2
      val data = FloatArray(TILE * TILE * 3); val out = FloatArray(TILE * TILE * 3)
      var done = 0
      for (ty in 0 until ith) for (tx in 0 until itw) {
        Progress.at(done.toFloat() / (itw * ith), "Starless")
        val sx = tx * STRIDE; val sy = ty * STRIDE
        for (y in 0 until TILE) {
          val ry = (sy + y - offY).coerceIn(0, h - 1); val row = ry * w; val base = y * TILE * 3
          for (x in 0 until TILE) {
            val rx = (sx + x - offX).coerceIn(0, w - 1); val b = base + x * 3
            if (c == 3) { data[b] = 2f * stretch(m.p[0][row + rx], 0) - 1f
              data[b + 1] = 2f * stretch(m.p[1][row + rx], 1) - 1f
              data[b + 2] = 2f * stretch(m.p[2][row + rx], 2) - 1f }
            else { val v = 2f * stretch(m.p[0][row + rx], 0) - 1f
              data[b] = v; data[b + 1] = v; data[b + 2] = v } } }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, TILE.toLong(), TILE.toLong(), 3)).use { t ->
          s.run(mapOf(inputName to t)).use { r ->
            (r.get(0) as OnnxTensor).floatBuffer.get(out) } }
        for (y in 0 until STRIDE) { val rawY = sy + MARGIN + y - offY
          if (rawY < 0 || rawY >= h) continue
          for (x in 0 until STRIDE) { val rawX = sx + MARGIN + x - offX
            if (rawX < 0 || rawX >= w) continue
            val i3 = ((MARGIN + y) * TILE + MARGIN + x) * 3
            if (c == 3) for (k in 0 until 3) m.p[k][rawY * w + rawX] = unstretch(0.5f * out[i3 + k] + 0.5f, k)
            else { val sv = (out[i3] + out[i3 + 1] + out[i3 + 2]) / 3f
              m.p[0][rawY * w + rawX] = unstretch(0.5f * sv + 0.5f, 0) } } }
        done++ }
      Progress.at(1f, "Starless") }
    return true }
}
