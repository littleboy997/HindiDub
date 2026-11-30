package com.hindidub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

class DubService : Service() {

    companion object {
        var resultCode = 0
        var data: Intent? = null
        const val MODEL_NAME = "vosk-model-en-us-0.22-lgraph"
        const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip"
    }

    @Volatile private var running = false
    @Volatile private var pending = 0
    @Volatile private var translatorReady = false

    private lateinit var tts: TextToSpeech
    private lateinit var translator: Translator
    private lateinit var wm: WindowManager
    private lateinit var caption: TextView
    private var projection: MediaProjection? = null
    private val ui = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val hideRunnable = Runnable { caption.visibility = View.GONE }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val ch = "dub"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(ch, "Dubbing", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, ch)
            .setContentTitle("Live Hindi dubbing chal rahi hai")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val d = data
        if (d == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        setupOverlay()

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = tts.setLanguage(Locale("hi", "IN"))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    showCaption("Hindi voice install karo: Settings > Text-to-speech", 8000)
                }
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(u: String?) {}
                    override fun onDone(u: String?) { pending = maxOf(0, pending - 1) }
                    override fun onError(u: String?) { pending = maxOf(0, pending - 1) }
                })
            }
        }

        translator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.HINDI)
                .build()
        )
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { translatorReady = true }

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, d)
        proj.registerCallback(object : MediaProjection.Callback() {}, ui)
        projection = proj

        running = true
        Thread { listenLoop(proj) }.start()
        return START_NOT_STICKY
    }

    private fun ensureModel(): File? {
        val dir = File(filesDir, MODEL_NAME)
        if (File(dir, "am").exists()) return dir
        showCaption("English model download ho raha hai (128MB), 2-4 min ruko...", 300000)
        try {
            val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            ZipInputStream(BufferedInputStream(conn.inputStream)).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    val out = File(filesDir, e.name)
                    if (!out.canonicalPath.startsWith(filesDir.canonicalPath)) {
                        throw SecurityException("bad zip")
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { zis.copyTo(it) }
                    }
                    e = zis.nextEntry
                }
            }
        } catch (ex: Exception) {
            dir.deleteRecursively()
            showCaption("Model download fail: " + ex.message, 10000)
            return null
        }
        return if (File(dir, "am").exists()) dir else null
    }

    private fun words(s: String): List<String> =
        s.split(" ").filter { it.isNotBlank() }

    private fun listenLoop(proj: MediaProjection) {
        try {
            val modelDir = ensureModel()
            if (modelDir == null) {
                stopSelf()
                return
            }
            val model = Model(modelDir.absolutePath)
            val rec = Recognizer(model, 16000f)

            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val ar = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(32000)
                .build()

            showCaption("Taiyar! Ab MX Player mein movie chalao", 5000)
            ar.startRecording()
            val buf = ByteArray(4096)
            var spoken = 0
            while (running) {
                val n = ar.read(buf, 0, buf.size)
                if (n <= 0) continue
                if (rec.acceptWaveForm(buf, n)) {
                    val w = words(JSONObject(rec.result).optString("text"))
                    if (w.size > spoken) {
                        translateAndSpeak(w.subList(spoken, w.size).joinToString(" "))
                    }
                    spoken = 0
                } else {
                    val w = words(JSONObject(rec.partialResult).optString("partial"))
                    if (w.size - spoken >= 7) {
                        translateAndSpeak(w.subList(spoken, w.size).joinToString(" "))
                        spoken = w.size
                    }
                }
            }
            ar.stop()
            ar.release()
            rec.close()
            model.close()
        } catch (ex: Exception) {
            showCaption("Error: " + ex.message, 10000)
        }
    }

    private fun googleTranslate(en: String): String? {
        return try {
            val url = URL(
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=hi&dt=t&q=" +
                    URLEncoder.encode(en, "UTF-8")
            )
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            val body = c.inputStream.bufferedReader().readText()
            val arr = JSONArray(body).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until arr.length()) sb.append(arr.getJSONArray(i).optString(0))
            sb.toString().ifBlank { null }
        } catch (e: Exception) {
            null
        }
    }

    private fun mlKitTranslate(en: String): String? {
        if (!translatorReady) return null
        return try {
            Tasks.await(translator.translate(en))
        } catch (e: Exception) {
            null
        }
    }

    private fun translateAndSpeak(en: String) {
        exec.execute {
            val hi = googleTranslate(en) ?: mlKitTranslate(en) ?: return@execute
            val showCap = getSharedPreferences("p", MODE_PRIVATE).getBoolean("cap", true)
            if (showCap) showCaption(hi, 4000)
            pending++
            tts.setSpeechRate(if (pending > 3) 1.5f else if (pending > 1) 1.3f else 1.1f)
            tts.speak(hi, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime())
        }
    }

    private fun showCaption(text: String, ms: Long) {
        ui.post {
            caption.text = text
            caption.visibility = View.VISIBLE
            ui.removeCallbacks(hideRunnable)
            ui.postDelayed(hideRunnable, ms)
        }
    }

    private fun setupOverlay() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        caption = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setBackgroundColor(0xAA000000.toInt())
            setPadding(24, 12, 24, 12)
            visibility = View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = 120
        }
        wm.addView(caption, lp)
    }

    override fun onDestroy() {
        running = false
        exec.shutdown()
        runCatching { tts.shutdown() }
        runCatching { translator.close() }
        runCatching { projection?.stop() }
        runCatching { wm.removeView(caption) }
        super.onDestroy()
    }
}
