package com.acplus.tv.system

/** Set by Android on the Home it starts for the key (hidden in WindowManagerPolicy). */
const val EXTRA_FROM_HOME_KEY = "android.intent.extra.FROM_HOME_KEY"

/**
 * Android also pauses an activity in front just before its onNewIntent. Paused for less than this,
 * Home was in front when Home was started: Home on Home, whoever started it.
 */
private const val AWAY_MS = 500L

/**
 * Whether a start of Home by [caller] at [now] is SystemUI going back to it from the recent apps:
 * Home out of front since [awayFrom], the screen last off at [screenOffAt] (in uptime).
 */
fun returnsFromRecents(caller: String?, now: Long, awayFrom: Long, screenOffAt: Long, recents: String? = null): Boolean =
    caller != null && (caller == "com.android.systemui" || caller == recents) && now - awayFrom >= AWAY_MS && screenOffAt < awayFrom

/** The package whose recent apps screen this firmware shows, or null where it does not say (before Android 9). */
fun recentsPackage(): String? = runCatching {
    val res = android.content.res.Resources.getSystem()
    val id = res.getIdentifier("config_recentsComponentName", "string", "android")
    if (id == 0) null else res.getString(id).substringBefore('/').ifBlank { null }
}.getOrNull()
