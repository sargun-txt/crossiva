package com.singheverything.crossiva

/** SMS notification titles identify the sender, not the OTP message content. */
internal object OTPNotificationContentPolicy {
    data class Message(val text: String?, val timestamp: Long)
    data class Body(val text: String, val field: String)

    fun selectBody(messages: List<Message> = emptyList(), bigText: String = "", text: String = "",
                   textLines: List<String> = emptyList()): Body {
        val latest = messages.withIndex().maxWithOrNull(compareBy<IndexedValue<Message>> { it.value.timestamp }.thenBy { it.index })
        latest?.value?.text?.takeIf { it.isNotBlank() }?.let { return Body(it, "android.messages.latest.text") }
        if (bigText.isNotBlank()) return Body(bigText, "android.bigText")
        if (text.isNotBlank()) return Body(text, "android.text")
        textLines.lastOrNull()?.takeIf { it.isNotBlank() }?.let { return Body(it, "android.textLines.latest") }
        return Body("", "none")
    }
    private val emailPackages = setOf(
        "com.google.android.gm", "com.microsoft.office.outlook", "com.yahoo.mobile.client.android.mail",
        "com.samsung.android.email.provider", "ch.protonmail.android", "me.bluemail.mail",
        "com.android.email", "com.fsck.k9", "com.apple.android.mail"
    )

    fun sourceContent(packageName: String, title: String, text: String, bigText: String,
                      messages: List<Message> = emptyList(), textLines: List<String> = emptyList()): String {
        // Expanded body is authoritative; the compact body can be truncated/duplicated.
        val body = selectBody(messages, bigText, text, textLines).text
        // Email subjects can contain codes; prefer the body before the subject.
        // Messaging titles are sender/contact identifiers and must never be candidates.
        return if (packageName in emailPackages) "$body $title" else body
    }
}
