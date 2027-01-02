package io.github.hsd221.phonebridge

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Pure entry selection: no Android nodes, candidates are plain fakes. */
class KeyguardEntrySelectionTest {
    private data class FakeNode(val name: String, val isPassword: Boolean)

    private val pinProfile = KeyguardIds.profiles(UnlockKind.PIN).single()
    private val aospPasswordProfile = KeyguardIds.profiles(UnlockKind.PASSWORD)[0]
    private val colorOsPasswordProfile = KeyguardIds.profiles(UnlockKind.PASSWORD)[1]
    private val patternProfile = KeyguardIds.profiles(UnlockKind.PATTERN).single()

    private fun select(candidates: List<FakeNode>, profile: KeyguardProfile): FakeNode? =
        KeyguardEntrySelection.select(candidates, profile) { it.isPassword }

    private fun matched(
        vararg observations: KeyguardProfileObservation<FakeNode>,
    ): FakeNode? = KeyguardEntrySelection.matchedEntry(observations.toList()) { it.isPassword }

    private fun observation(
        profile: KeyguardProfile,
        containerPresent: Boolean,
        candidates: List<FakeNode>,
    ) = KeyguardProfileObservation(profile, containerPresent, candidates)

    @Test fun colorOsWrapperPlusPasswordNodeSelectsPasswordNode() {
        val wrapper = FakeNode("wrapper", isPassword = false)
        val field = FakeNode("field", isPassword = true)
        assertSame(field, select(listOf(wrapper, field), colorOsPasswordProfile))
        assertSame(field, select(listOf(field, wrapper), colorOsPasswordProfile))
    }

    @Test fun colorOsTwoPasswordNodesAreAmbiguous() {
        val first = FakeNode("first", isPassword = true)
        val second = FakeNode("second", isPassword = true)
        assertNull(select(listOf(first, second), colorOsPasswordProfile))
    }

    @Test fun colorOsSingleNonPasswordNodeFallsBackForExplicitRefusal() {
        // Returned as-is so preflight refuses it as ENTRY_NOT_PROTECTED.
        val field = FakeNode("field", isPassword = false)
        assertSame(field, select(listOf(field), colorOsPasswordProfile))
    }

    @Test fun colorOsDuplicatedNonPasswordNodesAreAmbiguous() {
        // Null, so preflight reports ENTRY_UNAVAILABLE, not ENTRY_NOT_PROTECTED.
        val wrapper = FakeNode("wrapper", isPassword = false)
        val other = FakeNode("other", isPassword = false)
        assertNull(select(listOf(wrapper, other), colorOsPasswordProfile))
    }

    @Test fun duplicateAospEntriesFailClosedWithoutPasswordFiltering() {
        val field = FakeNode("field", isPassword = true)
        val wrapper = FakeNode("wrapper", isPassword = false)
        assertNull(select(listOf(wrapper, field), aospPasswordProfile))
        assertNull(select(listOf(wrapper, field), pinProfile))
        assertNull(select(listOf(wrapper, field), patternProfile))
        assertSame(field, select(listOf(field), aospPasswordProfile))
        assertSame(field, select(listOf(field), pinProfile))
    }

    @Test fun matchedEntryRequiresItsOwnContainer() {
        val field = FakeNode("field", isPassword = true)
        // AOSP container present, but the only entry candidates belong to
        // the ColorOS profile whose container is absent: no mixing.
        assertNull(
            matched(
                observation(aospPasswordProfile, containerPresent = true, candidates = emptyList()),
                observation(colorOsPasswordProfile, containerPresent = false, candidates = listOf(field)),
            ),
        )
        // Entry candidates without any container never match.
        assertNull(
            matched(observation(colorOsPasswordProfile, containerPresent = false, candidates = listOf(field))),
        )
        // Container present but entry absent does not match either.
        assertNull(
            matched(observation(colorOsPasswordProfile, containerPresent = true, candidates = emptyList())),
        )
    }

    @Test fun matchedEntrySelectsColorOsFieldUnderItsContainer() {
        val wrapper = FakeNode("wrapper", isPassword = false)
        val field = FakeNode("field", isPassword = true)
        assertSame(
            field,
            matched(
                observation(aospPasswordProfile, containerPresent = true, candidates = emptyList()),
                observation(colorOsPasswordProfile, containerPresent = true, candidates = listOf(wrapper, field)),
            ),
        )
    }

    @Test fun matchedEntryCandidatesUnderTwoProfilesAreAmbiguous() {
        val aospField = FakeNode("aosp", isPassword = true)
        val colorOsField = FakeNode("coloros", isPassword = true)
        assertNull(
            matched(
                observation(aospPasswordProfile, containerPresent = true, candidates = listOf(aospField)),
                observation(colorOsPasswordProfile, containerPresent = true, candidates = listOf(colorOsField)),
            ),
        )
    }
}
