package com.etelevizor.iptv.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.etelevizor.iptv.ui.SearchActivity
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.bumptech.glide.Glide
import com.etelevizor.iptv.ETelevizorApp
import com.etelevizor.iptv.R
import com.etelevizor.iptv.data.CatchupUrlBuilder
import com.etelevizor.iptv.databinding.ActivityPlayerBinding
import com.etelevizor.iptv.model.*
import com.etelevizor.iptv.ui.BaseActivity
import com.etelevizor.iptv.ui.ChannelAdapter
import com.etelevizor.iptv.ui.Dialogs
import com.etelevizor.iptv.ui.EpgProgramAdapter
import com.etelevizor.iptv.ui.GroupAdapter
import com.etelevizor.iptv.ui.SettingsActivity
import com.etelevizor.iptv.util.DeviceModeHelper
import com.etelevizor.iptv.util.ThemeHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class PlayerActivity : BaseActivity(), DualPlayerListener {

    override val isPlayerTheme: Boolean = true

    companion object {
        // Shared in-memory channel list to avoid Android Binder 1MB TransactionTooLargeException on 10,000+ IPTV channels!
        @Volatile
        var sharedChannelList: List<Channel> = emptyList()

        private const val EXTRA_CHANNEL_INDEX = "extra_channel_index"
        private const val EXTRA_FORCE_ENGINE = "extra_force_engine"
        private const val EXTRA_ARCHIVE_URL = "extra_archive_url"
        private const val EXTRA_ARCHIVE_TITLE = "extra_archive_title"
        private const val EXTRA_SINGLE_TITLE = "extra_single_title"
        private const val EXTRA_SINGLE_URL = "extra_single_url"

        fun createChannelListIntent(
            context: Context,
            channels: List<Channel>,
            index: Int,
            forceEngine: PlayerEngineType? = null
        ): Intent {
            sharedChannelList = channels
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_CHANNEL_INDEX, index.coerceIn(0, (channels.size - 1).coerceAtLeast(0)))
                if (forceEngine != null) putExtra(EXTRA_FORCE_ENGINE, forceEngine.key)
            }
        }

        fun createArchiveIntent(
            context: Context,
            channel: Channel,
            archiveUrl: String,
            programTitle: String
        ): Intent {
            sharedChannelList = listOf(channel)
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_CHANNEL_INDEX, 0)
                putExtra(EXTRA_ARCHIVE_URL, archiveUrl)
                putExtra(EXTRA_ARCHIVE_TITLE, programTitle)
            }
        }

        fun createEpisodeIntent(
            context: Context,
            title: String,
            streamUrl: String,
            logoUrl: String = "",
            userAgent: String = "",
            referer: String = ""
        ): Intent {
            val ch = Channel(
                id = "ep_${streamUrl.hashCode()}",
                playlistId = "",
                number = 1,
                name = title,
                streamUrl = streamUrl,
                logoUrl = logoUrl,
                userAgent = userAgent,
                referer = referer,
                contentType = ContentType.MOVIE
            )
            sharedChannelList = listOf(ch)
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_CHANNEL_INDEX, 0)
                putExtra(EXTRA_SINGLE_TITLE, title)
                putExtra(EXTRA_SINGLE_URL, streamUrl)
            }
        }
    }

    private lateinit var binding: ActivityPlayerBinding
    private val app get() = ETelevizorApp.instance
    private val prefs get() = app.prefs

    private lateinit var engine: DualPlayerEngine
    private lateinit var audioManager: AudioManager
    private lateinit var gestureHelper: PlayerGestureHelper

    private val handler = Handler(Looper.getMainLooper())
    private var channels: List<Channel> = emptyList()
    private var currentIndex: Int = 0
    private var isArchiveMode: Boolean = false
    private var archiveTitle: String = ""
    private var timeshiftAnchorEpochSec: Long = 0L
    private var epgDrawerArchiveTab: Boolean = false
    private var cachedDrawerPrograms: List<EpgProgram> = emptyList()

    private var isOsdVisible = true
    private var isOsdInteractive = false
    private var isPopupOpen = false
    private var isScreenLocked = false
    private var isSeeking = false
    private var scrubDurationMs = 0L
    private var lastBackPressMs = 0L
    private var currentBrightness = 0.5f

    // Numeric remote channel input buffer (0-9)
    private val numericBuffer = StringBuilder()
    private var numericRunnable: Runnable? = null

    // Debounce rapid Up/Down channel zapping so hardware MediaCodec doesn't thrash!
    private var zapRunnable: Runnable? = null

    // Sleep timer
    private var sleepEndMs: Long = 0L

    private var drawerChannelAdapter: ChannelAdapter? = null
    private var drawerFolderAdapter: GroupAdapter? = null
    private var allLibraryChannels: List<Channel> = emptyList()
    private var backupLibrary: List<Channel> = emptyList()
    private var recoveryMessage: String? = null
    private var drawerChannelsPool: List<Channel> = emptyList()
    private var drawerActiveFolder: String = "Текущий список"
    private var drawerFocusedChannel: Channel? = null

    // Split-Screen Live + EPG mode (Photo 9)
    private var isSplitEpgMode: Boolean = false
    private var splitEpgArchiveTab: Boolean = false
    private var cachedSplitPrograms: List<EpgProgram> = emptyList()

    private val hideOsdRunnable = Runnable { setOsdVisible(false) }
    private val hideGesturePillRunnable = Runnable { binding.tvGesturePill.visibility = View.GONE }

    private val uiTickRunnable = object : Runnable {
        override fun run() {
            updateClockAndProgress()
            checkSleepTimer()
            handler.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceModeHelper.applyOrientation(this, prefs, isPlayer = true)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        hideSystemBars()

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        channels = sharedChannelList
        if (channels.isEmpty()) {
            Toast.makeText(this, "Нет канала для воспроизведения", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        currentIndex = intent.getIntExtra(EXTRA_CHANNEL_INDEX, 0).coerceIn(0, channels.lastIndex)

        engine = DualPlayerEngine(
            context = this,
            prefs = prefs,
            exoPlayerView = binding.exoPlayerView,
            vlcVideoLayout = binding.vlcVideoLayout,
            listener = this
        )

        setupGestures()
        setupButtons()
        applyOsdButtonSize()
        setupSeekBar()
        setupDrawers()
        lifecycleScope.launch {
            allLibraryChannels = app.repository.loadAllChannels().filter { it.contentType == ContentType.LIVE }
            backupLibrary = app.repository.getAllEnabledChannelsAcrossAllPlaylists()
                .filter { it.contentType == ContentType.LIVE }
        }

        // Initialize default sleep timer if configured
        if (prefs.defaultSleepTimerMinutes > 0) {
            setSleepTimer(prefs.defaultSleepTimerMinutes)
        }

        val forceEngine = intent.getStringExtra(EXTRA_FORCE_ENGINE)?.let { PlayerEngineType.fromKey(it) }
        val archiveUrl = intent.getStringExtra(EXTRA_ARCHIVE_URL)
        val archTitle = intent.getStringExtra(EXTRA_ARCHIVE_TITLE)

        if (!archiveUrl.isNullOrBlank()) {
            playArchiveStream(channels[currentIndex], archiveUrl, archTitle.orEmpty())
        } else {
            playChannelAt(currentIndex, forceEngine)
        }
    }

    override fun onStart() {
        super.onStart()
        handler.post(uiTickRunnable)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(uiTickRunnable)
        saveVodProgressIfNeeded()
        if (!isInPictureInPictureMode) {
            engine.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        engine.release()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (prefs.enablePip && !DeviceModeHelper.isTvMode(this, prefs) && engine.isPlaying()) {
            enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            setOsdVisible(false)
            closeDrawers()
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // ==================== GESTURES (PHONE TOUCH) ====================
    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        gestureHelper = PlayerGestureHelper(this, object : PlayerGestureCallbacks {
            override fun onSingleTap() {
                if (isScreenLocked) {
                    binding.btnUnlockScreen.visibility = View.VISIBLE
                    handler.postDelayed({ if (isScreenLocked) binding.btnUnlockScreen.visibility = View.GONE }, 2500L)
                    return
                }
                if (isAnyDrawerOpen()) {
                    closeDrawers()
                    return
                }
                if (isOsdVisible) {
                    setOsdVisible(false)
                } else {
                    setOsdVisible(true, interactive = true)
                }
            }

            override fun onDoubleTapLeft() {
                if (isScreenLocked) return
                if (!prefs.doubleTapChannelSwitch || isArchiveMode || currentChannel().contentType != ContentType.LIVE) {
                    performSmartSeek(-prefs.seekStepSeconds)
                } else {
                    switchChannelBy(-1)
                }
            }

            override fun onDoubleTapCenter() {
                if (isScreenLocked) return
                val playing = engine.togglePlayPause()
                showGesturePill(if (playing) "▶ Воспроизведение" else "⏸ Пауза")
            }

            override fun onDoubleTapRight() {
                if (isScreenLocked) return
                if (!prefs.doubleTapChannelSwitch || isArchiveMode || currentChannel().contentType != ContentType.LIVE) {
                    performSmartSeek(+prefs.seekStepSeconds)
                } else {
                    switchChannelBy(+1)
                }
            }

            override fun onBrightnessSlide(deltaPercent: Float) {
                if (isScreenLocked) return
                val lp = window.attributes
                val base = if (lp.screenBrightness < 0f) currentBrightness else lp.screenBrightness
                val next = (base + deltaPercent).coerceIn(0.02f, 1.0f)
                currentBrightness = next
                lp.screenBrightness = next
                window.attributes = lp
                showGesturePill("☀ Яркость ${(next * 100).roundToInt()}%")
            }

            override fun onVolumeSlide(deltaPercent: Float) {
                if (isScreenLocked) return
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val deltaSteps = (deltaPercent * maxVol * 1.4f).roundToInt()
                if (deltaSteps != 0) {
                    val next = (curVol + deltaSteps).coerceIn(0, maxVol)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                    val pct = if (maxVol > 0) (next * 100) / maxVol else 0
                    showGesturePill("🔊 Громкость $pct%")
                }
            }

            override fun onSeekSlide(deltaMs: Long) {
                if (isScreenLocked || !engine.isSeekable()) return
                engine.seekBy(deltaMs)
                val pos = DeviceModeHelper.formatDuration(engine.getCurrentPositionMs())
                val dur = DeviceModeHelper.formatDuration(engine.getDurationMs())
                showGesturePill("⏩ $pos / $dur")
            }

            override fun onGestureEnd() = Unit
        })

        binding.touchOverlay.setOnTouchListener { v, event ->
            val enableGestures = !isScreenLocked &&
                prefs.phoneGesturesEnabled &&
                !DeviceModeHelper.isTvMode(this, prefs) &&
                !isAnyDrawerOpen()
            gestureHelper.onTouchEvent(event, v.width, v.height, enableGestures)
        }
    }

    private fun showGesturePill(text: String) {
        binding.tvGesturePill.text = text
        binding.tvGesturePill.visibility = View.VISIBLE
        handler.removeCallbacks(hideGesturePillRunnable)
        handler.postDelayed(hideGesturePillRunnable, 1300L)
    }

    // ==================== BUTTONS & OSD ACTIONS ====================
    private fun setupButtons() {
        binding.btnPlayerBack.setOnClickListener { finish() }
        binding.btnActionMenu.setOnClickListener { showQuickRemoteMenu() }
        binding.btnActionInfo.setOnClickListener { showStreamInfoDialog() }
        binding.btnActionChannels.setOnClickListener { openChannelsDrawer() }
        binding.btnActionEpg.setOnClickListener { openEpgDrawer() }
        binding.btnActionSplitEpg.setOnClickListener { toggleSplitEpgMode() }
        binding.btnSplitFullscreen.setOnClickListener { setSplitEpgMode(false) }
        binding.btnSplitTabLive.setOnClickListener {
            splitEpgArchiveTab = false
            renderSplitEpgTab()
        }
        binding.btnSplitTabArchive.setOnClickListener {
            splitEpgArchiveTab = true
            renderSplitEpgTab()
        }
        val step = prefs.seekStepSeconds
        binding.btnActionRewind.text = "⏪ -${step}с"
        binding.btnActionForward.text = "⏩ +${step}с"
        binding.btnRetryPlayback.setOnClickListener {
            recoveryMessage = null
            binding.btnRetryPlayback.visibility = View.GONE
            engine.retryCurrent()
        }
        binding.btnActionRewind.setOnClickListener {
            performSmartSeek(-prefs.seekStepSeconds)
            scheduleHideOsd()
        }
        binding.btnActionForward.setOnClickListener {
            performSmartSeek(+prefs.seekStepSeconds)
            scheduleHideOsd()
        }
        binding.liveProgressRow.setOnClickListener {
            val playing = engine.togglePlayPause()
            updatePlayPauseButton(playing)
            showGesturePill(if (playing) "▶ Воспроизведение" else "⏸ Пауза")
            scheduleHideOsd()
        }
        binding.liveProgressRow.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val s = prefs.seekStepSeconds
                showGesturePill("◀ -${s}с  •  Перемотка  •  +${s}с ▶")
                scheduleHideOsd()
            }
        }
        binding.btnActionLiveNow.setOnClickListener {
            playChannelAt(currentIndex, null)
            showGesturePill("● Прямой эфир")
        }
        binding.btnActionPlayPause.setOnClickListener {
            val playing = engine.togglePlayPause()
            updatePlayPauseButton(playing)
            scheduleHideOsd()
        }
        binding.btnDrawerTabLive.setOnClickListener {
            epgDrawerArchiveTab = false
            renderEpgDrawerTab()
        }
        binding.btnDrawerTabArchive.setOnClickListener {
            epgDrawerArchiveTab = true
            renderEpgDrawerTab()
        }
        binding.btnActionFavorite.setOnClickListener {
            val ch = currentChannel()
            val added = prefs.toggleFavorite(ch.id)
            updateFavoriteButton(ch)
            Toast.makeText(
                this,
                if (added) "Добавлено в Избранное ★" else "Удалено из Избранного",
                Toast.LENGTH_SHORT
            ).show()
            scheduleHideOsd()
        }
        binding.btnActionAudio.setOnClickListener { showAudioTracksDialog() }
        binding.btnActionSubtitles.setOnClickListener { showSubtitlesDialog() }
        binding.btnActionAspect.setOnClickListener { showAspectRatioDialog() }
        binding.btnActionEngine.setOnClickListener { showEngineDialog() }
        binding.btnActionSleep.setOnClickListener {
            val remainingMin = if (sleepEndMs > System.currentTimeMillis()) {
                ((sleepEndMs - System.currentTimeMillis()) / 60_000L).toInt()
            } else 0
            Dialogs.showSleepTimerDialog(this, remainingMin) { min -> setSleepTimer(min) }
        }
        binding.btnActionPip.setOnClickListener { enterPipMode() }
        binding.btnActionLock.setOnClickListener {
            isScreenLocked = true
            setOsdVisible(false)
            binding.btnUnlockScreen.visibility = View.VISIBLE
            handler.postDelayed({ if (isScreenLocked) binding.btnUnlockScreen.visibility = View.GONE }, 2500L)
        }
        binding.btnUnlockScreen.setOnClickListener {
            isScreenLocked = false
            binding.btnUnlockScreen.visibility = View.GONE
            setOsdVisible(true)
        }
        binding.btnActionSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnCloseDrawerChannels.setOnClickListener { closeDrawers() }
        binding.btnCloseDrawerEpg.setOnClickListener { closeDrawers() }
        binding.btnReturnToLive.setOnClickListener {
            closeDrawers()
            playChannelAt(currentIndex, null)
        }

        if (DeviceModeHelper.isTvMode(this, prefs)) {
            binding.btnActionLock.visibility = View.GONE
            binding.btnActionPip.visibility = View.GONE
        }
    }

    private fun applyOsdButtonSize() {
        val d = resources.displayMetrics.density
        val compact = !DeviceModeHelper.isTvMode(this, prefs)
        val (minH, padH, padV, txtSp) = when {
            compact -> arrayOf(44f, 9f, 4f, 12f)
            prefs.playerButtonSize == "normal" -> arrayOf(40f, 12f, 8f, 13f)
            prefs.playerButtonSize == "xlarge" -> arrayOf(58f, 20f, 14f, 17f)
            else -> arrayOf(50f, 16f, 11f, 15f) // large (default — crisp on TV!)
        }
        if (compact) {
            fun dp(value: Int) = (value * d).toInt()
            binding.osdBottomCard.setPadding(dp(8), dp(4), dp(8), dp(4))
            binding.ivPlayerLogo.layoutParams = binding.ivPlayerLogo.layoutParams.apply {
                width = dp(32)
                height = dp(32)
            }
            binding.tvPlayerChannelName.textSize = 15f
            binding.tvPlayerChannelNumber.textSize = 14f
            binding.tvPlayerElapsedTime.textSize = 12f
            binding.tvPlayerProgramNow.textSize = 12f
            binding.liveProgressRow.setPadding(dp(4), 0, dp(4), 0)
            for (view in listOf(binding.liveProgressRow, binding.vodSeekContainer, binding.osdActionsScroll)) {
                view.layoutParams = (view.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                    topMargin = dp(2)
                }
            }
        }
        val row = binding.osdActionButtonsRow
        val theme = prefs.appTheme
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            if (child is android.widget.TextView) {
                child.minHeight = (minH * d).toInt()
                child.setPadding((padH * d).toInt(), (padV * d).toInt(), (padH * d).toInt(), (padV * d).toInt())
                child.textSize = txtSp
                if (child.id != R.id.btnActionLiveNow) {
                    child.background = ThemeHelper.createFocusTileDrawable(this, theme, cornerDp = 10f)
                }
            }
        }
        binding.osdBottomCard.setBackgroundColor(
            ThemeHelper.blendColors(theme.surfaceColor, android.graphics.Color.BLACK, 0.25f)
        )
        binding.splitEpgPanel.setBackgroundColor(theme.surfaceColor)
        binding.panelDrawerFolders.setBackgroundColor(theme.bgColor)
        binding.panelDrawerPreviewEpg.setBackgroundColor(theme.surfaceColor)
    }

    private fun setupSeekBar() {
        binding.seekBarPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val duration = if (isSeeking) scrubDurationMs else engine.getDurationMs()
                if (duration <= 0L) return
                val position = duration * progress / binding.seekBarPlayer.max
                updateSeekTimes(position, duration)
                if (!isSeeking && engine.isSeekable()) engine.seekTo(position)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                scrubDurationMs = engine.getDurationMs()
                isSeeking = true
                handler.removeCallbacks(hideOsdRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                if (seekBar != null && scrubDurationMs > 0L && engine.isSeekable()) {
                    val position = scrubDurationMs * seekBar.progress / seekBar.max
                    engine.seekTo(position.coerceAtMost(engine.getDurationMs()))
                }
                scrubDurationMs = 0L
                scheduleHideOsd()
            }
        })
    }

    private fun setupDrawers() {
        binding.rvDrawerChannels.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerFolders.layoutManager = LinearLayoutManager(this)
        binding.rvPreviewDrawerEpg.layoutManager = LinearLayoutManager(this)
        binding.rvSplitEpg.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerEpg.layoutManager = LinearLayoutManager(this)

        drawerFolderAdapter = GroupAdapter(
            isChipMode = false,
            onSelect = { group -> selectDrawerFolder(group) }
        )
        binding.rvDrawerFolders.adapter = drawerFolderAdapter

        drawerChannelAdapter = ChannelAdapter(
            prefs = prefs,
            repo = app.repository,
            viewStyle = ViewStyle.LIST, // Shows current EPG program on EVERY channel right over live video (Photo 9)!
            onClick = { ch, pos ->
                closeDrawers()
                if (drawerChannelsPool.isNotEmpty() && drawerChannelsPool !== channels) {
                    channels = drawerChannelsPool
                    sharedChannelList = channels
                }
                val targetIdx = channels.indexOfFirst { it.id == ch.id }.takeIf { it >= 0 } ?: pos
                switchToChannelWithPinCheck(targetIdx)
            },
            onLongClick = { ch ->
                val added = prefs.toggleFavorite(ch.id)
                Toast.makeText(
                    this,
                    if (added) "${ch.name} → Избранное ★" else "${ch.name} убран из Избранного",
                    Toast.LENGTH_SHORT
                ).show()
                drawerChannelAdapter?.notifyDataSetChanged()
            },
            onFocus = { ch ->
                drawerFocusedChannel = ch
                if (binding.panelDrawerPreviewEpg.visibility == View.VISIBLE) {
                    loadPreviewDrawerEpgFor(ch)
                }
            }
        )
        binding.rvDrawerChannels.adapter = drawerChannelAdapter
    }

    // ==================== CHANNEL & ARCHIVE PLAYBACK ====================
    private fun currentChannel(): Channel = channels[currentIndex.coerceIn(0, channels.lastIndex)]

    private fun switchToChannelWithPinCheck(targetIndex: Int) {
        val safeIdx = targetIndex.coerceIn(0, channels.lastIndex)
        val target = channels[safeIdx]
        if (app.repository.isChannelLocked(target)) {
            Dialogs.showPinVerifyDialog(this, prefs.parentalPin, "Канал «${target.name}» защищён") {
                playChannelAt(safeIdx, null)
            }
        } else {
            playChannelAt(safeIdx, null)
        }
    }

    private fun switchChannelBy(delta: Int) {
        if (channels.size <= 1) return
        val effectiveDelta = if (prefs.invertChannelButtons) -delta else delta
        val nextIdx = (currentIndex + effectiveDelta + channels.size) % channels.size
        val target = channels[nextIdx]

        if (app.repository.isChannelLocked(target)) {
            Dialogs.showPinVerifyDialog(this, prefs.parentalPin, "Канал «${target.name}» защищён") {
                playChannelAt(nextIdx, null)
            }
            return
        }

        // Immediately update OSD with new channel number/name, debounce actual stream open by 300ms
        // so fast Up/Up/Up zapping never overwhelms the TV box's hardware video decoder!
        currentIndex = nextIdx
        isArchiveMode = false
        archiveTitle = ""
        updateChannelOsdHeader(target)
        setOsdVisible(true)
        showGesturePill("${target.number}. ${target.name}")

        zapRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            if (!isFinishing && !isDestroyed) {
                playChannelAt(currentIndex, null)
            }
        }
        zapRunnable = r
        handler.postDelayed(r, 300L)
    }

    private fun playChannelAt(index: Int, forceEngine: PlayerEngineType?) {
        zapRunnable?.let { handler.removeCallbacks(it) }
        zapRunnable = null
        saveVodProgressIfNeeded()
        currentIndex = index.coerceIn(0, channels.lastIndex)
        isArchiveMode = false
        archiveTitle = ""
        val ch = currentChannel()

        updateChannelOsdHeader(ch)
        setOsdVisible(true)

        val history = if (ch.contentType == ContentType.LIVE) null
            else prefs.getWatchHistory().firstOrNull { it.channelId == ch.id }
        val resumeMs = history?.takeIf { it.canResume }?.resumePositionMs ?: 0L
        recoveryMessage = null
        engine.play(
            url = ch.streamUrl,
            userAgent = ch.userAgent,
            referer = ch.referer,
            preferredEngine = forceEngine,
            resumeMs = resumeMs,
            liveBackups = if (ch.contentType == ContentType.LIVE) ({ findBackupStreams(ch) }) else null
        )

        prefs.recordWatchHistory(
            WatchHistoryEntry(
                channelId = ch.id,
                channelName = ch.name,
                logoUrl = ch.logoUrl,
                streamUrl = ch.streamUrl,
                group = ch.group,
                playlistId = ch.playlistId,
                contentType = ch.contentType,
                timestamp = System.currentTimeMillis(),
                resumePositionMs = resumeMs,
                durationMs = history?.durationMs ?: 0L
            )
        )
    }

    private fun findBackupStreams(channel: Channel): List<PlaybackStream> {
        val hiddenChannels = prefs.getHiddenChannelIds()
        val hiddenGroups = prefs.getHiddenGroups()
        val enabledPlaylists = prefs.getPlaylists().filter { it.enabled }.map { it.id }.toSet()
        return (channels.asSequence() + backupLibrary.asSequence()).filter { candidate ->
            candidate.contentType == ContentType.LIVE && candidate.playlistId in enabledPlaylists &&
                candidate.streamUrl.isNotBlank() && candidate.streamUrl != channel.streamUrl &&
                candidate.id !in hiddenChannels && candidate.group !in hiddenGroups &&
                !app.repository.isChannelLocked(candidate) &&
                if (channel.tvgId.isNotBlank() && candidate.tvgId.isNotBlank()) {
                    channel.tvgId.trim().equals(candidate.tvgId.trim(), ignoreCase = true)
                } else {
                    channel.name.trim().equals(candidate.name.trim(), ignoreCase = true)
                }
        }.distinctBy { it.streamUrl }.take(3)
            .map { PlaybackStream(it.streamUrl, it.userAgent, it.referer) }.toList()
    }

    private fun playArchiveStream(ch: Channel, archiveUrl: String, programTitle: String) {
        recoveryMessage = null
        isArchiveMode = true
        archiveTitle = programTitle
        updateChannelOsdHeader(ch)
        setOsdVisible(true)
        engine.play(
            url = archiveUrl,
            userAgent = ch.userAgent,
            referer = ch.referer,
            preferredEngine = null,
            resumeMs = 0L
        )
    }

    private fun updateChannelOsdHeader(ch: Channel) {
        binding.tvPlayerChannelNumber.visibility =
            if (prefs.showChannelNumbers && ch.contentType == ContentType.LIVE) View.VISIBLE else View.GONE
        binding.tvPlayerChannelNumber.text = ch.number.toString()
        binding.tvPlayerChannelName.text = ch.name
        updatePlayPauseButton(true)

        if (ch.logoUrl.isNotBlank() && prefs.showChannelLogos && !isFinishing && !isDestroyed) {
            Glide.with(this)
                .load(ch.logoUrl)
                .override(128, 128)
                .dontAnimate()
                .placeholder(R.drawable.ic_channel_placeholder)
                .error(R.drawable.ic_channel_placeholder)
                .into(binding.ivPlayerLogo)
        } else {
            binding.ivPlayerLogo.setImageResource(R.drawable.ic_channel_placeholder)
        }

        binding.tvPlayerElapsedTime.text = ""
        binding.tvPlayerProgramNext.visibility =
            if (DeviceModeHelper.isTvMode(this, prefs)) View.VISIBLE else View.GONE
        binding.seekBarPlayer.isEnabled = false
        binding.seekBarPlayer.progress = 0
        binding.tvSeekCurrent.text = "—"
        binding.tvSeekDuration.text = "—"
        when {
            isArchiveMode -> {
                binding.tvPlayerBadge.text = "↺ АРХИВ"
                binding.tvPlayerBadge.setBackgroundResource(R.drawable.bg_badge_orange)
                binding.tvPlayerProgramNow.text = archiveTitle
                binding.tvPlayerProgramNext.text = "Архив / Таймшифт • Влево/Вправо: ±${prefs.seekStepSeconds}с • Кнопка «● В эфир» вернёт прямой эфир"
                binding.liveProgressRow.visibility = View.GONE
                binding.vodSeekContainer.visibility = View.VISIBLE
                binding.btnActionLiveNow.visibility = View.VISIBLE
            }
            ch.contentType != ContentType.LIVE -> {
                binding.tvPlayerBadge.text = "🎬 VOD"
                binding.tvPlayerBadge.setBackgroundResource(R.drawable.bg_badge_archive)
                binding.tvPlayerProgramNow.text = ch.group
                binding.tvPlayerProgramNext.text = ch.plot.take(120)
                binding.liveProgressRow.visibility = View.GONE
                binding.vodSeekContainer.visibility = View.VISIBLE
                binding.btnActionLiveNow.visibility = View.GONE
            }
            else -> {
                binding.tvPlayerBadge.text = "● В ЭФИРЕ"
                binding.tvPlayerBadge.setBackgroundResource(R.drawable.bg_badge_green)
                binding.liveProgressRow.visibility = View.VISIBLE
                binding.vodSeekContainer.visibility = View.GONE
                binding.btnActionLiveNow.visibility = View.GONE
                updateLiveEpgInfo(ch)
            }
        }

        updateFavoriteButton(ch)
        binding.tvPlayerClock.visibility = if (prefs.showPlayerClock) View.VISIBLE else View.GONE
    }

    private fun updateLiveEpgInfo(ch: Channel) {
        val now = System.currentTimeMillis()
        val nowNext = app.repository.getNowNextCached(ch)
        val cur = nowNext.current
        val step = prefs.seekStepSeconds
        binding.liveProgressRow.visibility = View.VISIBLE
        if (cur != null) {
            binding.tvPlayerProgramNow.text = cur.title
            binding.tvLiveStartTime.text = DeviceModeHelper.formatTime(cur.startTimeMs)
            updateLiveProgressTimes(cur.startTimeMs, cur.endTimeMs, now)
            binding.pbLiveEpg.visibility = View.VISIBLE
            binding.pbLiveEpg.progress = cur.progressPercent(now)
        } else {
            binding.tvPlayerProgramNow.text = ch.group
            binding.tvLiveStartTime.text = "◀ -${step}с"
            binding.tvLiveEndTime.text = "+${step}с ▶"
            binding.tvLiveEndTime.contentDescription = null
            binding.tvPlayerElapsedTime.text = ""
            binding.pbLiveEpg.visibility = View.VISIBLE
            binding.pbLiveEpg.progress = 100
        }

        val nxt = nowNext.next
        if (nxt != null && prefs.showNextProgram && DeviceModeHelper.isTvMode(this, prefs)) {
            binding.tvPlayerProgramNext.text = "Далее ${DeviceModeHelper.formatTime(nxt.startTimeMs)}: ${nxt.title}"
            binding.tvPlayerProgramNext.visibility = View.VISIBLE
        } else {
            binding.tvPlayerProgramNext.visibility = View.GONE
        }
        if (isSplitEpgMode) refreshSplitEpgPanel()
    }

    private fun updatePlayPauseButton(isPlaying: Boolean) {
        binding.btnActionPlayPause.text = if (isPlaying) "⏸ Пауза" else "▶ Играть"
    }

    private fun updateFavoriteButton(ch: Channel) {
        binding.btnActionFavorite.text = if (prefs.isFavorite(ch.id)) "♥ В избранном" else "♡ Избранное"
    }

    private fun updateClockAndProgress() {
        val now = System.currentTimeMillis()
        binding.tvPlayerClock.text = DeviceModeHelper.formatTime(now)

        val ch = currentChannel()
        if (!isArchiveMode && ch.contentType == ContentType.LIVE) {
            val nowNext = app.repository.getNowNextCached(ch)
            nowNext.current?.let {
                binding.pbLiveEpg.progress = it.progressPercent(now)
                updateLiveProgressTimes(it.startTimeMs, it.endTimeMs, now)
            }
        } else if (!isSeeking) {
            val duration = engine.getDurationMs()
            binding.seekBarPlayer.isEnabled = engine.isSeekable()
            if (duration > 0L) {
                val position = engine.getCurrentPositionMs().coerceIn(0L, duration)
                binding.seekBarPlayer.progress = (position * binding.seekBarPlayer.max / duration).toInt()
                updateSeekTimes(position, duration)
            } else {
                binding.seekBarPlayer.progress = 0
                binding.tvSeekCurrent.text = "—"
                binding.tvSeekDuration.text = "—"
            }
        }
    }

    private fun updateLiveProgressTimes(start: Long, end: Long, now: Long) {
        val duration = (end - start).coerceAtLeast(0L)
        val elapsed = (now - start).coerceIn(0L, duration)
        val remaining = DeviceModeHelper.formatDuration(duration - elapsed)
        val total = DeviceModeHelper.formatDuration(duration)
        binding.tvPlayerElapsedTime.text = DeviceModeHelper.formatDuration(elapsed)
        binding.tvLiveEndTime.text = "−$remaining / $total"
        binding.tvLiveEndTime.contentDescription = "Осталось $remaining, длительность $total"
    }

    private fun updateSeekTimes(position: Long, duration: Long) {
        binding.tvSeekCurrent.text = DeviceModeHelper.formatDuration(position)
        val remaining = DeviceModeHelper.formatDuration((duration - position).coerceAtLeast(0L))
        val total = DeviceModeHelper.formatDuration(duration)
        binding.tvSeekDuration.text = "−$remaining / $total"
        binding.tvSeekDuration.contentDescription = "Осталось $remaining, длительность $total"
    }

    private fun saveVodProgressIfNeeded() {
        if (channels.isEmpty()) return
        val ch = currentChannel()
        if (ch.contentType != ContentType.LIVE && !isArchiveMode) {
            val pos = engine.getCurrentPositionMs()
            val dur = engine.getDurationMs()
            if (pos > 3000L) {
                prefs.recordWatchHistory(
                    WatchHistoryEntry(
                        channelId = ch.id,
                        channelName = ch.name,
                        logoUrl = ch.logoUrl,
                        streamUrl = ch.streamUrl,
                        group = ch.group,
                        playlistId = ch.playlistId,
                        contentType = ch.contentType,
                        timestamp = System.currentTimeMillis(),
                        resumePositionMs = pos,
                        durationMs = dur
                    )
                )
            }
        }
    }

    // ==================== SPLIT-SCREEN LIVE + EPG MODE (PHOTO 9) ====================
    private fun toggleSplitEpgMode() = setSplitEpgMode(!isSplitEpgMode)

    private fun setSplitEpgMode(enabled: Boolean) {
        isSplitEpgMode = enabled
        binding.splitEpgPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            closeDrawers()
            refreshSplitEpgPanel()
        }
    }

    private fun refreshSplitEpgPanel() {
        val ch = currentChannel()
        binding.tvSplitChannelTitle.text = "${ch.number}. ${ch.name}"
        val now = System.currentTimeMillis()
        val pastDays = app.repository.effectiveArchiveDays(ch).coerceAtLeast(1)
        lifecycleScope.launch {
            cachedSplitPrograms = app.repository.getScheduleForChannel(
                ch,
                now - pastDays * 24L * 3600_000L,
                now + 24L * 3600_000L
            )
            renderSplitEpgTab()
        }
    }

    private fun renderSplitEpgTab() {
        val ch = currentChannel()
        val now = System.currentTimeMillis()
        val hasArchive = app.repository.channelHasArchive(ch)
        binding.btnSplitTabLive.isSelected = !splitEpgArchiveTab
        binding.btnSplitTabArchive.isSelected = splitEpgArchiveTab

        val filtered = if (splitEpgArchiveTab) {
            cachedSplitPrograms.filter { it.isPast(now) || it.isLive(now) }.reversed()
        } else {
            cachedSplitPrograms.filter { it.isLive(now) || it.isFuture(now) }
        }
        binding.tvSplitEpgEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        val adapter = EpgProgramAdapter(hasArchive = hasArchive) { prog ->
            playProgramOnChannel(ch, prog, splitEpgArchiveTab)
        }
        binding.rvSplitEpg.adapter = adapter
        adapter.submitList(filtered)
    }

    private fun playProgramOnChannel(ch: Channel, prog: EpgProgram, fromArchiveTab: Boolean) {
        val t = System.currentTimeMillis()
        val hasArchive = app.repository.channelHasArchive(ch)
        when {
            prog.isLive(t) && !fromArchiveTab -> {
                closeDrawers()
                val idx = channels.indexOfFirst { it.id == ch.id }
                if (idx >= 0) {
                    playChannelAt(idx, null)
                } else {
                    channels = listOf(ch) + channels
                    sharedChannelList = channels
                    playChannelAt(0, null)
                }
            }
            (prog.isPast(t) || (prog.isLive(t) && fromArchiveTab)) && hasArchive -> {
                val pl = app.repository.getPlaylistById(ch.playlistId)
                val url = CatchupUrlBuilder.buildCatchupUrl(ch, prog, pl, prefs.globalCatchupType)
                timeshiftAnchorEpochSec = prog.startTimeMs / 1000L
                closeDrawers()
                val idx = channels.indexOfFirst { it.id == ch.id }
                if (idx >= 0) currentIndex = idx
                playArchiveStream(ch, url, prog.title)
            }
            prog.isPast(t) -> {
                Toast.makeText(
                    this,
                    "Архив не настроен на канале (включите в Настройки → EPG → Тип архива)",
                    Toast.LENGTH_LONG
                ).show()
            }
            else -> {
                Toast.makeText(
                    this,
                    "Начало в ${DeviceModeHelper.formatTime(prog.startTimeMs)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // ==================== 3-PANE LIVE CHANNEL / FOLDER / EPG DRAWER (PHOTO 2 & 9) ====================
    private fun isAnyDrawerOpen(): Boolean =
        binding.drawerChannels.visibility == View.VISIBLE || binding.drawerEpg.visibility == View.VISIBLE

    private fun closeDrawers() {
        binding.drawerChannels.visibility = View.GONE
        binding.panelDrawerFolders.visibility = View.GONE
        binding.panelDrawerPreviewEpg.visibility = View.GONE
        binding.drawerEpg.visibility = View.GONE
    }

    private fun openChannelsDrawer() {
        closeDrawers()
        setOsdVisible(false)
        binding.drawerChannels.visibility = View.VISIBLE
        binding.panelDrawerFolders.visibility = View.GONE
        binding.panelDrawerPreviewEpg.visibility = View.GONE

        drawerChannelsPool = channels
        drawerActiveFolder = currentChannel().group.ifBlank { "Каналы" }
        drawerFocusedChannel = currentChannel()
        populateDrawerFolders()

        binding.tvDrawerChannelsTitle.text = "$drawerActiveFolder (${drawerChannelsPool.size})"
        drawerChannelAdapter?.submitList(drawerChannelsPool, currentChannel().id)
        binding.rvDrawerChannels.scrollToPosition(currentIndex)
        binding.rvDrawerChannels.post {
            binding.rvDrawerChannels.findViewHolderForAdapterPosition(currentIndex)?.itemView?.requestFocus()
                ?: binding.rvDrawerChannels.requestFocus()
        }
    }

    private fun populateDrawerFolders() {
        val pool = allLibraryChannels.ifEmpty { channels }
        val favCount = pool.count { prefs.isFavorite(it.id) }
        val groups = LinkedHashMap<String, Int>()
        for (ch in pool) {
            groups[ch.group] = (groups[ch.group] ?: 0) + 1
        }
        val entries = mutableListOf<GroupEntry>()
        entries.add(GroupEntry("Все каналы", pool.size))
        if (favCount > 0) entries.add(GroupEntry("★ Избранное", favCount))
        groups.forEach { (name, cnt) ->
            entries.add(GroupEntry(name, cnt, isLocked = app.repository.isGroupLocked(name)))
        }
        drawerFolderAdapter?.submitList(entries, drawerActiveFolder)
    }

    private fun selectDrawerFolder(group: GroupEntry) {
        val pool = allLibraryChannels.ifEmpty { channels }
        drawerActiveFolder = group.name
        drawerChannelsPool = when (group.name) {
            "Все каналы" -> pool
            "★ Избранное" -> pool.filter { prefs.isFavorite(it.id) }
            else -> pool.filter { it.group == group.name }
        }
        binding.tvDrawerChannelsTitle.text = "${group.name} (${drawerChannelsPool.size})"
        drawerChannelAdapter?.submitList(drawerChannelsPool, currentChannel().id)
        drawerFolderAdapter?.submitList(
            buildDrawerFolderEntries(pool),
            drawerActiveFolder
        )
        binding.panelDrawerPreviewEpg.visibility = View.GONE
        binding.rvDrawerChannels.scrollToPosition(0)
        binding.rvDrawerChannels.post {
            binding.rvDrawerChannels.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                ?: binding.rvDrawerChannels.requestFocus()
        }
    }

    private fun buildDrawerFolderEntries(pool: List<Channel>): List<GroupEntry> {
        val favCount = pool.count { prefs.isFavorite(it.id) }
        val groups = LinkedHashMap<String, Int>()
        for (ch in pool) groups[ch.group] = (groups[ch.group] ?: 0) + 1
        val entries = mutableListOf<GroupEntry>()
        entries.add(GroupEntry("Все каналы", pool.size))
        if (favCount > 0) entries.add(GroupEntry("★ Избранное", favCount))
        groups.forEach { (name, cnt) -> entries.add(GroupEntry(name, cnt, isLocked = app.repository.isGroupLocked(name))) }
        return entries
    }

    private fun loadPreviewDrawerEpgFor(ch: Channel) {
        binding.tvPreviewDrawerEpgTitle.text = "EPG: ${ch.name}"
        val now = System.currentTimeMillis()
        val pastDays = app.repository.effectiveArchiveDays(ch).coerceAtLeast(1)
        lifecycleScope.launch {
            val programs = app.repository.getScheduleForChannel(
                ch,
                now - pastDays * 24L * 3600_000L,
                now + 24L * 3600_000L
            )
            binding.tvPreviewDrawerEpgEmpty.visibility = if (programs.isEmpty()) View.VISIBLE else View.GONE
            val adapter = EpgProgramAdapter(hasArchive = app.repository.channelHasArchive(ch)) { prog ->
                playProgramOnChannel(ch, prog, prog.isPast(System.currentTimeMillis()))
            }
            binding.rvPreviewDrawerEpg.adapter = adapter
            adapter.submitList(programs)
            val liveIdx = programs.indexOfFirst { it.isLive(now) }.coerceAtLeast(0)
            if (programs.isNotEmpty()) {
                binding.rvPreviewDrawerEpg.scrollToPosition(liveIdx)
            }
        }
    }

    // ==================== SMART SEEK (ARCHIVE / VOD / LIVE TIMESHIFT) ====================
    private fun performSmartSeek(deltaSec: Int) {
        val ch = currentChannel()
        val deltaMs = deltaSec * 1000L
        val sign = if (deltaSec >= 0) "+" else ""

        // 1. Direct seek inside VOD, Archive, or seekable Live DVR buffer
        if (engine.isSeekable()) {
            engine.seekBy(deltaMs)
            val pos = DeviceModeHelper.formatDuration(engine.getCurrentPositionMs())
            val dur = DeviceModeHelper.formatDuration(engine.getDurationMs())
            val icon = if (deltaSec < 0) "⏪" else "⏩"
            showGesturePill("$icon ${sign}${deltaSec}с  ($pos / $dur)")
            return
        }

        if (ch.contentType != ContentType.LIVE || (isArchiveMode && timeshiftAnchorEpochSec <= 0L)) {
            showGesturePill("Этот поток не поддерживает перемотку")
            return
        }

        // 2. Live channel with Archive / Catch-up -> seamless Timeshift jump!
        if (ch.contentType == ContentType.LIVE && app.repository.channelHasArchive(ch)) {
            val nowSec = System.currentTimeMillis() / 1000L
            val baseSec = if (isArchiveMode && timeshiftAnchorEpochSec > 0L) {
                timeshiftAnchorEpochSec + (engine.getCurrentPositionMs() / 1000L)
            } else {
                nowSec
            }
            val targetSec = (baseSec + deltaSec).coerceAtMost(nowSec)
            if (targetSec >= nowSec - 5L) {
                timeshiftAnchorEpochSec = 0L
                playChannelAt(currentIndex, null)
                showGesturePill("● Прямой эфир")
                return
            }
            val pl = app.repository.getPlaylistById(ch.playlistId)
            val tsUrl = CatchupUrlBuilder.buildTimeshiftUrl(ch, targetSec, pl, prefs.globalCatchupType)
            timeshiftAnchorEpochSec = targetSec
            val timeStr = DeviceModeHelper.formatTime(targetSec * 1000L)
            playArchiveStream(ch, tsUrl, "Таймшифт с $timeStr (${ch.name})")
            val icon = if (deltaSec < 0) "⏪" else "⏩"
            showGesturePill("$icon Таймшифт: $timeStr")
            return
        }

        // 3. Not seekable and no archive
        if (deltaSec < 0) {
            Toast.makeText(
                this,
                "Прямой эфир без архива. Для перемотки включите архив в настройках плейлиста или EPG.",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            showGesturePill("● Уже в прямом эфире")
        }
    }

    private fun openEpgDrawer() {
        closeDrawers()
        setOsdVisible(false)
        val ch = currentChannel()
        binding.drawerEpg.visibility = View.VISIBLE
        binding.tvDrawerEpgTitle.text = "EPG: ${ch.name}"
        binding.btnReturnToLive.visibility = if (isArchiveMode) View.VISIBLE else View.GONE

        val now = System.currentTimeMillis()
        val pastDays = app.repository.effectiveArchiveDays(ch).coerceAtLeast(1)
        val fromMs = now - pastDays * 24L * 3600_000L
        val toMs = now + 24L * 3600_000L

        lifecycleScope.launch {
            cachedDrawerPrograms = app.repository.getScheduleForChannel(ch, fromMs, toMs)
            epgDrawerArchiveTab = isArchiveMode
            renderEpgDrawerTab()
        }
    }

    private fun renderEpgDrawerTab() {
        val ch = currentChannel()
        val now = System.currentTimeMillis()
        val hasArchive = app.repository.channelHasArchive(ch)

        binding.btnDrawerTabLive.isSelected = !epgDrawerArchiveTab
        binding.btnDrawerTabArchive.isSelected = epgDrawerArchiveTab

        val filtered = if (epgDrawerArchiveTab) {
            cachedDrawerPrograms.filter { it.isPast(now) || it.isLive(now) }.reversed()
        } else {
            cachedDrawerPrograms.filter { it.isLive(now) || it.isFuture(now) }
        }

        binding.tvDrawerEpgEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        if (filtered.isEmpty()) {
            binding.tvDrawerEpgEmpty.text = if (epgDrawerArchiveTab) {
                "Нет архивных передач.\nПроверьте, что для канала загружена телепрограмма (EPG) и провайдер поддерживает архив."
            } else {
                "Телепрограмма для этого канала не загружена.\nДобавьте EPG (XMLTV) в Настройках → Телепрограмма (EPG)."
            }
        }

        val epgAdapter = EpgProgramAdapter(hasArchive = hasArchive) { prog ->
            val t = System.currentTimeMillis()
            when {
                prog.isLive(t) && !epgDrawerArchiveTab -> {
                    closeDrawers()
                    playChannelAt(currentIndex, null)
                }
                (prog.isPast(t) || (prog.isLive(t) && epgDrawerArchiveTab)) && hasArchive -> {
                    val pl = app.repository.getPlaylistById(ch.playlistId)
                    val url = CatchupUrlBuilder.buildCatchupUrl(ch, prog, pl, prefs.globalCatchupType)
                    timeshiftAnchorEpochSec = prog.startTimeMs / 1000L
                    closeDrawers()
                    playArchiveStream(ch, url, prog.title)
                }
                prog.isPast(t) -> {
                    Toast.makeText(
                        this@PlayerActivity,
                        "Архив не указан для канала (можно включить в Настройки → EPG → Тип архива)",
                        Toast.LENGTH_LONG
                    ).show()
                }
                else -> {
                    Toast.makeText(
                        this@PlayerActivity,
                        "Начало в ${DeviceModeHelper.formatTime(prog.startTimeMs)}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        binding.rvDrawerEpg.adapter = epgAdapter
        epgAdapter.submitList(filtered)
        if (filtered.isNotEmpty()) {
            binding.rvDrawerEpg.scrollToPosition(0)
            binding.rvDrawerEpg.post {
                binding.rvDrawerEpg.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.rvDrawerEpg.requestFocus()
            }
        }
    }

        // ==================== OSD VISIBILITY & 10s INACTIVITY AUTO-HIDE ====================
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isOsdVisible && !isPopupOpen) {
            scheduleHideOsd()
        }
        if (event.action == KeyEvent.ACTION_DOWN && isOsdInteractive &&
            binding.seekBarPlayer.hasFocus() && !isScreenLocked &&
            !isAnyDrawerOpen() && !isSplitEpgMode && !isPopupOpen
        ) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    performSmartSeek(-prefs.seekStepSeconds)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    performSmartSeek(prefs.seekStepSeconds)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isOsdVisible && !isPopupOpen) {
            scheduleHideOsd()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setOsdVisible(visible: Boolean, interactive: Boolean = false) {
        isOsdVisible = visible
        isOsdInteractive = visible && interactive
        binding.osdContainer.visibility = if (visible) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideOsdRunnable)
        if (visible) {
            if (interactive) {
                binding.btnActionPlayPause.post {
                    binding.btnActionPlayPause.requestFocus()
                }
            }
            scheduleHideOsd()
        }
    }

    private fun scheduleHideOsd() {
        handler.removeCallbacks(hideOsdRunnable)
        if (isPopupOpen || isSeeking) return
        val timeoutMs = if (isOsdInteractive) {
            prefs.osdTimeoutSeconds.coerceIn(5, 60) * 1000L
        } else {
            4_500L // Brief info banner on channel zapping
        }
        handler.postDelayed(hideOsdRunnable, timeoutMs)
    }

    // ==================== REMOTE CONTROL KEY HANDLING ====================
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // PHOTO 2 REMOTE NAVIGATION INSIDE 3-PANE DRAWER:
        // Left from channels -> Folders; Right from channels -> Highlighted channel's EPG!
        if (isAnyDrawerOpen()) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (binding.panelDrawerPreviewEpg.visibility == View.VISIBLE) {
                    binding.panelDrawerPreviewEpg.visibility = View.GONE
                    binding.rvDrawerChannels.requestFocus()
                    return true
                }
                if (binding.panelDrawerFolders.visibility == View.VISIBLE && binding.rvDrawerFolders.hasFocus()) {
                    binding.panelDrawerFolders.visibility = View.GONE
                    binding.rvDrawerChannels.requestFocus()
                    return true
                }
                closeDrawers()
                return true
            }

            if (binding.drawerChannels.visibility == View.VISIBLE) {
                val focusInChannels = binding.rvDrawerChannels.hasFocus()
                val focusInFolders = binding.rvDrawerFolders.hasFocus()
                val focusInPreviewEpg = binding.rvPreviewDrawerEpg.hasFocus()

                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    if (focusInPreviewEpg) {
                        binding.panelDrawerPreviewEpg.visibility = View.GONE
                        binding.rvDrawerChannels.requestFocus()
                        return true
                    }
                    if (focusInChannels) {
                        binding.panelDrawerPreviewEpg.visibility = View.GONE
                        binding.panelDrawerFolders.visibility = View.VISIBLE
                        populateDrawerFolders()
                        binding.rvDrawerFolders.post {
                            binding.rvDrawerFolders.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                                ?: binding.rvDrawerFolders.requestFocus()
                        }
                        return true
                    }
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (focusInFolders) {
                        binding.rvDrawerChannels.requestFocus()
                        return true
                    }
                    if (focusInChannels) {
                        val targetCh = drawerFocusedChannel ?: currentChannel()
                        binding.panelDrawerFolders.visibility = View.GONE
                        binding.panelDrawerPreviewEpg.visibility = View.VISIBLE
                        loadPreviewDrawerEpgFor(targetCh)
                        binding.rvPreviewDrawerEpg.post {
                            binding.rvPreviewDrawerEpg.requestFocus()
                        }
                        return true
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        // Numeric channel selection (0..9)
        if (prefs.enableNumericChannelInput && keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            val digit = keyCode - KeyEvent.KEYCODE_0
            handleNumericDigit(digit)
            return true
        }

        // Dedicated TV remote channel buttons
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                switchChannelBy(+1)
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                switchChannelBy(-1)
                return true
            }
            KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV_DATA_SERVICE -> {
                openEpgDrawer()
                return true
            }
            KeyEvent.KEYCODE_INFO -> {
                setOsdVisible(!isOsdVisible)
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                showQuickRemoteMenu()
                return true
            }
            KeyEvent.KEYCODE_LAST_CHANNEL -> {
                switchToPreviousChannel()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                val playing = engine.togglePlayPause()
                showGesturePill(if (playing) "▶ Воспроизведение" else "⏸ Пауза")
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                performSmartSeek(-prefs.seekStepSeconds)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                performSmartSeek(+prefs.seekStepSeconds)
                return true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (isOsdVisible) {
                    setOsdVisible(false)
                    return true
                }
                if (prefs.doubleBackToExit) {
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs > 2000L) {
                        lastBackPressMs = now
                        Toast.makeText(this, "Нажмите «Назад» ещё раз для выхода из плеера", Toast.LENGTH_SHORT).show()
                        return true
                    }
                }
                finish()
                return true
            }
        }

        // When in Split-Screen EPG mode (Photo 9), let D-Pad navigate the right EPG list!
        if (isSplitEpgMode) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                setSplitEpgMode(false)
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // INTERACTIVE BOTTOM OSD (opened via the OK button):
        // - Progress bar focused: LEFT/RIGHT seeks ±step (from Settings, default 30s), DOWN -> buttons row
        // - Buttons row focused: LEFT/RIGHT moves across buttons (Pause, Menu, Info, Fav, Subtitles, Audio...), UP -> Progress bar!
        if (isOsdVisible && isOsdInteractive) {
            scheduleHideOsd()
            val progressFocused = binding.liveProgressRow.hasFocus() || binding.seekBarPlayer.hasFocus()
            if (progressFocused) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        performSmartSeek(-prefs.seekStepSeconds)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        performSmartSeek(+prefs.seekStepSeconds)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        binding.btnActionPlayPause.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        return true
                    }
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (binding.vodSeekContainer.visibility == View.VISIBLE) {
                    binding.seekBarPlayer.requestFocus()
                } else {
                    binding.liveProgressRow.requestFocus()
                }
                return true
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // OSD is hidden OR in brief non-interactive channel-zapping banner mode:
        // DPAD_UP / DPAD_DOWN ALWAYS switch channels immediately!
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            when (prefs.remoteUpDownAction) {
                "list" -> {
                    openChannelsDrawer()
                    return true
                }
                "volume" -> {
                    adjustSystemVolume(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) +1 else -1)
                    return true
                }
                "televizo" -> {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) setOsdVisible(true, interactive = true) else openChannelsDrawer()
                    return true
                }
                else -> {
                    // Default: UP = next channel (+1), DOWN = previous channel (-1) — works anytime!
                    switchChannelBy(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) +1 else -1)
                    return true
                }
            }
        }

        // OSD is hidden or banner-only -> apply customizable TV remote shortcuts!
        val isSeekableContent = isArchiveMode || currentChannel().contentType != ContentType.LIVE
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isSeekableContent) {
                    performSmartSeek(-prefs.seekStepSeconds)
                    return true
                }
                when (prefs.remoteLeftAction) {
                    "seek_back" -> performSmartSeek(-prefs.seekStepSeconds)
                    "prev_channel" -> switchToPreviousChannel()
                    "channel_prev" -> switchChannelBy(-1)
                    else -> openChannelsDrawer()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isSeekableContent) {
                    performSmartSeek(+prefs.seekStepSeconds)
                    return true
                }
                when (prefs.remoteRightAction) {
                    "seek_forward" -> performSmartSeek(+prefs.seekStepSeconds)
                    "info" -> setOsdVisible(true, interactive = true)
                    "channel_next" -> switchChannelBy(+1)
                    else -> openEpgDrawer()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                event.startTracking()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (!isAnyDrawerOpen() && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
            showQuickRemoteMenu()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isAnyDrawerOpen() && (!isOsdVisible || !isOsdInteractive) &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
            !event.isCanceled
        ) {
            when (prefs.remoteOkAction) {
                "list" -> openChannelsDrawer()
                "pause" -> {
                    val playing = engine.togglePlayPause()
                    updatePlayPauseButton(playing)
                    showGesturePill(if (playing) "▶ Воспроизведение" else "⏸ Пауза")
                }
                else -> {
                    // Open full interactive bottom menu with Pause focused + 10s inactivity auto-hide!
                    setOsdVisible(true, interactive = true)
                }
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun handleNumericDigit(digit: Int) {
        if (numericBuffer.length >= 4) numericBuffer.clear()
        numericBuffer.append(digit)
        val num = numericBuffer.toString().toIntOrNull() ?: return

        val matchedIdx = channels.indexOfFirst { it.number == num }
            .takeIf { it >= 0 }
            ?: if (num in 1..channels.size) num - 1 else -1

        binding.tvNumericDigits.text = numericBuffer.toString()
        binding.tvNumericChannelHint.text = if (matchedIdx >= 0) channels[matchedIdx].name else "Канал не найден"
        binding.numericInputBox.visibility = View.VISIBLE

        numericRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            binding.numericInputBox.visibility = View.GONE
            val targetNum = numericBuffer.toString().toIntOrNull()
            numericBuffer.clear()
            if (targetNum == 0) {
                switchToPreviousChannel()
            } else if (matchedIdx >= 0) {
                switchToChannelWithPinCheck(matchedIdx)
            }
        }
        numericRunnable = r
        handler.postDelayed(r, prefs.numericInputTimeoutMs.toLong())
    }

    private fun switchToPreviousChannel() {
        val prevId = prefs.previousChannelId
        if (prevId.isBlank()) {
            Toast.makeText(this, "Нет предыдущего канала", Toast.LENGTH_SHORT).show()
            return
        }
        val idx = channels.indexOfFirst { it.id == prevId }
        if (idx >= 0) {
            switchToChannelWithPinCheck(idx)
        }
    }

    private fun adjustSystemVolume(dir: Int) {
        val flag = AudioManager.FLAG_SHOW_UI
        audioManager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (dir > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            flag
        )
    }

    // ==================== QUICK DIALOGS IN PLAYER (PHOTOS 1–6) ====================
    private fun showTrackedDialog(builder: MaterialAlertDialogBuilder) {
        isPopupOpen = true
        handler.removeCallbacks(hideOsdRunnable)
        val dlg = builder.create()
        dlg.setOnDismissListener {
            isPopupOpen = false
            if (isOsdVisible) scheduleHideOsd()
        }
        dlg.show()
    }

    private fun decoderModeShortLabel(): String = when (prefs.hwAcceleration) {
        "prefer_hw", "full", "decoding" -> "Предпочитать аппаратное"
        "prefer_sw" -> "Предпочитать программное"
        "only_sw", "software" -> "Только программное"
        else -> "Авто (HW + FFmpeg звук)"
    }

    private fun showQuickRemoteMenu() {
        val ch = currentChannel()
        val favLabel = if (prefs.isFavorite(ch.id)) "♥ Убрать из Избранного" else "♡ Добавить в Избранное"
        val items = arrayOf(
            "🔍 Полный поиск",
            "📺 Список каналов",
            "📅 Программа передач (EPG)",
            "📐 Масштаб видео (${engine.getAspectRatio().label})",
            "🎞 Обработка аудио и видео (${decoderModeShortLabel()})",
            "⚡ Движок плеера (${engine.activeEngine.label})",
            "🎵 Аудиодорожки",
            "💬 Субтитры",
            "ⓘ Информация о потоке и описание",
            favLabel,
            "⏱ Скорость воспроизведения (VOD / Архив)",
            "💤 Таймер сна",
            "↗ Внешний плеер",
            "⚙ Настройки Е-Телевизёр"
        )
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(ch.name)
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> startActivity(Intent(this, SearchActivity::class.java))
                        1 -> openChannelsDrawer()
                        2 -> openEpgDrawer()
                        3 -> showAspectRatioDialog()
                        4 -> showDecoderProcessingDialog()
                        5 -> showEngineDialog()
                        6 -> showAudioTracksDialog()
                        7 -> showSubtitlesDialog()
                        8 -> showStreamInfoDialog()
                        9 -> {
                            val added = prefs.toggleFavorite(ch.id)
                            updateFavoriteButton(ch)
                            Toast.makeText(this, if (added) "В Избранном ♥" else "Удалено из Избранного", Toast.LENGTH_SHORT).show()
                        }
                        10 -> showSpeedDialog()
                        11 -> Dialogs.showSleepTimerDialog(this, 0) { setSleepTimer(it) }
                        12 -> DualPlayerEngine.openInExternalPlayer(this, ch.streamUrl, ch.name)
                        13 -> startActivity(Intent(this, SettingsActivity::class.java))
                    }
                }
        )
    }

    private fun showDecoderProcessingDialog() {
        val keys = listOf("auto", "prefer_hw", "prefer_sw", "only_sw")
        val labels = arrayOf(
            "Авто (HW видео + FFmpeg звук — Рекомендуется)",
            "Предпочитать аппаратное",
            "Предпочитать программное",
            "Только программное"
        )
        val curKey = when (prefs.hwAcceleration) {
            "full", "decoding" -> "prefer_hw"
            "software" -> "only_sw"
            else -> prefs.hwAcceleration
        }
        val selected = keys.indexOf(curKey).coerceAtLeast(0)
        val autoAudioLabel = if (prefs.autoAudioRecovery) "Автоподбор звука: ВКЛ" else "Автоподбор звука: ВЫКЛ"
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Обработка аудио и видео")
                .setSingleChoiceItems(labels, selected) { d, which ->
                    prefs.hwAcceleration = keys[which]
                    engine.recreateWithCurrentSettings()
                    showGesturePill("🎞 ${decoderModeShortLabel()}")
                    d.dismiss()
                }
                .setNeutralButton(autoAudioLabel) { _, _ ->
                    prefs.autoAudioRecovery = !prefs.autoAudioRecovery
                    Toast.makeText(
                        this,
                        if (prefs.autoAudioRecovery) "Автоподбор звука при тишине включён" else "Автоподбор звука выключен",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .setNegativeButton("Закрыть", null)
        )
    }

    private fun showStreamInfoDialog() {
        val ch = currentChannel()
        val nowNext = app.repository.getNowNextCached(ch)
        val cur = nowNext.current
        val nxt = nowNext.next
        val dp = resources.displayMetrics.density
        val theme = prefs.appTheme

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
            setBackgroundColor(theme.surfaceColor)
        }

        val titleText = when {
            isArchiveMode && archiveTitle.isNotBlank() -> archiveTitle
            cur != null -> cur.title
            else -> ch.name
        }
        container.addView(TextView(this).apply {
            text = titleText
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(theme.accentColor)
        })

        val timeMeta = when {
            cur != null -> "${ch.name} • ${DeviceModeHelper.formatTime(cur.startTimeMs)} — ${DeviceModeHelper.formatTime(cur.endTimeMs)}"
            else -> "${ch.name} • ${ch.group}"
        }
        container.addView(TextView(this).apply {
            text = timeMeta
            textSize = 14f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, (4 * dp).toInt(), 0, (12 * dp).toInt())
        })

        // Quality section (Photo 5)
        container.addView(TextView(this).apply {
            text = "Качество"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.white))
        })
        container.addView(TextView(this).apply {
            text = engine.lastStats.detailedQualityText()
            textSize = 15f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, (4 * dp).toInt(), 0, (14 * dp).toInt())
        })

        // Description section (Photo 5)
        container.addView(TextView(this).apply {
            text = "Описание"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.white))
        })
        val descText = when {
            !cur?.description.isNullOrBlank() -> cur!!.description
            ch.plot.isNotBlank() -> ch.plot
            else -> "Описание передачи отсутствует в телепрограмме (EPG) для этого канала."
        }
        container.addView(TextView(this).apply {
            text = descText
            textSize = 15f
            setLineSpacing(4 * dp, 1.0f)
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, (6 * dp).toInt(), 0, (10 * dp).toInt())
        })

        if (nxt != null) {
            container.addView(TextView(this).apply {
                text = "Далее в ${DeviceModeHelper.formatTime(nxt.startTimeMs)}: ${nxt.title}"
                textSize = 14f
                setTextColor(theme.accentColor)
                setPadding(0, (6 * dp).toInt(), 0, 0)
            })
        }

        val scroll = ScrollView(this).apply {
            isFocusable = true
            addView(container)
        }

        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setView(scroll)
                .setPositiveButton("Закрыть", null)
        )
    }

    private fun showAudioTracksDialog() {
        val tracks = engine.getAudioTracks()
        if (tracks.isEmpty()) {
            Toast.makeText(this, "Аудиодорожки не обнаружены или поток ещё загружается", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = tracks.map { it.label }.toTypedArray()
        val selected = tracks.indexOfFirst { it.isSelected }.coerceAtLeast(0)
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Аудиодорожки")
                .setSingleChoiceItems(labels, selected) { d, which ->
                    engine.selectAudioTrack(tracks[which])
                    showGesturePill("🎵 ${tracks[which].label}")
                    d.dismiss()
                }
                .setNegativeButton("Закрыть", null)
        )
    }

    private fun showSubtitlesDialog() {
        val tracks = engine.getSubtitleTracks()
        if (tracks.isEmpty()) {
            Toast.makeText(this, "Субтитры отсутствуют в потоке", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = tracks.map { it.label }.toTypedArray()
        val selected = tracks.indexOfFirst { it.isSelected }.coerceAtLeast(0)
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Субтитры")
                .setSingleChoiceItems(labels, selected) { d, which ->
                    engine.selectSubtitleTrack(tracks[which])
                    showGesturePill("💬 ${tracks[which].label}")
                    d.dismiss()
                }
                .setNegativeButton("Закрыть", null)
        )
    }

    private fun showAspectRatioDialog() {
        val modes = AspectRatioMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val selected = modes.indexOf(engine.getAspectRatio()).coerceAtLeast(0)
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Масштаб видео")
                .setSingleChoiceItems(labels, selected) { d, which ->
                    val mode = modes[which]
                    engine.applyAspectRatio(mode)
                    showGesturePill("📐 ${mode.label}")
                    d.dismiss()
                }
                .setNegativeButton("Отмена", null)
        )
    }

    private fun showEngineDialog() {
        val engines = PlayerEngineType.entries
        val labels = engines.map { it.label }.toTypedArray()
        val selected = engines.indexOf(engine.activeEngine).coerceAtLeast(0)
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Выбор движка плеера")
                .setSingleChoiceItems(labels, selected) { d, which ->
                    val chosen = engines[which]
                    engine.switchEngine(chosen)
                    showGesturePill("⚙ ${chosen.label}")
                    d.dismiss()
                }
                .setNegativeButton("Отмена", null)
        )
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = arrayOf("0.5x", "0.75x", "1.0x (Обычная)", "1.25x", "1.5x", "2.0x")
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Скорость воспроизведения")
                .setItems(labels) { _, which ->
                    engine.setPlaybackSpeed(speeds[which])
                    showGesturePill("⏱ ${labels[which]}")
                }
        )
    }

    private fun setSleepTimer(minutes: Int) {
        if (minutes <= 0) {
            sleepEndMs = 0L
            binding.tvSleepBadge.visibility = View.GONE
            Toast.makeText(this, "Таймер сна отключён", Toast.LENGTH_SHORT).show()
        } else {
            sleepEndMs = System.currentTimeMillis() + minutes * 60_000L
            binding.tvSleepBadge.visibility = View.VISIBLE
            binding.tvSleepBadge.text = "💤 ${minutes}м"
            Toast.makeText(this, "Таймер сна: $minutes мин", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkSleepTimer() {
        if (sleepEndMs <= 0L) return
        val leftMs = sleepEndMs - System.currentTimeMillis()
        if (leftMs <= 0L) {
            sleepEndMs = 0L
            Toast.makeText(this, "Таймер сна сработал — воспроизведение остановлено", Toast.LENGTH_LONG).show()
            finish()
        } else {
            val leftMin = ((leftMs + 59_999L) / 60_000L).toInt()
            binding.tvSleepBadge.visibility = View.VISIBLE
            binding.tvSleepBadge.text = "💤 ${leftMin}м"
        }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {
                Toast.makeText(this, "Режим PiP не поддерживается на устройстве", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ==================== DUAL PLAYER CALLBACKS ====================
    override fun onBuffering(isBuffering: Boolean) {
        binding.bufferingBox.visibility = if (isBuffering) View.VISIBLE else View.GONE
        binding.pbPlaybackRecovery.visibility = if (isBuffering) View.VISIBLE else View.GONE
        binding.btnRetryPlayback.visibility =
            if (isBuffering && recoveryMessage != null) View.VISIBLE else View.GONE
        if (isBuffering) {
            binding.tvBufferingStatus.text = recoveryMessage ?: "Буферизация (${engine.activeEngine.key})…"
        }
    }

    override fun onPlayingChanged(isPlaying: Boolean) {
        updatePlayPauseButton(isPlaying)
        if (isPlaying && recoveryMessage != null) {
            recoveryMessage = null
            onBuffering(false)
        }
    }

    override fun onPlaybackEnded() {
        if (isArchiveMode) {
            Toast.makeText(this, "Архивная передача завершена", Toast.LENGTH_SHORT).show()
            playChannelAt(currentIndex, null)
        } else if (currentChannel().contentType != ContentType.LIVE) {
            saveVodProgressIfNeeded()
        }
    }

    override fun onStreamStats(stats: StreamStats) {
        binding.tvPlayerStats.text = stats.summary()
    }

    override fun onError(message: String, willRetry: Boolean, switchedToLibVlc: Boolean) {
        recoveryMessage = if (switchedToLibVlc) "Переключение на LibVLC…" else message
        binding.bufferingBox.visibility = View.VISIBLE
        binding.pbPlaybackRecovery.visibility = if (willRetry) View.VISIBLE else View.GONE
        binding.tvBufferingStatus.text = if (willRetry) recoveryMessage else "Не удалось открыть поток\n$message"
        binding.btnRetryPlayback.visibility = View.VISIBLE
        if (!willRetry && !isAnyDrawerOpen() && !isPopupOpen && DeviceModeHelper.isTvMode(this, prefs)) {
            binding.btnRetryPlayback.requestFocus()
        }
    }

    override fun onEngineChanged(engine: PlayerEngineType) {
        binding.tvPlayerStats.text = engine.label
    }
}
