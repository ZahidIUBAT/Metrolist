package com.metrolist.android.playback

internal data class AudioOffloadEligibility(
    val normalizationGain: Float,
    val skipSilence: Boolean,
    val speed: Float,
    val pitch: Float,
    val crossfade: Boolean,
    val audioResourceAvailable: Boolean,
    val outputFailed: Boolean = false,
) {
    val canOffload: Boolean
        get() =
            audioResourceAvailable && !outputFailed &&
                normalizationGain <= 1f &&
                !skipSilence &&
                speed == 1f && pitch == 1f &&
                !crossfade
}
