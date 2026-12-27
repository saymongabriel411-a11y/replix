package app.replix

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import rikka.shizuku.Shizuku

// Lado do app: processo do mapeador e cursor proprio
object Mapping {
  private var proc: java.lang.Process? = null
  private var cursor: View? = null
  private val ui = Handler(Looper.getMainLooper())

  private fun hide(c: Context) { cursor?.let { runCatching { c.getSystemService(WindowManager::class.java).removeView(it) } }; cursor = null }

  fun stop() {
    proc?.let { runCatching { it.destroy() } }
    proc = null
    cursor?.let { hide(it.context) }
  }

  fun start(c: Context, cfg: String, done: (String) -> Unit) {
    stop()
    if (!Settings.canDrawOverlays(c)) return done("Toque em Ativar bolinha e permita sobrepor apps")
    val wm = c.getSystemService(WindowManager::class.java)
    val size = (16 * c.resources.displayMetrics.density).toInt()
    val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
    lp.gravity = Gravity.TOP or Gravity.START
    lp.alpha = 0.75f
    lp.layoutInDisplayCutoutMode = 1
    val dot = View(c).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#9B4DF5")); setStroke(4, Color.WHITE) }; visibility = View.GONE }
    runCatching {
      val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
      m.isAccessible = true
      val cmd = "CLASSPATH='${c.applicationInfo.sourceDir}' exec app_process /system/bin app.replix.Mapper '$cfg' 2>&1"
      val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as java.lang.Process
      proc = p
      wm.addView(dot, lp)
      cursor = dot
      Thread {
        var ready = false
        runCatching {
          p.inputStream.bufferedReader().forEachLine { line ->
            val v = line.split(" ")
            ui.post {
              if (proc !== p) return@post
              when (v[0]) {
                "PRONTO" -> { ready = true; done("Mapeador ativo. Tecla ' comuta, F12 desliga.") }
                "C" -> { lp.x = v[1].toInt(); lp.y = v[2].toInt(); dot.visibility = View.VISIBLE; wm.updateViewLayout(dot, lp) }
                "M" -> dot.visibility = if (v[1] == "1") View.GONE else View.VISIBLE
                "G" -> if (v[1] != "ok") done("O celular nao deixou capturar o mouse")
              }
            }
          }
        }
        ui.post { if (proc === p) { stop(); done(if (ready) "Mapeador desligado" else "O mapeador nao iniciou") } }
      }.start()
    }.onFailure { stop(); done("Erro ao ligar: ${it.message}") }
  }
}

// Lado do Shizuku: le teclado/mouse e injeta toques
object Mapper {
  private class Bind(val type: String, val code: Int, val x: Float, val y: Float, val extra: Int) {
    var id = -1
    var loop: Runnable? = null
  }

  private lateinit var handler: Handler
  private lateinit var binds: List<Bind>
  private val pointers = LinkedHashMap<Int, PointF>()
  private val dirs = HashSet<Int>()
  private val opened = HashSet<String>()
  private var downTime = 0L
  private var w = 1
  private var h = 1
  private var aim = false
  private var firing = false
  private var cx = 300f
  private var cy = 300f
  private var cursorId = -1
  private var lookId = -1

  private val inputClass by lazy {
    runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }.getOrElse { Class.forName("android.hardware.input.InputManager") }
  }
  private val input by lazy { inputClass.getDeclaredMethod("getInstance").invoke(null) }
  private val inject by lazy { inputClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType) }

  private fun screen() {
    val cls = Class.forName("android.hardware.display.DisplayManagerGlobal")
    val dm = cls.getMethod("getInstance").invoke(null)
    val info = cls.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dm, 0)!!
    w = info.javaClass.getField("logicalWidth").getInt(info)
    h = info.javaClass.getField("logicalHeight").getInt(info)
  }

  private fun send(action: Int, id: Int) {
    val ids = pointers.keys.toList()
    val index = ids.indexOf(id)
    if (index < 0) return
    val full = when {
      action == MotionEvent.ACTION_MOVE || ids.size == 1 -> action
      else -> (if (action == MotionEvent.ACTION_DOWN) MotionEvent.ACTION_POINTER_DOWN else MotionEvent.ACTION_POINTER_UP) or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    }
    val props = Array(ids.size) { i -> MotionEvent.PointerProperties().apply { this.id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER } }
    val coords = Array(ids.size) { i -> MotionEvent.PointerCoords().apply { val p = pointers[ids[i]]!!; x = p.x; y = p.y; pressure = 1f; size = 1f } }
    val e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), full, ids.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    inject.invoke(input, e, 0)
    e.recycle()
  }

  private fun down(px: Float, py: Float): Int {
    val id = (0..9).firstOrNull { it !in pointers } ?: return -1
    if (pointers.isEmpty()) downTime = SystemClock.uptimeMillis()
    pointers[id] = PointF(px, py)
    send(MotionEvent.ACTION_DOWN, id)
    return id
  }

  private fun move(id: Int, px: Float, py: Float) {
    pointers[id]?.set(px, py) ?: return
    send(MotionEvent.ACTION_MOVE, id)
  }

  private fun up(id: Int) {
    if (id !in pointers) return
    send(MotionEvent.ACTION_UP, id)
    pointers.remove(id)
  }

  private fun tap(b: Bind) {
    screen()
    val id = down(b.x * w, b.y * h)
    handler.postDelayed({ up(id) }, 30)
  }

  private fun releaseAll() {
    pointers.keys.toList().forEach { up(it) }
    binds.forEach { b -> b.loop?.let { handler.removeCallbacks(it) }; b.loop = null; b.id = -1 }
    dirs.clear()
    cursorId = -1
    lookId = -1
    firing = false
  }

  private fun press(b: Bind, pressed: Boolean) {
    screen()
    when (b.type) {
      "C" -> if (pressed) { if (b.id < 0) b.id = down(b.x * w, b.y * h) } else { up(b.id); b.id = -1 }
      "L" -> if (pressed && b.id < 0) {
        b.id = down(b.x * w, b.y * h)
        handler.postDelayed({ up(b.id); b.id = -1 }, 800)
      }
      "2" -> if (pressed) { tap(b); handler.postDelayed({ tap(b) }, 90) }
      "R" -> {
        b.loop?.let { handler.removeCallbacks(it) }
        b.loop = null
        if (pressed) {
          val loop = object : Runnable {
            override fun run() { tap(b); handler.postDelayed(this, b.extra.coerceAtLeast(40).toLong()) }
          }
          b.loop = loop
          loop.run()
        }
      }
    }
  }

  private fun dpad(b: Bind, code: Int, pressed: Boolean) {
    if (pressed) dirs.add(code) else dirs.remove(code)
    var dx = (if (32 in dirs) 1f else 0f) - (if (30 in dirs) 1f else 0f)
    var dy = (if (31 in dirs) 1f else 0f) - (if (17 in dirs) 1f else 0f)
    if (dx == 0f && dy == 0f) { up(b.id); b.id = -1; return }
    if (dx != 0f && dy != 0f) { dx *= 0.707f; dy *= 0.707f }
    screen()
    if (b.id < 0) b.id = down(b.x * w, b.y * h)
    val r = h * b.extra / 100f
    move(b.id, b.x * w + dx * r, b.y * h + dy * r)
  }

  private fun key(code: Int, pressed: Boolean) {
    if (code == 88) { releaseAll(); System.exit(0) }
    if (code == 41) {
      if (pressed) { releaseAll(); aim = !aim; println("M ${if (aim) 1 else 0}") }
      return
    }
    if (code == 272) {
      if (!aim) {
        if (pressed) { screen(); cursorId = down(cx, cy) } else { up(cursorId); cursorId = -1 }
        return
      }
      firing = pressed
    }
    if (code >= 272 && !aim) return
    for (b in binds) {
      if (b.type == "D") { if (code == 17 || code == 30 || code == 31 || code == 32) dpad(b, code, pressed) }
      else if (b.code == code) press(b, pressed)
    }
  }

  private fun mouse(axis: Int, value: Int) {
    screen()
    val dx = if (axis == 0) value.toFloat() else 0f
    val dy = if (axis == 1) value.toFloat() else 0f
    if (!aim) {
      cx = (cx + dx * 1.5f).coerceIn(0f, w - 1f)
      cy = (cy + dy * 1.5f).coerceIn(0f, h - 1f)
      if (cursorId >= 0) move(cursorId, cx, cy)
      println("C ${cx.toInt()} ${cy.toInt()}")
      return
    }
    // sensibilidade: visao normal e atirando
    val s = if (firing) 0.8f else 1.2f
    if (lookId < 0) lookId = down(w * 0.7f, h * 0.45f)
    val p = pointers[lookId] ?: return
    val nx = p.x + dx * s
    val ny = p.y + dy * s
    if (nx < w * 0.45f || nx > w * 0.95f || ny < h * 0.1f || ny > h * 0.9f) {
      up(lookId)
      lookId = down(w * 0.7f, h * 0.45f)
      move(lookId, w * 0.7f + dx * s, h * 0.45f + dy * s)
    } else move(lookId, nx, ny)
  }

  // EVIOCGRAB: so o Replix recebe o mouse, o cursor do celular para
  private fun grab(stream: FileInputStream): Boolean = runCatching {
    val m = android.system.Os::class.java.declaredMethods.first { it.name == "ioctlInt" }
    m.isAccessible = true
    if (m.parameterTypes.size == 2) m.invoke(null, stream.fd, 0x40044590)
    else m.invoke(null, stream.fd, 0x40044590, Class.forName("android.system.Int32Ref").getConstructor(Int::class.javaPrimitiveType).newInstance(1))
  }.isSuccess

  private fun read(file: File) {
    val size = if (android.os.Process.is64Bit()) 24 else 16
    Thread {
      runCatching {
        val raw = FileInputStream(file)
        DataInputStream(raw).use { stream ->
          val buf = ByteArray(size)
          var grabbed = false
          while (true) {
            stream.readFully(buf)
            val e = ByteBuffer.wrap(buf).order(ByteOrder.nativeOrder())
            val type = e.getShort(size - 8).toInt()
            val code = e.getShort(size - 6).toInt() and 0xffff
            val value = e.getInt(size - 4)
            if (type == 2 && code < 2) {
              // so mouse manda movimento relativo; a tela nunca e capturada
              if (!grabbed) { grabbed = true; println("G ${if (grab(raw)) "ok" else "erro"}") }
              handler.post { mouse(code, value) }
            }
            if (type == 1 && value != 2) handler.post { key(code, value == 1) }
          }
        }
      }
      handler.post { opened.remove(file.path) }
    }.start()
  }

  private fun scan() {
    File("/dev/input").listFiles()?.filter { it.name.startsWith("event") && it.path !in opened }?.forEach {
      opened.add(it.path)
      read(it)
    }
    handler.postDelayed({ scan() }, 2000)
  }

  @JvmStatic fun main(args: Array<String>) {
    Looper.prepareMainLooper()
    handler = Handler(Looper.myLooper()!!)
    binds = args.getOrElse(0) { "" }.split(";").mapNotNull {
      val v = it.split(",")
      if (v.size != 5) null else Bind(v[0], v[1].toInt(), v[2].toFloat(), v[3].toFloat(), v[4].toInt())
    }
    inject
    screen()
    println("PRONTO")
    scan()
    Looper.loop()
  }
}
