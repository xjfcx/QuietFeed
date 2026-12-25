package dev.quietfeed

internal const val TARGET = "com.ss.android.ugc.aweme"
internal const val SELF = "dev.quietfeed"
internal const val FILE = "quiet_mode_v2"
internal const val KEY = "mode"
internal const val OFF = "off"
internal const val ACCESS = "access"
internal const val ROOT = "root"

// Monotone progress since the last manual reset. No labels or window data cross processes.
internal fun progress(last: Int, report: Int) = if (report in 1..4) maxOf(last,report) else last

// Use the drawing callback only when enough time has passed. A timer covers static windows.
internal class ScanPace {
    private var last = -1000L
    private var changingUntil = -1L
    fun changed(now: Long) { changingUntil = now + 420L }
    fun due(now: Long, immediate: Boolean = false): Boolean {
        val interval = if (now <= changingUntil) 48L else 150L
        if (!immediate && now - last < interval) return false
        last = now
        return true
    }
}

// A depth-first cursor retains only the active path, not a queue of entire video pages.
// Newer children get first chance. A large or changing hierarchy never restarts at node 0
// merely because a UI-thread slice ended.
internal abstract class VisibleWalk<T : Any> {
    private val path = ArrayList<T>()
    private var indices = IntArray(48)
    val pending get() = path.isNotEmpty()
    protected abstract fun count(v: T): Int
    protected abstract fun child(v: T, index: Int): T?
    protected abstract fun attached(v: T): Boolean
    private fun push(v: T) {
        if (path.size == indices.size) indices = indices.copyOf(indices.size * 2)
        indices[path.size] = -2
        path.add(v)
    }
    fun reset() { path.clear() }
    fun visit(root: T, budget: Int, visitNode: (T)->Boolean): Boolean {
        if (path.isEmpty() || path[0] !== root) { reset(); push(root) }
        var steps = 0
        while (path.isNotEmpty() && steps++ < budget) {
            val depth = path.lastIndex
            val node = path[depth]
            val next = indices[depth]
            when {
                !attached(node) -> path.removeAt(depth)
                next == -2 -> {
                    if (visitNode(node)) indices[depth] = count(node) - 1
                    else path.removeAt(depth)
                }
                next < 0 -> path.removeAt(depth)
                else -> {
                    val index = minOf(next,count(node)-1)
                    indices[depth] = index-1
                    if (index >= 0) child(node,index)?.let { push(it) }
                }
            }
        }
        return path.isEmpty()
    }
}

// Do not confuse a transition frame with a sustained failure. Never delay real matches.
internal class ScanResult {
    private var since = -1L
    private var samples = 0
    fun accept(stage: Int, now: Long): Boolean {
        if (stage != 2) { reset(); return true }
        if (since < 0 || now - since > 4000L && samples < 2) { since = now; samples = 0 }
        samples = minOf(3,samples+1)
        return samples >= 3 && now-since >= 850L
    }
    fun reset() { since = -1L; samples = 0 }
}

// Per-window only. No coordinates, identifiers or text are sent to the settings app.
internal data class RailKey(val id: Int, val parent: Int, val slot: Int, val kind: String,
                            val screenWidth: Int, val screenHeight: Int, val x: Int, val y: Int,
                            val width: Int, val height: Int) {
    fun matches(next: RailKey): Boolean =
        id > 0 && slot >= 0 && parent == next.parent && id == next.id && kind == next.kind &&
        slot == next.slot && screenWidth == next.screenWidth && screenHeight == next.screenHeight &&
        kotlin.math.abs(x-next.x) <= width/4 && kotlin.math.abs(y-next.y) <= height/4 &&
        kotlin.math.abs(width-next.width) <= width/5 && kotlin.math.abs(height-next.height) <= height/5
}

internal object Rules {
    private const val N = """(?:\d[\d,，]*(?:\.\d+)?[万亿wWkK]?\+?)"""
    private val heading = Regex("""(?:共)?$N(?:条|个)?评论|(?:全部|热门|最新)?评论(?:[（(]?$N[）)]?)?|评论区|全部评论[（(]$N[）)]""")
    private val button = Regex("""(?:查看|打开)?(?:评论区?|评论按钮|评论[，,]按钮)(?:[,:，。：]?(?:共)?$N(?:条|个)?(?:评论)?)?|$N(?:条|个)?评论""")
    private val input = Regex("""(?:说点什么吧?|留下你的精彩评论吧?|留下你的评论吧?|写下你的评论吧?|写评论|发一条友善的评论吧?|发评论|发表评论|添加评论|友善评论|善语结善缘(?:[，,]?恶言伤人心)?|爱评论的人运气都不差|有爱评论[，,]?说点儿好听的|评论千万条[，,]?友善第一条|我来说两句|说点儿什么吧?)[。.…~～!！]*""")
    private val live = setOf("送礼物", "直播中", "直播间", "退出直播间", "直播购物车", "连麦")
    private fun clean(s: CharSequence?): String {
        if (s == null || s.length > 48) return ""
        return s.toString().filterNot { it.isWhitespace() || it == '\u200b' }
    }
    private val ending = Regex("""[，,。]?(?:双击|点击)(?:查看|打开|进入)(?:全部)?评论区?[。]?$""")
    private val spoken = Regex("""(?:评论区?|查看评论)[，,:：]?(?:共)?$N(?:条|个)?(?:评论)?|(?:共)?$N(?:条|个)?评论""")
    private val knownIds = setOf("comment_button","comment_icon","iv_comment","btn_comment",
        "feed_comment","feed_comment_button","feed_comment_icon","comment_count","comment_container")
    private val countOnly = Regex(N)
    fun blankOrNumber(s: CharSequence?): Boolean =
        s.isNullOrBlank() || (s.length <= 18 && clean(s).matches(countOnly))
    fun entryId(name: String?) = name != null && name in knownIds
    private val actionLabel = Regex("""(?:点击|双击)?(?:查看|打开|进入)?(?:全部)?评论区?[（(]$N(?:条)?[）)]|(?:评论区?|查看评论)[，,:：]?(?:共)?$N(?:条|个)?[，,]?(?:点击|双击)(?:展开|查看|打开)(?:评论区?)?|(?:共)?$N(?:条|个)?评论[，,]?(?:点击|双击)查看""")
    fun entry(s: CharSequence?): Boolean {
        if (s == null || s.length > 48 || !s.contains("评论")) return false
        val v = clean(s).replace(ending,"").trimEnd('，', ',', '。')
            .removeSuffix("按钮").trimEnd('，', ',', '。')
        return v.matches(button) || v.matches(spoken) || v.matches(actionLabel)
    }
    fun compact(left: Int, top: Int, width: Int, height: Int, screenW: Int, screenH: Int, dp: Float): Boolean =
        screenW > 0 && screenH > 0 && width in 1..(126*dp).toInt() && height in 1..(130*dp).toInt() &&
            left + width / 2 in (screenW * (if (screenW > screenH) 0.47 else 0.60)).toInt()..screenW &&
            top + height / 2 in (screenH*0.12).toInt()..(screenH*0.95).toInt()

    // Only widen the size limit for a narrow control in the outer action column.
    fun edge(left: Int, top: Int, w: Int, h: Int, sw: Int, sh: Int, dp: Float): Boolean =
        sw > 0 && sh > 0 && dp > 0 && w >= 18*dp && h >= 18*dp &&
            w <= 154*dp && h <= 154*dp && w <= sw * 0.20 && h <= sh * 0.20 &&
            left + w/2 in (sw * 0.86).toInt()..sw &&
            top + h/2 in (sh * 0.15).toInt()..(sh * 0.91).toInt()

    // Coordinates are relative to the current window, including in split screen.
    class Panel(private val height: Int) {
        private var header = -1
        private var composer = -1
        private var excluded = false
        private var strong = false
        fun observe(s: CharSequence?, y: Int, editable: Boolean = false, rightRail: Boolean = false) {
            val v = clean(s)
            if (v.isEmpty() || y !in 0..height) return
            if (v in live || v == "消息通知" || v == "评论管理") excluded = true
            if (!editable && !rightRail && y < height*0.78 && heading.matches(v)) {
                if (header < 0 || y < header) header = y
                if (v != "评论") strong = true
            }
            if (y > height * 0.48 && input.matches(v)) composer = maxOf(y,composer)
        }
        fun ready() = !excluded && header >= 0 && composer - header > height * 0.13
        fun canReturn() = ready() && strong
        fun close(s: CharSequence?, y: Int): Boolean {
            val v = clean(s).removeSuffix("按钮").trimEnd('，', ',')
            return ready() && (v == "关闭评论区" || v == "关闭评论面板" ||
                (v == "关闭" && kotlin.math.abs(header - y) < height * 0.065))
        }
    }
}

// A persistent panel never causes a sequence of back presses.
internal class Gate {
    private var handled = false
    private var absent = -1L
    private var last = -5000L
    fun allow(visible: Boolean, now: Long): Boolean {
        if (!visible) {
            if (absent == -1L) absent = now
            if (now - absent >= 350) handled = false
            return false
        }
        if (absent != -1L && now - absent >= 350) handled = false
        absent = -1L
        if (handled || now - last < 1100) return false
        handled = true
        last = now
        return true
    }
}