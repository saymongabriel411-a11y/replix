package app.replix

import android.content.ContentValues
import android.content.Context
import android.media.*
import android.provider.MediaStore
import rikka.shizuku.Shizuku

class Rec(private val c: Context, vf: MediaFormat, af: MediaFormat?) {
  private val uri = c.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
    put(MediaStore.Video.Media.DISPLAY_NAME, "replix_video_${System.currentTimeMillis()}.mp4")
    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Replix")
  })!!
  private val fd = c.contentResolver.openFileDescriptor(uri, "rw")!!
  private val mux = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
  private val vt = mux.addTrack(vf)
  private val at = if (af != null) mux.addTrack(af) else -1
  private var base = -1L
  private val last = longArrayOf(-1, -1)
  private var closed = false
  init { mux.start() }

  @Synchronized fun write(audio: Boolean, data: ByteArray, pts: Long, flags: Int) {
    if (closed || (audio && (at < 0 || base < 0 || pts < base))) return
    if (base < 0) { if (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return; base = pts }
    val i = if (audio) 1 else 0
    last[i] = maxOf(last[i] + 1, pts - base)
    mux.writeSampleData(if (audio) at else vt, java.nio.ByteBuffer.wrap(data), MediaCodec.BufferInfo().apply { set(0, data.size, last[i], flags) })
  }

  @Synchronized fun close(): Boolean {
    closed = true
    val ok = base >= 0 && runCatching { mux.stop() }.isSuccess
    mux.release(); fd.close()
    if (!ok) c.contentResolver.delete(uri, null, null)
    return ok
  }
}

object Screen {
  fun ready() = runCatching { Shizuku.pingBinder() && Shizuku.checkSelfPermission() == 0 }.getOrDefault(false)

  private fun sh(vararg cmd: String): Boolean = runCatching {
    val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
    m.isAccessible = true
    (m.invoke(null, cmd, null, null) as Process).waitFor() == 0
  }.getOrDefault(false)

  fun apply(c: Context): Boolean {
    val p = c.getSharedPreferences("cfg", 0)
    val w = p.getInt("w", 0); val h = p.getInt("h", 0); val d = p.getInt("dpi", 0)
    if (w !in 480..1440 || h !in 800..3200 || d !in 200..640) return false
    return sh("wm", "size", "${w}x$h") && sh("wm", "density", "$d")
  }

  fun reset() { sh("wm", "size", "reset"); sh("wm", "density", "reset") }
}
