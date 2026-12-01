package com.cubacupa.mytvbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 扫码等待期间把进程钉住。
 *
 * 115 的登录必须由网页自己完成（登录请求体带签名，第三方代签会被风控挡回
 * 40101017 老乡验证失败），我们只能等页面的 JS 轮询到「已确认」后自己去换 cookie。
 * 可手机端扫码时必然切到 115 App，本 App 一进后台就被系统冻结，页面 JS 停摆，
 * 二维码过期后这次确认就作废了——表现为「App 里说登录成功，回来还是未登录」。
 *
 * 夸克/UC/豆瓣走的是纯 HTTP 轮询，协程自己会接着跑，所以没有这个问题。
 */
class LoginHoldService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(ID, buildNotification(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    companion object {
        private const val ID = 0x115
        private const val CHANNEL = "login_hold"

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, LoginHoldService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, LoginHoldService::class.java))
            } catch (_: Throwable) {
            }
        }

        private fun buildNotification(ctx: Context): Notification {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (nm?.getNotificationChannel(CHANNEL) == null) {
                    nm?.createNotificationChannel(
                        NotificationChannel(CHANNEL, "扫码登录", NotificationManager.IMPORTANCE_LOW)
                            .apply { setShowBadge(false) }
                    )
                }
            }
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_logo_globe)
                .setContentTitle("等待扫码登录")
                .setContentText("扫完码回到 App 即可，别在后台等太久")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setShowWhen(false)
                .build()
        }
    }
}
