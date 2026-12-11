package com.itszedk.nolook

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Covers matching posts in any app. Can't blur other apps on android so it's a solid cover
 * with the hidden pill + Show.
 *
 * everything in one big layer, pills get the taps
 * scroll moves covers right away, the slow walk fixes it up after
 */
class Covers(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("nolook-covers").apply { start() }
    private val bg = Handler(worker.looper)

    // main thread only from here
    private val shown = mutableMapOf<String, Shown>()
    private val revealed = mutableSetOf<String>()
    private val reported = mutableSetOf<String>()
    private val skipped = mutableSetOf<String>()
    private var lastSkip = 0L

    companion object {
        /** video feeds, swipe past matches (or cover, see Rules.coverVideos) */
        val videoFeeds = setOf(
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", // TikTok
            "com.instagram.android", // Reels
            "com.google.android.youtube", // Shorts
            "com.facebook.katana", // Facebook reels
            "com.snapchat.android", // Spotlight
        )
    }
    private var pkg = ""
    private var lastEventPkg = ""

    /** rect = whole post, clip = its list */
    private class Shown(val rect: Rect, var clip: Rect?, val pill: View, val pillLp: WindowManager.LayoutParams, val touchable: Boolean, var pillOn: Boolean = true)

    private class Hit(val id: String, val rect: Rect, val clip: Rect?, val block: RuleBlock, val matched: List<String>, val fullScreen: Boolean = false)

    /** guardAbove/Below = next post past that edge is a match */
    private class Scan(val app: String?, val hits: List<Hit>, val scope: Rect?, val guardAbove: Rect? = null, val guardBelow: Rect? = null)

    /** scrolls we already moved covers for */
    private class Shift(val seq: Long, val list: Rect, val dx: Int, val dy: Int)
    private val shifts = ArrayDeque<Shift>()
    private var shiftSeq = 0L

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, service.resources.displayMetrics)

    // ---------- events ----------

    fun onEvent(event: AccessibilityEvent, pkg: String) {
        if (pkg != lastEventPkg) {
            // app changed, drop old covers
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) clear()
            lastEventPkg = pkg
        }
        if (!Rules.anyWords) {
            clear()
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            queueFull(120)
            return
        }
        val src = event.source
        val dx = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaX else -1
        val dy = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else -1
        // -1 = app didnt say
        val known = (dx != -1 || dy != -1) && (dx != 0 || dy != 0)
        if (src != null && known) {
            val list = Rect().also { src.getBoundsInScreen(it) }
            shift(list, if (dx == -1) 0 else dx, if (dy == -1) 0 else dy)
        }
        lastScrollAt = SystemClock.uptimeMillis()
        if (src != null) lastScope = src
        queuePart(src, if (known) 40 else 16)
        // full pass once scrolling settles
        main.removeCallbacks(settle)
        main.postDelayed(settle, 250)
    }

    /** queue a rescan */
    fun recheck() = queueFull(140)

    fun clear() {
        for (s in shown.values) runCatching { wm.removeView(s.pill) }
        shown.clear()
        shifts.clear()
        dropLayer()
    }

    fun shutdown() {
        clear()
        main.removeCallbacksAndMessages(null)
        worker.quitSafely()
    }

    // ---------- moving covers with the scroll ----------

    private var pad = 0
    private var scrollDir = 0
    private var guardAbove: Rect? = null
    private var guardBelow: Rect? = null
    private val unpad = Runnable {
        pad = 0
        layer?.invalidate()
    }
    private val unguard = Runnable { redraw() }

    private fun shift(list: Rect, dx: Int, dy: Int) {
        if (shown.isEmpty() && guardAbove == null && guardBelow == null) return
        var moved = false
        for (s in shown.values) {
            if (moveWith(s.rect, s.clip, list, dx, dy)) moved = true
        }
        shifts.addLast(Shift(++shiftSeq, Rect(list), dx, dy))
        if (dy != 0) scrollDir = if (dy > 0) 1 else -1
        // pad covers a bit while scrolling, events are choppy. shrinks after
        pad = minOf(maxOf(pad, kotlin.math.abs(dx) + kotlin.math.abs(dy)), dp(160f).toInt())
        main.removeCallbacks(unpad)
        main.postDelayed(unpad, 300)
        main.removeCallbacks(unguard)
        main.postDelayed(unguard, 720)
        while (shifts.size > 300) shifts.removeFirst()
        if (moved || guardAbove != null || guardBelow != null) redraw()
    }

    /**
     * covers move against the scroll, carousels inside go along
     * big list = the viewport itself (chrome thing)
     */
    private fun moveWith(rect: Rect, clip: Rect?, list: Rect, dx: Int, dy: Int): Boolean {
        if (clip == null) return false
        if (clip == list || (list.contains(clip) && clip.height() >= list.height() * .7f && clip.width() >= list.width() * .7f)) {
            rect.offset(-dx, -dy)
            return true
        }
        if (list.contains(clip)) {
            rect.offset(-dx, -dy)
            clip.offset(-dx, -dy)
            return true
        }
        return false
    }

    // ---------- scheduling ----------

    private var fullAt = 0L
    private var partAt = 0L
    private var partScope: AccessibilityNodeInfo? = null
    private var busy = false
    private var lastScrollAt = 0L
    private var lastScope: AccessibilityNodeInfo? = null
    private var wantFull = false
    private var wantPart: AccessibilityNodeInfo? = null
    private val fullRun = Runnable { fullAt = 0; start(null) }
    private val partRun = Runnable { partAt = 0; val s = partScope; partScope = null; start(s) }
    private val settle = Runnable { queueFull(0) }

    /** earliest request wins */
    private fun queueFull(delay: Long) {
        val at = SystemClock.uptimeMillis() + delay
        if (fullAt != 0L && fullAt <= at) return
        main.removeCallbacks(fullRun)
        fullAt = at
        main.postAtTime(fullRun, at)
    }

    private fun queuePart(scope: AccessibilityNodeInfo?, delay: Long) {
        if (scope == null) return queueFull(delay)
        partScope = scope
        val at = SystemClock.uptimeMillis() + delay
        if (partAt != 0L && partAt <= at) return
        main.removeCallbacks(partRun)
        partAt = at
        main.postAtTime(partRun, at)
    }

    /** one walk at a time, extra requests run right after */
    private fun start(scope: AccessibilityNodeInfo?) {
        if (busy) {
            if (scope == null) wantFull = true else wantPart = scope
            return
        }
        busy = true
        val seq = shiftSeq
        bg.post {
            val result = runCatching { collect(scope) }.getOrNull()
            main.post {
                busy = false
                if (result != null) apply(result, seq)
                val full = wantFull
                val part = wantPart
                wantFull = false
                wantPart = null
                if (full) {
                    start(null)
                } else if (part != null) {
                    start(part)
                } else if (scope != null && SystemClock.uptimeMillis() - lastScrollAt < 700) {
                    // still scrolling, keep walking, catches new posts way faster
                    start(lastScope ?: scope)
                }
            }
        }
    }

    // ---------- walking the tree (background thread) ----------

    private fun screenRect(): Rect {
        val p = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(p)
        return Rect(0, 0, p.x, p.y)
    }

    private fun collect(scope: AccessibilityNodeInfo?): Scan {
        val root = service.rootInActiveWindow ?: return Scan(null, emptyList(), null)
        // go by the front window not the event source (keyboard events), never cover our own screens
        val app = root.packageName?.toString() ?: return Scan(null, emptyList(), null)
        if (app == service.packageName || app == "com.android.systemui") return Scan(null, emptyList(), null)

        // partial pass: only the list that scrolled
        val start = scope?.takeIf { it.packageName?.toString() == app && it.refresh() } ?: root
        val scopeRect = if (start !== root) Rect().also { start.getBoundsInScreen(it) } else null

        val screen = screenRect()
        val hits = mutableListOf<Hit>()
        val stack = ArrayDeque<AccessibilityNodeInfo>().apply { add(start) }
        var seen = 0
        val b = Rect()
        // closest squashed off screen text above/below, chrome being weird
        // grab a few, first one is usually the header
        val above = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
        val below = mutableListOf<Pair<AccessibilityNodeInfo, Boolean>>()
        while (stack.isNotEmpty() && seen < 2000) {
            val n = stack.removeLast()
            seen++
            // reversed so it pops in document order
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.add(it) }
            if (n.isEditable) continue
            val text = listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).joinToString(" ")
            if (text.length < 3) continue
            if (!n.isVisibleToUser) {
                n.getBoundsInScreen(b)
                if (b.height() <= 1) {
                    if (b.top < screen.height() / 2) {
                        above.addLast(n to (Rules.blockForText(text) != null))
                        if (above.size > 4) above.removeFirst()
                    } else if (below.size < 4) {
                        below.add(n to (Rules.blockForText(text) != null))
                    }
                    continue
                }
                // off screen is fine, on screen is not
                if (Rect.intersects(b, screen) || b.bottom < -screen.height() || b.top > screen.height() * 2) continue
            }
            val found = Rules.blocksForText(text)
            if (found.isEmpty()) continue
            val (box, list, video) = container(n, screen.height())
            // allow list: skip blocks that allow whoever posted it
            val authors = if (found.any { it.first.allow.isNotEmpty() }) authorsIn(video?.let { itemAt(n, it) } ?: box, app) else emptySet()
            val (block, matched) = found.firstOrNull { (b, _) -> b.allow.none { it in authors } } ?: continue
            val fullScreen = video != null
            // cover mode: whole video
            val r = if (video != null && Rules.coverVideos && app in videoFeeds) Rect(video) else Rect().also { box.getBoundsInScreen(it) }
            if (r.width() < dp(24f) || r.height() < dp(16f)) continue
            if (list != null) {
                // off screen posts only within a screen of their list
                if (r.top > list.bottom + screen.height() || r.bottom < list.top - screen.height()) continue
                // post touching the edge probably keeps going, stretch it, clip hides the rest
                if (r.bottom >= list.bottom - 2) r.bottom = maxOf(r.bottom, list.bottom + screen.height() / 2)
                if (r.top <= list.top + 2) r.top = minOf(r.top, list.top - screen.height() / 2)
            } else if (!Rect.intersects(r, screen)) {
                continue
            }
            if (hits.any { Rect.intersects(it.rect, r) && (it.rect.contains(r) || r.contains(it.rect)) }) {
                // nested covers, keep the outer one
                hits.removeAll { r.contains(it.rect) }
                if (hits.any { it.rect.contains(r) }) continue
            }
            hits.add(Hit("$app|${text.hashCode()}", r, list, block, matched, fullScreen))
        }
        // pin to the list edge, chromes bounds are junk here
        val guardUp = if (scopeRect != null && above.any { it.second }) scopeRect else null
        val guardDown = if (scopeRect != null && below.any { it.second }) scopeRect else null
        return Scan(app, hits, scopeRect, guardUp, guardDown)
    }

    /**
     * Walks up to the list item so the whole post gets covered, not just the line.
     * third one = video bounds if its a video feed
     */
    private fun container(node: AccessibilityNodeInfo, screenHeight: Int): Triple<AccessibilityNodeInfo, Rect?, Rect?> {
        // nearest list = post container. lists further up can still tell us it's a video feed
        // (shorts have small lists of their own under the video)
        var item = node
        var p = node.parent
        var depth = 0
        var post: AccessibilityNodeInfo? = null
        var postList: Rect? = null
        while (p != null && depth < 40) {
            // feeds don't always say scrollable, check the class too
            val cls = p.className?.toString() ?: ""
            if (p.isScrollable || p.collectionInfo != null || "RecyclerView" in cls || "ViewPager" in cls || cls.endsWith("ListView")) {
                val r = Rect().also { item.getBoundsInScreen(it) }
                val list = Rect().also { p.getBoundsInScreen(it) }
                // full screen feed: item ~= list size and the list fills most of the screen
                val full = list.height() >= screenHeight * .6 &&
                    r.height() >= list.height() * .9 && r.height() <= list.height() * 1.05 &&
                    r.width() >= list.width() * .9
                // clip to the feed, not the tiny list under it
                if (full) return Triple(node, if (Rules.coverVideos) list else postList ?: list, r)
                // only a nearby list decides the cover
                if (post == null && depth < 12) {
                    post = item
                    postList = list
                }
            }
            item = p
            p = p.parent
            depth++
        }
        return Triple(post ?: node, postList, null)
    }

    /** list item above [node] with these bounds, for videos */
    private fun itemAt(node: AccessibilityNodeInfo, bounds: Rect): AccessibilityNodeInfo {
        var p: AccessibilityNodeInfo? = node
        val r = Rect()
        while (p != null) {
            p.getBoundsInScreen(r)
            if (r == bounds) return p
            p = p.parent
        }
        return node
    }

    /**
     * @handles in a post, for the allow list. mentions dont count
     */
    private fun authorsIn(post: AccessibilityNodeInfo, app: String): Set<String> {
        val out = mutableSetOf<String>()
        val stack = ArrayDeque<AccessibilityNodeInfo>().apply { add(post) }
        var seen = 0
        while (stack.isNotEmpty() && seen < 200) {
            val n = stack.removeLast()
            seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.add(it) }
            for (raw in listOfNotNull(n.text, n.contentDescription)) {
                val t = raw.toString().trim().lowercase()
                handle.matchEntire(t)?.let { m -> out.addAll(keysFor(m.groupValues[1], app)) }
                redditUser.matchEntire(t)?.let { m -> out.add("reddit.com/user/${m.groupValues[1]}"); out.add("@${m.groupValues[1]}") }
                subreddit.matchEntire(t)?.let { m -> out.add("reddit.com/r/${m.groupValues[1]}") }
            }
        }
        return out
    }

    private val handle = Regex("@([\\p{L}\\p{N}_.]{1,64})")
    private val redditUser = Regex("u/([a-z0-9_\\-]{2,32})")
    private val subreddit = Regex("r/([a-z0-9_\\-]{2,32})")

    /** @name + the site version, browsers get all of them */
    private fun keysFor(name: String, app: String): List<String> {
        val sites = when {
            app == "com.twitter.android" -> listOf("x.com/$name")
            app == "com.google.android.youtube" -> listOf("youtube.com/@$name")
            app == "com.zhiliaoapp.musically" || app == "com.ss.android.ugc.trill" -> listOf("tiktok.com/@$name")
            app == "com.instagram.android" -> listOf("instagram.com/$name")
            app == "com.instagram.barcelona" -> listOf("threads.net/@$name", "threads.com/@$name")
            else -> listOf("x.com/$name", "youtube.com/@$name", "tiktok.com/@$name", "instagram.com/$name")
        }
        return listOf("@$name") + sites
    }

    // ---------- applying a scan (main thread) ----------

    private fun apply(scan: Scan, seq: Long) {
        val app = scan.app ?: return clear()
        if (app != pkg && pkg.isNotEmpty() && scan.scope != null) return
        pkg = app

        // dont catch up on mid walk scrolls, it double counts. pad handles it i think
        if (scan.scope != null) {
            guardAbove = scan.guardAbove
            guardBelow = scan.guardBelow
        }
        val screen = screenRect()

        // video feeds: just swipe past it, once per video
        if (scan.scope == null && pkg in videoFeeds && !Rules.coverVideos) {
            val video = scan.hits.firstOrNull { it.fullScreen && it.id !in revealed && it.id !in skipped }
            // only mark skipped once it actually swiped
            if (video != null && skipNext(video.rect)) skipped.add(video.id)
            if (skipped.size > 2000) skipped.clear()
        }

        // same text can show up twice, number the dupes
        val wanted = mutableMapOf<String, Hit>()
        for (h in scan.hits.filter { it.id !in revealed }) {
            var k = h.id
            var i = 1
            while (k in wanted) k = "${h.id}#${i++}"
            wanted[k] = h
        }
        // partial passes only add stuff, full pass cleans up
        if (scan.scope == null) for (k in shown.keys - wanted.keys) remove(k)
        // layer first or it ends up over the pills
        if (wanted.isNotEmpty()) ensureLayer()
        for ((k, hit) in wanted) {
            val s = shown[k]
            if (s == null) {
                add(k, hit)
            } else {
                s.rect.set(hit.rect)
                s.clip = hit.clip?.let { Rect(it) }
            }
        }
        redraw()

        // report once, when its on screen
        val fresh = scan.hits.filter { visible(it.rect, it.clip, screen) && reported.add(it.id) }
        if (fresh.isNotEmpty()) {
            val label = runCatching { service.packageManager.getApplicationLabel(service.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            for ((block, group) in fresh.groupBy { it.block }) {
                NoLookEngine.send("covered", mapOf("blockId" to block.id, "app" to label, "matched" to group.flatMap { it.matched }.distinct(), "count" to group.size))
            }
            if (reported.size > 5000) reported.clear()
        }
    }

    private fun visible(rect: Rect, clip: Rect?, screen: Rect, out: Rect = Rect()): Boolean {
        out.set(rect)
        if (clip != null && !out.intersect(clip)) return false
        return out.intersect(screen)
    }

    /**
     * Swipe to the next video, starting above the caption so it misses the Show button.
     * False if too soon after the last swipe.
     */
    private fun skipNext(caption: Rect): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSkip < 900) return false
        val m = service.resources.displayMetrics
        val startY = minOf(m.heightPixels * .62f, caption.top - dp(32f)).coerceAtLeast(m.heightPixels * .45f)
        val path = Path().apply {
            moveTo(m.widthPixels / 2f, startY)
            lineTo(m.widthPixels / 2f, startY - m.heightPixels * .4f)
        }
        val sent = service.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 200)).build(), null, null)
        if (sent) lastSkip = now
        return sent
    }

    // ---------- drawing ----------

    private fun dark() = (service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** all covers in one view, way cheaper than a window each */
    private inner class Layer : View(service) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val loc = IntArray(2)
        private val box = Rect()
        private val f = RectF()

        override fun onDraw(c: Canvas) {
            // cutout can mess up the origin, use screen coords
            getLocationOnScreen(loc)
            paint.color = if (dark()) Color.parseColor("#1D2024") else Color.parseColor("#ECEEF4")
            // small radius so corners dont peek out
            val rad = dp(4f)
            val screen = Rect(0, 0, loc[0] + width, loc[1] + height)
            val grown = Rect()
            for (s in shown.values) {
                grown.set(s.rect)
                grown.inset(0, -pad)
                if (!visible(grown, s.clip, screen, box)) continue
                f.set(box)
                f.offset(-loc[0].toFloat(), -loc[1].toFloat())
                c.drawRoundRect(f, rad, rad, paint)
            }
            // guard band where the next spoiler comes in, until its cover shows up. hopefully
            if (SystemClock.uptimeMillis() - lastScrollAt < 700) {
                val g = if (scrollDir > 0) guardBelow else if (scrollDir < 0) guardAbove else null
                val band = maxOf(pad * 2, ((g?.height() ?: 0) * .35f).toInt())
                if (g != null) {
                    box.set(g.left, if (scrollDir > 0) g.bottom - band else g.top, g.right, if (scrollDir > 0) g.bottom else g.top + band)
                    f.set(box)
                    f.offset(-loc[0].toFloat(), -loc[1].toFloat())
                    c.drawRect(f, paint)
                }
            }
        }
    }

    private var layer: Layer? = null
    private var layerLp: WindowManager.LayoutParams? = null

    private fun ensureLayer() {
        val screen = screenRect()
        val l = layer
        val lp = layerLp
        if (l != null && lp != null) {
            if (lp.width != screen.width() || lp.height != screen.height()) {
                // rotated
                lp.width = screen.width()
                lp.height = screen.height()
                runCatching { wm.updateViewLayout(l, lp) }
            }
            return
        }
        val v = Layer()
        val p = overlay(screen.width(), screen.height(), touchable = false).apply {
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        runCatching { wm.addView(v, p) }.onSuccess {
            layer = v
            layerLp = p
        }
    }

    private fun dropLayer() {
        layer?.let { runCatching { wm.removeView(it) } }
        layer = null
        layerLp = null
    }

    /** redraw + move pills */
    private fun redraw() {
        if (shown.isEmpty() && guardAbove == null && guardBelow == null) return dropLayer()
        ensureLayer()
        layer?.invalidate()
        val screen = screenRect()
        val box = Rect()
        for (s in shown.values) {
            val room = visible(s.rect, s.clip, screen, box) &&
                box.height() >= s.pill.measuredHeight + dp(8f) && box.width() >= s.pill.measuredWidth / 2
            if (room) {
                val x = s.pillLp.x
                val y = s.pillLp.y
                placePill(s.pill, s.pillLp, box)
                val wasOn = s.pillOn
                setPill(s, true)
                if (wasOn && (x != s.pillLp.x || y != s.pillLp.y)) runCatching { wm.updateViewLayout(s.pill, s.pillLp) }
            } else {
                setPill(s, false)
            }
        }
    }

    /** hidden pill shouldnt eat taps */
    private fun setPill(s: Shown, on: Boolean) {
        if (s.pillOn == on) return
        s.pillOn = on
        s.pill.visibility = if (on) View.VISIBLE else View.INVISIBLE
        val untouchable = !on || !s.touchable
        s.pillLp.flags = if (untouchable) s.pillLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else s.pillLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        runCatching { wm.updateViewLayout(s.pill, s.pillLp) }
    }

    private fun placePill(pill: View, lp: WindowManager.LayoutParams, r: Rect) {
        lp.x = r.centerX() - pill.measuredWidth / 2
        lp.y = r.centerY() - pill.measuredHeight / 2
    }

    private fun overlay(width: Int, height: Int, touchable: Boolean) = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun remove(key: String) {
        val s = shown.remove(key) ?: return
        runCatching { wm.removeView(s.pill) }
    }

    private fun add(key: String, hit: Hit) {
        val dark = dark()
        val pillBg = if (dark) Color.parseColor("#32353A") else Color.WHITE
        val ink = if (dark) Color.parseColor("#E2E2E9") else Color.parseColor("#191C20")
        val chipBg = if (dark) Color.parseColor("#3E4759") else Color.parseColor("#DAE2F9")
        val hu = Rules.hungarian

        // pill sized to the visible part
        val seen = Rect()
        if (!visible(hit.rect, hit.clip, screenRect(), seen)) seen.set(hit.rect)
        val compact = seen.height() < dp(64f) || seen.width() < dp(240f)
        // smaller pill for short boxes
        val tiny = seen.height() < dp(52f)
        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val v = if (tiny) 2f else 8f
            setPadding(dp(if (tiny) 10f else 14f).toInt(), dp(v).toInt(), dp(if (tiny) 4f else 8f).toInt(), dp(v).toInt())
            background = GradientDrawable().apply {
                setColor(pillBg)
                cornerRadius = dp(999f)
            }
        }
        val label = TextView(service).apply {
            val what = if (hu) "A NoLook elrejtette" else "Hidden by NoLook"
            text = if (Rules.sayKeyword && !compact && hit.matched.isNotEmpty()) {
                what + (if (hu) " · találat: " else " · matched ") + hit.matched.first()
            } else {
                what
            }
            setTextColor(ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (tiny) 12f else 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        val canShow = !hit.block.hide
        // too narrow, button only
        val narrow = hit.rect.width() < dp(200f)
        if (!(narrow && canShow)) pill.addView(label)
        if (canShow) {
            val show = TextView(service).apply {
                text = if (hu) "Mutasd" else "Show"
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (tiny) 12f else 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(if (tiny) 8f else 12f).toInt(), dp(if (tiny) 1f else 4f).toInt(), dp(if (tiny) 8f else 12f).toInt(), dp(if (tiny) 1f else 4f).toInt())
                background = GradientDrawable().apply {
                    setColor(chipBg)
                    cornerRadius = dp(999f)
                }
                var armed = false
                setOnClickListener {
                    if (Rules.twoTapShow && !armed) {
                        armed = true
                        text = if (hu) "Még egyszer" else "Tap again"
                        // recentre after it grew
                        shown[key]?.let { s ->
                            s.pill.measure(
                                View.MeasureSpec.makeMeasureSpec(maxOf(s.rect.width(), dp(120f).toInt()), View.MeasureSpec.AT_MOST),
                                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                            )
                            s.pillLp.width = s.pill.measuredWidth
                            s.pillLp.height = s.pill.measuredHeight
                            redraw()
                        }
                        return@setOnClickListener
                    }
                    revealed.add(hit.id)
                    remove(key)
                    redraw()
                }
            }
            if (narrow) pill.setPadding(dp(4f).toInt(), pill.paddingTop, dp(4f).toInt(), pill.paddingBottom)
            pill.addView(show, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = if (narrow) 0 else dp(10f).toInt() })
        }
        // cap pill width to the post
        pill.measure(
            View.MeasureSpec.makeMeasureSpec(maxOf(hit.rect.width(), dp(120f).toInt()), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        // starts hidden, redraw() puts it on the visible part
        val pillLp = overlay(pill.measuredWidth, pill.measuredHeight, touchable = false)
        pill.visibility = View.INVISIBLE
        runCatching { wm.addView(pill, pillLp) }.onSuccess {
            shown[key] = Shown(Rect(hit.rect), hit.clip?.let { Rect(it) }, pill, pillLp, touchable = canShow, pillOn = false)
        }
    }
}
