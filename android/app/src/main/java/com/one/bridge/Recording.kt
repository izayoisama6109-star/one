package com.one.bridge

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 螢幕錄影的狀態機。
 *
 * Android 規定 MediaProjection 每次錄影都必須由使用者在系統對話框按「開始」，
 * 而且（Android 14 起）授權只能用一次。流程：
 *   start_recording → RecordConsentActivity 跳出系統對話框 → 使用者同意
 *   → ScreenRecordService（前景服務）錄成 MP4 → stop_recording → FrameSampler 抽影格回傳給 Claude
 *
 * 等待授權期間 SafetyGuard 會拒絕所有操作，所以 Claude 無法自己按下「開始」。
 */
object RecordingManager {
    enum class State { IDLE, AWAITING_CONSENT, RECORDING }

    @Volatile
    var state = State.IDLE
        private set
    @Volatile
    var maxSeconds = 120
        private set

    private var startFuture: CompletableFuture<File>? = null
    private var stopFuture: CompletableFuture<File>? = null

    @Synchronized
    fun requestStart(context: Context, maxSec: Int): CompletableFuture<File> {
        if (state != State.IDLE) throw ToolError("A recording is already ${state.name.lowercase()}.")
        state = State.AWAITING_CONSENT
        maxSeconds = maxSec
        val f = CompletableFuture<File>()
        startFuture = f
        context.startActivity(
            Intent(context, RecordConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return f
    }

    @Synchronized
    fun cancelConsent() {
        if (state == State.AWAITING_CONSENT) {
            state = State.IDLE
            startFuture?.completeExceptionally(ToolError("Consent timed out."))
        }
    }

    @Synchronized
    fun onStarted(file: File) {
        state = State.RECORDING
        stopFuture = CompletableFuture()
        startFuture?.complete(file)
    }

    @Synchronized
    fun onFailed(reason: String) {
        state = State.IDLE
        startFuture?.completeExceptionally(ToolError(reason))
        stopFuture?.completeExceptionally(ToolError(reason))
    }

    @Synchronized
    fun requestStop(): CompletableFuture<File> {
        if (state != State.RECORDING) throw ToolError("No recording is running.")
        val f = stopFuture!!
        ScreenRecordService.instance?.let { svc -> svc.handler.post { svc.stopRecording() } }
            ?: onFailed("Recording service is gone.")
        return f
    }

    @Synchronized
    fun onStopped(file: File) {
        state = State.IDLE
        stopFuture?.complete(file)
    }
}

/** 透明 Activity，只負責呼叫系統的螢幕錄影授權對話框 */
class RecordConsentActivity : Activity() {
    private val requestCode = 7001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), requestCode)
    }

    @Deprecated("Activity result API from the platform")
    override fun onActivityResult(req: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(req, resultCode, data)
        if (req == requestCode && resultCode == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, ScreenRecordService::class.java)
                    .putExtra(ScreenRecordService.EXTRA_CODE, resultCode)
                    .putExtra(ScreenRecordService.EXTRA_DATA, data)
            )
        } else {
            RecordingManager.onFailed("The phone owner declined screen recording.")
        }
        finish()
    }
}

class ScreenRecordService : Service() {
    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.one.bridge.STOP_RECORDING"
        private const val NOTIFICATION_ID = 42

        @Volatile
        var instance: ScreenRecordService? = null
            private set
    }

    val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var output: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRecording()
            return START_NOT_STICKY
        }
        instance = this
        Notifications.ensureChannel(this)
        // Android 14 起：必須先成為 mediaProjection 前景服務，才能取得 MediaProjection
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        try {
            begin(code, data ?: throw IllegalStateException("missing consent data"))
        } catch (e: Exception) {
            RecordingManager.onFailed("Recording could not start: ${e.message}")
            cleanup()
        }
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("projection denied")
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopRecording() }
            }
        }, handler)

        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics().also {
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it)
        }
        // 長邊最多 1280，寬高對齊 16 以相容硬體編碼器
        val s = minOf(1.0, 1280.0 / max(metrics.widthPixels, metrics.heightPixels))
        val w = ((metrics.widthPixels * s).roundToInt() / 16) * 16
        val h = ((metrics.heightPixels * s).roundToInt() / 16) * 16

        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val file = File(dir, "one-bridge-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".mp4")
        output = file

        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setVideoSize(w, h)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(4_000_000)
        rec.setOutputFile(file.absolutePath)
        rec.prepare()
        recorder = rec

        display = mp.createVirtualDisplay(
            "one-bridge-recording", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rec.surface, null, null,
        )
        rec.start()
        RecordingManager.onStarted(file)
        handler.postDelayed({ stopRecording() }, RecordingManager.maxSeconds * 1000L)
    }

    fun stopRecording() {
        val rec = recorder ?: return
        recorder = null
        handler.removeCallbacksAndMessages(null)
        val ok = try {
            rec.stop()
            true
        } catch (_: Exception) {
            false // 錄影時間太短時 stop() 會丟例外
        }
        rec.release()
        val file = output
        cleanup()
        if (ok && file != null && file.exists()) RecordingManager.onStopped(file)
        else RecordingManager.onFailed("Recording was too short or failed.")
    }

    private fun cleanup() {
        display?.release()
        display = null
        projection?.stop()
        projection = null
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, ScreenRecordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, Notifications.CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Claude 正在錄製螢幕")
            .setContentText("點「停止」可立即結束錄影")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }
}

/** 從 MP4 平均抽出影格，轉成 JPEG base64 給 Claude 看（Claude 讀取圖片，不直接讀影片） */
object FrameSampler {
    class Frames(val durationMs: Long, val items: List<Pair<Long, String>>)

    fun sample(file: File, count: Int, maxSide: Int): Frames {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            val duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val items = ArrayList<Pair<Long, String>>()
            for (i in 0 until count) {
                val tMs = ((i + 0.5) * duration / count).toLong()
                val frame: Bitmap = mmr.getScaledFrameAtTime(
                    tMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, maxSide, maxSide,
                ) ?: continue
                items.add(tMs to Images.jpegBase64(frame, 60))
            }
            return Frames(duration, items)
        } finally {
            mmr.release()
        }
    }
}
