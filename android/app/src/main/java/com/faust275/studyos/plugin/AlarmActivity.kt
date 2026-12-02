package com.faust275.studyos.plugin

/**
 * 强提醒全屏页：setFullScreenIntent 拉起后亮屏、盖在锁屏上，闹钟铃声循环响，
 * 直到用户点「完成」或「5 分钟后再响」。关闭后由 NotifyReceiver 继续/取消补响。
 */
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView

class AlarmActivity : Activity() {

    private var player: MediaPlayer? = null
    private var vib: Vibrator? = null
    private var alarmId = NotifyScheduler.ID_BASE
    private var title = "提醒"
    private var body = ""
    private var route = ""
    private var titleView: TextView? = null
    private var bodyView: TextView? = null
    private var backCallback: android.window.OnBackInvokedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 锁屏上直接点亮并展示（Android 8.1+ 是官方 API，低版本用窗口 flag 兜底）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        applyIntent(intent)

        val content = buildUi()
        // 横屏或长备注时按钮可能被顶出屏幕，外面套一层可滚动容器兜底
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#14161B"))
            addView(
                content,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(scroll)
        startRinging()

        // targetSdk 36 下手势返回不再走 onBackPressed，必须注册系统返回回调
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = android.window.OnBackInvokedCallback {
                finishWith(NotifyScheduler.ACTION_SNOOZE)
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
            )
            backCallback = cb
        }
    }

    private fun applyIntent(from: Intent) {
        alarmId = from.getIntExtra(NotifyScheduler.EXTRA_ID, NotifyScheduler.ID_BASE)
        title = from.getStringExtra(NotifyScheduler.EXTRA_TITLE) ?: "提醒"
        body = from.getStringExtra(NotifyScheduler.EXTRA_BODY) ?: ""
        route = from.getStringExtra(NotifyScheduler.EXTRA_ROUTE) ?: ""
    }

    /** singleTask 下新的强提醒到达会走这里，不接管就会出现「显示新标题、操作旧 id」。 */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return
        val nextId = intent.getIntExtra(NotifyScheduler.EXTRA_ID, NotifyScheduler.ID_BASE)
        if (nextId != alarmId) {
            // 上一条还没被确认，按「完成」收掉，避免它 5 分钟后再补响一次
            sendBroadcast(
                Intent(this, NotifyReceiver::class.java).apply {
                    action = NotifyScheduler.ACTION_DISMISS
                    putExtra(NotifyScheduler.EXTRA_ID, alarmId)
                    putExtra(NotifyScheduler.EXTRA_TITLE, title)
                    putExtra(NotifyScheduler.EXTRA_BODY, body)
                    putExtra(NotifyScheduler.EXTRA_ROUTE, route)
                    putExtra(NotifyScheduler.EXTRA_STRONG, true)
                }
            )
        }
        setIntent(intent)
        applyIntent(intent)
        titleView?.text = title
        bodyView?.let {
            it.text = body
            it.visibility = if (body.isNotEmpty()) View.VISIBLE else View.GONE
        }
        stopRinging()
        startRinging()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#14161B"))
            setPadding(dp(28), dp(40), dp(28), dp(40))
        }
        // 全面屏/挖孔屏上把安全区让出来，避免时间被状态栏或刘海压住
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout()
                )
                v.setPadding(dp(28), dp(40) + bars.top, dp(28), dp(40) + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    dp(28),
                    dp(40) + insets.systemWindowInsetTop,
                    dp(28),
                    dp(40) + insets.systemWindowInsetBottom
                )
            }
            insets
        }

        root.addView(TextClock(this).apply {
            format24Hour = "HH:mm"
            format12Hour = "HH:mm"
            setTextColor(Color.parseColor("#F4EFE4"))
            textSize = 56f
            setTypeface(Typeface.DEFAULT_BOLD)
            fontFeatureSettings = "tnum"
        })

        root.addView(TextView(this).apply {
            text = "日迹 · 强提醒"
            setTextColor(Color.parseColor("#8F877A"))
            textSize = 13f
            letterSpacing = 0.3f
        }, marginTop(dp(6), LinearLayout.LayoutParams.WRAP_CONTENT))

        titleView = TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#F4EFE4"))
            textSize = 26f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(titleView)

        bodyView = TextView(this).apply {
            text = body
            setTextColor(Color.parseColor("#B9B2A4"))
            textSize = 15f
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
            visibility = if (body.isNotEmpty()) View.VISIBLE else View.GONE
        }
        root.addView(bodyView)

        root.addView(button("完成", filled = true).apply {
            setOnClickListener { finishWith(NotifyScheduler.ACTION_DISMISS) }
        }, marginTop(dp(36), dp(56)))

        root.addView(button("完成并打开日迹", filled = false).apply {
            setOnClickListener { dismissAndOpenApp() }
        }, marginTop(dp(12), dp(52)))

        root.addView(button("5 分钟后再响", filled = false).apply {
            setOnClickListener { finishWith(NotifyScheduler.ACTION_SNOOZE) }
        }, marginTop(dp(12), dp(52)))

        root.addView(TextView(this).apply {
            text = "未确认时每 5 分钟自动再响，最多 2 次"
            setTextColor(Color.parseColor("#6E675C"))
            textSize = 12f
            gravity = Gravity.CENTER
        }, marginTop(dp(20), LinearLayout.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun button(label: String, filled: Boolean): TextView {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            if (filled) {
                setColor(Color.parseColor("#B4452F"))
            } else {
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), Color.parseColor("#3A3D45"))
            }
        }
        return TextView(this).apply {
            text = label
            textSize = 16f
            gravity = Gravity.CENTER
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (filled) Color.WHITE else Color.parseColor("#D8D2C6"))
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(
                    Color.parseColor(if (filled) "#33FFFFFF" else "#26FFFFFF")
                ),
                bg,
                null
            )
        }
    }

    private fun marginTop(top: Int, height: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height).apply {
            topMargin = top
        }

    private fun startRinging() {
        player = playRingtone(NotifyScheduler.soundUri(this))
            ?: playRingtone(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))

        vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as? Vibrator
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(longArrayOf(0, 600, 400), 0)
            }
        } catch (_: Exception) { /* 没振动权限就算了 */ }
    }

    /** 用户选的铃声文件可能被删，播放失败时返回 null 交给上层兜底。 */
    private fun playRingtone(uri: android.net.Uri?): MediaPlayer? {
        if (uri == null) return null
        return try {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@AlarmActivity, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun stopRinging() {
        try { player?.stop() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        player = null
        try { vib?.cancel() } catch (_: Exception) { }
        vib = null
    }

    private fun finishWith(action: String) {
        val i = Intent(this, NotifyReceiver::class.java).apply {
            this.action = action
            putExtra(NotifyScheduler.EXTRA_ID, alarmId)
            putExtra(NotifyScheduler.EXTRA_TITLE, title)
            putExtra(NotifyScheduler.EXTRA_BODY, body)
            putExtra(NotifyScheduler.EXTRA_ROUTE, route)
            putExtra(NotifyScheduler.EXTRA_STRONG, true)
        }
        sendBroadcast(i)
        stopRinging()
        finish()
    }

    /** 收掉闹钟后直接进主界面；锁屏时会先要求解锁，符合「按完就去看教材」的预期。 */
    private fun dismissAndOpenApp() {
        sendBroadcast(
            Intent(this, NotifyReceiver::class.java).apply {
                action = NotifyScheduler.ACTION_DISMISS
                putExtra(NotifyScheduler.EXTRA_ID, alarmId)
                putExtra(NotifyScheduler.EXTRA_TITLE, title)
                putExtra(NotifyScheduler.EXTRA_BODY, body)
                putExtra(NotifyScheduler.EXTRA_ROUTE, route)
                putExtra(NotifyScheduler.EXTRA_STRONG, true)
            }
        )
        stopRinging()
        try {
            startActivity(
                Intent(this, com.faust275.studyos.MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    if (route.isNotEmpty()) putExtra(NotifyScheduler.EXTRA_ROUTE, route)
                }
            )
        } catch (_: Exception) { /* 拉不起主界面时至少静音收掉闹钟 */ }
        finish()
    }

    // 返回键按「稍后」处理，避免误触后直接静默，闹钟反而丢了
    // Android 13+ 已注册 OnBackInvokedCallback；这里只兜底旧系统的三键返回
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        finishWith(NotifyScheduler.ACTION_SNOOZE)
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        }
        backCallback = null
        stopRinging()
        super.onDestroy()
    }
}
