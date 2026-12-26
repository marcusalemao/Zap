package io.alema.zap

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageActionSpec
import com.anezium.rokidbus.shared.ConversationComposer
import com.anezium.rokidbus.shared.ConversationMessage
import com.anezium.rokidbus.shared.ConversationMessageStatus
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.LauncherArtwork
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageRow
import com.anezium.rokidbus.shared.PageSegment
import com.anezium.rokidbus.shared.PageSegmentKind
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PageTarget
import com.anezium.rokidbus.shared.PageTemplateContract
import io.alema.zap.core.BriefState
import io.alema.zap.core.ZapConversation
import io.alema.zap.core.ZapMessage
import io.alema.zap.core.ZapText
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Zap's launcher pages: the inbox and each chat as the Nexus 2 launcher draws
 * them, with the hub's own list, conversation bubbles, composer (Dictate, Type,
 * Send) and text size. This is the same engine LINE Messages and Meta Messages
 * use, so Zap reads like the rest of the glasses.
 *
 * Pure: given the inbox and a little state it returns a page. The service
 * ([ZapPluginService]) owns requests, revisions, sending and audio. The card
 * immersion stays for what pages cannot do (new message by voice, reactions,
 * read-aloud, the day's digest); the hub appends **Open app** to these pages.
 */
internal class ZapPages(private val text: ZapText, private val pt: Boolean, private val zone: ZoneId = ZoneId.systemDefault()) {

    /** What a chat page is showing right now: the messages, or a summary over them. */
    enum class Mode { CHAT, BRIEF }

    /** Everything the service knows that changes a chat page beyond the inbox itself. */
    data class ChatState(
        val mode: Mode = Mode.CHAT,
        val brief: BriefState? = null,
        /** The voice message being played, or looked for, on this page. */
        val playing: ZapMessage? = null,
        /** A one-line status under the messages ("Procurando o áudio…"), 64 chars. */
        val caption: String? = null,
    )

    /** What the hub pair can draw; the SDK strips what an older pair cannot. */
    data class Support(val interactive: Boolean, val composerTools: Boolean, val sections: Boolean)

    fun render(
        pageId: String,
        revision: Long,
        chats: List<ZapConversation>,
        support: Support,
        notificationAccess: Boolean,
        aiOn: Boolean,
        state: ChatState = ChatState(),
        thumbnail: (ZapMessage) -> LauncherArtwork? = { null },
    ): NexusPage.Content {
        if (pageId == ROOT) return inbox(revision, chats, support, notificationAccess)
        val chat = chatFor(pageId, chats)
            ?: return NexusPage.Content(revision, text.appTitle, PageBody.Summary(text = text.emptyChat), live = true)
        if (!support.interactive) {
            // A pair below the launcher bundle gets the chat as a readable document and Open app.
            return NexusPage.Content(revision, title(chat.title), document(chat), live = true)
        }
        return when (state.mode) {
            Mode.BRIEF -> briefPage(revision, chat, state.brief)
            Mode.CHAT -> conversation(revision, chat, support, aiOn, state, thumbnail)
        }
    }

    // --- inbox ------------------------------------------------------------------

    private fun inbox(revision: Long, chats: List<ZapConversation>, support: Support, notificationAccess: Boolean): NexusPage.Content {
        val today = LocalDate.ofInstant(Instant.now(), zone)
        val sorted = chats.sortedByDescending { it.lastTimeMs }
        val unread = sorted.filter { it.unread > 0 }
        val read = sorted.filter { it.unread == 0 }
        val ordered = (unread + read).take(PageTemplateContract.MAX_ITEMS)
        val rows = ordered.mapIndexed { index, chat ->
            val last = chat.last
            val when_ = last?.let { shortTime(it.timeMs, today) }
            val preview = last?.let { preview(chat, it) }
            PageRow(
                id = pageId(chat).removePrefix(CHAT_PREFIX),
                label = clip(chat.title, PageTemplateContract.MAX_LABEL_CHARS),
                sub = listOfNotNull(
                    chat.unread.takeIf { it > 0 }?.let { "● $it" },
                    when_,
                    preview,
                ).joinToString(" · ").takeIf { it.isNotBlank() }?.let { clip(it, PageTemplateContract.MAX_DETAIL_CHARS) },
                target = PageTarget.Page(pageId(chat)),
                section = when {
                    !support.sections || unread.isEmpty() -> null
                    index == 0 -> if (pt) "NÃO LIDAS" else "UNREAD"
                    index == unread.size -> if (pt) "ANTERIORES" else "EARLIER"
                    else -> null
                },
            )
        }
        val empty = if (notificationAccess) text.emptyInbox else text.noAccess
        return NexusPage.Content(revision, text.inboxTitle, PageBody.SelectableList(rows, emptyText = clip(empty, PageTemplateContract.MAX_DETAIL_CHARS)), live = true)
    }

    // --- one chat -------------------------------------------------------------------

    private fun conversation(
        revision: Long, chat: ZapConversation, support: Support, aiOn: Boolean, state: ChatState,
        thumbnail: (ZapMessage) -> LauncherArtwork?,
    ): NexusPage.Content {
        val voice = chat.voiceNotes.maxByOrNull { it.timeMs }
        val actions = listOfNotNull(
            NexusPageActionSpec(SEND, if (pt) "Enviar" else "Send", typed = NexusActionType.ComposeSend),
            when {
                voice == null -> null
                state.playing != null -> NexusPageActionSpec(STOP_AUDIO, if (pt) "Parar o áudio" else "Stop the audio", confirm = false)
                else -> NexusPageActionSpec(PLAY_AUDIO, playLabel(voice), confirm = false)
            },
            NexusPageActionSpec(BRIEF, if (pt) "✦ Resumir" else "✦ Summarize", confirm = false).takeIf { aiOn && chat.messages.isNotEmpty() },
        )
        val composer = ConversationComposer(
            recipient = clip(chat.title, PageTemplateContract.MAX_RECIPIENT_CHARS),
            sendActionId = SEND,
            maxChars = minOf(MAX_SEND_CHARS, PageSurfaceContract.MAX_COMPOSE_TEXT_CHARS),
            replyable = chat.canReply,
            unavailableText = (if (pt) "Grupo sem aviso ativo" else "Group with no live notification").takeUnless { chat.canReply },
            unavailableSub = (if (pt) "Responda pelo WhatsApp no celular" else "Reply in WhatsApp on the phone").takeUnless { chat.canReply },
            dictateLabel = (if (pt) "Ditar" else null).takeIf { support.composerTools },
            typeLabel = (if (pt) "Digitar" else null).takeIf { support.composerTools },
            sendLabel = (if (pt) "Enviar" else null).takeIf { support.composerTools },
        )
        return NexusPage.Content(
            revision, title(chat.title),
            PageBody.Conversation(
                threadKey = chat.key.take(96),
                messages = messages(chat, support.composerTools, thumbnail),
                caption = state.caption?.let { clip(it, PageTemplateContract.MAX_CAPTION_CHARS) },
                composer = composer,
            ),
            actions, live = true,
        )
    }

    /** The chat's messages oldest first, within the page's byte budget; photos as thumbnails when the pair draws them. */
    private fun messages(chat: ZapConversation, images: Boolean, thumbnail: (ZapMessage) -> LauncherArtwork?): List<ConversationMessage> {
        var remaining = 48_000
        var imageCount = 0
        var imageBytes = 0
        return chat.messages.sortedBy { it.timeMs }.takeLast(PageTemplateContract.MAX_MESSAGES).asReversed().mapNotNull { m ->
            val mine = m.sender == ZapMessage.ME
            var image = if (images && m.image != null) thumbnail(m)?.takeIf { art ->
                art.width <= PageTemplateContract.MAX_MESSAGE_IMAGE_EDGE && art.height <= PageTemplateContract.MAX_MESSAGE_IMAGE_EDGE &&
                    imageCount < PageTemplateContract.MAX_MESSAGE_IMAGES &&
                    imageBytes + decodedSize(art) <= PageTemplateContract.MAX_MESSAGE_IMAGES_TOTAL_BYTES
            } else null
            var body = clip(messageText(m, image != null), PageTemplateContract.MAX_MESSAGE_TEXT_CHARS)
            fun cost(value: String) = value.toByteArray(Charsets.UTF_8).size + 800
            if (cost(body) + (image?.data?.length ?: 0) > remaining) image = null
            val total = cost(body) + (image?.data?.length ?: 0)
            if (total > remaining) null else {
                remaining -= total
                if (image != null) { imageCount++; imageBytes += decodedSize(image) }
                ConversationMessage(
                    id = messageId(m),
                    role = if (mine) ConversationRole.OURS else ConversationRole.RECEIVED,
                    text = body,
                    sender = if (chat.isGroup && !mine) clip(m.sender, PageTemplateContract.MAX_SENDER_CHARS) else null,
                    status = if (mine) ConversationMessageStatus.HANDED_OFF else null,
                    image = image,
                )
            }
        }.asReversed()
    }

    /** What a message says in its bubble. A voice message says so with its length; a photo with a thumbnail says nothing twice. */
    private fun messageText(m: ZapMessage, hasImage: Boolean): String = when {
        m.voiceSeconds != null -> text.voiceRow(m.voiceSeconds)
        m.image != null && (m.text.isBlank() || m.text == ZapMessage.PHOTO) -> if (hasImage) "" else ZapMessage.PHOTO
        m.image != null -> if (hasImage) m.text else "📷 ${m.text}"
        else -> m.text.ifBlank { "…" }
    }

    /** The chat as a read-only document, for a hub pair that cannot draw conversations yet. */
    private fun document(chat: ZapConversation): PageBody.Document {
        val today = LocalDate.ofInstant(Instant.now(), zone)
        var n = 0
        val segments = chat.messages.sortedBy { it.timeMs }.takeLast(PageTemplateContract.MAX_MESSAGES).flatMap { m ->
            listOf(
                PageSegment("h${n++}", PageSegmentKind.HEADER, "${senderLabel(m)} · ${shortTime(m.timeMs, today)}"),
                PageSegment("p${n++}", PageSegmentKind.PROSE, clip(messageText(m, false), PageTemplateContract.MAX_TEXT_CHARS)),
            )
        }
        return PageBody.Document(segments.ifEmpty { listOf(PageSegment("empty", PageSegmentKind.ASIDE, text.emptyChat)) })
    }

    // --- the summary over a chat ---------------------------------------------------------

    private fun briefPage(revision: Long, chat: ZapConversation, brief: BriefState?): NexusPage.Content {
        val voice = chat.voiceNotes.size
        val segments = ArrayList<PageSegment>()
        when (brief) {
            null, BriefState.Loading -> segments += PageSegment("loading", PageSegmentKind.ASIDE, text.briefLoading(chat.messages.size, voice))
            is BriefState.Failed -> segments += PageSegment("failed", PageSegmentKind.ASIDE, text.briefError(brief.error))
            is BriefState.Ready -> {
                val b = brief.brief
                segments += PageSegment("title", PageSegmentKind.HEADER, text.briefTitle(chat.messages.size, voice))
                segments += PageSegment("summary", PageSegmentKind.PROSE, clip(b.summary, PageTemplateContract.MAX_TEXT_CHARS))
                if (b.voiceMissing > 0) segments += PageSegment("missing", PageSegmentKind.ASIDE, text.voiceLeftOut(b.voiceMissing))
                if (b.replies.isNotEmpty()) {
                    segments += PageSegment("replies", PageSegmentKind.ASIDE, (if (pt) "Sugestões: " else "Suggestions: ") + b.replies.joinToString(" · ") { "“$it”" })
                }
            }
        }
        val actions = listOf(NexusPageActionSpec(BACK_TO_CHAT, if (pt) "Voltar à conversa" else "Back to the chat", confirm = false))
        return NexusPage.Content(revision, title(chat.title), PageBody.Document(segments, footer = if (pt) "Resumo feito pela IA, com a sua chave" else "AI summary, with your key"), actions, live = true)
    }

    // --- words -------------------------------------------------------------------

    private fun playLabel(voice: ZapMessage): String {
        val s = voice.voiceSeconds ?: 0
        val length = if (s > 0) " %d:%02d".format(s / 60, s % 60) else ""
        return clip((if (pt) "▶ Ouvir áudio" else "▶ Play audio") + length, 24)
    }

    private fun preview(chat: ZapConversation, m: ZapMessage): String {
        val what = when {
            m.voiceSeconds != null -> text.voiceRow(m.voiceSeconds)
            m.image != null && (m.text.isBlank() || m.text == ZapMessage.PHOTO) -> ZapMessage.PHOTO
            else -> m.text
        }
        return when {
            m.sender == ZapMessage.ME -> "${text.me}: $what"
            chat.isGroup -> "${m.sender.substringBefore(' ')}: $what"
            else -> what
        }
    }

    private fun senderLabel(m: ZapMessage) = if (m.sender == ZapMessage.ME) text.me else m.sender

    private fun shortTime(timeMs: Long, today: LocalDate): String {
        val day = Instant.ofEpochMilli(timeMs).atZone(zone)
        return when (day.toLocalDate()) {
            today -> day.format(HOUR)
            today.minusDays(1) -> text.yesterday
            else -> day.format(DAY)
        }
    }

    private fun title(value: String) = clip(value, PageSurfaceContract.MAX_TITLE_CHARS)
    private fun clip(value: String, limit: Int) = if (value.length <= limit) value else value.take(limit - 1) + "…"
    private fun decodedSize(art: LauncherArtwork) = art.data.length / 4 * 3

    companion object {
        const val ROOT = "zap:main"
        private const val CHAT_PREFIX = "zap:chat:"
        const val SEND = "send"
        const val PLAY_AUDIO = "play-audio"
        const val STOP_AUDIO = "stop-audio"
        const val BRIEF = "brief"
        const val BACK_TO_CHAT = "back-to-chat"
        /** WhatsApp's own cap on a message sent through its link is far higher; this keeps a dictation sane. */
        const val MAX_SEND_CHARS = 1_000
        private val HOUR: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM")

        /** A chat's page id: its key hashed, so a WhatsApp key never travels in a page id. */
        fun pageId(chat: ZapConversation): String = pageId(chat.key)
        fun pageId(key: String): String = CHAT_PREFIX + MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
        fun isChatPage(pageId: String) = pageId.startsWith(CHAT_PREFIX)
        fun chatFor(pageId: String, chats: List<ZapConversation>): ZapConversation? = chats.firstOrNull { pageId(it) == pageId }

        fun messageId(m: ZapMessage): String = "m" + MessageDigest.getInstance("SHA-256")
            .digest("${m.timeMs}|${m.sender}|${m.text}".toByteArray(Charsets.UTF_8)).take(6).joinToString("") { "%02x".format(it) }

        /**
         * A bubble thumbnail from a stored photo: at most 160 px on each side and 12 KiB,
         * as the launcher bundle requires. Null when the photo cannot be made that small.
         */
        fun thumbnail(bytes: ByteArray): LauncherArtwork? {
            val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val edge = PageTemplateContract.MAX_MESSAGE_IMAGE_EDGE
            val scale = minOf(1f, edge.toFloat() / maxOf(full.width, full.height))
            val w = maxOf(1, (full.width * scale).toInt())
            val h = maxOf(1, (full.height * scale).toInt())
            val small = if (scale < 1f) Bitmap.createScaledBitmap(full, w, h, true) else full
            var quality = 80
            while (quality >= 20) {
                val out = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val jpeg = out.toByteArray()
                if (jpeg.size <= PageTemplateContract.MAX_MESSAGE_IMAGE_BYTES) {
                    return runCatching { LauncherArtwork(w, h, Base64.encodeToString(jpeg, Base64.NO_WRAP), LauncherArtwork.JPEG) }.getOrNull()
                }
                quality -= 15
            }
            return null
        }
    }
}
