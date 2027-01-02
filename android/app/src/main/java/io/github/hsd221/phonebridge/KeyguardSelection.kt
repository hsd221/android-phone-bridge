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
