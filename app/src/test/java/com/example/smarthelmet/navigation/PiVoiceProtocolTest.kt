package com.example.smarthelmet.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiVoiceProtocolTest {
    @Test fun instructionCannotAddCommands() {
        assertEquals("SPEAK Turn left STOP PING\n", PiVoiceProtocol.speechLine("Turn left\nSTOP\rPING"))
        assertNull(PiVoiceProtocol.speechLine("\n\r\t"))
    }

    @Test fun utf8InstructionFitsReceiverLimitWithoutSplittingSurrogatePair() {
        val line = requireNotNull(PiVoiceProtocol.speechLine("A" + "🚲".repeat(220)))
        assertTrue(line.toByteArray(Charsets.UTF_8).size < 2_048)
        val text = line.removePrefix("SPEAK ").removeSuffix("\n")
        assertFalse(text.last().isHighSurrogate())
    }

    @Test fun freshnessRejectsExpiredAndFuturePrompts() {
        assertTrue(PiVoiceProtocol.isFresh(100, 5_100))
        assertFalse(PiVoiceProtocol.isFresh(100, 5_101))
        assertFalse(PiVoiceProtocol.isFresh(100, 99))
    }
}
