package com.v2ray.ang.handler

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.EConfigType
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.extension.toast
import com.v2ray.ang.service.ServiceControl
import com.v2ray.ang.service.V2RayProxyOnlyService
import com.v2ray.ang.service.V2RayVpnService
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.handler.PluginServiceManager
import com.v2ray.ang.util.Utils
import go.Seq
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONObject
import java.lang.ref.SoftReference
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

object V2RayServiceManager {

    private val coreController: CoreController = Libv2ray.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null

    // ==================== 连接监控 (Watchdog) 相关变量 ====================
    private var watchdogJob: Job? = null
    private var isSwitching = false              // 手动换区时暂停检测
    @Volatile private var isScreenOn = true      // 息屏时暂停 Watchdog 检测，防 Doze 误判重连
    private var lastNetworkType: String? = null  // 记录上次网络类型，用于检测网络切换
    private const val WATCHDOG_INTERVAL = 10_000L       // 检测间隔 10 秒
    private const val WATCHDOG_STARTUP_DELAY = 20_000L  // VPN 启动后缓冲 20 秒
    private const val WATCHDOG_RECHECK_DELAY = 3_000L   // 快速复查间隔 3 秒
    private const val SUB_DOMAIN = "sub.xiexievpn.com"
    private const val PENALTY_DURATION = 300_000L       // 协议惩罚 5 分钟

    // 协议惩罚降级状态（与 Windows 客户端对齐）
    private var penalizedConfigType: EConfigType? = null
    private var penaltyUntil: Long = 0

    /** 获取当前被惩罚的协议类型（已过期则返回 null） */
    fun getPenalizedConfigType(): EConfigType? {
        return if (penalizedConfigType != null && System.currentTimeMillis() < penaltyUntil) {
            penalizedConfigType
        } else {
            null
        }
    }

    /**
     * 设置手动换区状态，换区期间暂停自动检测
     */
    fun setSwitchingState(switching: Boolean) {
        isSwitching = switching
        Log.d(AppConfig.TAG, "Watchdog: Switching state set to $switching")
    }

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            Seq.setContext(value?.get()?.getService()?.applicationContext)
            Libv2ray.initCoreEnv(Utils.userAssetPath(value?.get()?.getService()), Utils.getDeviceIdForXUDPBaseKey())
        }

    /**
     * Starts the V2Ray service from a toggle action.
     * @param context The context from which the service is started.
     * @return True if the service was started successfully, false otherwise.
     */
    fun startVServiceFromToggle(context: Context): Boolean {
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            context.toast(R.string.app_tile_first_use)
            return false
        }
        startContextService(context)
        return true
    }

    /**
     * Starts the V2Ray service.
     * @param context The context from which the service is started.
     * @param guid The GUID of the server configuration to use (optional).
     */
    fun startVService(context: Context, guid: String? = null) {
        if (guid != null) {
            MmkvManager.setSelectServer(guid)
        }
        startContextService(context)
    }

    /**
     * Stops the V2Ray service.
     * @param context The context from which the service is stopped.
     */
    fun stopVService(context: Context) {
        context.toast(R.string.toast_services_stop)
        MessageUtil.sendMsg2Service(context, AppConfig.MSG_STATE_STOP, "")
    }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning() = coreController.isRunning

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Starts the context service for V2Ray.
     * Chooses between VPN service or Proxy-only service based on user settings.
     * @param context The context from which the service is started.
     */
    private fun startContextService(context: Context) {
        if (coreController.isRunning) {
            return
        }
        val guid = MmkvManager.getSelectServer() ?: return
        val config = MmkvManager.decodeServerConfig(guid) ?: return
        if (config.configType != EConfigType.CUSTOM
            && !Utils.isValidUrl(config.server)
            && !Utils.isPureIpAddress(config.server.orEmpty())
        ) return
//        val result = V2rayConfigUtil.getV2rayConfig(context, guid)
//        if (!result.status) return

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING) == true) {
            context.toast(R.string.toast_warning_pref_proxysharing_short)
        } else {
            context.toast(R.string.toast_services_start)
        }
        val intent = if ((MmkvManager.decodeSettingsString(AppConfig.PREF_MODE) ?: AppConfig.VPN) == AppConfig.VPN) {
            Intent(context.applicationContext, V2RayVpnService::class.java)
        } else {
            Intent(context.applicationContext, V2RayProxyOnlyService::class.java)
        }
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.N_MR1) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(): Boolean {
        if (coreController.isRunning) {
            return false
        }

        val service = getService() ?: return false
        val guid = MmkvManager.getSelectServer() ?: return false
        val config = MmkvManager.decodeServerConfig(guid) ?: return false
        val result = V2rayConfigManager.getV2rayConfig(service, guid)
        if (!result.status)
            return false

        try {
            val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
            mFilter.addAction(Intent.ACTION_SCREEN_ON)
            mFilter.addAction(Intent.ACTION_SCREEN_OFF)
            mFilter.addAction(Intent.ACTION_USER_PRESENT)
            ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())
            isScreenOn = (service.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to register broadcast receiver", e)
            return false
        }

        currentConfig = config

        try {
            coreController.startLoop(result.content)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to start Core loop", e)
            return false
        }

        if (coreController.isRunning == false) {
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "")
            NotificationManager.cancelNotification()
            return false
        }

        try {
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
            NotificationManager.showNotification(currentConfig)
            NotificationManager.startSpeedNotification(currentConfig)

            PluginServiceManager.runPlugin(service, config, result.socksPort)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to startup service", e)
            return false
        }
        return true
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        val service = getService() ?: return false

        if (coreController.isRunning) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    coreController.stopLoop()
                } catch (e: Exception) {
                    Log.e(AppConfig.TAG, "Failed to stop V2Ray loop", e)
                }
            }
        }

        MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to unregister broadcast receiver", e)
        }
        PluginServiceManager.stopPlugin()

        return true
    }

    /**
     * Queries the statistics for a given tag and link.
     * @param tag The tag to query.
     * @param link The link to query.
     * @return The statistics value.
     */
    fun queryStats(tag: String, link: String): Long {
        return coreController.queryStats(tag, link)
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay() {
        if (coreController.isRunning == false) {
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            val service = getService() ?: return@launch
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                Log.e(AppConfig.TAG, "Failed to measure delay with primary URL", e)
                errorStr = e.message?.substringAfter("\":") ?: "empty message"
            }
            if (time == -1L) {
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    Log.e(AppConfig.TAG, "Failed to measure delay with alternative URL", e)
                    errorStr = e.message?.substringAfter("\":") ?: "empty message"
                }
            }

            val result = if (time >= 0) {
                service.getString(R.string.connection_test_available, time)
            } else {
                service.getString(R.string.connection_test_error, errorStr)
            }
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_SUCCESS, result)

            // IP info functionality removed
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            val serviceControl = serviceControl?.get() ?: return -1
            return try {
                serviceControl.stopService()
                0
            } catch (e: Exception) {
                Log.e(AppConfig.TAG, "Failed to stop service in callback", e)
                -1
            }
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            return 0
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (coreController.isRunning) {
                        MessageUtil.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageUtil.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    Log.i(AppConfig.TAG, "Stop Service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    Log.i(AppConfig.TAG, "Restart Service")
                    serviceControl.stopService()
                    Thread.sleep(500L)
                    startVService(serviceControl.getService())
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    measureV2rayDelay()
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    Log.i(AppConfig.TAG, "SCREEN_OFF, stop querying stats")
                    NotificationManager.stopSpeedNotification(currentConfig)
                }

                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                    Log.i(AppConfig.TAG, "SCREEN_ON, start querying stats")
                    NotificationManager.startSpeedNotification(currentConfig)
                }
            }
        }
    }

    // ==================== 连接监控 (Watchdog) 实现 ====================

    /**
     * 启动连接监控。
     * VPN 服务启动后调用，开始周期性检测代理连通性。
     */
    fun startConnectionWatchdog() {
        stopConnectionWatchdog()
        Log.d(AppConfig.TAG, "Watchdog: Starting connection watchdog...")
        
        watchdogJob = CoroutineScope(Dispatchers.IO).launch {
            delay(WATCHDOG_STARTUP_DELAY)
            Log.d(AppConfig.TAG, "Watchdog: Startup buffer complete, beginning monitoring")
            
            var failCount = 0
            lastNetworkType = getCurrentNetworkType()
            
            while (isActive && coreController.isRunning) {
                delay(WATCHDOG_INTERVAL)
                
                if (isSwitching || !isScreenOn) {
                    if (!isScreenOn) failCount = 0
                    Log.d(AppConfig.TAG, "Watchdog: Skipping check - switching=$isSwitching, screenOn=$isScreenOn")
                    continue
                }
                
                // 网络类型变化检测
                val currentNetworkType = getCurrentNetworkType()
                if (currentNetworkType != lastNetworkType) {
                    Log.d(AppConfig.TAG, "Watchdog: Network type changed from $lastNetworkType to $currentNetworkType")
                    lastNetworkType = currentNetworkType
                    failCount = 0
                    delay(5000)
                    continue
                }
                
                if (!checkProxyConnectivity()) {
                    // 3 秒快速复查，避免 WiFi 切换瞬间误判
                    delay(WATCHDOG_RECHECK_DELAY)
                    if (!isScreenOn) {
                        failCount = 0
                        continue
                    }
                    if (!checkProxyConnectivity()) {
                        if (checkLocalNetwork()) {
                            val serverList = MmkvManager.decodeServerList()
                            val currentGuid = MmkvManager.getSelectServer()
                            val altGuid = serverList.firstOrNull { it != currentGuid }
                            
                            // 第一次失败：本地协议 Failover（不拉远端）
                            if (serverList.size > 1 && altGuid != null && failCount == 0) {
                                Log.d(AppConfig.TAG, "Watchdog: Protocol failover to alternative node")

                                // 记录被惩罚的协议类型（5 分钟内测速时自动避开）
                                if (currentGuid != null) {
                                    val failedConfig = MmkvManager.decodeServerConfig(currentGuid)
                                    penalizedConfigType = failedConfig?.configType
                                    penaltyUntil = System.currentTimeMillis() + PENALTY_DURATION
                                    Log.d(AppConfig.TAG, "Watchdog: Penalized protocol ${penalizedConfigType?.name} for 5 min")
                                }

                                MmkvManager.setSelectServer(altGuid)
                                failCount++
                                withContext(Dispatchers.Main) {
                                    stopCoreLoop()
                                    delay(500)
                                    startCoreLoop()
                                }
                                delay(10_000L)
                            } else {
                                // Failover 也失败：IP 被墙或服务挂了，重拉订阅
                                Log.d(AppConfig.TAG, "Watchdog: All protocols failed, fetching new config")
                                performSilentRecovery()
                                failCount = 0
                                delay(15_000L)
                            }
                        } else {
                            Log.d(AppConfig.TAG, "Watchdog: Local network also down, waiting...")
                        }
                    }
                } else {
                    failCount = 0
                }
            }
            Log.d(AppConfig.TAG, "Watchdog: Monitoring stopped")
        }
    }

    /**
     * 停止连接监控。
     */
    fun stopConnectionWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
        Log.d(AppConfig.TAG, "Watchdog: Stopped")
    }

    /**
     * 检查代理连通性（通过代理访问 Google 204）。
     */
    private fun checkProxyConnectivity(): Boolean {
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10808))
            val url = URL("https://cp.cloudflare.com/generate_204")
            val connection = url.openConnection(proxy) as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.instanceFollowRedirects = false
            val code = connection.responseCode
            connection.disconnect()
            code == 204
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 检查本地网络是否正常（直连访问国内网站）。
     */
    private fun checkLocalNetwork(): Boolean {
        return try {
            val url = URL("https://www.baidu.com")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.instanceFollowRedirects = true
            val code = connection.responseCode
            connection.disconnect()
            code == 200
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 获取当前网络类型（用于检测网络切换）。
     */
    private fun getCurrentNetworkType(): String {
        val service = getService() ?: return "unknown"
        val connectivityManager = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "unknown"
        
        val network = connectivityManager.activeNetwork ?: return "none"
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return "unknown"
        
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private sealed class RefreshConfigResult {
        data class Success(val v2rayUrl: String) : RefreshConfigResult()
        object Expired : RefreshConfigResult()
        object Failed : RefreshConfigResult()
    }

    /**
     * 执行静默恢复：刷新配置并重启 V2Ray。
     */
    private suspend fun performSilentRecovery() {
        val uuid = MmkvManager.decodeUserUuid()
        if (uuid.isNullOrEmpty()) {
            Log.w(AppConfig.TAG, "Watchdog: No user UUID found, cannot refresh config")
            return
        }

        val v2rayUrl = when (val refreshResult = refreshConfigFromServer(uuid)) {
            is RefreshConfigResult.Success -> refreshResult.v2rayUrl
            is RefreshConfigResult.Expired -> {
                Log.w(AppConfig.TAG, "Watchdog: Account expired (HTTP 403), stopping VPN service")
                val service = getService()
                if (service != null) {
                    withContext(Dispatchers.Main) {
                        MessageUtil.sendMsg2UI(service, AppConfig.MSG_ACCOUNT_EXPIRED, "")
                        NotificationManager.showExpiredNotification(service)
                        serviceControl?.get()?.stopService()
                            ?: MessageUtil.sendMsg2Service(service, AppConfig.MSG_STATE_STOP, "")
                    }
                }
                return
            }
            is RefreshConfigResult.Failed -> {
                Log.w(AppConfig.TAG, "Watchdog: Failed to get new config from server")
                return
            }
        }
        
        // 清理旧节点（保留 USER_UUID）并导入新配置
        MmkvManager.decodeServerList().forEach { guid ->
            MmkvManager.removeServer(guid)
        }
        MmkvManager.setSelectServer("")

        val (count, _) = AngConfigManager.importBatchConfig(v2rayUrl, "", false)
        if (count > 0) {
            val newServerList = MmkvManager.decodeServerList()
            if (newServerList.isNotEmpty()) {
                val penalized = getPenalizedConfigType()
                val preferredGuid = if (penalized != null) {
                    newServerList.firstOrNull { guid ->
                        MmkvManager.decodeServerConfig(guid)?.configType != penalized
                    } ?: newServerList.first()
                } else {
                    newServerList.first()
                }
                MmkvManager.setSelectServer(preferredGuid)
            }
            Log.d(AppConfig.TAG, "Watchdog: Config imported, restarting V2Ray core...")
            
            // 重启 V2Ray 核心
            val service = getService()
            if (service != null) {
                withContext(Dispatchers.Main) {
                    stopCoreLoop()
                    delay(500)
                    startCoreLoop()
                    
                    // 通知 UI 配置已刷新
                    MessageUtil.sendMsg2UI(service, AppConfig.MSG_CONFIG_REFRESHED_SUCCESS, v2rayUrl)
                    Log.d(AppConfig.TAG, "Watchdog: Recovery complete, UI notified")
                }
            }
        } else {
            Log.w(AppConfig.TAG, "Watchdog: Failed to import new config")
        }
    }

    /**
     * 从服务器刷新配置。
     */
    private fun refreshConfigFromServer(uuid: String): RefreshConfigResult {
        // 通道 1：Worker 订阅
        var subConn: HttpURLConnection? = null
        try {
            val url = URL("https://$SUB_DOMAIN/sub/$uuid?t=${System.currentTimeMillis()}")
            subConn = url.openConnection() as HttpURLConnection
            subConn.connectTimeout = 5000
            subConn.readTimeout = 5000
            val code = subConn.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                val text = subConn.inputStream.bufferedReader().use { it.readText() }.trim()
                if (text.isNotEmpty()) {
                    return RefreshConfigResult.Success(text)
                }
            } else if (code == HttpURLConnection.HTTP_FORBIDDEN) {
                val errBody = subConn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (errBody.contains("expired", ignoreCase = true)) {
                    return RefreshConfigResult.Expired
                }
            }
        } catch (_: Exception) {
        } finally {
            subConn?.disconnect()
        }

        // 通道 2：/getuserinfo 兜底（双域名主备容灾）
        val payloadBytes = JSONObject().apply { put("code", uuid) }.toString().toByteArray(Charsets.UTF_8)
        for ((index, baseUrl) in AppConfig.API_ENDPOINTS.withIndex()) {
            val connTimeout = if (index == 0) 7000 else 10000
            val rdTimeout = if (index == 0) 10000 else 15000
            var connection: HttpURLConnection? = null
            try {
                val url = URL("$baseUrl/getuserinfo")
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.connectTimeout = connTimeout
                connection.readTimeout = rdTimeout

                connection.outputStream.use { os ->
                    os.write(payloadBytes)
                }

                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_OK) {
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    val v2rayUrl = JSONObject(response).optString("v2rayurl", "").trim()
                    return if (v2rayUrl.isNotEmpty()) {
                        RefreshConfigResult.Success(v2rayUrl)
                    } else {
                        RefreshConfigResult.Failed
                    }
                } else if (code == HttpURLConnection.HTTP_FORBIDDEN) {
                    val errBody = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    return if (errBody.isEmpty() || errBody.contains("expired", ignoreCase = true)) {
                        RefreshConfigResult.Expired
                    } else {
                        RefreshConfigResult.Failed
                    }
                } else if (code in 400..499) {
                    return RefreshConfigResult.Failed
                }
            } catch (e: Exception) {
                Log.w(AppConfig.TAG, "Watchdog: Error refreshing config from $baseUrl", e)
            } finally {
                connection?.disconnect()
            }
        }
        return RefreshConfigResult.Failed
    }
}