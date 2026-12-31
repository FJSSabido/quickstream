package com.quickstream.app

import io.livekit.android.room.track.VideoQuality
import org.junit.Assert.assertEquals
import org.junit.Test

class CallQualityTest {
    @Test
    fun `desde cuatro personas se pide 360p`() {
        assertEquals(
            listOf(VideoQuality.HIGH, VideoQuality.HIGH, VideoQuality.MEDIUM, VideoQuality.MEDIUM),
            listOf(2, 3, 4, 9).map(CallQuality::of),
        )
    }
}
