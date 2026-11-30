package dev.behradhz.meowzix.domain.telegram

enum class AnnouncementKind { NEWS, RELEASE }

/** Only stable numeric release versions, with optional v prefix and optional patch. */
data class AnnouncementVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AnnouncementVersion> {
    override fun compareTo(other: AnnouncementVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val pattern = Regex("v?(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})(?:\\.(0|[1-9][0-9]{0,8}))?",
            RegexOption.IGNORE_CASE)

        fun parse(value: String): AnnouncementVersion? {
            val match = pattern.matchEntire(value) ?: return null
            return AnnouncementVersion(match.groupValues[1].toInt(), match.groupValues[2].toInt(),
                match.groupValues[3].toIntOrNull() ?: 0)
        }
    }
}

data class TelegramAnnouncement(
    val id: Long,
    val text: String,
    val publishedEpochSeconds: Long,
    val kind: AnnouncementKind = AnnouncementKind.NEWS,
    val version: AnnouncementVersion? = null,
    val releaseHasPatch: Boolean = true,
) {
    fun isNewerThan(installed: String): Boolean =
        kind == AnnouncementKind.RELEASE && version?.let { release ->
            AnnouncementVersion.parse(installed)?.let { release > it }
        } == true

    /** Only the validated numeric header determines the destination; post text is never a URL. */
    fun updateReleaseUrl(installed: String): String? {
        val release = version ?: return null
        if (!isNewerThan(installed)) return null
        val tag = if (!releaseHasPatch && release.patch == 0) "v${release.major}.${release.minor}" else "v$release"
        return "${OfficialAnnouncement.RELEASES_URL}/tag/$tag"
    }
}

/** Header-only parsing; post bodies are inert text. Unsupported types are not news. */
object OfficialAnnouncement {
    const val RELEASES_URL = "https://github.com/BehradHZ/meowzix/releases"
    private val newsHeader = Regex("#news", RegexOption.IGNORE_CASE)
    private val releaseHeader = Regex("#release[ \\t]+#(v[0-9_]+)", RegexOption.IGNORE_CASE)

    fun parse(id: Long, raw: String, publishedEpochSeconds: Long): TelegramAnnouncement? {
        val content = raw.trim()
        if (content.isEmpty()) return null
        val first = content.substringBefore('\n').trim()
        val body = content.substringAfter('\n', "").trim().take(2_000)
        val release = releaseHeader.matchEntire(first)
        if (release != null) {
            val version = AnnouncementVersion.parse(release.groupValues[1].replace('_', '.')) ?: return null
            if (body.isBlank()) return null
            return TelegramAnnouncement(id, body, publishedEpochSeconds, AnnouncementKind.RELEASE, version,
                releaseHasPatch = release.groupValues[1].count { it == '_' } == 2)
        }
        if (newsHeader.matches(first)) {
            return body.takeIf(String::isNotBlank)?.let { TelegramAnnouncement(id, it, publishedEpochSeconds) }
        }
        // A reserved or unknown leading hashtag may belong to a future message type.
        if (first.startsWith("#")) return null
        return TelegramAnnouncement(id, content.take(2_000), publishedEpochSeconds)
    }
}

/** Dismissals are scoped to the configured official channel, not the signed-in account. */
fun TelegramAnnouncement.dismissalKey(channel: String): String = "$channel:$id"

fun nextOfficialBanner(
    announcements: List<TelegramAnnouncement>,
    channel: String,
    dismissed: Set<String>,
): TelegramAnnouncement? = announcements.asSequence()
    .filter { it.dismissalKey(channel) !in dismissed }
    .sortedWith(compareByDescending<TelegramAnnouncement> { it.publishedEpochSeconds }.thenByDescending { it.id })
    .firstOrNull()
