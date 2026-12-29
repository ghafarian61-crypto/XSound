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
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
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
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var gaugeView: GaugeView
    private lateinit var tvDbValue: TextView
    private lateinit var tvHeadsetStatus: TextView
    private lateinit var tvMicInfo: TextView
    private lateinit var tvGainLabel: TextView
    private lateinit var seekGain: SeekBar

    private lateinit var tvGateLabel: TextView
    private lateinit var seekGateDb: SeekBar
    private lateinit var tvDenoiseLabel: TextView
    private lateinit var seekDenoise: SeekBar
    private lateinit var btnSelectMics: Button
    private lateinit var btnToggleMaster: Button

    private lateinit var audioManager: AudioManager
    private var audioTrack: AudioTrack? = null
    private var recordingThread: Thread? = null

    private data class MicStream(
        val deviceId: Int,
        val record: AudioRecord,
        val suppressor: NoiseSuppressor?,
        val buffer: ShortArray
    )

    private var activeStreams: List<MicStream> = emptyList()
    private var candidateMics: List<AudioDeviceInfo> = emptyList()
    private val enabledMicIds = LinkedHashSet<Int>()

    @Volatile private var isRunning = false
    @Volatile private var isWiredHeadsetConnected = false
    @Volatile private var gainFactor = 2f
    @Volatile private var noiseGateDb = 15f
    @Volatile private var denoiseStrength = 0.7f
    @Volatile private var masterMuted = false
    @Volatile private var routingDirty = false

    private val permissionCode = 1001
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
        addExtraControls()
        refreshCandidateMics()
        registerHeadsetReceiverIfNeeded()
        checkInitialHeadsetState()

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                gainFactor = (progress + 2).toFloat()
                tvGainLabel.text = "Gain: ${gainFactor.toInt()}x"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        checkPermissionAndStart()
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

    private fun addExtraControls() {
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

        tvGateLabel = TextView(this).apply {
            text = "Soft Gate Threshold: ${noiseGateDb.toInt()} dB"
            setTextColor(Color.WHITE)
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 16 }
        }

        seekGateDb = SeekBar(this).apply {
            max = 100
            progress = noiseGateDb.toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    noiseGateDb = progress.toFloat()
                    tvGateLabel.text = "Soft Gate Threshold: ${progress} dB"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        tvDenoiseLabel = TextView(this).apply {
            text = "Speech Clean / Denoise: ${(denoiseStrength * 100).toInt()}%"
            setTextColor(Color.WHITE)
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14 }
        }

        seekDenoise = SeekBar(this).apply {
            max = 100
            progress = (denoiseStrength * 100).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8; bottomMargin = 24 }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    denoiseStrength = progress / 100f
                    tvDenoiseLabel.text = "Speech Clean / Denoise: ${progress}%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        val gainIndex = root.indexOfChild(seekGain)
        val insertPos = if (gainIndex >= 0) (gainIndex + 1).coerceAtMost(root.childCount) else root.childCount
        root.addView(tvGateLabel, insertPos)
        root.addView(seekGateDb, (insertPos + 1).coerceAtMost(root.childCount))
        root.addView(tvDenoiseLabel, (insertPos + 2).coerceAtMost(root.childCount))
        root.addView(seekDenoise, (insertPos + 3).coerceAtMost(root.childCount))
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

    private fun attachNoiseSuppressor(record: AudioRecord): NoiseSuppressor? {
        return try {
            if (NoiseSuppressor.isAvailable()) {
                val ns = NoiseSuppressor.create(record.audioSessionId)
                ns?.enabled = true
                ns
            } else null
        } catch (_: Exception) {
            null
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
                val ns = attachNoiseSuppressor(fallback)
                created.add(MicStream(-1, fallback, ns, ShortArray(bufferSize / 2)))
            }
            return created
        }

        val sourcesToTry = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER
        )

        for ((idx, device) in selectedDevices.withIndex()) {
            var opened: AudioRecord? = null
            val orderedSources = if (idx == 0) sourcesToTry else sourcesToTry.drop(1) + sourcesToTry.first()
            for (src in orderedSources) {
                opened = createRecordForSource(src, sampleRate, channelIn, encoding, bufferSize, device)
                if (opened != null) break
            }
            if (opened != null) {
                val ns = attachNoiseSuppressor(opened)
                created.add(MicStream(device.id, opened, ns, ShortArray(bufferSize / 2)))
            }
        }

        if (created.isEmpty()) {
            val fallback = createRecordForSource(
                MediaRecorder.AudioSource.MIC, sampleRate, channelIn, encoding, bufferSize, selectedDevices.first()
            )
            if (fallback != null) {
                val ns = attachNoiseSuppressor(fallback)
                created.add(MicStream(selectedDevices.first().id, fallback, ns, ShortArray(bufferSize / 2)))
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
            try { s.suppressor?.release() } catch (_: Exception) {}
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

        // Coefficients for speech band-pass (HPF ~300Hz, LPF ~3800Hz)
        val dt = 1.0 / sampleRate
        val rcHp = 1.0 / (2.0 * PI * 300.0)
        val alphaHp = rcHp / (rcHp + dt)

        val rcLp = 1.0 / (2.0 * PI * 3800.0)
        val alphaLp = dt / (rcLp + dt)

        recordingThread = Thread {
            val mixedSum = IntArray(bufferSize / 2)
            val outputBuffer = ShortArray(bufferSize / 2)

            var hpPrevIn = 0.0
            var hpPrevOut = 0.0
            var lpPrevOut = 0.0
            var smoothGateGain = 0.0
            var noiseFloorRms = 40.0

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
                    val rawFrame = DoubleArray(framesRead)

                    for (i in 0 until framesRead) {
                        val mixed = (mixedSum[i] / divisor).toDouble()
                        rawFrame[i] = mixed
                        energySum += mixed * mixed
                    }

                    val rms = sqrt(energySum / framesRead)
                    val db = if (rms > 1.0) {
                        (20.0 * log10(rms)).toFloat().coerceIn(0f, 100f)
                    } else 0f

                    val gateThreshold = noiseGateDb
                    val cleanAmount = denoiseStrength.coerceIn(0f, 1f)

                    // Adapt background floor slowly during quieter frames
                    if (db < gateThreshold + 6f) {
                        noiseFloorRms = noiseFloorRms * 0.96 + rms * 0.04
                    }

                    // Soft expander target gain (avoids hard chopping)
                    val targetGateGain = when {
                        masterMuted || !isWiredHeadsetConnected -> 0.0
                        db >= gateThreshold -> 1.0
                        db >= gateThreshold - 10f -> 0.12 * (1.0 - cleanAmount * 0.7)
                        else -> 0.03 * (1.0 - cleanAmount)
                    }

                    val smoothCoeff = if (targetGateGain > smoothGateGain) 0.35 else 0.08
                    smoothGateGain += (targetGateGain - smoothGateGain) * smoothCoeff

                    val currentGain = gainFactor.toDouble()
                    val floorSubtraction = noiseFloorRms * 0.35 * cleanAmount

                    for (i in 0 until framesRead) {
                        val x = rawFrame[i]

                        // High-pass filter (removes wind/rumble)
                        val hp = alphaHp * (hpPrevOut + x - hpPrevIn)
                        hpPrevIn = x
                        hpPrevOut = hp

                        // Low-pass filter (reduces harsh air hiss)
                        val lp = lpPrevOut + alphaLp * (hp - lpPrevOut)
                        lpPrevOut = lp

                        // Blend raw and band-limited speech signal
                        val filtered = x * (1.0 - cleanAmount) + lp * cleanAmount

                        // Light floor attenuation during quiet moments
                        val attenuated = if (rms < noiseFloorRms * 1.4 && cleanAmount > 0.05f) {
                            filtered * (1.0 - (floorSubtraction / (rms + 1.0)).coerceIn(0.0, 0.75))
                        } else {
                            filtered
                        }

                        val finalSample = (attenuated * smoothGateGain * currentGain)
                            .toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        outputBuffer[i] = finalSample.toShort()
                    }

                    if (isWiredHeadsetConnected && !masterMuted) {
                        audioTrack?.write(outputBuffer, 0, framesRead)
                    }

                    if (powerManager.isInteractive) {
                        val passGate = db >= gateThreshold
                        runOnUiThread {
                            gaugeView.setDecibels(db)
                            tvDbValue.text = "${db.toInt()} dB"
                            tvDbValue.setTextColor(
                                when {
                                    !passGate -> Color.GRAY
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
    }
}
