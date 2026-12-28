package app.replix

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

class Sample(val data: ByteArray, val pts: Long, val flags: Int)

class Track {
  var format: MediaFormat? = null
  private val samples = ArrayDeque<Sample>()
  @Synchronized fun add(s: Sample, keepUs: Long) {
    samples.addLast(s)
    while (samples.first().pts < s.pts - keepUs) samples.removeFirst()
  }
  @Synchronized fun copy() = samples.toList()
}

private val HEIGHTS = listOf(240, 360, 420, 720, 1080, 1440, 2160)
private val NAMES = listOf("240p", "360p", "420p", "720p", "1080p", "2K", "4K")
private val FPS = listOf(30, 60, 90, 120)
private const val SPOTIFY = "com.spotify.music"

private fun keyListener(onKey: (String) -> Unit): Process? = runCatching {
  val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
  m.isAccessible = true
  val process = m.invoke(null, arrayOf("getevent", "-ql"), null, null) as Process
  val pattern = Regex("EV_KEY\\s+((KEY|BTN)_\\S+)\\s+DOWN")
  thread {
    runCatching {
      process.inputStream.bufferedReader().forEachLine { line ->
        val k = pattern.find(line)?.groupValues?.get(1)
        if (k != null && k != "BTN_TOUCH" && !k.startsWith("BTN_TOOL")) onKey(k)
      }
    }
  }
  process
}.getOrNull()

class ClipService : Service() {
  private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
  private var projection: MediaProjection? = null
  private var display: VirtualDisplay? = null
  private var video = Track()
  private val audio = Track()
  @Volatile private var running = true
  @Volatile private var videoOn = false
  @Volatile private var mic = false
  private var videoThread: Thread? = null
  private var audioThread: Thread? = null
  private var bubble: View? = null
  private var monitor: Monitor? = null
  private var keys: Process? = null
  private var waiting: String? = null
  @Volatile private var rec: Rec? = null

  private fun record(dot: ImageView) {
    val r = rec
    if (r != null) {
      rec = null; dot.setImageResource(R.drawable.bubble)
      toast(if (r.close()) "Vídeo salvo em Movies/Replix" else "Nada foi gravado")
      return
    }
    val vf = video.format ?: return toast("Espere um instante")
    rec = runCatching { Rec(this, vf, audio.format) }.getOrNull() ?: return toast("Não deu pra gravar")
    dot.setImageResource(R.drawable.bubble_rec)
  }

  override fun onBind(i: Intent?): IBinder? = null
  private fun keepUs() = (prefs.getInt("secs", 30) + 2) * 1_000_000L
  private fun allowed() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == 0

  override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
    if (projection != null || i == null) return START_NOT_STICKY
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("rec", "Gravação", NotificationManager.IMPORTANCE_LOW))
    var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    if (Build.VERSION.SDK_INT >= 30 && allowed()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    startForeground(1, Notification.Builder(this, "rec").setContentTitle("Replix gravando").setSmallIcon(android.R.drawable.ic_media_play).build(), type)
    @Suppress("DEPRECATION") val data = i.getParcelableExtra<Intent>("data")!!
    projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), data)
    projection!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, Handler(Looper.getMainLooper()))
    val q = prefs.getInt("q", 0)
    if (q != prefs.getInt("lastQ", -1)) prefs.edit().putInt("lastQ", q).putInt("res", if (q == 2) 4 else 3).putInt("fps", if (q == 0) 30 else 60).apply()
    startVideo()
    if (allowed()) audioThread = thread { recordAudio() }
    showBubble()
    return START_NOT_STICKY
  }

  private fun encoder(height: Int, fps: Int): Pair<MediaCodec, MediaFormat> {
    val m = resources.displayMetrics
    val long = maxOf(m.widthPixels, m.heightPixels)
    val short = minOf(m.widthPixels, m.heightPixels)
    var w = (height * long / short) / 16 * 16
    var h = height
    if (w > 3840) { w = 3840; h = (3840 * short / long) / 16 * 16 }
    val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
      setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * fps / 8).coerceIn(1_000_000L, 24_000_000L).toInt())
      setInteger(MediaFormat.KEY_FRAME_RATE, fps)
      setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
      setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
    }
    val codec = MediaCodec.createEncoderByType("video/avc")
    try { codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) } catch (e: Exception) { codec.release(); throw e }
    return codec to format
  }

  private fun startVideo() {
    val (codec, format) = runCatching { encoder(HEIGHTS[prefs.getInt("res", 3)], prefs.getInt("fps", 30)) }.getOrElse {
      toast("Seu celular não aguenta essa opção. Voltando para 720p 30")
      prefs.edit().putInt("res", 3).putInt("fps", 30).apply()
      encoder(720, 30)
    }
    val w = format.getInteger(MediaFormat.KEY_WIDTH)
    val h = format.getInteger(MediaFormat.KEY_HEIGHT)
    val dpi = resources.displayMetrics.densityDpi
    val surface = codec.createInputSurface()
    codec.start()
    video = Track()
    val d = display
    if (d == null) display = projection!!.createVirtualDisplay("replix", w, h, dpi, 0, surface, null, null)
    else { d.resize(w, h, dpi); d.surface = surface }
    videoOn = true
    val track = video
    videoThread = thread {
      val info = MediaCodec.BufferInfo()
      while (videoOn) drain(codec, info, track, 10_000)
      display?.surface = null
      codec.stop(); codec.release(); surface.release()
    }
  }

  private fun stopVideo() { videoOn = false; videoThread?.join() }

  private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo, t: Track, wait: Long) {
    var i = c.dequeueOutputBuffer(info, wait)
    while (i != MediaCodec.INFO_TRY_AGAIN_LATER) {
      if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) t.format = c.outputFormat
      else if (i >= 0) {
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
          val bytes = ByteArray(info.size)
          c.getOutputBuffer(i)!!.apply { position(info.offset); get(bytes) }
          t.add(Sample(bytes, info.presentationTimeUs, info.flags), keepUs())
          rec?.write(t === audio, bytes, info.presentationTimeUs, info.flags)
        }
        c.releaseOutputBuffer(i, false)
      }
      i = c.dequeueOutputBuffer(info, 0)
    }
  }

  @SuppressLint("MissingPermission")
  private fun gameRecord(pcm: AudioFormat, music: Boolean): AudioRecord {
    val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_MEDIA)
    if (!music) runCatching { cfg.excludeUid(packageManager.getPackageUid(SPOTIFY, 0)) }
    return AudioRecord.Builder().setAudioFormat(pcm).setBufferSizeInBytes(65536).setAudioPlaybackCaptureConfig(cfg.build()).build().also { it.startRecording() }
  }

  @SuppressLint("MissingPermission")
  private fun recordAudio() {
    val pcm = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
    var music = prefs.getBoolean("music", false)
    var game = gameRecord(pcm, music)
    var voice: AudioRecord? = null
    val format = MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 2).apply {
      setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
      setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
    }
    val codec = MediaCodec.createEncoderByType("audio/mp4a-latm")
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    codec.start()
    val a = ShortArray(2048)
    val b = ShortArray(2048)
    val info = MediaCodec.BufferInfo()
    while (running) {
      if (music != prefs.getBoolean("music", false)) { music = !music; game.release(); game = gameRecord(pcm, music) }
      val n = game.read(a, 0, a.size)
      if (n <= 0) continue
      if (mic && voice == null) voice = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(pcm).setBufferSizeInBytes(65536).build().also { it.startRecording() }
      if (!mic) { voice?.release(); voice = null }
      val v = voice?.read(b, 0, n, AudioRecord.READ_NON_BLOCKING) ?: 0
      for (k in 0 until v) a[k] = (a[k] + b[k]).coerceIn(-32768, 32767).toShort()
      val i = codec.dequeueInputBuffer(10_000)
      if (i >= 0) {
        codec.getInputBuffer(i)!!.apply { clear(); order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(a, 0, n) }
        codec.queueInputBuffer(i, 0, n * 2, System.nanoTime() / 1000 - n * 1_000_000L / 88200, 0)
      }
      drain(codec, info, audio, 0)
    }
    voice?.release(); game.release(); codec.stop(); codec.release()
  }

  private fun save() {
    val secs = prefs.getInt("secs", 30)
    val v = video.copy(); val a = audio.copy()
    val vf = video.format; val af = audio.format
    thread {
      val frames = v.filter { it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 }
      val first = frames.firstOrNull { it.pts >= v.last().pts - secs * 1_000_000L } ?: frames.lastOrNull()
      if (first == null || vf == null) return@thread toast("Espere um instante e tente de novo")
      try {
        val values = ContentValues().apply {
          put(MediaStore.Video.Media.DISPLAY_NAME, "replix_${System.currentTimeMillis()}.mp4")
          put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
          put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Replix")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
        contentResolver.openFileDescriptor(uri, "rw")!!.use { fd ->
          val mux = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
          val vt = mux.addTrack(vf)
          val at = if (af != null && a.isNotEmpty()) mux.addTrack(af) else -1
          mux.start()
          fun write(track: Int, list: List<Sample>) {
            var last = -1L
            for (s in list) if (s.pts >= first.pts) {
              last = maxOf(last + 1, s.pts - first.pts)
              val info = MediaCodec.BufferInfo().apply { set(0, s.data.size, last, s.flags) }
              mux.writeSampleData(track, java.nio.ByteBuffer.wrap(s.data), info)
            }
          }
          write(vt, v)
          if (at >= 0) write(at, a)
          mux.stop(); mux.release()
        }
        toast("Clipe salvo em Movies/Replix")
      } catch (e: Exception) { toast("Erro ao salvar: ${e.message}") }
    }
  }

  private fun toast(t: String) { Handler(Looper.getMainLooper()).post { Toast.makeText(this, t, Toast.LENGTH_SHORT).show() } }

  private fun media(code: Int) {
    val am = getSystemService(AudioManager::class.java)
    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun showBubble() {
    val wm = getSystemService(WindowManager::class.java)
    val mon = Monitor(this).also { monitor = it }
    fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    val accent = prefs.getInt("btn", prefs.getInt("accent", Color.rgb(106, 72, 240)))
    val onAccent = if (Color.luminance(accent) > .35f) Color.BLACK else Color.WHITE
    fun round(c: Int, r: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }
    val params = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = prefs.getInt("bx", 20); y = prefs.getInt("by", 200) }
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val dot = ImageView(this).apply { setImageResource(R.drawable.bubble); alpha = prefs.getInt("alpha", 90) / 100f }
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(14)) }
    val panel = ScrollView(this).apply { background = round(Color.parseColor("#F515122B"), 24).apply { setStroke(dp(2), accent) }; visibility = View.GONE; addView(list) }
    fun label(t: String) = TextView(this).apply { text = t; textSize = 13f; setTextColor(Color.parseColor("#C9C5E8")); setPadding(0, dp(12), 0, dp(6)) }.also { list.addView(it) }
    fun chip(t: String, on: Boolean, f: () -> Unit) = TextView(this).apply { text = t; textSize = 13f; gravity = Gravity.CENTER; setTextColor(if (on) onAccent else Color.WHITE); background = round(if (on) accent else Color.parseColor("#2A2645"), 14); setOnClickListener { v -> v.animate().scaleX(.9f).scaleY(.9f).setDuration(60).withEndAction { v.scaleX = 1f; v.scaleY = 1f; f() } } }
    fun row(views: List<View>) = LinearLayout(this).also { r -> views.forEach { r.addView(it, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(4) }) }; list.addView(r, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) }) }
    fun slider(title: String, key: String, def: Int, min: Int, max: Int, apply: (Int) -> Unit) {
      label(title)
      list.addView(SeekBar(this).apply {
        this.max = max - min; progress = prefs.getInt(key, def) - min
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) { if (user) { prefs.edit().putInt(key, v + min).apply(); apply(v + min) } }
          override fun onStartTrackingTouch(b: SeekBar) {}
          override fun onStopTrackingTouch(b: SeekBar) { prefs.edit().putInt(key, b.progress + min).commit() }
        })
      })
    }
    fun clip() {
      if (prefs.getBoolean("normal", false)) record(dot) else save()
      dot.animate().scaleX(1.3f).scaleY(1.3f).setDuration(120).withEndAction { dot.animate().scaleX(1f).scaleY(1f).duration = 120 }
    }
    var refresh: () -> Unit = {}
    var openMenu: () -> Unit = {}
    fun listen(): Boolean {
      if (keys == null && Screen.ready()) keys = keyListener { k ->
        dot.post {
          val slot = waiting
          if (slot != null) {
            waiting = null
            val other = if (slot == "keySave") "keyMenu" else "keySave"
            if (prefs.getString(other, null) == k) toast("Essa tecla já está no outro atalho") else prefs.edit().putString(slot, k).apply()
            refresh()
          } else if (k == prefs.getString("keySave", null)) clip()
          else if (k == prefs.getString("keyMenu", null)) openMenu()
        }
      }
      return keys != null
    }
    fun build() {
      list.removeAllViews()
      fun video(key: String, value: Int) {
        if (rec != null) return toast("Pare a gravação primeiro")
        prefs.edit().putInt(key, value).apply(); stopVideo(); startVideo(); build()
      }
      label("Modo")
      row(listOf("Clipe", "Normal").mapIndexed { n, t -> chip(t, (n == 1) == prefs.getBoolean("normal", false)) { if (rec == null) { prefs.edit().putBoolean("normal", n == 1).apply(); build() } } })
      label("Duração do clipe")
      row(DURATIONS.map { n -> chip("$n s", n == prefs.getInt("secs", 30)) { prefs.edit().putInt("secs", n).apply(); build() } })
      label("Resolução (altas podem travar)")
      NAMES.indices.chunked(4).forEach { line -> row(line.map { n -> chip(NAMES[n], n == prefs.getInt("res", 3)) { video("res", n) } }) }
      label("FPS")
      row(FPS.map { n -> chip("$n", n == prefs.getInt("fps", 30)) { video("fps", n) } })
      label("Monitor de desempenho")
      fun toggleChip(t: String, key: String, def: Boolean) = chip(t, prefs.getBoolean(key, def)) { prefs.edit().putBoolean(key, !prefs.getBoolean(key, def)).apply(); mon.update(); build() }
      row(listOf(toggleChip("Ligar monitor", "monOn", false), toggleChip("Travar posição", "monLock", false)))
      row(listOf(toggleChip("FPS", "monFps", true), toggleChip("Temp", "monTemp", true), toggleChip("RAM", "monRam", true)))
      row(listOf(toggleChip("Bateria", "monBat", false), toggleChip("Hora", "monTime", false), toggleChip("Em linha", "monRow", true)))
      row(listOf(chip("Fundo transparente", prefs.getInt("monBg", 60) == 0) { prefs.edit().putInt("monBg", if (prefs.getInt("monBg", 60) == 0) 60 else 0).apply(); mon.update(); build() }))
      row(listOf("Branco" to Color.WHITE, "Verde" to Color.GREEN, "Amarelo" to Color.YELLOW, "Ciano" to Color.CYAN).map { (name, color) -> chip(name, prefs.getInt("monColor", Color.WHITE) == color) { prefs.edit().putInt("monColor", color).apply(); mon.update(); build() } })
      slider("Opacidade do fundo do monitor", "monBg", 60, 0, 100) { mon.update() }
      slider("Tamanho do monitor", "monSize", 12, 9, 22) { mon.update() }
      label("O FPS precisa do Shizuku liberado. A temperatura é a da bateria.")
      label("Spotify")
      row(listOf(chip("⏮", false) { media(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }, chip("⏯", false) { media(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }, chip("⏭", false) { media(KeyEvent.KEYCODE_MEDIA_NEXT) }, chip("Abrir", false) {
        val open = packageManager.getLaunchIntentForPackage(SPOTIFY)
        if (open == null) toast("Spotify não instalado") else startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      }))
      val music = prefs.getBoolean("music", false)
      row(listOf(chip("Com música", music) { prefs.edit().putBoolean("music", true).apply(); build() }, chip("Sem música", !music) { prefs.edit().putBoolean("music", false).apply(); build() }))
      label("Atalhos do mobilador (Shizuku)")
      label("Atenção, usuários de mobilador: não atribua aos atalhos uma tecla já utilizada no seu mapeador ou no jogo. Isso pode salvar um clipe ou abrir o menu involuntariamente.")
      listOf("keySave" to "Salvar clipe", "keyMenu" to "Abrir menu").forEach { (slot, title) ->
        val current = if (waiting == slot) "aperte uma tecla" else prefs.getString(slot, null)?.substringAfter('_') ?: "sem tecla"
        row(listOf(chip("$title: $current", waiting == slot) { if (listen()) { waiting = slot; build() } else toast("Libere o Shizuku no app, em Tela > Aplicar") }))
      }
      row(listOf(chip("Limpar atalhos", false) { waiting = null; prefs.edit().remove("keySave").remove("keyMenu").apply(); build() }))
      label("Tela (Shizuku)")
      row(listOf(chip("Aplicar", false) { if (Screen.ready()) thread { if (!Screen.apply(this)) toast("Ajuste os valores no app") } else toast("Libere o Shizuku no app") }, chip("Normal", false) { thread { Screen.reset() } }))
      label("Controles")
      row(listOf(chip(if (mic) "Mic ligado" else "Mic desligado", mic) { if (allowed()) { mic = !mic; build() } }, chip("Parar", false) { stopSelf() }))
      slider("Tamanho da bolinha", "size", 56, 36, 90) { dot.layoutParams = LinearLayout.LayoutParams(dp(it), dp(it)) }
      slider("Transparência", "alpha", 90, 30, 100) { dot.alpha = it / 100f }
    }
    fun toggle() {
      if (panel.visibility == View.VISIBLE) { panel.visibility = View.GONE; waiting = null; return }
      build()
      panel.layoutParams = LinearLayout.LayoutParams(dp(290), minOf(dp(380), resources.displayMetrics.heightPixels * 7 / 10))
      panel.visibility = View.VISIBLE
      panel.alpha = 0f; panel.scaleX = .85f; panel.scaleY = .85f; panel.pivotX = 0f; panel.pivotY = 0f
      panel.animate().alpha(1f).scaleX(1f).scaleY(1f).duration = 180
    }
    refresh = { build() }
    openMenu = { toggle() }
    val size = prefs.getInt("size", 56)
    box.addView(dot, LinearLayout.LayoutParams(dp(size), dp(size)))
    box.addView(panel)
    val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onSingleTapUp(e: MotionEvent): Boolean {
        if (panel.visibility == View.VISIBLE) toggle() else clip()
        return true
      }
      override fun onLongPress(e: MotionEvent) = toggle()
    })
    var dx = 0f; var dy = 0f; var sx = 0f; var sy = 0f; var moved = false
    val slop = ViewConfiguration.get(this).scaledTouchSlop
    dot.setOnTouchListener { _, e ->
      gestures.onTouchEvent(e)
      if (e.action == MotionEvent.ACTION_DOWN) { sx = e.rawX; sy = e.rawY; dx = e.rawX - params.x; dy = e.rawY - params.y; moved = false }
      if (e.action == MotionEvent.ACTION_MOVE && (moved || Math.abs(e.rawX - sx) + Math.abs(e.rawY - sy) > slop * 2)) {
        moved = true; params.x = (e.rawX - dx).toInt(); params.y = (e.rawY - dy).toInt(); wm.updateViewLayout(box, params)
      }
      if (e.action == MotionEvent.ACTION_UP && moved) prefs.edit().putInt("bx", params.x).putInt("by", params.y).apply()
      true
    }
    wm.addView(box, params)
    bubble = box
    mon.update()
    listen()
  }

  override fun onDestroy() {
    running = false
    monitor?.hide()
    keys?.destroy()
    stopVideo()
    audioThread?.join(1000)
    rec?.close(); rec = null
    if (Screen.ready()) Screen.reset()
    display?.release()
    projection?.stop()
    bubble?.let { getSystemService(WindowManager::class.java).removeView(it) }
  }
}
