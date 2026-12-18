package com.moovie.tv.ui

import org.junit.Assert.*
import org.junit.Test

class LinePromptTest {
    private val prompt = LinePrompt()

    @Test fun startupAndDelayedSeekBufferingDoNotOffer() {
        assertFalse(prompt.buffering())
        prompt.playing()
        prompt.seek()
        prompt.playing()
        prompt.samplePlaying(50_000)
        assertFalse(prompt.buffering())
        assertFalse(prompt.tryOffer(true, false))
        prompt.playing()
        assertTrue(prompt.buffering())
    }

    @Test fun cachedSeekNeedsActualProgressAndRepeatedSeekRestartsSampling() {
        prompt.playing()
        prompt.seek()
        prompt.samplePlaying(100)
        prompt.seek()
        prompt.samplePlaying(5000)
        prompt.samplePlaying(5000)
        assertTrue(prompt.seeking)
        prompt.samplePlaying(5100)
        assertTrue(prompt.buffering())
    }

    @Test fun occupiedAdBoxDefersUntilFreeAtMostOncePerStall() {
        prompt.playing()
        assertTrue(prompt.buffering())
        assertFalse(prompt.tryOffer(true, true))
        assertTrue(prompt.stalled)
        assertTrue(prompt.tryOffer(true, false))
        assertFalse(prompt.tryOffer(true, false))
        prompt.playing()
        assertTrue(prompt.buffering())
        assertFalse(prompt.tryOffer(true, true))
        prompt.playing()
        assertFalse(prompt.tryOffer(false, false))
    }
}
