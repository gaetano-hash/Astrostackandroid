package app.astro
import android.app.Activity
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.*
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
  private var img: Img? = null
  private var dark: Master? = null; private var flat: Master? = null
  private var busy = false; private var full = true; private var note = ""
  private var degree = 1; private var protect = false; private val areas = ArrayList<RectF>(); private var shown: Bitmap? = null
  private var dn = 1; private var dn2 = 1; private var raw = false; private var editing = -1; private var draft: Step? = null
  private lateinit var view: ImageView; private lateinit var status: TextView; private lateinit var progress: ProgressBar
  private lateinit var undoButton: Button; private lateinit var redoButton: Button
  private var starLayer: File? = null
  // stretch is a non-destructive chain of steps applied to the linear image at preview and export
  private class Step(val asinh: Boolean, val target: Float, val inverse: Boolean)
  private val chain = ArrayList<Step>()
  private lateinit var rawButton: Button
  // history: up to depth saved states on disk, undo and redo
  private class Snap(val w: Int, val h: Int, val c: Int)
  private val undoQ = ArrayDeque<Snap>(); private val redoQ = ArrayDeque<Snap>()
  private val depth = 3

  override fun onCreate(s: Bundle?) { super.onCreate(s)
    if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 9)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true }
    status = TextView(this).apply { text = "Open an image or stack lights (memory limit ${Runtime.getRuntime().maxMemory() shr 20} MB)" }
    progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
    view = ImageView(this); var sx = 0f; var sy = 0f
    view.setOnTouchListener { _, e -> val b = shown
      if (!protect || b == null) false else {
        val inv = Matrix(); view.imageMatrix.invert(inv); val p = floatArrayOf(e.x, e.y); inv.mapPoints(p)
        val x = p[0] / b.width; val y = p[1] / b.height
        if (e.action == MotionEvent.ACTION_DOWN) { sx = x; sy = y }
        if (e.action == MotionEvent.ACTION_UP) { areas += RectF(minOf(sx, x), minOf(sy, y), maxOf(sx, x), maxOf(sy, y)); draw() }
        true } }
    val bar = LinearLayout(this)
    fun button(t: String, f: (Button) -> Unit) = Button(this).also { b -> b.text = t; b.setOnClickListener { if (!busy) f(b) }; bar.addView(b) }
    button("Open") { pick(1, false) }
    button("RAW: full") { full = !full; it.text = if (full) "RAW: full" else "RAW: half" }
    button("Darks") { pick(2, true) }
    button("Flats") { pick(3, true) }
    button("Stack lights") { pick(4, true) }
    button("Protect: off") { protect = !protect; it.text = if (protect) "Protect: on" else "Protect: off"; draw() }
      .setOnLongClickListener { areas.clear(); draw(); true }
    button("Sky: plane") { degree = 3 - degree; it.text = if (degree == 1) "Sky: plane" else "Sky: curved" }
    button("Background") { edit("Background") { Ops.background(it, degree) { x, y -> areas.any { r -> r.contains(x, y) } } } }
    button("Solve + color") { askSolve() }
    button("Remove green") { edit("Remove green") { Ops.removeGreen(it) } }
    button("Remove stars") { edit("Remove stars") { m ->
      val f = File(cacheDir, "stars.layer"); Stars.remove(m, f); starLayer = f; m } }
    button("Restore stars") { val f = starLayer
      if (f == null || !f.exists()) say("Remove stars first") else edit("Restore stars") { m -> Stars.restore(m, f) } }
    button("Star mask") { edit("Star mask") { Stars.mask(it) } }
    button("Denoise ${dn}x") { val s = dn; dn = dn % 3 + 1; it.text = "Denoise ${dn}x"; edit("Denoise ${s}x") { Ops.denoise(it, s.toFloat()) } }
    button("Smooth ${dn2}x") { val s = dn2; dn2 = dn2 % 3 + 1; it.text = "Smooth ${dn2}x"; edit("Smooth ${s}x") { Ops.guided(it, s.toFloat()) } }
    button("Stretch") { askStretch() }
    rawButton = button(if (raw) "Raw: on" else "Raw: off") { raw = !raw
      it.text = if (raw) "Raw: on" else "Raw: off"; work("Preview") {} }
    undoButton = Button(this).also { b -> b.text = "Undo"; b.setOnClickListener { if (!busy && undoQ.isNotEmpty()) work("Undo") { undoStep() } }; bar.addView(b) }
    redoButton = Button(this).also { b -> b.text = "Redo"; b.setOnClickListener { if (!busy && redoQ.isNotEmpty()) work("Redo") { redoStep() } }; bar.addView(b) }
    button("Save FITS") { create(5, "result.fit") }
    button("Save TIFF") { create(7, "result.tif") }
    button("Save PNG") { create(6, "result.png") }
    root.addView(status); root.addView(progress, LinearLayout.LayoutParams(-1, -2))
    root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
    root.addView(HorizontalScrollView(this).apply { addView(bar) })
    setContentView(root)
  }
  private fun stretchInfo() = if (chain.isEmpty()) "" else " · stretch " + chain.joinToString(" ") {
    (if (it.inverse) "inv " else "") + (if (it.asinh) "asinh" else "mtf") + " " + (it.target * 100).toInt() }
  // each step moves the background a fraction of what is left towards white (or
  // towards black if inverse), so steps always cumulate instead of overwriting
  private fun chainCurve(m: Img): ((Float) -> Float)? {
    if (raw || chain.isEmpty()) return null
    val s = maxOf(1, maxOf(m.w, m.h) / 256); val w = m.w / s; val h = m.h / s
    val sample = Img(w, h, Array(m.p.size) { c -> FloatArray(w * h) { i -> m.p[c][(i / w) * s * m.w + (i % w) * s] } })
    val funcs = ArrayList<(Float) -> Float>()
    for (st in chain.toList() + listOfNotNull(draft)) {
      val l = sample.p.map { median(it) }.average().toFloat()
      val t = if (st.inverse) l * (1f - st.target) else l + st.target * (1f - l)
      if (t <= 0f || t >= 1f) continue
      val f = if (st.asinh) Ops.asinhCurve(sample, t) else Ops.curve(sample, t)
      funcs += f
      for (a in sample.p) for (i in a.indices) a[i] = f(a[i]) }
    return { x -> var v = x; for (f in funcs) v = f(v); v } }
  // stretch dialog: choose a type, try it live with the slider, save the step only when happy
  private fun askStretch() { if (img == null) return
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val types = listOf("MTF", "asinh", "inv MTF", "inv asinh")
    val spin = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, types).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) } }
    val seek = SeekBar(this).apply { max = 98; progress = 25 }
    val value = TextView(this)
    val steps = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    val del = Button(this).apply { text = "Delete step"; visibility = android.view.View.GONE }
    val syncing = booleanArrayOf(false)
    fun pair(p: Int) = Pair(p == 1 || p == 3, p >= 2)
    fun strength() = seek.progress.coerceAtLeast(2) / 100f
    fun upd() { if (syncing[0]) return
      val (a, inv) = pair(spin.selectedItemPosition)
      if (editing in chain.indices) chain[editing] = Step(a, strength(), inv) else draft = Step(a, strength(), inv)
      value.text = "Strength " + seek.progress + "%"
      work("Preview") {} }
    fun refreshSteps() { steps.removeAllViews()
      for ((i, st) in chain.withIndex()) steps.addView(Button(this).also { b ->
        b.textSize = 10f
        b.text = (if (i == editing) "> " else "") + (i + 1) + " " + (if (st.inverse) "inv " else "") + (if (st.asinh) "asinh" else "MTF") + " " + (st.target * 100).toInt()
        b.setOnClickListener {
          if (editing == i) { editing = -1; del.visibility = android.view.View.GONE; upd() }
          else { editing = i; val s = chain[i]; syncing[0] = true
            spin.setSelection(if (s.inverse) { if (s.asinh) 3 else 2 } else { if (s.asinh) 1 else 0 })
            seek.progress = (s.target * 100).toInt(); syncing[0] = false
            draft = null; del.visibility = android.view.View.VISIBLE }
          refreshSteps(); work("Preview") {} } }) }
    spin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
      override fun onNothingSelected(p: AdapterView<*>?) {}
      override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) { upd() } }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(b: SeekBar, p: Int, u: Boolean) { upd() }
      override fun onStartTrackingTouch(b: SeekBar) {}
      override fun onStopTrackingTouch(b: SeekBar) { upd() } })
    del.setOnClickListener { if (editing in chain.indices) { chain.removeAt(editing); editing = -1; del.visibility = android.view.View.GONE; refreshSteps(); work("Preview") {} } }
    box.addView(TextView(this).apply { text = "Type" }); box.addView(spin)
    box.addView(value); box.addView(seek)
    box.addView(TextView(this).apply { text = "Saved steps (tap to edit)" })
    box.addView(HorizontalScrollView(this).apply { addView(steps) })
    box.addView(del)
    refreshSteps()
    val dlg = android.app.AlertDialog.Builder(this).setTitle("Stretch").setView(box)
      .setPositiveButton("Save") { _, _ ->
        if (editing in chain.indices) editing = -1
        else { val (a, inv) = pair(spin.selectedItemPosition); chain += Step(a, strength(), inv) }
        draft = null }
      .setNegativeButton("Close", null).create()
    dlg.setOnDismissListener { draft = null; editing = -1; work("Preview") {} }
    dlg.show() }
  private fun say(s: String) = runOnUiThread { status.text = s }
  private fun draw() { val b = shown ?: return
    val c = b.copy(Bitmap.Config.ARGB_8888, true)
    if (protect) { val paint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.YELLOW }
      for (r in areas) Canvas(c).drawRect(r.left * c.width, r.top * c.height, r.right * c.width, r.bottom * c.height, paint) }
    view.setImageBitmap(c) }
  private fun pick(code: Int, many: Boolean) = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many), code)
  private fun create(code: Int, name: String) { if (img != null) startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), code) }
  private fun work(name: String, f: () -> Unit) { if (busy) return; busy = true; note = ""; status.text = "$name…"
    progress.progress = 0; window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    Progress.sink = { v, s -> runOnUiThread { if (busy) { val pc = (v * 100).toInt(); progress.progress = pc; status.text = "$name $pc% · $s"
      getSystemService(android.app.NotificationManager::class.java).notify(1, WorkService.note(this, "$name $pc% · $s", pc)) } } }
    startForegroundService(Intent(this, WorkService::class.java))
    thread { try { f(); val b = img?.let { bitmap(it, 2048) }
        runOnUiThread { shown = b; if (b == null) view.setImageDrawable(null) else draw(); progress.progress = 100; status.text = "$name done$note" + stretchInfo()
          rawButton.text = if (raw) "Raw: on" else "Raw: off"
          undoButton.text = "Undo" + if (undoQ.isEmpty()) "" else " (${undoQ.size})"
          redoButton.text = "Redo" + if (redoQ.isEmpty()) "" else " (${redoQ.size})" } }
      catch (e: Throwable) { say("$name failed: ${e.message}") }
      runOnUiThread { busy = false; startService(Intent(this, WorkService::class.java).putExtra("stop", true)); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } } }
  private fun histFile(name: String, i: Int) = File(cacheDir, "hist_$name$i.raw")
  private fun push(name: String, q: ArrayDeque<Snap>) {
    val m = img ?: return
    try {
      histFile(name, depth - 1).delete()
      for (i in depth - 1 downTo 1) { histFile(name, i).delete(); histFile(name, i - 1).renameTo(histFile(name, i)) }
      Disk.save(m, histFile(name, 0))
      q.addFirst(Snap(m.w, m.h, m.p.size))
      if (q.size > depth) q.removeLast()
    } catch (e: Throwable) { q.clear(); for (i in 0 until depth) histFile(name, i).delete() } }
  private fun pop(name: String, q: ArrayDeque<Snap>): Snap? {
    val s = q.removeFirstOrNull() ?: return null
    // read back into the arrays already in memory: a second copy of a 24 MP image does not fit
    val t = img?.takeIf { it.w == s.w && it.h == s.h && it.p.size == s.c } ?: Img(s.w, s.h, Array(s.c) { FloatArray(s.w * s.h) })
    java.io.RandomAccessFile(histFile(name, 0), "r").use { r -> for (c in 0 until s.c) Disk.read(r, c.toLong() * s.w * s.h, t.p[c]) }
    histFile(name, 0).delete()
    for (i in 1 until depth) histFile(name, i).renameTo(histFile(name, i - 1))
    img = t; return s
  }
  private fun backup() { push("undo", undoQ); redoQ.clear(); for (i in 0 until depth) histFile("redo", i).delete() }
  private fun undoStep() { if (undoQ.isEmpty()) return; push("redo", redoQ); pop("undo", undoQ) }
  private fun redoStep() { if (redoQ.isEmpty()) return; push("undo", undoQ); pop("redo", redoQ) }
  private fun clearHistory() { undoQ.clear(); redoQ.clear(); for (n in listOf("undo", "redo")) for (i in 0 until depth) histFile(n, i).delete() }
  private fun edit(name: String, f: (Img) -> Img) { if (img == null) return; work(name) { backup()
    try { img = f(img!!) } catch (e: Throwable) { try { pop("undo", undoQ) } catch (_: Throwable) {}; throw e } } }

  // plate solve, then photometric colour calibration
  private fun askSolve() { if (img == null) return
    val prefs = getPreferences(0); val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun field(key: String, hint: String, def: String) = EditText(this).also { it.hint = hint; it.setText(prefs.getString(key, def)); box.addView(TextView(this).apply { text = hint }); box.addView(it) }
    val name = field("object", "Object at the centre (M42 offline; any name or 'ra dec' needs internet)", "")
    val focal = field("focal", "Focal length, mm", "")
    val pixel = field("pixel", "Pixel size, µm (KF 3.9; 7.8 if half resolution)", "3.9")
    android.app.AlertDialog.Builder(this).setTitle("Plate solve (star catalogue needs internet)").setView(box).setNegativeButton("Cancel", null)
      .setPositiveButton("Solve") { _, _ ->
        val n = name.text.toString(); val f = focal.text.toString().replace(',', '.').toDoubleOrNull(); val p = pixel.text.toString().replace(',', '.').toDoubleOrNull()
        if (n.isBlank() || f == null || p == null) say("Fill in all three fields") else {
          prefs.edit().putString("object", n).putString("focal", "$f").putString("pixel", "$p").apply()
          edit("Solve + color") { m -> require(m.p.size == 3) { "Needs a colour image" }
            Progress.at(.05f, "Downloading catalogue")
            val (ra, dec) = Astrometry.locate(n)
            val radius = Math.toDegrees(Math.atan(Math.hypot(m.w.toDouble(), m.h.toDouble()) * p / 2000 / f)) * 1.3
            val cat = Astrometry.catalog(ra, dec, radius)
            require(cat.size >= 10) { "Catalogue returned ${cat.size} stars" }
            Progress.at(.25f, "Finding stars in the image")
            val s = Astrometry.solve(Astrometry.detect(m), m.w, m.h, cat, ra, dec, f, p)
            Progress.at(.8f, "Calibrating colour")
            val used = Pcc.calibrate(m, s.pairs)
            note = String.format(" · RA %.3f° Dec %.3f° · %.2f\"/px · %d stars", s.ra, s.dec, s.scale, used); m } } }.show() }

  private fun load(u: Uri): Img {
    val head = ByteArray(6); contentResolver.openInputStream(u)!!.use { it.read(head) }
    val magic = String(head, Charsets.ISO_8859_1)
    val m = if (magic.startsWith("II*\u0000") || magic.startsWith("MM\u0000*")) {
      val bytes = contentResolver.openInputStream(u)!!.use { it.readBytes() }
      if (Tiff.isPlain(bytes)) Tiff.read(bytes) else Raw(bytes).image() }
    else if (magic == "SIMPLE") contentResolver.openInputStream(u)!!.use { Fits.read(it) }
    else { val b = contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it) } ?: error("Use FITS, TIFF, DNG, PEF, PNG or JPEG")
      val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
      Img(b.width, b.height, Array(3) { c -> FloatArray(px.size) { (px[it] shr (16 - 8 * c) and 255) / 255f } }) }
    if (full && m.cfa != null && !Pipeline.fits(m.w, m.h)) note = " (memory limit too low for full resolution, used half)"
    return m
  }
  private fun open(u: Uri): Img { val f = File(cacheDir, "open.raw")
    try { val s = Pipeline.develop(load(u), full, f); return Disk.load(f, s.w, s.h, s.c) } finally { f.delete() } }
  // 8-bit picture, written row by row
  private fun bitmap(m: Img, maxSide: Int): Bitmap {
    val curve = chainCurve(m)
    val s = maxOf(1, (maxOf(m.w, m.h) + maxSide - 1) / maxSide); val w = m.w / s; val h = m.h / s
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val row = IntArray(w)
    for (y in 0 until h) { for (x in 0 until w) { val j = y * s * m.w + x * s
        fun c(n: Int): Int { val v = m.p[minOf(n, m.p.size - 1)][j]; return ((curve?.invoke(v) ?: v).coerceIn(0f, 1f) * 255).toInt() }
        row[x] = Color.rgb(c(0), c(1), c(2)) }
      out.setPixels(row, 0, w, 0, y, w, 1) }
    return out
  }
  private fun stack(uris: List<Uri>, norm: Norm): Img =
    Pipeline.stack(uris.size, { load(uris[it]) }, norm, dark, flat, full, cacheDir)
  private fun master(uris: List<Uri>, norm: Norm, name: String): Master { val m = stack(uris, norm)
    val f = File(cacheDir, name); Disk.save(m, f); return Master(f, m.w, m.h, m.p.size) }

  override fun onActivityResult(code: Int, result: Int, d: Intent?) {
    if (result != RESULT_OK || d == null) return
    val uris = d.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(d.data)
    if (uris.isEmpty()) return
    when (code) {
      1 -> work("Open") { img = null; clearHistory(); areas.clear(); starLayer = null; File(cacheDir, "stars.layer").delete(); chain.clear(); editing = -1; draft = null; raw = false; img = open(uris[0]) }
      2 -> work("Master dark") { val keep = img; img = null; try { dark = master(uris, Norm.NONE, "dark.raw") } finally { img = keep } }
      3 -> work("Master flat") { val keep = img; img = null; try { flat = master(uris, Norm.MULTIPLICATIVE, "flat.raw") } finally { img = keep } }
      4 -> work("Stack") { backup(); starLayer = null; File(cacheDir, "stars.layer").delete()
        try { img = stack(uris, Norm.ADDITIVE_SCALING); chain.clear(); editing = -1; draft = null; raw = false; areas.clear() } catch (e: Throwable) { pop("undo", undoQ); throw e } }
      5 -> work("Save") { val m = img!!
        contentResolver.openOutputStream(uris[0])!!.use { Fits.write(m, it, chainCurve(m)) } }
      7 -> work("Save") { val m = img!!
        contentResolver.openOutputStream(uris[0])!!.use { Tiff.write(m, it, chainCurve(m)) } }
      6 -> work("Save") { val m = img!!
        contentResolver.openOutputStream(uris[0])!!.use { bitmap(m, 100000).compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }
  }
}
