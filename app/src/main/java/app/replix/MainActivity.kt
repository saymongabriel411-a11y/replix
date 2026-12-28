package app.replix

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.*
import rikka.shizuku.Shizuku

val DURATIONS = listOf(10, 15, 30, 60)
private val RES_NAMES = listOf("240p", "360p", "420p", "720p", "1080p", "2K", "4K")
private val FPS_LIST = listOf(30, 60, 90, 120)

class Logo(c: Context, private val color: Int, private val ink: Int, animate: Boolean) : View(c) {
  private var t = if (animate) 0f else 1f
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  init { if (animate) ValueAnimator.ofFloat(0f, 1f).apply { duration = 900; addUpdateListener { t = it.animatedValue as Float; invalidate() }; start() } }
  override fun onDraw(c: Canvas) {
    val s = minOf(width, height) / 74f
    c.translate(width / 2f - 54 * s, height / 2f - 54 * s); c.scale(s, s)
    paint.style = Paint.Style.STROKE; paint.strokeWidth = 9f; paint.strokeCap = Paint.Cap.ROUND; paint.color = color
    c.drawArc(26f, 26f, 82f, 82f, 0f, 290f * minOf(1f, t * 1.4f), false, paint)
    val k = ((t - .6f) / .4f).coerceIn(0f, 1f)
    if (k > 0) {
      c.scale(k, k, 54f, 54f); paint.style = Paint.Style.FILL; paint.color = ink
      c.drawPath(Path().apply { moveTo(46f, 40f); lineTo(70f, 54f); lineTo(46f, 68f); close() }, paint)
    }
  }
}

class MainActivity : Activity() {
  private val p by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
  private val handler = Handler(Looper.getMainLooper())
  private val scroll by lazy { ScrollView(this).also { setContentView(it) } }
  private var page = 0
  private var dark = true
  private var glass = false
  private var waiting: String? = null
  private var tapped = ""
  private var entered = -1
  private var pulse: ObjectAnimator? = null

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    show()
    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 1)
  }

  override fun dispatchKeyEvent(e: KeyEvent): Boolean {
    val slot = waiting
    if (slot == null || e.action != KeyEvent.ACTION_DOWN || e.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e)
    var name = KeyEvent.keyCodeToString(e.keyCode).removePrefix("KEYCODE_")
    listOf("SHIFT", "CTRL", "ALT").forEach { m -> if (name == "${m}_LEFT") name = "LEFT$m"; if (name == "${m}_RIGHT") name = "RIGHT$m" }
    val key = "KEY_$name"
    val other = if (slot == "keySave") "keyMenu" else "keySave"
    if (p.getString(other, null) == key) Toast.makeText(this, "Essa tecla já está no outro atalho", Toast.LENGTH_SHORT).show() else p.edit().putString(slot, key).apply()
    waiting = null
    show()
    return true
  }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun ink() = if (dark) Color.WHITE else Color.rgb(24, 22, 40)
  private fun on(c: Int) = if (Color.luminance(c) > .35f) Color.BLACK else Color.WHITE
  private fun accent() = p.getInt("accent", Color.rgb(106, 72, 240))
  private fun btn() = p.getInt("btn", accent())
  private fun alpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
  private fun shift(c: Int): Int { val h = FloatArray(3); Color.colorToHSV(c, h); h[0] = (h[0] + 45) % 360; return Color.HSVToColor(h) }
  private fun gradient(a: Int, b: Int, r: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a, b)).apply { cornerRadius = dp(r).toFloat() }
  private fun pane(solid: Int, r: Int) = (if (glass) gradient(alpha(Color.WHITE, if (dark) 52 else 215), alpha(Color.WHITE, if (dark) 16 else 120), r) else gradient(solid, solid, r)).apply { setStroke(dp(1), if (glass) alpha(Color.WHITE, if (dark) 90 else 255) else alpha(accent(), 90)) }
  private fun text(t: String, size: Float, color: Int = ink()) = TextView(this).apply { text = t; textSize = size; gravity = Gravity.CENTER; setTextColor(color) }

  private fun button(t: String, sel: Boolean, f: () -> Unit): TextView {
    val idle = if (dark) Color.rgb(40, 36, 66) else Color.rgb(233, 230, 247)
    val view = text(t, 14f, if (sel) on(btn()) else ink())
    view.typeface = Typeface.DEFAULT_BOLD
    val shape = if (sel) gradient(alpha(btn(), if (glass) 205 else 255), alpha(shift(btn()), if (glass) 205 else 255), 18).apply { if (glass) setStroke(dp(1), alpha(Color.WHITE, 140)) } else pane(idle, 18)
    view.background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), shape, null)
    view.setOnTouchListener { v, e ->
      if (e.action == MotionEvent.ACTION_DOWN) v.animate().scaleX(.95f).scaleY(.95f).setDuration(100).start()
      if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setInterpolator(DecelerateInterpolator()).setDuration(180).start()
      false
    }
    view.setOnClickListener { tapped = t; handler.postDelayed({ f() }, 120) }
    if (sel && t == tapped) { tapped = ""; view.alpha = .5f; view.animate().alpha(1f).setDuration(250).start() }
    return view
  }

  private fun media(code: Int) {
    val am = getSystemService(AudioManager::class.java)
    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
  }

  private fun video(key: String, value: Int) { p.edit().putInt(key, value).putInt("lastQ", p.getInt("q", 0)).apply() }

  private fun show() {
    pulse?.cancel()
    val theme = p.getInt("theme", 0)
    glass = p.getBoolean("glass", false)
    dark = if (theme == 0) resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES else theme == 2
    val back = if (dark) Color.rgb(13, 11, 26) else Color.rgb(246, 244, 253)
    window.statusBarColor = back
    window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(24)) }
    var card = root
    fun add(v: View, h: Int = -2, top: Int = 10) = card.addView(v, LinearLayout.LayoutParams(-1, h).apply { topMargin = dp(top) })
    fun section(title: String) {
      card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(16)); background = pane(if (dark) Color.rgb(24, 21, 44) else Color.WHITE, 24) }
      card.addView(text(title, 16f).apply { gravity = Gravity.START; typeface = Typeface.DEFAULT_BOLD })
      root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
    }
    fun row(views: List<View>) = add(LinearLayout(this).apply { views.forEach { addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4); marginStart = dp(4) }) } })
    fun chips(names: List<String>, sel: Int, pick: (Int) -> Unit) = row(names.mapIndexed { i, t -> button(t, i == sel) { pick(i); show() } })
    fun hue(label: String, key: String, current: Int) {
      add(text(label, 13f))
      add(SeekBar(this).apply {
        max = 360
        val hsv = FloatArray(3); Color.colorToHSV(current, hsv); progress = hsv[0].toInt()
        thumbTintList = ColorStateList.valueOf(current)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) {}
          override fun onStartTrackingTouch(s: SeekBar) {}
          override fun onStopTrackingTouch(s: SeekBar) { p.edit().putInt(key, Color.HSVToColor(floatArrayOf(s.progress.toFloat(), .75f, .92f))).apply(); show() }
        })
      })
    }

    val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(18), 0, dp(18)); background = gradient(accent(), shift(accent()), 30) }
    header.addView(Logo(this, on(accent()), on(accent()), entered == -1), LinearLayout.LayoutParams(-1, dp(84)))
    header.addView(text("Replix", 32f, on(accent())).apply { typeface = Typeface.DEFAULT_BOLD })
    add(header, top = 0)
    row(listOf("Gravar", "Aparência", "Sobre o app").mapIndexed { i, t -> button(t, i == page) { page = i; show() } })
    when (page) {
      0 -> {
        section("Modo")
        chips(listOf("Clipe", "Gravação normal"), if (p.getBoolean("normal", false)) 1 else 0) { p.edit().putBoolean("normal", it == 1).apply() }
        section("Duração do clipe")
        chips(DURATIONS.map { "$it s" }, DURATIONS.indexOf(p.getInt("secs", 30))) { p.edit().putInt("secs", DURATIONS[it]).apply() }
        section("Resolução")
        RES_NAMES.indices.chunked(4).forEach { line -> row(line.map { n -> button(RES_NAMES[n], n == p.getInt("res", 3)) { video("res", n); show() } }) }
        add(text("Atenção: resoluções e FPS altos podem causar travamentos em aparelhos mais simples.", 12f, Color.GRAY))
        section("FPS")
        chips(FPS_LIST.map { "$it" }, FPS_LIST.indexOf(p.getInt("fps", 30))) { video("fps", FPS_LIST[it]) }
        section("Spotify")
        row(listOf(button("⏮", false) { media(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }, button("⏯", false) { media(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }, button("⏭", false) { media(KeyEvent.KEYCODE_MEDIA_NEXT) }, button("Abrir", false) {
          val open = packageManager.getLaunchIntentForPackage("com.spotify.music")
          if (open == null) Toast.makeText(this, "Spotify não instalado", Toast.LENGTH_SHORT).show() else startActivity(open)
        }))
        chips(listOf("Com música", "Sem música"), if (p.getBoolean("music", false)) 0 else 1) { p.edit().putBoolean("music", it == 0).apply() }
        section("Atalhos do mobilador (Shizuku)")
        add(text("Atenção, usuários de mobilador: não atribua aos atalhos uma tecla já utilizada no seu mapeador ou no jogo. Isso pode salvar um clipe ou abrir o menu involuntariamente.", 12f, Color.GRAY))
        listOf("keySave" to "Salvar clipe", "keyMenu" to "Abrir menu").forEach { (slot, title) ->
          val current = if (waiting == slot) "aperte uma tecla" else p.getString(slot, null)?.substringAfter('_') ?: "sem tecla"
          row(listOf(button("$title: $current", waiting == slot) { waiting = slot; show() }))
        }
        row(listOf(button("Limpar atalhos", false) { waiting = null; p.edit().remove("keySave").remove("keyMenu").apply(); show() }, button("Liberar Shizuku", false) {
          val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
          if (!alive) Toast.makeText(this, "Abra o Shizuku e inicie o serviço", Toast.LENGTH_LONG).show()
          else if (!Screen.ready()) Shizuku.requestPermission(3)
          else Toast.makeText(this, "Shizuku liberado", Toast.LENGTH_SHORT).show()
        }))
        section("Tela (precisa do Shizuku)")
        val fields = listOf("w" to "Largura", "h" to "Altura", "dpi" to "DPI").map { (key, hint) ->
          EditText(this).apply { this.hint = hint; inputType = InputType.TYPE_CLASS_NUMBER; gravity = Gravity.CENTER; setTextColor(ink()); setHintTextColor(Color.GRAY); if (p.getInt(key, 0) > 0) setText("${p.getInt(key, 0)}"); tag = key }
        }
        row(fields)
        row(listOf(button("Aplicar", true) {
          p.edit().apply { fields.forEach { putInt(it.tag as String, it.text.toString().toIntOrNull() ?: 0) } }.apply()
          applyScreen()
        }, button("Restaurar", false) { Thread { Screen.reset() }.start() }))
        card = root
        val go = button("▶  Ativar bolinha", true) { start() }
        go.textSize = 18f
        add(go, dp(62), 18)
        pulse = ObjectAnimator.ofFloat(go, "alpha", 1f, .85f).apply { duration = 1200; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start() }
        add(text("Toque: gravar ou clipar. Segure: ajustes.", 12f, Color.GRAY))
      }
      1 -> {
        section("Tema")
        chips(listOf("Do celular", "Claro", "Escuro"), theme) { p.edit().putInt("theme", it).apply() }
        section("Estilo")
        chips(listOf("Normal", "Vidro líquido"), if (glass) 1 else 0) { p.edit().putBoolean("glass", it == 1).apply() }
        section("Cores")
        hue("Cor da interface", "accent", accent())
        hue("Cor dos botões", "btn", btn())
        add(button("Voltar ao padrão", false) { p.edit().remove("accent").remove("btn").apply(); show() }, dp(46))
      }
      else -> {
        section("Sobre o app")
        add(text("Replix: gravador de tela e clipes.\nCriado por saymongabriel411", 14f))
      }
    }
    if (entered != page) {
      entered = page
      for (i in 0 until root.childCount) root.getChildAt(i).apply { alpha = 0f; translationY = dp(24).toFloat(); animate().alpha(1f).translationY(0f).setStartDelay(i * 50L).setDuration(300).start() }
    }
    if (glass) scroll.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, if (dark) intArrayOf(Color.rgb(12, 10, 28), alpha(accent(), 150), alpha(shift(accent()), 110)) else intArrayOf(Color.WHITE, alpha(accent(), 90), alpha(shift(accent()), 90))) else scroll.setBackgroundColor(back)
    scroll.removeAllViews()
    scroll.addView(root)
  }

  private fun applyScreen() {
    fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return toast("Abra o Shizuku e inicie o serviço")
    if (!Screen.ready()) return Shizuku.requestPermission(3)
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
