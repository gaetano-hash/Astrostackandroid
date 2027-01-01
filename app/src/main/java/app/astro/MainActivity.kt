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
  private var dn = 1; private var dn2 = 1; private var ds = 1; private var raw = false; private var editing = -1; private var draft: Step? = null
  private var spotIdx = -1; private var syncing = false; private var fitted = false; private var bin2 = false; private var fitW = 0; private var fitH = 0
  private var cropMode = false; private var cropRect: IntArray? = null
  private val zoom = Matrix(); private val spotFracs = floatArrayOf(0.015f, 0.03f, 0.06f)
  private lateinit var view: ImageView; private lateinit var status: TextView; private lateinit var progress: ProgressBar
  private lateinit var undoButton: Button; private lateinit var redoButton: Button
  private var starLayer: File? = null
  private var splitNeural = false
  // stretch is a non-destructive chain of steps applied to the linear image at preview and export
  private class Step(val kind: Int, val target: Float)
  private val chain = ArrayList<Step>()
  private lateinit var rawButton: Button
  private lateinit var stretchPanel: LinearLayout; private lateinit var spin: Spinner; private lateinit var sSeek: SeekBar
  private lateinit var sValue: TextView; private lateinit var stepsRow: LinearLayout; private lateinit var delButton: Button
  private lateinit var spotButton: Button
  private lateinit var toolPanel: LinearLayout; private lateinit var toolSel: Spinner; private lateinit var toolSliders: LinearLayout
  private val waveVals = IntArray(5) { 100 }; private val tonalVals = IntArray(3) { 100 }
  private var structVal = 0; private var ambVal = 0; private var previewGen = 0
  private val previewBusy = java.util.concurrent.atomic.AtomicBoolean(false); private var previewDirty = false
  // history: up to depth saved states on disk, undo and redo
  private class Snap(val w: Int, val h: Int, val c: Int)
  private val undoQ = ArrayDeque<Snap>(); private val redoQ = ArrayDeque<Snap>()
  private val depth = 3

  override fun onCreate(s: Bundle?) { super.onCreate(s)
    if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 9)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true }
    status = TextView(this).apply { text = "Open an image or stack lights (memory limit ${Runtime.getRuntime().maxMemory() shr 20} MB)" }
    progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
    view = ImageView(this).apply { scaleType = ImageView.ScaleType.MATRIX }
    var sx = 0f; var sy = 0f; var ox = 0f; var oy = 0f; var mode = 0; var dist = 1f; var mx = 0f; var my = 0f
    var moved = 0f; var down = 0L; var lastTap = 0L
    view.setOnTouchListener { _, e -> val b = shown
      if (b == null) false else {
        fun bmp(vx: Float, vy: Float): FloatArray { val inv = Matrix(); zoom.invert(inv); val p = floatArrayOf(vx, vy); inv.mapPoints(p); return p }
        when (e.actionMasked) {
          MotionEvent.ACTION_DOWN -> { mode = 1; ox = e.x; oy = e.y; sx = e.x; sy = e.y; moved = 0f; down = System.currentTimeMillis(); true }
          MotionEvent.ACTION_POINTER_DOWN -> { if (e.pointerCount == 2) { mode = 2
              val dx = e.getX(0) - e.getX(1); val dy = e.getY(0) - e.getY(1)
              dist = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
              mx = (e.getX(0) + e.getX(1)) / 2f; my = (e.getY(0) + e.getY(1)) / 2f }; true }
          MotionEvent.ACTION_MOVE -> {
            if (mode == 2 && e.pointerCount >= 2) {
              val dx = e.getX(0) - e.getX(1); val dy = e.getY(0) - e.getY(1)
              val d = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
              val nx = (e.getX(0) + e.getX(1)) / 2f; val ny = (e.getY(0) + e.getY(1)) / 2f
              zoom.postScale(d / dist, d / dist, mx, my); zoom.postTranslate(nx - mx, ny - my)
              dist = d; mx = nx; my = ny; view.imageMatrix = zoom }
            else if (mode == 1) {
              moved = maxOf(moved, Math.hypot((e.x - sx).toDouble(), (e.y - sy).toDouble()).toFloat())
              if (!protect && !cropMode) { zoom.postTranslate(e.x - ox, e.y - oy); view.imageMatrix = zoom }
              ox = e.x; oy = e.y }
            true }
          MotionEvent.ACTION_POINTER_UP -> { mode = 1; ox = e.x; oy = e.y; true }
          MotionEvent.ACTION_UP -> { val tap = moved < 24f && System.currentTimeMillis() - down < 400
            if (tap) {
              if (System.currentTimeMillis() - lastTap < 350) { lastTap = 0; fitMatrix() }
              else { lastTap = System.currentTimeMillis()
                if (spotIdx >= 0 && img != null) { val p = bmp(e.x, e.y); val m = img!!
                  val fx = (p[0] / b.width * m.w).toInt().coerceIn(0, m.w - 1)
                  val fy = (p[1] / b.height * m.h).toInt().coerceIn(0, m.h - 1)
                  edit("Spot fix") { mm -> Ops.spot(mm, fx, fy, spotFracs[spotIdx]) } } } }
            else if (protect) { val p0 = bmp(sx, sy); val p1 = bmp(e.x, e.y)
              areas += RectF(minOf(p0[0], p1[0]) / b.width, minOf(p0[1], p1[1]) / b.height,
                maxOf(p0[0], p1[0]) / b.width, maxOf(p0[1], p1[1]) / b.height)
              draw() }
            else if (cropMode && img != null) { val m = img!!; val p0 = bmp(sx, sy); val p1 = bmp(e.x, e.y)
              cropRect = intArrayOf(
                (minOf(p0[0], p1[0]) / b.width * m.w).toInt().coerceIn(0, m.w - 1),
                (minOf(p0[1], p1[1]) / b.height * m.h).toInt().coerceIn(0, m.h - 1),
                (maxOf(p0[0], p1[0]) / b.width * m.w).toInt().coerceIn(1, m.w),
                (maxOf(p0[1], p1[1]) / b.height * m.h).toInt().coerceIn(1, m.h))
              draw() }
            mode = 0; true }
          else -> true } } }
    val bar = LinearLayout(this)
    fun button(t: String, f: (Button) -> Unit) = Button(this).also { b -> b.text = t; b.setOnClickListener { if (!busy) f(b) }; bar.addView(b) }
    button("Open") { pick(1, false) }
    button("RAW: full") { full = !full; it.text = if (full) "RAW: full" else "RAW: half" }
    button("Darks") { pick(2, true) }
    button("Flats") { pick(3, true) }
    button("Stack lights") { pick(4, true) }
    button("Bin: 1x") { bin2 = !bin2; it.text = if (bin2) "Bin: 2x" else "Bin: 1x" }
    button("Protect: off") { protect = !protect; it.text = if (protect) "Protect: on" else "Protect: off"; draw() }
      .setOnLongClickListener { areas.clear(); draw(); true }
    button("Sky: plane") { degree = if (degree >= 3) 1 else degree + 1
      it.text = if (degree == 1) "Sky: plane" else if (degree == 2) "Sky: curved" else "Sky: RBF" }
    button("Background") { edit("Background") { Ops.background(it, degree) { x, y -> areas.any { r -> r.contains(x, y) } } } }
    button("Solve + color") { askSolve() }
    button("Remove green") { edit("Remove green") { Ops.removeGreen(it) } }
    button("Remove stars") {
      val neural = StarNet.available(this)
      val opts = if (neural) arrayOf("Neural network", "Classic algorithm") else arrayOf("Classic algorithm")
      android.app.AlertDialog.Builder(this).setTitle("Remove stars").setItems(opts) { _, k ->
        edit(if (neural && k == 0) "Starless" else "Remove stars") { m ->
          val f = File(cacheDir, "stars.layer")
          if (neural && k == 0) {
            val blobs = Stars.detect(m).sortedByDescending { it.r }
            Stars.writeLayer(m, blobs, f)
            val ok = StarNet.remove(m, this)
            if (!ok) Stars.erase(m, blobs)
            note = if (ok) " · neural" else " · ${blobs.size} stars" }
          else { val n = Stars.remove(m, f); note = " · $n stars" }
          starLayer = f; m } }.show() }
    button("Restore stars") { val f = starLayer
      if (f == null || !f.exists()) say("Remove stars first") else edit("Restore stars") { m -> Stars.restore(m, f) } }
    button("Split stars") {
      if (img == null) say("Open an image first") else {
        val neural = StarNet.available(this)
        val opts = if (neural) arrayOf("Neural network", "Classic algorithm") else arrayOf("Classic algorithm")
        android.app.AlertDialog.Builder(this).setTitle("Split stars: saves starless + stars only")
          .setItems(opts) { _, k -> splitNeural = neural && k == 0
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 8) }.show() } }
    button("Denoise ${dn}x") { val s = dn; dn = dn % 3 + 1; it.text = "Denoise ${dn}x"; edit("Denoise ${s}x") { Ops.denoise(it, s.toFloat()) } }
    button("Smooth ${dn2}x") { val s = dn2; dn2 = dn2 % 3 + 1; it.text = "Smooth ${dn2}x"; edit("Smooth ${s}x") { Ops.guided(it, s.toFloat()) } }
    button("Despeckle ${ds}x") { val s = ds; ds = ds % 3 + 1; it.text = "Despeckle ${ds}x"; edit("Despeckle ${s}x") { Ops.despeckle(it, s.toFloat()) } }
    spotButton = button("Spot: off") { spotIdx = if (spotIdx >= 2) -1 else spotIdx + 1; syncTools() }
    button("Detail") { if (toolPanel.visibility == android.view.View.VISIBLE) closeTool()
      else { stretchPanel.visibility = android.view.View.GONE; buildToolSliders()
        toolPanel.visibility = android.view.View.VISIBLE; livePreview() } }
    button("Crop: off") {
      if (!cropMode) { cropMode = true; cropRect = null; it.text = "Crop: set" }
      else { val r = cropRect
        if (r == null) { cropMode = false; it.text = "Crop: off" }
        else { cropMode = false; cropRect = null; it.text = "Crop: off"
          edit("Crop") { m -> val c = Ops.crop(m, r[0], r[1], r[2], r[3]); fitted = false; c } } } }
    button("Stretch") { if (stretchPanel.visibility == android.view.View.VISIBLE) closeStretch(false) else openStretch() }
    // bakes the stretch into the pixels, so denoise can run on the stretched image
    // where the grain is actually visible, then more stretch can be added
    button("Apply stretch") { if (chain.isEmpty() && draft == null) say("No stretch to apply")
      else edit("Apply stretch") { m -> val f = chainCurve(m)
        if (f != null) for (a in m.p) for (i in a.indices) a[i] = f(a[i]).coerceIn(0f, 1f)
        chain.clear(); editing = -1; draft = null; m } }
    rawButton = button(if (raw) "Raw: on" else "Raw: off") { raw = !raw
      it.text = if (raw) "Raw: on" else "Raw: off"; work("Preview") {} }
    undoButton = Button(this).also { b -> b.text = "Undo"; b.setOnClickListener { if (!busy && undoQ.isNotEmpty()) work("Undo") { undoStep() } }; bar.addView(b) }
    redoButton = Button(this).also { b -> b.text = "Redo"; b.setOnClickListener { if (!busy && redoQ.isNotEmpty()) work("Redo") { redoStep() } }; bar.addView(b) }
    button("Save") { if (img == null) say("Open an image first") else
      android.app.AlertDialog.Builder(this).setTitle("Save as")
        .setItems(arrayOf("FITS (32-bit float)", "TIFF (16-bit)", "PNG (8-bit)")) { _, k ->
          when (k) { 0 -> create(5, "result.fit"); 1 -> create(7, "result.tif"); else -> create(6, "result.png") } }.show() }
    root.addView(status); root.addView(progress, LinearLayout.LayoutParams(-1, -2))
    root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
    root.addView(HorizontalScrollView(this).apply { addView(bar) })
    spin = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, listOf("MTF", "asinh", "Black point")).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) } }
    spin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
      override fun onNothingSelected(p: AdapterView<*>?) {}
      override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) { if (!syncing && stretchPanel.visibility == android.view.View.VISIBLE) updStretch() } }
    sSeek = SeekBar(this).apply { max = 98; progress = 25
      setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(b: SeekBar, p: Int, u: Boolean) { if (stretchPanel.visibility == android.view.View.VISIBLE) updStretch() }
        override fun onStartTrackingTouch(b: SeekBar) {}
        override fun onStopTrackingTouch(b: SeekBar) { updStretch() } }) }
    sValue = TextView(this)
    stepsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    delButton = Button(this).apply { text = "Delete step"; visibility = android.view.View.GONE
      setOnClickListener { if (editing in chain.indices) { chain.removeAt(editing); editing = -1; delButton.visibility = android.view.View.GONE; refreshSteps(); work("Preview") {} } } }
    stretchPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
    stretchPanel.addView(LinearLayout(this).apply {
      addView(spin, LinearLayout.LayoutParams(0, -2, 1f)); addView(sValue)
      addView(Button(this@MainActivity).apply { text = "Save"; setOnClickListener { closeStretch(true) } })
      addView(Button(this@MainActivity).apply { text = "Close"; setOnClickListener { closeStretch(false) } }) })
    stretchPanel.addView(sSeek, LinearLayout.LayoutParams(-1, -2))
    stretchPanel.addView(HorizontalScrollView(this).apply { addView(stepsRow) })
    stretchPanel.addView(delButton)
    root.addView(stretchPanel)
    toolSel = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, listOf("Wavelets", "Tonal contrast", "Structure", "Ambience")).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) } }
    toolSel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
      override fun onNothingSelected(p: AdapterView<*>?) {}
      override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
        if (toolPanel.visibility == android.view.View.VISIBLE) { buildToolSliders(); livePreview() } } }
    toolSliders = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    toolPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
    toolPanel.addView(LinearLayout(this).apply {
      addView(toolSel, LinearLayout.LayoutParams(0, -2, 1f))
      addView(Button(this@MainActivity).apply { text = "Apply"; setOnClickListener { applyTool() } })
      addView(Button(this@MainActivity).apply { text = "Close"; setOnClickListener { closeTool() } }) })
    toolPanel.addView(toolSliders)
    root.addView(toolPanel)
    setContentView(root)
  }
  private fun stepName(k: Int) = when (k) { 1 -> "asinh"; 2 -> "bp"; else -> "MTF" }
  private fun syncTools() {
    spotButton.text = if (spotIdx < 0) "Spot: off" else "Spot: " + listOf("S", "M", "L")[spotIdx] }
  private fun stretchInfo() = if (chain.isEmpty()) "" else " · stretch " + chain.joinToString(" ") {
    stepName(it.kind) + " " + (it.target * 100).toInt() }
  // MTF and asinh steps move the background a fraction of what is left towards
  // white; black point steps clip everything below the level and rescale
  private fun chainCurve(m: Img): ((Float) -> Float)? {
    if (raw || (chain.isEmpty() && draft == null)) return null
    val s = maxOf(1, maxOf(m.w, m.h) / 256); val w = m.w / s; val h = m.h / s
    val sample = Img(w, h, Array(m.p.size) { c -> FloatArray(w * h) { i -> m.p[c][(i / w) * s * m.w + (i % w) * s] } })
    val funcs = ArrayList<(Float) -> Float>()
    for (st in chain.toList() + listOfNotNull(draft)) {
      if (st.target <= 0.005f) continue   // 0% means no change
      val f: (Float) -> Float
      if (st.kind == 2) { val bp = st.target.coerceAtMost(0.98f)
        f = { v -> ((v - bp) / (1f - bp)).coerceIn(0f, 1f) } }
      else { val l = sample.p.map { median(it) }.average().toFloat()
        val t = l + st.target * (1f - l)
        if (t <= 0f || t >= 1f) continue
        f = if (st.kind == 1) Ops.asinhCurve(sample, t) else Ops.curve(sample, t) }
      funcs += f
      for (a in sample.p) for (i in a.indices) a[i] = f(a[i]) }
    return { x -> var v = x; for (f in funcs) v = f(v); v } }
  // stretch controls docked at the bottom: the image stays visible while trying
  private fun openStretch() { editing = -1; draft = null; delButton.visibility = android.view.View.GONE
    toolPanel.visibility = android.view.View.GONE; previewGen++; previewDirty = false
    refreshSteps(); stretchPanel.visibility = android.view.View.VISIBLE
    sValue.text = (if (spin.selectedItemPosition == 2) "Black point " else "Strength ") + sSeek.progress + "% (new step)" }
  private fun closeStretch(save: Boolean) {
    if (save) { if (editing in chain.indices) editing = -1
      else if (sStrength() > 0f) chain += Step(spin.selectedItemPosition, sStrength()) }
    draft = null; editing = -1; stretchPanel.visibility = android.view.View.GONE
    work("Preview") {} }
  // the Detail panel: wavelets, tonal contrast, structure and ambience, with a
  // live preview on a downscaled copy; Apply bakes the sliders as one undo
  // step and stays open, so several presses cumulate
  private fun closeTool() { toolPanel.visibility = android.view.View.GONE; previewGen++; previewDirty = false; work("Preview") {} }
  private fun applyTool() { edit(toolSel.selectedItem.toString()) { m -> applyDetail(m, 1); m } }
  private fun applyDetail(m: Img, stride: Int) {
    when (toolSel.selectedItemPosition) {
      0 -> Ops.detail(m, FloatArray(5) { waveVals[it] / 100f }, null, stride)
      1 -> Ops.detail(m, FloatArray(5) { 1f }, floatArrayOf((tonalVals[0] - 100) * .008f, (tonalVals[1] - 100) * .008f, (tonalVals[2] - 100) * .008f), stride)
      2 -> { val s = structVal / 100f
        Ops.detail(m, floatArrayOf(1f + 1.2f * s, 1f + .8f * s, 1f + .4f * s, 1f + .15f * s, 1f), null, stride) }
      else -> Ops.ambience(m, ambVal / 100f, stride) } }
  private fun buildToolSliders() {
    toolSliders.removeAllViews()
    fun row(label: String, cap: Int, get: () -> Int, set: (Int) -> Unit, fmt: (Int) -> String) {
      val valText = TextView(this)
      val seek = SeekBar(this).apply { this.max = cap; progress = get()
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(b: SeekBar, p: Int, u: Boolean) { set(p); valText.text = fmt(p); livePreview() }
          override fun onStartTrackingTouch(b: SeekBar) {}
          override fun onStopTrackingTouch(b: SeekBar) {} }) }
      valText.text = fmt(get())
      toolSliders.addView(LinearLayout(this).apply {
        addView(TextView(this@MainActivity).apply { text = label })
        addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
        addView(valText) }) }
    when (toolSel.selectedItemPosition) {
      0 -> for (k in 1..5) row("Scale $k", 250, { waveVals[k - 1] }, { waveVals[k - 1] = it }, { "$it%" })
      1 -> { val names = arrayOf("Shadows", "Midtones", "Highlights")
        for (k in 0..2) row(names[k], 200, { tonalVals[k] }, { tonalVals[k] = it }, { "${it - 100}" }) }
      2 -> row("Strength", 100, { structVal }, { structVal = it }, { "$it%" })
      else -> row("Strength", 100, { ambVal }, { ambVal = it }, { "$it%" }) } }
  // live preview on a downscaled copy: the copy is s times smaller, so the
  // scales it shows are s times coarser than the full image, the closest a
  // 512 px copy gets (scaling the wavelet stride too would square the error
  // and paint a coarse pattern Apply never makes);
  // only one preview runs at a time, because a slider drag fires dozens of
  // events per second and one thread each would exhaust the heap and crash:
  // later events just mark it dirty, and the latest values win when the
  // running preview finishes
  private fun livePreview() {
    if (busy || img == null || toolPanel.visibility != android.view.View.VISIBLE) return
    if (!previewBusy.compareAndSet(false, true)) { previewDirty = true; return }
    val m = img!!; val gen = ++previewGen
    thread {
      try {
        val s = maxOf(1, maxOf(m.w, m.h) / 512)
        val w = m.w / s; val h = m.h / s
        val copy = Img(w, h, Array(m.p.size) { c -> FloatArray(w * h) { i -> m.p[c][(i / w) * s * m.w + (i % w) * s] } })
        applyDetail(copy, 1)
        val b = bitmap(copy, 2048)
        runOnUiThread { if (gen == previewGen && toolPanel.visibility == android.view.View.VISIBLE) { shown = b; draw() } } }
      catch (e: Throwable) { runOnUiThread { say("Preview failed: ${e.message}") } }
      finally { previewBusy.set(false)
        runOnUiThread { if (previewDirty) { previewDirty = false; livePreview() } } } } }
  private fun sStrength() = sSeek.progress / 100f
  private fun updStretch() { if (syncing) return
    sValue.text = (if (spin.selectedItemPosition == 2) "Black point " else "Strength ") + sSeek.progress + "%" +
      (if (editing in chain.indices) " (editing step " + (editing + 1) + ")" else " (new step)")
    if (editing in chain.indices) chain[editing] = Step(spin.selectedItemPosition, sStrength())
    else draft = Step(spin.selectedItemPosition, sStrength())
    work("Preview") {} }
  private fun refreshSteps() { stepsRow.removeAllViews()
    for ((i, st) in chain.withIndex()) stepsRow.addView(Button(this).also { b ->
      b.textSize = 10f
      b.text = (if (i == editing) "> " else "") + (i + 1) + " " + stepName(st.kind) + " " + (st.target * 100).toInt()
      b.setOnClickListener {
        if (editing == i) { editing = -1; delButton.visibility = android.view.View.GONE; draft = null }
        else { editing = i; val s = chain[i]; syncing = true
          spin.setSelection(s.kind); sSeek.progress = (s.target * 100).toInt(); syncing = false
          draft = null; delButton.visibility = android.view.View.VISIBLE }
        refreshSteps(); work("Preview") {} } }) }
  private fun say(s: String) = runOnUiThread { status.text = s }
  private fun fitMatrix() { val b = shown ?: return
    val s = minOf(view.width.toFloat() / b.width, view.height.toFloat() / b.height).coerceAtLeast(0.01f)
    zoom.setScale(s, s)
    zoom.postTranslate((view.width - b.width * s) / 2f, (view.height - b.height * s) / 2f)
    view.imageMatrix = zoom }
  private fun draw() { val b = shown ?: return
    val c = b.copy(Bitmap.Config.ARGB_8888, true)
    if (protect) { val paint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.YELLOW }
      for (r in areas) Canvas(c).drawRect(r.left * c.width, r.top * c.height, r.right * c.width, r.bottom * c.height, paint) }
    if (cropMode && cropRect != null && img != null) { val m = img!!; val r = cropRect!!
      val paint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.RED }
      Canvas(c).drawRect(r[0] * c.width.toFloat() / m.w, r[1] * c.height.toFloat() / m.h,
        r[2] * c.width.toFloat() / m.w, r[3] * c.height.toFloat() / m.h, paint) }
    view.setImageBitmap(c)
    if ((!fitted || fitW != b.width || fitH != b.height) && view.width > 0) { fitted = true; fitW = b.width; fitH = b.height; fitMatrix() } else view.imageMatrix = zoom }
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
          refreshSteps()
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
  private fun bitmap(m: Img, maxSide: Int, forced: ((Float) -> Float)? = null): Bitmap {
    val curve = forced ?: chainCurve(m)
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
      1 -> work("Open") { img = null; clearHistory(); areas.clear(); starLayer = null; File(cacheDir, "stars.layer").delete(); chain.clear(); editing = -1; draft = null; raw = false; fitted = false; img = open(uris[0]) }
      2 -> work("Master dark") { val keep = img; img = null; try { dark = master(uris, Norm.NONE, "dark.raw") } finally { img = keep } }
      3 -> work("Master flat") { val keep = img; img = null; try { flat = master(uris, Norm.MULTIPLICATIVE, "flat.raw") } finally { img = keep } }
      4 -> work("Stack") { backup(); starLayer = null; File(cacheDir, "stars.layer").delete(); img = null // the old image is saved in the undo history, free its memory while stacking
        try { val s = stack(uris, Norm.ADDITIVE_SCALING); note = Pipeline.timing; img = if (bin2) Ops.bin(s) else s; chain.clear(); editing = -1; draft = null; raw = false; fitted = false; areas.clear() } catch (e: Throwable) { pop("undo", undoQ); throw e } }
      5 -> work("Save") { val m = img!!
        contentResolver.openOutputStream(uris[0])!!.use { Fits.write(m, it, chainCurve(m)) } }
      7 -> work("Save") { val m = img!!
        contentResolver.openOutputStream(uris[0])!!.use { Tiff.write(m, it, chainCurve(m)) } }
      6 -> work("Save") { val m = img!!
        contentResolver.openOutputStream(uris[0])!!.use { bitmap(m, 100000).compress(Bitmap.CompressFormat.PNG, 100, it) } }
      8 -> work("Split stars") { val m = img!!
        // the working image stays untouched: the original is snapshotted to
        // disk, the starless is built in place, both files are written as 8-bit PNG with
        // the current stretch, and the original is read back into the same
        // arrays; the stars file is the stretched original minus the
        // stretched starless, so editing the starless elsewhere and adding
        // the stars back restores the stretched original
        val f = chainCurve(m)
        val snap = File(cacheDir, "split.raw"); Disk.save(m, snap)
        try {
          val blobs = Stars.detect(m).sortedByDescending { it.r }
          val ok = splitNeural && StarNet.remove(m, this)
          if (!splitNeural || !ok) Stars.erase(m, blobs)
          note = " · ${blobs.size} stars"
          val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(uris[0],
            android.provider.DocumentsContract.getTreeDocumentId(uris[0]))
          val u1 = android.provider.DocumentsContract.createDocument(contentResolver, dir, "image/png", "starless.png") ?: throw java.io.IOException("cannot create starless.png")
          contentResolver.openOutputStream(u1)!!.use { bitmap(m, 100000, f).compress(Bitmap.CompressFormat.PNG, 100, it) }
          Progress.at(.9f, "Stars only")
          val buf = FloatArray(128 * m.w)
          java.io.RandomAccessFile(snap, "r").use { r ->
            for (c in m.p.indices) { val p = m.p[c]; val base = c.toLong() * m.w * m.h
              var g = 0
              while (g < p.size) { val len = minOf(buf.size, p.size - g)
                Disk.read(r, base + g, buf, len)
                for (j in 0 until len) {
                  val o = if (f == null) buf[j] else f.invoke(buf[j])
                  val s = if (f == null) p[g + j] else f.invoke(p[g + j])
                  p[g + j] = (o - s).coerceIn(0f, 1f) }
                g += len } } }
          val u2 = android.provider.DocumentsContract.createDocument(contentResolver, dir, "image/png", "stars.png") ?: throw java.io.IOException("cannot create stars.png")
          contentResolver.openOutputStream(u2)!!.use { bitmap(m, 100000) { it }.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally {
          java.io.RandomAccessFile(snap, "r").use { r ->
            for (c in m.p.indices) Disk.read(r, c.toLong() * m.w * m.h, m.p[c]) }
          snap.delete() } }
    }
  }
}
