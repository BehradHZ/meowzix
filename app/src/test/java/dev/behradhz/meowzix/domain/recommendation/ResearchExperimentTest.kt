package dev.behradhz.meowzix.domain.recommendation

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class ResearchExperimentTest {
    private fun participant(id: Long, override: ResearchOverride = ResearchOverride.AUTO) =
        ResearchEnrollment(UUID(0L, id), 100L, 1000L, ResearchExperiment.assignment(UUID(0L, id)), override)

    @Test fun assignmentIsStableAndIndependentOfDeviceIdentity() {
        assertEquals(ResearchArm.RANKER, ResearchExperiment.assignment(UUID(0L, 2L)))
        assertEquals(ResearchArm.GENERATIVE, ResearchExperiment.assignment(UUID(0L, 3L)))
        assertEquals(ResearchExperiment.assignment(UUID(123L, 3L)), ResearchExperiment.assignment(UUID(456L, 3L)))
    }

    @Test fun noConsentOrNoRealGeneratorCannotActivateTreatment() {
        assertEquals(ResearchArm.RANKER, ResearchExperiment.select(null, true).arm)
        val pilot = ResearchExperiment.select(participant(3L), false)
        assertTrue(pilot.pilot)
        assertEquals(ResearchArm.RANKER, pilot.arm)
        assertEquals(ResearchArm.RANKER, ResearchExperiment.select(participant(2L, ResearchOverride.GENERATIVE), false).arm)
    }

    @Test fun readyGeneratorEnablesAssignedArmAndMarksQaOverrides() {
        val treatment = ResearchExperiment.select(participant(3L), true)
        assertEquals(ResearchArm.GENERATIVE, treatment.arm)
        assertFalse(treatment.pilot)
        assertFalse(treatment.overridden)
        assertEquals(ResearchArm.RANKER, ResearchExperiment.select(participant(2L), true).arm)
        val qa = ResearchExperiment.select(participant(3L, ResearchOverride.RANKER), true)
        assertTrue(qa.overridden)
        assertEquals(ResearchArm.RANKER, qa.arm)
    }

    @Test fun pseudonymsAreStableWithinEnrollmentButNotAcrossEnrollmentsOrNamespaces() {
        val keyA = ByteArray(32) { 1 }
        val keyB = ByteArray(32) { 2 }
        val raw = "private-track-id"
        val first = ResearchExperiment.pseudonym(keyA, "track", raw)
        assertEquals(64, first.length)
        assertEquals(first, ResearchExperiment.pseudonym(keyA, "track", raw))
        assertNotEquals(first, ResearchExperiment.pseudonym(keyB, "track", raw))
        assertNotEquals(first, ResearchExperiment.pseudonym(keyA, "session", raw))
        assertFalse(first.contains(raw))
    }
}
