package com.example.smoothplayer.engine.impl.pacer

import org.junit.Assert.assertEquals
import org.junit.Test

private const val DELTA = 0.01f

class RefreshChoiceTest {
    @Test
    fun `30 fps uses 90 Hz when the panel has it, so 60 frames a second are made`() {
        assertEquals(90f, autoRefreshHz(30f, listOf(60f, 90f, 120f)), DELTA)
    }

    @Test
    fun `30 fps on a 60 and 120 Hz panel stays at 60 Hz rather than make 90 frames a second`() {
        assertEquals(60f, autoRefreshHz(30f, listOf(60f, 120f)), DELTA)
    }

    @Test
    fun `60 fps uses 120 Hz`() {
        assertEquals(120f, autoRefreshHz(60f, listOf(60f, 90f, 120f)), DELTA)
        assertEquals(120f, autoRefreshHz(59.94f, listOf(60f, 120f)), DELTA)
    }

    @Test
    fun `24 fps prefers a whole multiple and otherwise takes the fastest rate under the cap`() {
        assertEquals(72f, autoRefreshHz(24f, listOf(60f, 72f, 120f)), DELTA)
        assertEquals(60f, autoRefreshHz(24f, listOf(60f, 120f)), DELTA)
    }

    @Test
    fun `29_97 fps counts 60 Hz as a whole multiple`() {
        assertEquals(90f, autoRefreshHz(29.97f, listOf(60f, 90f, 120f)), DELTA)
    }

    @Test
    fun `an unknown frame rate or an empty mode list falls back to 60 Hz`() {
        assertEquals(60f, autoRefreshHz(0f, listOf(60f, 120f)), DELTA)
        assertEquals(60f, autoRefreshHz(30f, emptyList()), DELTA)
    }

    @Test
    fun `a clip faster than the cap allows still gets a rate at least its own`() {
        assertEquals(120f, autoRefreshHz(120f, listOf(60f, 120f)), DELTA)
    }
}
