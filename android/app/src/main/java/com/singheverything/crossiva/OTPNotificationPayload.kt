package com.singheverything.crossiva

import android.app.Notification
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat

internal object OTPNotificationPayload {
    data class Mapping(val body: OTPNotificationContentPolicy.Body,
                       val messages: List<OTPNotificationContentPolicy.Message>,
                       val textLines: List<String>, val stylePresent: Boolean)

    fun map(notification: Notification): Mapping {
        val extras = notification.extras ?: Bundle.EMPTY
        val style = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification) }.getOrNull()
        val messages = style?.messages?.map { OTPNotificationContentPolicy.Message(it.text?.toString(), it.timestamp) }?.takeIf { it.isNotEmpty() }
            ?: extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.mapNotNull { parcel ->
                (parcel as? Bundle)?.let {
                    OTPNotificationContentPolicy.Message(it.getCharSequence("text")?.toString(), it.getLong("time"))
                }
            }.orEmpty()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it?.toString().orEmpty() }.orEmpty()
        val body = OTPNotificationContentPolicy.selectBody(messages,
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(), lines)
        return Mapping(body, messages, lines, style != null || extras.containsKey(Notification.EXTRA_MESSAGES))
    }

    fun log(packageName: String, notification: Notification, mapping: Mapping, reason: String) {
        if (packageName != "com.google.android.apps.messaging" || !Log.isLoggable("CrossivaOTP", Log.DEBUG)) return
        val extras = notification.extras ?: Bundle.EMPTY
        val fields = listOf(Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TITLE,
            Notification.EXTRA_SUB_TEXT, Notification.EXTRA_INFO_TEXT, Notification.EXTRA_SUMMARY_TEXT,
            Notification.EXTRA_MESSAGES, Notification.EXTRA_TEXT_LINES)
        val metadata = fields.joinToString(";") { field ->
            val value = extras.get(field)
            val type = when (value) {
                null -> "absent"
                is String -> "String"
                is CharSequence -> "CharSequence"
                is Array<*> -> "array"
                else -> value.javaClass.simpleName
            }
            val length = when (value) {
                is CharSequence -> value.length
                is Array<*> -> value.size
                else -> -1
            }
            val arrayTypes = (value as? Array<*>)?.map {
                when (it) { null -> "null"; is String -> "String"; is CharSequence -> "CharSequence"; else -> it.javaClass.simpleName }
            }.orEmpty()
            val arrayTextLengths = (value as? Array<*>)?.map { (it as? CharSequence)?.length ?: -1 }.orEmpty()
            "$field:present=${extras.containsKey(field)},type=$type,lengthOrCount=$length,arrayTypes=$arrayTypes,arrayTextLengths=$arrayTextLengths"
        }
        val latest = mapping.messages.withIndex().maxWithOrNull(
            compareBy<IndexedValue<OTPNotificationContentPolicy.Message>> { it.value.timestamp }.thenBy { it.index })
        val matches = Regex("""\b\d{4,8}\b|\b\d{3}[\s-]\d{3}\b""").findAll(mapping.body.text).count()
        Log.d("CrossivaOTP", "stage=payload-mapping package=$packageName category=${notification.category} " +
            "extrasKeys=${extras.keySet().sorted()} fields={$metadata} messagingStyle=${mapping.stylePresent} " +
            "messageCount=${mapping.messages.size} messageTextLengths=${mapping.messages.map { it.text?.length ?: -1 }} latestMessageHasText=${!latest?.value?.text.isNullOrBlank()} " +
            "tickerPresent=${notification.tickerText != null} tickerLength=${notification.tickerText?.length ?: 0} " +
            "selectedField=${mapping.body.field} selectedLength=${mapping.body.text.length} otpMatchCount=$matches reason=$reason")
    }
}
