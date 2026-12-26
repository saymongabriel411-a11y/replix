package app.replix

import android.content.Context
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import rikka.shizuku.Shizuku

// Lado do app: liga e desliga o processo do mapeador pelo Shizuku
object Mapping {
  private var proc: java.lang.Process? = null

  fun stop() { proc?.let { runCatching { it.destroy() } }; proc = null }

  fun start(c: Context, cfg: String, done: (String) -> Unit) {
    stop()
    val ui = Handler(Looper.getMainLooper())
    runCatching {
      val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
      m.isAccessible = true
      val cmd = "CLASSPATH='${c.applicationInfo.sourceDir}' exec app_process /system/bin app.replix.Mapper '$cfg' 2>&1"
      val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as java.lang.Process
      proc = p
      Thread {
        val line = runCatching { p.inputStream.bufferedReader().readLine() }.getOrNull()
        ui.post { done(if (line?.startsWith("PRONTO") == true) "Mapeador ativo. F12 desliga." else "Erro no mapeador: ${line ?: "sem resposta"}") }
        runCatching { p.inputStream.copyTo(object : java.io.OutputStream() { override fun write(b: Int) {} }) }
      }.start()
    }.onFailure { done("Erro ao ligar: ${it.message}") }
  }
}

// Lado do Shizuku (shell): le teclado/mouse e injeta toques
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

  private val inputClass by lazy {
    runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }.getOrElse { Class.forName("android.hardware.input.InputManager") }
  }
  private val input by lazy { inputClass.getDeclaredMethod("getInstance").invoke(null) }
  private val inject by lazy { inputClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType) }

  private fun screen(): Pair<Int, Int> {
    val cls = Class.forName("android.hardware.display.DisplayManagerGlobal")
    val dm = cls.getMethod("getInstance").invoke(null)
    val info = cls.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dm, 0)!!
    return info.javaClass.getField("logicalWidth").getInt(info) to info.javaClass.getField("logicalHeight").getInt(info)
  }

  private fun send(action: Int, id: Int) {
    val ids = pointers.keys.toList()
    val index = ids.indexOf(id)
    if (index < 0) return
    val full = when {
      action == MotionEvent.ACTION_MOVE -> action
      ids.size == 1 -> action
      else -> (if (action == MotionEvent.ACTION_DOWN) MotionEvent.ACTION_POINTER_DOWN else MotionEvent.ACTION_POINTER_UP) or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    }
    val props = Array(ids.size) { i -> MotionEvent.PointerProperties().apply { this.id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER } }
    val coords = Array(ids.size) { i -> MotionEvent.PointerCoords().apply { val p = pointers[ids[i]]!!; x = p.x; y = p.y; pressure = 1f; size = 1f } }
    val e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), full, ids.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    inject.invoke(input, e, 0)
    e.recycle()
  }

  private fun down(x: Float, y: Float): Int {
    val id = (0..9).firstOrNull { it !in pointers } ?: return -1
    if (pointers.isEmpty()) downTime = SystemClock.uptimeMillis()
    val (w, h) = screen()
    pointers[id] = PointF(x * w, y * h)
    send(MotionEvent.ACTION_DOWN, id)
    return id
  }

  private fun up(id: Int) {
    if (id !in pointers) return
    send(MotionEvent.ACTION_UP, id)
    pointers.remove(id)
  }

  private fun tap(b: Bind) {
    val id = down(b.x, b.y)
    handler.postDelayed({ up(id) }, 30)
  }

  private fun press(b: Bind, pressed: Boolean) {
    when (b.type) {
      "C" -> if (pressed) { if (b.id < 0) b.id = down(b.x, b.y) } else { up(b.id); b.id = -1 }
      "L" -> if (pressed && b.id < 0) {
        b.id = down(b.x, b.y)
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
    if (b.id < 0) b.id = down(b.x, b.y)
    val (w, h) = screen()
    val r = h * b.extra / 100f
    pointers[b.id]?.set(b.x * w + dx * r, b.y * h + dy * r)
    send(MotionEvent.ACTION_MOVE, b.id)
  }

  private fun key(code: Int, pressed: Boolean) {
    if (code == 88) { // F12: desliga
      pointers.keys.toList().forEach { up(it) }
      System.exit(0)
    }
    for (b in binds) {
      if (b.type == "D") { if (code == 17 || code == 30 || code == 31 || code == 32) dpad(b, code, pressed) }
      else if (b.code == code) press(b, pressed)
    }
  }

  private fun read(file: File) {
    val size = if (android.os.Process.is64Bit()) 24 else 16
    Thread {
      runCatching {
        DataInputStream(file.inputStream()).use { stream ->
          val buf = ByteArray(size)
          while (true) {
            stream.readFully(buf)
            val e = ByteBuffer.wrap(buf).order(ByteOrder.nativeOrder())
            val type = e.getShort(size - 8).toInt()
            val code = e.getShort(size - 6).toInt() and 0xffff
            val value = e.getInt(size - 4)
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
    scan()
    println("PRONTO ${opened.size}")
    System.out.flush()
    Looper.loop()
  }
}
