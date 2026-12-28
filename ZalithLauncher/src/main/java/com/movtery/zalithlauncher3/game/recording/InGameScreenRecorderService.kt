/*
 * Zalith Launcher 3
 * Copyright (C) 2025-2026 MovTery <movtery228@qq.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.movtery.zalithlauncher3.game.recording

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.view.PixelCopy
import android.view.Surface
import android.view.TextureView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.movtery.zalithlauncher3.R
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ScreenRecordingState {
    IDLE,
    STARTING,
    RECORDING
}

private data class CaptureResources(
    val source: Surface,
    val bitmap: Bitmap,
    val handler: Handler,
    val thread: HandlerThread
)

class InGameScreenRecorderService : Service() {
    private var recorder: MediaRecorder? = null
    private var encoderSurface: Surface? = null
    private var sourceSurface: Surface? = null
    private var captureBitmap: Bitmap? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var captureFailureCount = 0
    @Volatile
    private var capturePending = false
    private var captureGeneration = 0L
    private var outputUri: Uri? = null
    private var outputDescriptor: ParcelFileDescriptor? = null
    private var outputFile: File? = null
    @Volatile
    private var recordingStarted = false
    private var startRequested = false
    @Volatile
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> finishRecording()
            ACTION_START -> {
                if (startRequested || recordingStarted) return START_NOT_STICKY
                startRequested = true
                stateMutable.value = ScreenRecordingState.STARTING
                try {
                    startForegroundForMicrophone()
                    startRecording()
                } catch (e: Exception) {
                    finishRecording(e)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!stopping && state.value != ScreenRecordingState.IDLE) {
            finishRecording()
        }
        super.onDestroy()
    }

    private fun startForegroundForMicrophone() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRecording() {
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ||
            throw SecurityException("Microphone permission is required")

        val sourceView = captureSource.get()
            ?: throw IllegalStateException("The game render view is unavailable")
        check(sourceView.isAvailable) { "The game render surface is unavailable" }
        val surfaceTexture = checkNotNull(sourceView.surfaceTexture) {
            "The game render surface is unavailable"
        }
        val width = (sourceView.width and -2).coerceAtLeast(2)
        val height = (sourceView.height and -2).coerceAtLeast(2)
        sourceSurface = Surface(surfaceTexture)

        val mediaRecorder = createRecorder()
        recorder = mediaRecorder
        configureOutput(mediaRecorder, width, height)
        mediaRecorder.prepare()
        encoderSurface = mediaRecorder.surface
        captureBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        captureThread = HandlerThread("ZalithGameRecorder").apply { start() }
        captureHandler = Handler(checkNotNull(captureThread).looper)

        mediaRecorder.start()
        recordingStarted = true
        stateMutable.value = ScreenRecordingState.RECORDING
        capturePending = false
        captureFailureCount = 0
        requestGameFrame(captureGeneration)
    }

    private fun requestGameFrame(generation: Long) {
        val capture = synchronized(captureLock) {
            if (generation != captureGeneration || stopping || !recordingStarted) return
            CaptureResources(
                checkNotNull(sourceSurface),
                checkNotNull(captureBitmap),
                checkNotNull(captureHandler),
                checkNotNull(captureThread)
            )
        }
        val source = capture.source
        val bitmap = capture.bitmap
        val handler = capture.handler
        val thread = capture.thread
        if (!source.isValid) {
            synchronized(captureLock) {
                if (generation == captureGeneration && !stopping) {
                    finishRecording(IllegalStateException("The game render surface is no longer available"))
                }
            }
            return
        }
        synchronized(captureLock) {
            if (generation != captureGeneration || stopping || !recordingStarted) return
            capturePending = true
        }
        try {
            // Copy the renderer's SurfaceTexture, not the Activity window, so sibling HUD views stay out.
            PixelCopy.request(source, bitmap, { result ->
                synchronized(captureLock) {
                    if (generation != captureGeneration) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        if (captureBitmap === bitmap) captureBitmap = null
                        source.release()
                        if (sourceSurface === source) sourceSurface = null
                        thread.quitSafely()
                        return@request
                    }
                    capturePending = false
                    if (stopping || !recordingStarted) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        if (captureBitmap === bitmap) captureBitmap = null
                        source.release()
                        if (sourceSurface === source) sourceSurface = null
                        return@request
                    }
                    if (result == PixelCopy.SUCCESS) {
                        try {
                            val surface = checkNotNull(encoderSurface)
                            val canvas = surface.lockCanvas(null)
                            try {
                                canvas.drawBitmap(
                                    bitmap,
                                    null,
                                    Rect(0, 0, canvas.width, canvas.height),
                                    capturePaint
                                )
                            } finally {
                                surface.unlockCanvasAndPost(canvas)
                            }
                            captureFailureCount = 0
                        } catch (e: Exception) {
                            finishRecording(e)
                            return@request
                        }
                    } else {
                        captureFailureCount++
                        if (captureFailureCount >= MAX_CAPTURE_FAILURES) {
                            finishRecording(
                                IOException("Unable to copy the game render frame (PixelCopy error $result)")
                            )
                            return@request
                        }
                    }
                }
                handler.postDelayed({ requestGameFrame(generation) }, FRAME_INTERVAL_MS)
            }, handler)
        } catch (e: Exception) {
            val shouldStop = synchronized(captureLock) {
                if (generation != captureGeneration) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    if (captureBitmap === bitmap) captureBitmap = null
                    source.release()
                    if (sourceSurface === source) sourceSurface = null
                    thread.quitSafely()
                    false
                } else {
                    capturePending = false
                    if (!stopping && recordingStarted) {
                        true
                    } else {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        if (captureBitmap === bitmap) captureBitmap = null
                        source.release()
                        if (sourceSurface === source) sourceSurface = null
                        false
                    }
                }
            }
            if (shouldStop) finishRecording(e)
        }
    }

    @Suppress("DEPRECATION")
    private fun createRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()

    private fun configureOutput(mediaRecorder: MediaRecorder, width: Int, height: Int) {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "ZalithLauncher3_$timeStamp.mp4"
        mediaRecorder.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setVideoSize(width, height)
            setVideoEncodingBitRate(8_000_000)
            setVideoFrameRate(30)
            setAudioEncodingBitRate(128_000)
            setAudioSamplingRate(44_100)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/ZalithLauncher3"
                )
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                values
            ) ?: throw IOException("Unable to create a Movies library entry")
            outputUri = uri
            val descriptor = contentResolver.openFileDescriptor(uri, "w")
                ?: throw IOException("Unable to open the recording output")
            outputDescriptor = descriptor
            mediaRecorder.setOutputFile(descriptor.fileDescriptor)
        } else {
            val directory = File(
                getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir,
                "ZalithLauncher3"
            )
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Unable to create the recording directory")
            }
            val file = File(directory, fileName)
            outputFile = file
            mediaRecorder.setOutputFile(file.absolutePath)
        }
    }

    private fun finishRecording(startFailure: Exception? = null) {
        synchronized(captureLock) {
            if (stopping) return
            stopping = true
            captureGeneration++

            var failure = startFailure
            if (recordingStarted) {
                try {
                    recorder?.stop()
                } catch (e: RuntimeException) {
                    failure = e
                }
            }
            recordingStarted = false
            captureHandler?.removeCallbacksAndMessages(null)
            captureHandler = null
            if (!capturePending) captureThread?.quitSafely()
            captureThread = null
            if (!capturePending) {
                captureBitmap?.recycle()
                captureBitmap = null
            }
            captureSource.clear()
            if (!capturePending) {
                sourceSurface?.release()
                sourceSurface = null
            }
            encoderSurface = null
            recorder?.release()
            recorder = null
            try {
                outputDescriptor?.close()
            } catch (e: IOException) {
                failure = failure ?: e
            }
            outputDescriptor = null

            if (failure == null && outputUri != null) {
                try {
                    val published = ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    if (contentResolver.update(outputUri!!, published, null, null) == 0) {
                        throw IOException("Unable to publish the recording")
                    }
                    emitMessage(getString(R.string.screen_recorder_saved))
                } catch (e: Exception) {
                    failure = e
                }
            } else if (failure == null && outputFile?.isFile == true) {
                emitMessage(getString(R.string.screen_recorder_saved_app_storage))
            }

            if (failure != null) {
                outputUri?.let { contentResolver.delete(it, null, null) }
                outputFile?.delete()
                emitMessage(getString(R.string.screen_recorder_failed, failure.localizedMessage ?: failure.javaClass.simpleName))
            }
            outputUri = null
            outputFile = null
            startRequested = false
            stateMutable.value = ScreenRecordingState.IDLE
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            stopping = false
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.screen_recorder_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        checkNotNull(getSystemService(NotificationManager::class.java)) {
            "Notification manager is unavailable"
        }.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, InGameScreenRecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(getString(R.string.screen_recorder_notification_title))
            .setContentText(getString(R.string.screen_recorder_notification_text))
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.screen_recorder_stop),
                stopIntent
            )
            .build()
    }

    private fun emitMessage(message: String) {
        messagesMutable.tryEmit(message)
    }

    companion object {
        private const val CHANNEL_ID = "screen.recording"
        private const val NOTIFICATION_ID = 4103
        private const val ACTION_START = "com.movtery.zalithlauncher3.recording.START"
        private const val ACTION_STOP = "com.movtery.zalithlauncher3.recording.STOP"
        private const val FRAME_INTERVAL_MS = 33L
        private const val MAX_CAPTURE_FAILURES = 5

        private val captureLock = Any()
        private val capturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private var captureSource = WeakReference<TextureView>(null)

        private val stateMutable = MutableStateFlow(ScreenRecordingState.IDLE)
        val state = stateMutable.asStateFlow()

        private val messagesMutable = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val messages = messagesMutable.asSharedFlow()

        fun start(context: Context, sourceView: TextureView) {
            check(sourceView.isAvailable) { "The game render surface is unavailable" }
            captureSource = WeakReference(sourceView)
            stateMutable.value = ScreenRecordingState.STARTING
            val intent = Intent(context, InGameScreenRecorderService::class.java)
                .setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                captureSource.clear()
                stateMutable.value = ScreenRecordingState.IDLE
                throw e
            }
        }

        fun stop(context: Context) {
            if (stateMutable.value == ScreenRecordingState.IDLE) return
            context.startService(
                Intent(context, InGameScreenRecorderService::class.java).setAction(ACTION_STOP)
            )
        }

        fun finish(context: Context) {
            if (stateMutable.value == ScreenRecordingState.IDLE) return
            if (!context.stopService(Intent(context, InGameScreenRecorderService::class.java))) {
                stateMutable.value = ScreenRecordingState.IDLE
            }
        }

        fun resetAfterStartFailure(message: String) {
            stateMutable.value = ScreenRecordingState.IDLE
            messagesMutable.tryEmit(message)
        }
    }
}
