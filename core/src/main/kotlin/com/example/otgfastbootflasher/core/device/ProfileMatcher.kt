package com.example.otgfastbootflasher.core.device

/**
 * Picks which loaded profile applies to the phone that is actually connected, so the user never has to select or
 * import one for a supported phone.
 *
 * This only *selects*; it never grants anything. The selected profile is still checked by [com.example.otgfastbootflasher.core.safety.IdentityVerifier]
 * and the safety policy exactly as before, and matching stays exact: no case folding, no aliases, no guessing.
 */
object ProfileMatcher {
    /** Profiles whose Fastboot `product` list contains exactly [product]. */
    fun forFastbootProduct(profiles: List<DeviceProfile>, product: String?): List<DeviceProfile> =
        if (product == null) emptyList() else profiles.filter { product in it.fastbootProducts || product in it.fastbootdProducts }

    /** Profiles that permit sideload and accept exactly the recovery-reported [targetDevice]. */
    fun forRecoveryDevice(profiles: List<DeviceProfile>, targetDevice: String?): List<DeviceProfile> =
        if (targetDevice == null) emptyList() else profiles.filter { it.allowSideload && targetDevice in it.acceptedSideloadDevices }

    /**
     * Chooses among [matches]. A current selection that still matches is kept (so a user's deliberate choice is
     * never overridden); otherwise the first match in load order wins, which puts bundled profiles before imported
     * ones. Returns null when nothing matches; the caller then leaves the selection alone and the verifier reports it.
     */
    fun choose(matches: List<DeviceProfile>, currentId: String?): DeviceProfile? =
        matches.firstOrNull { it.id == currentId } ?: matches.firstOrNull()
}
