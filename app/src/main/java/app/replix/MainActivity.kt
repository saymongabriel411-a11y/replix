package app.replix

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.*
import rikka.shizuku.Shizuku

val DURATIONS = listOf(10, 15, 30, 60)
val QUALITIES = listOf("720p 30", "720p 60", "1080p 60")

class MainActivity : Activity() {
  private val p by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
  private val handler = Handler(Looper.getMainLooper())

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    show(true)
    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 1)
  }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(vararg c: String) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, c.map { Color.parseColor(it) }.toIntArray()).apply { cornerRadius = dp(18).toFloat() }
  private fun text(t: String, size: Float, color: String = "#FFFFFF") = TextView(this).apply { text = t; textSize = size; gravity = Gravity.CENTER; setTextColor(Color.parseColor(color)) }
  private fun button(t: String, on: Boolean, f: () -> Unit) = text(t, 15f).apply { background = if (on) round("#6A48F0", "#9B4DF5") else round("#242436", "#242436"); setOnClickListener { v -> v.animate().scaleX(.94f).scaleY(.94f).setDuration(60).withEndAction { v.scaleX = 1f; v.scaleY = 1f; f() } } }

  private fun show(animate: Boolean = false) {
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(36), dp(18), dp(24)) }
    var card = root
    fun section(title: String) {
      card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(14)); background = round("#171724", "#1C1A2E") }
      card.addView(text(title, 13f, "#A9A9BD"), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
      root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }
    fun row(views: List<android.view.View>) = card.addView(LinearLayout(this).apply { views.forEach { addView(it, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(4); marginStart = dp(4) }) } }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
    fun chips(names: List<String>, sel: Int, pick: (Int) -> Unit) = row(names.mapIndexed { i, t -> button(t, i == sel) { pick(i); show() } })

    root.addView(ImageView(this).apply { setImageResource(R.drawable.bubble) }, LinearLayout.LayoutParams(-1, dp(80)))
    root.addView(text("Replix", 30f))
    section("Modo")
    chips(listOf("Clipe", "Gravação normal"), if (p.getBoolean("normal", false)) 1 else 0) { p.edit().putBoolean("normal", it == 1).apply() }
    section("Duração do clipe")
    chips(DURATIONS.map { "$it s" }, DURATIONS.indexOf(p.getInt("secs", 30))) { p.edit().putInt("secs", DURATIONS[it]).apply() }
    section("Qualidade")
    chips(QUALITIES, p.getInt("q", 0)) { p.edit().putInt("q", it).apply() }
    section("Tela (precisa do Shizuku)")
    val fields = listOf("w" to "Largura", "h" to "Altura", "dpi" to "DPI").map { (key, hint) ->
      EditText(this).apply { this.hint = hint; inputType = InputType.TYPE_CLASS_NUMBER; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); if (p.getInt(key, 0) > 0) setText("${p.getInt(key, 0)}"); tag = key }
    }
    row(fields)
    row(listOf(button("Aplicar", true) {
      p.edit().apply { fields.forEach { putInt(it.tag as String, it.text.toString().toIntOrNull() ?: 0) } }.apply()
      applyScreen()
    }, button("Restaurar", false) { Thread { Screen.reset() }.start() }))
    section("Mapeador (precisa do Shizuku)")
    chips(listOf("Perfil 1", "Perfil 2", "Perfil 3"), p.getInt("slot", 0)) { p.edit().putInt("slot", it).apply() }
    row(listOf(button("Editar botões", false) { startActivity(Intent(this, EditorActivity::class.java).putExtra("slot", p.getInt("slot", 0))) }))
    row(listOf(button("Ativar", true) { startMapper() }, button("Desativar", false) { Mapping.stop(); toast("Mapeador desligado") }))
    card.addView(text("Pode ir contra as regras do jogo e causar ban.", 12f, "#FFB4B4"))
    root.addView(button("Ativar bolinha", true) { start() }, LinearLayout.LayoutParams(-1, dp(58)).apply { topMargin = dp(16) })
    root.addView(text("Toque: gravar ou clipar. Segure: ajustes.\nCriado por saymongabriel411", 12f, "#A9A9BD"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
    if (animate) for (i in 0 until root.childCount) root.getChildAt(i).apply { alpha = 0f; translationY = dp(16).toFloat(); animate().alpha(1f).translationY(0f).setStartDelay(i * 45L).duration = 220 }
    setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0F0F17")); addView(root) })
  }

  private fun toast(t: String) = Toast.makeText(applicationContext, t, Toast.LENGTH_LONG).show()

  private fun shizuku(): Boolean {
    if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) { toast("Abra o Shizuku e inicie o serviço"); return false }
    if (!Screen.ready()) { Shizuku.requestPermission(3); return false }
    return true
  }

  private fun startMapper() {
    if (!shizuku()) return
    val cfg = getSharedPreferences("map", MODE_PRIVATE).getString("p${p.getInt("slot", 0)}", "")!!
    if (cfg.isEmpty()) return toast("Adicione os botões primeiro")
    Mapping.start(applicationContext, cfg) { toast(it) }
  }

  private fun applyScreen() {
    if (!shizuku()) return
    if (!Screen.apply(this)) { Screen.reset(); return toast("Valores inválidos: largura 480-1440, altura 800-3200, DPI 200-640") }
    val undo = Runnable { Screen.reset() }
    handler.postDelayed(undo, 12000)
    AlertDialog.Builder(this).setMessage("Manter essa tela? Volta ao normal em 12 segundos.")
      .setPositiveButton("Manter") { _, _ -> handler.removeCallbacks(undo) }
      .setNegativeButton("Voltar") { _, _ -> handler.removeCallbacks(undo); Screen.reset() }.show()
  }

  private fun start() {
    if (!Settings.canDrawOverlays(this)) {
      startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
      return
    }
    startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 2)
  }

  override fun onActivityResult(req: Int, res: Int, data: Intent?) {
    if (req == 2 && res == RESULT_OK && data != null) {
      startForegroundService(Intent(this, ClipService::class.java).putExtra("code", res).putExtra("data", data))
      moveTaskToBack(true)
    }
  }
}
