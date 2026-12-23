package com.winhub.hernandez.steamclient

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * Touch buttons over the Steam screen for when no controller is connected. A touch that is not on a
 * button falls through to the page underneath, which takes touch itself.
 */
class SteamPadOverlay(context: Context, private val onButton: (id: Int, down: Boolean) -> Unit) : View(context) {
    companion object {
        /** Not controller buttons: the Steam menu and the quick access menu. */
        const val MENU = -10
        const val QUICK = -11
    }

    private class Btn(val id: Int, val label: String, val x: Float, val y: Float, val r: Float)

    private var buttons: List<Btn> = emptyList()
    private val held = HashMap<Int, Btn>()   // pointer id -> button
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33101418 }
    private val fillDown = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF.toInt(); style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val u = minOf(w, h) * 0.055f
        val lx = u * 2.9f; val rx = w - u * 2.9f; val cy = h - u * 3.3f
        val d = u * 1.45f
        buttons = listOf(
            Btn(20, "▲", lx, cy - d, u), Btn(21, "▼", lx, cy + d, u), Btn(22, "◀", lx - d, cy, u), Btn(23, "▶", lx + d, cy, u),
            Btn(0, "A", rx, cy + d, u), Btn(1, "B", rx + d, cy, u), Btn(2, "X", rx - d, cy, u), Btn(3, "Y", rx, cy - d, u),
            Btn(30, "L1", lx + d * 2.5f, cy + d, u * 0.8f), Btn(31, "R1", rx - d * 2.5f, cy + d, u * 0.8f),
            Btn(MENU, "STEAM", w / 2f - u * 1.6f, h - u * 1.1f, u * 0.8f), Btn(QUICK, "•••", w / 2f + u * 1.6f, h - u * 1.1f, u * 0.8f),
        )
        ring.strokeWidth = u * 0.05f
    }

    override fun onDraw(canvas: Canvas) {
        for (b in buttons) {
            canvas.drawCircle(b.x, b.y, b.r, if (held.containsValue(b)) fillDown else fill)
            canvas.drawCircle(b.x, b.y, b.r, ring)
            text.textSize = b.r * (if (b.label.length > 2) 0.42f else 0.8f)
            canvas.drawText(b.label, b.x, b.y - (text.descent() + text.ascent()) / 2, text)
        }
    }

    private fun at(x: Float, y: Float): Btn? = buttons.firstOrNull { val dx = x - it.x; val dy = y - it.y; dx * dx + dy * dy <= it.r * it.r * 1.25f }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val b = at(e.getX(i), e.getY(i))
                if (b == null) return e.actionMasked != MotionEvent.ACTION_DOWN
                held[e.getPointerId(i)] = b
                onButton(b.id, true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> held.remove(e.getPointerId(e.actionIndex))?.let { onButton(it.id, false) }
            MotionEvent.ACTION_CANCEL -> { held.values.forEach { onButton(it.id, false) }; held.clear() }
        }
        invalidate()
        return true
    }

    /** Lets go of everything (the overlay is being hidden). */
    fun release() { held.values.forEach { onButton(it.id, false) }; held.clear(); invalidate() }
}
