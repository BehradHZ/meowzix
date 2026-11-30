package dev.behradhz.meowzix.domain.telegram

object OfficialCommunity {
    const val BOT_USERNAME = "MeowzixBot"
    const val BOT_USER_ID = 9147657057L

    fun matchesBot(chatId: Long, userId: Long?, isBot: Boolean): Boolean =
        chatId == BOT_USER_ID && userId == BOT_USER_ID && isBot

    fun matchesChannel(expectedId: Long, chatId: Long, isChannel: Boolean): Boolean =
        expectedId < 0L && chatId == expectedId && isChannel
}

enum class OfficialDelivery { CONFIRMED, REJECTED, UNKNOWN }
