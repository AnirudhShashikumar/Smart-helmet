package com.example.smarthelmet.navigation

/** Framing for the separate, authenticated Raspberry Pi narration connection. */
internal object PiVoiceProtocol {
    const val UUID = "8e93e359-4a34-41ee-9f85-3404fd620b8b"
    const val READY = "SHELMET/1 READY\n"
    const val STOP = "STOP\n"
    const val PING = "PING\n"
    const val PROMPT_TTL_MS = 5_000L
    private const val MAX_PROMPT_CHARS = 360

    fun speechLine(instruction: String): String? {
        val text = instruction.asSequence().dropWhile { it.isWhitespace() || it.isISOControl() }
            .take(MAX_PROMPT_CHARS).map { if (it.isISOControl()) ' ' else it }.joinToString("")
            .trimEnd().let {
                if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
            }
        return text.takeIf(String::isNotBlank)?.let { "SPEAK $it\n" }
    }

    fun isFresh(createdMs: Long, nowMs: Long) = nowMs - createdMs in 0..PROMPT_TTL_MS
}
