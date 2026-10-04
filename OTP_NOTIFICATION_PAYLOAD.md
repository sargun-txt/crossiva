# Android notification payload mapping

The previous Android source correction inspected only EXTRA_BIG_TEXT and EXTRA_TEXT. It excluded sender titles correctly but did not inspect EXTRA_MESSAGES / MessagingStyle or EXTRA_TEXT_LINES. The physical retest reported that OTP detection stopped. The phone was disconnected from ADB during this follow-up, so the exact live field has not yet been established; MessagingStyle must not be presented as a confirmed physical finding.

Follow-up inspection with the phone connected confirmed Google Messages uses a MessagingStyle template and EXTRA_MESSAGES Bundle arrays on this device. The verified 94-test APK was installed with `install -r --user 0`, preserving app data. Notification listener access for Crossiva is currently disabled for the actual foreground user (0); no Crossiva/legacy listener component is enabled. Therefore the exact OTP-bearing field still requires the user to enable Notification access and post a synthetic message. Do not infer that current disabled access necessarily caused an earlier retest.

On listener connection, the temporary diagnostic callback maps existing Google Messages notifications and logs metadata only. It never extracts/copies historical entries. Fresh notification callbacks log selected field and rejection reasons. No notification permissions are automatically granted.

Messaging source selection now uses:

1. Newest current MessagingStyle message text, selected by timestamp, with array order as tie-breaker.
2. Expanded big text.
3. Normal text.
4. Latest text line.

AndroidX NotificationCompat reconstructs MessagingStyle from the notification, with a raw EXTRA_MESSAGES Bundle-array fallback. Historic messages, sender objects, conversation titles, subText/account labels and summary/info metadata are not extraction inputs. A newest message with no text does not reuse an older message's OTP. Ticker text is inspected for presence/length only, not used as a source.

Google Messages debug logging reports package/category, extras keys, field presence/types/lengths, array element types and text lengths, MessagingStyle/message counts, latest-text presence, selected field, numeric match count and rejection reason. It never prints message text or OTP plaintext. Existing keyword and OTP-extraction behavior is unchanged; `keyword-absent` and `no-valid-OTP-match` distinguish those failures from `no-body`.

Enable metadata capture after installing the new APK:

```sh
adb -s R5GL123RZXX shell setprop log.tag.CrossivaOTP DEBUG
adb -s R5GL123RZXX logcat -s CrossivaOTP:D '*:S'
```

Send a synthetic message such as `Your OTP is 012345.` and inspect `stage=payload-mapping selectedField=... reason=...`. A live log is required to answer which exact Samsung/Google Messages field carries the OTP.

Regression tests cover numeric sender plus normal/expanded/MessagingStyle body, latest message regardless of array order, equal timestamps, leading zero, latest text line, missing newest-message text, sender-only and non-OTP body. No Mac, ledger, transport, crypto, Firestore rules, pairing or normal clipboard code changed in this pass.
