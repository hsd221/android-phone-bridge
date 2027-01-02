package io.github.hsd221.phonebridge

/**
 * One OEM keyguard profile: the credential entry is only trusted together
 * with its own container, never mixed with another profile's container.
 *
 * [disambiguateByPassword] is set only for the ColorOS password profile,
 * which reuses `pwd_input_layout` for both a non-password wrapper layout
 * and the password EditText inside it. Every other profile keeps plain
 * uniqueness: duplicate entry nodes fail closed instead of being filtered
 * down to the password one.
 */
internal data class KeyguardProfile(
    val containerId: String,
    val entryId: String,
    val disambiguateByPassword: Boolean = false,
)

/**
 * What was observed for one profile. [candidates] are the visible, enabled
 * entry nodes for [KeyguardProfile.entryId]; in preflight they are already
 * restricted to the subtree of the matched container, so an entry outside
 * its container never appears here.
 */
internal data class KeyguardProfileObservation<T>(
    val profile: KeyguardProfile,
    val containerPresent: Boolean,
    val candidates: List<T>,
)

/** Pure entry selection, kept free of Android types so JVM tests cover it. */
internal object KeyguardEntrySelection {
    /**
     * Select the entry within one profile, or null when it is absent or
     * ambiguous. Only a disambiguating (ColorOS) profile prefers password
     * nodes over a same-ID wrapper; if none of its candidates is a password
     * node, a single candidate is still returned so preflight can refuse it
     * explicitly as not protected, while duplicated non-password candidates
     * stay ambiguous and return null (entry unavailable, not unprotected).
     */
    fun <T> select(candidates: List<T>, profile: KeyguardProfile, isPassword: (T) -> Boolean): T? {
        if (!profile.disambiguateByPassword) return candidates.singleOrNull()
        return candidates.filter(isPassword).ifEmpty { candidates }.singleOrNull()
    }

    /**
     * Select the entry of the one matched profile, or null. A profile only
     * counts when its container is present and it has entry candidates;
     * candidates under more than one profile are ambiguous across OEM
     * surfaces and fail closed rather than picking either.
     */
    fun <T> matchedEntry(
        observations: List<KeyguardProfileObservation<T>>,
        isPassword: (T) -> Boolean,
    ): T? {
        val matched = observations.filter { it.containerPresent && it.candidates.isNotEmpty() }
        val observation = matched.singleOrNull() ?: return null
        return select(observation.candidates, observation.profile, isPassword)
    }
}

/** Observed state of one `pwd_input_layout` candidate on ColorOS. */
internal data class ColorOsFieldObservation(
    val isPassword: Boolean,
    val isVisible: Boolean,
    val isEmpty: Boolean,
    val isEnabled: Boolean = true,
    val isFocused: Boolean = true,
    val boundsNonEmpty: Boolean = true,
    val obstructed: Boolean = false,
)

/**
 * ColorOS readiness, verified on device 2027-01-02 (realme P1 5G): after
 * shade-collapse + swipe the password field is enabled, focused, empty,
 * with non-empty bounds, and key-event injection lands in it. The same
 * trust checks as the generic path apply — single container, subtree
 * scoping (done by the caller), enabled/focused/bounds, and no window
 * obstructing the field. The same-ID wrapper is not a password node and
 * does not count. Anything else fails closed.
 */
internal object ColorOsBouncer {
    private fun trusted(field: ColorOsFieldObservation): Boolean =
        field.isPassword && field.isVisible && field.isEnabled && field.isFocused &&
            field.boundsNonEmpty && !field.obstructed

    fun ready(containerCount: Int, candidates: List<ColorOsFieldObservation>): Boolean =
        containerCount == 1 &&
            candidates.count { trusted(it) && it.isEmpty } == 1 &&
            candidates.none { it.isPassword && it.isVisible && !(trusted(it) && it.isEmpty) }

    /**
     * Re-verification before KEYCODE_ENTER: every readiness check except
     * emptiness, since the credential has just been entered.
     */
    fun confirmReady(containerCount: Int, candidates: List<ColorOsFieldObservation>): Boolean =
        containerCount == 1 && candidates.count { trusted(it) } == 1 &&
            candidates.none { it.isPassword && it.isVisible && !trusted(it) }
}

/**
 * Key-event password entry is limited to characters the virtual keyboard
 * map can produce (in practice ASCII); anything else maps to null and
 * must be refused during preflight, before the durable attempt latch,
 * since zero events would be injected. Pure wrapper so JVM tests cover
 * the null/non-null decision without Android types.
 */
internal fun keyEventsMappable(value: String, getEvents: (CharArray) -> Any?): Boolean =
    getEvents(value.toCharArray()) != null
