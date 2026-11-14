package io.alema.zap

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Calendar
import java.util.Locale

/**
 * The phone screens ("modo celular"): the same inbox the glasses show, laid out
 * for a thumb instead of a lens. Black and green like the lens, framework
 * widgets only (no support library, the APK stays small), every control at
 * least 48 dp and labelled for TalkBack.
 */
internal object ZapPhoneUi {
    const val BG = 0xFF030C06.toInt()
    const val CARD = 0xFF0B1A10.toInt()
    const val CARD_RAISED = 0xFF12261A.toInt()
    const val LINE = 0xFF1E3A28.toInt()
    const val GREEN = 0xFF71FF97.toInt()
    const val GREEN_DIM = 0xFF2E7D4A.toInt()
    const val MINE = 0xFF0F3D22.toInt()
    const val TEXT = 0xFFE8F5EC.toInt()
    const val MUTED = 0xFF8FB39B.toInt()
    const val ON_GREEN = 0xFF03140A.toInt()

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    fun pt(): Boolean = Locale.getDefault().language == "pt"

    fun rounded(color: Int, radiusDp: Int, context: Context, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(context, radiusDp).toFloat()
            if (stroke != null) setStroke(dp(context, 1), stroke)
        }

    fun text(context: Context, value: CharSequence, sizeSp: Float = 16f, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(0f, 1.15f)
        }

    /** A filled (primary) or outlined pill, 48 dp tall, with a spoken label when the visible one is short. */
    fun pill(context: Context, label: String, primary: Boolean, spoken: String? = null, onClick: () -> Unit): Button =
        Button(context, null, 0).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (primary) ON_GREEN else GREEN)
            background = rounded(if (primary) GREEN else Color.TRANSPARENT, 24, context, stroke = if (primary) null else GREEN_DIM)
            minHeight = dp(context, 48)
            minimumHeight = dp(context, 48)
            setPadding(dp(context, 18), 0, dp(context, 18), 0)
            contentDescription = spoken ?: label
            stateListAnimator = null
            setOnClickListener { onClick() }
        }

    /** A small round icon-ish button (back, play), 48 dp square so it is easy to hit and to focus. */
    fun roundButton(context: Context, glyph: String, spoken: String, filled: Boolean = false, onClick: () -> Unit): Button =
        Button(context, null, 0).apply {
            text = glyph
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(if (filled) ON_GREEN else GREEN)
            background = rounded(if (filled) GREEN else CARD_RAISED, 24, context)
            minWidth = dp(context, 48); minimumWidth = dp(context, 48)
            minHeight = dp(context, 48); minimumHeight = dp(context, 48)
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            contentDescription = spoken
            stateListAnimator = null
            setOnClickListener { onClick() }
        }

    fun card(context: Context, raised: Boolean = false): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(if (raised) CARD_RAISED else CARD, 16, context)
            val pad = dp(context, 16)
            setPadding(pad, pad, pad, pad)
        }

    fun gap(context: Context, heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, heightDp))
    }

    fun hgap(context: Context, widthDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(context, widthDp), 1)
    }

    fun block(context: Context, horizontalDp: Int = 16, bottomDp: Int = 8): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(context, horizontalDp); marginEnd = dp(context, horizontalDp); bottomMargin = dp(context, bottomDp)
        }

    /** The round letter that stands in for a WhatsApp profile picture (Zap never stores those). */
    fun avatar(context: Context, name: String, group: Boolean, sizeDp: Int = 48): TextView =
        TextView(context).apply {
            val initial = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
            text = if (group) "👥" else initial
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (group) 20f else 20f)
            setTextColor(GREEN)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(CARD_RAISED, sizeDp / 2, context, stroke = LINE)
            layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    /** The green unread counter, like WhatsApp's own. */
    fun badge(context: Context, count: Int): TextView =
        TextView(context).apply {
            text = if (count > 99) "99+" else count.toString()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ON_GREEN)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(GREEN, 11, context)
            minWidth = dp(context, 22)
            minHeight = dp(context, 22)
            setPadding(dp(context, 6), 0, dp(context, 6), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    /** A top bar: a leading control (or none), a title column and trailing controls. */
    fun topBar(context: Context, leading: View?, title: String, subtitle: String?, vararg trailing: View): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            if (leading != null) { addView(leading); addView(hgap(context, 10)) }
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(context, title, 20f, TEXT, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    if (!subtitle.isNullOrBlank()) addView(text(context, subtitle, 13f, MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            trailing.forEach { addView(hgap(context, 8)); addView(it) }
        }

    fun divider(context: Context): View = View(context).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
    }

    /** A plain screen frame: black, under the status bar, nothing else. */
    fun frame(context: Context, child: View): FrameLayout = FrameLayout(context).apply {
        setBackgroundColor(BG)
        addView(child, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // --- words ------------------------------------------------------------------

    /** "10:32" today, "ontem 10:32" yesterday, "12/11 10:32" before. Spoken the same way. */
    fun time(ms: Long, pt: Boolean): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = ms }
        val clock = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(ms))
        val sameYear = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
        val dayDiff = now.get(Calendar.DAY_OF_YEAR) - then.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && dayDiff == 0 -> clock
            sameYear && dayDiff == 1 -> (if (pt) "ontem " else "yesterday ") + clock
            else -> "%02d/%02d %s".format(then.get(Calendar.DAY_OF_MONTH), then.get(Calendar.MONTH) + 1, clock)
        }
    }

    fun seconds(total: Int, pt: Boolean): String = when {
        total <= 0 -> if (pt) "áudio" else "voice message"
        total < 60 -> "$total s"
        else -> "%d:%02d".format(total / 60, total % 60)
    }

    /** "áudio de 49 s" / "voice message, 49 s", spoken for a voice message. */
    fun voiceLabel(seconds: Int, pt: Boolean): String =
        if (seconds <= 0) (if (pt) "áudio" else "voice message")
        else if (pt) "áudio de ${seconds(seconds, true)}" else "voice message, ${seconds(seconds, false)}"
}
