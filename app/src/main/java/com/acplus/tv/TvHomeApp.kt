package com.acplus.tv

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.acplus.tv.apps.YoutubeSubs
import com.acplus.tv.guard.GuardSetup
import com.acplus.tv.ratings.Ratings
import com.acplus.tv.tmdb.TmdbTrending
import com.acplus.tv.wallpaper.Wallpapers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TvHomeApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile
    private var unlockedInitialized = false
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { com.acplus.tv.update.LegacyUpdateTls.installDefault(this) }
        if (GuardSetup.isUserUnlocked(this)) {
            initAfterUnlock()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Direct Boot: defer credential-encrypted SharedPreferences/files until user unlock
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    runCatching { unregisterReceiver(this) }
                    unlockReceiver = null
                    initAfterUnlock()
                }
            }
            unlockReceiver = receiver
            runCatching { registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED)) }
        }
    }

    @Synchronized
    fun initAfterUnlock() {
        if (unlockedInitialized || !GuardSetup.isUserUnlocked(this)) return
        unlockedInitialized = true
        // Move re-fetchable files out of filesDir into cacheDir, before the
        // owners of the moved files init (see CacheMigration).
        runCatching { CacheMigration.run(this) }
        com.acplus.tv.settings.AerialSettings.init(this)
        com.acplus.tv.settings.BilibiliLogin.init(this)
        Wallpapers.init(this)
        TmdbTrending.init(this)
        Ratings.init(this)
        YoutubeSubs.init(this)
        refreshPosterWallAndYoutubeIfStale()
        startSlotTick()
    }

    fun refreshPosterWallAndYoutubeIfStale() {
        if (com.acplus.tv.tmdb.TmdbPosterWall.hasKey(this)) {
            appScope.launch(Dispatchers.IO) {
                val synced = com.acplus.tv.tmdb.TmdbPosterWall.syncPosterUrls(this@TvHomeApp)
                if (synced.isNotEmpty()) {
                    com.acplus.tv.tmdb.TmdbPosterWall.prefetchToDisk(this@TvHomeApp, synced)
                }
            }
        }
        appScope.launch(Dispatchers.IO) { YoutubeSubs.refreshAllIfStale() }
        com.acplus.tv.apps.AppBackgrounds.refreshIndexIfNeeded()
    }

    private fun startSlotTick() {
        appScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val waitMs = (com.acplus.tv.system.RefreshSlots.nextSlotMs(now) - now).coerceAtLeast(1_000L)
                delay(waitMs)
                TmdbTrending.refreshClockTick()
                refreshPosterWallAndYoutubeIfStale()
            }
        }
    }
}
