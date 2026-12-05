package dev.behradhz.meowzix.domain.recommendation

import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class ResearchArm { RANKER, GENERATIVE }
enum class ResearchOverride { AUTO, RANKER, GENERATIVE }

data class ResearchEnrollment(
    val participantId: UUID,
    val floor: Long,
    val consentedAtMs: Long,
    val assignedArm: ResearchArm,
    val override: ResearchOverride = ResearchOverride.AUTO,
)

data class ResearchEngineSelection(
    val arm: ResearchArm,
    val pilot: Boolean,
    val overridden: Boolean,
)

/** In-memory reference to a successfully persisted decision, never restored from backup. */
data class ResearchDecisionReference(
    val participantId: UUID,
    val decisionId: UUID,
    val ranks: Map<UUID, Int>,
) {
    fun occurrence(trackId: UUID): ResearchOccurrence? =
        ranks[trackId]?.let { ResearchOccurrence(participantId, decisionId, trackId, it) }
}

data class ResearchOccurrence(val participantId: UUID, val decisionId: UUID, val trackId: UUID, val rank: Int)

object ResearchExperiment {
    const val PROTOCOL = "music-recommendation-v1"
    const val EXPORT_SCHEMA = 3

    // Random UUID is generated once on enrollment, independently of device/account identifiers.
    fun assignment(participantId: UUID): ResearchArm =
        if ((participantId.leastSignificantBits and 1L) == 0L) ResearchArm.RANKER else ResearchArm.GENERATIVE

    fun select(enrollment: ResearchEnrollment?, generativeReady: Boolean): ResearchEngineSelection {
        if (enrollment == null || !generativeReady) {
            return ResearchEngineSelection(ResearchArm.RANKER, pilot = true,
                overridden = enrollment?.override?.let { it != ResearchOverride.AUTO } == true)
        }
        val arm = when (enrollment.override) {
            ResearchOverride.AUTO -> enrollment.assignedArm
            ResearchOverride.RANKER -> ResearchArm.RANKER
            ResearchOverride.GENERATIVE -> ResearchArm.GENERATIVE
        }
        return ResearchEngineSelection(arm, pilot = false, overridden = enrollment.override != ResearchOverride.AUTO)
    }

    /** Per-enrollment keyed identifiers; the key is never included in exports. */
    fun pseudonym(key: ByteArray, namespace: String, value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal((namespace + "\u0000" + value).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** A genuine future generator registers here only when its model is usable and safety-filtered.
 * The existing ranker remains the control; an empty provider set is intentional during the pilot.
 */
interface GenerativeResearchProvider {
    val version: String
    val engine: RecommendationEngine
    suspend fun isReady(): Boolean
}
