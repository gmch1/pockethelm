package com.gmch.codexremote

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import androidx.core.net.toUri

/** Opt-in local notices while a connection still exists. No transcript on the lock screen. */
internal object TaskAlerts {
    private const val CHANNEL = "codex-activity"
    fun allowed(context: Context) = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    data class Target(val profile: String, val thread: String)
    private fun token(context: Context): String {
        val prefs = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        return prefs.getString("token", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit { putString("token", it) }
        }
    }

    fun target(context: Context, intent: Intent): Target? {
        if (intent.action != CHANNEL || intent.getStringExtra("token") != token(context)) return null
        return Target(intent.getStringExtra("profile") ?: return null, intent.getStringExtra("thread") ?: return null)
    }

    private fun tag(profile: String, thread: String, waiting: Boolean) =
        com.gmch.codexremote.data.digestParts(profile, thread, waiting.toString())

    fun intent(context: Context, profile: String, thread: String, waiting: Boolean): Intent =
        Intent(context, MainActivity::class.java).setAction(CHANNEL)
            .setData("pockethelm://task/${tag(profile, thread, waiting)}".toUri())
            .putExtra("profile", profile).putExtra("thread", thread).putExtra("token", token(context))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun post(context: Context, waiting: Boolean, profile: String, thread: String) {
        if (thread.isBlank()) return
        if (!allowed(context) || !context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
                .getBoolean("alerts", false)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Codex 任务", NotificationManager.IMPORTANCE_DEFAULT))
        val tag = tag(profile, thread, waiting)
        val open = PendingIntent.getActivity(context, 0, intent(context, profile, thread, waiting),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (waiting) "Codex 需要你处理" else "Codex 回合已结束")
            .setContentText("打开 PocketHelm 查看").setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open).setAutoCancel(true).build()
        manager.notify(tag, if (waiting) 71 else 72, notification)
    }
}
