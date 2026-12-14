package io.github.hsd221.phonebridge

import org.junit.Assert.*
import org.junit.Test

class AppCatalogTest {
    @Test fun mergesMissingPackagesAndKeepsKeyboardAndShellNamesSearchable() {
        val keyboard = "com.example.ime"
        val apps = appCatalog(
            installed = mapOf("com.example.visible" to "Visible", BuildConfig.APPLICATION_ID to "Bridge"),
            inputMethods = mapOf(keyboard to "讯飞输入法", "com.example.visible" to "厂商键盘"),
            configured = setOf("com.example.manual", keyboard),
            denied = listOf("com.example.overlay", keyboard),
            shell = mapOf(keyboard to "Keyboard", "com.example.shell" to "System helper",
                "com.example.visible" to "Duplicate", BuildConfig.APPLICATION_ID to "Bridge"),
        )
        assertEquals(5, apps.size)
        assertEquals(listOf("com.example.overlay", keyboard), apps.filter { it.recentlyDenied }.map { it.packageName })
        assertEquals(keyboard, apps.single { it.matches("讯飞") }.packageName)
        assertEquals("Visible", apps.single { it.matches("厂商键盘") }.label)
        assertEquals("System helper", apps.single { it.fromShizuku }.label)
        assertEquals("com.example.manual", apps.single { it.matches("MANUAL") }.label)
        assertFalse(apps.any { it.packageName == BuildConfig.APPLICATION_ID })
    }

    @Test fun deniedOwnersAreBoundedAndStillNeedAuthorizationWithoutShizuku() {
        val denied = DeniedApps()
        repeat(15) { denied.record("com.example.overlay$it") }
        denied.record("com.example.overlay7")
        listOf("unknown", " ", "com.example/a", BuildConfig.APPLICATION_ID).forEach(denied::record)
        val apps = appCatalog(emptyMap(), emptyMap(), emptySet(), denied.snapshot(), emptyMap())
        assertEquals(12, apps.size)
        assertEquals("com.example.overlay7", apps.first().packageName)
        assertFalse(apps.any { it.packageName == "com.example.overlay2" })
        assertEquals(AppAccess(), AccessPolicy().appAccess(apps.first().packageName))
        denied.clear()
        assertTrue(denied.snapshot().isEmpty())
    }
}
