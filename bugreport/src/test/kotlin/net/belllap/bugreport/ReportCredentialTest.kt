package net.belllap.bugreport

import org.junit.Assert.assertEquals
import org.junit.Test

class ReportCredentialTest {
    @Test
    fun inviteWinsSoFirebaseIsNeverUsed() {
        assertEquals(ReportCredential.Invite("t"), ReportCredential.of("key", "t"))
        assertEquals(ReportCredential.Invite("t"), ReportCredential.of("", "t"))
    }

    @Test
    fun apiKeyAloneUsesAppCheck() = assertEquals(ReportCredential.AppCheck, ReportCredential.of("key", ""))

    @Test
    fun neitherIsNotConfigured() = assertEquals(ReportCredential.None, ReportCredential.of("", ""))
}
