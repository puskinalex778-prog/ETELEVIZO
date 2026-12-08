package com.etelevizor.iptv.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.etelevizor.iptv.ETelevizorApp
import com.etelevizor.iptv.data.AppPreferences
import com.etelevizor.iptv.model.AspectRatioMode
import com.etelevizor.iptv.model.PlayerEngineType
import com.etelevizor.iptv.model.StreamStats
import com.etelevizor.iptv.model.TrackOption
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class PlaybackStream(val url: String, val userAgent: String, val referer: String)

interface DualPlayerListener {
    fun onBuffering(isBuffering: Boolean)
    fun onPlayingChanged(isPlaying: Boolean)
    fun onPlaybackEnded()
    fun onStreamStats(stats: StreamStats)
    fun onError(message: String, willRetry: Boolean, switchedToLibVlc: Boolean)
    fun onEngineChanged(engine: PlayerEngineType)
}

@OptIn(UnstableApi::class)
class DualPlayerEngine(
    private val context: Context,
    private val prefs: AppPreferences,
    private val exoPlayerView: PlayerView,
    private val vlcVideoLayout: VLCVideoLayout,
    private val listener: DualPlayerListener
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vlcReleaseExecutor = Executors.newSingleThreadExecutor()

    private var exoPlayer: ExoPlayer? = null
    private var exoConfiguredUa: String = ""
    private var exoConfiguredReferer: String = ""
    private var exoConfiguredHwMode: String = ""
    private var libVLC: LibVLC? = null
    private var vlcPlayer: MediaPlayer? = null

    var activeEngine: PlayerEngineType = prefs.playerEngine
        private set
    var lastStats: StreamStats = StreamStats()
        private set

    private var currentUrl: String = ""
    private var currentUserAgent: String = ""
    private var currentReferer: String = ""
    private var currentAspectRatio: AspectRatioMode = prefs.defaultAspectRatio
    private var currentSpeed: Float = 1.0f
    private var originalStream: PlaybackStream? = null
    private var preferredEngine: PlayerEngineType? = null
    private var liveBackups: (() -> List<PlaybackStream>)? = null
    private val attemptedUrls = mutableSetOf<String>()
    private var playbackRequested = false
    private var restartAfterPause = false
    private var lastLivePosition = 0L
    private var lastLiveProgressAt = 0L
    private var healthySince = 0L
    private var retryCount: Int = 0
    private var hasTriedFallback: Boolean = false
    private var hasTriedAudioTrackRescue: Boolean = false
    private var isReleased: Boolean = false

    private var retryRunnable: Runnable? = null
    private var audioWatchdogRunnable: Runnable? = null
    private val liveWatchdog = object : Runnable {
        override fun run() {
            if (isReleased || !playbackRequested || liveBackups == null || !prefs.autoReconnect) return
            val now = SystemClock.elapsedRealtime()
            val position = getCurrentPositionMs()
            val suppressed = activeEngine == PlayerEngineType.EXOPLAYER &&
                exoPlayer?.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
            if (suppressed || (isPlaying() && position != lastLivePosition)) {
                lastLiveProgressAt = now
                if (suppressed) {
                    healthySince = 0L
                } else {
                    if (healthySince == 0L) healthySince = now
                    if (now - healthySince >= 20_000L) retryCount = 0
                }
            } else if (now - lastLiveProgressAt >= 18_000L) {
                handlePlaybackFailure("Поток перестал отвечать")
                return
            } else {
                healthySince = 0L
            }
            lastLivePosition = position
            mainHandler.postDelayed(this, 2_000L)
        }
    }

    fun play(
        url: String,
        userAgent: String = "",
        referer: String = "",
        preferredEngine: PlayerEngineType? = null,
        resumeMs: Long = 0L,
        liveBackups: (() -> List<PlaybackStream>)? = null
    ) {
        cancelPendingRetry()
        val stream = PlaybackStream(url, userAgent, referer)
        originalStream = stream
        this.preferredEngine = preferredEngine
        this.liveBackups = liveBackups
        attemptedUrls.clear()
        selectStream(stream)
        playbackRequested = true
        restartAfterPause = false
        retryCount = 0
        hasTriedFallback = false
        hasTriedAudioTrackRescue = false
        lastStats = StreamStats(engineName = (preferredEngine ?: prefs.playerEngine).label)

        val engine = preferredEngine ?: prefs.playerEngine
        if (engine == PlayerEngineType.EXTERNAL) {
            openInExternalPlayer(context, url, "")
            return
        }

        // Automatically prefer LibVLC for protocols ExoPlayer cannot natively handle (udp://, rtmp://, mms://)
        val lower = url.lowercase()
        val chosen = if (engine == PlayerEngineType.EXOPLAYER &&
            (lower.startsWith("udp://") || lower.startsWith("rtp://") ||
                lower.startsWith("rtmp://") || lower.startsWith("mms://"))
        ) {
            hasTriedFallback = true
            PlayerEngineType.LIBVLC
        } else {
            engine
        }

        startWithEngine(chosen, resumeMs)
    }

    private fun selectStream(stream: PlaybackStream) {
        currentUrl = stream.url
        currentUserAgent = stream.userAgent.ifBlank { prefs.defaultUserAgent }
        currentReferer = stream.referer
        attemptedUrls.add(stream.url)
    }

    fun retryCurrent() {
        val stream = originalStream ?: return
        val position = if (liveBackups == null) getCurrentPositionMs() else 0L
        play(stream.url, stream.userAgent, stream.referer, preferredEngine, position, liveBackups)
    }

    fun switchEngine(engine: PlayerEngineType) {
        if (engine == PlayerEngineType.EXTERNAL) {
            openInExternalPlayer(context, currentUrl, "")
            return
        }
        val pos = getCurrentPositionMs()
        cancelPendingRetry()
        playbackRequested = true
        restartAfterPause = false
        retryCount = 0
        hasTriedAudioTrackRescue = false
        hasTriedFallback = (engine == PlayerEngineType.LIBVLC)
        startWithEngine(engine, if (isSeekable()) pos else 0L)
    }

    /** Rebuilds the active engine after changing Audio/Video decoding mode (Photo 2). */
    fun recreateWithCurrentSettings() {
        if (currentUrl.isBlank()) return
        val pos = if (isSeekable()) getCurrentPositionMs() else 0L
        cancelPendingRetry()
        stopExoInternal()
        stopVlcAsync()
        hasTriedAudioTrackRescue = false
        startWithEngine(activeEngine, pos)
    }

    private fun startWithEngine(engine: PlayerEngineType, resumeMs: Long) {
        if (isReleased || currentUrl.isBlank()) return
        activeEngine = engine
        listener.onEngineChanged(engine)
        listener.onBuffering(true)
        mainHandler.removeCallbacks(liveWatchdog)
        if (liveBackups != null && prefs.autoReconnect && engine != PlayerEngineType.EXTERNAL) {
            lastLivePosition = 0L
            lastLiveProgressAt = SystemClock.elapsedRealtime()
            healthySince = 0L
            mainHandler.postDelayed(liveWatchdog, 2_000L)
        }

        when (engine) {
            PlayerEngineType.EXOPLAYER -> {
                stopVlcAsync()
                startExoPlayer(resumeMs)
            }
            PlayerEngineType.LIBVLC -> {
                stopExoInternal()
                stopVlcAsync()
                startLibVlc(resumeMs)
            }
            PlayerEngineType.EXTERNAL -> {
                stopInternal()
                openInExternalPlayer(context, currentUrl, "")
            }
        }
    }

    // ==================== EXOPLAYER (MEDIA3) — REUSES SINGLE INSTANCE FOR FAST, CRASH-FREE ZAPPING ====================
    private fun startExoPlayer(resumeMs: Long) {
        vlcVideoLayout.visibility = View.GONE
        exoPlayerView.visibility = View.VISIBLE

        val hwMode = prefs.hwAcceleration
        val canReuse = exoPlayer != null &&
            exoConfiguredUa == currentUserAgent &&
            exoConfiguredReferer == currentReferer &&
            exoConfiguredHwMode == hwMode

        val player: ExoPlayer = if (canReuse) {
            exoPlayer!!.also {
                it.stop()
                it.clearMediaItems()
                // Reset any per-channel manual audio/text track overrides from previous channel
                it.trackSelectionParameters = it.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .build()
            }
        } else {
            stopExoInternal()
            val timeoutSec = prefs.connectionTimeoutSec.coerceIn(5, 60).toLong()
            val headers = HashMap<String, String>()
            headers["User-Agent"] = currentUserAgent
            if (currentReferer.isNotBlank()) headers["Referer"] = currentReferer

            // Share OkHttp connection & thread pool (prevents thread leaks on rapid zapping!)
            val client = ETelevizorApp.instance.httpClient.newBuilder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec * 2, TimeUnit.SECONDS)
                .build()

            val okFactory = OkHttpDataSource.Factory(client)
                .setUserAgent(currentUserAgent)
                .setDefaultRequestProperties(headers)

            val bufMs = prefs.networkBufferMs.coerceIn(500, 12000)
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    bufMs,
                    (bufMs * 3).coerceIn(10000, 20000),
                    (bufMs / 2).coerceAtLeast(500),
                    bufMs.coerceAtLeast(1000)
                )
                .setTargetBufferBytes(16 * 1024 * 1024) // 16 MB RAM cap for 1-2 GB TV boxes!
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()

            val renderersFactory = DefaultRenderersFactory(context).apply {
                setEnableDecoderFallback(true)
                // With Jellyfin media3-ffmpeg-decoder bundled, EXTENSION_RENDERER_MODE_PREFER uses FFmpeg
                // for audio (AC3, E-AC3, DTS, MP2, AAC...) while keeping fast HW MediaCodec for video!
                val extMode = when (hwMode) {
                    "prefer_hw", "full", "decoding" -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                }
                setExtensionRendererMode(extMode)

                // In "only_sw" / "software" mode, prefer software MediaCodec decoders for video as well
                if (hwMode == "only_sw" || hwMode == "software") {
                    setMediaCodecSelector(MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                        val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                        val sw = all.filter { it.softwareOnly }
                        if (sw.isNotEmpty()) sw else all
                    })
                } else if (hwMode == "prefer_sw") {
                    setMediaCodecSelector(MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                        val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                        all.sortedByDescending { it.softwareOnly }
                    })
                }
            }

            val created = ExoPlayer.Builder(context, renderersFactory)
                .setMediaSourceFactory(DefaultMediaSourceFactory(okFactory))
                .setLoadControl(loadControl)
                .build()

            // Preferred audio & subtitle language
            val trackParams = created.trackSelectionParameters.buildUpon()
            when (prefs.preferredAudioLang) {
                "ru" -> trackParams.setPreferredAudioLanguages("ru", "rus")
                "en" -> trackParams.setPreferredAudioLanguages("en", "eng")
            }
            when (prefs.preferredSubtitleLang) {
                "off" -> trackParams.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                "ru" -> {
                    trackParams.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    trackParams.setPreferredTextLanguages("ru", "rus")
                }
                "en" -> {
                    trackParams.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    trackParams.setPreferredTextLanguages("en", "eng")
                }
            }
            created.trackSelectionParameters = trackParams.build()

            created.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (isReleased || exoPlayer !== created) return
                    when (playbackState) {
                        Player.STATE_BUFFERING -> listener.onBuffering(true)
                        Player.STATE_READY -> {
                            if (liveBackups == null) retryCount = 0
                            listener.onBuffering(false)
                            emitExoStats(created)
                            scheduleAudioHealthCheck(created)
                        }
                        Player.STATE_ENDED -> {
                            listener.onBuffering(false)
                            handleEndOfStream()
                        }
                        else -> Unit
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isReleased && exoPlayer === created) listener.onPlayingChanged(isPlaying)
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (!isReleased && exoPlayer === created) emitExoStats(created)
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (!isReleased && exoPlayer === created) {
                        emitExoStats(created)
                        scheduleAudioHealthCheck(created)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!isReleased && exoPlayer === created) {
                        handlePlaybackFailure(error.localizedMessage ?: "Ошибка потока ExoPlayer")
                    }
                }
            })

            exoPlayer = created
            exoConfiguredUa = currentUserAgent
            exoConfiguredReferer = currentReferer
            exoConfiguredHwMode = hwMode
            exoPlayerView.player = created
            created
        }

        applyAspectRatio(currentAspectRatio)

        try {
            val mediaItem = MediaItem.fromUri(Uri.parse(currentUrl))
            player.setMediaItem(mediaItem)
            player.prepare()
            if (resumeMs > 0L) player.seekTo(resumeMs)
            if (currentSpeed != 1.0f) player.playbackParameters = PlaybackParameters(currentSpeed)
            player.playWhenReady = true
        } catch (t: Throwable) {
            handlePlaybackFailure(t.localizedMessage ?: "Ошибка запуска потока")
        }
    }

    /**
     * Automatic Silent-Stream Protection:
     * If a channel has audio tracks in the container, checks whether ExoPlayer actually decoded one.
     * 1) If an alternate supported audio track exists (e.g. Stereo AAC alongside unsupported 5.1 AC3), switches to it.
     * 2) If NO audio track is decoded by ExoPlayer after 1.5s, seamlessly switches the stream to LibVLC!
     */
    private fun scheduleAudioHealthCheck(player: ExoPlayer) {
        if (!prefs.autoAudioRecovery || isReleased || activeEngine != PlayerEngineType.EXOPLAYER) return
        audioWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (isReleased || exoPlayer !== player || activeEngine != PlayerEngineType.EXOPLAYER) return@Runnable
            if (player.playbackState != Player.STATE_READY) return@Runnable

            val groups = player.currentTracks.groups
            var totalAudioTracks = 0
            var hasSelectedSupportedAudio = false
            var bestFallbackGroup = -1
            var bestFallbackTrack = -1
            var bestFallbackScore = -1

            for (gIdx in 0 until groups.size) {
                val g = groups[gIdx]
                if (g.type != C.TRACK_TYPE_AUDIO) continue
                for (tIdx in 0 until g.length) {
                    totalAudioTracks++
                    val supported = g.isTrackSupported(tIdx)
                    if (g.isTrackSelected(tIdx) && supported) {
                        hasSelectedSupportedAudio = true
                    }
                    if (supported) {
                        val fmt = g.getTrackFormat(tIdx)
                        var score = 10
                        val lang = fmt.language.orEmpty().lowercase()
                        if (lang.startsWith("ru")) score += 50
                        if (fmt.channelCount == 2) score += 20 // Stereo is most compatible on TV boxes
                        if (score > bestFallbackScore) {
                            bestFallbackScore = score
                            bestFallbackGroup = gIdx
                            bestFallbackTrack = tIdx
                        }
                    }
                }
            }

            if (totalAudioTracks == 0) return@Runnable

            // Case 1: Stream has a supported audio track (e.g. Stereo) that wasn't auto-selected -> select it!
            if ((!hasSelectedSupportedAudio || player.audioFormat == null) &&
                bestFallbackGroup >= 0 && !hasTriedAudioTrackRescue
            ) {
                hasTriedAudioTrackRescue = true
                val g = groups[bestFallbackGroup]
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, bestFallbackTrack))
                    .build()
                scheduleAudioHealthCheck(player)
                return@Runnable
            }

            // Case 2: Stream has audio tracks, but ExoPlayer STILL has no decoded audio -> auto-fallback to LibVLC!
            if (player.audioFormat == null && prefs.autoFallbackToLibVlc && !hasTriedFallback) {
                hasTriedFallback = true
                val pos = if (isSeekable()) getCurrentPositionMs() else 0L
                listener.onError("Автоподбор аудиокодека → LibVLC", willRetry = true, switchedToLibVlc = true)
                startWithEngine(PlayerEngineType.LIBVLC, pos)
            }
        }
        audioWatchdogRunnable = r
        mainHandler.postDelayed(r, 1500L)
    }

    private fun emitExoStats(player: ExoPlayer) {
        val vf = player.videoFormat
        val af = player.audioFormat
        var vCount = 0
        var aCount = 0
        var sCount = 0
        for (g in player.currentTracks.groups) {
            when (g.type) {
                C.TRACK_TYPE_VIDEO -> vCount += g.length
                C.TRACK_TYPE_AUDIO -> aCount += g.length
                C.TRACK_TYPE_TEXT -> sCount += g.length
            }
        }
        val audioSummary = if (af != null) {
            formatAudioFormatSummary(af.language, af.channelCount, af.bitrate, af.sampleMimeType ?: af.codecs.orEmpty())
        } else ""

        val stats = StreamStats(
            width = vf?.width ?: player.videoSize.width,
            height = vf?.height ?: player.videoSize.height,
            videoCodec = simplifyCodec(vf?.sampleMimeType ?: vf?.codecs.orEmpty()),
            audioCodec = simplifyCodec(af?.sampleMimeType ?: af?.codecs.orEmpty()),
            fps = vf?.frameRate?.takeIf { it > 0f } ?: 0f,
            engineName = "ExoPlayer",
            videoBitrateBps = vf?.bitrate?.takeIf { it > 0 } ?: 0,
            audioSummary = audioSummary,
            videoTrackCount = vCount,
            audioTrackCount = aCount,
            subtitleTrackCount = sCount
        )
        lastStats = stats
        listener.onStreamStats(stats)
    }

    // ==================== LIBVLC ====================
    private fun startLibVlc(resumeMs: Long) {
        exoPlayerView.visibility = View.GONE
        vlcVideoLayout.visibility = View.VISIBLE

        val args = arrayListOf(
            "--network-caching=${prefs.networkBufferMs.coerceIn(500, 12000)}",
            "--live-caching=${prefs.networkBufferMs.coerceIn(500, 12000)}",
            "--http-reconnect",
            "--avcodec-threads=2",
            "--http-user-agent=$currentUserAgent"
        )
        if (prefs.deinterlace) {
            args.add("--deinterlace=1")
            args.add("--deinterlace-mode=blend")
        }
        if (prefs.audioPassthrough) {
            args.add("--audio-resampler=soxr")
        }
        if (prefs.hwAcceleration == "software" || prefs.hwAcceleration == "only_sw") {
            args.add("--avcodec-hw=none")
        }

        try {
            val vlc = LibVLC(context, args)
            val mp = MediaPlayer(vlc)
            mp.attachViews(vlcVideoLayout, null, true, false)

            mp.setEventListener { event ->
                mainHandler.post {
                    if (isReleased || vlcPlayer !== mp) return@post
                    when (event.type) {
                        MediaPlayer.Event.Buffering -> {
                            listener.onBuffering(event.buffering < 99.5f)
                        }
                        MediaPlayer.Event.Playing -> {
                            if (liveBackups == null) retryCount = 0
                            listener.onBuffering(false)
                            listener.onPlayingChanged(true)
                            if (prefs.softwareVolumeBoost > 100) {
                                mp.setVolume(prefs.softwareVolumeBoost)
                            }
                            emitVlcStats(mp)
                        }
                        MediaPlayer.Event.Paused -> {
                            listener.onPlayingChanged(false)
                        }
                        MediaPlayer.Event.EndReached -> {
                            listener.onBuffering(false)
                            handleEndOfStream()
                        }
                        MediaPlayer.Event.EncounteredError -> {
                            handlePlaybackFailure("Ошибка воспроизведения LibVLC")
                        }
                        MediaPlayer.Event.Vout -> {
                            emitVlcStats(mp)
                        }
                    }
                }
            }

            val media = Media(vlc, Uri.parse(currentUrl)).apply {
                when (prefs.hwAcceleration) {
                    "software", "only_sw" -> setHWDecoderEnabled(false, false)
                    "prefer_sw", "decoding" -> setHWDecoderEnabled(true, false)
                    else -> setHWDecoderEnabled(true, true)
                }
                addOption(":network-caching=${prefs.networkBufferMs.coerceIn(500, 12000)}")
                addOption(":http-user-agent=$currentUserAgent")
                if (currentReferer.isNotBlank()) {
                    addOption(":http-referrer=$currentReferer")
                }
                if (resumeMs > 1000L) {
                    addOption(":start-time=${resumeMs / 1000L}")
                }
            }

            libVLC = vlc
            vlcPlayer = mp
            mp.media = media
            media.release()
            applyAspectRatio(currentAspectRatio)
            mp.rate = currentSpeed
            mp.play()
        } catch (t: Throwable) {
            handlePlaybackFailure(t.localizedMessage ?: "Ошибка запуска LibVLC")
        }
    }

    private fun emitVlcStats(mp: MediaPlayer) {
        val vTrack = mp.currentVideoTrack
        val aTracks = mp.audioTracks?.filter { it.id != -1 }.orEmpty()
        val sTracks = mp.spuTracks?.filter { it.id != -1 }.orEmpty()
        val curAudio = aTracks.firstOrNull { it.id == mp.audioTrack }?.name.orEmpty()
        val stats = StreamStats(
            width = vTrack?.width ?: 0,
            height = vTrack?.height ?: 0,
            videoCodec = vTrack?.codec.orEmpty().uppercase(),
            audioCodec = if (curAudio.isNotBlank()) "LibVLC" else "",
            fps = if (vTrack != null && vTrack.frameRateDen > 0) {
                vTrack.frameRateNum.toFloat() / vTrack.frameRateDen.toFloat()
            } else 0f,
            engineName = "LibVLC",
            videoBitrateBps = vTrack?.bitrate?.takeIf { it > 0 } ?: 0,
            audioSummary = curAudio.ifBlank { "LibVLC Аудио" },
            videoTrackCount = mp.videoTracks?.count { it.id != -1 } ?: if (vTrack != null) 1 else 0,
            audioTrackCount = aTracks.size,
            subtitleTrackCount = sTracks.size
        )
        lastStats = stats
        listener.onStreamStats(stats)
    }

    // ==================== ERROR HANDLING, FALLBACK & AUTO-RECONNECT ====================
    private fun handleEndOfStream() {
        if (liveBackups != null && prefs.autoReconnect) {
            handlePlaybackFailure("Прямой эфир прервался")
        } else {
            listener.onPlaybackEnded()
        }
    }

    private fun handlePlaybackFailure(message: String) {
        if (isReleased || retryRunnable != null || !playbackRequested) return
        mainHandler.removeCallbacks(liveWatchdog)
        val resume = if (liveBackups == null) getCurrentPositionMs() else 0L
        listener.onBuffering(false)

        // 1. Try automatic fallback from ExoPlayer -> LibVLC
        if (activeEngine == PlayerEngineType.EXOPLAYER && prefs.autoFallbackToLibVlc && !hasTriedFallback) {
            hasTriedFallback = true
            listener.onError(message, willRetry = true, switchedToLibVlc = true)
            startWithEngine(PlayerEngineType.LIBVLC, resume)
            return
        }

        // Retry once on a URL before trying another copy of the same live channel.
        val backup = if (prefs.autoReconnect && retryCount > 0 && attemptedUrls.size < 4) {
            liveBackups?.invoke()?.firstOrNull { it.url !in attemptedUrls }
        } else null
        if (backup != null) {
            selectStream(backup)
            retryCount = 0
            listener.onError("Подключаю резервный поток…", willRetry = true, switchedToLibVlc = false)
            scheduleRetry(0L)
            return
        }
        if (prefs.autoReconnect && retryCount < prefs.reconnectAttempts) {
            retryCount++
            listener.onError(
                "Переподключение $retryCount/${prefs.reconnectAttempts}: $message",
                willRetry = true,
                switchedToLibVlc = false
            )
            scheduleRetry(resume)
        } else {
            playbackRequested = false
            restartAfterPause = true
            if (liveBackups != null) stopInternal()
            listener.onError(message, willRetry = false, switchedToLibVlc = false)
        }
    }

    private fun scheduleRetry(resume: Long) {
        cancelPendingRetry()
        val runnable = Runnable {
            retryRunnable = null
            if (!isReleased && playbackRequested) startWithEngine(activeEngine, resume)
        }
        retryRunnable = runnable
        mainHandler.postDelayed(runnable, prefs.reconnectDelaySec * 1000L)
    }

    private fun cancelPendingRetry() {
        mainHandler.removeCallbacks(liveWatchdog)
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
        audioWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        audioWatchdogRunnable = null
    }

    // ==================== PLAYBACK CONTROLS ====================
    fun togglePlayPause(): Boolean {
        if (playbackRequested && (liveBackups != null || retryRunnable != null)) {
            pause()
            listener.onBuffering(false)
            return false
        }
        if (restartAfterPause) {
            retryCurrent()
            return true
        }
        val playing = when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> {
                val p = exoPlayer ?: return false
                if (p.isPlaying) {
                    p.pause(); false
                } else {
                    p.play(); true
                }
            }
            PlayerEngineType.LIBVLC -> {
                val p = vlcPlayer ?: return false
                if (p.isPlaying) {
                    p.pause(); false
                } else {
                    p.play(); true
                }
            }
            PlayerEngineType.EXTERNAL -> false
        }
        playbackRequested = playing
        if (playing && liveBackups != null && prefs.autoReconnect) {
            lastLivePosition = getCurrentPositionMs()
            lastLiveProgressAt = SystemClock.elapsedRealtime()
            healthySince = 0L
            mainHandler.removeCallbacks(liveWatchdog)
            mainHandler.postDelayed(liveWatchdog, 2_000L)
        }
        return playing
    }

    fun isPlaying(): Boolean = when (activeEngine) {
        PlayerEngineType.EXOPLAYER -> exoPlayer?.isPlaying == true
        PlayerEngineType.LIBVLC -> vlcPlayer?.isPlaying == true
        PlayerEngineType.EXTERNAL -> false
    }

    fun getCurrentPositionMs(): Long = when (activeEngine) {
        PlayerEngineType.EXOPLAYER -> exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        PlayerEngineType.LIBVLC -> vlcPlayer?.time?.coerceAtLeast(0L) ?: 0L
        PlayerEngineType.EXTERNAL -> 0L
    }

    fun getDurationMs(): Long = when (activeEngine) {
        PlayerEngineType.EXOPLAYER -> exoPlayer?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        PlayerEngineType.LIBVLC -> vlcPlayer?.length?.takeIf { it > 0L } ?: 0L
        PlayerEngineType.EXTERNAL -> 0L
    }

    fun isSeekable(): Boolean {
        val dur = getDurationMs()
        if (dur <= 0L) return false
        return when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> exoPlayer?.isCurrentMediaItemSeekable == true
            PlayerEngineType.LIBVLC -> vlcPlayer?.isSeekable == true
            PlayerEngineType.EXTERNAL -> false
        }
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> exoPlayer?.seekTo(target)
            PlayerEngineType.LIBVLC -> vlcPlayer?.setTime(target, false)
            PlayerEngineType.EXTERNAL -> Unit
        }
    }

    fun seekBy(deltaMs: Long) {
        val dur = getDurationMs()
        val target = (getCurrentPositionMs() + deltaMs).let {
            if (dur > 0L) it.coerceIn(0L, dur) else it.coerceAtLeast(0L)
        }
        seekTo(target)
    }

    fun setPlaybackSpeed(speed: Float) {
        currentSpeed = speed
        when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> exoPlayer?.playbackParameters = PlaybackParameters(speed)
            PlayerEngineType.LIBVLC -> vlcPlayer?.rate = speed
            PlayerEngineType.EXTERNAL -> Unit
        }
    }

    fun setVlcSoftwareVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 200)
        vlcPlayer?.setVolume(clamped)
    }

    fun applyAspectRatio(mode: AspectRatioMode) {
        currentAspectRatio = mode
        // ExoPlayer
        when (mode) {
            AspectRatioMode.FIT -> exoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            AspectRatioMode.FILL -> exoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            AspectRatioMode.ZOOM -> exoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectRatioMode.RATIO_16_9 -> exoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            AspectRatioMode.RATIO_4_3 -> exoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
            else -> exoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        // LibVLC
        vlcPlayer?.let { mp ->
            mp.videoScale = when (mode) {
                AspectRatioMode.FIT -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
                AspectRatioMode.FILL -> MediaPlayer.ScaleType.SURFACE_FILL
                AspectRatioMode.ZOOM -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                AspectRatioMode.RATIO_16_9 -> MediaPlayer.ScaleType.SURFACE_16_9
                AspectRatioMode.RATIO_4_3 -> MediaPlayer.ScaleType.SURFACE_4_3
                AspectRatioMode.RATIO_16_10 -> MediaPlayer.ScaleType.SURFACE_16_9
                AspectRatioMode.RATIO_21_9 -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                AspectRatioMode.ORIGINAL -> MediaPlayer.ScaleType.SURFACE_ORIGINAL
            }
        }
    }

    fun getAspectRatio(): AspectRatioMode = currentAspectRatio

    // ==================== AUDIO & SUBTITLE TRACKS ====================
    fun getAudioTracks(): List<TrackOption> {
        return when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> getExoTracks(C.TRACK_TYPE_AUDIO)
            PlayerEngineType.LIBVLC -> {
                val mp = vlcPlayer ?: return emptyList()
                val current = mp.audioTrack
                mp.audioTracks?.map { t ->
                    TrackOption(
                        id = "vlc_a_${t.id}",
                        label = t.name ?: "Дорожка ${t.id}",
                        isSelected = t.id == current,
                        vlcTrackId = t.id
                    )
                } ?: emptyList()
            }
            PlayerEngineType.EXTERNAL -> emptyList()
        }
    }

    fun selectAudioTrack(option: TrackOption) {
        when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> selectExoTrack(C.TRACK_TYPE_AUDIO, option)
            PlayerEngineType.LIBVLC -> vlcPlayer?.setAudioTrack(option.vlcTrackId)
            PlayerEngineType.EXTERNAL -> Unit
        }
    }

    fun getSubtitleTracks(): List<TrackOption> {
        val list = mutableListOf<TrackOption>()
        when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> {
                val p = exoPlayer ?: return emptyList()
                val disabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                val exoSubs = getExoTracks(C.TRACK_TYPE_TEXT)
                val anySelected = !disabled && exoSubs.any { it.isSelected }
                list.add(
                    TrackOption(
                        id = "off",
                        label = "Выключить",
                        isSelected = disabled || !anySelected,
                        groupIndex = -1,
                        trackIndex = -1
                    )
                )
                list.add(
                    TrackOption(
                        id = "cc_auto",
                        label = "Закрытые титры (если доступны)",
                        isSelected = !disabled && exoSubs.isEmpty(),
                        groupIndex = -1,
                        trackIndex = -1
                    )
                )
                list.addAll(exoSubs)
            }
            PlayerEngineType.LIBVLC -> {
                val mp = vlcPlayer ?: return emptyList()
                val current = mp.spuTrack
                val raw = mp.spuTracks
                if (raw.isNullOrEmpty()) {
                    list.add(TrackOption(id = "vlc_s_-1", label = "Выключить", isSelected = true, vlcTrackId = -1))
                } else {
                    raw.forEach { t ->
                        list.add(
                            TrackOption(
                                id = "vlc_s_${t.id}",
                                label = if (t.id == -1) "Выключить" else (t.name ?: "Субтитры ${t.id}"),
                                isSelected = t.id == current,
                                vlcTrackId = t.id
                            )
                        )
                    }
                }
            }
            PlayerEngineType.EXTERNAL -> Unit
        }
        return list
    }

    fun selectSubtitleTrack(option: TrackOption) {
        when (activeEngine) {
            PlayerEngineType.EXOPLAYER -> {
                val p = exoPlayer ?: return
                if (option.id == "off") {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .build()
                } else if (option.id == "cc_auto") {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .build()
                } else {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .build()
                    selectExoTrack(C.TRACK_TYPE_TEXT, option)
                }
            }
            PlayerEngineType.LIBVLC -> vlcPlayer?.setSpuTrack(option.vlcTrackId)
            PlayerEngineType.EXTERNAL -> Unit
        }
    }

    private fun getExoTracks(trackType: Int): List<TrackOption> {
        val p = exoPlayer ?: return emptyList()
        val result = mutableListOf<TrackOption>()
        val groups = p.currentTracks.groups
        for (gIdx in 0 until groups.size) {
            val group = groups[gIdx]
            if (group.type != trackType) continue
            for (tIdx in 0 until group.length) {
                val fmt = group.getTrackFormat(tIdx)
                val lang = fmt.language.orEmpty()
                val label = if (trackType == C.TRACK_TYPE_AUDIO) {
                    formatAudioFormatSummary(
                        lang = lang,
                        channels = fmt.channelCount,
                        bitrateBps = fmt.bitrate,
                        mime = fmt.sampleMimeType ?: fmt.codecs.orEmpty(),
                        customLabel = fmt.label
                    ).ifBlank { "Аудиодорожка ${result.size + 1}" }
                } else {
                    val parts = mutableListOf<String>()
                    val langNice = formatLanguageName(lang)
                    if (langNice.isNotBlank()) parts.add(langNice)
                    if (!fmt.label.isNullOrBlank() && !fmt.label.equals(langNice, ignoreCase = true)) {
                        parts.add(fmt.label!!)
                    }
                    parts.distinct().joinToString(" • ").ifBlank { "Субтитры ${result.size + 1}" }
                }

                result.add(
                    TrackOption(
                        id = "exo_${gIdx}_$tIdx",
                        label = label,
                        language = lang,
                        isSelected = group.isTrackSelected(tIdx),
                        groupIndex = gIdx,
                        trackIndex = tIdx
                    )
                )
            }
        }
        return result
    }

    private fun formatAudioFormatSummary(
        lang: String?,
        channels: Int,
        bitrateBps: Int,
        mime: String,
        customLabel: String? = null
    ): String {
        val parts = mutableListOf<String>()
        val langName = formatLanguageName(lang.orEmpty())
        if (langName.isNotBlank()) {
            parts.add(langName)
        } else if (!customLabel.isNullOrBlank()) {
            parts.add(customLabel)
        }
        val chLabel = when {
            channels >= 8 -> "Объёмный звук 7.1"
            channels >= 6 -> "Система объёмного звука 5.1"
            channels == 2 -> "Стерео"
            channels == 1 -> "Моно"
            channels > 0 -> "${channels}ch"
            else -> ""
        }
        if (chLabel.isNotBlank()) parts.add(chLabel)
        if (bitrateBps > 0) {
            val mbps = bitrateBps / 1_000_000.0
            if (mbps >= 0.1) {
                parts.add(String.format("%.2f Мбит/сек", mbps))
            } else {
                parts.add("${bitrateBps / 1000} Кбит/сек")
            }
        }
        val codec = simplifyCodec(mime)
        val mainStr = parts.joinToString(", ")
        return if (codec.isNotBlank() && mainStr.isNotBlank()) "$mainStr ($codec)" else (mainStr.ifBlank { codec })
    }

    private fun formatLanguageName(code: String): String {
        return when (code.trim().lowercase()) {
            "ru", "rus" -> "Русский"
            "en", "eng" -> "Английский"
            "uk", "ukr" -> "Украинский"
            "be", "bel" -> "Белорусский"
            "kk", "kaz" -> "Казахский"
            "de", "deu", "ger" -> "Немецкий"
            "fr", "fra", "fre" -> "Французский"
            "es", "spa" -> "Испанский"
            "it", "ita" -> "Итальянский"
            "tr", "tur" -> "Турецкий"
            "pl", "pol" -> "Польский"
            "pt", "por" -> "Португальский"
            "ja", "jpn" -> "Японский"
            "ko", "kor" -> "Корейский"
            "zh", "zho", "chi" -> "Китайский"
            "und", "" -> ""
            else -> code.uppercase()
        }
    }

    private fun selectExoTrack(trackType: Int, option: TrackOption) {
        val p = exoPlayer ?: return
        val groups = p.currentTracks.groups
        if (option.groupIndex !in 0 until groups.size) return
        val group = groups[option.groupIndex]
        val override = TrackSelectionOverride(group.mediaTrackGroup, option.trackIndex)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(trackType, false)
            .setOverrideForType(override)
            .build()
    }

    private fun simplifyCodec(mime: String): String {
        val m = mime.lowercase()
        return when {
            m.contains("hevc") || m.contains("h265") -> "HEVC"
            m.contains("avc") || m.contains("h264") -> "H264"
            m.contains("vp9") -> "VP9"
            m.contains("av01") || m.contains("av1") -> "AV1"
            m.contains("mpeg2") -> "MPEG2"
            m.contains("eac3") -> "EAC3"
            m.contains("ac3") -> "AC3"
            m.contains("aac") || m.contains("mp4a") -> "AAC"
            m.contains("dts") -> "DTS"
            m.contains("opus") -> "OPUS"
            m.contains("mpeg") -> "MP2/MP3"
            else -> ""
        }
    }

    fun pause() {
        restartAfterPause = restartAfterPause || retryRunnable != null
        playbackRequested = false
        cancelPendingRetry()
        exoPlayer?.pause()
        vlcPlayer?.pause()
    }

    private fun stopExoInternal() {
        exoPlayer?.let {
            try {
                exoPlayerView.player = null
                it.stop()
                it.release()
            } catch (_: Throwable) {
            }
        }
        exoPlayer = null
        exoConfiguredUa = ""
        exoConfiguredReferer = ""
        exoConfiguredHwMode = ""
    }

    /**
     * Detaches VLC views on Main Thread, then releases native MediaPlayer/LibVLC on a background thread
     * so stuck network streams NEVER block the UI thread or trigger Android TV box watchdog reboots!
     */
    private fun stopVlcAsync() {
        val oldMp = vlcPlayer
        val oldVlc = libVLC
        vlcPlayer = null
        libVLC = null

        if (oldMp != null) {
            try {
                oldMp.setEventListener(null)
                oldMp.detachViews()
            } catch (_: Throwable) {
            }
        }

        if (oldMp != null || oldVlc != null) {
            vlcReleaseExecutor.execute {
                try { oldMp?.stop() } catch (_: Throwable) {}
                try { oldMp?.release() } catch (_: Throwable) {}
                try { oldVlc?.release() } catch (_: Throwable) {}
            }
        }
    }

    private fun stopInternal() {
        stopExoInternal()
        stopVlcAsync()
    }

    fun release() {
        isReleased = true
        cancelPendingRetry()
        stopInternal()
    }

    companion object {
        fun openInExternalPlayer(context: Context, url: String, title: String) {
            if (url.isBlank()) return
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(url), "video/*")
                putExtra("title", title)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(Intent.createChooser(intent, "Открыть в внешнем плеере"))
            } catch (_: Exception) {
                // No external player installed
            }
        }
    }
}
