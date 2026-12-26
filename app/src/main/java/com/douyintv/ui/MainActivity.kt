package com.douyintv.ui

import android.content.Intent
import android.animation.ValueAnimator
import android.graphics.Color
import android.util.TypedValue
import android.view.animation.DecelerateInterpolator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import coil.load
import coil.request.ImageRequest
import com.douyintv.BuildConfig
import com.douyintv.DtvApp
import com.douyintv.R
import com.douyintv.api.DouyinApi
import com.douyintv.data.AppUpdater
import com.douyintv.api.DouyinApiCore
import com.douyintv.api.DouyinWebEngine
import com.douyintv.data.DtvPrefs
import com.douyintv.data.FeedReturnStack
import com.douyintv.data.SessionFeedBridge
import com.douyintv.databinding.ActivityMainBinding
import com.douyintv.model.AwemeItem
import com.douyintv.model.AwemeType
import com.douyintv.model.ChannelTab
import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.FormatUtils
import com.douyintv.player.EndAction
import com.douyintv.player.FeedKeyRouter
import com.douyintv.player.KeyAction
import com.douyintv.player.PlaybackPolicy
import com.douyintv.player.PlayerPool
import com.douyintv.player.UiLayer
import com.douyintv.player.VideoPreloadCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var webEngine: DouyinWebEngine
    private lateinit var playerPool: PlayerPool
    private val player: ExoPlayer get() = playerPool.activePlayer
    private lateinit var navAdapter: NavDrawerAdapter
    private lateinit var commentAdapter: CommentAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val feedItems = mutableListOf<AwemeItem>()
    private var currentIndex: Int = -1
    private var currentTab: ChannelTab = ChannelTab.RECOMMEND
    private var currentSlideIndex: Int = 0
    private var currentLiveQualityIdx: Int = 0
    private var liveReconnectAttempts: Int = 0
    private var currentCursor: Long = 0L
    private var isLoadingMore: Boolean = false
    private var isCustomPlaylist: Boolean = false
    private var activeLayer: UiLayer = UiLayer.FEED
    private var lastBackPressMs: Long = 0L
    // 0 = off, 30 = 30m, 60 = 60m, -1 = after current video
    private var sleepTimerMode: Int = 0
    private var okLongPressHandled: Boolean = false
    private var audioFadeAnimator: ValueAnimator? = null
    private var pendingAudioFadeIn: Boolean = false
    private val feedReturnStack = FeedReturnStack()
    private var currentVideoUrlIndex: Int = 0
    private val detailRefreshedIds = hashSetOf<String>()
    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekDeltaSec: Int = 0
    private var imageAutoPlayPaused: Boolean = false
    private var qrLoginJob: Job? = null
    private var deferredSideJob: Job? = null
    private var pendingReleaseInfo: AppUpdater.ReleaseInfo? = null
    private var isUpdatingApp: Boolean = false
    private var lastUpdateCheckMs: Long = 0L
    private var commentAwemeId: String = ""
    private var commentCursor: Long = 0L
    private var commentHasMore: Boolean = false
    private var isLoadingMoreComments: Boolean = false
    private var webCursorX: Float = 640f
    private var webCursorY: Float = 360f

    private val deferredPreloadRunnable = Runnable {
        if (currentIndex in feedItems.indices) {
            preloadNextItem(currentIndex)
        }
    }

    private val commitSeekRunnable = Runnable {
        commitPendingSeek()
    }

    private val imageAutoSlideRunnable = object : Runnable {
        override fun run() {
            val item = currentItem() ?: return
            if (item.type != AwemeType.IMAGE_POST || imageAutoPlayPaused || activeLayer != UiLayer.FEED) return
            if (item.images.size > 1) {
                currentSlideIndex = (currentSlideIndex + 1) % item.images.size
                showCurrentImageSlide(item)
                mainHandler.postDelayed(this, PlaybackPolicy.IMAGE_AUTO_SLIDE_MS)
            }
        }
    }

    private val hideQuickLikeRunnable = Runnable {
        binding.ivQuickLikeHeart.visibility = View.GONE
    }

    private val sleepTimerRunnable = Runnable {
        Toast.makeText(this, "定时休眠时间到，DTV 已自动退出", Toast.LENGTH_LONG).show()
        finish()
    }

    private val hideHudRunnable = Runnable {
        if (activeLayer == UiLayer.FEED &&
            DtvApp.instance.prefs.autoHideHud &&
            !DtvApp.instance.prefs.clearScreenMode &&
            player.isPlaying
        ) {
            setHudVisible(false)
        }
    }

    private val hideSeekHudRunnable = Runnable {
        binding.tvSeekHud.visibility = View.GONE
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgressUi()
            binding.tvClock.text = clockFormat.format(Date())
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentTab = DtvApp.instance.prefs.lastChannel
        setupPlayer()
        setupNavDrawer()
        setupWebEngine()
        setupCommentDrawer()
        setupActionRail()
        setupQuickMenu()
        setupQrLoginModal()
        setupUpdateModal()
        applyVisualPreferences()
        syncFocusTraps()
        mainHandler.postDelayed({ checkForAppUpdate(silent = true) }, 5_000L)
        if (!DtvApp.instance.prefs.hasSeenOnboarding) {
            binding.onboardingOverlay.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        val pushedUrl = SessionFeedBridge.consumePendingUrl()
        if (!pushedUrl.isNullOrBlank()) {
            Toast.makeText(this, "正在打开手机推送的抖音链接...", Toast.LENGTH_SHORT).show()
            enterWebFallback(pushedUrl)
            mainHandler.post(progressTicker)
            return
        }
        val pending = SessionFeedBridge.consumePending()
        if (pending != null && pending.items.isNotEmpty()) {
            pushMainFeedSnapshotIfNeeded()
            isCustomPlaylist = true
            binding.tvChannelTitle.text = pending.title
            feedItems.clear()
            feedItems.addAll(pending.items)
            currentIndex = -1
            playAt(pending.startIndex)
        } else if (activeLayer != UiLayer.WEB_FALLBACK && currentIndex in feedItems.indices) {
            player.playWhenReady = true
        }
        mainHandler.post(progressTicker)
        if (System.currentTimeMillis() - lastUpdateCheckMs >= UPDATE_CHECK_INTERVAL_MS) {
            checkForAppUpdate(silent = true)
        }
    }

    override fun onPause() {
        commitPendingSeek()
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.removeCallbacks(imageAutoSlideRunnable)
        saveCurrentResumePosition()
        playerPool.pauseAll()
        updateKeepScreenOn(false)
        super.onPause()
    }

    override fun onDestroy() {
        qrLoginJob?.cancel()
        deferredSideJob?.cancel()
        audioFadeAnimator?.cancel()
        VideoPreloadCache.cancelActivePreload()
        mainHandler.removeCallbacksAndMessages(null)
        DouyinApiCore.detachEngine(webEngine)
        binding.webQrLogin.destroy()
        webEngine.destroy()
        playerPool.release()
        super.onDestroy()
    }

    @OptIn(UnstableApi::class)
    private fun setupPlayer() {
        playerPool = PlayerPool(this)
        binding.playerView.player = player
        player.playbackParameters = PlaybackParameters(DtvApp.instance.prefs.playbackSpeed)

        playerPool.attachListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val item = currentItem() ?: return
                if (item.type != AwemeType.VIDEO || videoSize.width <= 0 || videoSize.height <= 0) return
                val decodedLandscape = videoSize.width > videoSize.height
                val prefs = DtvApp.instance.prefs
                if (prefs.splitCompanionMode && !prefs.clearScreenMode && prefs.autoPortraitCompanion) {
                    val wantCompanion = !decodedLandscape
                    val currentlyVisible = binding.companionPanel.visibility == View.VISIBLE
                    if (wantCompanion != currentlyVisible) {
                        binding.companionPanel.visibility = if (wantCompanion) View.VISIBLE else View.GONE
                    }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateKeepScreenOn(isPlaying)
                if (isPlaying) {
                    scheduleHudAutoHide()
                } else {
                    mainHandler.removeCallbacks(hideHudRunnable)
                    if (!DtvApp.instance.prefs.clearScreenMode) setHudVisible(true)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (currentItem()?.type != AwemeType.IMAGE_POST) {
                            binding.progressLoading.visibility = View.VISIBLE
                        }
                    }
                    Player.STATE_READY -> {
                        liveReconnectAttempts = 0
                        binding.centerStatusBox.visibility = View.GONE
                        binding.progressLoading.visibility = View.GONE
                        if (binding.ivVideoCoverPlaceholder.visibility == View.VISIBLE) {
                            mainHandler.postDelayed({ fadeOutCoverPlaceholder() }, 180L)
                        }
                        if (pendingAudioFadeIn) {
                            pendingAudioFadeIn = false
                            startAudioSoftFadeIn()
                        }
                    }
                    Player.STATE_ENDED -> {
                        if (sleepTimerMode == -1) {
                            Toast.makeText(this@MainActivity, "当前视频播完，已自动退出", Toast.LENGTH_SHORT).show()
                            finish()
                            return
                        }
                        val item = currentItem() ?: return
                        when (
                            PlaybackPolicy.onMediaEnded(
                                itemType = item.type,
                                autoPlayNext = DtvApp.instance.prefs.autoPlayNext,
                                hasNextItem = currentIndex + 1 < feedItems.size
                            )
                        ) {
                            EndAction.LOOP_CURRENT -> {
                                player.seekTo(0L)
                                player.playWhenReady = true
                            }
                            EndAction.ADVANCE_NEXT -> playAt(currentIndex + 1)
                            EndAction.STAY_IDLE -> Unit
                        }
                    }
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onRenderedFirstFrame() {
                fadeOutCoverPlaceholder()
                mainHandler.removeCallbacks(deferredPreloadRunnable)
                mainHandler.postDelayed(deferredPreloadRunnable, 350L)
            }

            override fun onPlayerError(error: PlaybackException) {
                val item = currentItem() ?: return
                if (item.type == AwemeType.LIVE && item.liveRoom != null) {
                    if (liveReconnectAttempts < MAX_LIVE_RECONNECT) {
                        liveReconnectAttempts++
                        Toast.makeText(
                            this@MainActivity,
                            "直播流波动，正在第 $liveReconnectAttempts 次自动重连...",
                            Toast.LENGTH_SHORT
                        ).show()
                        val url = resolveCurrentLiveUrl(item)
                        mainHandler.postDelayed({
                            if (currentItem()?.awemeId == item.awemeId && url.isNotBlank()) {
                                player.setMediaItem(MediaItem.fromUri(url))
                                player.prepare()
                                player.playWhenReady = true
                            }
                        }, 1500L * liveReconnectAttempts)
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "直播流暂不可用，可按菜单键切清晰度或切网页直播间",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else if (item.type == AwemeType.VIDEO) {
                    val nextUrlIdx = PlaybackPolicy.nextFallbackUrlIndex(
                        currentVideoUrlIndex,
                        item.video.playUrls.size
                    )
                    if (nextUrlIdx != null) {
                        currentVideoUrlIndex = nextUrlIdx
                        val fallbackUrl = item.video.playUrls[nextUrlIdx]
                        player.setMediaItem(MediaItem.fromUri(fallbackUrl))
                        player.prepare()
                        player.playWhenReady = true
                    } else if (item.awemeId !in detailRefreshedIds) {
                        detailRefreshedIds.add(item.awemeId)
                        val failedId = item.awemeId
                        val failedIdx = currentIndex
                        lifecycleScope.launch {
                            val fresh = DouyinApi.fetchAwemeDetail(failedId)
                            if (fresh != null && fresh.video.primaryPlayUrl.isNotBlank() &&
                                failedIdx in feedItems.indices && feedItems[failedIdx].awemeId == failedId
                            ) {
                                feedItems[failedIdx] = fresh
                                currentVideoUrlIndex = 0
                                player.setMediaItem(MediaItem.fromUri(fresh.video.primaryPlayUrl))
                                player.prepare()
                                player.playWhenReady = true
                            } else if (currentItem()?.awemeId == failedId) {
                                Toast.makeText(this@MainActivity, "当前视频源暂时失效，即将自动跳过...", Toast.LENGTH_SHORT).show()
                                mainHandler.postDelayed({
                                    if (currentItem()?.awemeId == failedId) {
                                        if (currentIndex + 1 < feedItems.size) playAt(currentIndex + 1) else loadMoreIfNeeded()
                                    }
                                }, 1200L)
                            }
                        }
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "当前视频源暂时失效，即将自动跳过...",
                            Toast.LENGTH_SHORT
                        ).show()
                        val failedId = item.awemeId
                        mainHandler.postDelayed({
                            if (currentItem()?.awemeId == failedId) {
                                if (currentIndex + 1 < feedItems.size) {
                                    playAt(currentIndex + 1)
                                } else {
                                    loadMoreIfNeeded()
                                }
                            }
                        }, 1500L)
                    }
                }
            }
        })
    }

    private fun setupWebEngine() {
        webEngine = DouyinWebEngine(
            webView = binding.webEngineView,
            onReadyChanged = { ready ->
                runOnUiThread {
                    if (ready) {
                        binding.tvEngineStatus.text = getString(R.string.engine_ready)
                        if (feedItems.isEmpty() && !isCustomPlaylist) {
                            loadChannel(currentTab)
                        }
                    }
                }
            },
            onPassiveFeedCaptured = cb@{ url, body ->
                if (isCustomPlaylist) return@cb
                val parsed = if (url.contains("webcast")) {
                    DouyinJsonParser.parseLiveFeedResponse(body)
                } else {
                    DouyinJsonParser.parseFeedResponse(body)
                }
                if (parsed.items.isNotEmpty()) {
                    runOnUiThread {
                        if (feedItems.isEmpty() && currentTab == ChannelTab.RECOMMEND && !url.contains("webcast")) {
                            feedItems.addAll(parsed.items)
                            playAt(0)
                        }
                    }
                }
            },
            onCaptchaDetected = {
                runOnUiThread {
                    if (activeLayer != UiLayer.WEB_FALLBACK) {
                        Toast.makeText(
                            this,
                            "触发抖音风控验证，已切到网页层处理，完成后按返回键恢复",
                            Toast.LENGTH_LONG
                        ).show()
                        enterWebFallback(null)
                    }
                }
            },
            onLoginStateChanged = { loggedIn ->
                runOnUiThread {
                    navAdapter.updateEntries(currentTab, loggedIn)
                }
            }
        )
        DouyinApiCore.attachEngine(webEngine)
        webEngine.initialize()
    }

    private fun setupNavDrawer() {
        navAdapter = NavDrawerAdapter { entry ->
            when (entry) {
                is NavEntry.Channel -> {
                    feedReturnStack.clear()
                    isCustomPlaylist = false
                    currentTab = entry.tab
                    DtvApp.instance.prefs.lastChannel = entry.tab
                    closeOverlay()
                    loadChannel(entry.tab)
                }
                NavEntry.Search -> {
                    closeOverlay()
                    startActivity(Intent(this, SearchActivity::class.java))
                }
                NavEntry.Profile -> {
                    closeOverlay()
                    startActivity(Intent(this, ProfileActivity::class.java))
                }
                is NavEntry.Login -> {
                    closeOverlay()
                    openQrLoginModal()
                }
                NavEntry.WebFallback -> {
                    closeOverlay()
                    enterWebFallback(null)
                }
            }
        }
        binding.rvNavItems.layoutManager = LinearLayoutManager(this)
        binding.rvNavItems.itemAnimator = null
        binding.rvNavItems.adapter = navAdapter
        navAdapter.updateEntries(currentTab, DouyinApi.isLoggedIn())
    }

    private fun setupCommentDrawer() {
        commentAdapter = CommentAdapter(
            onExpandReplies = { pos, comment ->
                val awemeId = currentItem()?.awemeId ?: return@CommentAdapter
                lifecycleScope.launch {
                    val resp = DouyinApi.fetchCommentReplies(awemeId, comment.cid)
                    commentAdapter.updateReplies(pos, resp.comments)
                }
            },
            onNearBottom = { loadMoreComments() }
        )
        val lm = LinearLayoutManager(this)
        binding.rvComments.layoutManager = lm
        binding.rvComments.itemAnimator = null
        binding.rvComments.adapter = commentAdapter
        binding.rvComments.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || !commentHasMore || isLoadingMoreComments) return
                val total = lm.itemCount
                val lastVisible = lm.findLastVisibleItemPosition()
                if (total > 0 && lastVisible >= total - 4) {
                    loadMoreComments()
                }
            }
        })
    }

    private fun setupActionRail() {
        listOf(binding.btnAuthor, binding.btnLike, binding.btnComment, binding.btnCollect, binding.btnWebMode)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.08f) }
        binding.btnAuthor.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            if (item.author.secUid.isBlank()) return@setOnClickListener
            val intent = Intent(this, AuthorActivity::class.java).apply {
                putExtra(AuthorActivity.EXTRA_SEC_UID, item.author.secUid)
                putExtra(AuthorActivity.EXTRA_UID, item.author.uid)
                putExtra(AuthorActivity.EXTRA_NICKNAME, item.author.nickname)
            }
            startActivity(intent)
        }

        binding.btnLike.setOnClickListener {
            toggleLikeCurrentItem(showCenterFeedback = false)
        }

        binding.btnComment.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            if (item.type == AwemeType.LIVE) {
                enterWebFallback(item.liveRoom?.webRoomUrl)
                return@setOnClickListener
            }
            openCommentDrawer(item)
        }

        binding.btnCollect.setOnClickListener {
            val idx = currentIndex
            val item = currentItem() ?: return@setOnClickListener
            val nextCollected = !item.userCollected
            lifecycleScope.launch {
                val ok = DouyinApi.setCollect(item.awemeId, nextCollected)
                if (ok && idx in feedItems.indices) {
                    val delta = if (nextCollected) 1L else -1L
                    feedItems[idx] = item.copy(
                        userCollected = nextCollected,
                        stats = item.stats.copy(collectCount = (item.stats.collectCount + delta).coerceAtLeast(0L))
                    )
                    updateItemOverlay(feedItems[idx])
                } else {
                    Toast.makeText(this@MainActivity, "收藏需要扫码登录", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnWebMode.setOnClickListener {
            val item = currentItem()
            val url = if (item?.type == AwemeType.LIVE) item.liveRoom?.webRoomUrl else null
            enterWebFallback(url)
        }
    }

    private fun setupQuickMenu() {
        listOf(binding.menuMixSeries, binding.menuLiveQuality, binding.menuCompanionMode,
            binding.menuCompanionFont, binding.menuAudioFade, binding.menuAspectMode, binding.menuSpeed,
            binding.menuAutoPlay, binding.menuSleepTimer, binding.menuAutoHideHud, binding.menuAmbient,
            binding.menuClearScreen, binding.menuScrub, binding.menuCheckUpdate, binding.menuWebFallback)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.03f) }

        binding.menuCompanionMode.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.splitCompanionMode = !prefs.splitCompanionMode
            applyCompanionTypography()
            currentItem()?.let { updateCompanionPanel(it) }
            refreshQuickMenuLabels()
        }

        binding.menuAutoPortraitCompanion.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.autoPortraitCompanion = !prefs.autoPortraitCompanion
            currentItem()?.let { updateCompanionPanel(it) }
            refreshQuickMenuLabels()
        }

        binding.menuCompanionFont.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.companionLargeText = !prefs.companionLargeText
            applyCompanionTypography()
            refreshQuickMenuLabels()
        }

        binding.menuAudioFade.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.audioSoftFadeEnabled = !prefs.audioSoftFadeEnabled
            if (!prefs.audioSoftFadeEnabled) {
                audioFadeAnimator?.cancel()
                player.volume = 1.0f
            }
            refreshQuickMenuLabels()
        }

        binding.menuAspectMode.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.videoAspectMode = prefs.videoAspectMode.next()
            currentItem()?.let { applyVideoAspectMode(it) }
            refreshQuickMenuLabels()
        }

        binding.menuSleepTimer.setOnClickListener {
            val modes = listOf(0, 30, 60, -1)
            sleepTimerMode = modes[(modes.indexOf(sleepTimerMode) + 1) % modes.size]
            mainHandler.removeCallbacks(sleepTimerRunnable)
            if (sleepTimerMode > 0) {
                mainHandler.postDelayed(sleepTimerRunnable, sleepTimerMode * 60_000L)
            }
            refreshQuickMenuLabels()
        }
        binding.menuMixSeries.setOnClickListener {
            val mix = currentItem()?.mixInfo ?: return@setOnClickListener
            closeOverlay()
            loadMixPlaylist(mix.mixId, mix.mixName)
        }

        binding.menuLiveQuality.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            val qualities = item.liveRoom?.qualities.orEmpty()
            if (qualities.size > 1) {
                currentLiveQualityIdx = (currentLiveQualityIdx + 1) % qualities.size
                val chosen = qualities[currentLiveQualityIdx]
                player.setMediaItem(MediaItem.fromUri(chosen.url))
                player.prepare()
                player.playWhenReady = true
                refreshQuickMenuLabels()
                Toast.makeText(this, "已切换直播清晰度：${chosen.label}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.menuSpeed.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            val speeds = DtvPrefs.SPEED_OPTIONS
            val nextIdx = (speeds.indexOf(prefs.playbackSpeed) + 1) % speeds.size
            val nextSpeed = speeds[nextIdx]
            prefs.playbackSpeed = nextSpeed
            player.playbackParameters = PlaybackParameters(nextSpeed)
            refreshQuickMenuLabels()
        }

        binding.menuAutoPlay.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.autoPlayNext = !prefs.autoPlayNext
            refreshQuickMenuLabels()
        }

        binding.menuAutoHideHud.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.autoHideHud = !prefs.autoHideHud
            if (!prefs.autoHideHud && !prefs.clearScreenMode) setHudVisible(true)
            refreshQuickMenuLabels()
        }

        binding.menuAmbient.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.ambientGlowEnabled = !prefs.ambientGlowEnabled
            applyVisualPreferences()
            refreshQuickMenuLabels()
        }

        binding.menuClearScreen.setOnClickListener {
            val prefs = DtvApp.instance.prefs
            prefs.clearScreenMode = !prefs.clearScreenMode
            applyVisualPreferences()
            refreshQuickMenuLabels()
            closeOverlay()
        }

        binding.menuScrub.setOnClickListener {
            closeOverlay()
            activeLayer = UiLayer.SCRUB_BAR
            setHudVisible(true)
            Toast.makeText(this, "左右键快进/快退 10 秒，返回键退出进度调节", Toast.LENGTH_SHORT).show()
        }

        binding.menuCheckUpdate.setOnClickListener {
            val pending = pendingReleaseInfo
            if (pending != null) {
                openUpdateModal(pending)
            } else {
                checkForAppUpdate(silent = false)
            }
        }

        binding.menuWebFallback.setOnClickListener {
            closeOverlay()
            val item = currentItem()
            val url = if (item?.type == AwemeType.LIVE) item.liveRoom?.webRoomUrl else null
            enterWebFallback(url)
        }
    }

    private fun loadMixPlaylist(mixId: String, mixName: String) {
        Toast.makeText(this, "正在加载合集「$mixName」...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val resp = DouyinApi.fetchMixVideos(mixId)
            if (resp.items.isNotEmpty()) {
                pushMainFeedSnapshotIfNeeded()
                isCustomPlaylist = true
                binding.tvChannelTitle.text = "合集：$mixName"
                feedItems.clear()
                feedItems.addAll(resp.items)
                currentIndex = -1
                playAt(0)
            } else {
                Toast.makeText(this@MainActivity, "未获取到合集列表", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshQuickMenuLabels() {
        val prefs = DtvApp.instance.prefs
        val item = currentItem()

        if (item?.mixInfo != null) {
            binding.menuMixSeries.visibility = View.VISIBLE
            binding.tvValMixSeries.text = item.mixInfo.mixName.take(8)
        } else {
            binding.menuMixSeries.visibility = View.GONE
        }

        val qualities = item?.liveRoom?.qualities.orEmpty()
        if (item?.type == AwemeType.LIVE && qualities.size > 1) {
            binding.menuLiveQuality.visibility = View.VISIBLE
            binding.tvValLiveQuality.text =
                qualities.getOrNull(currentLiveQualityIdx)?.label ?: qualities.first().label
        } else {
            binding.menuLiveQuality.visibility = View.GONE
        }

        binding.tvValCompanionMode.text = if (prefs.splitCompanionMode) "鲜时光风" else "居中沉浸"
        binding.tvValAutoPortrait.text = if (prefs.autoPortraitCompanion) "已开启" else "已关闭"
        binding.tvValCompanionFont.text = if (prefs.companionLargeText) "大字" else "标准"
        binding.tvValAudioFade.text = if (prefs.audioSoftFadeEnabled) "已开启" else "已关闭"
        binding.tvValAspectMode.text = prefs.videoAspectMode.label
        binding.tvValSleepTimer.text = when (sleepTimerMode) {
            30 -> "30 分钟"
            60 -> "60 分钟"
            -1 -> "播完本条"
            else -> "关闭"
        }
        binding.tvValSpeed.text = "${prefs.playbackSpeed}x"
        binding.tvValAutoPlay.text = if (prefs.autoPlayNext) "已开启" else "单条循环"
        binding.tvValAutoHideHud.text = if (prefs.autoHideHud) "已开启" else "常驻"
        binding.tvValAmbient.text = if (prefs.ambientGlowEnabled) "环境光" else "纯净黑"
        binding.tvValClearScreen.text = if (prefs.clearScreenMode) "已开启" else "已关闭"
        if (!isUpdatingApp) {
            val rel = pendingReleaseInfo
            binding.tvValCheckUpdate.text = if (rel != null) "更新 ${rel.tagName}" else "v${BuildConfig.VERSION_NAME}"
        }
    }

    private fun applyVisualPreferences() {
        val prefs = DtvApp.instance.prefs
        val showAmbient = prefs.ambientGlowEnabled
        binding.ambientBackdrop.visibility = if (showAmbient) View.VISIBLE else View.GONE
        binding.ambientScrim.visibility = if (showAmbient) View.VISIBLE else View.GONE
        setHudVisible(!prefs.clearScreenMode)
        currentItem()?.let { updateCompanionPanel(it) }
    }

    private fun setHudVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        binding.topStatusBar.visibility = v
        binding.tvClock.visibility = v
        binding.bottomHudContainer.visibility = v
        binding.actionRail.visibility = v
        binding.miniProgressLine.visibility =
            if (!visible && currentItem()?.type == AwemeType.VIDEO) View.VISIBLE else View.GONE
    }

    private fun wakeHudAndScheduleHide() {
        if (!DtvApp.instance.prefs.clearScreenMode) {
            setHudVisible(true)
            scheduleHudAutoHide()
        }
    }

    private fun scheduleHudAutoHide() {
        mainHandler.removeCallbacks(hideHudRunnable)
        if (DtvApp.instance.prefs.autoHideHud && activeLayer == UiLayer.FEED) {
            mainHandler.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_DELAY_MS)
        }
    }

    private fun updateKeepScreenOn(keepOn: Boolean) {
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun loadChannel(tab: ChannelTab) {
        binding.tvChannelTitle.text = tab.title
        binding.centerStatusBox.visibility = View.VISIBLE
        binding.progressLoading.visibility = View.VISIBLE
        binding.tvCenterStatus.text = getString(R.string.feed_loading)
        feedItems.clear()
        currentIndex = -1
        currentCursor = 0L

        lifecycleScope.launch {
            val resp = DouyinApi.fetchFeed(tab, cursor = 0L)
            currentCursor = resp.maxCursor
            if (resp.items.isNotEmpty()) {
                feedItems.addAll(resp.items)
                playAt(0)
            } else {
                binding.progressLoading.visibility = View.GONE
                binding.tvCenterStatus.text = getString(R.string.feed_empty)
            }
        }
    }

    private fun loadMoreIfNeeded() {
        if (isLoadingMore || isCustomPlaylist) return
        if (feedItems.size - currentIndex > 3) return
        isLoadingMore = true
        lifecycleScope.launch {
            val resp = DouyinApi.fetchFeed(currentTab, cursor = currentCursor)
            currentCursor = resp.maxCursor
            val existingIds = feedItems.map { it.awemeId }.toHashSet()
            val fresh = resp.items.filter { it.awemeId !in existingIds }
            feedItems.addAll(fresh)
            isLoadingMore = false
        }
    }

    private fun playAt(index: Int, overrideResumePosMs: Long = -1L) {
        if (index !in feedItems.indices) return
        VideoPreloadCache.cancelActivePreload()
        mainHandler.removeCallbacks(deferredPreloadRunnable)
        saveCurrentResumePosition()
        mainHandler.removeCallbacks(commitSeekRunnable)
        mainHandler.removeCallbacks(imageAutoSlideRunnable)
        pendingSeekTargetMs = -1L
        pendingSeekDeltaSec = 0

        currentIndex = index
        currentSlideIndex = 0
        currentVideoUrlIndex = 0
        currentLiveQualityIdx = 0
        liveReconnectAttempts = 0
        imageAutoPlayPaused = false
        val item = feedItems[index]

        DtvApp.instance.historyStore.record(item)
        binding.centerStatusBox.visibility = View.GONE
        binding.ivPauseIndicator.visibility = View.GONE
        binding.tvNextUpPill.visibility = View.GONE
        updateItemOverlay(item)
        updateCompanionPanel(item)
        wakeHudAndScheduleHide()
        loadMoreIfNeeded()
        if (DtvApp.instance.prefs.audioSoftFadeEnabled) {
            audioFadeAnimator?.cancel()
            player.volume = 0.08f
            pendingAudioFadeIn = true
        } else {
            player.volume = 1.0f
            pendingAudioFadeIn = false
        }
        webEngine.freezeBackgroundMedia()

        when (item.type) {
            AwemeType.VIDEO -> renderVideoItem(item, overrideResumePosMs)
            AwemeType.IMAGE_POST -> renderImagePostItem(item)
            AwemeType.LIVE -> renderLiveItem(item)
        }
    }

    @OptIn(UnstableApi::class)
    private fun renderVideoItem(item: AwemeItem, overrideResumePosMs: Long = -1L) {
        binding.imagePostContainer.visibility = View.GONE
        binding.playerView.visibility = View.VISIBLE
        binding.tvLiveBadge.visibility = View.GONE
        binding.progressRow.visibility = View.VISIBLE
        binding.tvKeyHint.text = getString(R.string.hint_remote_keys)

        applyVideoAspectMode(item)
        showCoverPlaceholder(item.displayCoverUrl)

        if (DtvApp.instance.prefs.ambientGlowEnabled && !item.video.isLandscape) {
            binding.ambientBackdrop.load(item.displayCoverUrl)
        } else {
            binding.ambientBackdrop.setImageDrawable(null)
        }

        val playUrl = item.video.primaryPlayUrl
        if (playUrl.isNotBlank()) {
            val resumePos = if (overrideResumePosMs > 0L) {
                overrideResumePosMs
            } else {
                val saved = DtvApp.instance.historyStore.getResumePosition(item.awemeId)
                PlaybackPolicy.computeResumePosition(item.video.durationMs, saved)
            }
            val swapped = playerPool.trySwapToPrewarmed(
                awemeId = item.awemeId,
                speed = DtvApp.instance.prefs.playbackSpeed,
                seekToMs = resumePos
            )
            if (swapped) {
                binding.playerView.player = player
                if (DtvApp.instance.prefs.audioSoftFadeEnabled) {
                    player.volume = 0.08f
                    pendingAudioFadeIn = false
                    startAudioSoftFadeIn()
                } else {
                    player.volume = 1.0f
                }
                player.playWhenReady = true
                if (player.playbackState == Player.STATE_READY) {
                    binding.progressLoading.visibility = View.GONE
                    fadeOutCoverPlaceholder()
                    mainHandler.removeCallbacks(deferredPreloadRunnable)
                    mainHandler.postDelayed(deferredPreloadRunnable, 350L)
                }
            } else {
                player.setMediaItem(MediaItem.fromUri(playUrl))
                player.prepare()
                if (resumePos > 0L) {
                    player.seekTo(resumePos)
                }
                player.playWhenReady = true
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun applyVideoAspectMode(item: AwemeItem) {
        val zoom = PlaybackPolicy.shouldZoomFill(
            DtvApp.instance.prefs.videoAspectMode,
            item.video.isLandscape
        )
        binding.playerView.resizeMode = if (zoom) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        binding.ivVideoCoverPlaceholder.scaleType = if (zoom) {
            ImageView.ScaleType.CENTER_CROP
        } else {
            ImageView.ScaleType.FIT_CENTER
        }
    }

    private fun showCoverPlaceholder(coverUrl: String) {
        if (coverUrl.isBlank()) {
            binding.ivVideoCoverPlaceholder.visibility = View.GONE
            return
        }
        binding.ivVideoCoverPlaceholder.animate().cancel()
        binding.ivVideoCoverPlaceholder.alpha = 1f
        binding.ivVideoCoverPlaceholder.visibility = View.VISIBLE
        binding.ivVideoCoverPlaceholder.load(coverUrl)
    }

    private fun fadeOutCoverPlaceholder() {
        if (binding.ivVideoCoverPlaceholder.visibility != View.VISIBLE) return
        binding.ivVideoCoverPlaceholder.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction {
                binding.ivVideoCoverPlaceholder.visibility = View.GONE
                binding.ivVideoCoverPlaceholder.alpha = 1f
            }
            .start()
    }

    private fun renderImagePostItem(item: AwemeItem) {
        binding.ivVideoCoverPlaceholder.visibility = View.GONE
        binding.playerView.visibility = View.INVISIBLE
        binding.imagePostContainer.visibility = View.VISIBLE
        binding.tvLiveBadge.visibility = View.GONE
        binding.progressRow.visibility = View.GONE
        binding.miniProgressLine.visibility = View.GONE
        binding.tvKeyHint.text = getString(R.string.hint_image_keys)

        showCurrentImageSlide(item)
        if (item.images.size > 1) {
            mainHandler.removeCallbacks(imageAutoSlideRunnable)
            mainHandler.postDelayed(imageAutoSlideRunnable, PlaybackPolicy.IMAGE_AUTO_SLIDE_MS)
        }

        if (item.music.playUrl.isNotBlank()) {
            player.setMediaItem(MediaItem.fromUri(item.music.playUrl))
            player.prepare()
            player.playWhenReady = true
        } else {
            player.stop()
        }
    }

    private fun showCurrentImageSlide(item: AwemeItem) {
        if (item.images.isEmpty()) return
        val safeIdx = currentSlideIndex.coerceIn(0, item.images.lastIndex)
        currentSlideIndex = safeIdx
        val slide = item.images[safeIdx]
        binding.imagePostView.load(slide.url)
        if (DtvApp.instance.prefs.ambientGlowEnabled) {
            binding.ambientBackdrop.load(slide.url)
        }
        val modeTag = if (imageAutoPlayPaused || item.images.size <= 1) "" else " · 自动轮播"
        binding.tvSlideCounter.text = "图文 ${safeIdx + 1} / ${item.images.size}$modeTag"
        renderImageSegmentBar(item.images.size, safeIdx)
    }

    private fun renderImageSegmentBar(total: Int, currentIdx: Int) {
        val bar = binding.imageSegmentBar
        bar.removeAllViews()
        if (total <= 1) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val gapPx = (4 * density).toInt()
        for (i in 0 until total) {
            val seg = View(this)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            if (i > 0) lp.marginStart = gapPx
            seg.layoutParams = lp
            seg.setBackgroundColor(
                if (i <= currentIdx) Color.WHITE else Color.parseColor("#44FFFFFF")
            )
            bar.addView(seg)
        }
    }

    @OptIn(UnstableApi::class)
    private fun renderLiveItem(item: AwemeItem) {
        val room = item.liveRoom ?: return
        binding.imagePostContainer.visibility = View.GONE
        binding.playerView.visibility = View.VISIBLE
        binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        binding.tvLiveBadge.visibility = View.VISIBLE
        binding.tvLiveBadge.text = "LIVE · ${FormatUtils.formatCount(room.userCount)} 在看"
        binding.progressRow.visibility = View.GONE
        binding.miniProgressLine.visibility = View.GONE
        binding.tvKeyHint.text = getString(R.string.hint_live_keys)

        binding.ivVideoCoverPlaceholder.scaleType = ImageView.ScaleType.FIT_CENTER
        showCoverPlaceholder(room.coverUrl)
        if (DtvApp.instance.prefs.ambientGlowEnabled) {
            binding.ambientBackdrop.load(room.coverUrl)
        }

        val streamUrl = resolveCurrentLiveUrl(item)
        if (streamUrl.isNotBlank()) {
            player.setMediaItem(MediaItem.fromUri(streamUrl))
            player.prepare()
            player.playWhenReady = true
        } else {
            Toast.makeText(this, "该直播间仅支持网页播放，正在切换网页直播间", Toast.LENGTH_SHORT).show()
            enterWebFallback(room.webRoomUrl)
        }
    }

    private fun resolveCurrentLiveUrl(item: AwemeItem): String {
        val room = item.liveRoom ?: return ""
        return room.qualities.getOrNull(currentLiveQualityIdx)?.url ?: room.bestPlayUrl
    }

    private fun updateItemOverlay(item: AwemeItem) {
        if (item.mixInfo != null) {
            val ep = if (item.mixInfo.currentEpisode > 0) " · 第${item.mixInfo.currentEpisode}集" else ""
            binding.tvMixBadge.visibility = View.VISIBLE
            binding.tvMixBadge.text = "合集 · ${item.mixInfo.mixName}$ep（菜单键可连播）"
        } else {
            binding.tvMixBadge.visibility = View.GONE
        }

        binding.tvAuthorName.text = "@${item.author.nickname}"
        binding.tvVideoDesc.text = item.desc.ifBlank {
            if (item.type == AwemeType.LIVE) item.liveRoom?.title.orEmpty() else "暂无文案"
        }
        binding.tvMusicInfo.text = when {
            item.type == AwemeType.LIVE -> "直播间 · ${item.liveRoom?.roomId.orEmpty()}"
            item.music.title.isNotBlank() -> "原声：${item.music.title}"
            else -> ""
        }

        if (item.author.avatarUrl.isNotBlank()) {
            binding.ivAuthorAvatar.load(item.author.avatarUrl)
        } else {
            binding.ivAuthorAvatar.setImageResource(R.drawable.ic_user)
        }
        binding.tvFollowLabel.text = if (item.author.isFollowed) "已关注" else "主页"
        binding.tvLikeCount.text = FormatUtils.formatCount(item.stats.diggCount)
        binding.tvCommentCount.text = FormatUtils.formatCount(item.stats.commentCount)
        binding.tvCollectCount.text = FormatUtils.formatCount(item.stats.collectCount)

        binding.ivLikeIcon.setColorFilter(
            if (item.userDigged) Color.parseColor("#FF2D55") else Color.WHITE
        )
        binding.ivCollectIcon.setColorFilter(
            if (item.userCollected) Color.parseColor("#FFD60A") else Color.WHITE
        )
    }


    private fun updateCompanionPanel(item: AwemeItem) {
        val shouldShow = DtvApp.instance.prefs.splitCompanionMode &&
            !DtvApp.instance.prefs.clearScreenMode &&
            ((item.type == AwemeType.VIDEO && !item.video.isLandscape) || item.type == AwemeType.IMAGE_POST)

        if (!shouldShow) {
            binding.companionPanel.visibility = View.GONE
            return
        }

        binding.companionPanel.visibility = View.VISIBLE
        binding.companionScrollView.scrollTo(0, 0)
        applyCompanionTypography()
        binding.tvCompanionAuthor.text = "@${item.author.nickname}"
        binding.tvCompanionDesc.text = item.desc.ifBlank { "暂无文案" }
        binding.tvCompanionComments.text = "正在加载热评..."

        val targetId = item.awemeId
        deferredSideJob?.cancel()
        deferredSideJob = lifecycleScope.launch {
            delay(450L)
            if (currentItem()?.awemeId != targetId) return@launch
            val resp = DouyinApi.fetchComments(targetId, count = 6)
            if (currentItem()?.awemeId != targetId) return@launch
            if (resp.comments.isEmpty()) {
                binding.tvCompanionComments.text = "暂无热评，按右键可查看互动"
            } else {
                val preview = resp.comments.take(5).joinToString("\n\n") { c ->
                    "${c.userName}：${c.text}"
                }
                binding.tvCompanionComments.text = preview
            }
        }
    }

    private fun preloadNextItem(index: Int) {
        val nextIdx = PlaybackPolicy.nextPreloadIndex(index, feedItems.size) ?: return
        val nextItem = feedItems[nextIdx]
        val nextCover = nextItem.displayCoverUrl
        if (nextCover.isNotBlank()) {
            val req = ImageRequest.Builder(this).data(nextCover).build()
            imageLoader.enqueue(req)
        }
        if (nextItem.type == AwemeType.VIDEO) {
            val nextUrl = nextItem.video.primaryPlayUrl
            VideoPreloadCache.preloadNext(this, nextUrl)
            playerPool.prewarmNext(nextItem.awemeId, nextUrl)
        }
    }

    private fun startAudioSoftFadeIn() {
        if (!DtvApp.instance.prefs.audioSoftFadeEnabled) {
            player.volume = 1.0f
            return
        }
        audioFadeAnimator?.cancel()
        audioFadeAnimator = ValueAnimator.ofFloat(0.08f, 1.0f).apply {
            duration = AUDIO_FADE_IN_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                player.volume = anim.animatedValue as Float
            }
            start()
        }
    }

    private fun applyCompanionTypography() {
        val large = DtvApp.instance.prefs.companionLargeText
        binding.tvCompanionAuthor.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 22f else 18f)
        binding.tvCompanionDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 18f else 14f)
        binding.tvCompanionComments.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 17f else 13f)
    }

    private fun toggleLikeCurrentItem(showCenterFeedback: Boolean) {
        val idx = currentIndex
        val item = currentItem() ?: return
        val nextLiked = !item.userDigged
        if (showCenterFeedback) {
            binding.ivQuickLikeHeart.setColorFilter(
                if (nextLiked) Color.parseColor("#FF2D55") else Color.WHITE
            )
            binding.ivQuickLikeHeart.visibility = View.VISIBLE
            mainHandler.removeCallbacks(hideQuickLikeRunnable)
            mainHandler.postDelayed(hideQuickLikeRunnable, 750L)
        }
        lifecycleScope.launch {
            val ok = DouyinApi.setDigg(item.awemeId, nextLiked)
            if (ok && idx in feedItems.indices) {
                val delta = if (nextLiked) 1L else -1L
                feedItems[idx] = item.copy(
                    userDigged = nextLiked,
                    stats = item.stats.copy(diggCount = (item.stats.diggCount + delta).coerceAtLeast(0L))
                )
                updateItemOverlay(feedItems[idx])
                if (showCenterFeedback) {
                    Toast.makeText(
                        this@MainActivity,
                        if (nextLiked) "已点赞" else "已取消点赞",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                Toast.makeText(this@MainActivity, "点赞需要扫码登录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveCurrentResumePosition() {
        val item = currentItem() ?: return
        if (item.type == AwemeType.VIDEO && player.duration >= PlaybackPolicy.LONG_VIDEO_THRESHOLD_MS) {
            DtvApp.instance.historyStore.updatePosition(item.awemeId, player.currentPosition)
        }
    }

    private fun updateProgressUi() {
        if (pendingSeekTargetMs >= 0L) return
        val item = currentItem() ?: return
        if (item.type != AwemeType.VIDEO) return
        val duration = player.duration.coerceAtLeast(0L)
        val pos = player.currentPosition.coerceAtLeast(0L)
        if (duration > 0L) {
            val progress = ((pos * 1000L) / duration).toInt().coerceIn(0, 1000)
            binding.videoProgressBar.progress = progress
            binding.miniProgressLine.progress = progress
            binding.tvTimeDisplay.text =
                "${FormatUtils.formatDuration(pos)} / ${FormatUtils.formatDuration(duration)}"
            val remaining = duration - pos
            val nextItem = feedItems.getOrNull(currentIndex + 1)
            if (DtvApp.instance.prefs.autoPlayNext && remaining in 1L..3500L && nextItem != null && activeLayer == UiLayer.FEED) {
                val snippet = nextItem.desc.ifBlank { nextItem.author.nickname }.take(18)
                binding.tvNextUpPill.text = "即将播放：@${nextItem.author.nickname} · $snippet"
                binding.tvNextUpPill.visibility = View.VISIBLE
            } else {
                binding.tvNextUpPill.visibility = View.GONE
            }
        }
    }

    private fun showSeekHud(targetPosMs: Long, deltaSec: Int) {
        val dur = player.duration.coerceAtLeast(0L)
        val prefix = if (deltaSec > 0) "+${deltaSec}s" else "${deltaSec}s"
        binding.tvSeekHud.text =
            "$prefix  ${FormatUtils.formatDuration(targetPosMs)} / ${FormatUtils.formatDuration(dur)}"
        binding.tvSeekHud.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideSeekHudRunnable)
        mainHandler.postDelayed(hideSeekHudRunnable, 1800L)
    }

    private fun pushMainFeedSnapshotIfNeeded() {
        if (!isCustomPlaylist && feedItems.isNotEmpty() && currentIndex in feedItems.indices) {
            feedReturnStack.push(
                FeedReturnStack.FeedSnapshot(
                    tab = currentTab,
                    title = binding.tvChannelTitle.text?.toString().orEmpty().ifBlank { currentTab.title },
                    items = feedItems.toList(),
                    index = currentIndex,
                    cursor = currentCursor,
                    resumePosMs = player.currentPosition.coerceAtLeast(0L)
                )
            )
        }
    }

    private fun popReturnStackAndRestore(): Boolean {
        val snap = feedReturnStack.pop() ?: return false
        isCustomPlaylist = false
        currentTab = snap.tab
        currentCursor = snap.cursor
        binding.tvChannelTitle.text = snap.title
        feedItems.clear()
        feedItems.addAll(snap.items)
        currentIndex = -1
        playAt(snap.index, overrideResumePosMs = snap.resumePosMs)
        Toast.makeText(this, "已返回「${snap.title}」", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun previewSeek(signedStepMs: Long) {
        val dur = player.duration.coerceAtLeast(0L)
        if (dur <= 0L) return
        val basePos = if (pendingSeekTargetMs >= 0L) pendingSeekTargetMs else player.currentPosition.coerceAtLeast(0L)
        val target = (basePos + signedStepMs).coerceIn(0L, dur)
        pendingSeekTargetMs = target
        pendingSeekDeltaSec += (signedStepMs / 1000L).toInt()

        val progress = ((target * 1000L) / dur).toInt().coerceIn(0, 1000)
        binding.videoProgressBar.progress = progress
        binding.miniProgressLine.progress = progress
        binding.tvTimeDisplay.text =
            "${FormatUtils.formatDuration(target)} / ${FormatUtils.formatDuration(dur)}"
        showSeekHud(target, pendingSeekDeltaSec)

        mainHandler.removeCallbacks(commitSeekRunnable)
        mainHandler.postDelayed(commitSeekRunnable, PlaybackPolicy.SEEK_DEBOUNCE_MS)
    }

    private fun commitPendingSeek() {
        mainHandler.removeCallbacks(commitSeekRunnable)
        val target = pendingSeekTargetMs
        if (target >= 0L) {
            pendingSeekTargetMs = -1L
            pendingSeekDeltaSec = 0
            player.seekTo(target)
            updateProgressUi()
        }
    }

    private fun syncFocusTraps() {
        val isWeb = activeLayer == UiLayer.WEB_FALLBACK
        binding.webEngineView.isFocusable = isWeb
        binding.webEngineView.isFocusableInTouchMode = isWeb
        TvFocusEffects.setFocusBlocked(binding.webEngineView, !isWeb)

        TvFocusEffects.setFocusBlocked(binding.companionPanel, activeLayer != UiLayer.COMPANION_PANEL)
        TvFocusEffects.setFocusBlocked(binding.actionRail, activeLayer != UiLayer.ACTION_RAIL)
        TvFocusEffects.setFocusBlocked(binding.navDrawer, activeLayer != UiLayer.NAV_DRAWER)
        TvFocusEffects.setFocusBlocked(binding.commentDrawer, activeLayer != UiLayer.COMMENT_DRAWER)
        TvFocusEffects.setFocusBlocked(binding.quickMenuOverlay, activeLayer != UiLayer.QUICK_MENU)
        TvFocusEffects.setFocusBlocked(binding.qrLoginOverlay, activeLayer != UiLayer.QR_LOGIN)
        TvFocusEffects.setFocusBlocked(binding.updateOverlay, activeLayer != UiLayer.UPDATE_DIALOG)

        if (activeLayer == UiLayer.FEED || activeLayer == UiLayer.SCRUB_BAR) {
            currentFocus?.clearFocus()
        }
    }

    private fun openNavDrawer() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.NAV_DRAWER
        navAdapter.updateEntries(currentTab, DouyinApi.isLoggedIn())
        binding.navDrawer.visibility = View.VISIBLE
        syncFocusTraps()
        // Focus memory: jump directly to currently active channel row
        TvFocusEffects.focusRecyclerPosition(binding.rvNavItems, navAdapter.activeChannelPosition())
    }

    private fun focusActionRail() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.ACTION_RAIL
        setHudVisible(true)
        syncFocusTraps()
        binding.btnLike.requestFocus()
    }

    private fun focusCompanionPanel() {
        if (binding.companionPanel.visibility != View.VISIBLE) {
            closeOverlay()
            return
        }
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.COMPANION_PANEL
        syncFocusTraps()
        binding.companionScrollView.requestFocus()
    }

    private fun openCommentDrawer(item: AwemeItem) {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.COMMENT_DRAWER
        binding.commentDrawer.visibility = View.VISIBLE
        syncFocusTraps()
        binding.tvCommentHeader.text = "评论 (${FormatUtils.formatCount(item.stats.commentCount)})"
        binding.tvCommentEmpty.visibility = View.VISIBLE
        binding.tvCommentEmpty.text = "正在加载评论..."
        commentAdapter.submitList(emptyList())

        commentAwemeId = item.awemeId
        commentCursor = 0L
        commentHasMore = false
        isLoadingMoreComments = true

        lifecycleScope.launch {
            val resp = DouyinApi.fetchComments(item.awemeId, cursor = 0L)
            isLoadingMoreComments = false
            if (commentAwemeId != item.awemeId) return@launch
            commentCursor = resp.cursor
            commentHasMore = resp.hasMore
            commentAdapter.submitList(resp.comments)
            if (resp.comments.isEmpty()) {
                binding.tvCommentEmpty.visibility = View.VISIBLE
                binding.tvCommentEmpty.text = "暂无评论"
            } else {
                binding.tvCommentEmpty.visibility = View.GONE
                TvFocusEffects.focusRecyclerPosition(binding.rvComments, 0)
            }
        }
    }

    private fun loadMoreComments() {
        val awemeId = commentAwemeId
        if (awemeId.isBlank() || !commentHasMore || isLoadingMoreComments) return
        isLoadingMoreComments = true
        lifecycleScope.launch {
            val resp = DouyinApi.fetchComments(awemeId, cursor = commentCursor)
            isLoadingMoreComments = false
            if (commentAwemeId != awemeId) return@launch
            commentCursor = resp.cursor
            commentHasMore = resp.hasMore
            commentAdapter.appendComments(resp.comments)
        }
    }

    private fun openQuickMenu() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.QUICK_MENU
        refreshQuickMenuLabels()
        binding.quickMenuOverlay.visibility = View.VISIBLE
        binding.quickMenuOverlay.translationX = 90f
        binding.quickMenuOverlay.alpha = 0f
        binding.quickMenuOverlay.animate().translationX(0f).alpha(1f).setDuration(180L).start()
        syncFocusTraps()
        val firstVisible = when {
            binding.menuMixSeries.visibility == View.VISIBLE -> binding.menuMixSeries
            binding.menuLiveQuality.visibility == View.VISIBLE -> binding.menuLiveQuality
            else -> binding.menuSpeed
        }
        firstVisible.requestFocus()
    }

    private fun enterWebFallback(targetUrl: String?) {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.WEB_FALLBACK
        player.playWhenReady = false
        binding.nativeStageContainer.visibility = View.GONE
        binding.webFallbackBanner.visibility = View.VISIBLE
        initWebCursor()
        syncFocusTraps()
        webEngine.setFallbackMode(true, targetUrl)
    }

    private fun closeOverlay() {
        when (activeLayer) {
            UiLayer.NAV_DRAWER -> binding.navDrawer.visibility = View.GONE
            UiLayer.COMMENT_DRAWER -> binding.commentDrawer.visibility = View.GONE
            UiLayer.QUICK_MENU -> binding.quickMenuOverlay.visibility = View.GONE
            UiLayer.QR_LOGIN -> {
                qrLoginJob?.cancel()
                binding.webQrLogin.stopLoading()
                binding.webQrLogin.loadUrl("about:blank")
                binding.qrLoginOverlay.visibility = View.GONE
            }
            UiLayer.UPDATE_DIALOG -> {
                binding.updateOverlay.visibility = View.GONE
            }
            UiLayer.WEB_FALLBACK -> {
                webEngine.setFallbackMode(false)
                webEngine.checkLoginCookie()
                binding.ivWebCursor.visibility = View.GONE
                binding.webFallbackBanner.visibility = View.GONE
                binding.nativeStageContainer.visibility = View.VISIBLE
                if (currentIndex in feedItems.indices) {
                    player.playWhenReady = true
                }
            }
            UiLayer.COMPANION_PANEL, UiLayer.ACTION_RAIL, UiLayer.SCRUB_BAR, UiLayer.FEED -> Unit
        }
        activeLayer = UiLayer.FEED
        syncFocusTraps()
        applyVisualPreferences()
        scheduleHudAutoHide()
    }

    private fun currentItem(): AwemeItem? =
        if (currentIndex in feedItems.indices) feedItems[currentIndex] else null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                okLongPressHandled = false
            }
            if (pendingSeekTargetMs >= 0L && (
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
                )
            ) {
                commitPendingSeek()
            }
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        if (binding.onboardingOverlay.visibility == View.VISIBLE) {
            binding.onboardingOverlay.visibility = View.GONE
            DtvApp.instance.prefs.hasSeenOnboarding = true
            return true
        }
        if (activeLayer == UiLayer.FEED) {
            wakeHudAndScheduleHide()
        }
        val item = currentItem()
        val action = FeedKeyRouter.route(
            keyCode = event.keyCode,
            layer = activeLayer,
            itemType = item?.type ?: AwemeType.VIDEO,
            currentSlideIndex = currentSlideIndex,
            totalSlides = item?.images?.size ?: 0,
            isLongPress = event.isLongPress || event.repeatCount >= 3,
            hasCompanionPanel = binding.companionPanel.visibility == View.VISIBLE
        )

        return when (action) {
            KeyAction.DelegateToSystem -> super.dispatchKeyEvent(event)
            KeyAction.None -> true
            KeyAction.NextItem -> {
                if (currentIndex + 1 < feedItems.size) {
                    playAt(currentIndex + 1)
                } else {
                    loadMoreIfNeeded()
                }
                true
            }
            KeyAction.PrevItem -> {
                if (currentIndex > 0) {
                    playAt(currentIndex - 1)
                }
                true
            }
            KeyAction.TogglePlayPause -> {
                val nextPlay = !player.playWhenReady
                player.playWhenReady = nextPlay
                binding.ivPauseIndicator.visibility = if (nextPlay) View.GONE else View.VISIBLE
                true
            }
            KeyAction.QuickLike -> {
                if (!okLongPressHandled) {
                    okLongPressHandled = true
                    toggleLikeCurrentItem(showCenterFeedback = true)
                }
                true
            }
            KeyAction.OpenQuickMenu -> {
                openQuickMenu()
                true
            }
            KeyAction.OpenNavDrawer -> {
                openNavDrawer()
                true
            }
            KeyAction.FocusActionRail -> {
                focusActionRail()
                true
            }
            KeyAction.FocusCompanionPanel -> {
                focusCompanionPanel()
                true
            }
            KeyAction.CloseOverlay -> {
                closeOverlay()
                true
            }
            KeyAction.ExitAppPrompt -> {
                if (isCustomPlaylist && popReturnStackAndRestore()) {
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this, getString(R.string.press_back_again), Toast.LENGTH_SHORT).show()
                }
                true
            }
            KeyAction.PrevImageSlide -> {
                if (item != null && currentSlideIndex > 0) {
                    imageAutoPlayPaused = true
                    mainHandler.removeCallbacks(imageAutoSlideRunnable)
                    currentSlideIndex--
                    showCurrentImageSlide(item)
                }
                true
            }
            KeyAction.NextImageSlide -> {
                if (item != null && currentSlideIndex < item.images.lastIndex) {
                    imageAutoPlayPaused = true
                    mainHandler.removeCallbacks(imageAutoSlideRunnable)
                    currentSlideIndex++
                    showCurrentImageSlide(item)
                }
                true
            }
            KeyAction.SeekForward -> {
                previewSeek(PlaybackPolicy.computeSeekStepMs(event.repeatCount))
                true
            }
            KeyAction.SeekBackward -> {
                previewSeek(-PlaybackPolicy.computeSeekStepMs(event.repeatCount))
                true
            }
            KeyAction.FocusScrubBar -> {
                activeLayer = UiLayer.SCRUB_BAR
                true
            }
            is KeyAction.ForwardToWeb -> {
                handleWebCursorKey(action.keyCode, event.repeatCount)
                true
            }
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun setupQrLoginModal() {
        listOf(binding.btnQrRefresh, binding.btnQrWebFallback)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.04f) }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(binding.webQrLogin, true)
        binding.webQrLogin.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = DouyinApiCore.DESKTOP_USER_AGENT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = false
            loadWithOverviewMode = false
        }
        binding.webQrLogin.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (activeLayer == UiLayer.QR_LOGIN && newProgress in 1..99) {
                    binding.tvQrLoginStatus.text = "正在加载抖音官方扫码页（$newProgress%）..."
                }
            }
        }
        binding.webQrLogin.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val focusQrJs = """
                    (function() {
                        if (!document.getElementById('dtv-qr-style')) {
                            var st = document.createElement('style');
                            st.id = 'dtv-qr-style';
                            st.textContent = 'video,header,nav{display:none!important;} body{overflow:hidden!important;background:#fff!important;}';
                            (document.head || document.documentElement).appendChild(st);
                        }
                        function ensureQrVisible() {
                            var loginBtn = document.querySelector('[data-e2e="login-button"], button[class*="login"]');
                            var modal = document.querySelector('#login-pannel, [class*="web-login"], [class*="login-guide"], [class*="dy-account"]');
                            if (!modal && loginBtn) {
                                loginBtn.click();
                            }
                            var qrSwitch = document.querySelector('[class*="qrcode-tab"], [class*="scan-code"], [data-e2e*="qrcode"]');
                            if (!qrSwitch) {
                                var els = document.querySelectorAll('span, div, button, a');
                                for (var i = 0; i < els.length; i++) {
                                    var t = (els[i].innerText || '').trim();
                                    if (t === '扫码登录' || t === '二维码登录') { qrSwitch = els[i]; break; }
                                }
                            }
                            if (qrSwitch) qrSwitch.click();
                            modal = document.querySelector('#login-pannel, [class*="web-login"], [class*="login-guide"], [class*="dy-account"]');
                            if (modal) {
                                modal.style.position = 'fixed';
                                modal.style.top = '50%';
                                modal.style.left = '50%';
                                modal.style.transform = 'translate(-50%, -50%) scale(0.88)';
                                modal.style.zIndex = '999999';
                                modal.style.margin = '0';
                            }
                        }
                        ensureQrVisible();
                        setTimeout(ensureQrVisible, 800);
                        setTimeout(ensureQrVisible, 2000);
                        setTimeout(ensureQrVisible, 4000);
                    })();
                """.trimIndent()
                view?.evaluateJavascript(focusQrJs, null)
                binding.tvQrLoginStatus.text = "请打开手机抖音扫一扫下方二维码（扫码确认后自动登录）"
            }
        }

        binding.btnQrRefresh.setOnClickListener {
            startQrLoginPolling()
        }
        binding.btnQrWebFallback.setOnClickListener {
            closeOverlay()
            enterWebFallback("https://www.douyin.com/user/self")
            Toast.makeText(this, "已开启网页虚拟光标：方向键移动圆点，确认键点击", Toast.LENGTH_LONG).show()
        }
    }

    private fun openQrLoginModal() {
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.QR_LOGIN
        binding.qrLoginOverlay.visibility = View.VISIBLE
        syncFocusTraps()
        binding.btnQrRefresh.requestFocus()
        startQrLoginPolling()
    }

    private fun startQrLoginPolling() {
        qrLoginJob?.cancel()
        binding.tvQrLoginStatus.text = "正在加载抖音官方扫码页（0%）..."
        binding.webQrLogin.onResume()
        binding.webQrLogin.loadUrl("https://www.douyin.com/user/self")

        qrLoginJob = lifecycleScope.launch {
            while (isActive && activeLayer == UiLayer.QR_LOGIN) {
                delay(1_500L)
                if (DouyinApi.isLoggedIn()) {
                    CookieManager.getInstance().flush()
                    binding.tvQrLoginStatus.text = "登录成功，正在同步推荐与关注..."
                    binding.webQrLogin.stopLoading()
                    binding.webQrLogin.loadUrl("about:blank")
                    webEngine.reloadForSession()
                    navAdapter.updateEntries(currentTab, true)
                    delay(400L)
                    closeOverlay()
                    loadChannel(currentTab)
                    Toast.makeText(this@MainActivity, "抖音扫码登录成功", Toast.LENGTH_SHORT).show()
                    break
                }
            }
        }
    }

    private fun initWebCursor() {
        val w = binding.rootContainer.width.coerceAtLeast(1280)
        val h = binding.rootContainer.height.coerceAtLeast(720)
        webCursorX = w * 0.5f
        webCursorY = h * 0.5f
        binding.ivWebCursor.visibility = View.VISIBLE
        binding.ivWebCursor.x = webCursorX - binding.ivWebCursor.width / 2f
        binding.ivWebCursor.y = webCursorY - binding.ivWebCursor.height / 2f
    }

    private fun handleWebCursorKey(keyCode: Int, repeatCount: Int) {
        val w = binding.rootContainer.width.coerceAtLeast(1280).toFloat()
        val h = binding.rootContainer.height.coerceAtLeast(720).toFloat()
        val step = if (repeatCount >= 4) 68f else 36f
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                webCursorY = (webCursorY - step).coerceAtLeast(16f)
                if (webCursorY <= 56f) webEngine.scrollWebBy(0, -280)
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                webCursorY = (webCursorY + step).coerceAtMost(h - 16f)
                if (webCursorY >= h - 56f) webEngine.scrollWebBy(0, 280)
            }
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                webEngine.scrollWebBy(0, -420)
                return
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                webEngine.scrollWebBy(0, 420)
                return
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                webCursorX = (webCursorX - step).coerceAtLeast(16f)
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                webCursorX = (webCursorX + step).coerceAtMost(w - 16f)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                webEngine.dispatchVirtualClick(webCursorX, webCursorY)
                return
            }
            else -> return
        }
        binding.ivWebCursor.x = webCursorX - binding.ivWebCursor.width / 2f
        binding.ivWebCursor.y = webCursorY - binding.ivWebCursor.height / 2f
    }

    private fun setupUpdateModal() {
        listOf(binding.btnUpdateNow, binding.btnUpdateLater, binding.btnUpdateSkip)
            .forEach { TvFocusEffects.attachButtonFocus(it, scale = 1.04f) }

        binding.btnUpdateNow.setOnClickListener {
            val rel = pendingReleaseInfo ?: return@setOnClickListener
            startApkDownloadAndInstall(rel)
        }
        binding.btnUpdateLater.setOnClickListener {
            closeOverlay()
        }
        binding.btnUpdateSkip.setOnClickListener {
            val rel = pendingReleaseInfo
            if (rel != null) {
                DtvApp.instance.prefs.skippedUpdateVersion = rel.versionName
                Toast.makeText(this, "已跳过 ${rel.tagName} 自动提醒", Toast.LENGTH_SHORT).show()
            }
            closeOverlay()
        }
    }

    private fun openUpdateModal(release: AppUpdater.ReleaseInfo) {
        if (isFinishing || isDestroyed) return
        if (activeLayer != UiLayer.FEED && activeLayer != UiLayer.QUICK_MENU && activeLayer != UiLayer.UPDATE_DIALOG) {
            return
        }
        if (activeLayer == UiLayer.QUICK_MENU) {
            binding.quickMenuOverlay.visibility = View.GONE
        }
        mainHandler.removeCallbacks(hideHudRunnable)
        activeLayer = UiLayer.UPDATE_DIALOG
        binding.tvUpdateTitle.text = "发现新版本 ${release.tagName}"
        binding.tvUpdateVersions.text = "当前版本 v${BuildConfig.VERSION_NAME}  ->  最新版本 ${release.tagName}"
        binding.tvUpdateNotes.text = release.releaseNotes.ifBlank { "包含性能优化与问题修复，建议立即升级。" }
        if (!isUpdatingApp) {
            binding.updateProgressContainer.visibility = View.GONE
            binding.pbUpdateDownload.progress = 0
            binding.btnUpdateNow.text = "立即更新"
        }
        binding.updateOverlay.visibility = View.VISIBLE
        syncFocusTraps()
        binding.btnUpdateNow.requestFocus()
    }

    private fun checkForAppUpdate(silent: Boolean) {
        if (isUpdatingApp) return
        lastUpdateCheckMs = System.currentTimeMillis()
        if (!silent) {
            binding.tvValCheckUpdate.text = "检查中..."
        }
        lifecycleScope.launch {
            val latest = AppUpdater.checkLatestRelease(BuildConfig.VERSION_NAME)
            if (latest != null) {
                pendingReleaseInfo = latest
                binding.tvValCheckUpdate.text = "更新 ${latest.tagName}"
                val skipped = DtvApp.instance.prefs.skippedUpdateVersion
                if (silent && skipped == latest.versionName) {
                    return@launch
                }
                openUpdateModal(latest)
            } else {
                if (!silent) {
                    binding.tvValCheckUpdate.text = "已最新"
                    Toast.makeText(this@MainActivity, "当前已是最新版本 v${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startApkDownloadAndInstall(release: AppUpdater.ReleaseInfo) {
        if (isUpdatingApp) return
        isUpdatingApp = true
        binding.updateProgressContainer.visibility = View.VISIBLE
        binding.pbUpdateDownload.progress = 0
        binding.tvUpdateProgressLabel.text = "正在并发测速选择最快下载节点..."
        binding.btnUpdateNow.text = "下载中..."
        binding.tvValCheckUpdate.text = "下载 0%"

        lifecycleScope.launch {
            val apk = AppUpdater.downloadApk(this@MainActivity, release.apkDownloadUrl) { p ->
                runOnUiThread {
                    binding.pbUpdateDownload.progress = p.percent
                    val sizePart = if (p.totalBytes > 0L) {
                        "${AppUpdater.formatMb(p.downloadedBytes)} / ${AppUpdater.formatMb(p.totalBytes)} · "
                    } else {
                        ""
                    }
                    binding.tvUpdateProgressLabel.text =
                        "正在下载 ${release.tagName}（${p.percent}% · $sizePart${AppUpdater.formatSpeed(p.speedBytesPerSec)} · ${p.mirrorLabel}）"
                    binding.tvValCheckUpdate.text = "下载 ${p.percent}%"
                }
            }
            isUpdatingApp = false
            if (apk != null) {
                binding.pbUpdateDownload.progress = 100
                if (AppUpdater.needsInstallPermission(this@MainActivity)) {
                    binding.tvUpdateProgressLabel.text = "下载完成，请先允许“安装未知应用”后再次点击立即更新"
                    binding.btnUpdateNow.text = "继续安装"
                    binding.tvValCheckUpdate.text = "待授权"
                    AppUpdater.openInstallPermissionSettings(this@MainActivity)
                } else {
                    binding.tvUpdateProgressLabel.text = "下载完成，正在拉起系统安装器..."
                    binding.btnUpdateNow.text = "重新安装"
                    binding.tvValCheckUpdate.text = "安装中"
                    val launched = AppUpdater.installApk(this@MainActivity, apk)
                    if (!launched) {
                        Toast.makeText(this@MainActivity, "调起系统安装器失败，请检查未知来源安装权限", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                binding.tvUpdateProgressLabel.text = "下载失败，请检查网络后点击重试"
                binding.btnUpdateNow.text = "重试下载"
                binding.tvValCheckUpdate.text = "重试 ${release.tagName}"
            }
        }
    }

    companion object {
        private const val HUD_AUTO_HIDE_DELAY_MS = 4_000L
        private const val MAX_LIVE_RECONNECT = 3
        private const val AUDIO_FADE_IN_MS = 220L
        private const val UPDATE_CHECK_INTERVAL_MS = 15L * 60L * 1000L
    }
}
