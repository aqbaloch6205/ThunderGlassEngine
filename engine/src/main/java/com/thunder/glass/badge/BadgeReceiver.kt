package com.thunder.glass.badge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process

/**
 * Broadcast badge APIs that apps and libraries (ShortcutBadger) send:
 *   android.intent.action.BADGE_COUNT_UPDATE   badge_count, badge_count_package_name   (Samsung style / default)
 *   com.sonyericsson.home.action.UPDATE_BADGE  PACKAGE_NAME, MESSAGE, SHOW_MESSAGE
 *   com.anddoes.launcher.COUNTER_CHANGED       package, count                          (Apex)
 *   org.adw.launcher.counter.SEND              PNAME, COUNT                            (ADW)
 * Declare it in the launcher's AndroidManifest (exported, with these actions).
 */
class BadgeReceiver : BroadcastReceiver() {

    companion object {
        @Volatile private var registered = false

        /**
         * Implicit broadcasts do not reach manifest receivers on Android 8+, so the receiver is also registered at runtime
         * (once, from the launcher process). Works without any manifest or sysconfig change.
         */
        fun register(ctx: Context) {
            if (registered) return
            synchronized(this) {
                if (registered) return
                try {
                    val f = android.content.IntentFilter().apply {
                        addAction("android.intent.action.BADGE_COUNT_UPDATE")
                        addAction("com.sonyericsson.home.action.UPDATE_BADGE")
                        addAction("com.anddoes.launcher.COUNTER_CHANGED")
                        addAction("org.adw.launcher.counter.SEND")
                        addAction("com.oppo.unsettledevent")
                        addAction("com.htc.launcher.action.UPDATE_SHORTCUT")
                        addAction("com.htc.launcher.action.SET_NOTIFICATION")
                    }
                    val app = ctx.applicationContext
                    if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(BadgeReceiver(), f, Context.RECEIVER_EXPORTED)
                    else app.registerReceiver(BadgeReceiver(), f)
                    registered = true
                    com.thunder.glass.internal.GlassLog.i("badge receiver registered")
                } catch (t: Throwable) {
                    com.thunder.glass.internal.GlassLog.e("badge receiver register failed", t)
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            val user = Process.myUserHandle().hashCode()
            when (intent.action) {
                "android.intent.action.BADGE_COUNT_UPDATE" -> {
                    val pkg = intent.getStringExtra("badge_count_package_name") ?: return
                    BadgeStore.set(context, pkg, user, intent.getIntExtra("badge_count", 0))
                }
                "com.sonyericsson.home.action.UPDATE_BADGE" -> {
                    val pkg = intent.getStringExtra("com.sonyericsson.home.intent.extra.badge.PACKAGE_NAME") ?: return
                    val show = intent.getBooleanExtra("com.sonyericsson.home.intent.extra.badge.SHOW_MESSAGE", true)
                    val n = intent.getStringExtra("com.sonyericsson.home.intent.extra.badge.MESSAGE")?.toIntOrNull() ?: 0
                    BadgeStore.set(context, pkg, user, if (show) n else 0)
                }
                "com.anddoes.launcher.COUNTER_CHANGED" -> {
                    val pkg = intent.getStringExtra("package") ?: return
                    BadgeStore.set(context, pkg, user, intent.getIntExtra("count", 0))
                }
                "org.adw.launcher.counter.SEND" -> {
                    val pkg = intent.getStringExtra("PNAME") ?: return
                    BadgeStore.set(context, pkg, user, intent.getIntExtra("COUNT", 0))
                }
                "com.oppo.unsettledevent" -> {   // OPPO / ColorOS broadcast (note the OEM's own spelling "pakeageName")
                    val pkg = intent.getStringExtra("pakeageName") ?: intent.getStringExtra("packageName") ?: return
                    BadgeStore.set(context, pkg, user, intent.getIntExtra("number", 0))
                }
                "com.htc.launcher.action.UPDATE_SHORTCUT" -> {
                    val pkg = intent.getStringExtra("packagename") ?: return
                    BadgeStore.set(context, pkg, user, intent.getIntExtra("count", 0))
                }
                "com.htc.launcher.action.SET_NOTIFICATION" -> {
                    val comp = intent.getStringExtra("com.htc.launcher.extra.COMPONENT") ?: return
                    val pkg = comp.substringBefore('/')
                    BadgeStore.set(context, pkg, user, intent.getIntExtra("com.htc.launcher.extra.COUNT", 0))
                }
            }
        } catch (_: Throwable) {
        }
    }
}
