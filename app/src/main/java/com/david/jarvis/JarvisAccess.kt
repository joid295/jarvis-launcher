package com.david.jarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Manos de Jarvis: acciones globales y toques por voz. No guarda ni envía nada de lo que ve. */
class JarvisAccess : AccessibilityService() {
    companion object { @Volatile var inst: JarvisAccess? = null }

    override fun onServiceConnected() { inst = this }
    override fun onUnbind(intent: Intent?): Boolean { inst = null; return super.onUnbind(intent) }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun act(a: Int) = performGlobalAction(a)

    private fun norm(s: CharSequence?) = java.text.Normalizer.normalize((s ?: "").toString().lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    /** Toca el botón o texto visible cuyo nombre contenga [t]. */
    fun clickText(t: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val want = norm(t).trim()
        val hits = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (norm(n.text).contains(want) || norm(n.contentDescription).contains(want) || norm(n.viewIdResourceName).contains(want)) hits.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        for (h in hits) {
            var n: AccessibilityNodeInfo? = h
            while (n != null && !n.isClickable) n = n.parent
            if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        return false
    }

    fun tap(xf: Float, yf: Float) {
        val m = resources.displayMetrics
        val p = Path().apply { moveTo(m.widthPixels * xf, m.heightPixels * yf) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)
    }

    fun swipe(down: Boolean) {
        val m = resources.displayMetrics; val x = m.widthPixels / 2f
        val a = m.heightPixels * (if (down) 0.7f else 0.3f); val b = m.heightPixels * (if (down) 0.3f else 0.7f)
        val p = Path().apply { moveTo(x, a); lineTo(x, b) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 350)).build(), null, null)
    }
}
