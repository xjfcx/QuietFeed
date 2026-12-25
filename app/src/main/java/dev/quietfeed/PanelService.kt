@file:Suppress("DEPRECATION")
package dev.quietfeed

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

// All observations stay in this process. An interface change cancels outstanding work.
class PanelService : AccessibilityService() {
    private val thread = HandlerThread("QuietFeedAccess")
    private lateinit var handler: Handler
    private val gate = AccessGate()
    private var nextAt = 0L
    private var retryUntil = 0L
    private var lastClick = -10000L
    private var burstStart = -10000L
    private val priority = AtomicInteger()
    private var handledPriority = 0
    private var lastScan = -10000L
    private var version = -1
    private var requested = -10000L
    private var pendingResult = false
    private var suppressButton = false
    private val scan = Runnable {
        nextAt = 0
        if (!enabled() || version != generation.get()) return@Runnable
        lastScan = SystemClock.uptimeMillis()
        try {
            inspect()
        } catch (_: RuntimeException) {
            if (valid()) notice = "读取时页面发生变化，正在重试"
        }
        val now = SystemClock.uptimeMillis()
        if (valid() && now < retryUntil && !pendingResult)
            schedule(AccessTiming.retry(now-burstStart))
        else if (valid() && now < retryUntil) schedule(245)
    }
    private fun enabled() = connected && modePrefs().getString(KEY, OFF) == ACCESS
    private fun valid() = enabled() && version == generation.get()
    override fun onCreate() {
        super.onCreate()
        thread.start()
        handler = Handler(thread.looper)
    }
    override fun onServiceConnected() {
        super.onServiceConnected()
        resetStats()
        connected = true
    }
    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        onInterrupt()
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        connected = false
        onInterrupt()
        thread.quitSafely()
        super.onDestroy()
    }
    override fun onInterrupt() {
        generation.incrementAndGet()
        handler.removeCallbacksAndMessages(null)
    }
    private fun schedule(delay: Long) {
        val at = SystemClock.uptimeMillis() + delay
        if (nextAt != 0L && nextAt <= at) return
        handler.removeCallbacks(scan)
        nextAt = at
        handler.postAtTime(scan,at)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() != TARGET || !enabled()) return
        val clicked = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        val opened = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val urgent = clicked || opened
        val priorityId = if (urgent) priority.incrementAndGet() else priority.get()
        val whenSent = event.eventTime
        var comment = false
        if (clicked) {
            comment = Rules.entry(event.contentDescription) || event.text.any { Rules.entry(it) }
            if (!comment) runCatching {
                val src = event.source
                if (src != null) try {
                    if (src.packageName?.toString() == TARGET && !src.isPassword && !src.isEditable)
                        comment = Rules.entry(src.contentDescription) || Rules.entry(src.text) ||
                            Rules.entryId(src.viewIdResourceName?.substringAfterLast('/'))
                } finally { src.recycle() }
            }
        }
        val now = SystemClock.uptimeMillis()
        val token = generation.get()
        handler.post {
            if (token != generation.get() || !enabled()) return@post
            if (version != token) {
                burstStart = -10000L
                gate.reset()
                handler.removeCallbacks(scan)
                nextAt = 0L
                lastClick = -10000L
                requested = -10000L
                pendingResult = false
                suppressButton = false
                retryUntil = 0L
                version = token
            }
            handledPriority = priorityId
            eventSeen = true
            if (comment) {
                lastClick = if (now-whenSent in 0L..2000L) whenSent else now
                latencyMs = -1L
                if (now - requested > 1000) {
                    pendingResult = false
                    suppressButton = false
                    gate.reset()
                }
            }
            if (urgent) {
                if (clicked || now - burstStart > 450L) burstStart = now
                retryUntil = now + 1500L
            }
            val clock = SystemClock.uptimeMillis()
            schedule(AccessTiming.eventDelay(urgent,clock-burstStart,clock-lastScan))
        }
    }

    private fun Rect.cy(frame: Rect) = ((centerY()-frame.top)*1000L/frame.height()).toInt()
    private fun Rect.cx(frame: Rect) = ((centerX()-frame.left)*1000L/frame.width()).toInt()
    private fun kind(n: Node): Int = maxOf(AccessPanel.closeType(n.contentDescription),
        if (n.isEditable) 0 else AccessPanel.closeType(n.text))
    private fun target(n: Node) = n.packageName?.toString() == TARGET

    private fun inspect() {
        // A click or window transition takes priority over an old background traversal.
        val ticket = handledPriority
        fun superseded() = ticket != priority.get() || version != generation.get()
        if (superseded()) return
        val root = rootInActiveWindow ?: run {
            if (nodesSeen == 0 && valid()) notice = "已收到事件，暂时读不到活动窗口"
            return
        }
        val owned = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Node,Boolean>())
        owned.add(root)
        try {
            if (!target(root)) return
            val frame = Rect().also { root.getBoundsInScreen(it) }
            if (frame.isEmpty) return
            val start = SystemClock.uptimeMillis()
            val panel = AccessPanel(start-lastClick in 0L..2200L)
            val age = start-burstStart
            val budget = AccessTiming.walkBudget(age)
            val buttons = ArrayList<Node>(4)
            val bounds = Rect()
            val seen = HashSet<Node>()
            var typing = false
            var count = 0
            fun observe(n: Node) {
                if (n.windowId != root.windowId || !target(n) || !n.isVisibleToUser || n.isPassword) return
                n.getBoundsInScreen(bounds)
                if (!Rect.intersects(frame,bounds) || bounds.isEmpty) return
                val x = bounds.cx(frame)
                val y = bounds.cy(frame)
                count++
                if (n.isEditable && n.isFocused) typing = true
                if (!n.isEditable) panel.observe(n.text,x,y,false,n.isClickable)
                panel.observe(n.contentDescription,x,y,n.isEditable,n.isClickable)
                if (n.isEditable || n.hintText != null) panel.observe(n.hintText,x,y,true)
                if (kind(n) > 0 && n.isEnabled && !n.isEditable) buttons.add(n)
            }
            // Platform text lookups can find a deeply nested sheet even when a large feed
            // hierarchy exceeds the bounded traversal. Nothing from the list is persisted.
            fun find(word: String) {
                if (superseded() || typing || panel.excluded) return
                val hits = root.findAccessibilityNodeInfosByText(word) ?: return
                owned.addAll(hits)
                for (hit in hits.take(80)) if (seen.add(hit)) observe(hit)
            }
            fun actionable(): Boolean {
                if (!panel.ready()) return false
                val direct = !suppressButton && buttons.any {
                    it.getBoundsInScreen(bounds)
                    panel.safeClose(kind(it),bounds.cy(frame))
                }
                return AccessTiming.actionable(panel,direct)
            }
            // First look for a real close control. Only request extra labels if still needed.
            find("评论")
            find("关闭")
            if (!actionable() && (panel.evidence() != 0 || start < retryUntil)) {
                find("回复")
                if (!actionable()) find("说点")
            }
            if (superseded()) return
            val todo = ArrayDeque<Node>()
            todo.add(root)
            var visited = 0
            while (todo.isNotEmpty() && visited < 900 && !typing && !panel.excluded &&
                    SystemClock.uptimeMillis()-start < budget) {
                if (superseded()) return
                if (visited % 8 == 0 && actionable()) break
                val n = todo.removeLast()
                visited++
                if (n.packageName != null && !target(n)) continue
                if (seen.add(n)) observe(n)
                if (n.isPassword) continue
                val first = maxOf(0,n.childCount - maxOf(0,minOf(900-visited,900-todo.size)))
                for (index in first until n.childCount) {
                    if (superseded()) return
                    val child = n.getChild(index) ?: continue
                    owned.add(child)
                    if (child !== n) todo.add(child)
                    if (SystemClock.uptimeMillis()-start >= budget) break
                }
            }
            // Do not let early success bypass the live/inbox exclusions. Targeted queries
            // check the rest of the window without loading every child over Binder.
            if (actionable() && !pendingResult && !typing) {
                for (term in exclusions) {
                    if (superseded()) return
                    if (panel.excluded) break
                    find(term)
                }
            }
            if (superseded() || !valid()) return
            val now = SystemClock.uptimeMillis()
            val bits = panel.evidence()
            if (bits != 0 && Integer.bitCount(bits) >= Integer.bitCount(evidence)) evidence = bits
            nodesSeen = maxOf(nodesSeen,count)
            if (count > 0 && notice == "已收到事件，暂时读不到活动窗口") notice = ""
            if (typing || panel.excluded) {
                notice = if (typing) "输入框正在编辑，已暂停操作" else "当前页面已排除"
                return
            }
            if (!panel.ready()) {
                // An incomplete quick pass cannot prove that the previous panel is gone.
                if (budget < 430L && todo.isNotEmpty() && !pendingResult) return
                gate.absent(now)
                if (pendingResult && now-requested > 350 && count >= 2) {
                    pendingResult = false
                    notice = "操作后未再识别到面板，请以播放页为准"
                }
                if (now-requested > 1300) suppressButton = false
                return
            }
            if (pendingResult) {
                if (now-requested > 600) notice = "已请求收起，但仍识别到面板"
                return
            }
            val close = if (suppressButton) null else buttons.sortedByDescending { kind(it) }.firstOrNull {
                it.getBoundsInScreen(bounds)
                panel.safeClose(kind(it),bounds.cy(frame))
            }
            if (close == null && !panel.safeBack()) {
                notice = "缺少可确认的关闭按钮，未返回"
                return
            }
            if (!gate.confirm(root.windowId,now,close != null)) {
                if (gate.needsSecondCheck()) schedule(gate.waitMs(now))
                return
            }
            // Verify foreground identity and edit focus again immediately before acting.
            val current = rootInActiveWindow ?: return
            owned.add(current)
            if (superseded() || !valid() || !target(current) || current.windowId != root.windowId || !current.refresh()) return
            val focus = current.findFocus(Node.FOCUS_INPUT)
            if (focus != null) {
                owned.add(focus)
                if (focus.isEditable || focus.isPassword) return
            }
            if (SystemClock.uptimeMillis()-start > 700L) { schedule(60); return }
            var acted = false
            var sentAt = 0L
            if (close != null) {
                if (!close.refresh() || !close.isVisibleToUser || !target(close)) { schedule(35); return }
                close.getBoundsInScreen(bounds)
                if (!panel.safeClose(kind(close),bounds.cy(frame))) return
                var hit: Node = close
                for (level in 0..2) {
                    if (!target(hit) || hit.windowId != root.windowId || !hit.isEnabled ||
                        !hit.isVisibleToUser || hit.isEditable || hit.isPassword) break
                    hit.getBoundsInScreen(bounds)
                    val maxSize = 116 * resources.displayMetrics.density
                    if (bounds.isEmpty || bounds.width() > maxSize || bounds.height() > maxSize) break
                    if (hit.isClickable) {
                        if (superseded() || !valid()) return
                        sentAt = SystemClock.uptimeMillis()
                        acted = hit.performAction(Node.ACTION_CLICK)
                        break
                    }
                    hit = hit.parent ?: break
                    owned.add(hit)
                }
                if (!acted) {
                    suppressButton = true
                    notice = "关闭按钮未响应，正在重新确认面板"
                    schedule(35)
                    return
                }
            } else {
                if (superseded() || !valid()) return
                sentAt = SystemClock.uptimeMillis()
                acted = performGlobalAction(GLOBAL_ACTION_BACK)
            }
            if (acted) latencyMs = AccessTiming.elapsed(lastClick,sentAt)
            gate.sent(sentAt)
            requested = sentAt
            pendingResult = acted
            notice = when {
                !acted -> "系统未接受收起操作"
                close != null -> "已请求点击关闭"
                else -> "已请求返回一次"
            }
            retryUntil = now + 1150
            schedule(420)
        } finally {
            for (n in owned) n.recycle()
        }
    }
    companion object {
        private val exclusions = arrayOf("直播","送礼物","连麦","消息通知","回复我的")
        private val generation = AtomicInteger()
        @Volatile var latencyMs = -1L
        @Volatile var connected = false
        @Volatile var eventSeen = false
        @Volatile var nodesSeen = 0
        @Volatile var evidence = 0
        @Volatile var notice = ""
        fun resetStats() {
            generation.incrementAndGet()
            latencyMs = -1L
            eventSeen = false
            nodesSeen = 0
            evidence = 0
            notice = ""
        }
    }
}