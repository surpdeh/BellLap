package net.belllap.bugreport

/** How a build proves itself to the Worker. An invite token wins, so Firebase is never touched when one is set. */
sealed interface ReportCredential {
    data class Invite(val token: String) : ReportCredential

    data object AppCheck : ReportCredential

    data object None : ReportCredential

    companion object {
        fun of(firebaseApiKey: String, inviteToken: String): ReportCredential = when {
            inviteToken.isNotBlank() -> Invite(inviteToken)
            firebaseApiKey.isNotBlank() -> AppCheck
            else -> None
        }
    }
}
