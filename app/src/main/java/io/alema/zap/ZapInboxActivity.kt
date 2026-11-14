package io.alema.zap

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import io.alema.zap.core.ZapConversation
import io.alema.zap.core.ZapMessage

/**
 * The inbox on the phone: the same chats the glasses show, as a list you tap.
 *
 * Nothing new is collected for this screen. It reads the inbox Zap already
 * keeps (WhatsApp notifications, encrypted on this phone) and opens
 * [ZapChatActivity] on a tap. Settings stay in [ZapSettingsActivity]; the
 * "Ajustes" tab opens it.
 */
class ZapInboxActivity : Activity() {
    private val pt = ZapPhoneUi.pt()
    private lateinit var list: LinearLayout
    private var unobserve: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ZapPhoneUi.BG
        window.navigationBarColor = ZapPhoneUi.BG
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ZapPhoneUi.dp(this@ZapInboxActivity, 8), 0, ZapPhoneUi.dp(this@ZapInboxActivity, 24))
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                ZapPhoneUi.topBar(
                    this@ZapInboxActivity,
                    leading = null,
                    title = "Zap",
                    subtitle = t("Suas conversas do WhatsApp", "Your WhatsApp chats"),
                    ZapPhoneUi.pill(this@ZapInboxActivity, t("Ajustes", "Settings"), primary = false, spoken = t("Abrir ajustes do Zap", "Open Zap settings")) {
                        startActivity(Intent(this@ZapInboxActivity, ZapSettingsActivity::class.java))
                    },
                ),
            )
            addView(tabs())
            addView(ZapPhoneUi.divider(this@ZapInboxActivity))
            addView(
                ScrollView(this@ZapInboxActivity).apply { isFillViewport = true; addView(list) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }
        setContentView(ZapPhoneUi.frame(this, column))
    }

    /** Two tabs, as the plan says: Conversas (this screen) and Ajustes (the settings screen). */
    private fun tabs(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(ZapPhoneUi.dp(this@ZapInboxActivity, 16), 0, ZapPhoneUi.dp(this@ZapInboxActivity, 16), ZapPhoneUi.dp(this@ZapInboxActivity, 10))
        fun tab(label: String, selected: Boolean, onClick: () -> Unit) = ZapPhoneUi.text(this@ZapInboxActivity, label, 15f, if (selected) ZapPhoneUi.ON_GREEN else ZapPhoneUi.GREEN, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = ZapPhoneUi.dp(this@ZapInboxActivity, 44)
            background = ZapPhoneUi.rounded(if (selected) ZapPhoneUi.GREEN else ZapPhoneUi.CARD, 22, this@ZapInboxActivity)
            isClickable = true; isFocusable = true
            contentDescription = if (selected) t("$label, aba atual", "$label, current tab") else t("Aba $label", "$label tab")
            setOnClickListener { onClick() }
        }
        addView(tab(t("Conversas", "Chats"), selected = true) {}, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = ZapPhoneUi.dp(this@ZapInboxActivity, 8) })
        addView(tab(t("Ajustes", "Settings"), selected = false) { startActivity(Intent(this@ZapInboxActivity, ZapSettingsActivity::class.java)) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    override fun onResume() {
        super.onResume()
        render()
        unobserve = ZapInbox.observe { render() }
    }

    override fun onPause() {
        super.onPause()
        unobserve?.invoke()
        unobserve = null
    }

    private fun render() {
        list.removeAllViews()
        val chats = ZapInbox.list(this)
        if (!ZapSendService.isNotificationAccessGranted(this)) {
            notice(
                t("O Zap ainda não vê suas mensagens", "Zap can't see your messages yet"),
                t(
                    "Para as conversas aparecerem aqui e nos óculos, ligue o acesso a notificações do Zap. As mensagens ficam só neste celular, criptografadas.",
                    "For chats to show here and on the glasses, turn on Zap's notification access. Messages stay on this phone only, encrypted.",
                ),
                t("Ligar acesso", "Turn on access"),
            ) { runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } }
        }
        if (chats.isEmpty()) {
            notice(
                t("Nenhuma conversa ainda", "No chats yet"),
                t(
                    "As conversas aparecem conforme as mensagens chegam com o Zap ligado. Mensagens que você manda para você mesmo não contam: o WhatsApp não avisa delas.",
                    "Chats appear as messages arrive while Zap is on. Messages you send to yourself don't count: WhatsApp doesn't notify about them.",
                ),
            )
            return
        }
        chats.forEach { list.addView(row(it), ZapPhoneUi.block(this)) }
    }

    private fun notice(title: String, body: String, action: String? = null, onAction: (() -> Unit)? = null) {
        list.addView(
            ZapPhoneUi.card(this).apply {
                addView(ZapPhoneUi.text(this@ZapInboxActivity, title, 17f, bold = true))
                addView(ZapPhoneUi.gap(this@ZapInboxActivity, 6))
                addView(ZapPhoneUi.text(this@ZapInboxActivity, body, 15f, ZapPhoneUi.MUTED))
                if (action != null && onAction != null) {
                    addView(ZapPhoneUi.gap(this@ZapInboxActivity, 12))
                    addView(ZapPhoneUi.pill(this@ZapInboxActivity, action, primary = true, onClick = onAction))
                }
            },
            ZapPhoneUi.block(this),
        )
    }

    /** One chat: letter, name, last line, time, unread counter. The whole row is one tap and one TalkBack item. */
    private fun row(chat: ZapConversation): View {
        val last = chat.last
        val unread = chat.unread
        val preview = last?.let { preview(chat, it) }.orEmpty()
        val time = last?.let { ZapPhoneUi.time(it.timeMs, pt) }.orEmpty()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ZapPhoneUi.rounded(if (unread > 0) ZapPhoneUi.CARD_RAISED else ZapPhoneUi.CARD, 16, this@ZapInboxActivity)
            val pad = ZapPhoneUi.dp(this@ZapInboxActivity, 12)
            setPadding(pad, pad, pad, pad)
            minimumHeight = ZapPhoneUi.dp(this@ZapInboxActivity, 72)
            isClickable = true; isFocusable = true
            contentDescription = spokenRow(chat, unread, time, preview)
            setOnClickListener { open(chat) }

            addView(ZapPhoneUi.avatar(this@ZapInboxActivity, chat.title, chat.isGroup))
            addView(ZapPhoneUi.hgap(this@ZapInboxActivity, 12))
            addView(
                LinearLayout(this@ZapInboxActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ZapPhoneUi.text(this@ZapInboxActivity, chat.title, 17f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                    addView(ZapPhoneUi.gap(this@ZapInboxActivity, 2))
                    addView(
                        ZapPhoneUi.text(this@ZapInboxActivity, preview, 14f, if (unread > 0) ZapPhoneUi.TEXT else ZapPhoneUi.MUTED).apply {
                            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                        },
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(ZapPhoneUi.hgap(this@ZapInboxActivity, 10))
            addView(
                LinearLayout(this@ZapInboxActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    addView(ZapPhoneUi.text(this@ZapInboxActivity, time, 12f, if (unread > 0) ZapPhoneUi.GREEN else ZapPhoneUi.MUTED))
                    if (unread > 0) {
                        addView(ZapPhoneUi.gap(this@ZapInboxActivity, 6))
                        addView(ZapPhoneUi.badge(this@ZapInboxActivity, unread))
                    }
                },
            )
        }
    }

    /** What the last message looks like in one line: who, then what. Voice and photos say so. */
    private fun preview(chat: ZapConversation, m: ZapMessage): String {
        val who = when {
            m.sender == ZapMessage.ME -> t("Você: ", "You: ")
            chat.isGroup -> "${m.sender.substringBefore(' ')}: "
            else -> ""
        }
        val what = when {
            m.voiceSeconds != null -> "🎤 " + ZapPhoneUi.voiceLabel(m.voiceSeconds ?: 0, pt).replaceFirstChar { it.uppercase() }
            m.image != null && m.text == ZapMessage.PHOTO -> t("📷 Foto", "📷 Photo")
            else -> m.text
        }
        return who + what
    }

    private fun spokenRow(chat: ZapConversation, unread: Int, time: String, preview: String): String {
        val count = when {
            unread == 0 -> ""
            unread == 1 -> t("1 nova, ", "1 new, ")
            else -> t("$unread novas, ", "$unread new, ")
        }
        val kind = if (chat.isGroup) t("grupo ", "group ") else ""
        return "$kind${chat.title}, $count$time. $preview"
    }

    private fun open(chat: ZapConversation) {
        startActivity(Intent(this, ZapChatActivity::class.java).putExtra(ZapChatActivity.EXTRA_KEY, chat.key))
    }

    private fun t(portuguese: String, english: String) = if (pt) portuguese else english
}
