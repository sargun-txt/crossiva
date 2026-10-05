package com.singheverything.crossiva.domain

/**
 * User-facing copy for domain errors, chosen by safe [UserCategory] and [RecoveryAction] only.
 * Every code has copy because every category does; exception text never reaches the UI.
 */
object CrossivaErrorCopy {
    fun message(error: CrossivaError?): String {
        if (error == null) return "Transfer failed"
        return when (error.category) {
            UserCategory.PAIRING -> "Pair again to keep syncing"
            UserCategory.SETTINGS -> "Sending is turned off"
            UserCategory.COMPATIBILITY ->
                if (error.recovery == RecoveryAction.SEND_SMALLER) "Too large for your Mac"
                else "Your Mac doesn't support this yet. Update Crossiva on both devices."
            UserCategory.CONNECTION ->
                if (error.recovery == RecoveryAction.CHECK_CONNECTION) "Mac isn't reachable. Connect both devices to the same Wi-Fi."
                else "Connection lost. Try again."
            UserCategory.SECURITY -> "Secure connection could not be verified"
            UserCategory.STORAGE -> "Couldn't read or save the file"
            UserCategory.TRANSFER ->
                if (error == CrossivaError.DUPLICATE_SUPPRESSED) "Already sending" else "Transfer was interrupted"
            UserCategory.CANCELLED -> "Cancelled by user"
            UserCategory.CLOUD -> "Couldn't reach Crossiva cloud to wake your Mac"
        }
    }
}
