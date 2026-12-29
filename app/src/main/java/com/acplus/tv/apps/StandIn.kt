package com.acplus.tv.apps

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

object StandIn {
    private const val PATCHWALL = "com.mitv.tvhome"

    fun homeBehind(context: Context, entry: ComponentName): ComponentName? {
        if (entry.packageName != PATCHWALL) return null
        val homes = runCatching {
            context.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(PATCHWALL), 0,
            )
        }.getOrNull().orEmpty().mapNotNull { it.activityInfo }
        if (!foreign(entry.className, PATCHWALL, homes.map { it.name })) return null
        homes.firstOrNull {
            it.exported && (it.permission == null ||
                ContextCompat.checkSelfPermission(context, it.permission) == PackageManager.PERMISSION_GRANTED)
        }?.let { return ComponentName(PATCHWALL, it.name) }
        return homes.firstNotNullOfOrNull { find(context, ComponentName(PATCHWALL, it.name)) }
    }

    fun foreign(entry: String, pkg: String, homes: List<String>): Boolean =
        homes.isNotEmpty() && entry !in homes && !entry.startsWith("$pkg.")

    fun find(context: Context, blocked: ComponentName): ComponentName? {
        val pm = context.packageManager
        val entries = runCatching {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).setPackage(blocked.packageName), 0)
        }.getOrNull().orEmpty().mapNotNull { r ->
            val a = r.activityInfo ?: return@mapNotNull null
            val open = a.exported && (a.permission == null ||
                ContextCompat.checkSelfPermission(context, a.permission) == PackageManager.PERMISSION_GRANTED)
            if (open) a.name else null
        }
        return pick(blocked.className, entries)?.let { ComponentName(blocked.packageName, it) }
    }

    fun pick(blocked: String, open: List<String>): String? =
        open.filter { it != blocked && blocked.startsWith(it) }.maxByOrNull { it.length }
}
