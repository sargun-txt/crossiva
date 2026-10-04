package com.singheverything.crossiva

internal object BLEDeviceIdentityPolicy {
    fun decodeName(value: ByteArray): String? = runCatching {
        if (value.isEmpty() || value.size > 60) return null
        val name = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(value)).toString()
        name.takeIf { it.isNotBlank() && it.none { character -> character.isISOControl() } }
    }.getOrNull()
    fun displayName(readName: String?, advertisedName: String?): String =
        readName?.trim()?.takeIf { it.isNotEmpty() }
            ?: advertisedName?.trim()?.takeIf { it.isNotEmpty() } ?: "Crossiva Mac"
}
