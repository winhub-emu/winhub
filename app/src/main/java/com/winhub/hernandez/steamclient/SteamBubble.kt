package com.winhub.hernandez.steamclient

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.winhub.hernandez.R
import kotlin.math.abs

/**
 * The Steam screen's side bubble: a Steam button on the right edge (drag it up or down) that opens
 * "My windows" with the open windows (Steam, and the game started from it while that runs), each with
 * a close button, and Steam's settings, back to the app (Steam keeps running) and Steam's own exit.
 */
@SuppressLint("ViewConstructor")
internal class SteamBubble(context: Context, private val actions: Actions) : FrameLayout(context) {

    interface Actions {
        fun steamPicture(): Bitmap?
        /** The game running beside the Steam screen, or null. */
        fun gameTitle(): String?
        fun openSettings()
        fun minimize()
        fun exitSteam()
        fun showGame()
        fun closeGame()
    }

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).toInt()

    private val scrim = View(context).apply {
        visibility = GONE
        setOnClickListener { close() }
    }
    private val bubble = ImageView(context).apply {
        setImageResource(R.drawable.store_logo_steam)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(11f), dp(11f), dp(11f), dp(11f))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xE6171A21.toInt())
            setStroke(dp(1f), 0x55FFFFFF)
        }
        elevation = dp(6f).toFloat()
        contentDescription = "Steam windows"
    }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = GONE
        setPadding(dp(16f), dp(12f), dp(16f), dp(16f))
        background = GradientDrawable().apply {
            cornerRadius = dp(18f).toFloat()
            setColor(0xF0171A21.toInt())
            setStroke(dp(1f), 0x33FFFFFF)
        }
        elevation = dp(8f).toFloat()
        isClickable = true
    }
    private val cards = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

    init {
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = "My windows"
                setTextColor(Color.WHITE)
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(iconButton(R.drawable.ic_settings, "Steam settings") { close(); actions.openSettings() })
            addView(iconButton(R.drawable.ic_steam_minimize, "Back to the app") { close(); actions.minimize() })
            addView(iconButton(R.drawable.ic_sidebar_power, "Exit Steam") { close(); actions.exitSteam() })
        }
        panel.addView(header, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        panel.addView(cards, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })
        addView(panel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(76f)
        })
        addView(bubble, LayoutParams(dp(56f), dp(56f), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(10f) })
        bubble.setOnTouchListener(DragOrTap())
    }

    val isOpen: Boolean get() = panel.visibility == VISIBLE

    fun close() {
        panel.visibility = GONE
        scrim.visibility = GONE
    }

    private fun open() {
        cards.removeAllViews()
        cards.addView(card(actions.steamPicture(), "Steam Big Picture", onOpen = { close() }, onClose = { close(); actions.exitSteam() }))
        actions.gameTitle()?.let { title ->
            cards.addView(card(null, title, onOpen = { close(); actions.showGame() }, onClose = { close(); actions.closeGame() }))
        }
        panel.translationY = bubble.translationY
        panel.visibility = VISIBLE
        scrim.visibility = VISIBLE
    }

    private fun iconButton(icon: Int, label: String, onClick: () -> Unit) = ImageButton(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        background = null
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        contentDescription = label
        layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f)).apply { marginStart = dp(6f) }
        setOnClickListener { onClick() }
    }

    private fun card(picture: Bitmap?, title: String, onOpen: () -> Unit, onClose: () -> Unit): View {
        val w = dp(220f)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(0xFF242833.toInt()) }
            clipToOutline = true
            setOnClickListener { onOpen() }
            layoutParams = LinearLayout.LayoutParams(w, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12f) }
        }
        val top = FrameLayout(context)
        top.addView(ImageView(context).apply {
            if (picture != null) { setImageBitmap(picture); scaleType = ImageView.ScaleType.CENTER_CROP }
            else { setImageResource(R.drawable.store_logo_steam); scaleType = ImageView.ScaleType.CENTER_INSIDE; setPadding(dp(36f), dp(36f), dp(36f), dp(36f)) }
            setBackgroundColor(0xFF0E1015.toInt())
        }, LayoutParams(w, (w * 9) / 16))
        top.addView(ImageButton(context).apply {
            setImageResource(androidx.appcompat.R.drawable.abc_ic_clear_material)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xB3000000.toInt()) }
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Close $title"
            setOnClickListener { onClose() }
        }, LayoutParams(dp(36f), dp(36f), Gravity.TOP or Gravity.END).apply { topMargin = dp(6f); marginEnd = dp(6f) })
        box.addView(top)
        box.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12f), dp(8f), dp(12f), dp(10f))
        })
        return box
    }

    /** A short touch opens or closes the panel; a drag moves the bubble along the edge. */
    private inner class DragOrTap : OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downY = 0f
        private var startTranslation = 0f
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; startTranslation = v.translationY; dragging = false }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (!dragging && abs(dy) > slop) dragging = true
                    if (dragging) {
                        val limit = (height - v.height) / 2f - dp(8f)
                        v.translationY = (startTranslation + dy).coerceIn(-limit, limit)
                        if (isOpen) panel.translationY = v.translationY
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) { if (isOpen) close() else open() }
            }
            return true
        }
    }
}
