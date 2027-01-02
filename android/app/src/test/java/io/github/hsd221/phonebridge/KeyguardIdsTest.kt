package io.github.hsd221.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** OEM credential-control ID profiles; selection logic is in KeyguardEntrySelectionTest. */
class KeyguardIdsTest {
    @Test fun passwordProfileCoversAospAndColorOs() {
        // ColorOS IDs verified on a realme P1 5G (Android 16/ColorOS):
        // oplusos_kgd_security_password_view container with the password
        // EditText at pwd_input_layout (duplicated on its wrapper layout).
        assertEquals(listOf("passwordEntry", "pwd_input_layout"), KeyguardIds.entryIds(UnlockKind.PASSWORD))
        assertEquals(
            listOf("keyguard_password_view", "oplusos_kgd_security_password_view"),
            KeyguardIds.containerIds(UnlockKind.PASSWORD),
        )
    }

    @Test fun profilesPairContainerWithEntryAndScopeDisambiguationToColorOs() {
        assertEquals(
            listOf(
                KeyguardProfile("keyguard_password_view", "passwordEntry"),
                KeyguardProfile(
                    "oplusos_kgd_security_password_view",
                    "pwd_input_layout",
                    disambiguateByPassword = true,
                ),
            ),
            KeyguardIds.profiles(UnlockKind.PASSWORD),
        )
        for (kind in UnlockKind.entries) {
            for (profile in KeyguardIds.profiles(kind)) {
                assertEquals(
                    profile.entryId == "pwd_input_layout",
                    profile.disambiguateByPassword,
                )
            }
        }
    }

    @Test fun pinAndPatternStayAospOnly() {
        assertEquals(listOf("pinEntry"), KeyguardIds.entryIds(UnlockKind.PIN))
        assertEquals(listOf("keyguard_pin_view"), KeyguardIds.containerIds(UnlockKind.PIN))
        assertEquals(listOf("lockPatternView"), KeyguardIds.entryIds(UnlockKind.PATTERN))
        assertEquals(listOf("keyguard_pattern_view"), KeyguardIds.containerIds(UnlockKind.PATTERN))
    }

    @Test fun bouncerMarkersIncludeEveryEntryAndColorOsContainer() {
        for (kind in UnlockKind.entries) {
            assertTrue(KeyguardIds.bouncerIds.containsAll(KeyguardIds.entryIds(kind)))
        }
        assertTrue("oplusos_kgd_security_password_view" in KeyguardIds.bouncerIds)
    }
}
