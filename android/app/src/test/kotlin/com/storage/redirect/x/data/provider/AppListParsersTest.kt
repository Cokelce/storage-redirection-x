package com.storage.redirect.x.data.provider

import org.junit.Assert.assertEquals
import org.junit.Test

class AppListParsersTest {
    @Test fun parsesCurrentAndroidUserInfoDump() {
        assertEquals(mapOf(0 to "Owner", 999 to "Private"), parseAppListUsers("""
            Users:
                UserInfo{0:Owner:13} running
                UserInfo{999:Private:30} serialNo=30
        """.trimIndent()))
    }
}
