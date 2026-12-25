package app.replix

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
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
    val p = getSharedPreferences("cfg", MODE_PRIVATE)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(60, 110, 60, 60); setBackgroundColor(Color.parseColor("#0F0F17")) }
    fun label(t: String, size: Float) = TextView(this).apply { text = t; textSize = size; setTextColor(Color.WHITE); setPadding(0, 30, 0, 16) }.also { root.addView(it) }
    fun button(t: String, f: (Button) -> Unit) = Button(this).apply { text = t; isAllCaps = false; setTextColor(Color.WHITE); background.setTint(Color.parseColor("#6A48F0")); setOnClickListener { f(this) } }.also { root.addView(it) }
    label("Replix", 34f)
    label("Duração do clipe", 14f)
    button("${p.getInt("secs", 30)} s") { val n = DURATIONS[(DURATIONS.indexOf(p.getInt("secs", 30)) + 1) % 4]; p.edit().putInt("secs", n).apply(); it.text = "$n s" }
    label("Qualidade", 14f)
    button(QUALITIES[p.getInt("q", 0)]) { val n = (p.getInt("q", 0) + 1) % 3; p.edit().putInt("q", n).apply(); it.text = QUALITIES[n] }
    label("Toque nos botões pra trocar", 13f)
    button("Ativar bolinha") { start() }
    label("Criado por saymongabriel411", 13f).gravity = Gravity.CENTER
    setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0F0F17")); addView(root) })
    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 1)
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
