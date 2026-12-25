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
    val params = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = 20; y = 200 }
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val menu = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    fun item(t: String, f: (Button) -> Unit) = Button(this).apply { text = t; isAllCaps = false; setTextColor(Color.WHITE); background.setTint(Color.parseColor("#1C1C29")); setOnClickListener { f(this) } }.also { menu.addView(it) }
    val dot = TextView(this).apply { text = "▶"; textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#CC6A48F0")) } }
    box.addView(dot, LinearLayout.LayoutParams(130, 130))
    box.addView(menu)
    item("Clipar") { save(); menu.visibility = View.GONE }
    item("Duração: ${prefs.getInt("secs", 30)} s") { val n = DURATIONS[(DURATIONS.indexOf(prefs.getInt("secs", 30)) + 1) % 4]; prefs.edit().putInt("secs", n).apply(); it.text = "Duração: $n s" }
    item(QUALITIES[prefs.getInt("q", 0)]) { val n = (prefs.getInt("q", 0) + 1) % 3; prefs.edit().putInt("q", n).apply(); it.text = QUALITIES[n]; stopVideo(); startVideo() }
    item("Microfone: não") { if (allowed()) { mic = !mic; it.text = if (mic) "Microfone: sim" else "Microfone: não" } }
    item("Parar") { stopSelf() }
    var dx = 0f; var dy = 0f; var moved = false
    dot.setOnTouchListener { _, e ->
      if (e.action == MotionEvent.ACTION_DOWN) { dx = e.rawX - params.x; dy = e.rawY - params.y; moved = false }
      if (e.action == MotionEvent.ACTION_MOVE) {
        val nx = (e.rawX - dx).toInt(); val ny = (e.rawY - dy).toInt()
        if (moved || Math.abs(nx - params.x) + Math.abs(ny - params.y) > 20) { moved = true; params.x = nx; params.y = ny; wm.updateViewLayout(box, params) }
      }
      if (e.action == MotionEvent.ACTION_UP && !moved) menu.visibility = if (menu.visibility == View.GONE) View.VISIBLE else View.GONE
      true
    }
    wm.addView(box, params)
    bubble = box
  }

  override fun onDestroy() {
    running = false
    stopVideo()
    audioThread?.join(1000)
    display?.release()
    projection?.stop()
    bubble?.let { getSystemService(WindowManager::class.java).removeView(it) }
  }
}
