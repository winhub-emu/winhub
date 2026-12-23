package com.winhub.hernandez.steamclient

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Touch controls over the Steam screen for when no controller is connected: buttons, plus a
 * trackpad that moves a mouse pointer and taps to click. A touch that is not on a control falls
 * through to the page underneath, which takes touch itself.
 */
class SteamPadOverlay(
    context: Context,
    private val onButton: (id: Int, down: Boolean) -> Unit,
    private val onMouse: (action: Int, dx: Float, dy: Float) -> Unit = { _, _, _ -> },
) : View(context) {
    companion object {
        /** Not controller buttons: the Steam menu and the quick access menu. */
        const val MENU = -10
        const val QUICK = -11
        /** Trackpad actions for [onMouse]. */
        const val MOUSE_MOVE = 0
        const val MOUSE_CLICK = 1
        const val MOUSE_SCROLL = 2
    }

    private class Btn(val id: Int, val label: String, val x: Float, val y: Float, val r: Float)

    private var buttons: List<Btn> = emptyList()
    private val held = HashMap<Int, Btn>()   // pointer id -> button
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33101418 }
    private val fillDown = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF.toInt(); style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
    private val cursorRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt(); style = Paint.Style.STROKE }

    private val trackRect = RectF()
    private var unit = 1f
    private var trackId = -1
    private var scrollId = -1
    private var scrolling = false
    private var scrollX = 0f
    private var scrollY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var cursorX = -1f
    private var cursorY = -1f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val u = minOf(w, h) * 0.055f
        unit = u
        val lx = u * 2.9f; val rx = w - u * 2.9f; val cy = h - u * 3.3f
        val d = u * 1.45f
        val by = h - u * 1.1f
        val mid = w / 2f
        buttons = listOf(
            Btn(28, "L2", u * 2.6f, u * 2.4f, u * 1.1f), Btn(29, "R2", w - u * 2.6f, u * 2.4f, u * 1.1f),
            Btn(20, "▲", lx, cy - d, u), Btn(21, "▼", lx, cy + d, u), Btn(22, "◀", lx - d, cy, u), Btn(23, "▶", lx + d, cy, u),
            Btn(25, "L3", lx + d * 1.7f, cy - d * 0.9f, u * 0.62f),
            Btn(0, "A", rx, cy + d, u), Btn(1, "B", rx + d, cy, u), Btn(2, "X", rx - d, cy, u), Btn(3, "Y", rx, cy - d, u),
            Btn(41, "R3", rx - d * 1.7f, cy - d * 0.9f, u * 0.62f),
            Btn(30, "L1", lx + d * 2.5f, cy + d, u * 0.8f), Btn(31, "R1", rx - d * 2.5f, cy + d, u * 0.8f),
            Btn(35, "SEL", mid - u * 4.4f, by, u * 0.7f),
            Btn(MENU, "STEAM", mid - u * 1.6f, by, u * 0.8f), Btn(QUICK, "•••", mid + u * 1.6f, by, u * 0.8f),
            Btn(36, "START", mid + u * 4.4f, by, u * 0.7f),
        )
        val top = u * 3.9f
        val bottom = (h - u * 6.0f).coerceAtLeast(top + u * 2f)
        trackRect.set(w * 0.62f, top, w - u * 1.2f, bottom)
        ring.strokeWidth = u * 0.05f
        cursorRing.strokeWidth = u * 0.07f
    }

    /** Where the injected mouse pointer is, relative to this overlay; negative hides it. */
    fun setCursor(x: Float, y: Float) {
        cursorX = x; cursorY = y
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val u = unit
        for (b in buttons) {
            canvas.drawCircle(b.x, b.y, b.r, if (held.containsValue(b)) fillDown else fill)
            canvas.drawCircle(b.x, b.y, b.r, ring)
            text.textSize = b.r * (if (b.label.length > 2) 0.42f else 0.8f)
            canvas.drawText(b.label, b.x, b.y - (text.descent() + text.ascent()) / 2, text)
        }
        if (trackRect.width() > 0f) {
            val rad = u * 0.7f
            canvas.drawRoundRect(trackRect, rad, rad, fill)
            canvas.drawRoundRect(trackRect, rad, rad, ring)
            text.textSize = u * 0.42f
            canvas.drawText("TRACKPAD", trackRect.centerX(), trackRect.centerY() - (text.descent() + text.ascent()) / 2, text)
        }
        if (cursorX >= 0f) {
            val r = u * 0.32f
            canvas.drawCircle(cursorX, cursorY, r, cursorFill)
            canvas.drawCircle(cursorX, cursorY, r, cursorRing)
        }
    }

    private fun at(x: Float, y: Float): Btn? = buttons.firstOrNull { val dx = x - it.x; val dy = y - it.y; dx * dx + dy * dy <= it.r * it.r * 1.25f }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val x = e.getX(i); val y = e.getY(i)
                val b = at(x, y)
                if (b != null) {
                    held[e.getPointerId(i)] = b
                    onButton(b.id, true)
                    invalidate()
                    return true
                }
                // A second finger on the trackpad turns the gesture into scroll (and cancels the tap).
                if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && trackId != -1 && !scrolling && trackRect.contains(x, y)) {
                    scrollId = e.getPointerId(i)
                    scrolling = true
                    moved = true
                    val t = e.findPointerIndex(trackId)
                    if (t >= 0) {
                        scrollX = (e.getX(t) + x) / 2f
                        scrollY = (e.getY(t) + y) / 2f
                    }
                    return true
                }
                if (trackId == -1 && trackRect.contains(x, y)) {
                    trackId = e.getPointerId(i)
                    lastX = x; lastY = y; downX = x; downY = y; moved = false
                    return true
                }
                return e.actionMasked != MotionEvent.ACTION_DOWN
            }
            MotionEvent.ACTION_MOVE -> {
                if (scrolling) {
                    val a = e.findPointerIndex(trackId)
                    val b = e.findPointerIndex(scrollId)
                    if (a >= 0 && b >= 0) {
                        val x = (e.getX(a) + e.getX(b)) / 2f
                        val y = (e.getY(a) + e.getY(b)) / 2f
                        val dx = x - scrollX; val dy = y - scrollY
                        scrollX = x; scrollY = y
                        if (dx != 0f || dy != 0f) onMouse(MOUSE_SCROLL, dx, dy)
                    }
                    return true
                }
                if (trackId != -1) {
                    val i = e.findPointerIndex(trackId)
                    if (i >= 0) {
                        val x = e.getX(i); val y = e.getY(i)
                        val dx = x - lastX; val dy = y - lastY
                        lastX = x; lastY = y
                        if (!moved && hypot((x - downX).toDouble(), (y - downY).toDouble()) > 8f * resources.displayMetrics.density) moved = true
                        if (moved) onMouse(MOUSE_MOVE, dx, dy)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = e.getPointerId(e.actionIndex)
                if (scrolling) {
                    if (id == trackId || id == scrollId) {
                        scrolling = false; scrollId = -1; trackId = -1
                    }
                    return true
                }
                if (id == trackId) {
                    if (!moved) onMouse(MOUSE_CLICK, 0f, 0f)
                    trackId = -1
                } else {
                    held.remove(id)?.let { onButton(it.id, false) }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                held.values.forEach { onButton(it.id, false) }; held.clear()
                trackId = -1; scrollId = -1; scrolling = false
            }
        }
        invalidate()
        return true
    }

    /** Lets go of everything (the overlay is being hidden). */
    fun release() {
        held.values.forEach { onButton(it.id, false) }; held.clear()
        trackId = -1; scrollId = -1; scrolling = false
        invalidate()
    }
}
