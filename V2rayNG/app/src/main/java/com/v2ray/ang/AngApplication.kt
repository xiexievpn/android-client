package com.v2ray.ang

import android.content.Context
import androidx.multidex.MultiDexApplication
import androidx.work.Configuration
import androidx.work.WorkManager
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.LanguageManager

class AngApplication : MultiDexApplication() {
    companion object {
        lateinit var application: AngApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        // 应用多语言设置
        val contextWithLanguage = if (base != null) {
            LanguageManager.autoApplyLanguage(base)
        } else {
            base
        }
        super.attachBaseContext(contextWithLanguage)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        MMKV.initialize(this)

        // 设置默认配置
        initDefaultSettings()

        SettingsManager.setNightMode()
        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        SettingsManager.initRoutingRulesets(this)

        es.dmoral.toasty.Toasty.Config.getInstance()
            .setGravity(android.view.Gravity.BOTTOM, 0, 200)
            .apply()
    }

    /**
     * 初始化默认设置
     * 注意：为保持与原版 v2rayNG 兼容性，不再强制设置默认值
     * - Local DNS: 保持默认关闭（原版行为）
     * - domainStrategy: 保持默认 AsIs（原版行为）
     */
    private fun initDefaultSettings() {
        // 注意：已移除 Local DNS 和 domainStrategy 的强制默认设置
        // 原因：这些自定义默认值可能导致中国大陆用户连接问题
        // 现在保持与原版 v2rayNG 一致的默认行为
    }
}
