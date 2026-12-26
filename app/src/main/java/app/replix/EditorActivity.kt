package app.replix

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*

class EditorActivity : Activity() {
  private class Mark(var type: String, var code: Int, var x: Float, var y: Float, var extra: Int)

  private val p by lazy { getSharedPreferences("map", MODE_PRIVATE) }
  private val slot by lazy { intent.getIntExtra("slot", 0) }
  private val marks = mutableListOf<Mark>()
  private lateinit var root: FrameLayout
  private lateinit var layer: FrameLayout
  private lateinit var back: ImageView

  private val keys: List<Pair<String, Int>> by lazy {
    listOf("Mouse esquerdo" to 272, "Mouse direito" to 273, "Mouse meio" to 274, "Mouse lateral 1" to 275, "Mouse lateral 2" to 276, "Espaço" to 57, "Shift" to 42, "Ctrl" to 29, "Alt" to 56, "Tab" to 15) +
      "QWERTYUIOP".mapIndexed { i, c -> "$c" to 16 + i } + "ASDFGHJKL".mapIndexed { i, c -> "$c" to 30 + i } +
      "ZXCVBNM".mapIndexed { i, c -> "$c" to 44 + i } + "1234567890".mapIndexed { i, c -> "$c" to 2 + i }
  }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0F0F17")) }
    back = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
    layer = FrameLayout(this)
    root.addView(back, -1, -1)
    root.addView(layer, -1, -1)
    val bar = LinearLayout(this)
    fun button(t: String, f: () -> Unit) = bar.addView(Button(this).apply { text = t; setOnClickListener { f() } })
    button("+ Botão") { add() }
    button("Print do jogo") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), 5) }
    button("Pronto") { finish() }
    root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = 1 }
    setContentView(root)
    p.getString("p$slot", "")!!.split(";").forEach {
      val v = it.split(",")
      if (v.size == 5) marks.add(Mark(v[0], v[1].toInt(), v[2].toFloat(), v[3].toFloat(), v[4].toInt()))
    }
    layer.post { render() }
    Toast.makeText(this, "Arraste para posicionar. Toque: ajustar. Segure: apagar.", Toast.LENGTH_LONG).show()
  }

  @Suppress("DEPRECATION")
  override fun onWindowFocusChanged(focus: Boolean) {
    super.onWindowFocusChanged(focus)
    if (focus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
  }

  override fun onActivityResult(req: Int, res: Int, data: Intent?) {
    if (req == 5 && res == RESULT_OK) back.setImageURI(data?.data)
  }

  private fun save() = p.edit().putString("p$slot", marks.joinToString(";") { "${it.type},${it.code},${it.x},${it.y},${it.extra}" }).apply()

  private fun add() {
    val types = arrayOf("Clique (segura junto)", "Duplo clique", "Toque longo", "Repetir enquanto segura (risco de ban maior)", "D-pad WASD")
    AlertDialog.Builder(this).setItems(types) { _, t ->
      if (t == 4) {
        marks.removeAll { it.type == "D" }
        marks.add(Mark("D", 0, 0.18f, 0.7f, 12))
        save(); render()
      } else AlertDialog.Builder(this).setItems(keys.map { it.first }.toTypedArray()) { _, k ->
        val type = listOf("C", "2", "L", "R")[t]
        marks.add(Mark(type, keys[k].second, 0.5f, 0.5f, if (type == "R") 80 else 0))
        save(); render()
      }.show()
    }.show()
  }

  private fun label(m: Mark): String {
    if (m.type == "D") return "WASD\n${m.extra}%"
    val name = keys.firstOrNull { it.second == m.code }?.first?.replace("Mouse ", "M ") ?: "?"
    return when (m.type) { "2" -> "$name\n2x"; "L" -> "$name\nlongo"; "R" -> "$name\n${m.extra}ms"; else -> name }
  }

  private fun cycle(m: Mark) {
    if (m.type == "R") m.extra = when (m.extra) { 40 -> 80; 80 -> 150; 150 -> 300; else -> 40 }
    if (m.type == "D") m.extra = when (m.extra) { 8 -> 12; 12 -> 16; 16 -> 20; else -> 8 }
    save(); render()
  }

  private fun render() {
    layer.removeAllViews()
    val size = dp(56)
    marks.forEach { m ->
      val v = TextView(this).apply {
        text = label(m); textSize = 11f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#CC6A48F0")) }
        this.x = m.x * layer.width - size / 2
        this.y = m.y * layer.height - size / 2
      }
      var sx = 0f; var sy = 0f; var moved = false
      v.setOnTouchListener { _, e ->
        when (e.actionMasked) {
          MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; moved = false }
          MotionEvent.ACTION_MOVE -> {
            if (moved || Math.hypot((e.rawX - sx).toDouble(), (e.rawY - sy).toDouble()) > dp(8)) {
              moved = true
              m.x = (e.rawX / layer.width).coerceIn(0f, 1f)
              m.y = (e.rawY / layer.height).coerceIn(0f, 1f)
              v.x = m.x * layer.width - size / 2
              v.y = m.y * layer.height - size / 2
            }
          }
          MotionEvent.ACTION_UP -> when {
            moved -> save()
            e.eventTime - e.downTime > 600 -> { marks.remove(m); save(); render() }
            else -> cycle(m)
          }
        }
        true
      }
      layer.addView(v, FrameLayout.LayoutParams(size, size))
    }
  }
}
