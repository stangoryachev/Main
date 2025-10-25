package com.example.noisemonitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Foreground service that continuously samples the microphone, applies A-weighting to
 * the captured signal, and broadcasts calibrated SPL readings via [StateFlow] and LiveData.
 */
class NoiseMonitoringService : LifecycleService() {

    private val binder = NoiseMonitoringBinder()
    private val serviceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private var isRecording: Boolean = false

    private val smoothingWindow = ArrayDeque<Float>()

    private lateinit var sharedPreferences: SharedPreferences
    private var calibrationOffsetDb: Float = 0f

    private val aWeightingFilter = AWeightingFilter(SAMPLE_RATE)

    override fun onCreate() {
        super.onCreate()
        sharedPreferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        calibrationOffsetDb = sharedPreferences.getFloat(PREF_CALIBRATION_OFFSET, 0f)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        startRecording()
        return START_STICKY
    }

    override fun onDestroy() {
        stopRecording()
        serviceScope.cancel()
        super.onDestroy()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startRecording() {
        if (isRecording) return

        val bufferSizeInBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).takeIf { it > 0 }?.coerceAtLeast(MIN_BUFFER_SIZE_IN_BYTES)
            ?: MIN_BUFFER_SIZE_IN_BYTES

        val bufferSizeInSamples = bufferSizeInBytes / BYTES_PER_SAMPLE

        audioRecord = createAudioRecord(bufferSizeInBytes)
        val recorder = audioRecord ?: return

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        recorder.startRecording()
        isRecording = true
        smoothingWindow.clear()
        aWeightingFilter.reset()

        recordingJob = serviceScope.launch {
            val buffer = ShortArray(bufferSizeInSamples)
            while (isRecording) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    processSamples(buffer, read)
                }
            }
        }
    }

    private fun stopRecording() {
        isRecording = false
        recordingJob?.cancel()
        recordingJob = null
        audioRecord?.apply {
            try {
                stop()
            } catch (_: IllegalStateException) {
                // Ignore if the recorder was not properly started.
            }
            release()
        }
        audioRecord = null
    }

    private fun createAudioRecord(bufferSizeInBytes: Int): AudioRecord {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                MediaRecorder.AudioSource.UNPROCESSED
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSizeInBytes)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeInBytes
            )
        }
    }

    private fun processSamples(buffer: ShortArray, read: Int) {
        val weighted = aWeightingFilter.process(buffer, read)
        val rms = calculateRms(weighted, read)
        val dbSpl = convertToDbSpl(rms)
        val smoothed = smooth(dbSpl)
        val reading = NoiseReading(
            instantaneousDb = dbSpl,
            smoothedDb = smoothed,
            timestampMillis = System.currentTimeMillis()
        )
        _noiseReadings.value = reading
    }

    private fun calculateRms(weighted: FloatArray, size: Int): Float {
        var sum = 0.0
        for (i in 0 until size) {
            val sample = weighted[i]
            sum += sample * sample
        }
        val mean = sum / size
        return sqrt(mean).toFloat()
    }

    private fun convertToDbSpl(rms: Float): Float {
        val normalized = max(rms, MIN_RMS)
        val relativeDb = 20f * log10(normalized / REFERENCE_AMPLITUDE)
        return relativeDb + calibrationOffsetDb
    }

    private fun smooth(value: Float): Float {
        smoothingWindow.addLast(value)
        if (smoothingWindow.size > SMOOTHING_WINDOW_SIZE) {
            smoothingWindow.removeFirst()
        }
        return smoothingWindow.average().toFloat()
    }

    private fun ArrayDeque<Float>.average(): Double {
        if (isEmpty()) return 0.0
        var sum = 0.0
        for (entry in this) {
            sum += entry
        }
        return sum / size
    }

    fun updateCalibrationOffset(offsetDb: Float) {
        calibrationOffsetDb = offsetDb
        sharedPreferences.edit().putFloat(PREF_CALIBRATION_OFFSET, offsetDb).apply()
        smoothingWindow.clear()
    }

    fun getCalibrationOffset(): Float = calibrationOffsetDb

    fun getNoiseReadingsFlow(): StateFlow<NoiseReading> = noiseReadings

    fun getNoiseReadingsLiveData() = noiseReadings.asLiveData()

    private fun buildNotification(): Notification {
        val launchIntent = packageManager?.getLaunchIntentForPackage(packageName)
        val pendingIntent = launchIntent?.let {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            PendingIntent.getActivity(this, 0, it, flags)
        }

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Noise monitoring active")
            .setContentText("Measuring ambient sound levels.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
        pendingIntent?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Noise monitoring",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Provides ongoing updates while the microphone is sampled."
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(channel)
    }

    inner class NoiseMonitoringBinder : Binder() {
        fun getService(): NoiseMonitoringService = this@NoiseMonitoringService
    }

    companion object {
        private const val PREFS_NAME = "noise_monitoring"
        private const val PREF_CALIBRATION_OFFSET = "calibration_offset_db"
        private const val SAMPLE_RATE = 48_000
        private const val MIN_BUFFER_SIZE_IN_BYTES = 4096
        private const val BYTES_PER_SAMPLE = 2
        private const val SMOOTHING_WINDOW_SIZE = 5
        private const val MIN_RMS = 1e-9f
        private const val REFERENCE_AMPLITUDE = 1f
        private const val NOTIFICATION_CHANNEL_ID = "noise_monitoring_channel"
        private const val NOTIFICATION_ID = 1001

        private val _noiseReadings = MutableStateFlow(
            NoiseReading(
                instantaneousDb = 0f,
                smoothedDb = 0f,
                timestampMillis = System.currentTimeMillis()
            )
        )
        val noiseReadings: StateFlow<NoiseReading> = _noiseReadings.asStateFlow()
    }
}

/**
 * Holds instantaneous and smoothed SPL readings.
 */
data class NoiseReading(
    val instantaneousDb: Float,
    val smoothedDb: Float,
    val timestampMillis: Long
)

private class AWeightingFilter(@Suppress("UNUSED_PARAMETER") sampleRate: Int) {

    private val stageOne = Biquad(
        b0 = 1.53512485958697e-4,
        b1 = -3.07024971917394e-4,
        b2 = 1.53512485958697e-4,
        a1 = -1.69065929318241,
        a2 = 0.73248077421585
    )

    private val stageTwo = Biquad(
        b0 = 1.0,
        b1 = -2.0,
        b2 = 1.0,
        a1 = -1.99004745483398,
        a2 = 0.990072250366211
    )

    private val gain = 1.2588966f

    fun process(buffer: ShortArray, length: Int): FloatArray {
        val output = FloatArray(length)
        for (i in 0 until length) {
            val sample = buffer[i] / Short.MAX_VALUE.toFloat()
            val weighted = stageTwo.process(stageOne.process(sample * gain))
            output[i] = weighted
        }
        return output
    }

    fun reset() {
        stageOne.reset()
        stageTwo.reset()
    }
}

private class Biquad(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {

    private var z1 = 0.0
    private var z2 = 0.0

    fun process(input: Float): Float {
        val result = b0 * input + z1
        z1 = b1 * input - a1 * result + z2
        z2 = b2 * input - a2 * result
        return result.toFloat()
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }
}
