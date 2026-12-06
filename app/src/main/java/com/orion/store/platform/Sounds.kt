package com.orion.store.platform

import android.content.Context
import android.app.NotificationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import android.os.SystemClock
import com.orion.store.R
import com.orion.store.data.Settings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.pow

enum class SoundEvent {
    CLICK,
    DIAL_TICK,
    DOCK_SWIPE_UP,
    DOCK_SWIPE_LEFT,
    PULL_REFRESH,
    SEARCH_ACTIVATE,
    SCREENSHOT_SCROLL,
    RECOMMENDED_SCROLL,
    CARD_ROW_SCROLL,
    WISHLIST_ADD,
    DOWNLOAD_START,
    DOWNLOAD_END,
    UPDATE_AVAILABLE,
    APP_INSTALL,
    INSTALL_BLOCKED,
    ORBIT_ADD,
    APP_SUBMIT,
    LEADERBOARD_SUBMIT,
    APK_DELETE,
    APP_UNINSTALL,
    VOLUME_ADJUST,
    AI_SEND,
    AI_RECEIVE,
    AI_ERROR,
}

/** Zero-latency SFX engine backed by a preloaded SoundPool over the 18 bundled mono WAV assets. */
object OrionSounds {
    /** How long the non-tap sounds wait after process start, so their decode never overlaps the first frames. */
    private const val SFX_PRELOAD_DELAY_MS = 1500L
    private val IS_ROBOLECTRIC = "robolectric".equals(Build.FINGERPRINT, ignoreCase = true)
    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orion-sfx-loader").apply { isDaemon = true }
    }
    private val player = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orion-sfx-player").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }
    }
    private val lastAt = AtomicLongArray(SoundEvent.entries.size)
    private val soundIds = ConcurrentHashMap<Int, Int>()
    private val loaded = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var pool: SoundPool? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var clickSuppressUntil = 0L

    private var activeClickStream = 0

    @Volatile
    private var appResources: android.content.res.Resources? = null

    @Volatile
    private var appPackage: String = ""

    @Volatile
    private var audioManager: AudioManager? = null

    @Volatile
    private var notificationManager: NotificationManager? = null

    /** True while the phone is on silent or vibrate, or Do Not Disturb is filtering sounds. */
    private fun phoneIsQuiet(): Boolean {
        val ringer = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        val filter = notificationManager?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
        return ringer != AudioManager.RINGER_MODE_NORMAL ||
            (filter != NotificationManager.INTERRUPTION_FILTER_ALL && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
    }

    private fun rawNameOf(event: SoundEvent): String = when (event) {
        SoundEvent.CLICK -> "ui_click"
        SoundEvent.DIAL_TICK -> "dial_tick"
        SoundEvent.DOCK_SWIPE_UP -> "stacked_pill_nav_up"
        SoundEvent.DOCK_SWIPE_LEFT -> "dock_nav_swipe_left"
        SoundEvent.PULL_REFRESH -> "pull_refresh"
        SoundEvent.SEARCH_ACTIVATE, SoundEvent.AI_SEND -> "search_activate"
        SoundEvent.SCREENSHOT_SCROLL -> "screenshot_scroll"
        SoundEvent.RECOMMENDED_SCROLL -> "recommended_carousel_swipe"
        SoundEvent.CARD_ROW_SCROLL -> "app_card_row_swipe"
        SoundEvent.WISHLIST_ADD -> "wishlist_add"
        SoundEvent.DOWNLOAD_START -> "download_start"
        SoundEvent.DOWNLOAD_END, SoundEvent.UPDATE_AVAILABLE, SoundEvent.AI_RECEIVE -> "update_available"
        SoundEvent.APP_INSTALL -> "app_installed"
        SoundEvent.INSTALL_BLOCKED, SoundEvent.AI_ERROR -> "install_blocked"
        SoundEvent.ORBIT_ADD -> "orbit_add"
        SoundEvent.APP_SUBMIT -> "orion_submit"
        SoundEvent.LEADERBOARD_SUBMIT -> "leaderboard_submit"
        SoundEvent.APK_DELETE -> "apk_delete"
        SoundEvent.APP_UNINSTALL -> "app_uninstall"
        SoundEvent.VOLUME_ADJUST -> "volume_adjust"
    }

    fun resIdOf(event: SoundEvent): Int {
        val res = appResources ?: return 0
        val pkg = appPackage.takeIf { it.isNotEmpty() } ?: return 0
        return res.getIdentifier(rawNameOf(event), "raw", pkg)
    }

    /** Preloads the bundled raw SFX buffers off the main thread once so interactions trigger immediately.
     *  Tap feedback loads at once; the rest wait out the cold-start window: decoding every file put MediaCodec setup
     *  and two SoundDecoder threads inside the first second of each launch, exactly where the first frames need the CPU. */
    fun init(ctx: Context) {
        if (IS_ROBOLECTRIC || initialized) return
        val appCtx = ctx.applicationContext
        appResources = appCtx.resources
        appPackage = appCtx.packageName
        audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        notificationManager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        synchronized(this) {
            if (initialized) return
            initialized = true
        }
        loader.execute {
            runCatching {
                // Media, not sonification: screen recorders capture the media stream, so tagging these
                // as assistance sounds made every recording silent. They now follow the media volume,
                // which is where a UI sound belongs.
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val sp = SoundPool.Builder()
                    .setMaxStreams(4)
                    .setAudioAttributes(attrs)
                    .build()
                sp.setOnLoadCompleteListener { _, sampleId, status ->
                    if (status == 0) loaded += sampleId
                }
                pool = sp
                val all = SoundEvent.entries.map(::resIdOf).filter { it != 0 }.distinct()
                val first = listOf(SoundEvent.CLICK, SoundEvent.DIAL_TICK).map(::resIdOf).filter { resId -> resId != 0 && resId in all }.distinct()
                first.forEach { resId -> soundIds[resId] = sp.load(appCtx, resId, 1) }
                if (all.size > first.size) {
                    runCatching { Thread.sleep(SFX_PRELOAD_DELAY_MS) }
                    (all - first.toSet()).forEach { resId -> soundIds[resId] = sp.load(appCtx, resId, 1) }
                }
            }
        }
    }

    fun isEnabled(s: Settings, event: SoundEvent): Boolean {
        if (!s.soundEnabled) return false
        return when (event) {
            SoundEvent.CLICK -> s.soundClick
            SoundEvent.DIAL_TICK -> s.soundDialTick
            SoundEvent.DOCK_SWIPE_UP, SoundEvent.DOCK_SWIPE_LEFT -> s.soundDockSwitch
            SoundEvent.PULL_REFRESH -> s.soundPullRefresh
            SoundEvent.SEARCH_ACTIVATE -> s.soundSearch
            SoundEvent.SCREENSHOT_SCROLL -> s.soundScreenshot
            SoundEvent.RECOMMENDED_SCROLL -> s.soundRecommendedScroll
            SoundEvent.CARD_ROW_SCROLL -> s.soundCardRowScroll
            SoundEvent.WISHLIST_ADD -> s.soundWishlist
            SoundEvent.DOWNLOAD_START -> s.soundDownloadStart
            SoundEvent.DOWNLOAD_END -> s.soundDownloadEnd
            SoundEvent.UPDATE_AVAILABLE -> s.soundUpdateAvailable
            SoundEvent.APP_INSTALL -> s.soundAppInstall
            SoundEvent.INSTALL_BLOCKED -> s.soundInstallBlocked
            SoundEvent.ORBIT_ADD -> s.soundOrbitAdd
            SoundEvent.APP_SUBMIT -> s.soundAppSubmit
            SoundEvent.LEADERBOARD_SUBMIT -> s.soundLeaderboard
            SoundEvent.APK_DELETE -> s.soundApkDelete
            SoundEvent.APP_UNINSTALL -> s.soundUninstall
            SoundEvent.VOLUME_ADJUST -> s.soundVolumeAdjust
            SoundEvent.AI_SEND, SoundEvent.AI_RECEIVE, SoundEvent.AI_ERROR -> s.aiSounds
        }
    }

    fun play(s: Settings, event: SoundEvent, preview: Boolean = false) {
        if (IS_ROBOLECTRIC) return
        val vol = s.soundVolume.coerceIn(0f, 1f)
        if (vol <= 0.01f) return
        if (!preview && !isEnabled(s, event)) return
        if (!preview && s.soundRespectSilent && phoneIsQuiet()) return
        val sp = pool ?: return
        val sid = soundIds[resIdOf(event)] ?: return
        if (sid !in loaded) return
        val now = SystemClock.elapsedRealtime()
        if (!preview && event == SoundEvent.CLICK && now < clickSuppressUntil) return
        val idx = event.ordinal
        val gap = when (event) {
            SoundEvent.CLICK -> 95L
            SoundEvent.DIAL_TICK -> 45L
            SoundEvent.VOLUME_ADJUST -> 65L
            SoundEvent.SCREENSHOT_SCROLL -> 130L
            SoundEvent.RECOMMENDED_SCROLL -> 140L
            SoundEvent.CARD_ROW_SCROLL -> 115L
            else -> 160L
        }
        val prev = lastAt.get(idx)
        if (!preview && now - prev < gap) return
        if (!lastAt.compareAndSet(idx, prev, now)) return
        if (!preview && event !in setOf(SoundEvent.CLICK, SoundEvent.DIAL_TICK, SoundEvent.SCREENSHOT_SCROLL, SoundEvent.RECOMMENDED_SCROLL, SoundEvent.CARD_ROW_SCROLL)) {
            clickSuppressUntil = now + 150L
        }
        val gain = vol.toDouble().pow(1.4).toFloat().coerceIn(0f, 1f)
        player.execute {
            runCatching {
                if (event == SoundEvent.CLICK || event == SoundEvent.DIAL_TICK) {
                    if (activeClickStream != 0) sp.stop(activeClickStream)
                    activeClickStream = sp.play(sid, gain, gain, 1, 0, 1f)
                } else {
                    if (event != SoundEvent.VOLUME_ADJUST && activeClickStream != 0) {
                        sp.stop(activeClickStream)
                        activeClickStream = 0
                    }
                    sp.play(sid, gain, gain, 2, 0, 1f)
                }
            }
        }
    }
}
