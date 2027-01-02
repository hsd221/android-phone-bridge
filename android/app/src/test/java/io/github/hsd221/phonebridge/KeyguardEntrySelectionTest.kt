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

class ColorOsBouncerTest {
    private fun obs(
        password: Boolean,
        visible: Boolean = true,
        empty: Boolean = true,
        enabled: Boolean = true,
        focused: Boolean = true,
        boundsNonEmpty: Boolean = true,
        obstructed: Boolean = false,
    ) = ColorOsFieldObservation(password, visible, empty, enabled, focused, boundsNonEmpty, obstructed)

    @org.junit.Test fun wrapperPlusEmptyPasswordFieldIsReady() {
        org.junit.Assert.assertTrue(ColorOsBouncer.ready(1, listOf(obs(false), obs(true))))
    }
    @org.junit.Test fun noContainerFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(0, listOf(obs(true))))
    }
    @org.junit.Test fun duplicateContainersFailClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(2, listOf(obs(true))))
    }
    @org.junit.Test fun nonEmptyFieldFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(false), obs(true, empty = false))))
    }
    @org.junit.Test fun twoPasswordFieldsFailClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(true), obs(true))))
    }
    @org.junit.Test fun hiddenFieldFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(true, visible = false))))
    }
    @org.junit.Test fun wrapperOnlyFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(false))))
    }
    @org.junit.Test fun disabledFieldFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(true, enabled = false))))
    }
    @org.junit.Test fun unfocusedFieldFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(true, focused = false))))
    }
    @org.junit.Test fun emptyBoundsFailClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(true, boundsNonEmpty = false))))
    }
    @org.junit.Test fun obstructedFieldFailsClosed() {
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(obs(true, obstructed = true))))
    }
    @org.junit.Test fun confirmReadyDropsOnlyEmptiness() {
        // Non-empty after entry is expected; every other veto still applies.
        org.junit.Assert.assertTrue(ColorOsBouncer.confirmReady(1, listOf(obs(false), obs(true, empty = false))))
        org.junit.Assert.assertFalse(ColorOsBouncer.confirmReady(1, listOf(obs(true, empty = false, focused = false))))
        org.junit.Assert.assertFalse(ColorOsBouncer.confirmReady(1, listOf(obs(true, empty = false, obstructed = true))))
        org.junit.Assert.assertFalse(ColorOsBouncer.confirmReady(1, listOf(obs(true, empty = false, enabled = false))))
        org.junit.Assert.assertFalse(ColorOsBouncer.confirmReady(0, listOf(obs(true, empty = false))))
        org.junit.Assert.assertFalse(ColorOsBouncer.confirmReady(2, listOf(obs(true, empty = false))))
    }
}

class KeyEventMappabilityTest {
    @org.junit.Test fun mappableWhenEventsProduced() {
        org.junit.Assert.assertTrue(keyEventsMappable("abc123") { arrayOfNulls<Any>(it.size) })
    }
    @org.junit.Test fun unmappableWhenEventsNull() {
        // Virtual keyboard returns null for characters it cannot produce
        // (non-ASCII); that must refuse before the attempt latch.
        org.junit.Assert.assertFalse(keyEventsMappable("pässwörd") { null })
    }
    @org.junit.Test fun readyRejectsSecondUntrustedPasswordField() {
        // Aligns ready() with confirmReady(): a second visible password
        // field that is not trusted fails closed even when empty.
        val trusted = ColorOsFieldObservation(true, true, true)
        val untrusted = ColorOsFieldObservation(true, true, true, isFocused = false)
        org.junit.Assert.assertFalse(ColorOsBouncer.ready(1, listOf(trusted, untrusted)))
    }
}
