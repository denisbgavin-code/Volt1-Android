package com.volt1.recorder

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.ArrayDeque
import kotlin.math.max

class MainActivity : Activity() {

    private lateinit var audioManager:
        AudioManager

    private lateinit var deviceStatusView:
        TextView

    private lateinit var statusView:
        TextView

    private lateinit var recordStateView:
        TextView

    private lateinit var recordTimeView:
        TextView

    private lateinit var peakValueView:
        TextView

    private lateinit var fileView:
        TextView

    private lateinit var waveformView:
        MultitrackView

    private lateinit var meterView:
        LevelMeterView

    private lateinit var startButton:
        Button

    private lateinit var stopButton:
        Button

    private lateinit var openFileButton:
        Button

    private lateinit var takesButton:
        Button

    private lateinit var fitButton:
        Button

    private lateinit var playButton:
        Button

    private lateinit var deleteButton:
        Button

    private lateinit var cropButton:
        Button

    private lateinit var saveAsButton:
        Button

    private lateinit var fadeInButton:
        Button

    private lateinit var fadeOutButton:
        Button

    private lateinit var normalizeButton:
        Button

    private lateinit var undoButton:
        Button

    private lateinit var silenceButton:
        Button

    private var detailGeneration =
        0

    private val detailLoader =
        Runnable {
            loadDetailPeaks()
        }

    private val player =
        MixPlayer()

    /** One track of the project; the active one mirrors currentInfo etc. */
    private class Track(
        val id: Int,
        var baseUri: Uri,
        var uri: Uri,
        var name: String,
        var mix: TrackMix = TrackMix(),
        var fx: TrackEffects = TrackEffects(),
        var info: WavInfo? = null,
        var peaks: FloatArray? = null,
        /** Clip position on the timeline (frames). */
        var offset: Long = 0L,
        var dirty: Boolean = false,
        var isWorking: Boolean = false
    ) {
        /** A track waiting for a recording: no file yet. */
        val isEmpty: Boolean get() = uri == Uri.EMPTY
    }

    // Recording target (set when REC is pressed).
    private var recordTrackId = -1
    private var recordStartFrame = 0L
    private var overdubPending = false
    private var overdubActive = false

    private val tracks =
        mutableListOf<Track>()

    private var activeIndex =
        0

    private var nextTrackId =
        1

    /** Track ids in the order of the sources of the running playback. */
    private var playingTrackIds: List<Int> =
        emptyList()


    private lateinit var tracksTitle:
        TextView

    private lateinit var mixdownButton:
        Button

    private lateinit var newProjectButton:
        Button

    private lateinit var addTrackButton:
        Button

    private lateinit var removeTrackButton:
        Button

    private val meterBallistics =
        LevelMeter.Ballistics()

    private var detectedVolt:
        AudioDeviceInfo? = null

    private var currentInfo:
        WavInfo? = null

    private var workingUri:
        Uri? = null

    private var sessionDisplayName:
        String? = null

    private var editDirty =
        false

    private var playbackPosition =
        0f

    private var playbackActive =
        false

    private val editHistory =
        ArrayDeque<EditState>()

    private val ownedWorkingUris =
        linkedSetOf<Uri>()

    private var selectionStart =
        0f

    private var selectionEnd =
        1f

    private var loadGeneration =
        0

    private var previousRecordingState =
        false

    private var lastShownServiceError =
        ""

    private val handler =
        Handler(
            Looper.getMainLooper()
        )

    private val deviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(
                addedDevices:
                    Array<out AudioDeviceInfo>
            ) {
                refreshVolt()
            }

            override fun onAudioDevicesRemoved(
                removedDevices:
                    Array<out AudioDeviceInfo>
            ) {
                refreshVolt()
            }
        }

    /*
     * Android 16 (API 36) with targetSdk 36 no longer calls onBackPressed()
     * for back gestures. On API 33+ the platform OnBackInvokedDispatcher is
     * used instead; the callback is registered only while there is something
     * for Back to do (stop, stop playback, undo), so otherwise the system
     * default back (with predictive animation) is kept.
     */
    private var backCallback:
        Any? = null

    private var backCallbackRegistered =
        false

    private val updateUi =
        object : Runnable {
            override fun run() {
                val recording =
                    RecorderService.recording

                val voltPresent =
                    detectedVolt != null

                if (
                    recording &&
                    !previousRecordingState
                ) {
                    player.stop()
                    playbackActive = false
                    // The project stays; the take goes into the armed track.
                    syncActiveTrack()
                    currentInfo = null
                    if (overdubPending) startOverdubPlayback()
                    selectionStart = 0f
                    selectionEnd = 1f

                    waveformView.showLive(
                        FloatArray(0)
                    )
                }

                if (recording) {
                    waveformView.showLive(
                        RecordingWaveformBuffer
                            .snapshot()
                    )
                }

                if (
                    !recording &&
                    previousRecordingState
                ) {
                    if (overdubActive) {
                        player.stop()
                        playbackActive = false
                        overdubActive = false
                    }

                    val finishedName =
                        RecorderService.currentFile

                    val savedUri =
                        RecorderService.lastSavedUri

                    when {
                        savedUri.isNotBlank() &&
                            finishedName.isNotBlank() -> {
                            fillRecordedTrack(
                                Uri.parse(
                                    savedUri
                                ),
                                finishedName
                            )
                        }

                        RecorderService.status
                            .startsWith(
                                "Запись остановлена"
                            ) -> {
                            showMessage(
                                RecorderService.status
                            )
                            reloadActiveTrack()
                        }

                        finishedName.isNotBlank() -> {
                            loadAppRecording(
                                finishedName
                            )
                        }
                    }
                }

                val info =
                    currentInfo

                val displayTimeMs =
                    when {
                        recording ->
                            RecorderService.elapsedMs

                        tracks.any { it.info != null } ->
                            (
                                timelineFrames() * 1000.0 / 48_000.0 *
                                    playbackPosition
                                ).toLong()

                        else ->
                            0L
                    }

                recordTimeView.setTextIfChanged(
                    TimeFormat.duration(
                        displayTimeMs
                    )
                )

                updateMeter(
                    recording
                )

                when {
                    recording -> {
                        recordStateView.setTextIfChanged(
                            "● ЗАПИСЬ"
                        )

                        recordStateView
                            .setTextColorIfChanged(
                                COLOR_RECORDING
                            )
                    }

                    playbackActive -> {
                        recordStateView.setTextIfChanged(
                            "▶ ВОСПР."
                        )

                        recordStateView
                            .setTextColorIfChanged(
                                COLOR_READY
                            )
                    }

                    info != null -> {
                        recordStateView.setTextIfChanged(
                            "● ПРАВКА"
                        )

                        recordStateView
                            .setTextColorIfChanged(
                                COLOR_READY
                            )
                    }

                    voltPresent -> {
                        recordStateView.setTextIfChanged(
                            "● ГОТОВ"
                        )

                        recordStateView
                            .setTextColorIfChanged(
                                COLOR_READY
                            )
                    }

                    else -> {
                        recordStateView.setTextIfChanged(
                            "○ НЕТ VOLT"
                        )

                        recordStateView
                            .setTextColorIfChanged(
                                COLOR_MUTED
                            )
                    }
                }

                val serviceStatus =
                    RecorderService.status

                statusView.setTextIfChanged(
                    if (
                        recording ||
                        serviceStatus.startsWith(
                            "Запись остановлена"
                        )
                    ) {
                        serviceStatus
                    } else if (
                        info != null
                    ) {
                        if (editDirty) {
                            "Редактор • есть несохранённые правки • PCM24 / 48 кГц / моно"
                        } else {
                            "Редактор • PCM24 / 48 кГц / моно"
                        }
                    } else {
                        serviceStatus
                    }
                )

                fileView.setTextIfChanged(
                    if (info != null) {
                        val base =
                            sessionDisplayName
                                ?: info.displayName

                        if (editDirty) {
                            "$base • не сохранено"
                        } else {
                            base
                        }
                    } else {
                        RecorderService
                            .currentFile
                            .ifBlank {
                                "Файл не открыт"
                            }
                    }
                )

                // Always tappable: without Volt 1 the tap explains why.
                startButton.isEnabled =
                    !recording &&
                        !RecorderService.active

                stopButton.isEnabled =
                    recording ||
                        playbackActive

                openFileButton.isEnabled =
                    !recording

                takesButton.isEnabled =
                    !recording

                fitButton.isEnabled =
                    !recording &&
                        info != null

                playButton.isEnabled =
                    !recording &&
                        tracks.any { it.info != null }

                updateEditButtons(
                    recording
                )

                previousRecordingState =
                    recording

                updateBackCallback()

                // A capture that fails before it starts recording never
                // flips `recording`: show its reason loudly once.
                val serviceStatus2 = RecorderService.status
                if (
                    !recording &&
                    !previousRecordingState &&
                    serviceStatus2.startsWith("Запись остановлена") &&
                    serviceStatus2 != lastShownServiceError
                ) {
                    lastShownServiceError = serviceStatus2
                    showMessage(serviceStatus2)
                }

                if (!playbackActive) {
                    updateTrackLevels()
                }

                if (
                    ::mixdownButton.isInitialized &&
                    mixdownButton.isEnabled ==
                    RecorderService.recording
                ) {
                    refreshTracks()
                }

                handler.postDelayed(
                    this,
                    // ~30 fps while recording for smooth metering.
                    if (recording) METER_UPDATE_MS else UI_UPDATE_MS
                )
            }
        }

    override fun onCreate(
        savedInstanceState: Bundle?
    ) {
        super.onCreate(
            savedInstanceState
        )

        setContentView(
            R.layout.activity_main
        )

        audioManager =
            getSystemService(
                Context.AUDIO_SERVICE
            ) as AudioManager

        deviceStatusView =
            findViewById(
                R.id.deviceStatus
            )

        statusView =
            findViewById(
                R.id.status
            )

        recordStateView =
            findViewById(
                R.id.recordState
            )

        recordTimeView =
            findViewById(
                R.id.recordTime
            )

        peakValueView =
            findViewById(
                R.id.peakValue
            )

        fileView =
            findViewById(
                R.id.file
            )

        waveformView =
            findViewById(
                R.id.waveform
            )

        meterView =
            findViewById(
                R.id.meter
            )

        startButton =
            findViewById(
                R.id.start
            )

        stopButton =
            findViewById(
                R.id.stop
            )

        openFileButton =
            findViewById(
                R.id.openFile
            )

        takesButton =
            findViewById(
                R.id.takes
            )

        fitButton =
            findViewById(
                R.id.fitWaveform
            )

        playButton =
            findViewById(
                R.id.playSelection
            )

        deleteButton =
            findViewById(
                R.id.deleteSelection
            )

        cropButton =
            findViewById(
                R.id.cropSelection
            )

        saveAsButton =
            findViewById(
                R.id.saveAs
            )

        fadeInButton =
            findViewById(
                R.id.fadeIn
            )

        fadeOutButton =
            findViewById(
                R.id.fadeOut
            )

        normalizeButton =
            findViewById(
                R.id.normalize
            )

        fadeInButton.setOnClickListener { fadeSelection(fadeIn = true) }
        fadeOutButton.setOnClickListener { fadeSelection(fadeIn = false) }
        normalizeButton.setOnClickListener { normalizeTrack() }

        undoButton =
            findViewById(
                R.id.undo
            )

        silenceButton =
            findViewById(
                R.id.silenceSelection
            )

        silenceButton.setOnClickListener { silenceSelection() }

        undoButton.setOnClickListener {
            if (!undoLastEdit()) {
                showMessage("Нечего отменять")
            }
        }

        waveformView
            .onViewportChanged =
            { _, _ ->
                scheduleDetailLoad()
            }

        waveformView
            .onSelectionChanged =
            { start, end ->
                selectionStart =
                    start

                selectionEnd =
                    end

                updateEditButtons(
                    RecorderService.recording
                )
            }

        waveformView
            .onPlayheadChanged =
            { position ->
                playbackPosition =
                    position

                if (
                    playbackActive
                ) {
                    playSelection()
                }
            }

        startButton
            .setOnClickListener {
                if (
                    hasRecordPermission()
                ) {
                    startCapture()
                } else {
                    requestRequiredPermissions()
                }
            }

        stopButton
            .setOnClickListener {
                if (
                    RecorderService.recording
                ) {
                    startService(
                        Intent(
                            this,
                            RecorderService::class.java
                        ).apply {
                            action =
                                RecorderService.ACTION_STOP
                        }
                    )
                } else {
                    player.stop()
                    playbackActive =
                        false
                }
            }

        openFileButton
            .setOnClickListener {
                openWavPicker()
            }

        takesButton
            .setOnClickListener {
                startActivityForResult(
                    Intent(
                        this,
                        RecordingsActivity::class.java
                    ),
                    REQUEST_TAKES
                )
            }

        fitButton
            .setOnClickListener {
                waveformView.resetZoom()
            }

        meterView
            .setOnClickListener {
                // Clear the CLIP latch and the take maximum.
                RecorderService.meter.clearHold()
                meterBallistics.reset()
                updateMeter(
                    RecorderService.recording
                )
            }

        playButton
            .setOnClickListener {
                playSelection()
            }

        deleteButton
            .setOnClickListener {
                deleteSelection()
            }

        cropButton
            .setOnClickListener {
                cropSelection()
            }

        saveAsButton
            .setOnClickListener {
                openSaveAsPicker()
            }

        audioManager
            .registerAudioDeviceCallback(
                deviceCallback,
                handler
            )

        waveformView.showIdle()
        refreshVolt()
        recoverInterruptedRecordings()

        tracksTitle =
            findViewById(
                R.id.tracksTitle
            )

        mixdownButton =
            findViewById(
                R.id.mixdown
            )

        newProjectButton =
            findViewById(
                R.id.newProject
            )

        mixdownButton.setOnClickListener { mixdown() }
        findViewById<Button>(R.id.help).setOnClickListener { showHelp() }
        addTrackButton = findViewById(R.id.addTrack)
        removeTrackButton = findViewById(R.id.removeTrack)
        addTrackButton.setOnClickListener { addEmptyTrack(activate = true) }
        removeTrackButton.setOnClickListener { confirmRemoveTrack(activeIndex) }
        newProjectButton.setOnClickListener { confirmNewProject() }

        waveformView.onLaneSelected = { activateTrack(it) }
        waveformView.onLaneMixChanged = { index, mix -> onTrackMix(index, mix) }
        waveformView.onLaneMenu = { onTrackMenu(it) }
        waveformView.onLaneMoved = { index, offset -> onTrackMoved(index, offset) }

        refreshTracks()
        restoreProject()
    }

    /** Publishes recordings cut off by a crash/reboot (see RecordingRecovery). */
    private fun recoverInterruptedRecordings() {
        Thread {
            val result =
                runCatching {
                    RecordingRecovery.run(
                        applicationContext
                    )
                }.getOrNull()
                    ?: return@Thread

            val message =
                when {
                    result.recovered.size == 1 ->
                        "Восстановлена прерванная запись: ${result.recovered.first()}"

                    result.recovered.size > 1 ->
                        "Восстановлено прерванных записей: ${result.recovered.size}"

                    result.failed.isNotEmpty() ->
                        "Не удалось восстановить: ${result.failed.joinToString()}"

                    else ->
                        null
                }
                    ?: return@Thread

            runOnUiThread {
                if (!isDestroyed) {
                    showMessage(
                        message
                    )
                }
            }
        }.apply {
            name =
                "Volt1-Recovery"

            start()
        }
    }

    override fun onResume() {
        super.onResume()

        refreshVolt()

        handler.removeCallbacks(
            updateUi
        )

        handler.post(
            updateUi
        )
    }

    override fun onPause() {
        handler.removeCallbacks(
            updateUi
        )

        super.onPause()
    }

    // Only reached on API 31-32; API 33+ uses OnBackInvokedCallback
    // (android:enableOnBackInvokedCallback="true", see updateBackCallback).
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated(
        "Android back callback compatibility"
    )
    override fun onBackPressed() {
        if (!handleBack()) {
            super.onBackPressed()
        }
    }

    private fun backHasWork(): Boolean =
        RecorderService.recording ||
            playbackActive ||
            editHistory.isNotEmpty()

    private fun updateBackCallback() {
        if (
            Build.VERSION.SDK_INT <
            Build.VERSION_CODES.TIRAMISU
        ) {
            return
        }

        val wanted =
            backHasWork()

        if (
            wanted ==
            backCallbackRegistered
        ) {
            return
        }

        val callback =
            (backCallback as? OnBackInvokedCallback)
                ?: OnBackInvokedCallback {
                    handleBack()
                    updateBackCallback()
                }.also {
                    backCallback = it
                }

        if (wanted) {
            onBackInvokedDispatcher
                .registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback
                )
        } else {
            onBackInvokedDispatcher
                .unregisterOnBackInvokedCallback(
                    callback
                )
        }

        backCallbackRegistered =
            wanted
    }

    /** Returns true when Back was consumed. */
    private fun handleBack(): Boolean {
        if (
            RecorderService.recording
        ) {
            startService(
                Intent(
                    this,
                    RecorderService::class.java
                ).apply {
                    action =
                        RecorderService.ACTION_STOP
                }
            )

            return true
        }

        if (
            playbackActive
        ) {
            player.stop()

            playbackActive =
                false

            return true
        }

        return undoLastEdit()
    }

    override fun onDestroy() {
        player.stop()
        saveProject()
        clearEditingSession()

        if (
            backCallbackRegistered &&
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.TIRAMISU
        ) {
            (backCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher
                    .unregisterOnBackInvokedCallback(it)
            }
            backCallbackRegistered = false
        }

        audioManager
            .unregisterAudioDeviceCallback(
                deviceCallback
            )

        super.onDestroy()
    }

    private fun hasRecordPermission():
        Boolean =

        checkSelfPermission(
            Manifest.permission.RECORD_AUDIO
        ) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        val permissions =
            mutableListOf(
                Manifest.permission.RECORD_AUDIO
            )

        if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.TIRAMISU
        ) {
            permissions +=
                Manifest.permission
                    .POST_NOTIFICATIONS
        }

        requestPermissions(
            permissions.toTypedArray(),
            REQUEST_PERMISSIONS
        )
    }

    private fun findVolt():
        AudioDeviceInfo? {

        return audioManager
            .getDevices(
                AudioManager.GET_DEVICES_INPUTS
            )
            .asSequence()
            .filter {
                it.type ==
                    AudioDeviceInfo
                        .TYPE_USB_DEVICE ||
                    it.type ==
                    AudioDeviceInfo
                        .TYPE_USB_HEADSET
            }
            .firstOrNull {
                Volt1Device.isVolt1Name(
                    it.productName
                )
            }
    }

    private fun refreshVolt() {
        val volt =
            findVolt()

        detectedVolt =
            volt

        if (
            volt == null
        ) {
            deviceStatusView.text =
                "○ Volt 1 не подключён"

            deviceStatusView
                .setTextColor(
                    COLOR_MUTED
                )

            return
        }

        val supports48k =
            Volt1Device.supports48k(
                volt.sampleRates
            )

        deviceStatusView.text =
            if (supports48k) {
                "● Volt 1 • USB • 48 кГц"
            } else {
                "● Volt 1 • нет 48 кГц"
            }

        deviceStatusView
            .setTextColor(
                if (supports48k) {
                    COLOR_READY
                } else {
                    COLOR_RECORDING
                }
            )
    }

    private fun startCapture() {
        val volt =
            findVolt()

        if (
            volt == null
        ) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Volt 1 не подключён")
                .setMessage(
                    "Запись идёт только с Volt 1, чтобы гарантировать 24 бит / 48 кГц без обработки Android.\n\n" +
                        "Подключите Volt 1 кабелем USB-C (через OTG-переходник, если нужно). " +
                        "Если телефон не тянет питание, подайте на Volt 1 внешнее питание 5 В.\n\n" +
                        "Без Volt 1 можно открыть готовый WAV: «Добавить…»."
                )
                .setPositiveButton("Понятно", null)
                .show()

            return
        }

        if (
            !Volt1Device.supports48k(
                volt.sampleRates
            )
        ) {
            showMessage(
                "Volt 1/Android " +
                    "не объявляет 48 кГц"
            )

            return
        }

        // Target: the active track if it is empty, else a new empty track.
        val active = tracks.getOrNull(activeIndex)
        if (active == null || !active.isEmpty) {
            if (tracks.size >= Mixer.MAX_TRACKS) {
                showMessage(
                    "Уже ${Mixer.MAX_TRACKS} дорожки — уберите одну или выберите пустую"
                )
                return
            }
            addEmptyTrack(activate = true)
        }

        player.stop()
        playbackActive = false
        syncActiveTrack()

        // The take starts at the playhead (0 in an empty project).
        val hasAudio = tracks.any { it.info != null }
        recordTrackId = tracks[activeIndex].id
        recordStartFrame =
            if (hasAudio) SelectionMath.cursorFrame(timelineFrames(), playbackPosition) else 0L
        overdubPending = hasAudio

        lastShownServiceError = ""

        statusView.text =
            "Проверка тракта Volt 1…"

        startForegroundService(
            Intent(
                this,
                RecorderService::class.java
            ).apply {
                action =
                    RecorderService.ACTION_START

                putExtra(
                    RecorderService
                        .EXTRA_DEVICE_ID,
                    volt.id
                )
            }
        )
    }

    private fun openWavPicker() {
        val intent =
            Intent(
                Intent.ACTION_OPEN_DOCUMENT
            ).apply {
                addCategory(
                    Intent.CATEGORY_OPENABLE
                )

                type =
                    "*/*"

                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }

        startActivityForResult(
            intent,
            REQUEST_OPEN_WAV
        )
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(
            requestCode,
            resultCode,
            data
        )

        if (
            requestCode == REQUEST_TAKES
        ) {
            if (
                resultCode == RESULT_OK &&
                data != null
            ) {
                applyTakesResult(
                    data
                )
            }

            return
        }

        if (
            resultCode !=
            RESULT_OK
        ) {
            return
        }

        val uri =
            data?.data ?: return

        when (
            requestCode
        ) {
            REQUEST_OPEN_WAV -> {
                if (
                    data.flags and
                    Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
                ) {
                    runCatching {
                        contentResolver
                            .takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                    }
                }

                addTrack(
                    uri,
                    resolveDisplayName(
                        uri
                    )
                )
            }

            REQUEST_SAVE_WAV -> {
                saveAsToUri(
                    uri
                )
            }
        }
    }

    /** Reflects deletes/renames from the takes list and opens a chosen take. */
    private fun applyTakesResult(
        data: Intent
    ) {
        val info =
            currentInfo

        val deleted =
            data.getStringArrayListExtra(
                RecordingsActivity.EXTRA_DELETED
            ).orEmpty()

        // Tracks whose file was deleted leave the project.
        tracks
            .withIndex()
            .filter { (_, t) ->
                t.baseUri.toString() in deleted ||
                    t.uri.toString() in deleted ||
                    (info != null && t.uri == info.uri && info.uri.toString() in deleted)
            }
            .map { it.index }
            .sortedDescending()
            .forEach { removeTrack(it) }

        data.getStringArrayListExtra(
            RecordingsActivity.EXTRA_RENAMED
        ).orEmpty().forEach { entry ->
            val uri =
                entry.substringBefore('\n')

            val name =
                entry.substringAfter('\n')

            if (
                currentInfo?.uri?.toString() == uri &&
                !editDirty
            ) {
                sessionDisplayName =
                    name
            }

            tracks
                .filter { it.baseUri.toString() == uri }
                .forEach { it.name = name }
        }

        refreshTracks()

        val uri =
            data.data ?: return

        val displayName =
            data.getStringExtra(
                RecordingsActivity.EXTRA_DISPLAY_NAME
            ) ?: resolveDisplayName(uri)

        addTrack(
            uri,
            displayName
        )
    }

    private fun resolveDisplayName(
        uri: Uri
    ): String {
        contentResolver.query(
            uri,
            arrayOf(
                OpenableColumns
                    .DISPLAY_NAME
            ),
            null,
            null,
            null
        )?.use { cursor ->
            if (
                cursor.moveToFirst() &&
                !cursor.isNull(0)
            ) {
                return cursor
                    .getString(0)
            }
        }

        return uri.lastPathSegment
            ?.substringAfterLast(
                '/'
            )
            ?.takeIf {
                it.isNotBlank()
            }
            ?: "selected_audio.wav"
    }

    private fun loadAppRecording(
        displayName: String
    ) {
        Thread {
            val uri =
                findMediaStoreUri(
                    displayName
                )

            if (
                uri == null
            ) {
                runOnUiThread {
                    showMessage(
                        "Не удалось открыть " +
                            displayName
                    )
                }

                return@Thread
            }

            runOnUiThread {
                addTrack(
                    uri,
                    displayName
                )
            }
        }.apply {
            name =
                "Volt1-Find-Recording"

            start()
        }
    }

    private fun findMediaStoreUri(
        displayName: String
    ): Uri? {
        val projection =
            arrayOf(
                MediaStore.Audio.Media._ID
            )

        val selection =
            "${MediaStore.Audio.Media.DISPLAY_NAME} = ?"

        val args =
            arrayOf(
                displayName
            )

        val sort =
            "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        contentResolver.query(
            MediaStore.Audio.Media
                .EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            sort
        )?.use { cursor ->
            if (
                cursor.moveToFirst()
            ) {
                val id =
                    cursor.getLong(
                        cursor
                            .getColumnIndexOrThrow(
                                MediaStore.Audio.Media._ID
                            )
                    )

                return ContentUris
                    .withAppendedId(
                        MediaStore.Audio.Media
                            .EXTERNAL_CONTENT_URI,
                        id
                    )
            }
        }

        return null
    }

    private fun loadRecording(
        uri: Uri,
        displayName: String,
        restoreState: EditState? = null,
        keepViewport: Boolean = false,
        viewAfterLoad: ((WavInfo) -> ViewRestore)? = null
    ) {
        player.stop()
        playbackActive = false

        val generation =
            ++loadGeneration

        statusView.text =
            "Загрузка…"

        Thread {
            try {
                val info =
                    WavFile.readInfo(
                        context = this,
                        uri = uri,
                        displayName =
                            displayName
                    )

                val peaks =
                    WavFile.loadWaveform(
                        context = this,
                        info = info,
                        pointCount =
                            WAVEFORM_POINTS
                    )

                runOnUiThread {
                    if (
                        generation !=
                        loadGeneration ||
                        RecorderService.recording
                    ) {
                        return@runOnUiThread
                    }

                    currentInfo =
                        info

                    tracks.getOrNull(activeIndex)?.let { track ->
                        track.uri = info.uri
                        track.info = info
                        track.name = sessionDisplayName ?: info.displayName
                        track.dirty = editDirty
                        track.isWorking = workingUri == info.uri
                    }
                    refreshTracks()

                    val targetSelectionStart =
                        restoreState
                            ?.selectionStart
                            ?: 0f

                    val targetSelectionEnd =
                        restoreState
                            ?.selectionEnd
                            ?: 1f

                    val targetPlaybackPosition =
                        restoreState
                            ?.playbackPosition
                            ?: 0f

                    tracks.getOrNull(activeIndex)?.peaks =
                        peaks

                    pushLanes(
                        resetViewport =
                            !keepViewport
                    )

                    scheduleDetailLoad()

                    selectionStart =
                        targetSelectionStart

                    selectionEnd =
                        targetSelectionEnd

                    playbackPosition =
                        targetPlaybackPosition

                    waveformView
                        .setSelection(
                            selectionStart,
                            selectionEnd
                        )

                    waveformView
                        .setPlaybackPosition(
                            playbackPosition
                        )

                    // Same place and zoom as before the edit / undo.
                    val view =
                        viewAfterLoad?.invoke(info)
                            ?: restoreState?.let {
                                ViewRestore(it.visibleStart, it.visibleEnd, it.playbackPosition)
                            }

                    if (view != null && !keepViewport) {
                        playbackPosition =
                            view.playback

                        waveformView.setViewport(
                            view.visibleStart,
                            view.visibleEnd
                        )

                        waveformView.setPlaybackPosition(
                            playbackPosition
                        )
                    }

                    fileView.text =
                        sessionDisplayName
                            ?: info.displayName

                    statusView.text =
                        "Редактор • PCM24 / 48 кГц / моно"

                    updateEditButtons(
                        false
                    )
                }

            } catch (
                t: Throwable
            ) {
                runOnUiThread {
                    if (
                        generation ==
                        loadGeneration
                    ) {
                        showMessage(
                            t.message
                                ?: "Не удалось открыть WAV"
                        )
                    }
                }
            }
        }.apply {
            name =
                "Volt1-Load-Waveform"

            start()
        }
    }

    private fun playSelection() {
        if (tracks.none { it.info != null }) return
        val info = currentInfo

        player.stop()

        // Selection only limits playback on a track with audio.
        val selected =
            if (info != null) {
                val (s0, e0) = selectedFrames(info)
                activeOffset() + s0 to activeOffset() + e0
            } else {
                0L to timelineFrames()
            }

        val cursorFrame =
            SelectionMath.cursorFrame(
                timelineFrames(),
                playbackPosition
            )

        val selectionIsPartial =
            selectionEnd -
                selectionStart <
                MAX_FULL_SELECTION

        val cursorInsideSelection =
            cursorFrame >=
                selected.first &&
                cursorFrame <
                selected.second

        val endFrame =
            if (
                selectionIsPartial &&
                cursorInsideSelection
            ) {
                selected.second
            } else {
                timelineFrames()
            }

        val safeEnd =
            endFrame.coerceAtLeast(
                cursorFrame + 1L
            )

        playbackActive =
            true

        waveformView
            .setPlaybackPosition(
                playbackPosition
            )

        // Each playback gets its own clock: late reports of a replaced
        // playback only reach their own (stopped) clock.
        val clock =
            PlayheadClock(
                48_000
            ).apply {
                start(
                    cursorFrame,
                    safeEnd,
                    System.nanoTime()
                )
            }

        playheadClock =
            clock

        startPlayheadAnimation()

        // All tracks play together; the range follows the edited track.
        syncActiveTrack()

        val playing =
            tracks.filter { it.info != null }

        playingTrackIds =
            playing.map { it.id }

        player.processor =
            EffectsProcessor(playing.map { it.fx })

        player.play(
            context = this,
            sources = playing.map { it.info!! },
            offsets = playing.map { it.offset },
            mixGains = Mixer.gains(playing.map { it.mix }),
            startFrame =
                cursorFrame,
            endFrameExclusive =
                safeEnd,
            onProgress = {
                frame ->
                // Timestamp taken on the player thread, not on arrival.
                val reportedAt =
                    System.nanoTime()

                runOnUiThread {
                    clock.onReport(
                        frame,
                        reportedAt
                    )
                }
            },
            onFinished = {
                error ->
                runOnUiThread {
                    if (
                        clock.running &&
                        playheadClock === clock &&
                        error == null
                    ) {
                        showPlayheadFrame(
                            clock.estimate(
                                System.nanoTime()
                            )
                        )
                    }

                    clock.stop()

                    playbackActive =
                        false

                    if (
                        error != null
                    ) {
                        showMessage(
                            error
                        )
                    }
                }
            }
        )
    }

    private var playheadClock:
        PlayheadClock? = null

    private var playheadAnimating =
        false

    /** Redraws the playhead on every display frame while playing. */
    private val playheadFrame =
        object : android.view.Choreographer.FrameCallback {
            override fun doFrame(
                frameTimeNanos: Long
            ) {
                val clock =
                    playheadClock

                if (
                    !playbackActive ||
                    clock == null ||
                    !clock.running
                ) {
                    playheadAnimating =
                        false

                    return
                }

                showPlayheadFrame(
                    clock.estimate(
                        System.nanoTime()
                    )
                )

                updateTrackLevels()

                android.view.Choreographer
                    .getInstance()
                    .postFrameCallback(
                        this
                    )
            }
        }

    /** Post-fader levels of the playing tracks, mapped to their rows. */
    private fun updateTrackLevels() {
        val levels = FloatArray(tracks.size)
        if (playbackActive) {
            playingTrackIds.forEachIndexed { source, id ->
                val row = tracks.indexOfFirst { it.id == id }
                if (row >= 0 && source < player.meters.size) {
                    levels[row] = player.meters[source].drainPeak()
                }
            }
        }
        waveformView.setLaneLevels(android.os.SystemClock.uptimeMillis(), levels)
    }

    private fun startPlayheadAnimation() {
        if (playheadAnimating) return

        playheadAnimating =
            true

        android.view.Choreographer
            .getInstance()
            .postFrameCallback(
                playheadFrame
            )
    }

    private fun showPlayheadFrame(
        frame: Long
    ) {
        val timeline = timelineFrames()
        if (timeline <= 0L) return

        playbackPosition =
            (frame.toDouble() / timeline.toDouble())
                .toFloat()
                .coerceIn(0f, 1f)

        waveformView
            .setPlaybackPosition(
                playbackPosition
            )
    }

    private fun deleteSelection() =
        rangeEdit(
            emptyMessage = "Переместите оба вертикальных маркера к удаляемому фрагменту",
            busy = "Вырезаю…",
            done = "Вырезано • не сохранено",
            failed = "Ошибка удаления",
            keepsLength = false,
            frameMap = { start, end -> { f -> EditMapping.afterDelete(f, start, end) } },
            playheadAfter = { start, _ -> start }
        ) { info, start, end ->
            WavFile.deleteSelectionWorking(this, info, start, end)
        }

    private fun cropSelection() =
        rangeEdit(
            emptyMessage = "Сдвиньте вертикальные маркеры к нужному диапазону",
            busy = "Обрезаю…",
            done = "Оставлен выделенный участок • не сохранено",
            failed = "Ошибка сохранения",
            keepsLength = false,
            frameMap = { start, end -> { f -> EditMapping.afterCrop(f, start, end) } },
            playheadAfter = { _, _ -> 0L }
        ) { info, start, end ->
            WavFile.cropSelectionWorking(this, info, start, end)
        }

    private fun fadeSelection(
        fadeIn: Boolean
    ) =
        rangeEdit(
            emptyMessage = "Выделите участок",
            busy = if (fadeIn) "Нарастание…" else "Затухание…",
            done = if (fadeIn) "Нарастание применено • не сохранено" else "Затухание применено • не сохранено",
            failed = "Ошибка обработки",
            keepsLength = true
        ) { info, start, end ->
            WavFile.fadeSelectionWorking(this, info, start, end, fadeIn)
        }

    private fun silenceSelection() =
        rangeEdit(
            emptyMessage = "Выделите участок",
            busy = "Очищаю…",
            done = "Участок очищен • не сохранено",
            failed = "Ошибка обработки",
            keepsLength = true
        ) { info, start, end ->
            WavFile.silenceSelectionWorking(this, info, start, end)
        }

    private fun normalizeTrack() {
        val info =
            currentInfo ?: return

        runWorkingEdit(
            info = info,
            busy = "Нормализация до −1 dBFS…",
            done = "Нормализовано до −1 dBFS • не сохранено",
            failed = "Ошибка нормализации",
            keepsLength = true
        ) {
            WavFile.normalizeWorking(this, info)
        }
    }

    /** Edit of the selected frame range (requires a partial selection). */
    private fun rangeEdit(
        emptyMessage: String,
        busy: String,
        done: String,
        failed: String,
        keepsLength: Boolean,
        frameMap: ((Long, Long) -> (Long) -> Long)? = null,
        playheadAfter: ((Long, Long) -> Long)? = null,
        operation: (WavInfo, Long, Long) -> Uri
    ) {
        val info =
            currentInfo ?: return

        if (
            SelectionMath.hasRange(selectionStart, selectionEnd) &&
            TimelineMath.toClip(
                SelectionMath.selectedFrames(timelineFrames(), selectionStart, selectionEnd).first,
                SelectionMath.selectedFrames(timelineFrames(), selectionStart, selectionEnd).second,
                activeOffset(),
                info.totalFrames
            ) == null
        ) {
            showMessage(
                "Выделение не задевает файл этой дорожки"
            )

            return
        }

        val (start, end) =
            selectedFrames(
                info
            )

        val selected =
            end - start

        if (
            selected <= 0L ||
            selected >= info.totalFrames
        ) {
            showMessage(
                emptyMessage
            )

            return
        }

        // Length-changing edits: keep zoom and stay at the edit point.
        val (visibleStart, visibleEnd) =
            waveformView.visibleWindow()

        val viewAfter: ((WavInfo) -> ViewRestore)? =
            frameMap?.let { makeMap ->
                val clipMap = makeMap(start, end)
                val offset = activeOffset()
                // Map in timeline frames; the clip keeps its position.
                val map = { f: Long -> if (f < offset) f else offset + clipMap(f - offset) }
                val playhead = offset + (playheadAfter?.invoke(start, end) ?: clipMap(start))
                val oldTotal = timelineFrames()
                val activeId = tracks.getOrNull(activeIndex)?.id
                ({ newInfo: WavInfo ->
                    val others = tracks
                        .filter { it.id != activeId }
                        .maxOfOrNull { it.offset + (it.info?.totalFrames ?: 0L) } ?: 0L
                    EditMapping.viewport(
                        oldTotal = oldTotal,
                        newTotal = maxOf(others, offset + newInfo.totalFrames),
                        visibleStart = visibleStart,
                        visibleEnd = visibleEnd,
                        playbackFrame = playhead,
                        map = map
                    )
                })
            }

        runWorkingEdit(info, busy, done, failed, keepsLength, viewAfter) {
            operation(info, start, end)
        }
    }

    /**
     * Runs an edit that writes a new pending working file, pushes the
     * previous state for undo and loads the result. Length-preserving
     * edits keep selection, playhead and zoom.
     */
    private fun runWorkingEdit(
        info: WavInfo,
        busy: String,
        done: String,
        failed: String,
        keepsLength: Boolean,
        viewAfter: ((WavInfo) -> ViewRestore)? = null,
        operation: () -> Uri
    ) {
        player.stop()
        playbackActive = false

        setEditingBusy(
            true,
            busy
        )

        val previousState =
            captureEditState(
                info
            )

        Thread {
            try {
                val newUri =
                    operation()

                runOnUiThread {
                    editHistory.addLast(
                        previousState
                    )

                    ownedWorkingUris.add(
                        newUri
                    )

                    workingUri =
                        newUri

                    editDirty =
                        true

                    setEditingBusy(
                        false,
                        done
                    )

                    loadRecording(
                        uri = newUri,
                        displayName =
                            sessionDisplayName
                                ?: info.displayName,
                        restoreState =
                            if (keepsLength) previousState else null,
                        keepViewport =
                            keepsLength,
                        viewAfterLoad =
                            viewAfter
                    )
                }

            } catch (
                t: Throwable
            ) {
                runOnUiThread {
                    setEditingBusy(
                        false,
                        t.message
                            ?: failed
                    )
                }
            }
        }.apply {
            name =
                "Volt1-Edit"

            start()
        }
    }

    private fun openSaveAsPicker() {
        val info =
            currentInfo ?: return

        val baseName =
            (
                sessionDisplayName
                    ?: info.displayName
                )
                .removeSuffix(
                    ".wav"
                )
                .removeSuffix(
                    ".WAV"
                )
                .ifBlank {
                    "Volt1_Edit"
                }

        val intent =
            Intent(
                Intent.ACTION_CREATE_DOCUMENT
            ).apply {
                addCategory(
                    Intent.CATEGORY_OPENABLE
                )

                type =
                    "audio/wav"

                putExtra(
                    Intent.EXTRA_TITLE,
                    "${baseName}_edit.wav"
                )

                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }

        startActivityForResult(
            intent,
            REQUEST_SAVE_WAV
        )
    }

    private fun saveAsToUri(
        destinationUri: Uri
    ) {
        val info =
            currentInfo ?: return

        player.stop()
        playbackActive = false

        setEditingBusy(
            true,
            "Сохранение WAV…"
        )

        Thread {
            try {
                WavFile.exportToUri(
                    context = this,
                    info = info,
                    destinationUri =
                        destinationUri
                )

                val savedName =
                    resolveDisplayName(
                        destinationUri
                    )

                runCatching {
                    contentResolver.takePersistableUriPermission(
                        destinationUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }

                runOnUiThread {
                    editDirty =
                        false

                    sessionDisplayName =
                        savedName

                    // The project now refers to the saved file.
                    tracks.getOrNull(activeIndex)?.let {
                        it.baseUri = destinationUri
                        it.name = savedName
                        it.dirty = false
                    }
                    saveProject()
                    refreshTracks()

                    setEditingBusy(
                        false,
                        "Сохранено: $savedName"
                    )

                    fileView.text =
                        savedName
                }

            } catch (
                t: Throwable
            ) {
                runOnUiThread {
                    setEditingBusy(
                        false,
                        t.message
                            ?: "Ошибка сохранения"
                    )
                }
            }
        }.apply {
            name =
                "Volt1-Save-As"

            start()
        }
    }

    private fun clearEditingSession() {
        editHistory.clear()

        val uris =
            ownedWorkingUris
                .toList()

        ownedWorkingUris.clear()

        uris.forEach {
            uri ->
            WavFile.discardPending(
                this,
                uri
            )
        }

        workingUri =
            null
    }

    private fun captureEditState(
        info: WavInfo
    ): EditState =
        EditState(
            trackId = tracks.getOrNull(activeIndex)?.id ?: 0,
            uri = info.uri,
            displayName =
                sessionDisplayName
                    ?: info.displayName,
            isWorking =
                workingUri ==
                    info.uri,
            dirty =
                editDirty,
            selectionStart =
                selectionStart,
            selectionEnd =
                selectionEnd,
            playbackPosition =
                playbackPosition,
            visibleStart =
                waveformView.visibleWindow().first,
            visibleEnd =
                waveformView.visibleWindow().second
        )

    private fun undoLastEdit():
        Boolean {

        if (
            editHistory.isEmpty()
        ) {
            return false
        }

        player.stop()
        playbackActive =
            false

        val state =
            editHistory.removeLast()

        // The edit may belong to another track: switch to it first.
        val targetIndex =
            tracks.indexOfFirst { it.id == state.trackId }

        if (targetIndex < 0) {
            // Its track was removed; skip to the next older edit.
            return undoLastEdit()
        }

        syncActiveTrack()

        val target =
            tracks[targetIndex]

        if (
            target.isWorking &&
            ownedWorkingUris.remove(
                target.uri
            )
        ) {
            WavFile.discardPending(
                this,
                target.uri
            )
        }

        activeIndex =
            targetIndex

        workingUri =
            if (
                state.isWorking
            ) {
                state.uri
            } else {
                null
            }

        editDirty =
            state.dirty

        sessionDisplayName =
            state.displayName

        selectionStart =
            state.selectionStart

        selectionEnd =
            state.selectionEnd

        playbackPosition =
            state.playbackPosition

        statusView.text =
            "Отменено • предыдущая версия восстановлена"

        loadRecording(
            uri = state.uri,
            displayName =
                state.displayName,
            restoreState =
                state
        )

        return true
    }

    // ---- project / tracks ------------------------------------------------

    /** Copies the editor state of the active track back into [tracks]. */
    private fun syncActiveTrack() {
        val track = tracks.getOrNull(activeIndex) ?: return
        val info = currentInfo ?: return
        track.uri = info.uri
        track.info = info
        track.name = sessionDisplayName ?: info.displayName
        track.dirty = editDirty
        track.isWorking = workingUri == info.uri
    }

    /** Adds a track (or replaces the active one when full) and edits it. */
    private fun addTrack(uri: Uri, displayName: String) {
        player.stop()
        playbackActive = false
        syncActiveTrack()

        val track = Track(
            id = nextTrackId++,
            baseUri = uri,
            uri = uri,
            name = displayName
        )

        if (tracks.size < Mixer.MAX_TRACKS) {
            tracks += track
            activeIndex = tracks.lastIndex
        } else {
            tracks[activeIndex] = track
            showMessage("Дорожек уже ${Mixer.MAX_TRACKS}: заменена активная дорожка")
        }

        saveProject()
        loadActiveTrack()
    }

    private fun activateTrack(index: Int) {
        if (index == activeIndex && currentInfo != null) return
        if (index !in tracks.indices) return
        player.stop()
        playbackActive = false
        val keep = currentInfo?.let { captureEditState(it) }
        syncActiveTrack()
        activeIndex = index
        saveProject()
        loadActiveTrack(keep)
    }

    /** Loads the active track into the editor (keeps its edit state). */
    private fun loadActiveTrack(keepView: EditState? = null) {
        val track = tracks.getOrNull(activeIndex)
        if (track == null) {
            currentInfo = null
            sessionDisplayName = null
            workingUri = null
            editDirty = false
            waveformView.showIdle()
            refreshTracks()
            updateEditButtons(RecorderService.recording)
            return
        }
        if (track.isEmpty) {
            // Nothing to edit; lanes still show the other tracks.
            currentInfo = null
            sessionDisplayName = track.name
            workingUri = null
            editDirty = false
            pushLanes()
            refreshTracks()
            updateEditButtons(RecorderService.recording)
            statusView.text = "Пустая дорожка ${activeIndex + 1}: ● ЗАПИСЬ запишет сюда"
            return
        }
        workingUri = if (track.isWorking) track.uri else null
        editDirty = track.dirty
        sessionDisplayName = track.name
        loadRecording(track.uri, track.name, restoreState = keepView)
    }

    /** "+ Дорожка": an empty track to record into. */
    private fun addEmptyTrack(activate: Boolean) {
        if (tracks.size >= Mixer.MAX_TRACKS) {
            showMessage("Уже ${Mixer.MAX_TRACKS} дорожки — уберите одну")
            return
        }
        syncActiveTrack()
        val number = tracks.size + 1
        tracks += Track(nextTrackId++, Uri.EMPTY, Uri.EMPTY, "Дорожка $number")
        if (activate) {
            activeIndex = tracks.lastIndex
            currentInfo = null
        }
        saveProject()
        if (activate) loadActiveTrack() else refreshTracks()
    }

    /** A finished take fills the track it was recorded into. */
    private fun fillRecordedTrack(uri: Uri, name: String) {
        val index = tracks.indexOfFirst { it.id == recordTrackId && it.isEmpty }
        if (index < 0) {
            addTrack(uri, name)
            return
        }
        val track = tracks[index]
        track.baseUri = uri
        track.uri = uri
        track.name = name
        track.offset = recordStartFrame
        activeIndex = index
        recordTrackId = -1
        saveProject()
        currentInfo = null
        loadActiveTrack()
        if (track.offset > 0L) {
            showMessage(
                "Записано с ${TimeFormat.duration(track.offset * 1000L / 48_000L)}. " +
                    "Если дубль сдвинут относительно других дорожек — потяните его за заголовок"
            )
        }
    }

    /** While recording, play the other tracks from the take's start. */
    private fun startOverdubPlayback() {
        overdubPending = false
        val playing = tracks.filter { it.info != null }
        if (playing.isEmpty()) return
        val end = timelineFrames()
        if (recordStartFrame >= end) return
        playingTrackIds = playing.map { it.id }
        player.processor = EffectsProcessor(playing.map { it.fx })
        overdubActive = true
        playbackActive = true
        player.play(
            context = this,
            sources = playing.map { it.info!! },
            offsets = playing.map { it.offset },
            mixGains = Mixer.gains(playing.map { it.mix }),
            startFrame = recordStartFrame,
            endFrameExclusive = end,
            onProgress = {},
            onFinished = { runOnUiThread { if (overdubActive) playbackActive = false } }
        )
    }

    /** After a failed recording: show the active track again. */
    private fun reloadActiveTrack() {
        if (currentInfo == null && tracks.isNotEmpty()) loadActiveTrack()
    }

    private fun removeTrack(index: Int) {
        if (index !in tracks.indices) return
        player.stop()
        playbackActive = false
        syncActiveTrack()

        val removed = tracks.removeAt(index)
        if (removed.isWorking && ownedWorkingUris.remove(removed.uri)) {
            WavFile.discardPending(this, removed.uri)
        }

        val wasActive = index == activeIndex
        if (index < activeIndex) activeIndex--
        activeIndex = activeIndex.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))

        saveProject()
        if (wasActive || tracks.isEmpty()) {
            currentInfo = null
            loadActiveTrack()
        } else {
            refreshTracks()
        }
    }

    private fun newProject() {
        player.stop()
        playbackActive = false
        clearEditingSession()
        tracks.clear()
        activeIndex = 0
        currentInfo = null
        saveProject()
        loadActiveTrack()
        showMessage("Новый проект")
    }

    private fun onTrackMix(index: Int, mix: TrackMix) {
        val track = tracks.getOrNull(index) ?: return
        track.mix = mix
        // Live while playing: same source order as the running playback.
        val byId = tracks.associateBy { it.id }
        val playing = playingTrackIds.mapNotNull { byId[it] }
        if (playing.isNotEmpty()) {
            player.setGains(Mixer.gains(playing.map { it.mix }))
        }
        refreshTracks()
        saveProject()
    }

    private fun onTrackMenu(index: Int) {
        val track = tracks.getOrNull(index) ?: return
        android.app.AlertDialog.Builder(this)
            .setTitle("Дорожка ${index + 1}: ${track.name}")
            .setItems(arrayOf("Эффекты…", "Панорама…", "Записать на эту дорожку", "Убрать дорожку")) { _, which ->
                when (which) {
                    0 -> EffectsDialog.show(this, track.name, track.fx) { onTrackEffects(index, it) }
                    1 -> showPanDialog(index)
                    2 -> armTrack(index)
                    3 -> confirmRemoveTrack(index)
                }
            }
            .show()
    }

    /** A clip was dragged to a new timeline position. */
    private fun onTrackMoved(index: Int, offset: Long) {
        val track = tracks.getOrNull(index) ?: return
        if (track.offset == offset) return
        player.stop()
        playbackActive = false
        track.offset = offset.coerceAtLeast(0L)
        // The view keeps selection, playhead and zoom at the same time in
        // seconds if the project length changes (and reports them back).
        pushLanes()
        saveProject()
        statusView.text = "Дорожка ${index + 1}: начало " +
            TimeFormat.duration(track.offset * 1000L / 48_000L)
    }

    private fun showHelp() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Управление")
            .setMessage(
                "Дорожки\n" +
                    "• Касание дорожки — сделать её активной (правки применяются к ней)\n" +
                    "• Тянуть заголовок файла — сдвинуть файл по времени\n" +
                    "• Тянуть нижний край дорожки — высота\n" +
                    "• Слева: M — заглушить, S — соло, фейдер (двойное касание — 0 дБ), индикатор\n" +
                    "• «⋯» слева вверху дорожки (или удержать заголовок файла) — меню: эффекты, панорама, записать сюда, убрать\n" +
                    "• «+ Дорожка» — пустая дорожка; ● ЗАПИСЬ пишет в активную пустую дорожку с позиции бегунка, другие дорожки при этом звучат\n\n" +
                    "Волна\n" +
                    "• Касание — перейти; касание вне выделения — снять выделение\n" +
                    "• Удержать и вести — выделить участок\n" +
                    "• Щипок — масштаб, свайп — сдвиг, вертикальный свайп — прокрутка дорожек\n\n" +
                    "«Назад» отменяет последнюю правку, останавливает запись или воспроизведение."
            )
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun onTrackEffects(index: Int, fx: TrackEffects) {
        val track = tracks.getOrNull(index) ?: return
        track.fx = fx
        // Live while playing, same source order as the running playback.
        val byId = tracks.associateBy { it.id }
        val playing = playingTrackIds.mapNotNull { byId[it] }
        (player.processor as? EffectsProcessor)?.update(playing.map { it.fx })
        refreshTracks()
        saveProject()
    }

    private fun showPanDialog(index: Int) {
        val track = tracks.getOrNull(index) ?: return
        val panBar = android.widget.SeekBar(this).apply {
            max = 200
            progress = ((track.mix.pan + 1f) * 100f).toInt()
            setPadding(48, 32, 48, 16)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Дорожка ${index + 1}: ${track.name}")
            .setMessage("Панорама: Л ← центр → П")
            .setView(panBar)
            .setPositiveButton("Готово") { _, _ ->
                val pan = (panBar.progress - 100) / 100f
                onTrackMix(index, track.mix.copy(pan = if (kotlin.math.abs(pan) < 0.03f) 0f else pan))
            }
            .setNeutralButton("По центру") { _, _ -> onTrackMix(index, track.mix.copy(pan = 0f)) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Records the next take onto [index]: empty tracks are filled, others get a new empty track. */
    private fun armTrack(index: Int) {
        val track = tracks.getOrNull(index) ?: return
        if (track.isEmpty) {
            activateTrack(index)
            statusView.text = "Дорожка ${index + 1} готова к записи: нажмите ● ЗАПИСЬ"
        } else {
            showMessage("На дорожке уже есть запись. «+ Дорожка» добавит пустую")
        }
    }

    private fun confirmRemoveTrack(index: Int) {
        val track = tracks.getOrNull(index) ?: return
        android.app.AlertDialog.Builder(this)
            .setTitle("Убрать дорожку из проекта?")
            .setMessage(
                if (track.isEmpty) track.name
                else track.name + "\n\nФайл записи останется в «Записях»."
            )
            .setPositiveButton("Убрать") { _, _ -> removeTrack(index) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun confirmNewProject() {
        if (tracks.isEmpty()) return
        android.app.AlertDialog.Builder(this)
            .setTitle("Новый проект?")
            .setMessage("Дорожки уберутся из проекта, несохранённые правки пропадут. Файлы записей останутся.")
            .setPositiveButton("Новый проект") { _, _ -> newProject() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun refreshTracks() {
        if (!::tracksTitle.isInitialized) return
        if (tracks.isNotEmpty()) pushLanes() else if (!RecorderService.recording) waveformView.showIdle()
        tracksTitle.text = "ДОРОЖКИ ${tracks.size}/${Mixer.MAX_TRACKS}"
        mixdownButton.isEnabled = tracks.any { it.info != null } && !RecorderService.recording
        newProjectButton.isEnabled = tracks.isNotEmpty() && !RecorderService.recording
        addTrackButton.isEnabled = tracks.size < Mixer.MAX_TRACKS && !RecorderService.recording
        removeTrackButton.isEnabled = tracks.isNotEmpty() && !RecorderService.recording
    }

    /** Renders all audible tracks to a stereo 24-bit WAV in Music/Volt1 Recorder. */
    private fun mixdown() {
        syncActiveTrack()
        val sources = tracks.filter { it.info != null }
        if (sources.isEmpty()) return
        val gains = Mixer.gains(sources.map { it.mix })
        player.stop()
        playbackActive = false
        setEditingBusy(true, "Сведение…")

        Thread {
            val result = runCatching {
                val name = "Volt1_Mix_" +
                    java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US)
                        .format(java.util.Date()) + "_24bit_48k_stereo.wav"
                val writer = Wav24Writer(this, 48_000, 2, name)
                var done = false
                val pfds = sources.map {
                    contentResolver.openFileDescriptor(it.info!!.uri, "r")
                        ?: error("Не удалось открыть ${it.name}")
                }
                try {
                    val inputs = pfds.map { java.io.FileInputStream(it.fileDescriptor) }
                    val stats = MixRenderer.render(
                        inputs.mapIndexed { i, input -> MixSource(input.channel, sources[i].info!!.layout, sources[i].offset) },
                        gains,
                        writer,
                        EffectsProcessor(sources.map { it.fx })
                    )
                    inputs.forEach { runCatching { it.close() } }
                    writer.closeAndPublish()
                    done = true
                    name to stats
                } finally {
                    pfds.forEach { runCatching { it.close() } }
                    if (!done) runCatching { writer.abort() }
                }
            }
            runOnUiThread {
                result
                    .onSuccess { (name, stats) ->
                        val peak = TimeFormat.maxPeak(Pcm24.linearToDb(stats.peak.coerceAtMost(1f)))
                        val clip = if (stats.clippedSamples > 0) " • перегруз: ${stats.clippedSamples} сэмпл." else ""
                        setEditingBusy(false, "Сведено: $name • $peak$clip")
                    }
                    .onFailure { setEditingBusy(false, it.message ?: "Ошибка сведения") }
            }
        }.apply { name = "Volt1-Mixdown"; start() }
    }

    private fun projectFile() = java.io.File(filesDir, "project.txt")

    private fun saveProject() {
        val spec = ProjectSpec(
            tracks.map {
                TrackSpec(if (it.isEmpty) "" else it.baseUri.toString(), it.name, it.mix, it.fx, it.offset)
            },
            activeIndex
        )
        runCatching { projectFile().writeText(spec.encode()) }
    }

    /** Restores the last project (unsaved edits are not kept across restarts). */
    private fun restoreProject() {
        val spec = ProjectSpec.decode(runCatching { projectFile().readText() }.getOrNull())
        if (spec.tracks.isEmpty()) return
        Thread {
            val loaded = spec.tracks.mapNotNull { t ->
                if (t.baseUri.isBlank()) return@mapNotNull Triple(t, null, null)
                val uri = Uri.parse(t.baseUri)
                runCatching {
                    val info = WavFile.readInfo(this, uri, t.name)
                    Triple(t, info, WavFile.loadWaveform(this, info, WAVEFORM_POINTS))
                }.getOrNull()
            }
            runOnUiThread {
                if (tracks.isNotEmpty() || RecorderService.active) return@runOnUiThread
                loaded.forEach { (t, info, peaks) ->
                    tracks += if (info == null) {
                        Track(nextTrackId++, Uri.EMPTY, Uri.EMPTY, t.name, t.mix, t.fx)
                    } else {
                        Track(nextTrackId++, info.uri, info.uri, t.name, t.mix, t.fx, info, peaks, t.offsetFrames)
                    }
                }
                activeIndex = spec.active.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))
                if (loaded.size < spec.tracks.size) {
                    showMessage("Не найдено дорожек: ${spec.tracks.size - loaded.size}")
                }
                saveProject()
                loadActiveTrack()
            }
        }.apply { name = "Volt1-Restore-Project"; start() }
    }

    /** Selection on the project timeline, clipped to the active track. */
    private fun selectedFrames(
        info: WavInfo
    ): Pair<Long, Long> {
        val (s, e) = SelectionMath.selectedFrames(
            timelineFrames(),
            selectionStart,
            selectionEnd
        )
        // Timeline -> frames of the active file (it may be moved).
        val clip = TimelineMath.toClip(s, e, activeOffset(), info.totalFrames)
            ?: return 0L to 1L.coerceAtMost(info.totalFrames)
        return clip
    }

    /** Frames of the longest track: the shared timeline. */
    private fun timelineFrames(): Long {
        val activeOffset = tracks.getOrNull(activeIndex)?.offset ?: 0L
        val active = activeOffset + (currentInfo?.totalFrames ?: 0L)
        val others = tracks.maxOfOrNull { it.offset + (it.info?.totalFrames ?: 0L) } ?: 0L
        return maxOf(active, others, 1L)
    }

    private fun activeOffset(): Long = tracks.getOrNull(activeIndex)?.offset ?: 0L

    /** Pushes all tracks to the lanes view. */
    private fun pushLanes(resetViewport: Boolean = false) {
        if (RecorderService.recording) return
        if (tracks.isEmpty()) {
            waveformView.showIdle()
            return
        }
        waveformView.setLanes(
            tracks.map {
                MultitrackView.Lane(
                    id = it.id,
                    name = if (it.isEmpty) "${it.name} — пусто" else it.name,
                    peaks = it.peaks ?: FloatArray(0),
                    frames = it.info?.totalFrames ?: 0L,
                    offset = it.offset,
                    mix = it.mix,
                    effects = it.fx.anyEnabled,
                    dirty = it.dirty
                )
            },
            activeIndex,
            timelineFrames(),
            resetViewport
        )
    }

    private fun updateEditButtons(
        recording: Boolean
    ) {
        val info =
            currentInfo

        val hasFile =
            info != null &&
                !recording

        val span =
            max(
                0f,
                selectionEnd -
                    selectionStart
            )

        val hasRange =
            hasFile &&
                span >
                MIN_EDIT_SELECTION &&
                span <
                MAX_FULL_SELECTION

        playButton.isEnabled =
            !recording &&
                tracks.any { it.info != null }

        fitButton.isEnabled =
            hasFile

        deleteButton.isEnabled =
            hasRange

        cropButton.isEnabled =
            hasRange

        fadeInButton.isEnabled =
            hasRange

        fadeOutButton.isEnabled =
            hasRange

        normalizeButton.isEnabled =
            hasFile

        undoButton.isEnabled =
            !recording &&
                editHistory.isNotEmpty()

        silenceButton.isEnabled =
            hasRange

        saveAsButton.isEnabled =
            hasFile

        applyEnabledAlpha(fitButton)
        applyEnabledAlpha(playButton)
        applyEnabledAlpha(deleteButton)
        applyEnabledAlpha(cropButton)
        applyEnabledAlpha(fadeInButton)
        applyEnabledAlpha(fadeOutButton)
        applyEnabledAlpha(normalizeButton)
        applyEnabledAlpha(undoButton)
        applyEnabledAlpha(silenceButton)
        applyEnabledAlpha(saveAsButton)
    }

    private fun updateMeter(
        recording: Boolean
    ) {
        val meter =
            RecorderService.meter

        val now =
            android.os.SystemClock.uptimeMillis()

        if (recording) {
            meterBallistics.update(
                now,
                Pcm24.linearToDb(
                    meter.drainPeak()
                )
            )
        } else if (playbackActive) {
            meterBallistics.update(
                now,
                Pcm24.linearToDb(
                    player.masterMeter.drainPeak()
                )
            )
        } else {
            meterBallistics.update(
                now,
                Pcm24.SILENCE_DB
            )
        }

        val sessionPeak =
            meter.sessionPeak()

        meterView.setLevels(
            meterBallistics.barDb,
            meterBallistics.holdDb,
            meter.clipEvents()
        )

        peakValueView.setTextIfChanged(
            when {
                recording ->
                    TimeFormat.meter(
                        meterBallistics.holdDb,
                        Pcm24.linearToDb(sessionPeak)
                    )

                sessionPeak > 0f ->
                    TimeFormat.maxPeak(
                        Pcm24.linearToDb(sessionPeak)
                    )

                else ->
                    "— dBFS"
            }
        )
    }

    /** Debounced: exact peaks for the visible window once zoomed in. */
    private fun scheduleDetailLoad() {
        val (start, end) =
            waveformView.visibleWindow()

        // Still inside the loaded window: nothing to do. Matters while the
        // view follows the playhead and changes on every frame.
        if (waveformView.detailCovers(start, end)) return

        if (playbackActive) {
            // Throttle (not debounce) while scrolling with playback, else a
            // reset on every frame would postpone the load forever.
            if (!detailLoadPending) {
                detailLoadPending = true
                handler.postDelayed(detailLoader, DETAIL_DEBOUNCE_MS)
            }
            return
        }

        handler.removeCallbacks(
            detailLoader
        )

        detailLoadPending =
            true

        handler.postDelayed(
            detailLoader,
            DETAIL_DEBOUNCE_MS
        )
    }

    private var detailLoadPending =
        false

    private fun loadDetailPeaks() {
        detailLoadPending =
            false

        val info =
            currentInfo ?: return

        val (start, end) =
            waveformView.visibleWindow()

        val span =
            end - start

        // The 8000-point overview is enough until each point covers > 1 px.
        if (
            span >= DETAIL_MAX_SPAN ||
            waveformView.width <= 0
        ) {
            return
        }

        // Load around the visible window so short pans stay detailed; while
        // playing, load further ahead because the view scrolls forward.
        val marginBefore =
            span

        val marginAfter =
            if (playbackActive) span * 4f else span

        val windowStart =
            (start - marginBefore).coerceAtLeast(0f)

        val windowEnd =
            (end + marginAfter).coerceAtMost(1f)

        val total =
            timelineFrames()

        val offset =
            activeOffset()

        val clip =
            TimelineMath.toClip(
                SelectionMath.cursorFrame(total, windowStart),
                kotlin.math.ceil(total.toDouble() * windowEnd.toDouble()).toLong(),
                offset,
                info.totalFrames
            ) ?: return

        val startFrame =
            clip.first

        val endFrame =
            clip.second

        // ~2 points per pixel across the whole loaded window.
        val points =
            (waveformView.width * 2 * ((windowEnd - windowStart) / span))
                .toInt()
                .coerceIn(64, 20_000)

        val generation =
            ++detailGeneration

        Thread {
            val peaks =
                runCatching {
                    WavFile.loadWaveformRange(
                        this,
                        info,
                        startFrame,
                        endFrame,
                        points
                    )
                }.getOrNull()
                    ?: return@Thread

            runOnUiThread {
                if (
                    generation == detailGeneration &&
                    currentInfo == info
                ) {
                    waveformView.setDetail(
                        (offset + startFrame).toFloat() / total,
                        (offset + endFrame).toFloat() / total,
                        peaks
                    )
                }
            }
        }.apply {
            name =
                "Volt1-Detail-Peaks"

            start()
        }
    }

    private fun applyEnabledAlpha(
        button: Button
    ) {
        // Disabled look comes from the colour/drawable state lists now;
        // extra alpha on top made labels unreadable.
        val alpha =
            1f

        if (button.alpha != alpha) {
            button.alpha = alpha
        }
    }

    private fun TextView.setTextIfChanged(
        value: CharSequence
    ) {
        if (!android.text.TextUtils.equals(text, value)) {
            text = value
        }
    }

    private fun TextView.setTextColorIfChanged(
        color: Int
    ) {
        if (currentTextColor != color) {
            setTextColor(color)
        }
    }

    private fun setEditingBusy(
        busy: Boolean,
        message: String
    ) {
        statusView.text =
            message

        val enabled =
            !busy

        openFileButton.isEnabled =
            enabled

        takesButton.isEnabled =
            enabled

        waveformView.isEnabled =
            enabled

        if (busy) {
            playButton.isEnabled = false
            fitButton.isEnabled = false
            deleteButton.isEnabled = false
            cropButton.isEnabled = false
            fadeInButton.isEnabled = false
            fadeOutButton.isEnabled = false
            normalizeButton.isEnabled = false
            undoButton.isEnabled = false
            silenceButton.isEnabled = false
            saveAsButton.isEnabled = false
        } else {
            updateEditButtons(
                RecorderService.recording
            )
        }
    }

    private fun showMessage(
        message: String
    ) {
        statusView.text =
            message

        Toast.makeText(
            this,
            message,
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions:
            Array<out String>,
        grantResults:
            IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (
            requestCode ==
            REQUEST_PERMISSIONS &&
            hasRecordPermission()
        ) {
            startCapture()
        } else if (
            requestCode ==
            REQUEST_PERMISSIONS
        ) {
            showMessage(
                "Нужно разрешение " +
                    "на запись аудио"
            )
        }
    }

    private data class EditState(
        val trackId: Int,
        val uri: Uri,
        val displayName: String,
        val isWorking: Boolean,
        val dirty: Boolean,
        val selectionStart: Float,
        val selectionEnd: Float,
        val playbackPosition: Float,
        val visibleStart: Float = 0f,
        val visibleEnd: Float = 1f
    )

    companion object {
        private const val REQUEST_PERMISSIONS =
            100

        private const val REQUEST_OPEN_WAV =
            4101

        private const val REQUEST_SAVE_WAV =
            4102

        private const val REQUEST_TAKES =
            4103

        private const val UI_UPDATE_MS =
            100L

        private const val METER_UPDATE_MS =
            33L

        private const val DETAIL_DEBOUNCE_MS =
            120L

        /** Below this visible fraction the overview is too coarse. */
        private const val DETAIL_MAX_SPAN =
            0.12f

        private const val WAVEFORM_POINTS =
            8_000

        private const val MIN_EDIT_SELECTION =
            0.0005f

        private const val MAX_FULL_SELECTION =
            0.9995f

        private val COLOR_READY =
            Color.rgb(
                92,
                220,
                165
            )

        private val COLOR_RECORDING =
            Color.rgb(
                255,
                83,
                83
            )

        private val COLOR_MUTED =
            Color.rgb(
                127,
                135,
                147
            )
    }
}
