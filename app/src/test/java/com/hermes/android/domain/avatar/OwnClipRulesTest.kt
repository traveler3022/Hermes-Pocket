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
        assertEquals(
            listOf(AvatarPreset.ROBO, AvatarPreset.FOXY, AvatarPreset.SKY, AvatarPreset.BLUDRAGON),
            AvatarPreset.entries,
        )
        assertEquals(AvatarPreset.ROBO, AvatarPreset.DEFAULT)
        for (preset in AvatarPreset.entries) {
            assertEquals(preset, AvatarPreset.byId(preset.id))
        }
    }

    @Test
    fun avatarSourceLookupAndDefaults() {
        assertNull(AvatarSource.byId(null))
        assertNull(AvatarSource.byId("unknown"))
        for (src in AvatarSource.entries) {
            assertEquals(src, AvatarSource.byId(src.id))
        }
        val defaultState = ProfileAvatarState()
        assertEquals(AvatarSource.PRESET, defaultState.source)
        assertEquals(AvatarPreset.ROBO, defaultState.preset)
    }

    @Test
    fun petSpriteLayoutResolvesMoodRowsAndFallback() {
        val rows = listOf("idle", "running-right", "waving", "failed", "waiting")
        val byState = mapOf("idle" to 4, "run" to 6, "wave" to 5, "failed" to 0, "waiting" to 3)
        val byRow = mapOf("running-right" to 8)

        assertEquals(0 to 4, PetSpriteLayout.resolveRowAndFrames(AgentMood.IDLE, rows, 6, byState, byRow))
        assertEquals(1 to 8, PetSpriteLayout.resolveRowAndFrames(AgentMood.WORKING, rows, 6, byState, byRow))
        assertEquals(2 to 5, PetSpriteLayout.resolveRowAndFrames(AgentMood.HAPPY, rows, 6, byState, byRow))
        assertEquals(4 to 3, PetSpriteLayout.resolveRowAndFrames(AgentMood.WAITING, rows, 6, byState, byRow))
        // Empty failed row (0 frames) falls back cleanly to idle instead of blank flash.
        assertEquals(0 to 4, PetSpriteLayout.resolveRowAndFrames(AgentMood.ERROR, rows, 6, byState, byRow))
    }

    @Test
    fun sharedMoodClipFallbackInheritsIdleAndWorking() {
        val idleClip = AvatarClip("/tmp/idle.mp4", 1L)
        val workingClip = AvatarClip("/tmp/working.mp4", 2L)
        val waitingClip = AvatarClip("/tmp/waiting.mp4", 3L)
        val state = ProfileAvatarState(
            ownMoodClips = mapOf(
                AgentMood.IDLE to idleClip,
                AgentMood.WORKING to workingClip,
                AgentMood.WAITING to waitingClip,
            ),
            ownMoodPosterPaths = mapOf(
                AgentMood.IDLE to "/tmp/idle.png",
                AgentMood.WORKING to "/tmp/working.png",
                AgentMood.WAITING to "/tmp/waiting.png",
            ),
        )
        assertEquals(idleClip to "/tmp/idle.png", state.resolveOwnMoodClip(AgentMood.CONNECTING))
        assertEquals(idleClip to "/tmp/idle.png", state.resolveOwnMoodClip(AgentMood.WAKING))
        assertEquals(workingClip to "/tmp/working.png", state.resolveOwnMoodClip(AgentMood.MAKING))
        // Explicit per-mood clip overrides the shared fallback.
        assertEquals(waitingClip to "/tmp/waiting.png", state.resolveOwnMoodClip(AgentMood.WAITING))
        assertEquals(null to null, state.resolveOwnMoodClip(AgentMood.HAPPY))
    }

    @Test
    fun milestoneCelebrationTriggersOnlyForHardTurns() {
        // Normal quick reply or lightweight single-tool answer goes straight to idle.
        assertEquals(false, MilestoneRule.qualifies(durationMs = 4_000L, toolCalls = 0, hadMaking = false, hadSubagent = false))
        assertEquals(false, MilestoneRule.qualifies(durationMs = 12_000L, toolCalls = 2, hadMaking = false, hadSubagent = false))
        assertEquals(false, MilestoneRule.qualifies(durationMs = 8_000L, toolCalls = 1, hadMaking = true, hadSubagent = false))

        // Hard turns earn the milestone star: long work, heavy tool chain, subagent, or substantial making work.
        assertEquals(true, MilestoneRule.qualifies(durationMs = 35_000L, toolCalls = 0, hadMaking = false, hadSubagent = false))
        assertEquals(true, MilestoneRule.qualifies(durationMs = 10_000L, toolCalls = 4, hadMaking = false, hadSubagent = false))
        assertEquals(true, MilestoneRule.qualifies(durationMs = 15_000L, toolCalls = 1, hadMaking = true, hadSubagent = false))
        assertEquals(true, MilestoneRule.qualifies(durationMs = 6_000L, toolCalls = 2, hadMaking = true, hadSubagent = false))
        assertEquals(true, MilestoneRule.qualifies(durationMs = 5_000L, toolCalls = 0, hadMaking = false, hadSubagent = true))
    }
}
