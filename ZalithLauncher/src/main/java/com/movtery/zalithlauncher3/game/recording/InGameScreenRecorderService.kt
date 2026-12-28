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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.movtery.zalithlauncher3.R
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ScreenRecordingState {
    IDLE,
    STARTING,
    RECORDING
}

class InGameScreenRecorderService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var outputUri: Uri? = null
    private var outputDescriptor: ParcelFileDescriptor? = null
    private var outputFile: File? = null
    private var recordingStarted = false
    private var startRequested = false
    private var stopping = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            finishRecording()
        }
    }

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
                    startForegroundForProjection()
                    startRecording(intent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start screen recording", e)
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

    private fun startForegroundForProjection() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or (
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
            )
            startForeground(
                NOTIFICATION_ID,
                notification,
                serviceType
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRecording(intent: Intent) {
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ||
            throw SecurityException("Microphone permission is required")

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = intent.parcelableIntent(EXTRA_RESULT_DATA)
            ?: throw IllegalArgumentException("Screen capture permission data is missing")
        val projectionManager = checkNotNull(getSystemService(MediaProjectionManager::class.java)) {
            "MediaProjection is unavailable"
        }
        val activeProjection = projectionManager.getMediaProjection(resultCode, resultData)
            ?: throw SecurityException("Screen capture permission was not granted")
        projection = activeProjection
        activeProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        val mediaRecorder = createRecorder()
        recorder = mediaRecorder
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = (metrics.widthPixels and -2).coerceAtLeast(2)
        val height = (metrics.heightPixels and -2).coerceAtLeast(2)
        configureOutput(mediaRecorder, width, height)
        mediaRecorder.prepare()

        virtualDisplay = activeProjection.createVirtualDisplay(
            "ZalithLauncher3-screen-recording",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mediaRecorder.surface,
            null,
            Handler(Looper.getMainLooper())
        ) ?: throw IOException("Unable to create the screen capture display")

        mediaRecorder.start()
        recordingStarted = true
        stateMutable.value = ScreenRecordingState.RECORDING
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
        if (stopping) return
        stopping = true

        var failure = startFailure
        if (recordingStarted) {
            try {
                recorder?.stop()
            } catch (e: RuntimeException) {
                failure = e
            }
        }
        recordingStarted = false
        virtualDisplay?.release()
        virtualDisplay = null
        try {
            projection?.unregisterCallback(projectionCallback)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Projection callback was already unregistered", e)
        }
        try {
            projection?.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Projection had already stopped", e)
        }
        projection = null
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

    private fun Intent.parcelableIntent(key: String): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(key, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(key)
        }
    }

    private fun emitMessage(message: String) {
        messagesMutable.tryEmit(message)
    }

    companion object {
        private const val TAG = "InGameRecorder"
        private const val CHANNEL_ID = "screen.recording"
        private const val NOTIFICATION_ID = 4103
        private const val ACTION_START = "com.movtery.zalithlauncher3.recording.START"
        private const val ACTION_STOP = "com.movtery.zalithlauncher3.recording.STOP"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"

        private val stateMutable = MutableStateFlow(ScreenRecordingState.IDLE)
        val state = stateMutable.asStateFlow()

        private val messagesMutable = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val messages = messagesMutable.asSharedFlow()

        fun start(context: Context, resultCode: Int, resultData: Intent) {
            stateMutable.value = ScreenRecordingState.STARTING
            val intent = Intent(context, InGameScreenRecorderService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            ContextCompat.startForegroundService(context, intent)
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
