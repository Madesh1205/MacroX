package com.example.permissions

/**
 * Policy decision when the user initiates opening Android Accessibility Settings from any screen.
 */
enum class AccessibilitySettingsLaunchDecision {
    /** User has not yet affirmatively consented to the current disclosure version. */
    SHOW_DISCLOSURE,
    /** User has affirmatively consented to the current disclosure version. */
    OPEN_SYSTEM_SETTINGS
}

/**
 * Versioned consent state & launch gating policy for Android's AccessibilityService API.
 *
 * Increment [CURRENT_DISCLOSURE_VERSION] whenever MacroX's Accessibility capabilities,
 * observed events, or data-processing disclosures materially change so existing users are
 * automatically re-prompted before launching Android Accessibility Settings.
 */
object AccessibilityDisclosurePolicy {
    const val CURRENT_DISCLOSURE_VERSION: Int = 1

    fun requiresDisclosure(
        consentedVersion: Int,
        currentVersion: Int = CURRENT_DISCLOSURE_VERSION
    ): Boolean = consentedVersion < currentVersion

    fun evaluateLaunchRequest(
        consentedVersion: Int,
        currentVersion: Int = CURRENT_DISCLOSURE_VERSION
    ): AccessibilitySettingsLaunchDecision {
        return if (requiresDisclosure(consentedVersion, currentVersion)) {
            AccessibilitySettingsLaunchDecision.SHOW_DISCLOSURE
        } else {
            AccessibilitySettingsLaunchDecision.OPEN_SYSTEM_SETTINGS
        }
    }
}
