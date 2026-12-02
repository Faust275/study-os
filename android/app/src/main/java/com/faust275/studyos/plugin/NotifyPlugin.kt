package com.faust275.studyos.plugin

/**
 * 原生系统闹钟通知插件（Kotlin）
 * --------------------------------------------------
 * Web 侧只能发页面内 toast，锁屏就没了。装成 App 后，提醒改走系统闹钟：
 * index.html 的 scheduleNativeNotifications 会把未来 21 天的上课/待办到期算好，
 * 通过 Capacitor 调到这里，由 AlarmManager 精确排程，到点由 NotifyReceiver 发通知。
 *
 * 与 Web 侧的接口契约（改签名必须先改 index.html 的 scheduleNativeNotifications）：
 *   available()                  -> { notifications: Boolean, exact: Boolean }
 *   requestPermission()          -> { notifications: Boolean, exact: Boolean, granted?: Boolean }（Android 13+ 弹系统授权框后补 granted）
 *   openSettings()               -> 跳系统「通知」设置页
 *   schedule({ items: [...] })   -> { scheduled: Int, skipped: Int, exact: Boolean }（skipped 为未排入条数）
 *     items 元素：{ id:int, at:long(毫秒时间戳), title:String, body:String, strong?:Boolean }
 *   cancelAll()                  -> { cancelled: true }
 *   scheduleTimer({ at, title, body, route, strong? }) -> { scheduled: Boolean }（专注计时专用，ID 1500 独立于课表排程）
 *   cancelTimer()                -> { cancelled: true }
 *   openFullScreenSettings()     -> 跳 Android 14+「全屏通知」特殊权限页（低版本回通知设置）
 *   openExactAlarmSettings()     -> 跳 Android 12+「闹钟和提醒」精确排程权限页（低版本回应用详情）
 *   pickSound()                  -> 弹系统铃声选择器，选中后渠道按新铃声重建（返回 { uri, title, default }）
 *   testStrong()                 -> 5 秒后发一条独立 ID 的强提醒，用于当场验通通知/全屏/铃声链路
 *
 * 重启/覆盖安装后闹钟会被系统清空，BootReceiver 会读这里缓存的 items 重新排一遍。
 */
import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.result.ActivityResult
import com.faust275.studyos.MainActivity
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import org.json.JSONArray
import org.json.JSONObject

/** 排程逻辑集中在这里，插件和开机接收器共用一份。 */
object NotifyScheduler {
    // v2 渠道：闹钟声道（静音也响），旧渠道 cp_remind 建好后属性不可改，只能换新 ID
    const val CHANNEL_ID = "cp_remind_v2"
    const val CHANNEL_PREFIX = "cp_remind_"
    // 强提醒全屏页自己循环播放铃声 + 振动，通知渠道必须静音，否则两套声音叠在一起
    const val CHANNEL_SILENT = "cp_remind_quiet"
    const val EXTRA_TITLE = "cp_title"
    const val EXTRA_BODY = "cp_body"
    const val EXTRA_ID = "cp_id"
    const val EXTRA_ROUTE = "cp_route"
    const val EXTRA_STRONG = "cp_strong"
    const val EXTRA_REPEAT = "cp_repeat"
    const val ACTION_SNOOZE = "com.faust275.studyos.NOTIFY_SNOOZE"
    const val ACTION_DISMISS = "com.faust275.studyos.NOTIFY_DISMISS"

    // setAlarmClock 会让状态栏/锁屏长期显示「下一个闹钟」，远期提醒改用普通精确排程
    const val ALARM_CLOCK_HORIZON_MS = 48 * 60 * 60 * 1000L

    // 未点「知道了」时，每 5 分钟再响一次，最多补 2 次
    const val REPEAT_INTERVAL_MS = 5 * 60 * 1000L
    const val REPEAT_MAX = 2

    // Android 系统限制单应用并发 AlarmManager 闹钟上限 MAX_ALARMS_PER_UID = 500；
    // 与前端 scheduleNativeNotifications 的 1001…1489 对齐（上限 489 条 + 专注闹钟 1 条 = 490 条预算，勿扩上限）
    const val ID_BASE = 1000
    const val ID_MAX = 1490
    // 专注计时用独立 ID：必须落在 ID_BASE..ID_MAX 之外，否则 schedule()/cancelAll() 会把它一起清掉
    const val TIMER_ID = 1500
    // 设置页「试响」用独立 ID，不能占用 TIMER_ID，否则会顶掉正在进行的专注结束闹钟
    const val TEST_ID = 1600

    private const val PREFS = "cp_notify"
    private const val KEY_ITEMS = "items"
    private const val KEY_SOUND = "sound"
    private const val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    fun alarmManager(ctx: Context): AlarmManager? =
        ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun notificationManager(ctx: Context): NotificationManager? =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    fun notificationsEnabled(ctx: Context): Boolean {
        val nm = notificationManager(ctx) ?: return false
        // minSdk 26，areNotificationsEnabled 从 API 24 就有；不能用版本号把它短接掉，
        // 否则 Android 8–12 用户手动关闭通知后仍会显示“排程成功”。
        return nm.areNotificationsEnabled()
    }

    fun canScheduleExact(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return alarmManager(ctx)?.canScheduleExactAlarms() ?: false
    }

    /** 全屏通知（覆盖锁屏亮屏）在 Android 14+ 是单独的「特殊应用权限」。 */
    fun canUseFullScreen(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        return notificationManager(ctx)?.canUseFullScreenIntent() ?: false
    }

    /** 全屏响铃页与通知渠道共用的铃声：用户选过就用选的，否则系统默认闹钟声。 */
    fun soundUri(ctx: Context): Uri? {
        val saved = try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SOUND, null)
        } catch (e: Exception) { null }
        if (!saved.isNullOrEmpty()) {
            val u = try { Uri.parse(saved) } catch (e: Exception) { null }
            if (u != null) return u
        }
        return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
    }

    /** 传 null 恢复默认闹钟铃声。 */
    fun setSoundUri(ctx: Context, uri: Uri?) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_SOUND, uri?.toString() ?: "")
                .apply()
        } catch (e: Exception) { /* 忽略 */ }
    }

    /**
     * 通知渠道的声音创建后不可修改，选铃声只能换新渠道 ID。
     * 默认铃声沿用 cp_remind_v2；自定义铃声按 URI 哈希单独开一条。
     */
    fun channelId(ctx: Context): String {
        val saved = try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SOUND, null)
        } catch (e: Exception) { null }
        if (saved.isNullOrEmpty()) return CHANNEL_ID
        return CHANNEL_PREFIX + "s" + Integer.toHexString(saved.hashCode())
    }

    /** 通知渠道：Android 8+ 不建渠道，通知根本不会显示。 */
    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notificationManager(ctx) ?: return
        val id = channelId(ctx)
        if (nm.getNotificationChannel(id) == null) {
            val sound = soundUri(ctx)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            nm.createNotificationChannel(
                NotificationChannel(id, "上课、待办与闹钟提醒", NotificationManager.IMPORTANCE_HIGH)
                    .apply {
                        description = "按系统闹钟标准响铃：静音也响，未确认每 5 分钟再提醒"
                        setSound(sound, attrs)
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0, 450, 200, 450)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
            )
        }
        // 全屏页发声时通知走静音渠道，避免渠道铃声和 MediaPlayer 双响
        if (nm.getNotificationChannel(CHANNEL_SILENT) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_SILENT, "强提醒（响铃页发声）", NotificationManager.IMPORTANCE_HIGH)
                    .apply {
                        description = "全屏响铃页自己播放铃声和振动，通知本身静音"
                        setSound(null, null)
                        enableVibration(false)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
            )
        }
        // 换过铃声后，清掉旧渠道，避免系统设置里堆一串同名渠道（静音渠道常驻保留）
        try {
            nm.notificationChannels.forEach { ch ->
                if (ch.id != id && ch.id != CHANNEL_SILENT && ch.id.startsWith(CHANNEL_PREFIX)) {
                    nm.deleteNotificationChannel(ch.id)
                }
            }
        } catch (_: Exception) { /* 忽略 */ }
    }

    /** 状态栏/锁屏「下一个闹钟」用的入口 PendingIntent。 */
    private fun showIntent(ctx: Context): PendingIntent? {
        val open = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(ctx, 0, open, PI_FLAGS)
    }

    /** 精确排程优先用闹钟语义（setAlarmClock），系统会当成闹钟对待，最不容易被推迟。 */
    private fun armExact(ctx: Context, am: AlarmManager, at: Long, pi: PendingIntent) {
        val show = showIntent(ctx)
        if (show != null) {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    /** 供 NotifyReceiver 补排重复提醒：精确权限在就排，强提醒用闹钟语义，普通补响不占状态栏闹钟图标。 */
    fun armAt(ctx: Context, at: Long, pi: PendingIntent, strong: Boolean = false) {
        val am = alarmManager(ctx) ?: return
        try {
            if (canScheduleExact(ctx)) {
                if (strong) armExact(ctx, am, at, pi)
                else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setWindow(AlarmManager.RTC_WAKEUP, at - 30_000L, 60_000L, pi)
            }
        } catch (_: SecurityException) {
            // ROM 限制排程时放弃这一条，别让接收器崩掉
        }
    }

    /** 按 id 取消（PendingIntent 匹配不看 extras，和排程时同一个 id 即可命中）。 */
    fun cancelAlarm(ctx: Context, id: Int) {
        val am = alarmManager(ctx) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, id, Intent(ctx, NotifyReceiver::class.java), PI_FLAGS
        ) ?: return
        try { am.cancel(pi) } catch (_: Exception) { /* 忽略 */ }
    }

    private fun pendingIntent(
        ctx: Context, id: Int, title: String, body: String,
        route: String = "", strong: Boolean = false, repeat: Int = 0
    ): PendingIntent? {
        val intent = Intent(ctx, NotifyReceiver::class.java).apply {
            putExtra(EXTRA_ID, id)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_BODY, body)
            putExtra(EXTRA_ROUTE, route)
            putExtra(EXTRA_STRONG, strong)
            putExtra(EXTRA_REPEAT, repeat)
        }
        return PendingIntent.getBroadcast(ctx, id, intent, PI_FLAGS)
    }

    /** 供 NotifyReceiver 重排：同 id 的 PendingIntent，只换 repeat 计数。 */
    fun pendingRepeat(
        ctx: Context, id: Int, title: String, body: String,
        route: String, strong: Boolean, repeat: Int
    ): PendingIntent? = pendingIntent(ctx, id, title, body, route, strong, repeat)

    /** 设置页试响：用独立 TEST_ID 排 5 秒后的一条强提醒，不碰课表排程和专注闹钟。 */
    fun scheduleTest(ctx: Context): Boolean {
        if (!notificationsEnabled(ctx)) return false
        ensureChannel(ctx)
        val pi = pendingRepeat(
            ctx, TEST_ID, "强提醒测试",
            "能看到这条说明通知链路正常；锁屏后应亮屏响铃，点「完成」结束。",
            "today", true, 0
        ) ?: return false
        armAt(ctx, System.currentTimeMillis() + 5000, pi, true)
        return true
    }

    /** 把一批提醒排进系统闹钟，返回成功排入的条数。 */
    fun schedule(ctx: Context, items: JSONArray): Int {
        val am = alarmManager(ctx) ?: return 0
        // 先清掉上一轮排程，避免条目变少后旧闹钟仍在后台响
        cancelAll(ctx)
        if (!notificationsEnabled(ctx)) return 0
        ensureChannel(ctx)
        val exact = canScheduleExact(ctx)
        var ok = 0
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            val id = it.optInt("id", ID_BASE + i)
            if (id < ID_BASE || id >= ID_MAX) continue
            val at = it.optLong("at", 0L)
            if (at <= System.currentTimeMillis()) continue
            val strong = it.optBoolean("strong", false)
            val pi = pendingIntent(
                ctx, id,
                it.optString("title", "提醒"),
                it.optString("body", ""),
                it.optString("route", ""),
                strong
            ) ?: continue
            try {
                if (exact) {
                    // 只有近 48 小时的强提醒才用闹钟语义；普通提醒（如 23:30）不常驻状态栏闹钟图标
                    if (strong && at - System.currentTimeMillis() <= ALARM_CLOCK_HORIZON_MS) {
                        armExact(ctx, am, at, pi)
                    } else {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                    }
                } else {
                    // 没有精确闹钟权限时退化为窗口闹钟，保底能响
                    am.setWindow(AlarmManager.RTC_WAKEUP, at - 30_000L, 60_000L, pi)
                }
                ok++
            } catch (se: SecurityException) {
                // 个别 ROM 会限制闹钟排程，跳过这一条，别让整次同步崩掉
            }
        }
        return ok
    }

    fun cancelAll(ctx: Context) {
        val am = alarmManager(ctx) ?: return
        val cancelled = HashSet<Int>()
        val raw = loadItems(ctx)
        if (raw != null) {
            val arr = try { JSONArray(raw) } catch (_: Exception) { null }
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optInt("id", -1) ?: -1
                    if (id < ID_BASE || id >= ID_MAX) continue
                    val pi = pendingIntent(ctx, id, "", "") ?: continue
                    try { am.cancel(pi); cancelled.add(id) } catch (_: Exception) { /* 忽略 */ }
                }
            }
        }
        // 固定区间兜底：清理旧版本遗留或异常中断产生的孤儿闹钟（不影响独立专注闹钟 TIMER_ID=1500）
        for (id in ID_BASE until ID_MAX) {
            if (id in cancelled) continue
            val pi = pendingIntent(ctx, id, "", "") ?: continue
            try { am.cancel(pi) } catch (_: Exception) { /* 忽略 */ }
        }
    }

    /**
     * 专注计时到点提醒：独立于 21 天课表排程，不写 items 缓存。
     * 进程被杀/重启后闹钟随系统清空，由前端恢复计时时重新排一次。
     */
    fun scheduleTimer(ctx: Context, at: Long, title: String, body: String, route: String, strong: Boolean): Boolean {
        val am = alarmManager(ctx) ?: return false
        if (at <= System.currentTimeMillis()) return false
        if (!notificationsEnabled(ctx)) {
            cancelTimer(ctx)
            return false
        }
        ensureChannel(ctx)
        val pi = pendingIntent(ctx, TIMER_ID, title, body, route, strong) ?: return false
        return try {
            if (canScheduleExact(ctx)) {
                if (strong) armExact(ctx, am, at, pi)
                else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setWindow(AlarmManager.RTC_WAKEUP, at - 30_000L, 60_000L, pi)
            }
            true
        } catch (e: SecurityException) {
            false
        }
    }

    fun cancelTimer(ctx: Context) {
        val am = alarmManager(ctx) ?: return
        val pi = pendingIntent(ctx, TIMER_ID, "", "") ?: return
        try { am.cancel(pi) } catch (e: Exception) { /* 忽略 */ }
    }

    fun saveItems(ctx: Context, json: String?) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_ITEMS, json ?: "[]").apply()
        } catch (e: Exception) { /* 忽略 */ }
    }

    fun loadItems(ctx: Context): String? = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ITEMS, null)
    } catch (e: Exception) { null }

    /**
     * 开机 / 覆盖安装后重排：系统会清空 AlarmManager，这里从缓存把未来事件重新排一遍。
     * 过期的条目由 schedule() 自己过滤。
     */
    fun reapply(ctx: Context) {
        val raw = loadItems(ctx) ?: return
        val arr = try { JSONArray(raw) } catch (e: Exception) { JSONArray() }
        if (arr.length() == 0) return
        if (!notificationsEnabled(ctx)) return
        schedule(ctx, arr)
    }
}

@CapacitorPlugin(
    name = "Notify",
    permissions = [
        Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "notifications")
    ]
)
class NotifyPlugin : Plugin() {

    @PluginMethod
    fun available(call: PluginCall) {
        call.resolve(status())
    }

    @PluginMethod
    fun requestPermission(call: PluginCall) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            call.resolve(status())
            return
        }
        if (getPermissionState("notifications") == PermissionState.GRANTED) {
            call.resolve(status())
            return
        }
        requestPermissionForAlias("notifications", call, "notificationsCallback")
    }

    @PermissionCallback
    private fun notificationsCallback(call: PluginCall) {
        val granted = getPermissionState("notifications") == PermissionState.GRANTED
        if (granted) {
            // 刚授权就补排一次，用户不用再点「重排」
            NotifyScheduler.reapply(context)
        }
        val ret = status()
        ret.put("granted", granted)
        call.resolve(ret)
    }

    @PluginMethod
    fun openSettings(call: PluginCall) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:" + context.packageName)
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            call.resolve()
        } catch (e: Exception) {
            call.reject("无法打开通知设置", e)
        }
    }

    /** Android 14+「特殊应用权限 → 全屏通知」；低版本直接回通知设置页。 */
    @PluginMethod
    fun openFullScreenSettings(call: PluginCall) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= 34) {
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                    data = Uri.parse("package:" + context.packageName)
                }
            } else {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            call.resolve()
        } catch (e: Exception) {
            call.reject("无法打开全屏通知设置", e)
        }
    }

    /** Android 12+「闹钟和提醒」特殊权限页；没有精确排程就只能退化为窗口闹钟。 */
    @PluginMethod
    fun openExactAlarmSettings(call: PluginCall) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                    data = Uri.parse("package:" + context.packageName)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:" + context.packageName)
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            call.resolve()
        } catch (e: Exception) {
            call.reject("无法打开精确闹钟设置", e)
        }
    }

    /** 系统铃声选择器：只改声音，不动排程；选中后立刻重建渠道，系统设置里能马上看到新铃声。 */
    @PluginMethod
    fun pickSound(call: PluginCall) {
        try {
            val current = NotifyScheduler.soundUri(context)
            val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "选择提醒铃声")
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                putExtra(
                    RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI,
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                )
                if (current != null) {
                    putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, current)
                }
            }
            startActivityForResult(call, intent, "soundPicked")
        } catch (e: Exception) {
            call.reject("无法打开铃声选择器", e)
        }
    }

    @ActivityCallback
    private fun soundPicked(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        if (result.resultCode != Activity.RESULT_OK) {
            call.resolve(JSObject().put("cancelled", true))
            return
        }
        val data = result.data
        val picked: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        }
        if (picked == null) {
            call.resolve(JSObject().put("cancelled", true))
            return
        }
        // 选「默认」时清掉自定义值，渠道回到 cp_remind_v2
        val defaultUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val isDefault = defaultUri != null && picked.toString() == defaultUri.toString()
        NotifyScheduler.setSoundUri(context, if (isDefault) null else picked)
        NotifyScheduler.ensureChannel(context)
        val title = try {
            RingtoneManager.getRingtone(context, picked)?.getTitle(context)
        } catch (e: Exception) { null }
        call.resolve(
            JSObject()
                .put("uri", picked.toString())
                .put("title", title ?: "系统默认闹钟")
                .put("default", isDefault)
        )
    }

    @PluginMethod
    fun schedule(call: PluginCall) {
        val items: JSArray = call.getArray("items") ?: JSArray()
        if (!NotifyScheduler.notificationsEnabled(context)) {
            // 权限没开：清掉可能残留的旧闹钟，把清单留着，用户去授权后 BootReceiver/下次启动还能补排
            NotifyScheduler.cancelAll(context)
            NotifyScheduler.saveItems(context, items.toString())
            call.resolve(JSObject().put("scheduled", 0).put("skipped", items.length())
                .put("exact", NotifyScheduler.canScheduleExact(context)))
            return
        }
        val n = NotifyScheduler.schedule(context, items)
        NotifyScheduler.saveItems(context, items.toString())
        call.resolve(JSObject().put("scheduled", n).put("skipped", items.length() - n)
            .put("exact", NotifyScheduler.canScheduleExact(context)))
    }

    @PluginMethod
    fun cancelAll(call: PluginCall) {
        NotifyScheduler.cancelAll(context)
        NotifyScheduler.saveItems(context, "[]")
        call.resolve(JSObject().put("cancelled", true))
    }

    /** 专注计时：开始/恢复时排一条到点提醒，暂停/结束/重置时取消。 */
    @PluginMethod
    fun scheduleTimer(call: PluginCall) {
        val at = call.getLong("at") ?: 0L
        val title = call.getString("title") ?: "专注结束"
        val body = call.getString("body") ?: ""
        val route = call.getString("route") ?: ""
        val strong = call.getBoolean("strong") ?: false
        val ok = NotifyScheduler.scheduleTimer(context, at, title, body, route, strong)
        call.resolve(JSObject().put("scheduled", ok))
    }

    @PluginMethod
    fun cancelTimer(call: PluginCall) {
        NotifyScheduler.cancelTimer(context)
        call.resolve(JSObject().put("cancelled", true))
    }

    /** 设置页「5 秒后试响」：走与真实强提醒相同的排程，用来当场验通通知/全屏/铃声链路。 */
    @PluginMethod
    fun testStrong(call: PluginCall) {
        call.resolve(JSObject().put("scheduled", NotifyScheduler.scheduleTest(context)))
    }

    private fun status(): JSObject {
        val soundTitle = try {
            NotifyScheduler.soundUri(context)?.let {
                RingtoneManager.getRingtone(context, it)?.getTitle(context)
            }
        } catch (e: Exception) { null }
        return JSObject()
            .put("notifications", NotifyScheduler.notificationsEnabled(context))
            .put("exact", NotifyScheduler.canScheduleExact(context))
            .put("fullScreen", NotifyScheduler.canUseFullScreen(context))
            .put("soundTitle", soundTitle ?: "系统默认闹钟")
    }
}

/**
 * Manifest 里声明的 .plugin.NotifyReceiver —— 闹钟到点后由它把通知发出去。
 */
class NotifyReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        val nm = NotifyScheduler.notificationManager(ctx) ?: return
        val id = intent.getIntExtra(NotifyScheduler.EXTRA_ID, NotifyScheduler.ID_BASE)
        val title = intent.getStringExtra(NotifyScheduler.EXTRA_TITLE) ?: "提醒"
        val body = intent.getStringExtra(NotifyScheduler.EXTRA_BODY) ?: ""
        val route = intent.getStringExtra(NotifyScheduler.EXTRA_ROUTE) ?: ""
        val strong = intent.getBooleanExtra(NotifyScheduler.EXTRA_STRONG, false)
        val repeat = intent.getIntExtra(NotifyScheduler.EXTRA_REPEAT, 0)

        // 通知 / 全屏响铃页上的按钮：完成 = 收掉并取消剩余补响；稍后 = 10 分钟后再来一次
        when (intent.action) {
            NotifyScheduler.ACTION_DISMISS -> {
                nm.cancel(id)
                NotifyScheduler.cancelAlarm(ctx, id)
                return
            }
            NotifyScheduler.ACTION_SNOOZE -> {
                nm.cancel(id)
                val again = NotifyScheduler.pendingRepeat(ctx, id, title, body, route, strong, 0)
                // 强提醒页写的是「5 分钟后再响」，普通通知写的是 10 分钟，按来源区分
                val delay = if (strong) NotifyScheduler.REPEAT_INTERVAL_MS else 10 * 60 * 1000L
                if (again != null) NotifyScheduler.armAt(ctx, System.currentTimeMillis() + delay, again, strong)
                return
            }
        }

        NotifyScheduler.ensureChannel(ctx)
        if (!NotifyScheduler.notificationsEnabled(ctx)) return

        // 息屏/锁屏时系统会直接拉起全屏页，通知保持静音；亮屏已解锁时通常只弹横幅，必须靠渠道出声
        val power = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val keyguard = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val screenOn = power?.isInteractive ?: true
        val locked = keyguard?.isKeyguardLocked ?: false
        val fsReady = strong && NotifyScheduler.canUseFullScreen(ctx) && (!screenOn || locked)
        val quiet = fsReady

        // 没人点「完成」就每 5 分钟再响一次（最多 REPEAT_MAX 次）；专注计时与试响不补响
        if (id != NotifyScheduler.TIMER_ID && id != NotifyScheduler.TEST_ID && repeat < NotifyScheduler.REPEAT_MAX) {
            val next = NotifyScheduler.pendingRepeat(ctx, id, title, body, route, strong, repeat + 1)
            if (next != null) {
                NotifyScheduler.armAt(ctx, System.currentTimeMillis() + NotifyScheduler.REPEAT_INTERVAL_MS, next, strong)
            }
        }

        val channel = if (quiet) NotifyScheduler.CHANNEL_SILENT else NotifyScheduler.channelId(ctx)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(ctx, channel)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(ctx)
        }
        builder
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setDeleteIntent(
                actionIntent(ctx, id, NotifyScheduler.ACTION_DISMISS, title, body, route, strong, 4)
            )

        if (fsReady) {
            // 强提醒：息屏/锁屏时由全屏页接管声音，一直响到用户点「完成」；重复闹钟继续补响
            val fs = Intent(ctx, AlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(NotifyScheduler.EXTRA_ID, id)
                putExtra(NotifyScheduler.EXTRA_TITLE, title)
                putExtra(NotifyScheduler.EXTRA_BODY, body)
                putExtra(NotifyScheduler.EXTRA_ROUTE, route)
                putExtra(NotifyScheduler.EXTRA_STRONG, true)
            }
            val fsPi = PendingIntent.getActivity(
                ctx, id * 10 + 3, fs,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setContentIntent(fsPi)
            builder.setFullScreenIntent(fsPi, true)
            builder.setOngoing(true)
            builder.setAutoCancel(false)
            builder.addAction(
                android.R.drawable.ic_lock_idle_alarm, "完成",
                actionIntent(ctx, id, NotifyScheduler.ACTION_DISMISS, title, body, route, strong, 2)
            )
        } else {
            // 普通档 / 亮屏状态下的强提醒：横幅 + 闹钟铃声；
            // contentIntent 必须是 Activity（Android 12+ 禁止通知广播跳板拉页），由 MainActivity 读 cp_id 收掉补响
            val open = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(NotifyScheduler.EXTRA_ID, id)
                if (route.isNotEmpty()) putExtra(NotifyScheduler.EXTRA_ROUTE, route)
            }
            builder.setContentIntent(
                PendingIntent.getActivity(
                    ctx, id, open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            builder.setAutoCancel(true)
            builder.addAction(
                android.R.drawable.ic_popup_reminder,
                if (strong) "5 分钟后再提醒" else "10 分钟后再提醒",
                actionIntent(ctx, id, NotifyScheduler.ACTION_SNOOZE, title, body, route, strong, 1)
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel, "知道了",
                actionIntent(ctx, id, NotifyScheduler.ACTION_DISMISS, title, body, route, strong, 2)
            )
        }
        nm.notify(id, builder.build())
    }

    private fun actionIntent(
        ctx: Context, id: Int, action: String,
        title: String, body: String, route: String, strong: Boolean, slot: Int
    ): PendingIntent {
        val i = Intent(ctx, NotifyReceiver::class.java).apply {
            this.action = action
            putExtra(NotifyScheduler.EXTRA_ID, id)
            putExtra(NotifyScheduler.EXTRA_TITLE, title)
            putExtra(NotifyScheduler.EXTRA_BODY, body)
            putExtra(NotifyScheduler.EXTRA_ROUTE, route)
            putExtra(NotifyScheduler.EXTRA_STRONG, strong)
        }
        return PendingIntent.getBroadcast(
            ctx, id * 10 + slot, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/**
 * 开机 / 覆盖安装后重排闹钟。系统重启会清空 AlarmManager，
 * 没有这个接收器，用户重启一次手机就再也收不到提醒。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                try { NotifyScheduler.reapply(context) } catch (e: Exception) { /* 忽略 */ }
            }
        }
    }
}
