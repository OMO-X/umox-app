package com.umox.app.aa

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.umox.app.config.AppConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Pengelola Mikrofon Android Auto (Channel 5 / 16kHz 16-bit Mono PCM)
 * dengan perutean khusus Samsung One UI / Android 12+ ke Intercom Bluetooth Helm.
 *
 * Perbaikan utama untuk Samsung S22 + Intercom BT (mis. C2Pro):
 * 1. `startCaptureAsync()` berjalan di thread terpisah agar tidak memblokir loop TCP `0x8005 -> 0x8006`.
 * 2. Selama negosiasi BT SCO (~700–1500 ms), mengirim frame hening 64 ms ke Android Auto agar sesi suara
 *    tidak langsung timeout/dihentikan oleh Google Assistant.
 * 3. Mengambil perangkat **INPUT** Bluetooth aktual lewat `getDevices(GET_DEVICES_INPUTS)` (bukan output
 *    `availableCommunicationDevices` yang sebelumnya diabaikan oleh `AudioRecord.setPreferredDevice()`).
 * 4. Tidak memasang software `NoiseSuppressor` / `AcousticEchoCanceler` saat menggunakan BT SCO karena
 *    headset HFP/WBS sudah menanganinya secara hardware.
 */
class AaMicrophoneManager(
    private val context: Context,
    private val onPcmFrame: (timestampUs: Long, pcmData: ByteArray, length: Int) -> Unit,
    private val onStatusLog: (String) -> Unit
) {
    companion object {
        private const val TAG = "AaMicrophoneManager"
        const val SAMPLE_RATE = 16000
        const val CHUNK_BYTES = 2048 // 64 ms @ 16kHz 16-bit mono
        private const val SCO_WAIT_TIMEOUT_MS = 1400L
        private const val SCO_LEGACY_NUDGE_MS = 700L
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val isCapturing = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var scoStartedLegacy = false
    private var activeBtCommDeviceSet = false

    @Volatile
    var activeMicLabel: String = "Siaga"
        private set

    fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startCaptureAsync(useAnc: Boolean, useEc: Boolean): Boolean {
        if (!hasRecordPermission()) {
            activeMicLabel = "Izin Mic Ditolak"
            onStatusLog("⚠ Izin RECORD_AUDIO belum diberikan. Aktifkan izin Mikrofon agar Voice Command berfungsi!")
            return false
        }
        if (isCapturing.getAndSet(true)) {
            return true
        }

        captureThread = Thread({
            runCaptureLifecycle(useAnc, useEc)
        }, "UMOX-AaMicCapture").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLifecycle(useAnc: Boolean, useEc: Boolean) {
        val silenceChunk = ByteArray(CHUNK_BYTES)
        var btInputDevice: AudioDeviceInfo? = null
        var btRoutingReady = false

        if (AppConfig.micPreferBluetooth && hasConnectedBluetoothHeadset()) {
            activeMicLabel = "Menghubungkan BT Intercom..."
            onStatusLog("🎧 Mengaktifkan jalur BT Intercom SCO (tahan sebentar)...")
            btRoutingReady = activateBluetoothScoWithKeepalive(silenceChunk)
            if (btRoutingReady && isCapturing.get()) {
                btInputDevice = findBluetoothInputDevice()
            }
            if (!btRoutingReady && isCapturing.get()) {
                cleanupAudioRouting()
                onStatusLog("⚠ BT SCO belum siap, fallback ke Mic Internal HP")
            }
        }

        if (!isCapturing.get()) {
            cleanupAudioRouting()
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 4)

        val useBtSource = btRoutingReady && btInputDevice != null
        var activeRecorder: AudioRecord? = null

        if (useBtSource && btInputDevice != null) {
            // 1. Coba VOICE_RECOGNITION + preferredDevice BT terlebih dahulu (tetap MODE_NORMAL)
            val vrRec = createInitializedRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, minBuf, btInputDevice)
            if (vrRec != null) {
                try {
                    vrRec.startRecording()
                    if (vrRec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        val routed = vrRec.routedDevice
                        Log.i(TAG, "AudioRecord(VOICE_RECOGNITION) started: preferred=${btInputDevice.productName}, routed=${routed?.productName} (type=${routed?.type})")
                        if (routed == null || isBluetoothDevice(routed)) {
                            activeRecorder = vrRec
                        } else {
                            // Samsung HAL mengabaikan preferredDevice untuk VOICE_RECOGNITION -> coba VOICE_COMMUNICATION
                            try { vrRec.stop() } catch (_: Exception) {}
                            try { vrRec.release() } catch (_: Exception) {}
                        }
                    } else {
                        try { vrRec.release() } catch (_: Exception) {}
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Gagal start AudioRecord(VOICE_RECOGNITION): ${e.message}")
                    try { vrRec.release() } catch (_: Exception) {}
                }
            }

            // 2. Jika VOICE_RECOGNITION belum merutekan ke BT, coba VOICE_COMMUNICATION + preferredDevice BT (masih MODE_NORMAL)
            if (activeRecorder == null && isCapturing.get()) {
                val commRec = createInitializedRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION, minBuf, btInputDevice)
                if (commRec != null) {
                    try {
                        commRec.startRecording()
                        if (commRec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            val routedComm = commRec.routedDevice
                            Log.i(TAG, "AudioRecord(VOICE_COMMUNICATION) started: preferred=${btInputDevice.productName}, routed=${routedComm?.productName} (type=${routedComm?.type})")
                            activeRecorder = commRec
                        } else {
                            try { commRec.release() } catch (_: Exception) {}
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Gagal start AudioRecord(VOICE_COMMUNICATION): ${e.message}")
                        try { commRec.release() } catch (_: Exception) {}
                    }
                }
            }

            // 3. Fallback bersih ke Mic Internal HP jika kedua jalur BT gagal start
            if (activeRecorder == null && isCapturing.get()) {
                cleanupAudioRouting()
                btInputDevice = null
                onStatusLog("⚠ Recorder BT ditolak sistem, beralih ke Mic Internal HP...")
                activeRecorder = createInitializedRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, minBuf, null)
            }
        } else {
            activeRecorder = createInitializedRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, minBuf, null)
        }

        var recorder = activeRecorder ?: run {
            isCapturing.set(false)
            cleanupAudioRouting()
            activeMicLabel = "Gagal Mic"
            onStatusLog("✖ Gagal menginisialisasi AudioRecord")
            return
        }

        // Software NS/AEC hanya untuk mic internal HP (BT HFP/WBS sudah memproses NREC secara hardware)
        if (btInputDevice == null) {
            if (useAnc && NoiseSuppressor.isAvailable()) {
                try {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                } catch (_: Exception) {}
            }
            if (useEc && AcousticEchoCanceler.isAvailable()) {
                try {
                    echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                } catch (_: Exception) {}
            }
        }

        audioRecord = recorder

        val pcmBuf = ByteArray(CHUNK_BYTES)
        try {
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                recorder.startRecording()
            }
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord gagal masuk RECORDSTATE_RECORDING")
            }

            val actualRouted = recorder.routedDevice
            activeMicLabel = if (isBluetoothDevice(actualRouted)) {
                "BT Intercom: ${actualRouted?.productName ?: btInputDevice?.productName}"
            } else if (btInputDevice != null && actualRouted == null) {
                "BT Intercom: ${btInputDevice.productName}"
            } else {
                "Mic Internal HP"
            }
            Log.i(TAG, "🎙 Mikrofon AA aktif [$activeMicLabel] (routed=${actualRouted?.productName}, type=${actualRouted?.type})")
            onStatusLog("🎙 Mikrofon AA aktif [$activeMicLabel] (16kHz PCM)")

            var consecutiveReadErrors = 0
            var chunkCount = 0
            var firstSecPeak = 0
            var streamVerifiedLogged = false

            while (isCapturing.get()) {
                val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                if (read > 0) {
                    consecutiveReadErrors = 0
                    if (!streamVerifiedLogged) {
                        var i = 0
                        while (i + 1 < read) {
                            val sample = (pcmBuf[i].toInt() and 0xFF) or (pcmBuf[i + 1].toInt() shl 8)
                            val absSample = abs(sample)
                            if (absSample > firstSecPeak) firstSecPeak = absSample
                            i += 2
                        }
                        chunkCount++
                        if (chunkCount >= 15) {
                            streamVerifiedLogged = true
                            val routedNow = recorder.routedDevice
                            Log.i(TAG, "Mic stream verified: routed=${routedNow?.productName} (type=${routedNow?.type}), first1sPeak=$firstSecPeak")
                        }
                    }
                    val tsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                    onPcmFrame(tsUs, pcmBuf, read)
                } else {
                    if (!isCapturing.get()) break
                    consecutiveReadErrors++
                    if (consecutiveReadErrors >= 3 && btInputDevice != null) {
                        // Jika BT SCO tiba-tiba terputus saat merekam, pindah halus ke Mic Internal HP
                        onStatusLog("⚠ Stream mic BT terputus, beralih ke Mic Internal HP...")
                        try { recorder.stop() } catch (_: Exception) {}
                        try { recorder.release() } catch (_: Exception) {}
                        cleanupAudioRouting()
                        btInputDevice = null
                        val fallbackRec = createInitializedRecorder(
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            minBuf,
                            null
                        ) ?: break
                        audioRecord = fallbackRec
                        recorder = fallbackRec
                        activeMicLabel = "Mic Internal HP"
                        recorder.startRecording()
                        consecutiveReadErrors = 0
                    } else if (consecutiveReadErrors >= 5) {
                        break
                    } else {
                        try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                    }
                }
            }
        } catch (e: Exception) {
            if (isCapturing.get()) {
                Log.w(TAG, "Loop tangkap mic berhenti: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createInitializedRecorder(
        audioSource: Int,
        minBuf: Int,
        preferredInput: AudioDeviceInfo?
    ): AudioRecord? {
        return try {
            val rec = AudioRecord(
                audioSource,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            if (preferredInput != null) {
                rec.preferredDevice = preferredInput
            }
            rec
        } catch (e: Exception) {
            Log.e(TAG, "Gagal membuat AudioRecord (src=$audioSource): ${e.message}")
            null
        }
    }

    private fun isBluetoothDevice(dev: AudioDeviceInfo?): Boolean {
        return dev != null && (
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            )
    }

    private fun hasConnectedBluetoothHeadset(): Boolean {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        if (inputs.any { isBluetoothDevice(it) }) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = audioManager.availableCommunicationDevices
            if (comm.any { isBluetoothDevice(it) }) {
                return true
            }
        }
        return false
    }

    private fun findBluetoothInputDevice(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { isBluetoothDevice(it) }
    }

    private fun activateBluetoothScoWithKeepalive(silenceChunk: ByteArray): Boolean {
        val connectedLatch = CountDownLatch(1)
        val scoConnected = AtomicBoolean(false)
        val startMs = SystemClock.elapsedRealtime()
        var isScoDevice = true
        var commListener: AudioManager.OnCommunicationDeviceChangedListener? = null

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: -1
                Log.i(TAG, "ACTION_SCO_AUDIO_STATE_UPDATED state=$state")
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    scoConnected.set(true)
                    connectedLatch.countDown()
                } else if (state == AudioManager.SCO_AUDIO_STATE_ERROR) {
                    connectedLatch.countDown()
                }
            }
        }

        val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        // Android 14 wajib RECEIVER_EXPORTED untuk broadcast sistem ACTION_SCO_AUDIO_STATE_UPDATED
        val stickyIntent = ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)

        try {
            // JANGAN ubah audioManager.mode ke MODE_IN_COMMUNICATION karena di Standalone AA
            // perubahan ke mode komunikasi memicu Gearhead/Assistant mengira ada panggilan telepon & menutup sesi suara.
            if (stickyIntent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                scoConnected.set(true)
                connectedLatch.countDown()
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoOn) {
                    scoConnected.set(true)
                    connectedLatch.countDown()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                    Log.i(TAG, "onCommunicationDeviceChanged: ${device?.productName} type=${device?.type}")
                    if (device?.type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                        scoConnected.set(true)
                        connectedLatch.countDown()
                    }
                }
                commListener = listener
                audioManager.addOnCommunicationDeviceChangedListener(Executor { it.run() }, listener)

                val commDevices = audioManager.availableCommunicationDevices
                val btOut = commDevices.firstOrNull { isBluetoothDevice(it) }
                if (btOut != null) {
                    isScoDevice = btOut.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    activeBtCommDeviceSet = audioManager.setCommunicationDevice(btOut)
                    Log.i(TAG, "setCommunicationDevice(${btOut.productName}, type=${btOut.type}) -> $activeBtCommDeviceSet")
                }
            }

            if (!activeBtCommDeviceSet) {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoAvailableOffCall) {
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    scoStartedLegacy = true
                }
            }

            // Kirim frame PCM hening setiap 64ms selama negosiasi BT SCO agar Android Auto tidak timeout
            val deadlineMs = startMs + SCO_WAIT_TIMEOUT_MS
            while (isCapturing.get() && !scoConnected.get() && SystemClock.elapsedRealtime() < deadlineMs) {
                @Suppress("DEPRECATION")
                val scoOnNow = audioManager.isBluetoothScoOn
                val bleActiveNow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                if (scoOnNow || bleActiveNow) {
                    scoConnected.set(true)
                    break
                }

                val elapsedSoFar = SystemClock.elapsedRealtime() - startMs
                if (activeBtCommDeviceSet && !scoStartedLegacy && isScoDevice && elapsedSoFar >= SCO_LEGACY_NUDGE_MS) {
                    @Suppress("DEPRECATION")
                    if (audioManager.isBluetoothScoAvailableOffCall) {
                        @Suppress("DEPRECATION")
                        audioManager.startBluetoothSco()
                        @Suppress("DEPRECATION")
                        audioManager.isBluetoothScoOn = true
                        scoStartedLegacy = true
                        Log.i(TAG, "Triggered legacy BT SCO nudge at ${elapsedSoFar}ms (MODE_NORMAL)")
                    }
                }

                val tsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                onPcmFrame(tsUs, silenceChunk, silenceChunk.size)
                if (connectedLatch.await(64L, TimeUnit.MILLISECONDS)) {
                    break
                }
            }
            // Beri jeda singkat agar HAL input SCO siap setelah state CONNECTED
            if (scoConnected.get() && isCapturing.get()) {
                val tsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                onPcmFrame(tsUs, silenceChunk, silenceChunk.size)
                try { Thread.sleep(60L) } catch (_: InterruptedException) {}
            }
            val elapsed = SystemClock.elapsedRealtime() - startMs
            Log.i(TAG, "BT SCO handshake result=${scoConnected.get()} in ${elapsed}ms (commSet=$activeBtCommDeviceSet, legacy=$scoStartedLegacy)")
            return scoConnected.get()
        } catch (e: Exception) {
            Log.w(TAG, "Gagal aktivasi BT SCO: ${e.message}")
            return false
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                commListener?.let {
                    try {
                        audioManager.removeOnCommunicationDeviceChangedListener(it)
                    } catch (_: Exception) {}
                }
            }
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
        }
    }

    fun stopCapture() {
        val wasActive = isCapturing.getAndSet(false)
        if (!wasActive && audioRecord == null && !scoStartedLegacy && !activeBtCommDeviceSet) {
            return
        }

        val t = captureThread
        captureThread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(300L)
            } catch (_: Exception) {}
        }

        try { noiseSuppressor?.release() } catch (_: Exception) {}
        noiseSuppressor = null

        try { echoCanceler?.release() } catch (_: Exception) {}
        echoCanceler = null

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        cleanupAudioRouting()
        activeMicLabel = "Siaga"
    }

    private fun cleanupAudioRouting() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && activeBtCommDeviceSet) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (_: Exception) {}
            activeBtCommDeviceSet = false
        }
        if (scoStartedLegacy) {
            try {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            } catch (_: Exception) {}
            scoStartedLegacy = false
        }
    }
}
