package dev.behradhz.meowzix.data.telegram

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.BuildConfig
import dev.behradhz.meowzix.data.recommendation.ResearchDatasetPackage
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.telegram.OfficialCommunity
import dev.behradhz.meowzix.domain.telegram.OfficialDelivery
import dev.behradhz.meowzix.domain.telegram.TelegramAuthStep
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi

/** User-invoked operations only. Never send via an adapter that has changed accounts. */
@Singleton
class OfficialCommunityRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val telegram: TelegramRepository,
    private val settings: SettingsRepository,
) {
    private val lock = Mutex()

    private suspend fun requireOnline() {
        check(!settings.networkPlaybackSettings.first().offlineMode) { "Offline mode is enabled." }
        check(telegram.authState.value.step is TelegramAuthStep.Ready) { "Connect Telegram first." }
    }

    private suspend fun session(): Pair<TdLibClientAdapter, Long> {
        requireOnline()
        val client = TdLibClientAdapter.activeOrNull() ?: error("Telegram unavailable.")
        return client to client.sendBound(TdApi.GetMe()).id
    }

    private suspend fun requireSession(client: TdLibClientAdapter, account: Long) {
        requireOnline()
        check(client.sendBound(TdApi.GetMe()).id == account) { "Telegram account changed." }
    }

    private suspend fun bot(client: TdLibClientAdapter): TdApi.Chat {
        val chat = client.sendBound(TdApi.SearchPublicChat(OfficialCommunity.BOT_USERNAME))
        val privateChat = chat.type as? TdApi.ChatTypePrivate
        val user = privateChat?.let { client.sendBound(TdApi.GetUser(it.userId)) }
        check(OfficialCommunity.matchesBot(chat.id, privateChat?.userId,
            user?.id == OfficialCommunity.BOT_USER_ID && user?.type is TdApi.UserTypeBot)) {
            "Official bot identity did not match."
        }
        return chat
    }

    suspend fun startBot(): OfficialDelivery = lock.withLock {
        val (client, account) = withTimeout(15_000L) { session() }
        val chat = withTimeout(15_000L) { bot(client) }
        withTimeout(15_000L) { requireSession(client, account) }
        deliver(client, chat.id) {
            client.sendBound(TdApi.SendBotStartMessage(OfficialCommunity.BOT_USER_ID, chat.id, "app"))
        }
    }

    suspend fun joinChannel(): Boolean = lock.withLock {
        withTimeout(30_000L) {
            val (client, account) = session()
            val expected = BuildConfig.ANNOUNCEMENT_CHAT_ID.trim().toLongOrNull()
                ?: error("Official channel not configured.")
            val chat = client.sendBound(TdApi.SearchPublicChat(BuildConfig.ANNOUNCEMENT_CHANNEL.trim().removePrefix("@")))
            val group = chat.type as? TdApi.ChatTypeSupergroup
            check(OfficialCommunity.matchesChannel(expected, chat.id, group?.isChannel == true)) {
                "Official channel identity did not match."
            }
            val groupId = requireNotNull(group).supergroupId
            fun member(status: TdApi.ChatMemberStatus): Boolean = when (status) {
                is TdApi.ChatMemberStatusCreator -> status.isMember
                is TdApi.ChatMemberStatusAdministrator, is TdApi.ChatMemberStatusMember -> true
                is TdApi.ChatMemberStatusRestricted -> status.isMember
                else -> false
            }
            if (member(client.sendBound(TdApi.GetSupergroup(groupId)).status)) return@withTimeout true
            requireSession(client, account)
            client.sendBound(TdApi.JoinChat(chat.id))
            member(client.sendBound(TdApi.GetSupergroup(groupId)).status)
        }
    }

    suspend fun sendResearch(
        prepare: suspend () -> ByteArray,
        reserveSubmission: suspend () -> Boolean = { true },
        stillConsented: suspend () -> Boolean,
    ): OfficialDelivery = lock.withLock {
        val (client, account) = withTimeout(15_000L) { session() }
        val chat = withTimeout(15_000L) { bot(client) }
        check(stillConsented()) { "Research participation or network settings changed." }
        val bytes = prepare()
        require(bytes.isNotEmpty() && bytes.size <= 19 * 1024 * 1024) { "Research ZIP exceeds the submission limit." }
        // Private cache only. Keep a pending upload's source if delivery is uncertain.
        val folder = File(context.cacheDir, "research-submission/" + UUID.randomUUID())
        val file = File(folder, ResearchDatasetPackage.FILE_NAME)
        var retain = false
        try {
            withContext(Dispatchers.IO) {
                check(folder.mkdirs())
                file.writeBytes(bytes)
            }
            withTimeout(15_000L) { requireSession(client, account) }
            check(stillConsented()) { "Research participation or network settings changed." }
            val start = deliver(client, chat.id) {
                client.sendBound(TdApi.SendBotStartMessage(OfficialCommunity.BOT_USER_ID, chat.id, "app"))
            }
            if (start != OfficialDelivery.CONFIRMED) return@withLock start
            withTimeout(15_000L) { requireSession(client, account) }
            check(stillConsented()) { "Research participation or network settings changed." }
            check(reserveSubmission()) { "Submission already started or collection disabled." }
            if (!stillConsented()) return@withLock OfficialDelivery.REJECTED
            retain = true // Cancellation/timeout after dispatch may leave a TDLib upload pending.
            val result = deliver(client, chat.id) {
                client.sendBound(TdApi.SendMessage(chat.id, null, null, null, null,
                    TdApi.InputMessageDocument(
                        TdApi.InputDocument(TdApi.InputFileLocal(file.absolutePath), null, true),
                        TdApi.FormattedText("meowzix_research_v1", null),
                    )))
            }
            retain = result == OfficialDelivery.UNKNOWN
            result
        } finally {
            if (!retain) folder.deleteRecursively()
        }
    }

    /** Listen before the request so a fast send-success cannot be missed. Never retry automatically. */
    private suspend fun deliver(
        client: TdLibClientAdapter,
        chatId: Long,
        submit: suspend () -> TdApi.Message,
    ): OfficialDelivery = coroutineScope {
        val updates = Channel<TdApi.Object>(64)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            client.officialMessageUpdates.collect { update ->
                val target = when (update) {
                    is TdApi.UpdateMessageSendSucceeded -> update.message.chatId
                    is TdApi.UpdateMessageSendFailed -> update.message.chatId
                    else -> null
                }
                if (target == chatId) updates.trySend(update)
            }
        }
        try {
            withTimeoutOrNull(180_000L) {
                val pending = submit()
                check(pending.chatId == chatId)
                when (pending.sendingState) {
                    null -> return@withTimeoutOrNull OfficialDelivery.CONFIRMED
                    is TdApi.MessageSendingStateFailed -> return@withTimeoutOrNull OfficialDelivery.REJECTED
                }
                while (true) {
                    when (val update = updates.receive()) {
                        is TdApi.UpdateMessageSendSucceeded -> if (update.oldMessageId == pending.id)
                            return@withTimeoutOrNull OfficialDelivery.CONFIRMED
                        is TdApi.UpdateMessageSendFailed -> if (update.oldMessageId == pending.id)
                            return@withTimeoutOrNull OfficialDelivery.REJECTED
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                OfficialDelivery.UNKNOWN
            } ?: OfficialDelivery.UNKNOWN
        } catch (_: TdLibException) {
            OfficialDelivery.REJECTED
        } finally {
            collector.cancel()
            updates.close()
        }
    }
}
