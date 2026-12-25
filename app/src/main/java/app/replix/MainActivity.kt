package app.replix

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*

val DURATIONS = listOf(10, 15, 30, 60)
val QUALITIES = listOf("720p 30", "720p 60", "1080p 60")

class MainActivity : Activity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    show()
    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 1)
  }

  private fun show() {
    val p = getSharedPreferences("cfg", MODE_PRIVATE)
    fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    fun round(c: String) = GradientDrawable().apply { setColor(Color.parseColor(c)); cornerRadius = dp(16).toFloat() }
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(48), dp(24), dp(24)) }
    fun label(t: String, size: Float, color: String = "#A9A9BD") = TextView(this).apply { text = t; textSize = size; gravity = Gravity.CENTER; setTextColor(Color.parseColor(color)); setPadding(0, dp(14), 0, dp(8)) }.also { root.addView(it) }
    fun chips(names: List<String>, sel: Int, pick: (Int) -> Unit) {
      val r = LinearLayout(this)
      names.forEachIndexed { i, t ->
        r.addView(TextView(this).apply { text = t; gravity = Gravity.CENTER; setTextColor(Color.WHITE); background = round(if (i == sel) "#6A48F0" else "#1C1C29"); setOnClickListener { pick(i); show() } }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
      }
      root.addView(r)
    }
    root.addView(ImageView(this).apply { setImageResource(R.drawable.bubble) }, LinearLayout.LayoutParams(-1, dp(84)))
    label("Replix", 32f, "#FFFFFF")
    label("Duração do clipe", 14f)
    chips(DURATIONS.map { "$it s" }, DURATIONS.indexOf(p.getInt("secs", 30))) { p.edit().putInt("secs", DURATIONS[it]).apply() }
    label("Qualidade", 14f)
    chips(QUALITIES, p.getInt("q", 0)) { p.edit().putInt("q", it).apply() }
    label("No jogo: toque na bolinha pra clipar, segure pra configurar", 13f)
    root.addView(TextView(this).apply { text = "Ativar bolinha"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); background = round("#6A48F0"); setOnClickListener { start() } }, LinearLayout.LayoutParams(-1, dp(60)))
    label("Criado por saymongabriel411", 13f)
    setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0F0F17")); addView(root) })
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
