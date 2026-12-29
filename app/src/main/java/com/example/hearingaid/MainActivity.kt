package com.example.hearingaid

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.log10
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var gaugeView: GaugeView
    private lateinit var tvDbValue: TextView
    private lateinit var tvHeadsetStatus: TextView
    private lateinit var tvMicInfo: TextView
    private lateinit var tvGainLabel: TextView
    private lateinit var seekGain: SeekBar

    private lateinit var btnSelectMics: Button
    private lateinit var btnToggleMaster: Button
    private lateinit var btnBgPermission: Button

    private lateinit var audioManager: AudioManager
    private var audioTrack: AudioTrack? = null
    private var recordingThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private data class MicStream(
        val deviceId: Int,
        val record: AudioRecord,
        val buffer: ShortArray
    )

    private var activeStreams: List<MicStream> = emptyList()
    private var candidateMics: List<AudioDeviceInfo> = emptyList()
    private val enabledMicIds = LinkedHashSet<Int>()

    @Volatile private var isRunning = false
    @Volatile private var isWiredHeadsetConnected = false
    @Volatile private var gainFactor = 2f
    @Volatile private var masterMuted = false
    @Volatile private var routingDirty = false

    private val permissionCode = 1001
    private val notifPermissionCode = 1002
    private var receiverRegistered = false

    private val headsetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_HEADSET_PLUG) {
                val state = intent.getIntExtra("state", -1)
                isWiredHeadsetConnected = (state == 1)
                updateHeadsetUI()
                refreshCandidateMics()
                routingDirty = true
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        gaugeView = findViewById(R.id.gaugeView)
        tvDbValue = findViewById(R.id.tvDbValue)
        tvHeadsetStatus = findViewById(R.id.tvHeadsetStatus)
        tvMicInfo = findViewById(R.id.tvMicInfo)
        tvGainLabel = findViewById(R.id.tvGainLabel)
        seekGain = findViewById(R.id.seekGain)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        wrapLayoutInScrollView()
        addControls()
        setupGainSeekBar()
        refreshCandidateMics()
        registerHeadsetReceiverIfNeeded()
        checkInitialHeadsetState()
        requestBackgroundPermissions()
        acquireWakeLock()

        checkPermissionAndStart()
    }

    private fun setupGainSeekBar() {
        seekGain.max = 98
        val initialProgress = (gainFactor.toInt() - 2).coerceIn(0, 98)
        seekGain.progress = initialProgress
        tvGainLabel.text = "Gain: ${gainFactor.toInt()}x"

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                gainFactor = (progress + 2).toFloat()
                tvGainLabel.text = "Gain: ${gainFactor.toInt()}x"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun wrapLayoutInScrollView() {
        val contentRoot = findViewById<ViewGroup>(android.R.id.content) ?: return
        if (contentRoot.childCount == 0) return
        val existingRoot = contentRoot.getChildAt(0)
        if (existingRoot is ScrollView) return

        contentRoot.removeView(existingRoot)
        val scrollView = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFillViewport = true
            setBackgroundColor(Color.BLACK)
        }
        scrollView.addView(existingRoot)
        contentRoot.addView(scrollView)
    }

    private fun addControls() {
        val root = tvMicInfo.parent as? LinearLayout ?: return
        root.setPadding(24, 16, 24, 56)

        val micIndex = root.indexOfChild(tvMicInfo)
        val micRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 10 }
        }

        btnSelectMics = Button(this).apply {
            text = "Mics (Multi)"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#263238"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8
            }
            setOnClickListener { showMultiMicDialog() }
        }

        btnToggleMaster = Button(this).apply {
            text = "Mute All"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00E676"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 8
            }
            setOnClickListener {
                masterMuted = !masterMuted
                btnToggleMaster.text = if (masterMuted) "Unmute All" else "Mute All"
                btnToggleMaster.setBackgroundColor(
                    if (masterMuted) Color.parseColor("#FF5252") else Color.parseColor("#00E676")
                )
                updateMicSummary()
            }
        }

        micRow.addView(btnSelectMics)
        micRow.addView(btnToggleMaster)
        root.addView(micRow, (micIndex + 1).coerceAtMost(root.childCount))

        btnBgPermission = Button(this).apply {
            text = "Background Permission"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1E3A5F"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14; bottomMargin = 24 }
            setOnClickListener { requestBatteryOptimizationExemption() }
        }

        val gainIndex = root.indexOfChild(seekGain)
        val insertPos = if (gainIndex >= 0) (gainIndex + 2).coerceAtMost(root.childCount) else root.childCount
        root.addView(btnBgPermission, insertPos)
        updateBgPermissionButtonState()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun updateBgPermissionButtonState() {
        if (!::btnBgPermission.isInitialized) return
        if (isIgnoringBatteryOptimizations()) {
            btnBgPermission.text = "Background Allowed"
            btnBgPermission.setBackgroundColor(Color.parseColor("#1B5E20"))
        } else {
            btnBgPermission.text = "Allow Background Execution"
            btnBgPermission.setBackgroundColor(Color.parseColor("#1E3A5F"))
        }
    }

    private fun requestBackgroundPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    notifPermissionCode
                )
            }
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isIgnoringBatteryOptimizations()) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {}
            }
        }
        updateBgPermissionButtonState()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:AudioEngineWakeLock")
            wl.setReferenceCounted(false)
            wl.acquire()
            wakeLock = wl
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null
    }

    private fun micTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_MIC"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        else -> "MIC_$type"
    }

    private fun refreshCandidateMics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val allInputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            candidateMics = allInputs.filter {
                it.type != AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
            val validIds = candidateMics.map { it.id }.toSet()
            enabledMicIds.retainAll(validIds)
            if (enabledMicIds.isEmpty() && candidateMics.isNotEmpty()) {
                enabledMicIds.add(candidateMics.first().id)
            }
        }
        updateMicSummary()
    }

    private fun updateMicSummary(extra: String? = null) {
        val total = candidateMics.size
        val activeCount = enabledMicIds.size
        val stateText = if (masterMuted) "MUTED" else "ACTIVE"
        val suffix = if (extra != null) " | $extra" else ""
        tvMicInfo.text = "Mics: $total | Selected: $activeCount | $stateText$suffix"
    }

    private fun showMultiMicDialog() {
        refreshCandidateMics()
        if (candidateMics.isEmpty()) return

        val labels = candidateMics.map { mic ->
            val addr = if (mic.address.isEmpty()) "-" else mic.address
            "${micTypeName(mic.type)} #${mic.id} ($addr)"
        }.toTypedArray()

        val checked = BooleanArray(candidateMics.size) { i ->
            enabledMicIds.contains(candidateMics[i].id)
        }

        AlertDialog.Builder(this)
            .setTitle("Toggle Mics (Multi-select)")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) {
                    enabledMicIds.add(candidateMics[which].id)
                } else {
                    enabledMicIds.remove(candidateMics[which].id)
                }
            }
            .setPositiveButton("Apply") { _, _ ->
                masterMuted = enabledMicIds.isEmpty()
                btnToggleMaster.text = if (masterMuted) "Unmute All" else "Mute All"
                btnToggleMaster.setBackgroundColor(
                    if (masterMuted) Color.parseColor("#FF5252") else Color.parseColor("#00E676")
                )
                routingDirty = true
                updateMicSummary()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun registerHeadsetReceiverIfNeeded() {
        if (!receiverRegistered) {
            registerReceiver(headsetReceiver, IntentFilter(AudioManager.ACTION_HEADSET_PLUG))
            receiverRegistered = true
        }
    }

    private fun checkPermissionAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                permissionCode
            )
        } else {
            startAudioEngine()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionCode && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startAudioEngine()
        }
    }

    private fun checkInitialHeadsetState() {
        isWiredHeadsetConnected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isWiredHeadsetOn
        }
        updateHeadsetUI()
    }

    private fun updateHeadsetUI() {
        runOnUiThread {
            if (isWiredHeadsetConnected) {
                tvHeadsetStatus.text = "3.5mm connected - Output: Headset, Input: Selected Mics"
                tvHeadsetStatus.setTextColor(Color.parseColor("#00E676"))
            } else {
                tvHeadsetStatus.text = "3.5mm disconnected - Output muted"
                tvHeadsetStatus.setTextColor(Color.parseColor("#FF5252"))
            }
        }
    }

    private fun createRecordForSource(
        source: Int,
        sampleRate: Int,
        channelIn: Int,
        encoding: Int,
        bufferSize: Int,
        device: AudioDeviceInfo?
    ): AudioRecord? {
        return try {
            val rec = AudioRecord(source, sampleRate, channelIn, encoding, bufferSize)
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            if (device != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                rec.setPreferredDevice(device)
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
                rec.release()
                return null
            }
            rec
        } catch (_: Exception) {
            null
        }
    }

    private fun buildInputStreams(
        sampleRate: Int,
        channelIn: Int,
        encoding: Int,
        bufferSize: Int
    ): List<MicStream> {
        val created = ArrayList<MicStream>()
        val selectedDevices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            candidateMics.filter { enabledMicIds.contains(it.id) }
        } else {
            emptyList()
        }

        if (selectedDevices.isEmpty()) {
            val fallback = createRecordForSource(
                MediaRecorder.AudioSource.MIC, sampleRate, channelIn, encoding, bufferSize, null
            )
            if (fallback != null) {
                created.add(MicStream(-1, fallback, ShortArray(bufferSize / 2)))
            }
            return created
        }

        val sourcesToTry = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.UNPROCESSED
        )

        for ((idx, device) in selectedDevices.withIndex()) {
            var opened: AudioRecord? = null
            val orderedSources = if (idx == 0) sourcesToTry else sourcesToTry.drop(1) + sourcesToTry.first()
            for (src in orderedSources) {
                opened = createRecordForSource(src, sampleRate, channelIn, encoding, bufferSize, device)
                if (opened != null) break
            }
            if (opened != null) {
                created.add(MicStream(device.id, opened, ShortArray(bufferSize / 2)))
            }
        }

        if (created.isEmpty()) {
            val fallback = createRecordForSource(
                MediaRecorder.AudioSource.MIC, sampleRate, channelIn, encoding, bufferSize, selectedDevices.first()
            )
            if (fallback != null) {
                created.add(MicStream(selectedDevices.first().id, fallback, ShortArray(bufferSize / 2)))
            }
        }

        val requested = selectedDevices.size
        val openedCount = created.size
        runOnUiThread {
            if (requested > 1 && openedCount < requested) {
                updateMicSummary("HAL limit: $openedCount/$requested")
            } else {
                updateMicSummary()
            }
        }
        return created
    }

    private fun releaseInputStreams(streams: List<MicStream>) {
        for (s in streams) {
            try { s.record.stop() } catch (_: Exception) {}
            try { s.record.release() } catch (_: Exception) {}
        }
    }

    private fun startAudioEngine() {
        if (isRunning) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val sampleRate = 44100
        val channelIn = AudioFormat.CHANNEL_IN_MONO
        val channelOut = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minRecBuf = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
        val minTrackBuf = AudioTrack.getMinBufferSize(sampleRate, channelOut, encoding)
        val bufferSize = maxOf(minRecBuf, minTrackBuf, 1024)

        refreshCandidateMics()
        activeStreams = buildInputStreams(sampleRate, channelIn, encoding, bufferSize)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()
        isRunning = true

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager

        recordingThread = Thread {
            val mixedSum = IntArray(bufferSize / 2)
            val outputBuffer = ShortArray(bufferSize / 2)

            while (isRunning) {
                if (routingDirty) {
                    routingDirty = false
                    val oldStreams = activeStreams
                    activeStreams = buildInputStreams(sampleRate, channelIn, encoding, bufferSize)
                    releaseInputStreams(oldStreams)
                }

                val streams = activeStreams
                if (streams.isEmpty()) {
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}
                    continue
                }

                var framesRead = 0
                var contributingStreams = 0
                for (i in mixedSum.indices) mixedSum[i] = 0

                for (s in streams) {
                    val read = s.record.read(s.buffer, 0, s.buffer.size)
                    if (read > 0) {
                        var nonZero = false
                        for (i in 0 until read) {
                            val v = s.buffer[i].toInt()
                            mixedSum[i] += v
                            if (v != 0) nonZero = true
                        }
                        if (nonZero || contributingStreams == 0) {
                            contributingStreams++
                        }
                        if (read > framesRead) framesRead = read
                    }
                }

                if (framesRead > 0) {
                    val divisor = contributingStreams.coerceAtLeast(1)
                    var energySum = 0.0
                    val currentGain = gainFactor.toDouble()
                    val playOut = isWiredHeadsetConnected && !masterMuted

                    for (i in 0 until framesRead) {
                        val mixed = (mixedSum[i] / divisor).toDouble()
                        energySum += mixed * mixed
                        if (playOut) {
                            val amplified = (mixed * currentGain)
                                .toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            outputBuffer[i] = amplified.toShort()
                        }
                    }

                    if (playOut) {
                        audioTrack?.write(outputBuffer, 0, framesRead)
                    }

                    val rms = sqrt(energySum / framesRead)
                    val db = if (rms > 1.0) {
                        (20.0 * log10(rms)).toFloat().coerceIn(0f, 100f)
                    } else 0f

                    if (powerManager.isInteractive) {
                        runOnUiThread {
                            gaugeView.setDecibels(db)
                            tvDbValue.text = "${db.toInt()} dB"
                            tvDbValue.setTextColor(
                                when {
                                    db < 35 -> Color.parseColor("#00E676")
                                    db < 65 -> Color.parseColor("#FFEA00")
                                    db < 80 -> Color.parseColor("#FF9100")
                                    else -> Color.parseColor("#FF1744")
                                }
                            )
                        }
                    }
                }
            }
        }
        recordingThread?.start()
    }

    private fun stopAudioEngine() {
        isRunning = false
        try {
            recordingThread?.join(500)
        } catch (_: InterruptedException) {}

        releaseInputStreams(activeStreams)
        activeStreams = emptyList()

        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
    }

    override fun onResume() {
        super.onResume()
        registerHeadsetReceiverIfNeeded()
        checkInitialHeadsetState()
        updateBgPermissionButtonState()
        acquireWakeLock()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED && !isRunning
        ) {
            startAudioEngine()
        }
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (receiverRegistered) {
            try { unregisterReceiver(headsetReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        stopAudioEngine()
        releaseWakeLock()
    }
}
