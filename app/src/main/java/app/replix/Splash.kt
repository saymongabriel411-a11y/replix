package app.replix

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

class Splash : Activity() {
  private val handler = Handler(Looper.getMainLooper())
  private val open = Runnable { startActivity(Intent(this, MainActivity::class.java)); finish() }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val accent = getSharedPreferences("cfg", MODE_PRIVATE).getInt("accent", Color.rgb(106, 72, 240))
    val d = resources.displayMetrics.density
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.rgb(15, 14, 24)) }
    val logo = Logo(this, accent, Color.WHITE, true)
    val name = TextView(this).apply { text = "Replix"; textSize = 34f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); alpha = 0f; translationY = 20 * d }
    root.addView(logo, LinearLayout.LayoutParams(-1, (160 * d).toInt()))
    root.addView(name)
    setContentView(root)
    logo.rotation = -90f
    logo.animate().rotation(0f).setDuration(900).start()
    name.animate().alpha(1f).translationY(0f).setStartDelay(800).setDuration(350).start()
  }

  override fun onResume() { super.onResume(); handler.postDelayed(open, 1500) }
  override fun onPause() { super.onPause(); handler.removeCallbacks(open) }
}
