package dev.quietfeed

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*

class MainActivity : Activity() {
    private val ink = "#112E2B"
    private val muted = "#49645F"
    private val green = "#00675D"
    private val paper = "#FFFFFF"
    private val match = -1
    private val wrap = -2
    private lateinit var column: LinearLayout
    private val prefs by lazy { modePrefs() }
    private val version by lazy {
        try { packageManager.getPackageInfo(TARGET,0).versionName ?: "未知版本" }
        catch (_: Exception) { "未检测到" }
    }
    private fun dp(x: Int) = (x * resources.displayMetrics.density + 0.5f).toInt()
    private fun box(fill: String, radius: Int = 20, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(Color.parseColor(fill))
        if (stroke) setStroke(dp(2),Color.parseColor(green))
    }
    private fun LinearLayout.line(s: String, size: Int, color: String = ink, bold: Boolean = false, top: Int = 0): TextView {
        val tv = TextView(this@MainActivity).apply {
            text = s
            textSize = size.toFloat()
            setTextColor(Color.parseColor(color))
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(0f,1.09f)
            includeFontPadding = false
        }
        addView(tv,LinearLayout.LayoutParams(match,wrap).apply { topMargin=dp(top) })
        return tv
    }
    private fun card(fill: String = paper, selected: Boolean = false) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = box(fill,21,selected)
        setPadding(dp(20),dp(18),dp(20),dp(18))
        column.addView(this,LinearLayout.LayoutParams(match,wrap).apply { topMargin=dp(12) })
    }
    private fun LinearLayout.action(label: String, dark: Boolean = false, onTap: () -> Unit) {
        val b = Button(this@MainActivity).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            background = box(if (dark) green else "#D7F7E8",14)
            setTextColor(Color.parseColor(if (dark) paper else green))
            minHeight = dp(49)
            setOnClickListener { onTap() }
        }
        addView(b,LinearLayout.LayoutParams(match,wrap).apply { topMargin=dp(15) })
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val scroller = ScrollView(this)
        val frame = FrameLayout(this)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20),dp(24),dp(20),dp(36))
        }
        frame.addView(column, FrameLayout.LayoutParams(minOf(resources.displayMetrics.widthPixels,dp(620)),wrap,Gravity.CENTER_HORIZONTAL))
        scroller.addView(frame)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            scroller.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(sys.left,sys.top,sys.right,sys.bottom)
                insets
            }
        }
        setContentView(scroller)
    }
    override fun onResume() { super.onResume(); render() }
    private fun openPowerSettings() {
        val uri = android.net.Uri.fromParts("package",packageName,null)
        val screens = listOf(
            Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL",uri).setPackage("com.android.settings"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,uri),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
        )
        for (screen in screens) {
            try { startActivity(screen); return } catch (_: Exception) { /* ROM-specific action unavailable */ }
        }
        Toast.makeText(this,"长按静刷图标，打开应用信息，再检查耗电管理。",Toast.LENGTH_LONG).show()
    }
    private fun setMode(mode: String) {
        if (mode == ACCESS || prefs.getString(KEY,OFF) == ACCESS) PanelService.resetStats()
        prefs.edit().putString(KEY,mode).remove("stage").remove("recent").remove("reason").remove("seen").apply()
        if (mode != ROOT) syncGrant()
        render()
    }
    private fun render() {
        val mode = prefs.getString(KEY, OFF)
        val link = mode == ROOT && syncGrant()
        val seen = prefs.getLong("seen",0L)
        val recent = if (seen > 0) prefs.getInt("recent",0) else 0
        val stamp = if (seen > 0) java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
            .format(java.util.Date(seen)) else ""
        val stage = if (recent == 0) 0 else prefs.getInt("stage",0)
        val restricted = Build.VERSION.SDK_INT >= 28 && runCatching {
            getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        }.getOrDefault(false)
        val detail = when (prefs.getInt("reason",0)) {
            1 -> "识别到评论标识，暂未找到独立的可点击按钮。"
            2 -> "评论标识所在区域过大，已保留，避免连带隐藏其他按钮。"
            3 -> "评论标识位于常见操作区以外，暂未隐藏。"
            4 -> "抖音重新显示了按钮，静刷将再次检查。"
            6 -> "连续检查时遇到异常，静刷正在重试。请查看 LSPosed 日志中 QuietFeed: retry scan 这一行。"
            else -> "已识别到评论标识，仍在确认按钮位置。"
        }
        val bound = PanelService.connected
        column.removeAllViews()
        column.line("静刷",32,ink,true)
        column.line("抖音短视频  /  评论区屏蔽",15,muted,false,3)
        val title = when (mode) {
            ROOT -> when {
                !link -> "无法连接抖音"
                recent == 4 -> "上次已隐藏评论入口"
                recent == 3 -> if (prefs.getInt("reason",0) == 6) "正在重试检测" else "发现评论控件"
                recent == 2 -> "连续未识别入口"
                recent == 1 -> "抖音已连接"
                else -> "等待抖音连接"
            }
            ACCESS -> if (bound) "无障碍已连接" else "等待开启无障碍"
            else -> "屏蔽已关闭"
        }
        card(green).apply {
            line("抖音  $version",13,"#AFF4D9",true)
            line(title,24,paper,true,9)
            line(when (mode) {
                ROOT -> when {
                    !link -> "未能向抖音标准版共享开关。请确认两款应用在同一用户空间，再重新检测。"
                    recent == 4 -> if (prefs.getInt("reason",0) == 5) "已根据之前确认的控件特征识别并隐藏评论入口。" else "抖音最近反馈已隐藏评论入口，切换视频后会继续检查。"
                    recent == 3 -> detail
                    recent == 2 -> "连续检查均未匹配到按钮。如果播放页仍有评论图标，请保留该页截图。"
                    recent == 1 -> "已收到抖音请求。播放短视频几秒后回到这里查看结果。"
                    else -> "请在 LSPosed 中启用静刷，只勾选抖音。强行停止抖音，重新打开刷两条视频后再回到这里。"
                }
                ACCESS -> if (bound) "识别到评论面板后尝试关闭。评论按钮依然可见。" else "请在系统无障碍设置里找到「静刷」并启用。"
                else -> "选一种方式开启。随时可以回来暂停。"
            },14,"#E0F7F1",false,8)
            if (mode == ACCESS && bound) {
                val bits = PanelService.evidence
                val clues = listOf("评论标题","输入区","关闭按钮","回复","点击评论")
                    .filterIndexed { i,_ -> bits and (1 shl i) != 0 }
                val status = when {
                    !PanelService.eventSeen -> "尚未收到抖音事件。打开短视频，点一次评论按钮。"
                    PanelService.nodesSeen == 0 -> "已收到抖音事件，暂未读取到可见控件。"
                    clues.isEmpty() -> "已读取抖音界面，尚未匹配到评论面板。"
                    else -> "本次检测线索  " + clues.joinToString("、")
                }
                line(status,14,"#FFFFFF",true,12)
                val elapsed = PanelService.latencyMs
                if (elapsed >= 0) {
                    line("上次点击到发出收起请求  ${elapsed} 毫秒",15,"#FFFFFF",true,10)
                    line("从抖音上报点击开始计时，不含收起动画。",13,"#C9F5E5",false,4)
                }
                if (PanelService.notice.isNotEmpty()) line(PanelService.notice,14,"#E0F7F1",false,8)
                if (PanelService.eventSeen) line("单次最多读取 " + PanelService.nodesSeen + " 个可见控件，切回静刷时刷新。",13,"#C9F5E5",false,8)
                action("重新检测无障碍") { PanelService.resetStats(); render() }
            }
            if (mode == ROOT) {
                if (stamp.isNotEmpty()) line("最近记录  $stamp" +
                    if (stage == 4 && recent != 4) "  ·  此前成功隐藏过" else "  ·  切回静刷时刷新",
                    13,"#C9F5E5",false,8)
                action("重新检测") { setMode(ROOT) }
            }
            if (mode != OFF) action("关闭屏蔽") { setMode(OFF) }
        }
        column.line("运行方式",18,ink,true,25)
        card(if (mode==ROOT) "#E6F7EE" else paper,mode==ROOT).apply {
            line("LSPosed  ·  隐藏入口",18,ink,true)
            line("从 KSU 的 LSP 模块操作入口或通知打开 LSPosed 管理器，启用静刷并勾选抖音。更新后请强行停止抖音，再重新打开。",14,muted,false,8)
            if (mode == ROOT) action("打开抖音应用信息",true) {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$TARGET"))
                try { startActivity(i) } catch (_: Exception) {
                    Toast.makeText(this@MainActivity,"请在设置 › 应用管理中找到抖音", Toast.LENGTH_LONG).show()
                }
            }
            if (mode!=ROOT) action("使用 LSPosed 模式",true) { setMode(ROOT) }
        }
        card(if (restricted) "#FFF2D9" else paper).apply {
            line(if (restricted) "系统报告后台受限" else "后台运行  ·  可选",17,ink,true)
            line(if (mode == ACCESS) "若无障碍服务在锁屏或切换应用后经常断开，可试着允许静刷在后台运行。"
                else "LSPosed 在抖音内执行屏蔽。切换视频时短暂露出按钮，通常无需放宽后台限制。仅在反复失联时再尝试。",14,muted,false,8)
            line("在静刷的耗电管理中查看「允许后台活动」或「完全允许后台行为」。不同系统名称可能不同，放宽限制可能增加耗电。",13,muted,false,8)
            action("打开静刷耗电设置") { openPowerSettings() }
        }
        card(if (mode==ACCESS) "#E6F7EE" else paper,mode==ACCESS).apply {
            line("无障碍  ·  自动收起",18,ink,true)
            line("无需 Root。读取抖音窗口控件来识别评论面板，优先点击关闭，否则尝试返回一次。可能短暂显示评论或误退。",14,muted,false,8)
            if (mode!=ACCESS) action("使用无障碍模式", true) { setMode(ACCESS) }
            if (mode==ACCESS || bound) action("打开系统无障碍设置") {
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                catch (_: Exception) { Toast.makeText(this@MainActivity,"请在系统设置中搜索无障碍",Toast.LENGTH_LONG).show() }
            }
            if (bound && mode!=ACCESS) line("服务仍连接，当前暂停处理。可在系统设置中关闭。",13,muted,false,10)
        }
        column.line("使用说明",17,ink,true,24)
        column.line("仅针对抖音标准版的短视频。横竖屏、不同版本和自绘控件可能影响识别。若有误操作，请关闭屏蔽并重启抖音。",14,muted,false,8)
        column.line("静刷 1.0  ·  仅本地处理  ·  不保存评论",13,muted,false,16)
    }
}