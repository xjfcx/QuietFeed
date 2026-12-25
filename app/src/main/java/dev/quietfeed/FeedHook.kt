package dev.quietfeed

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.util.SparseBooleanArray
import java.util.concurrent.Executors
import android.widget.EditText
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import android.content.Context
import android.os.Bundle

import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference
import java.util.WeakHashMap

// This class is loaded only by LSPosed. The launcher never references Xposed types.
class FeedHook : IXposedHookLoadPackage {
    override fun handleLoadPackage(p: LoadPackageParam) {
        if (p.packageName != TARGET || p.processName != TARGET) return
        val windows = WeakHashMap<View, Watch>()
        val settings = Reader {
            windows.values.toList().forEach { it.wake() }
        }
        fun start(view: View?) {
            if (view == null || view.context.packageName != TARGET) return
            if (windows[view]?.running == true) {
                windows[view]?.wake()
                return
            }
            val watch = Watch(view, settings)
            windows[view] = watch
            view.post { watch.begin() }
        }
        fun hook(type: Class<*>, method: String, vararg args: Class<*>, block: (Any) -> Unit) {
            XposedBridge.hookMethod(type.getDeclaredMethod(method,*args), object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try { block(param.thisObject) } catch (_: Throwable) { /* host must keep working */ }
                }
            })
        }
        hook(Activity::class.java, "onResume") { start((it as Activity).window?.decorView) }
        runCatching {
            hook(Activity::class.java, "onWindowFocusChanged", Boolean::class.javaPrimitiveType!!) {
                val a = it as Activity
                if (a.hasWindowFocus()) start(a.window?.peekDecorView())
            }
        }
        hook(Activity::class.java, "onStop") {
            val v = (it as Activity).window?.peekDecorView()
            if (v != null) windows.remove(v)?.stop()
        }
        hook(Dialog::class.java, "show") { start((it as Dialog).window?.decorView) }
        XposedBridge.log("QuietFeed: registered in Douyin")
    }


    // All state changes run on the main looper. IPC is serialized off the UI thread.
    private class Reader(private val onModeChanged: () -> Unit) {
        private val main = Handler(Looper.getMainLooper())
        private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "QuietFeedSettings") }
        private var fresh = true
        private var busy = false
        private var last = -5000L
        private var sent = 0
        private var stage = 1
        private var reason = 0
        private var warned = false
        var active = false
            private set

        fun report(ctx: Context, value: Int, detail: Int = 0) {
            stage = value
            reason = if (value == 3 || (value == 4 && detail == 5)) detail else 0
            if (stage*10 + reason != sent) request(ctx)
        }

        fun request(ctx: Context, force: Boolean = false) {
            if (busy) return
            val now = SystemClock.uptimeMillis()
            val code = stage*10 + reason
            val gap = when {
                force -> 0L
                code != sent && stage == 4 -> 80L
                code != sent -> 250L
                active -> 2000L
                else -> 1100L
            }
            if (now - last < gap) return
            last = now
            sent = code
            busy = true
            val args = Bundle().apply {
                putInt("stage",stage)
                putInt("reason",reason)
                putBoolean("fresh",fresh)
            }
            worker.execute {
                // Retry a missing provider once. An explicit off result or denied grant is final.
                fun readSwitch(): Boolean? = try {
                    ctx.contentResolver.query(endpoint,null,args,null)?.use {
                        it.moveToFirst() && it.getInt(0) == 1
                    }
                } catch (_: SecurityException) { false }
                  catch (_: Throwable) { null }
                val allowed = readSwitch() ?: run {
                    SystemClock.sleep(120L)
                    readSwitch() ?: false
                }
                main.post {
                    busy = false
                    if (allowed) { fresh = false; warned = false }
                    if (!allowed && !warned) {
                        warned = true
                        runCatching { XposedBridge.log("QuietFeed: no active mode response") }
                    }
                    if (active != allowed) {
                        active = allowed
                        if (!active) { stage = 1; reason = 0 }
                        onModeChanged()
                    }
                    if (active && stage*10 + reason != sent) request(ctx)
                }
            }
        }
    }

    private class Watch(root: View, private val settings: Reader) : Runnable,
        ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnGlobalLayoutListener,
        ViewTreeObserver.OnScrollChangedListener, View.OnAttachStateChangeListener {
        private val ref = WeakReference(root)
        private val main = Handler(Looper.getMainLooper())
        private val hidden = WeakHashMap<View, WeakReference<View>>()
        private val gate = Gate()
        private val pace = ScanPace()
        private val ids = SparseBooleanArray()
        private val result = ScanResult()
        private var learned: RailKey? = null
        private var carryReason = 0
        private var walkingPanel = false
        private var delegateChecks = 0
        private val walker = object : VisibleWalk<View>() {
            override fun attached(v: View) = v.isAttachedToWindow
            override fun count(v: View) = (v as? ViewGroup)?.childCount ?: 0
            override fun child(v: View,index: Int): View? = (v as? ViewGroup)?.getChildAt(index)
        }
        private val origin = IntArray(2)
        private val loc = IntArray(2)
        private val rect = Rect()
        private var started = false
        private var stopped = false
        val running get() = !stopped
        private var logged = false
        private var failures = 0
        private var retryAt = 0L
        private var nextPanel = 0L

        fun begin() {
            if (stopped || started) return
            val v = ref.get() ?: return
            if (!v.isAttachedToWindow) { stop(); return }
            started = true
            v.addOnAttachStateChangeListener(this)
            v.viewTreeObserver.apply {
                addOnPreDrawListener(this@Watch)
                addOnGlobalLayoutListener(this@Watch)
                addOnScrollChangedListener(this@Watch)
            }
            settings.request(v.context.applicationContext, true)
            wake()
        }
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) = stop()
        override fun onGlobalLayout() = pace.changed(SystemClock.uptimeMillis())
        override fun onScrollChanged() = pace.changed(SystemClock.uptimeMillis())
        override fun onPreDraw(): Boolean {
            // Never block drawing. The light path does not click controls or communicate synchronously.
            if (settings.active && !stopped) checkWindow(false,false)
            return true
        }
        fun wake() {
            if (!started || stopped) return
            main.removeCallbacks(this)
            pace.changed(SystemClock.uptimeMillis())
            checkWindow(true,true)
            schedule()
        }
        private fun schedule() {
            if (!stopped) main.postDelayed(this, if (settings.active) 210L else 600L)
        }
        override fun run() {
            if (stopped) return
            val root = ref.get() ?: return
            if (!root.isAttachedToWindow) { stop(); return }
            if (root.hasWindowFocus()) {
                settings.request(root.context.applicationContext)
                checkWindow(false,true)
            }
            schedule()
        }
        private fun checkWindow(immediate: Boolean, timer: Boolean) {
            val root = ref.get() ?: return
            val now = SystemClock.uptimeMillis()
            try {
                if (!settings.active) {
                    restore()
                    return
                }
                if (now < retryAt || !root.hasWindowFocus() || root.width <= 0 || root.height <= 0) return
                val full = timer && now >= nextPanel
                if (!pace.due(now, immediate || full)) return
                if (full && !walker.pending) nextPanel = now + 400
                inspect(root,full)
                failures = 0
            } catch (e: Throwable) {
                // A recycled host view may disappear during inspection. Retry with backoff.
                walker.reset()
                failures++
                if (failures >= 3) settings.report(root.context.applicationContext, 3, 6)
                retryAt = now + minOf(failures, 5)*180L
                if (failures == 1) runCatching {
                    XposedBridge.log("QuietFeed: retry scan (" + e.javaClass.simpleName + ")")
                }
            }
        }
        fun stop() {
            if (stopped) return
            stopped = true
            main.removeCallbacks(this)
            ref.get()?.let { v ->
                v.removeOnAttachStateChangeListener(this)
                val tree = v.viewTreeObserver
                if (tree.isAlive) {
                    tree.removeOnPreDrawListener(this)
                    tree.removeOnGlobalLayoutListener(this)
                    tree.removeOnScrollChangedListener(this)
                }
            }
            restore()
        }
        private fun restore() {
            learned = null
            walker.reset()
            result.reset()
            for (v in hidden.keys.toList()) if (v.visibility == View.INVISIBLE) v.visibility = View.VISIBLE
            hidden.clear()
        }
        private fun named(v: View): Boolean {
            val id = v.id
            if (id <= 0 || v is EditText) return false
            val index = ids.indexOfKey(id)
            if (index >= 0) return ids.valueAt(index)
            val known = try { Rules.entryId(v.resources.getResourceEntryName(id)) }
                catch (_: android.content.res.Resources.NotFoundException) { false }
            if (ids.size() < 1024) ids.put(id,known)
            return known
        }
        private fun label(v: View) = Rules.entry(v.contentDescription) ||
            (v is TextView && v !is EditText && Rules.entry(v.text)) || named(v)
        private fun clickable(v: View): View? {
            var cur = v
            repeat(5) {
                if (cur.isClickable && cur.isEnabled) return cur
                cur = cur.parent as? View ?: return null
            }
            return null
        }
        private fun key(v: View, root: View, dp: Float): RailKey? {
            if (!v.isClickable || !v.isEnabled || v.id <= 0 || v is EditText) return null
            val parent = v.parent as? ViewGroup ?: return null
            v.getLocationInWindow(loc)
            val x = loc[0] - origin[0]
            val y = loc[1] - origin[1]
            if (!Rules.edge(x,y,v.width,v.height,root.width,root.height,dp)) return null
            if (parent.childCount > 64) return null
            for (n in 0 until parent.childCount) {
                val sibling = parent.getChildAt(n)
                if (sibling !== v && sibling?.id == v.id) return null
            }
            return RailKey(v.id,parent.id,parent.indexOfChild(v),v.javaClass.name,root.width,root.height,
                x+v.width/2,y+v.height/2,v.width,v.height)
        }

        // An unrelated control with the same template must never inherit a hidden state.
        private fun neutral(v: View, depth: Int = 0): Boolean {
            if (v is EditText || !Rules.blankOrNumber(v.contentDescription) ||
                (v is TextView && !Rules.blankOrNumber(v.text))) return false
            if (v is ViewGroup && v.childCount > 0) {
                if (depth >= 3 || v.childCount > 6) return false
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i) ?: return false
                    if (child.isClickable || !neutral(child, depth+1)) return false
                }
            }
            return true
        }
        private fun retained(v: View, root: View, dp: Float): Boolean {
            val previous = learned ?: return false
            if (v.id != previous.id) return false
            val current = key(v,root,dp) ?: return false
            return previous.matches(current) && neutral(v)
        }

        // Some feed controls supply their accessible label via a delegate only.
        @Suppress("DEPRECATION")
        private fun delegated(v: View): Boolean {
            if (!v.isClickable || v is EditText) return false
            return try {
                val node = v.createAccessibilityNodeInfo() ?: return false
                try { Rules.entry(node.contentDescription) || Rules.entry(node.text) }
                finally { node.recycle() }
            } catch (_: RuntimeException) { false }
        }

        private fun inspect(root: View, full: Boolean) {
            root.getLocationInWindow(origin)
            val density = root.resources.displayMetrics.density
            if (!walker.pending) {
                carryReason = 0
                walkingPanel = full
                delegateChecks = 0
            }
            var matched = false
            var reused = false
            val it = hidden.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                val target = e.key
                val source = e.value.get()
                val attached = target.isAttachedToWindow && target.rootView === root
                val original = attached && source != null && source.isAttachedToWindow &&
                    (source === target || clickable(source) === target) && label(source)
                val recall = attached && !original && retained(target,root,density)
                val valid = original || recall || (attached && source === target &&
                    target.visibility != View.GONE && delegated(target))
                if (!valid || target.visibility == View.GONE) {
                    if (target.visibility == View.INVISIBLE) target.visibility = View.VISIBLE
                    it.remove()
                    continue
                }
                if (target.visibility == View.VISIBLE) target.visibility = View.INVISIBLE
                if ((target.parent as? View)?.isShown == true && target.getGlobalVisibleRect(rect) &&
                        target.visibility == View.INVISIBLE) {
                    matched = true
                    if (recall) reused = true
                }
            }
            val panel = if (walkingPanel && full) Rules.Panel(root.height) else null
            val buttons = ArrayList<Pair<View, View>>(2)
            val closers = ArrayList<Pair<View, Int>>(1)
            val focused = root.findFocus()
            if (focused is EditText && focused.length() > 0) { walker.reset(); return }
            val complete = walker.visit(root, 2700) visit@{ v ->
                if (v.visibility != View.VISIBLE || v.alpha <= 0f) return@visit false
                // Prune clipped, off-screen preloaded pages, but keep non-clipping containers.
                if (v is ViewGroup && v.clipChildren && v.childCount > 1 &&
                        !v.getGlobalVisibleRect(rect)) return@visit false
                val d = v.contentDescription
                val text = if (v is TextView && v !is EditText) v.text else null
                val direct = v !is EditText && (Rules.entry(d) || Rules.entry(text) ||
                    ((v.isClickable || v is android.widget.ImageView) && named(v)))
                val recall = !direct && retained(v,root,density)
                val probe = !direct && !recall && walkingPanel && delegateChecks < 12 &&
                    v.isClickable && v !is EditText && Rules.blankOrNumber(d) && Rules.blankOrNumber(text)
                if (!direct && !recall && !probe && panel == null) return@visit true
                val hint = (v as? TextView)?.hint
                if (!direct && !recall && !probe && d.isNullOrEmpty() && text.isNullOrEmpty() &&
                        hint.isNullOrEmpty()) return@visit true
                if (!v.getGlobalVisibleRect(rect)) return@visit true
                if (panel != null) {
                    val y = rect.centerY()
                    val rail = rect.centerX() > root.width * 0.88
                    panel.observe(d, y, v is EditText, rail)
                    panel.observe(text, y, false, rail)
                    panel.observe(hint, y, true)
                    if (d?.startsWith("关闭") == true || text?.startsWith("关闭") == true) closers.add(v to y)
                }
                if (!direct && !recall) {
                    if (!probe || !Rules.edge(rect.left,rect.top,rect.width(),rect.height(),
                                root.width,root.height,density)) return@visit true
                    delegateChecks++
                    if (!delegated(v)) return@visit true
                }
                val target = clickable(v)
                if (target != null) {
                    target.getLocationInWindow(loc)
                    val x = loc[0]-origin[0]
                    val y = loc[1]-origin[1]
                    if (Rules.compact(x,y,target.width,target.height,root.width,root.height,density) ||
                        Rules.edge(x,y,target.width,target.height,root.width,root.height,density)) {
                        buttons.add(target to v)
                        if (recall) reused = true
                        return@visit true
                    }
                    carryReason = if (target.width > 126*density || target.height > 130*density) 2 else 3
                } else carryReason = 1
                if (Rules.entry(d) || named(v)) {
                    v.getLocationInWindow(loc)
                    if (Rules.edge(loc[0]-origin[0],loc[1]-origin[1],v.width,v.height,
                            root.width,root.height,density)) buttons.add(v to v)
                }
                true
            }
            val ctx = root.context.applicationContext
            if (panel != null && complete && gate.allow(panel.ready(),SystemClock.uptimeMillis())) {
                for ((v,y) in closers) {
                    if (panel.close(v.contentDescription,y) || panel.close((v as? TextView)?.text,y)) {
                        val close = clickable(v) ?: continue
                        if (close.width < 120*density && close.height < 120*density) {
                            close.performClick()
                            return
                        }
                    }
                }
            }
            if (panel?.ready() == true) return
            for ((target,source) in buttons) {
                if (!target.isShown) continue
                val anchor = if (label(source)) key(target,root,density) else null
                hidden[target] = WeakReference(source)
                target.visibility = View.INVISIBLE
                if (target.visibility != View.INVISIBLE) { carryReason = 4; continue }
                if (anchor != null) learned = anchor
                matched = true
                if (!logged) {
                    XposedBridge.log("QuietFeed: hid comment control")
                    logged = true
                }
            }
            if (!matched && !complete) return
            val stage = if (matched) 4 else if (carryReason != 0) 3 else 2
            if (result.accept(stage,SystemClock.uptimeMillis()))
                settings.report(ctx,stage,if (matched && reused) 5 else carryReason)
        }
    }
}