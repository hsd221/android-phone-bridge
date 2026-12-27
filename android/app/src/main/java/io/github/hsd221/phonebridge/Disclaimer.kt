package io.github.hsd221.phonebridge

import android.content.Context
import android.content.res.Configuration
import okio.ByteString.Companion.toByteString
import java.security.MessageDigest
import java.util.Locale

internal class Disclaimer(context: Context) {
    // 单独保存，避免触发 BridgeService 的授权变更监听。
    private val preferences = context.getSharedPreferences("disclaimer", Context.MODE_PRIVATE)

    // 两种语言的正文共同决定版本，切换系统语言或升级 APK 不会重复提示。
    private val revision = listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH).joinToString("\n") { locale ->
        context.createConfigurationContext(Configuration().apply { setLocale(locale) })
            .getString(R.string.disclaimer_message)
    }.let { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toByteString().hex() }

    val acknowledged get() = preferences.getString("acknowledgedRevision", null) == revision

    fun acknowledge(): Boolean = preferences.edit().putString("acknowledgedRevision", revision).commit()
}
