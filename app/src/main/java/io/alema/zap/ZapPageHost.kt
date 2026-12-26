package io.alema.zap

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageAction
import com.anezium.rokidbus.client.plugin.NexusPageActionMode
import com.anezium.rokidbus.client.plugin.NexusPageClosed
import com.anezium.rokidbus.client.plugin.NexusPageRequest
import com.anezium.rokidbus.client.plugin.NexusPageResult
import com.anezium.rokidbus.client.plugin.NexusPageVisibility
import com.anezium.rokidbus.client.plugin.NexusPluginClient
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.LauncherArtwork
import io.alema.zap.core.BriefState
import io.alema.zap.core.SendOutcome
import io.alema.zap.core.ZapConversation
import io.alema.zap.core.ZapMessage
import io.alema.zap.core.ZapText
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Serves Zap's launcher pages for [ZapPluginService]: keeps the open requests,
 * the revision floor, what each chat page is showing, and answers the hub's
 * callbacks. Sending goes the same way as from the immersion
 * ([ZapSender.deliver]); audio plays through [ZapVoiceNotes] like on the cards.
 *
 * All calls arrive on the main thread; the few things that block (finding a
 * voice note file, decoding a photo) run on a thread and publish a newer
 * revision when they land, while the page is still visible.
 */
internal class ZapPageHost(private val context: Context, private val client: () -> NexusPluginClient?) {
    private val main = Handler(Looper.getMainLooper())
    private val text = ZapText()
    private val pt = java.util.Locale.getDefault().language == "pt"
    private val pages = ZapPages(text, pt)

    private val requests = linkedMapOf<String, NexusPageRequest>()
    private val visible = linkedSetOf<String>()
    private val states = HashMap<String, ZapPages.ChatState>()
    private val answers = linkedMapOf<String, NexusPageResult>()
    private val thumbnails = HashMap<String, LauncherArtwork?>()
    private val thumbnailsLoading = HashSet<String>()
    private var revision = 0L
    private var publishPending = false
    private var unobserve: (() -> Unit)? = null

    /** The inbox changes while a page is open: redraw what is on the lens, at most twice a second. */
    fun start() {
        if (unobserve != null) return
        unobserve = ZapInbox.observe { main.post { schedulePublish() } }
    }

    fun stop() {
        unobserve?.invoke(); unobserve = null
        requests.clear(); visible.clear(); states.clear()
    }

    val hasPages: Boolean get() = requests.isNotEmpty()

    // --- hub callbacks ------------------------------------------------------------

    fun onRequest(request: NexusPageRequest): NexusPage {
        requests[request.pageId] = request
        // A refresh after a cover or a reconnect starts the page over: no summary or playback is kept.
        if (request.reason != com.anezium.rokidbus.client.plugin.NexusPageRequestReason.OPEN) states.remove(request.pageId)
        return render(request.pageId, request.minimumRevision)
    }

    fun onVisibility(visibility: NexusPageVisibility) {
        if (visibility.pageId !in requests) return
        if (visibility.visible) {
            visible += visibility.pageId
            // Reading a chat on the lens is reading it: the unread count goes, as on the cards.
            chat(visibility.pageId)?.let { ZapInbox.markRead(context, it.key) }
        } else {
            visible -= visibility.pageId
            if (states[visibility.pageId]?.playing != null) stopAudio(visibility.pageId)
        }
    }

    fun onClosed(closed: NexusPageClosed) {
        requests.remove(closed.pageId)
        visible -= closed.pageId
        if (states[closed.pageId]?.playing != null) stopAudio(closed.pageId)
        states.remove(closed.pageId)
    }

    fun onAction(action: NexusPageAction): NexusPageResult {
        answers[action.invocationId]?.let { return it }
        if (action.pageId !in requests) return NexusPageResult.rejected()
        val result = when (action.actionId) {
            ZapPages.SEND -> send(action)
            ZapPages.PLAY_AUDIO -> playAudio(action)
            ZapPages.STOP_AUDIO -> { stopAudio(action.pageId); NexusPageResult.done(replacement = render(action.pageId)) }
            ZapPages.BRIEF -> summarize(action)
            ZapPages.BACK_TO_CHAT -> {
                update(action.pageId) { it.copy(mode = ZapPages.Mode.CHAT, brief = null) }
                NexusPageResult.done(replacement = render(action.pageId))
            }
            else -> NexusPageResult.rejected()
        }
        answers[action.invocationId] = result
        while (answers.size > 64) answers.remove(answers.keys.first())
        return result
    }

    // --- drawing ------------------------------------------------------------------

    private fun render(pageId: String, floor: Long? = null): NexusPage.Content {
        revision = maxOf(revision + 1, (floor ?: -1L) + 1)
        val c = client()
        val support = ZapPages.Support(
            interactive = c?.supportsLauncherInteractive() == true,
            composerTools = c?.supportsComposerTools() == true,
            sections = c?.supportsRowSections() == true,
        )
        return pages.render(
            pageId, revision, ZapInbox.list(context), support,
            notificationAccess = ZapSendService.isNotificationAccessGranted(context),
            aiOn = ZapAi.enabled(context),
            state = states[pageId] ?: ZapPages.ChatState(),
            thumbnail = ::thumbnail,
        )
    }

    private fun schedulePublish() {
        if (publishPending) return
        publishPending = true
        main.postDelayed({ publishPending = false; publish() }, PUBLISH_DELAY_MS)
    }

    private fun publish(only: String? = null) {
        visible.toList().forEach { pageId ->
            if (only != null && pageId != only) return@forEach
            val request = requests[pageId] ?: return@forEach
            val result = client()?.publishPage(request, render(pageId))
            if (result != NexusSdkResult.SENT) Log.i(TAG, "publish $pageId: $result")
        }
    }

    private fun update(pageId: String, change: (ZapPages.ChatState) -> ZapPages.ChatState) {
        states[pageId] = change(states[pageId] ?: ZapPages.ChatState())
    }

    private fun chat(pageId: String): ZapConversation? =
        if (ZapPages.isChatPage(pageId)) ZapPages.chatFor(pageId, ZapInbox.list(context)) else null

    /** A bubble thumbnail from the cache; a miss starts decoding off the main thread and republishes when it lands. */
    private fun thumbnail(m: ZapMessage): LauncherArtwork? {
        val key = m.image ?: return null
        if (thumbnails.containsKey(key)) return thumbnails[key]
        if (thumbnailsLoading.add(key)) {
            Thread {
                val art = ZapPhotos.loadAny(context, key)?.let { ZapPages.thumbnail(it.bytes) }
                main.post {
                    thumbnails[key] = art
                    thumbnailsLoading -= key
                    while (thumbnails.size > 64) thumbnails.remove(thumbnails.keys.first())
                    if (art != null) schedulePublish()
                }
            }.start()
        }
        return null
    }

    // --- replying -----------------------------------------------------------------

    /**
     * The composer's Send. The hub gives this eight seconds; [ZapSender.deliver] answers
     * well inside that when WhatsApp's reply action is alive, and otherwise reopens the
     * chat in WhatsApp with the text typed, which also counts as handed off.
     */
    private fun send(action: NexusPageAction): NexusPageResult {
        if (action.mode != NexusPageActionMode.COMPOSE || action.typed != NexusActionType.ComposeSend) return NexusPageResult.rejected()
        val chat = chat(action.pageId) ?: return NexusPageResult.rejected(code = NexusPageResult.CODE_AUTHORITY_LOST)
        if (!chat.canReply) return NexusPageResult.rejected(code = NexusPageResult.CODE_AUTHORITY_LOST)
        val body = action.text?.trim().orEmpty()
        if (body.isEmpty() || body.length > ZapPages.MAX_SEND_CHARS) return NexusPageResult.rejected(if (pt) "Mensagem vazia ou longa demais" else "Empty or oversized message")
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<SendOutcome?>(null)
        ZapSender.deliver(context, chat.recipient(), body) { outcome.set(it); latch.countDown() }
        latch.await(SEND_WAIT_MS, TimeUnit.MILLISECONDS)
        return when (outcome.get()) {
            SendOutcome.SENT -> NexusPageResult.done(if (pt) "Enviado" else "Sent", replacement = render(action.pageId))
            SendOutcome.OPENED_FOR_THUMB, SendOutcome.HELPER_OFF, SendOutcome.WAITING_FOR_UNLOCK ->
                NexusPageResult.done(if (pt) "No WhatsApp do celular: toque em Enviar lá" else "In WhatsApp on the phone: tap Send there", replacement = render(action.pageId))
            SendOutcome.NOT_INSTALLED -> NexusPageResult.rejected(if (pt) "WhatsApp não encontrado no celular" else "WhatsApp not found on the phone", code = NexusPageResult.CODE_NOT_SENT)
            SendOutcome.FAILED -> NexusPageResult.rejected(if (pt) "Não consegui enviar" else "Couldn't send", code = NexusPageResult.CODE_NOT_SENT)
            // Still on its way after the wait: WhatsApp has it or is being opened; the hub shows it unconfirmed.
            null -> NexusPageResult.rejected(if (pt) "Sem confirmação; veja no celular" else "Unconfirmed; check the phone")
        }
    }

    // --- voice messages -------------------------------------------------------------

    private fun playAudio(action: NexusPageAction): NexusPageResult {
        val chat = chat(action.pageId) ?: return NexusPageResult.stale()
        val voice = chat.voiceNotes.maxByOrNull { it.timeMs } ?: return NexusPageResult.stale()
        when {
            !ZapVoiceNotes.hasAccess(context) ->
                return NexusPageResult.rejected(if (pt) "Libere a pasta de áudios no Zap, no celular" else "Allow the voice notes folder in Zap on the phone")
            !ZapVoiceNotes.privateOutput(context) ->
                return NexusPageResult.rejected(if (pt) "Conecte os óculos ou um fone para ouvir" else "Connect the glasses or earphones to listen")
        }
        ZapVoiceNotes.stop()
        update(action.pageId) { it.copy(playing = voice, caption = if (pt) "Procurando o áudio…" else "Finding the voice message…") }
        val pageId = action.pageId
        Thread {
            val uri = ZapVoiceNotes.find(context, voice)
            main.post {
                if (states[pageId]?.playing != voice) return@post
                if (uri == null) {
                    update(pageId) { it.copy(playing = null, caption = if (pt) "Áudio não encontrado no celular" else "Voice message not found on the phone") }
                    publish(pageId)
                    return@post
                }
                ZapVoiceNotes.play(
                    context, uri,
                    onStarted = { main.post { update(pageId) { it.copy(caption = if (pt) "▶ Tocando…" else "▶ Playing…") }; publish(pageId) } },
                    onDone = { main.post { update(pageId) { it.copy(playing = null, caption = null) }; publish(pageId) } },
                    onError = { main.post { update(pageId) { it.copy(playing = null, caption = if (pt) "Não consegui tocar o áudio" else "Couldn't play the voice message") }; publish(pageId) } },
                )
            }
        }.start()
        return NexusPageResult.done(replacement = render(pageId))
    }

    private fun stopAudio(pageId: String) {
        ZapVoiceNotes.stop()
        update(pageId) { it.copy(playing = null, caption = null) }
    }

    // --- summary ------------------------------------------------------------------

    private fun summarize(action: NexusPageAction): NexusPageResult {
        val chat = chat(action.pageId) ?: return NexusPageResult.stale()
        if (!ZapAi.ready(context)) {
            return NexusPageResult.rejected(if (pt) "Cole a chave de IA nos ajustes do Zap" else "Paste an AI key in Zap's settings")
        }
        val pageId = action.pageId
        update(pageId) { it.copy(mode = ZapPages.Mode.BRIEF, brief = BriefState.Loading) }
        ZapAi.summarize(context, chat, chat.messages) { state ->
            main.post {
                if (states[pageId]?.mode != ZapPages.Mode.BRIEF) return@post
                update(pageId) { it.copy(brief = state) }
                publish(pageId)
            }
        }
        return NexusPageResult.done(replacement = render(pageId))
    }

    private companion object {
        const val TAG = "ZapPages"
        const val PUBLISH_DELAY_MS = 400L
        /** Under the hub's eight seconds, with room for the result to travel. */
        const val SEND_WAIT_MS = 6_000L
    }
}
