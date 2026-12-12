package cz.majkey.prepis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RecordingLogicTest {
    @Test
    fun `M4A filter ignores case and rejects other files`() {
        assertTrue(isM4a("Hovor.m4a"))
        assertTrue(isM4a("HOVOR.M4A"))
        assertFalse(isM4a("Hovor.mp3"))
        assertFalse(isM4a("m4a"))
    }

    @Test
    fun `recording key changes when source metadata changes`() {
        val original = recordingKey("content://recordings/1", 1_024, 100)

        assertEquals("5d8db8156181d437d895a9c4bb565ff4cfd9e6f7a12b416a7b1144b4f5af01e7", original)
        assertEquals(original, recordingKey("content://recordings/1", 1_024, 100))
        assertNotEquals(original, recordingKey("content://recordings/1", 2_048, 100))
        assertNotEquals(original, recordingKey("content://recordings/1", 1_024, 101))
    }

    @Test
    fun `transcript formatter creates readable paragraphs`() {
        val result = formatTranscript(
            listOf(
                " První věta.   Druhá věta? ",
                "Třetí věta! Čtvrtá věta.",
            ),
        )

        assertEquals(
            "První věta. Druhá věta? Třetí věta!\n\nČtvrtá věta.",
            result,
        )
    }

    @Test
    fun `transcript formatter keeps blank input blank`() {
        assertEquals("", formatTranscript(listOf(" ", "\n")))
    }
}
