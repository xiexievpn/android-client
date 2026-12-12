package com.v2ray.ang.handler

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.gson.Gson
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.CheckUpdateResult
import com.v2ray.ang.dto.VersionInfo
import com.v2ray.ang.util.HttpUtil
import java.util.Locale

/**
 * 处理应用更新检查的Handler
 * 极简模式：只检查versionCode，强制更新Universal版本
 */
object UpdateCheckHandler {
    private const val TAG = "UpdateCheckHandler"
    private const val TIMEOUT = 15000 // 15秒超时

    /**
     * 检查是否有新版本可用
     */
    fun checkForUpdate(context: Context): CheckUpdateResult {
        if (BuildConfig.DISTRIBUTION == "F-Droid") {
            Log.d(TAG, "Update check disabled for F-Droid distribution")
            return CheckUpdateResult(hasUpdate = false)
        }
        return try {
            // 根据语言设置选择URL
            val updateUrl = getUpdateUrl(context)
            Log.d(TAG, "Checking for update from: $updateUrl")

            // 获取远程版本信息
            val responseJson = HttpUtil.getUrlContent(updateUrl, TIMEOUT)

            if (responseJson.isNullOrEmpty()) {
                Log.e(TAG, "Empty response from update server")
                return CheckUpdateResult(
                    hasUpdate = false,
                    error = "无法获取版本信息"
                )
            }

            // 解析JSON响应
            val versionInfo = Gson().fromJson(responseJson, VersionInfo::class.java)

            // 获取当前应用的versionCode
            // 注意：Playstore 版本的 versionCode 被 override 为 1000000*4 + baseVersionCode
            // 需要提取 base versionCode 进行比较
            val rawVersionCode = BuildConfig.VERSION_CODE
            val currentVersionCode = if (rawVersionCode > 1000000) {
                rawVersionCode % 1000000  // 提取 base versionCode
            } else {
                rawVersionCode
            }
            val serverVersionCode = versionInfo.versionCode

            Log.d(TAG, "Raw: $rawVersionCode, Current base: $currentVersionCode, Server: $serverVersionCode")

            // 极简判断：只要服务器版本号大，就是强制更新
            if (serverVersionCode > currentVersionCode) {
                val serverName = versionInfo.versionName
                // 自动拼接 universal 下载链接
                val downloadUrl = "https://xiexievpn.com/cn/anzhuo/xiexievpn_${serverName}_universal.apk"
                
                Log.d(TAG, "Force update required. URL: $downloadUrl")

                return CheckUpdateResult(
                    hasUpdate = true,
                    latestVersion = serverName,
                    releaseNotes = "发现新版本，请立即更新。", // 固定文案
                    downloadUrl = downloadUrl,
                    error = null,
                    isPreRelease = false
                )
            } else {
                Log.d(TAG, "Already at latest version")
                return CheckUpdateResult(hasUpdate = false)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error checking for update", e)
            CheckUpdateResult(
                hasUpdate = false,
                error = e.message ?: "检查更新失败"
            )
        }
    }

    private fun getUpdateUrl(context: Context): String {
        val currentLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            context.resources.configuration.locale
        } ?: Locale.getDefault()
        val language = currentLocale.language
        return if (language == Locale.CHINESE.language) {
            AppConfig.APP_UPDATE_CHECK_URL_CN
        } else {
            AppConfig.APP_UPDATE_CHECK_URL_EN
        }
    }
    
    // 移除旧的 checkForForceUpdate，因为现在所有更新都是强制的
}