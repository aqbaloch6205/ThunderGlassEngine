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
            }
        } catch (_: Throwable) {
        }
    }
}
