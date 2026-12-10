package com.hermes.android.domain.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OwnClipRulesTest {

    @Test
    fun acceptsValidH264Mp4WithinLimits() {
        val probe = OwnClipProbe(
            container = "video/mp4",
            videoCodec = OwnClipRules.H264,
            durationMs = 15_900L,
            bytes = OwnClipRules.MAX_BYTES,
        )
        assertNull(OwnClipRules.check(probe))
    }

    @Test
    fun rejectsNonH264Codec() {
        val probe = OwnClipProbe(
            container = "video/mp4",
            videoCodec = "video/hevc",
            durationMs = 4_000L,
            bytes = 1_000_000L,
        )
        assertEquals(OwnClipRefusal.FORMAT, OwnClipRules.check(probe))
    }

    @Test
    fun rejectsClipOverFifteenSeconds() {
        val probe = OwnClipProbe(
            container = "video/mp4",
            videoCodec = OwnClipRules.H264,
            durationMs = 16_000L,
            bytes = 1_000_000L,
        )
        assertEquals(OwnClipRefusal.TOO_LONG, OwnClipRules.check(probe))
    }

    @Test
    fun rejectsClipOverThirtyMegabytes() {
        val probe = OwnClipProbe(
            container = "video/quicktime",
            videoCodec = OwnClipRules.H264,
            durationMs = 5_000L,
            bytes = OwnClipRules.MAX_BYTES + 1L,
        )
        assertEquals(OwnClipRefusal.TOO_LARGE, OwnClipRules.check(probe))
    }

    @Test
    fun avatarSizeRoundTripAndDefault() {
        assertEquals(AvatarSize.EXTRA_LARGE, AvatarSize.byId(null))
        assertEquals(AvatarSize.EXTRA_LARGE, AvatarSize.byId("unknown"))
        for (size in AvatarSize.entries) {
            assertEquals(size, AvatarSize.byId(size.id))
        }
    }

    @Test
    fun avatarPresetLookup() {
        assertNull(AvatarPreset.byId(null))
        for (preset in AvatarPreset.entries) {
            assertEquals(preset, AvatarPreset.byId(preset.id))
        }
    }
}
