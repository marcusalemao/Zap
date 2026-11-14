package io.alema.zap

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import io.alema.zap.core.BriefError
import io.alema.zap.core.BriefState
import io.alema.zap.core.SendOutcome
import io.alema.zap.core.WhatsAppLink
import io.alema.zap.core.ZapConversation
import io.alema.zap.core.ZapMessage

/**
 * One chat on the phone: the messages Zap has (newest at the bottom, like
 * WhatsApp), voice messages with "Ouvir" (the original audio, never a
 * synthetic voice), photos, a summary on demand, and a reply box.
 *
 * Replying goes the same two routes as on the glasses ([ZapSender.deliver]):
 * WhatsApp's own reply action while its notification is alive, otherwise
 * the chat reopened in WhatsApp with the text typed in.
 */
class ZapChatActivity : Activity() {
    private val pt = ZapPhoneUi.pt()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var key: String
    private lateinit var thread: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var header: LinearLayout
    private lateinit var composer: LinearLayout
    private lateinit var input: EditText
    private var unobserve: (() -> Unit)? = null
    private var chat: ZapConversation? = null

    /** Which voice message is playing (or being looked up), so its button shows "Parar". */
    private var playing: ZapMessage? = null
    private var brief: BriefState? = null
    private var pendingAudio: ZapMessage? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        key = intent.getStringExtra(EXTRA_KEY) ?: run { finish(); return }
        window.statusBarColor = ZapPhoneUi.BG
        window.navigationBarColor = ZapPhoneUi.BG
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        thread = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ZapPhoneUi.dp(this@ZapChatActivity, 12), 0, ZapPhoneUi.dp(this@ZapChatActivity, 12))
        }
        scroll = ScrollView(this).apply { isFillViewport = true; addView(thread) }
        composer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(ZapPhoneUi.divider(this@ZapChatActivity))
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(ZapPhoneUi.divider(this@ZapChatActivity))
            addView(composer)
        }
        setContentView(ZapPhoneUi.frame(this, column))
    }

    override fun onResume() {
        super.onResume()
        render(scrollToEnd = true)
        unobserve = ZapInbox.observe { render(scrollToEnd = true) }
    }

    override fun onPause() {
        super.onPause()
        unobserve?.invoke(); unobserve = null
        stopAudio()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VOICE_FOLDER) return
        val tree = data?.data?.takeIf { resultCode == RESULT_OK }
        if (tree != null) {
            ZapVoiceNotes.remember(this, tree)
            pendingAudio?.let { play(it) }
        }
        pendingAudio = null
    }

    // --- drawing ------------------------------------------------------------------

    private fun render(scrollToEnd: Boolean) {
        val current = ZapInbox.list(this).firstOrNull { it.key == key }
        chat = current
        if (current == null) {
            // Pruned away while open (older than the days kept): nothing to show.
            finish()
            return
        }
        ZapInbox.markRead(this, key)
        renderTitle(current)
        renderThread(current)
        renderComposer(current)
        if (scrollToEnd) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderTitle(c: ZapConversation) {
        header.removeAllViews()
        val subtitle = when {
            c.isGroup -> t("Grupo", "Group")
            c.waDigits != null -> "+" + c.waDigits
            else -> t("Sem número conhecido", "No known number")
        }
        header.addView(
            ZapPhoneUi.topBar(
                this,
                leading = ZapPhoneUi.roundButton(this, "‹", t("Voltar para as conversas", "Back to chats")) { finish() },
                title = c.title,
                subtitle = subtitle,
                ZapPhoneUi.roundButton(this, "✦", t("Resumir esta conversa", "Summarize this chat")) { summarize(c) },
                ZapPhoneUi.roundButton(this, "↗", t("Abrir no WhatsApp", "Open in WhatsApp")) { openInWhatsApp(c) },
            ),
        )
    }

    private fun renderThread(c: ZapConversation) {
        thread.removeAllViews()
        var lastDay = ""
        c.messages.sortedBy { it.timeMs }.forEach { m ->
            val day = ZapPhoneUi.time(m.timeMs, pt).substringBefore(' ').let { if (it.contains(':')) t("hoje", "today") else it }
            if (day != lastDay) {
                lastDay = day
                thread.addView(
                    ZapPhoneUi.text(this, day, 12f, ZapPhoneUi.MUTED).apply { gravity = Gravity.CENTER },
                    ZapPhoneUi.block(this, bottomDp = 8),
                )
            }
            thread.addView(bubble(c, m), ZapPhoneUi.block(this, bottomDp = 6))
        }
        brief?.let { thread.addView(briefCard(it), ZapPhoneUi.block(this, bottomDp = 8)) }
        if (c.messages.size >= io.alema.zap.core.InboxRules.MAX_MESSAGES) {
            thread.addView(
                ZapPhoneUi.text(this, t("O Zap guarda as últimas ${c.messages.size} mensagens desta conversa. O resto está no WhatsApp.", "Zap keeps the last ${c.messages.size} messages of this chat. The rest is in WhatsApp."), 12f, ZapPhoneUi.MUTED).apply { gravity = Gravity.CENTER },
                ZapPhoneUi.block(this),
            )
        }
    }

    /** One message. Mine on the right in dark green; theirs on the left. One TalkBack item each, with the controls inside. */
    private fun bubble(c: ZapConversation, m: ZapMessage): View {
        val mine = m.sender == ZapMessage.ME
        val voice = m.voiceSeconds
        val time = ZapPhoneUi.time(m.timeMs, pt)
        val who = when {
            mine -> t("Você", "You")
            else -> m.sender
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ZapPhoneUi.rounded(if (mine) ZapPhoneUi.MINE else ZapPhoneUi.CARD_RAISED, 18, this@ZapChatActivity)
            val pad = ZapPhoneUi.dp(this@ZapChatActivity, 12)
            setPadding(pad, ZapPhoneUi.dp(this@ZapChatActivity, 8), pad, ZapPhoneUi.dp(this@ZapChatActivity, 8))
            if (c.isGroup && !mine) addView(ZapPhoneUi.text(this@ZapChatActivity, m.sender, 13f, ZapPhoneUi.GREEN, bold = true))
            when {
                voice != null -> addView(voiceRow(m, voice))
                else -> {
                    m.image?.let { imageKey -> photo(imageKey)?.let { addView(it) } }
                    if (m.text.isNotBlank() && m.text != ZapMessage.PHOTO) {
                        addView(ZapPhoneUi.text(this@ZapChatActivity, m.text, 16f).apply { setTextIsSelectable(true) })
                    }
                }
            }
            addView(ZapPhoneUi.text(this@ZapChatActivity, time, 11f, ZapPhoneUi.MUTED).apply { gravity = Gravity.END })
            val spokenBody = when {
                voice != null -> ZapPhoneUi.voiceLabel(voice, pt)
                m.image != null && m.text == ZapMessage.PHOTO -> t("foto", "photo")
                m.image != null -> t("foto: ${m.text}", "photo: ${m.text}")
                else -> m.text
            }
            contentDescription = "$who, $time: $spokenBody"
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
            // No bubble wider than four fifths of the screen, like any messenger.
            val maxWidth = (resources.displayMetrics.widthPixels * 0.8).toInt()
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.post { if (body.width > maxWidth) { body.layoutParams = body.layoutParams.apply { width = maxWidth }; body.requestLayout() } }
        }
    }

    /** "▶ Ouvir" with the length; "■ Parar" while it plays. The original audio, from WhatsApp's own folder. */
    private fun voiceRow(m: ZapMessage, seconds: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val isPlaying = playing == m
        addView(
            ZapPhoneUi.roundButton(
                this@ZapChatActivity,
                if (isPlaying) "■" else "▶",
                if (isPlaying) t("Parar o áudio", "Stop the voice message") else t("Ouvir o ", "Play the ") + ZapPhoneUi.voiceLabel(seconds, pt),
                filled = true,
            ) { if (isPlaying) { stopAudio(); render(false) } else play(m) },
        )
        addView(ZapPhoneUi.hgap(this@ZapChatActivity, 10))
        addView(
            ZapPhoneUi.text(
                this@ZapChatActivity,
                if (isPlaying) t("Tocando…", "Playing…") else t("Áudio · ", "Voice · ") + ZapPhoneUi.seconds(seconds, pt),
                15f,
            ),
        )
    }

    private fun photo(imageKey: String): View? {
        val p = ZapPhotos.loadAny(this, imageKey) ?: return null
        val bitmap = BitmapFactory.decodeByteArray(p.bytes, 0, p.bytes.size) ?: return null
        val w = ZapPhoneUi.dp(this, 220)
        val h = (w * bitmap.height / bitmap.width.coerceAtLeast(1)).coerceIn(ZapPhoneUi.dp(this, 80), ZapPhoneUi.dp(this, 320))
        return ImageView(this).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = ZapPhoneUi.rounded(ZapPhoneUi.CARD, 12, this@ZapChatActivity)
            layoutParams = LinearLayout.LayoutParams(w, h).apply { bottomMargin = ZapPhoneUi.dp(this@ZapChatActivity, 6) }
            contentDescription = t("Foto recebida", "Received photo")
        }
    }

    // --- voice messages ----------------------------------------------------------

    private fun play(m: ZapMessage) {
        if (!ZapVoiceNotes.hasAccess(this)) {
            pendingAudio = m
            android.app.AlertDialog.Builder(this)
                .setTitle(t("Onde o WhatsApp guarda os áudios", "Where WhatsApp keeps voice messages"))
                .setMessage(
                    t(
                        "Para tocar o áudio original, o Zap precisa ver só a pasta de áudios do WhatsApp. Na próxima tela, toque em \"Usar esta pasta\".",
                        "To play the original audio, Zap needs to see WhatsApp's voice notes folder, nothing else. On the next screen, tap \"Use this folder\".",
                    ),
                )
                .setPositiveButton(t("Escolher pasta", "Choose folder")) { _, _ ->
                    runCatching { startActivityForResult(ZapVoiceNotes.pickIntent(ZapSender.whatsAppPackage(this) == WhatsAppLink.BUSINESS_PACKAGE), REQUEST_VOICE_FOLDER) }
                }
                .setNegativeButton(t("Agora não", "Not now")) { _, _ -> pendingAudio = null }
                .show()
            return
        }
        stopAudio()
        playing = m
        render(false)
        Thread {
            val uri: Uri? = ZapVoiceNotes.find(this, m)
            main.post {
                if (playing != m) return@post
                if (uri == null) {
                    playing = null
                    render(false)
                    toast(t("Não achei este áudio no celular. Abra-o uma vez no WhatsApp e tente de novo.", "Couldn't find this voice message on the phone. Open it once in WhatsApp and try again."))
                    return@post
                }
                ZapVoiceNotes.play(
                    this, uri,
                    onStarted = {},
                    onDone = { main.post { if (playing == m) { playing = null; render(false) } } },
                    onError = { main.post { if (playing == m) { playing = null; render(false); toast(t("Não consegui tocar o áudio", "Couldn't play the voice message")) } } },
                )
            }
        }.start()
    }

    private fun stopAudio() {
        playing = null
        ZapVoiceNotes.stop()
    }

    // --- summary -------------------------------------------------------------------

    private fun summarize(c: ZapConversation) {
        if (!ZapAi.ready(this)) {
            android.app.AlertDialog.Builder(this)
                .setTitle(t("Resumo precisa de uma chave de IA", "Summaries need an AI key"))
                .setMessage(t("Nos ajustes, cole a chave do provedor que você escolheu (Gemini ouve os áudios). A conversa vai direto para ele, com a sua chave.", "In settings, paste the key of the provider you chose (Gemini hears the audio). The chat goes straight to it, with your key."))
                .setPositiveButton(t("Abrir ajustes", "Open settings")) { _, _ -> startActivity(Intent(this, ZapSettingsActivity::class.java)) }
                .setNegativeButton(t("Cancelar", "Cancel"), null)
                .show()
            return
        }
        brief = BriefState.Loading
        render(true)
        ZapAi.summarize(this, c, c.messages) { state -> main.post { brief = state; render(true) } }
    }

    private fun briefCard(state: BriefState): View = ZapPhoneUi.card(this, raised = true).apply {
        addView(ZapPhoneUi.text(this@ZapChatActivity, t("✦ Resumo", "✦ Summary"), 13f, ZapPhoneUi.GREEN, bold = true))
        addView(ZapPhoneUi.gap(this@ZapChatActivity, 6))
        when (state) {
            BriefState.Loading -> addView(ZapPhoneUi.text(this@ZapChatActivity, t("Resumindo…", "Summarizing…"), 15f, ZapPhoneUi.MUTED))
            is BriefState.Failed -> addView(ZapPhoneUi.text(this@ZapChatActivity, briefErrorText(state.error), 15f, ZapPhoneUi.MUTED))
            is BriefState.Ready -> {
                val b = state.brief
                addView(ZapPhoneUi.text(this@ZapChatActivity, b.summary, 16f).apply { setTextIsSelectable(true) })
                if (b.voiceMissing > 0) {
                    addView(ZapPhoneUi.gap(this@ZapChatActivity, 4))
                    addView(ZapPhoneUi.text(this@ZapChatActivity, t("${b.voiceMissing} áudio(s) ficaram de fora.", "${b.voiceMissing} voice message(s) left out."), 12f, ZapPhoneUi.MUTED))
                }
                if (b.replies.isNotEmpty()) {
                    addView(ZapPhoneUi.gap(this@ZapChatActivity, 10))
                    addView(
                        LinearLayout(this@ZapChatActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            b.replies.forEach { reply ->
                                addView(
                                    ZapPhoneUi.pill(this@ZapChatActivity, reply, primary = false, spoken = t("Usar resposta: $reply", "Use reply: $reply")) {
                                        input.setText(reply); input.setSelection(reply.length); input.requestFocus()
                                    },
                                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ZapPhoneUi.dp(this@ZapChatActivity, 8) },
                                )
                            }
                        },
                    )
                }
            }
        }
        contentDescription = when (state) {
            BriefState.Loading -> t("Resumo: resumindo", "Summary: summarizing")
            is BriefState.Failed -> t("Resumo: ", "Summary: ") + briefErrorText(state.error)
            is BriefState.Ready -> t("Resumo: ", "Summary: ") + state.brief.summary
        }
    }

    private fun briefErrorText(e: BriefError): String = when (e) {
        BriefError.NO_KEY -> t("Sem chave de IA nos ajustes.", "No AI key in settings.")
        BriefError.BAD_KEY -> t("A chave de IA foi recusada.", "The AI key was refused.")
        BriefError.OFFLINE -> t("Sem internet agora.", "No internet right now.")
        BriefError.LIMIT -> t("O provedor de IA pediu para esperar.", "The AI provider asked to wait.")
        BriefError.FAILED -> t("O resumo falhou. Tente de novo.", "The summary failed. Try again.")
    }

    // --- replying ------------------------------------------------------------------

    private fun renderComposer(c: ZapConversation) {
        if (composer.childCount > 0 && ::input.isInitialized && composerFor == c.canReply) return
        composerFor = c.canReply
        composer.removeAllViews()
        if (!c.canReply) {
            composer.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ZapPhoneUi.dp(this@ZapChatActivity, 16), ZapPhoneUi.dp(this@ZapChatActivity, 10), ZapPhoneUi.dp(this@ZapChatActivity, 16), ZapPhoneUi.dp(this@ZapChatActivity, 10))
                    addView(ZapPhoneUi.text(this@ZapChatActivity, t("Grupo sem aviso ativo: responda pelo WhatsApp.", "Group with no live notification: reply in WhatsApp."), 13f, ZapPhoneUi.MUTED))
                    addView(ZapPhoneUi.gap(this@ZapChatActivity, 8))
                    addView(ZapPhoneUi.pill(this@ZapChatActivity, t("Abrir no WhatsApp", "Open in WhatsApp"), primary = true) { openInWhatsApp(c) })
                },
            )
            return
        }
        input = EditText(this).apply {
            hint = t("Mensagem", "Message")
            setHintTextColor(ZapPhoneUi.MUTED)
            setTextColor(ZapPhoneUi.TEXT)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 5
            background = ZapPhoneUi.rounded(ZapPhoneUi.CARD_RAISED, 24, this@ZapChatActivity)
            setPadding(ZapPhoneUi.dp(this@ZapChatActivity, 16), ZapPhoneUi.dp(this@ZapChatActivity, 12), ZapPhoneUi.dp(this@ZapChatActivity, 16), ZapPhoneUi.dp(this@ZapChatActivity, 12))
            minHeight = ZapPhoneUi.dp(this@ZapChatActivity, 48)
            contentDescription = t("Caixa de mensagem para ${c.title}", "Message box for ${c.title}")
            setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        composer.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                setPadding(ZapPhoneUi.dp(this@ZapChatActivity, 12), ZapPhoneUi.dp(this@ZapChatActivity, 8), ZapPhoneUi.dp(this@ZapChatActivity, 12), ZapPhoneUi.dp(this@ZapChatActivity, 8))
                addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(ZapPhoneUi.hgap(this@ZapChatActivity, 8))
                addView(ZapPhoneUi.roundButton(this@ZapChatActivity, "➤", t("Enviar", "Send"), filled = true) { send() })
            },
        )
    }

    private var composerFor: Boolean? = null

    private fun send() {
        val c = chat ?: return
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        input.isEnabled = false
        ZapSender.deliver(this, c.recipient(), text) { outcome ->
            main.post {
                input.isEnabled = true
                when (outcome) {
                    SendOutcome.SENT -> { input.setText(""); toast(t("Enviado", "Sent")) }
                    SendOutcome.WAITING_FOR_UNLOCK, SendOutcome.OPENED_FOR_THUMB, SendOutcome.HELPER_OFF -> {
                        input.setText("")
                        toast(t("Aberto no WhatsApp com o texto pronto: toque em Enviar lá.", "Opened in WhatsApp with the text ready: tap Send there."))
                    }
                    SendOutcome.NOT_INSTALLED -> toast(t("WhatsApp não encontrado neste celular.", "WhatsApp not found on this phone."))
                    SendOutcome.FAILED -> toast(t("Não consegui enviar. Abra a conversa no WhatsApp.", "Couldn't send. Open the chat in WhatsApp."))
                }
            }
        }
    }

    private fun openInWhatsApp(c: ZapConversation) {
        val pkg = ZapSender.whatsAppPackage(this) ?: return toast(t("WhatsApp não encontrado neste celular.", "WhatsApp not found on this phone."))
        val intent = c.waDigits?.let { Intent(Intent.ACTION_VIEW, Uri.parse(WhatsAppLink.appUri(it, null))).setPackage(pkg) }
            ?: packageManager.getLaunchIntentForPackage(pkg)
            ?: return
        runCatching { startActivity(intent) }.onFailure { toast(t("Não consegui abrir o WhatsApp.", "Couldn't open WhatsApp.")) }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun t(portuguese: String, english: String) = if (pt) portuguese else english

    companion object {
        const val EXTRA_KEY = "key"
        private const val REQUEST_VOICE_FOLDER = 41
    }
}
