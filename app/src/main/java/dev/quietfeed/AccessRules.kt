package dev.quietfeed

// Non-root matching only. Coordinates are thousandths of the current window.
// Keep boolean evidence and geometry, never the contents of a comment.
internal class AccessPanel(private val clicked: Boolean) {
    companion object {
        private const val N = """\d[\d,，]*(?:\.\d+)?[万亿wWkK]?\+?"""
        private val heading = Regex("""(?:共)?$N(?:条|个)?评论|(?:全部|热门|最新)?评论(?:区)?(?:[·，,:：|（(]?(?:共)?$N(?:条|个)?[）)]?)?|暂无评论|还没有评论|评论列表""")
        private val prompt = Regex("""(?:[来快]?说点[儿啥]?(?:什么)?吧?|说两句吧?|(?:写|发)(?:下|条|一条|个|表|送)?(?:你的|一条)?(?:精彩|友善|友好)?(?:的)?评论吧?|留下(?:你的)?(?:精彩|友善)?评论吧?|(?:添加|输入)评论|我(?:也)?来说两句|我来评(?:论)?一句|友善评论|善语结善缘(?:[，,]?恶言伤人心)?|爱评论的人运气都不差|有爱评论[，,]?说点儿好听的|评论千万条[，,]?友善第一条|评论一下吧?|快来抢沙发|快来发表你的评论吧?|抢首评)[。.…~～!！]*""")
        private val reply = Regex("""回复|(?:展开|查看|展开更多|查看全部)${N}条回复|展开回复|收起回复|展开更多回复""")
        private val blocked = setOf("送礼物","退出直播间","直播间","直播购物车","连麦","消息通知","评论管理","评论和@","回复我的","评论与@","我的评论")
        private fun clean(s: CharSequence?): String {
            if (s == null || s.length > 60) return ""
            return s.toString().filterNot { it.isWhitespace() || it == '\u200b' }
                .trimEnd('，',',','。').removeSuffix("按钮").removeSuffix("标题").trimEnd('，',',','。')
        }
        fun closeType(s: CharSequence?) = when (clean(s)) {
            "关闭评论区","收起评论区","关闭评论面板","关闭评论列表","关闭评论","收起评论" -> 2
            "关闭","关闭弹窗","收起面板" -> 1
            else -> 0
        }
    }

    private var header = -1
    private var strong = false
    private var composer = -1
    private var editor = -1
    private var explicitClose = false
    private val replies = HashSet<Int>()
    private val closeRows = HashSet<Int>()
    private var empty = false
    var excluded = false
        private set
    fun observe(s: CharSequence?, x: Int, y: Int, editable: Boolean = false, clickable: Boolean = false) {
        if (x !in 0..1000 || y !in 0..1000) return
        if (editable && y >= 540) editor = maxOf(editor,y)
        val v = clean(s)
        if (v.isEmpty()) return
        if (v in blocked) excluded = true
        if (!editable && y < 790 && !(x > 880 && (y > 250 || clickable)) && heading.matches(v)) {
            if (header < 0 || y < header) header = y
            if (v != "评论") strong = true
            if (v == "暂无评论" || v == "还没有评论") empty = true
        }
        if (y > 475 && prompt.matches(v)) composer = maxOf(composer,y)
        if (reply.matches(v)) replies.add(y / 24)
        when (closeType(s)) {
            2 -> explicitClose = true
            1 -> closeRows.add(y)
        }
    }
    private fun near(y: Int) = header >= 0 && kotlin.math.abs(header-y) <= 76
    private fun paired(y: Int) = header >= 0 && y - header >= 125
    private fun replyCount() = replies.count { it*24 > header+35 }
    private fun nearClose() = closeRows.any { near(it) }
    fun ready(): Boolean {
        if (excluded) return false
        if (explicitClose && (header >= 0 || composer >= 0 || clicked)) return true
        if (header < 0) return false
        if (paired(composer) && (strong || clicked || nearClose() || replyCount() > 0)) return true
        if (!strong && !clicked) return false
        if (paired(editor) && (nearClose() || clicked || replyCount() > 0)) return true
        if (replyCount() >= 2 && (strong || clicked || nearClose())) return true
        return (clicked || empty) && nearClose() && (strong || replyCount() > 0)
    }
    fun safeClose(kind: Int, y: Int) = ready() && (kind == 2 || (kind == 1 && near(y)))
    fun safeBack(): Boolean = ready() && (explicitClose ||
        (strong && (paired(composer) || paired(editor) || replyCount() >= 2)) ||
        (clicked && (paired(composer) || paired(editor) || replyCount() >= 2 || nearClose())))
    fun evidence(): Int = (if (header >= 0) 1 else 0) or
        (if (composer >= 0 || editor >= 0) 2 else 0) or
        (if (nearClose() || explicitClose) 4 else 0) or
        (if (replyCount() > 0) 8 else 0) or (if (clicked) 16 else 0)
}

// Only speed up after interaction. Idle feeds keep a much lower scan rate.
internal object AccessTiming {
    const val CONFIRM = 72L
    fun eventDelay(urgent: Boolean, age: Long, sinceScan: Long): Long = when {
        urgent -> 0L
        age in 0..400L -> maxOf(0L,24L-sinceScan)
        age in 401L..1000L -> maxOf(8L,65L-sinceScan)
        else -> maxOf(14L,240L-sinceScan)
    }
    fun retry(age: Long): Long = when {
        age in 0L..89L -> 32L
        age in 90L..219L -> 55L
        age in 220L..459L -> 95L
        age in 460L..850L -> 145L
        else -> 245L
    }
    fun walkBudget(age: Long): Long = when {
        age in 0L..89L -> 32L
        age in 90L..219L -> 65L
        age in 220L..459L -> 145L
        else -> 430L
    }
    fun actionable(panel: AccessPanel, close: Boolean) =
        panel.ready() && (close || panel.safeBack())
    fun elapsed(click: Long, sent: Long): Long =
        if (click > 0L && sent-click in 0L..2200L) sent-click else -1L
}

// Require stable evidence in the foreground before the global back action.
// A successful request stays latched until the panel was absent for a while.
internal class AccessGate {
    private var pending = -1
    private var since = 0L
    private var acted = false
    private var gone = -1L
    private var last = -5000L
    fun absent(now: Long) {
        pending = -1
        if (gone < 0) gone = now
        if (now - gone >= 320) acted = false
    }
    fun confirm(window: Int, now: Long, direct: Boolean): Boolean {
        if (gone >= 0 && now-gone >= 320) acted = false
        gone = -1
        if (acted || now-last < 950L || window < 0) return false
        if (direct) return true
        if (pending != window || now-since > 1600L) {
            pending = window
            since = now
            return false
        }
        return now-since >= AccessTiming.CONFIRM
    }
    fun sent(now: Long) { acted = true; pending = -1; last = now }
    fun reset() { pending = -1; gone = -1; acted = false; last = -5000L }
    fun waitMs(now: Long) = (since + AccessTiming.CONFIRM - now).coerceAtLeast(1L)
    fun needsSecondCheck() = pending >= 0 && !acted
}