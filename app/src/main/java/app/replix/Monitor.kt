package app.replix

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class Monitor(private val c: Context) {
  private val p = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
  private val wm = c.getSystemService(WindowManager::class.java)
  private val ui = Handler(Looper.getMainLooper())
  @Volatile private var view: TextView? = null
  private val params = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }

  private fun dp(n: Int) = (n * c.resources.displayMetrics.density).toInt()

  @SuppressLint("ClickableViewAccessibility")
  fun update() {
    if (!p.getBoolean("monOn", false)) return hide()
    var v = view
    val isNew = v == null
    if (v == null) {
      v = TextView(c)
      var dx = 0f
      var dy = 0f
      v.setOnTouchListener { t, e ->
        if (e.action == MotionEvent.ACTION_DOWN) { dx = e.rawX - params.x; dy = e.rawY - params.y }
        if (e.action == MotionEvent.ACTION_MOVE) { params.x = (e.rawX - dx).toInt(); params.y = (e.rawY - dy).toInt(); wm.updateViewLayout(t, params) }
        if (e.action == MotionEvent.ACTION_UP) p.edit().putInt("mx", params.x).putInt("my", params.y).apply()
        true
      }
      params.x = p.getInt("mx", 20)
      params.y = p.getInt("my", 40)
    }
    v.textSize = p.getInt("monSize", 12).toFloat()
    v.setTextColor(p.getInt("monColor", Color.WHITE))
    v.setShadowLayer(3f, 1f, 1f, Color.BLACK)
    v.setPadding(dp(8), dp(4), dp(8), dp(4))
    v.background = GradientDrawable().apply { setColor(Color.argb(p.getInt("monBg", 60) * 255 / 100, 0, 0, 0)); cornerRadius = dp(10).toFloat() }
    val locked = p.getBoolean("monLock", false)
    params.flags = if (locked) WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    params.alpha = if (locked) .8f else 1f
    if (isNew) { view = v; wm.addView(v, params); start(v) } else wm.updateViewLayout(v, params)
  }

  fun hide() {
    val v = view ?: return
    view = null
    wm.removeView(v)
  }

  private fun sh(vararg cmd: String): String = runCatching {
    val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
    m.isAccessible = true
    val process = m.invoke(null, cmd, null, null) as Process
    val out = process.inputStream.bufferedReader().readText()
    process.waitFor()
    out
  }.getOrDefault("")

  private fun frames(dump: String): Int {
    var layer: String? = null
    var best = 0
    for (line in dump.lineSequence()) {
      val s = line.trim()
      if (s.startsWith("layerName")) layer = s
      else if (s.startsWith("totalFrames") && layer != null && !layer.contains("app.replix")) best = maxOf(best, s.substringAfter('=').trim().toIntOrNull() ?: 0)
    }
    return best
  }

  private fun start(v: TextView) = thread {
    var since = 0L
    while (view === v) {
      var fps = "--"
      if (p.getBoolean("monFps", true) && Screen.ready()) {
        val dump = sh("dumpsys", "SurfaceFlinger", "--timestats", "-dump", "-clear", "-enable")
        val now = SystemClock.elapsedRealtime()
        val n = frames(dump)
        if (since > 0 && n > 0) fps = "${Math.round(n * 1000f / (now - since))}"
        since = now
      } else since = 0L
      val text = read(fps)
      ui.post { v.text = text }
      SystemClock.sleep(1000)
    }
    if (since > 0) sh("dumpsys", "SurfaceFlinger", "--timestats", "-disable", "-clear")
  }

  private fun read(fps: String): String {
    val items = mutableListOf<String>()
    val battery = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    if (p.getBoolean("monFps", true)) items.add("FPS $fps")
    if (p.getBoolean("monTemp", true)) items.add("${(battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10}°C")
    if (p.getBoolean("monRam", true)) {
      val info = ActivityManager.MemoryInfo()
      c.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
      items.add("RAM ${100 - info.availMem * 100 / info.totalMem}%")
    }
    if (p.getBoolean("monBat", false)) {
      val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
      val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
      items.add("BAT ${level * 100 / scale}%")
    }
    if (p.getBoolean("monTime", false)) items.add(SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
    return items.joinToString(if (p.getBoolean("monRow", true)) "  |  " else "\n")
  }
}
