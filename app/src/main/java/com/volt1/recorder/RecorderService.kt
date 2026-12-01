package com.volt1.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.Manifest
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

class RecorderService : Service() {

    @Volatile
    private var stopRequested = false

    private var worker: Thread? = null
    private var recorder: AudioRecord? = null
    private var clock: Volt48kClock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested = true
            return START_NOT_STICKY
        }

        if (intent?.action != ACTION_START) {
            return START_NOT_STICKY
        }

        val alreadyRunning = worker?.isAlive == true

        /*
         * Every startForegroundService() must be answered by startForeground(),
         * also when a capture is already running (e.g. a double tap on Start
         * during validation); otherwise Android raises
         * ForegroundServiceDidNotStartInTimeException.
         */
        startForeground(
            NOTIFICATION_ID,
            createNotification(if (alreadyRunning) status else "Проверка Volt 1…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        if (alreadyRunning) {
            return START_NOT_STICKY
        }

        val deviceId = intent.getIntExtra(EXTRA_DEVICE_ID, -1)

        stopRequested = false

        worker = Thread(
            { capture(deviceId) },
            "Volt1-Capture"
        ).apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        return START_NOT_STICKY
    }

    private fun capture(deviceId: Int) {
        var writer: Wav24Writer? = null
        var published = false
        var stopReason: String? = null

        /*
         * The foreground service keeps the process alive but not the CPU:
         * with the screen off some devices otherwise suspend between reads.
         */
        var wakeLock: PowerManager.WakeLock? = null

        try {
            active = true

            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Volt1Recorder:capture")
                .apply {
                    setReferenceCounted(false)
                    acquire(RecordingGuards.WAKE_LOCK_TIMEOUT_MS)
                }

            resetPublicState()
            status = "Поиск Volt 1…"

            val freeAtStart = freeStorageBytes()
            if (!RecordingGuards.canStart(freeAtStart)) {
                error(
                    "Мало места: ${freeAtStart / (1024 * 1024)} МБ " +
                        "(нужно ≥ ${RecordingGuards.MIN_FREE_TO_START / (1024 * 1024)} МБ)"
                )
            }

            val audioManager =
                getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val device = audioManager
                .getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.id == deviceId }
                ?: error("Volt 1 отключён")

            requireVolt1(device)

            if (
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                error("Нет разрешения на запись аудио")
            }

            /*
             * Volt 1 advertises two USB input channels on the tested phone,
             * but this OEM Android build reports three channels through
             * AudioRecordingConfiguration.clientFormat after routing.
             *
             * That configuration object is therefore not used to calculate
             * the byte layout returned by AudioRecord.read(). The read layout
             * is derived from AudioRecord.getFormat()/getChannelCount(), which
             * Android documents as the configured AudioRecord format.
             */
            val requestedFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_32BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelIndexMask(REQUESTED_CHANNEL_INDEX_MASK)
                .build()

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_32BIT
            )

            if (minBuffer == AudioRecord.ERROR_BAD_VALUE) {
                error("Android отверг PCM32/48 kHz для Volt 1")
            }

            val desiredBuffer =
                SAMPLE_RATE * SOURCE_BYTES_PER_SAMPLE * BUFFER_CHANNEL_HEADROOM / 2

            val recordBufferSize = max(
                if (minBuffer > 0) minBuffer * 4 else 0,
                desiredBuffer
            )

            val supportsUnprocessed = audioManager
                .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
                .equals("true", ignoreCase = true)

            val audioSource = if (supportsUnprocessed) {
                MediaRecorder.AudioSource.UNPROCESSED
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }

            status = "Инициализация USB PCM32 / 48 кГц…"

            // Volt 1 shares one clock between input and output: keep its
            // output at 48 kHz so the input is not opened at 96 kHz.
            clock = Volt48kClock.acquire(audioManager)

            var opened: AudioRecord? = null
            for (attempt in 1..RATE_ATTEMPTS) {
                val candidate = AudioRecord.Builder()
                    .setContext(this)
                    .setAudioSource(audioSource)
                    .setAudioFormat(requestedFormat)
                    .setBufferSizeInBytes(recordBufferSize)
                    .setPrivacySensitive(true)
                    .build()

                recorder = candidate

                if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                    error("AudioRecord не инициализирован")
                }

                if (!candidate.setPreferredDevice(device)) {
                    error("Android отказался выбрать Volt 1")
                }

                candidate.startRecording()

                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    error("Android не начал запись")
                }

                val config = awaitValidConfiguration(candidate)
                val halRate = config.format.sampleRate

                if (halRate == SAMPLE_RATE || attempt == RATE_ATTEMPTS) {
                    // Last attempt: validation reports the wrong rate.
                    validateCapturePath(candidate, device, config)
                    opened = candidate
                    break
                }

                // Hardware clocked at another rate: reopen after the 48 kHz
                // output had time to take over the shared clock.
                status = "Volt 1 работает на ${halRate / 1000} кГц — переключаю на 48 кГц…"
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
                recorder = null
                if (clock == null) clock = Volt48kClock.acquire(audioManager)
                SystemClock.sleep(RATE_RETRY_DELAY_MS)
            }
            val audioRecord = opened ?: error("AudioRecord не открыт")

            val recordFormat = audioRecord.format
            val sourceChannels = audioRecord.channelCount

            if (recordFormat.encoding != AudioFormat.ENCODING_PCM_32BIT) {
                error("AudioRecord фактически настроен не на PCM32")
            }

            if (recordFormat.sampleRate != SAMPLE_RATE) {
                error(
                    "AudioRecord фактически настроен на " +
                        "${recordFormat.sampleRate} Hz вместо 48000 Hz"
                )
            }

            if (sourceChannels < 1) {
                error("AudioRecord не сообщил число каналов")
            }

            val sourceFrameSizeBytes =
                sourceChannels * SOURCE_BYTES_PER_SAMPLE

            writer = Wav24Writer(
                context = this,
                sampleRate = SAMPLE_RATE,
                channels = OUTPUT_CHANNELS
            )

            currentFile = writer.displayName
            recording = true
            status =
                "Запись • WAV PCM24/48 • Volt 1 вход 1 • источник ${sourceChannels} кан."
            updateNotification(status)

            val applicationBuffer = ByteBuffer.allocateDirect(
                SAMPLE_RATE * sourceFrameSizeBytes / 10
            ).order(ByteOrder.nativeOrder())

            val wavBytes = ByteArray(
                SAMPLE_RATE * OUTPUT_FRAME_SIZE_BYTES / 10
            )
            val wavBuffer = ByteBuffer.wrap(wavBytes)
            val converted = Pcm24.ConvertedBlock()

            var framesWritten = 0L
            var blocksSinceValidation = 0

            while (!stopRequested) {
                applicationBuffer.clear()

                val count = audioRecord.read(
                    applicationBuffer,
                    applicationBuffer.capacity(),
                    AudioRecord.READ_BLOCKING
                )

                when {
                    count > 0 -> {
                        if (count % sourceFrameSizeBytes != 0) {
                            error(
                                "AudioRecord вернул $count байт, " +
                                    "не кратных frame size $sourceFrameSizeBytes"
                            )
                        }

                        Pcm24.convertChannel0Pcm32ToPcm24(
                            source = applicationBuffer,
                            sourceBytes = count,
                            sourceFrameSizeBytes = sourceFrameSizeBytes,
                            destination = wavBytes,
                            result = converted
                        )

                        peakDb = converted.peakDb
                        meter.onBlock(converted.peakLinear, converted.clippedSamples)
                        RecordingWaveformBuffer.append(
                            converted.peakLinear
                        )
                        writer.write(wavBuffer, converted.bytes)

                        // Duration of audio actually in the file, not wall time.
                        framesWritten += count / sourceFrameSizeBytes
                        elapsedMs = framesWritten * 1000L / SAMPLE_RATE

                        blocksSinceValidation++
                        if (blocksSinceValidation >= 10) {
                            val config = audioRecord.activeRecordingConfiguration
                                ?: error("Потеряна конфигурация audio capture")
                            validateCapturePath(audioRecord, device, config)
                            blocksSinceValidation = 0

                            // Everything written so far passed validation:
                            // make it durable and recoverable after a crash.
                            writer.checkpoint()

                            if (RecordingGuards.mustStop(freeStorageBytes())) {
                                stopReason = "Остановлено: заканчивается память"
                                break
                            }
                        }
                    }

                    count == AudioRecord.ERROR_DEAD_OBJECT ->
                        error("Volt 1 отключён")

                    count == AudioRecord.ERROR_INVALID_OPERATION ->
                        error("AudioRecord: invalid operation")

                    count == AudioRecord.ERROR_BAD_VALUE ->
                        error("AudioRecord: bad value")

                    count < 0 ->
                        error("AudioRecord.read(): $count")
                }
            }

            status = "Сохранение WAV…"
            updateNotification(status)

            runCatching { audioRecord.stop() }

            writer.closeAndPublish()
            published = true

            lastSavedUri = writer.uri.toString()
            recording = false
            status = stopReason?.let { "$it • сохранено: ${writer.displayName}" }
                ?: "Сохранено: ${writer.displayName}"
            peakDb = -120f

        } catch (t: Throwable) {
            val reason = t.message ?: t.javaClass.simpleName
            recording = false
            peakDb = -120f

            /*
             * Keep the audio that passed validation (up to the last
             * checkpoint, <= ~1 s before the failure); anything after it is
             * cut off, so the file is still guaranteed 24/48 end to end.
             */
            val saved = writer
                ?.takeIf { !published && it.checkpointedBytes > 0L }
                ?.let { w ->
                    runCatching {
                        w.publishCheckpointed()
                        published = true
                        lastSavedUri = w.uri.toString()
                        w
                    }.getOrNull()
                }

            status = if (saved != null) {
                val seconds = saved.checkpointedBytes / RecordingGuards.BYTES_PER_SECOND
                "Запись остановлена: $reason • сохранено ${seconds} с до обрыва"
            } else {
                "Запись остановлена: $reason"
            }
        } finally {
            runCatching { recorder?.release() }
            recorder = null
            runCatching { clock?.release() }
            clock = null

            if (!published) {
                runCatching { writer?.abort() }
            }

            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            active = false

            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Free bytes on the shared storage volume, or -1 if unknown. */
    /**
     * Free bytes on the volume MediaStore writes to, or -1 if unknown.
     * The app's own external files dir is on that volume and needs no
     * permission; StatFs on the shared root is only a fallback. A reading
     * of 0 is treated as unknown: some devices report 0 for paths the app
     * may not stat, and a wrong 0 must never block recording.
     */
    private fun freeStorageBytes(): Long {
        val candidates = listOfNotNull(
            runCatching { getExternalFilesDir(null)?.usableSpace }.getOrNull(),
            runCatching {
                StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
            }.getOrNull()
        ).filter { it > 0L }
        return candidates.maxOrNull() ?: -1L
    }

    private fun awaitValidConfiguration(
        audioRecord: AudioRecord
    ): AudioRecordingConfiguration {
        repeat(20) {
            val routed = audioRecord.routedDevice
            val config = audioRecord.activeRecordingConfiguration

            if (routed != null && config != null) {
                return config
            }

            SystemClock.sleep(50L)
        }

        error("Android не сообщил фактический USB capture path")
    }

    private fun validateCapturePath(
        audioRecord: AudioRecord,
        requestedDevice: AudioDeviceInfo,
        configuration: AudioRecordingConfiguration
    ) {
        val routed = audioRecord.routedDevice
            ?: error("Нет фактического audio route")

        if (routed.id != requestedDevice.id) {
            error("Маршрут записи переключён на ${routed.productName}")
        }

        if (configuration.isClientSilenced) {
            error("Android заглушил capture stream")
        }

        val activeDevice = configuration.audioDevice
            ?: error("Не определён активный input device")

        if (activeDevice.id != requestedDevice.id) {
            error("Capture path больше не использует Volt 1")
        }

        /*
         * Do not reject on configuration.clientFormat.channelCount here.
         * On the tested OEM build it reports 3 while the USB device advertises
         * 2. For the data layout returned by AudioRecord.read(), use the
         * configured AudioRecord format instead.
         */
        val recordFormat = audioRecord.format

        if (recordFormat.sampleRate != SAMPLE_RATE) {
            error(
                "AudioRecord sample rate ${recordFormat.sampleRate} Hz " +
                    "вместо 48000 Hz"
            )
        }

        if (recordFormat.encoding != AudioFormat.ENCODING_PCM_32BIT) {
            error("AudioRecord client stream не PCM32")
        }

        if (audioRecord.channelCount < 1) {
            error("AudioRecord client stream не содержит каналов")
        }

        val hardware = configuration.format

        if (hardware.sampleRate != SAMPLE_RATE) {
            error(
                "Volt 1 работает на ${hardware.sampleRate / 1000} кГц, а нужно 48 кГц " +
                    "(пересчёт частоты запрещён). Поставьте на паузу другие приложения со звуком, " +
                    "переподключите Volt 1 и повторите. Если не помогает: Настройки → Для разработчиков → " +
                    "«Отключить USB-аудиомаршрутизацию»"
            )
        }

        if (!isHighResolutionPcm(hardware.encoding)) {
            error(
                "Hardware/HAL не подтвердил >16-bit PCM " +
                    "(encoding=${hardware.encoding})"
            )
        }

        if (configuration.effects.isNotEmpty()) {
            val effects = configuration.effects.joinToString { it.name }
            error("Обнаружена системная обработка: $effects")
        }
    }

    private fun requireVolt1(device: AudioDeviceInfo) {
        if (
            device.type != AudioDeviceInfo.TYPE_USB_DEVICE &&
            device.type != AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            error("Выбранное устройство не USB Audio")
        }

        if (!Volt1Device.isVolt1Name(device.productName)) {
            error("USB-устройство не распознано как UA Volt 1")
        }

        if (device.sampleRates.isNotEmpty() && SAMPLE_RATE !in device.sampleRates) {
            error("Устройство не объявляет 48 kHz")
        }
    }

    private fun isHighResolutionPcm(encoding: Int): Boolean = when (encoding) {
        AudioFormat.ENCODING_PCM_24BIT_PACKED,
        AudioFormat.ENCODING_PCM_32BIT,
        AudioFormat.ENCODING_PCM_FLOAT -> true
        else -> false
    }

    private fun resetPublicState() {
        recording = false
        status = "Подготовка…"
        peakDb = -120f
        elapsedMs = 0L
        currentFile = ""
        lastSavedUri = ""
        RecordingWaveformBuffer.reset()
        meter.reset()
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    "Volt 1 recording",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
    }

    private fun createNotification(text: String): Notification {
        val stopIntent = Intent(this, RecorderService::class.java).apply {
            action = ACTION_STOP
        }

        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Volt 1 Recorder")
            .setContentText(text)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Стоп",
                    stopPendingIntent
                ).build()
            )
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, createNotification(text))
    }

    override fun onDestroy() {
        stopRequested = true
        runCatching { recorder?.stop() }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.volt1.recorder.START"
        const val ACTION_STOP = "com.volt1.recorder.STOP"
        const val EXTRA_DEVICE_ID = "device_id"

        private const val SAMPLE_RATE = 48_000

        /** Opens of the input until the hardware runs at 48 kHz. */
        private const val RATE_ATTEMPTS = 3
        private const val RATE_RETRY_DELAY_MS = 700L
        private const val SOURCE_BYTES_PER_SAMPLE = 4

        // Request USB endpoint channels 0 and 1. The actual AudioRecord client
        // channel count is queried after construction and is not hard-coded.
        private const val REQUESTED_CHANNEL_INDEX_MASK = 0x3

        // Extra native-buffer headroom for OEMs that internally expose more
        // channels than the USB endpoint advertises.
        private const val BUFFER_CHANNEL_HEADROOM = 4

        private const val OUTPUT_CHANNELS = 1
        private const val OUTPUT_FRAME_SIZE_BYTES = Pcm24.BYTES_PER_SAMPLE

        private const val NOTIFICATION_CHANNEL = "volt1_recording"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var recording: Boolean = false
            private set

        /** Per-block peaks and clip events for the UI meter. */
        val meter = LevelMeter.Accumulator()

        /** True from capture start until its file is published or discarded. */
        @Volatile
        var active: Boolean = false
            private set

        @Volatile
        var status: String = "Готово"
            private set

        @Volatile
        var peakDb: Float = -120f
            private set

        @Volatile
        var elapsedMs: Long = 0L
            private set

        @Volatile
        var currentFile: String = ""
            private set

        @Volatile
        var lastSavedUri: String = ""
            private set
    }
}
