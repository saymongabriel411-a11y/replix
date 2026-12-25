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
  @Volatile private var rec: Rec? = null
  private var pulse: android.animation.ObjectAnimator? = null

  private fun record(dot: ImageView) {
    val r = rec
    if (r != null) {
      rec = null; pulse?.cancel(); dot.scaleX = 1f; dot.scaleY = 1f; dot.setImageResource(R.drawable.bubble)
      toast(if (r.close()) "Vídeo salvo em Movies/Replix" else "Nada foi gravado")
      return
    }
    val vf = video.format ?: return toast("Espere um instante")
    rec = runCatching { Rec(this, vf, audio.format) }.getOrNull() ?: return toast("Não deu pra gravar")
    dot.setImageResource(R.drawable.bubble_rec)
    pulse = android.animation.ObjectAnimator.ofPropertyValuesHolder(dot, android.animation.PropertyValuesHolder.ofFloat("scaleX", 1f, 1.1f), android.animation.PropertyValuesHolder.ofFloat("scaleY", 1f, 1.1f)).apply { duration = 700; repeatCount = -1; repeatMode = 2; start() }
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
    startVideo()
    if (allowed()) audioThread = thread { recordAudio() }
    showBubble()
    return START_NOT_STICKY
  }

  private fun startVideo() {
    val m = resources.displayMetrics
    val long = maxOf(m.widthPixels, m.heightPixels)
    val short = minOf(m.widthPixels, m.heightPixels)
    val q = prefs.getInt("q", 0)
    val h = if (q == 2) 1080 else 720
    val w = (h * long / short) / 16 * 16
    val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
      setInteger(MediaFormat.KEY_BIT_RATE, listOf(6, 9, 14)[q] * 1_000_000)
      setInteger(MediaFormat.KEY_FRAME_RATE, if (q == 0) 30 else 60)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
      setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
    }
    val codec = MediaCodec.createEncoderByType("video/avc")
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    val surface = codec.createInputSurface()
    codec.start()
    video = Track()
    val d = display
    if (d == null) display = projection!!.createVirtualDisplay("replix", w, h, m.densityDpi, 0, surface, null, null)
    else { d.resize(w, h, m.densityDpi); d.surface = surface }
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
  private fun recordAudio() {
    val pcm = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
    val game = AudioRecord.Builder().setAudioFormat(pcm).setBufferSizeInBytes(65536).setAudioPlaybackCaptureConfig(
      AudioPlaybackCaptureConfiguration.Builder(projection!!).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_MEDIA).build()).build()
    var voice: AudioRecord? = null
    val format = MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 2).apply {
      setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
      setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
    }
    val codec = MediaCodec.createEncoderByType("audio/mp4a-latm")
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    codec.start()
    game.startRecording()
    val a = ShortArray(2048)
    val b = ShortArray(2048)
    val info = MediaCodec.BufferInfo()
    while (running) {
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
      val keys = v.filter { it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 }
      val first = keys.firstOrNull { it.pts >= v.last().pts - secs * 1_000_000L } ?: keys.lastOrNull()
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

  @SuppressLint("ClickableViewAccessibility")
  private fun showBubble() {
    val wm = getSystemService(WindowManager::class.java)
    fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    fun round(c: String, r: Int) = GradientDrawable().apply { setColor(Color.parseColor(c)); cornerRadius = dp(r).toFloat() }
    val params = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = prefs.getInt("bx", 20); y = prefs.getInt("by", 200) }
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val dot = ImageView(this).apply { setImageResource(R.drawable.bubble); alpha = prefs.getInt("alpha", 90) / 100f }
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(10)) }
    val panel = ScrollView(this).apply { background = round("#F20F0F17", 18); visibility = View.GONE; addView(list) }
    fun label(t: String) = TextView(this).apply { text = t; textSize = 12f; setTextColor(Color.parseColor("#A9A9BD")); setPadding(0, dp(8), 0, dp(4)) }.also { list.addView(it) }
    fun chip(t: String, on: Boolean, f: () -> Unit) = TextView(this).apply { text = t; textSize = 13f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); background = round(if (on) "#6A48F0" else "#1C1C29", 12); setOnClickListener { f() } }
    fun row(views: List<View>) = LinearLayout(this).also { r -> views.forEach { r.addView(it, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(4) }) }; list.addView(r) }
    fun slider(title: String, key: String, def: Int, min: Int, max: Int, apply: (Int) -> Unit) {
      label(title)
      list.addView(SeekBar(this).apply {
        this.max = max - min; progress = prefs.getInt(key, def) - min
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) { if (user) { prefs.edit().putInt(key, v + min).apply(); apply(v + min) } }
          override fun onStartTrackingTouch(b: SeekBar) {}
          override fun onStopTrackingTouch(b: SeekBar) {}
        })
      })
    }
    fun build() {
      list.removeAllViews()
      label("Modo")
      row(listOf("Clipe", "Normal").mapIndexed { n, t -> chip(t, (n == 1) == prefs.getBoolean("normal", false)) { if (rec == null) { prefs.edit().putBoolean("normal", n == 1).apply(); build() } } })
      label("Duração do clipe")
      row(DURATIONS.map { n -> chip("$n s", n == prefs.getInt("secs", 30)) { prefs.edit().putInt("secs", n).apply(); build() } })
      label("Qualidade")
      row(QUALITIES.mapIndexed { n, t -> chip(t, n == prefs.getInt("q", 0)) { if (rec == null && n != prefs.getInt("q", 0)) { prefs.edit().putInt("q", n).apply(); stopVideo(); startVideo(); build() } } })
      label("Tela (Shizuku)")
      row(listOf(chip("Aplicar", false) { if (Screen.ready()) thread { if (!Screen.apply(this)) toast("Ajuste os valores no app") } else toast("Libere o Shizuku no app") }, chip("Normal", false) { thread { Screen.reset() } }))
      label("Controles")
      row(listOf(chip(if (mic) "Mic ligado" else "Mic desligado", mic) { if (allowed()) { mic = !mic; build() } }, chip("Parar", false) { stopSelf() }))
      slider("Tamanho do botão", "size", 56, 36, 90) { dot.layoutParams = LinearLayout.LayoutParams(dp(it), dp(it)) }
      slider("Transparência", "alpha", 90, 30, 100) { dot.alpha = it / 100f }
    }
    fun toggle() {
      if (panel.visibility == View.VISIBLE) { panel.visibility = View.GONE; return }
      build()
      panel.layoutParams = LinearLayout.LayoutParams(dp(270), minOf(dp(340), resources.displayMetrics.heightPixels * 7 / 10))
      panel.visibility = View.VISIBLE
      panel.alpha = 0f; panel.scaleX = .9f; panel.scaleY = .9f; panel.pivotX = 0f; panel.pivotY = 0f
      panel.animate().alpha(1f).scaleX(1f).scaleY(1f).duration = 150
    }
    val size = prefs.getInt("size", 56)
    box.addView(dot, LinearLayout.LayoutParams(dp(size), dp(size)))
    box.addView(panel)
    val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onSingleTapUp(e: MotionEvent): Boolean {
        if (panel.visibility == View.VISIBLE) toggle() else {
          if (prefs.getBoolean("normal", false)) record(dot) else save()
          dot.animate().scaleX(1.3f).scaleY(1.3f).setDuration(120).withEndAction { dot.animate().scaleX(1f).scaleY(1f).duration = 120 }
        }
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
  }

  override fun onDestroy() {
    running = false
    stopVideo()
    audioThread?.join(1000)
    pulse?.cancel()
    rec?.close(); rec = null
    if (Screen.ready()) Screen.reset()
    display?.release()
    projection?.stop()
    bubble?.let { getSystemService(WindowManager::class.java).removeView(it) }
  }
}
