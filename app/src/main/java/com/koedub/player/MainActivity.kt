package com.koedub.player

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import com.koedub.player.databinding.ActivityMainBinding
import com.koedub.player.databinding.DialogSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: AppSettings
    private lateinit var player: ExoPlayer
    private lateinit var dubEngine: HindiDubEngine
    private lateinit var translator: HindiTranslator
    private lateinit var ocrScanner: HardSubOcrScanner
    private lateinit var adapter: CueAdapter

    private val cues = CopyOnWriteArrayList<SubtitleCue>()
    private val spokenIds = mutableSetOf<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentUri: Uri? = null
    private var hardSubMode = false
    private var showRoiOverlay = false
    private var isFullscreen = false
    private var isUserSeeking = false
    private var currentGain = 1.0f
    private var activeCueId: String? = null
    private var lastLagMs = 0L
    private var scanCursorMs = 0L
    private var ocrJob: Job? = null
    private var prefetchJob: Job? = null

    private val openMp4Launcher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
            loadVideo(uri)
        }
    }

    private val openSrtLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadExternalSub(uri)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            syncTick()
            mainHandler.postDelayed(this, 50L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settings = AppSettings.load(this)
        translator = HindiTranslator()
        ocrScanner = HardSubOcrScanner(this)

        dubEngine = HindiDubEngine(this) { hasHindi, label ->
            runOnUiThread {
                binding.engineStatusText.text = if (hasHindi) {
                    "Hindi Voice Ready: $label"
                } else {
                    "Hindi voice pack missing — tap Settings → Test/Install"
                }
            }
        }

        // Warm up ML Kit offline EN->HI model silently on start if selected
        if (settings.provider == TranslationProvider.MLKIT) {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = translator.ensureMlKitModel()
                if (ok) {
                    runOnUiThread {
                        if (currentUri == null) {
                            binding.engineStatusText.append("  ·  Offline EN→HI ready")
                        }
                    }
                }
            }
        }

        player = ExoPlayer.Builder(this).build().also { exo ->
            binding.playerView.player = exo
            exo.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    binding.playPauseBtn.text = if (isPlaying) "Pause" else "Play"
                    if (!isPlaying) dubEngine.stopPlayback()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        dubEngine.stopPlayback()
                    }
                }
            })
        }

        adapter = CueAdapter { cue -> seekTo(cue.startMs) }
        binding.cueRecycler.layoutManager = LinearLayoutManager(this)
        binding.cueRecycler.adapter = adapter

        setupUiControls()
        updateRoiBoxPosition()

        // Support "Open with KoeDub" from phone File Manager
        intent?.data?.let { uri ->
            loadVideo(uri)
        }

        mainHandler.post(tickRunnable)
    }

    private fun setupUiControls() {
        val pickMp4 = {
            openMp4Launcher.launch(arrayOf("video/*"))
        }
        binding.openMp4Btn.setOnClickListener { pickMp4() }
        binding.emptyOpenMp4Btn.setOnClickListener { pickMp4() }
        binding.loadSrtBtn.setOnClickListener {
            openSrtLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
        }
        binding.settingsBtn.setOnClickListener { showSettingsDialog() }

        binding.playPauseBtn.setOnClickListener {
            if (currentUri == null) {
                pickMp4()
            } else if (player.isPlaying) {
                player.pause()
            } else {
                player.play()
            }
        }
        binding.back5Btn.setOnClickListener { seekTo(player.currentPosition - 5000L) }
        binding.fwd5Btn.setOnClickListener { seekTo(player.currentPosition + 5000L) }

        binding.dubToggleBtn.setOnClickListener {
            settings.dubEnabled = !settings.dubEnabled
            settings.save(this)
            binding.dubToggleBtn.text = if (settings.dubEnabled) "HI Dub: ON" else "HI Dub: OFF"
            if (!settings.dubEnabled) {
                dubEngine.stopPlayback()
                binding.hindiSubOverlay.visibility = View.GONE
            }
        }
        binding.dubToggleBtn.text = if (settings.dubEnabled) "HI Dub: ON" else "HI Dub: OFF"

        binding.roiToggleBtn.setOnClickListener {
            showRoiOverlay = !showRoiOverlay
            updateRoiBoxPosition()
            binding.roiToggleBtn.text = if (showRoiOverlay) "Box ON" else "Scan Box"
        }

        binding.fullscreenBtn.setOnClickListener { toggleFullscreen() }
        binding.playerView.setOnClickListener {
            val showing = binding.controlsBar.visibility == View.VISIBLE
            if (isFullscreen) {
                binding.controlsBar.visibility = if (showing) View.GONE else View.VISIBLE
                binding.hudBar.visibility = if (showing) View.GONE else View.VISIBLE
            }
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && player.duration > 0) {
                    val target = (player.duration * progress) / 1000L
                    binding.timeCurrent.text = formatTimeMs(target)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isUserSeeking = false
                if (player.duration > 0 && sb != null) {
                    seekTo((player.duration * sb.progress) / 1000L)
                }
            }
        })

        // Ducking slider (0 - 60%)
        binding.duckSeekBar.progress = settings.duckLevelPct
        binding.duckLabel.text = "Anime Ducking: ${settings.duckLevelPct}%"
        binding.duckSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings.duckLevelPct = p
                binding.duckLabel.text = "Anime Ducking: $p%"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { settings.save(this@MainActivity) }
        })

        // Hindi Boost slider (50 - 150%)
        binding.boostSeekBar.progress = (settings.hindiBoostPct - 50).coerceIn(0, 100)
        binding.boostLabel.text = "Hindi Boost: ${settings.hindiBoostPct}%"
        binding.boostSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                settings.hindiBoostPct = 50 + p
                binding.boostLabel.text = "Hindi Boost: ${settings.hindiBoostPct}%"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { settings.save(this@MainActivity) }
        })
    }

    private fun loadVideo(uri: Uri) {
        currentUri = uri
        val name = queryDisplayName(uri) ?: "episode.mp4"
        binding.emptyState.visibility = View.GONE
        binding.subtitleModeText.text = name

        stopBackgroundWorkers()
        cues.clear()
        spokenIds.clear()
        activeCueId = null
        dubEngine.stopPlayback()
        dubEngine.clearWavCache()

        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.playWhenReady = true

        // 1) Try instant embedded MP4 subtitle extraction first
        lifecycleScope.launch {
            binding.hudTelemetry.text = "Inspecting MP4 subtitles…"
            val result = withContext(Dispatchers.IO) {
                Mp4SubtitleExtractor.extractFromUri(this@MainActivity, uri)
            }

            if (result.cues.isNotEmpty()) {
                hardSubMode = false
                showRoiOverlay = false
                updateRoiBoxPosition()
                cues.addAll(result.cues)
                refreshQueue()
                val chHint = if (result.audioChannels >= 6) " · 5.1" else ""
                binding.subtitleModeText.text = "$name  (${result.format ?: "sub"} · ${result.cues.size} lines$chHint)"
                Toast.makeText(this@MainActivity, "Found ${result.cues.size} embedded subtitle lines!", Toast.LENGTH_SHORT).show()
                startPrefetchLoop()
            } else {
                // 2) No embedded subs -> switch automatically to Lookahead Burned-in OCR!
                hardSubMode = true
                showRoiOverlay = true
                updateRoiBoxPosition()
                binding.roiToggleBtn.text = "Box ON"
                binding.subtitleModeText.text = "$name  (Hard-Sub Lookahead OCR)"
                withContext(Dispatchers.IO) { ocrScanner.prepare(uri) }
                scanCursorMs = 0L
                Toast.makeText(
                    this@MainActivity,
                    "Burned-in subs detected — scanning ahead with ML Kit OCR",
                    Toast.LENGTH_LONG
                ).show()
                startOcrLookaheadLoop()
                startPrefetchLoop()
            }
        }
    }

    private fun loadExternalSub(uri: Uri) {
        val name = queryDisplayName(uri) ?: "subs.srt"
        lifecycleScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                Mp4SubtitleExtractor.parseExternalSubtitle(this@MainActivity, uri, name)
            }
            if (parsed.isEmpty()) {
                Toast.makeText(this@MainActivity, "No valid subtitle lines found", Toast.LENGTH_SHORT).show()
                return@launch
            }
            ocrJob?.cancel()
            hardSubMode = false
            showRoiOverlay = false
            updateRoiBoxPosition()
            cues.clear()
            cues.addAll(parsed)
            spokenIds.clear()
            refreshQueue()
            binding.subtitleModeText.text = "$name (${parsed.size} lines)"
            Toast.makeText(this@MainActivity, "Loaded ${parsed.size} subtitle lines", Toast.LENGTH_SHORT).show()
            startPrefetchLoop()
        }
    }

    /**
     * Continuously scans video frames ahead of the playhead on hard-sub MP4 files.
     */
    private fun startOcrLookaheadLoop() {
        ocrJob?.cancel()
        ocrJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && hardSubMode) {
                val playPos = withContext(Dispatchers.Main) { player.currentPosition.coerceAtLeast(0L) }
                val dur = withContext(Dispatchers.Main) { player.duration.coerceAtLeast(0L) }
                val horizon = playPos + settings.lookaheadSec * 1000L

                if (scanCursorMs < playPos) {
                    scanCursorMs = playPos
                    ocrScanner.resetTracking()
                }

                if (dur > 0 && scanCursorMs > dur) {
                    delay(500L)
                    continue
                }

                if (scanCursorMs <= horizon) {
                    val found = ocrScanner.scanAt(scanCursorMs, settings)
                    if (found != null) {
                        cues.add(found)
                        cues.sortBy { it.startMs }
                        withContext(Dispatchers.Main) { refreshQueue() }
                    }
                    scanCursorMs += settings.scanIntervalMs
                } else {
                    delay(220L)
                }
            }
        }
    }

    /**
     * Translates upcoming cues EN -> HI and pre-synthesizes Hindi WAV audio files
     * so playback fires with effectively 0 ms latency.
     */
    private fun startPrefetchLoop() {
        prefetchJob?.cancel()
        prefetchJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val playPos = withContext(Dispatchers.Main) { player.currentPosition.coerceAtLeast(0L) }
                val horizon = playPos + (settings.lookaheadSec + 4) * 1000L

                val nextCue = cues.firstOrNull {
                    it.status == CueStatus.PENDING &&
                        it.endMs >= playPos - 1000L &&
                        it.startMs <= horizon
                }

                if (nextCue != null) {
                    nextCue.status = CueStatus.TRANSLATING
                    withContext(Dispatchers.Main) { refreshQueue() }
                    val hi = translator.translate(nextCue.enText, settings)
                    nextCue.hiText = hi
                    nextCue.status = CueStatus.SYNTHESIZING
                    withContext(Dispatchers.Main) { refreshQueue() }

                    val wav = dubEngine.preSynthesize(nextCue, settings.baseSpeechRate)
                    nextCue.wavPath = wav
                    nextCue.status = CueStatus.READY
                    withContext(Dispatchers.Main) { refreshQueue() }
                } else {
                    delay(180L)
                }
            }
        }
    }

    private fun syncTick() {
        if (currentUri == null) return
        val posMs = player.currentPosition.coerceAtLeast(0L)
        val durMs = player.duration.coerceAtLeast(0L)
        val effMs = posMs + settings.syncOffsetMs

        if (!isUserSeeking && durMs > 0) {
            binding.seekBar.progress = ((posMs * 1000L) / durMs).toInt().coerceIn(0, 1000)
            binding.timeCurrent.text = formatTimeMs(posMs)
            binding.timeTotal.text = formatTimeMs(durMs)
        }

        val activeCue = cues.firstOrNull { effMs in it.startMs..it.endMs }
        val upcomingCue = cues.firstOrNull {
            it.startMs > effMs && it.startMs - effMs <= 180L && it.status == CueStatus.READY
        }

        // Smooth audio ducking (150ms ramp down before line, 220ms ramp back up after)
        val shouldDuck = settings.dubEnabled && player.isPlaying && (
            (activeCue != null && activeCue.hiText.isNotBlank()) || upcomingCue != null || dubEngine.isSpeaking
            )
        val targetGain = if (shouldDuck) settings.duckLevelPct / 100f else 1.0f
        val step = if (shouldDuck) 0.28f else 0.16f
        currentGain += (targetGain - currentGain) * step
        player.volume = currentGain.coerceIn(0f, 1f)

        // Fire zero-lag pre-cached WAV on cue entry
        val prevId = activeCueId
        activeCueId = activeCue?.id
        if (activeCue != null && activeCue.id != prevId) {
            if (settings.dubEnabled && player.isPlaying && !spokenIds.contains(activeCue.id) && activeCue.hiText.isNotBlank()) {
                spokenIds.add(activeCue.id)
                lastLagMs = if (activeCue.wavPath != null) 0L else 180L
                val speed = player.playbackParameters.speed
                dubEngine.playCue(activeCue, settings.hindiBoostPct, speed)
            }
            refreshQueue()
        } else if (activeCue == null && prevId != null) {
            refreshQueue()
        }

        // Floating Hindi subtitle pill
        if (activeCue != null && settings.showHindiText && activeCue.hiText.isNotBlank()) {
            binding.hindiSubOverlay.text = activeCue.hiText
            binding.hindiSubOverlay.visibility = View.VISIBLE
        } else {
            binding.hindiSubOverlay.visibility = View.GONE
        }

        val bufferedAhead = ((scanCursorMs - posMs).coerceAtLeast(0L) / 1000.0)
        val bufLabel = if (hardSubMode) "+${"%.1f".format(bufferedAhead)}s OCR" else "${cues.count { it.status == CueStatus.READY }} cached"
        binding.hudTelemetry.text = "Lag: $lastLagMs ms  ·  $bufLabel"
        binding.hudDuckText.text = "Anime ${(currentGain * 100).toInt()}%"
    }

    private fun seekTo(targetMs: Long) {
        val dur = player.duration.coerceAtLeast(0L)
        val clamped = targetMs.coerceIn(0L, if (dur > 0) dur else targetMs.coerceAtLeast(0L))
        spokenIds.clear()
        activeCueId = null
        dubEngine.stopPlayback()
        scanCursorMs = clamped
        ocrScanner.resetTracking()
        player.seekTo(clamped)
        refreshQueue()
    }

    private fun refreshQueue() {
        val list = cues.toList()
        adapter.submit(list, activeCueId)
        val ready = list.count { it.status == CueStatus.READY }
        binding.queueStatsText.text = "$ready/${list.size} ready"
    }

    private fun updateRoiBoxPosition() {
        binding.roiOverlay.visibility = if (showRoiOverlay) View.VISIBLE else View.GONE
        binding.playerContainer.post {
            val stageH = binding.playerContainer.height
            if (stageH <= 0) return@post
            val boxH = (stageH * (settings.roiHeightPct / 100f)).toInt().coerceAtLeast(24)
            val topPx = (stageH * (settings.roiTopPct / 100f)).toInt().coerceIn(0, (stageH - boxH).coerceAtLeast(0))
            val bottomMargin = (stageH - (topPx + boxH)).coerceAtLeast(0)

            val lp = binding.roiOverlay.layoutParams as FrameLayout.LayoutParams
            lp.height = boxH
            lp.gravity = Gravity.BOTTOM
            lp.bottomMargin = bottomMargin
            binding.roiOverlay.layoutParams = lp

            val subLp = binding.hindiSubOverlay.layoutParams as FrameLayout.LayoutParams
            subLp.bottomMargin = if (showRoiOverlay) bottomMargin + boxH + 8 else (stageH * 0.22f).toInt()
            binding.hindiSubOverlay.layoutParams = subLp
        }
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        requestedOrientation = if (isFullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        applyFullscreenUi(isFullscreen)
    }

    private fun applyFullscreenUi(full: Boolean) {
        binding.headerBar.visibility = if (full) View.GONE else View.VISIBLE
        binding.lowerPanel.visibility = if (full) View.GONE else View.VISIBLE

        val lp = binding.playerContainer.layoutParams as LinearLayout.LayoutParams
        if (full) {
            lp.height = 0
            lp.weight = 1f
        } else {
            lp.height = (228 * resources.displayMetrics.density).toInt()
            lp.weight = 0f
        }
        binding.playerContainer.layoutParams = lp

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (full) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        binding.fullscreenBtn.text = if (full) "Exit" else "Full"
        updateRoiBoxPosition()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape != isFullscreen) {
            isFullscreen = landscape
            applyFullscreenUi(landscape)
        }
    }

    private fun showSettingsDialog() {
        val db = DialogSettingsBinding.inflate(layoutInflater)

        val providers = TranslationProvider.entries
        db.providerSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            providers.map { it.label }
        )
        db.providerSpinner.setSelection(providers.indexOf(settings.provider).coerceAtLeast(0))

        val tones = HindiTone.entries
        db.toneSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            tones.map { it.label }
        )
        db.toneSpinner.setSelection(tones.indexOf(settings.tone).coerceAtLeast(0))

        db.geminiKeyEdit.setText(settings.geminiKey)

        // ROI Top: 50%..90% (seek 0..40)
        db.roiTopSeek.progress = (settings.roiTopPct - 50).coerceIn(0, 40)
        db.roiTopLabel.text = "Burned-In Scan Box Top: ${settings.roiTopPct}%"
        db.roiTopSeek.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.roiTopPct = 50 + p
            db.roiTopLabel.text = "Burned-In Scan Box Top: ${settings.roiTopPct}%"
            updateRoiBoxPosition()
        })

        // ROI Height: 8%..34% (seek 0..26)
        db.roiHeightSeek.progress = (settings.roiHeightPct - 8).coerceIn(0, 26)
        db.roiHeightLabel.text = "Scan Box Height: ${settings.roiHeightPct}%"
        db.roiHeightSeek.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.roiHeightPct = 8 + p
            db.roiHeightLabel.text = "Scan Box Height: ${settings.roiHeightPct}%"
            updateRoiBoxPosition()
        })

        // Sync Offset: -500..+500ms (seek 0..1000)
        db.syncOffsetSeek.progress = (settings.syncOffsetMs + 500).coerceIn(0, 1000)
        db.syncOffsetLabel.text = "Sync Offset: ${settings.syncOffsetMs} ms"
        db.syncOffsetSeek.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.syncOffsetMs = p - 500
            db.syncOffsetLabel.text = "Sync Offset: ${settings.syncOffsetMs} ms"
        })

        // Lookahead: 6..30s (seek 0..24)
        db.lookaheadSeek.progress = (settings.lookaheadSec - 6).coerceIn(0, 24)
        db.lookaheadLabel.text = "Lookahead Window: ${settings.lookaheadSec}s ahead"
        db.lookaheadSeek.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.lookaheadSec = 6 + p
            db.lookaheadLabel.text = "Lookahead Window: ${settings.lookaheadSec}s ahead"
        })

        db.dlModelBtn.setOnClickListener {
            db.dlModelBtn.isEnabled = false
            db.dlModelBtn.text = "Downloading…"
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = translator.ensureMlKitModel()
                withContext(Dispatchers.Main) {
                    db.dlModelBtn.isEnabled = true
                    db.dlModelBtn.text = if (ok) "Model Ready ✓" else "Retry Download"
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "Offline EN→HI translation model ready!" else "Download failed — check internet",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        db.testTtsBtn.setOnClickListener {
            dubEngine.speakLive("नमस्ते! यह कोएडब की ज़ीरो-लैग हिंदी आवाज़ है।", settings.baseSpeechRate)
        }

        db.openTtsSettingsBtn.setOnClickListener {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (_: Throwable) {
                Toast.makeText(this, "Open Android Settings → Accessibility → Text-to-speech", Toast.LENGTH_LONG).show()
            }
        }

        AlertDialog.Builder(this)
            .setTitle("KoeDub Settings")
            .setView(db.root)
            .setPositiveButton("Save") { _, _ ->
                settings.provider = providers[db.providerSpinner.selectedItemPosition]
                settings.tone = tones[db.toneSpinner.selectedItemPosition]
                settings.geminiKey = db.geminiKeyEdit.text.toString().trim()
                settings.save(this)
                // Re-queue pending lines with the updated translator/tone
                for (cue in cues) {
                    if (cue.startMs > player.currentPosition) {
                        cue.status = CueStatus.PENDING
                        cue.wavPath = null
                    }
                }
                refreshQueue()
                Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
            if (fromUser) onChange(p)
        }

        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            uri.lastPathSegment
        }
    }

    private fun stopBackgroundWorkers() {
        ocrJob?.cancel()
        prefetchJob?.cancel()
    }

    override fun onPause() {
        super.onPause()
        player.pause()
        dubEngine.stopPlayback()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(tickRunnable)
        stopBackgroundWorkers()
        ocrScanner.release()
        dubEngine.release()
        translator.close()
        player.release()
    }
}
