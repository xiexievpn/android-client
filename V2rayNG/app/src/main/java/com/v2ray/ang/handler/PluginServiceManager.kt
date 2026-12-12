package com.v2ray.ang.handler

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.EConfigType
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.fmt.Hysteria2Fmt
import com.v2ray.ang.service.ProcessService
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

object PluginServiceManager {
    private const val HYSTERIA2 = "libhysteria2.so"

    private val procService: ProcessService by lazy {
        ProcessService()
    }

    // HY2 测速互斥锁：确保同时只有一个纵向测速，防 OOM 和端口冲突
    private val hy2PingMutex = Mutex()

    // 最后一次 HY2 测速的详细错误信息（供 toast 读取）
    @Volatile var lastHy2Error: String = ""

    /**
     * Run the plugin based on the provided configuration.
     *
     * @param context The context to use.
     * @param config The profile configuration.
     * @param socksPort The port information.
     */
    fun runPlugin(context: Context, config: ProfileItem?, socksPort: Int?) {
        Log.i(AppConfig.TAG, "Starting plugin execution")

        if (config == null) {
            Log.w(AppConfig.TAG, "Cannot run plugin: config is null")
            return
        }

        try {
            if (config.configType == EConfigType.HYSTERIA2) {
                if (socksPort == null) {
                    Log.w(AppConfig.TAG, "Cannot run plugin: socksPort is null")
                    return
                }
                Log.i(AppConfig.TAG, "Running Hysteria2 plugin")
                val configFile = genConfigHy2(context, config, socksPort) ?: return
                val cmd = genCmdHy2(context, configFile)

                procService.runProcess(context, cmd)
            }
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Error running plugin", e)
        }
    }

    /**
     * Stop the running plugin.
     */
    fun stopPlugin() {
        stopHy2()
    }

    /**
     * Perform a real ping using Hysteria2.
     * 方案：启动临时 HY2 插件 → 拼 SOCKS outbound JSON → 喂给 Xray measureOutboundDelay
     */
    suspend fun realPingHy2(context: Context, config: ProfileItem?): Long {
        val retFailure = -1L
        lastHy2Error = ""

        if (config?.configType != EConfigType.HYSTERIA2) {
            lastHy2Error = "非HY2协议"
            return retFailure
        }

        return hy2PingMutex.withLock {
            try {
                // 步骤1: 找空闲端口
                val socksPort = Utils.findFreePort(listOf(0))
                lastHy2Error = "端口=$socksPort"

                // 步骤2: 生成 HY2 配置
                val hy2Config = Hysteria2Fmt.toNativeConfig(config, socksPort)
                if (hy2Config == null) {
                    lastHy2Error = "toNativeConfig返回null"
                    return@withLock retFailure
                }
                val configFile = File(context.noBackupFilesDir, "hy2_ping_${java.util.UUID.randomUUID()}.json")
                configFile.parentFile?.mkdirs()
                val configJson = JsonUtil.toJson(hy2Config)
                configFile.writeText(configJson)
                lastHy2Error = "配置已写入,端口=$socksPort"

                // 步骤3: 检查 libhysteria2.so 是否存在
                val hy2Binary = File(context.applicationInfo.nativeLibraryDir, HYSTERIA2)
                if (!hy2Binary.exists()) {
                    lastHy2Error = "libhysteria2.so不存在: ${hy2Binary.absolutePath}"
                    configFile.delete()
                    return@withLock retFailure
                }
                lastHy2Error = "so存在,启动进程..."

                // 步骤4: 启动 HY2 进程
                val cmd = genCmdHy2(context, configFile)
                val proc = ProcessService()
                proc.runProcess(context, cmd)
                delay(2000L)
                lastHy2Error = "进程已启动,等待2s完毕"

                // 步骤5: 拼 SOCKS JSON 喂给 Xray 测速
                val socksConfigJson = """
                {
                  "outbounds": [
                    {
                      "tag": "proxy",
                      "protocol": "socks",
                      "settings": {
                        "servers": [
                          {
                            "address": "127.0.0.1",
                            "port": $socksPort
                          }
                        ]
                      }
                    }
                  ]
                }
                """.trimIndent()

                lastHy2Error = "开始measureOutboundDelay..."
                val testUrl = SettingsManager.getDelayTestUrl()
                val elapsed = V2RayNativeManager.measureOutboundDelay(socksConfigJson, testUrl)
                lastHy2Error = "测速结果=${elapsed}ms (url=$testUrl)"

                proc.stopProcess()
                try { configFile.delete() } catch (_: Exception) {}
                return@withLock elapsed

            } catch (e: Exception) {
                lastHy2Error = "异常: ${e.javaClass.simpleName}: ${e.message}"
                return@withLock retFailure
            }
        }
    }

    /**
     * Generate the configuration file for Hysteria2.
     *
     * @param context The context to use.
     * @param config The profile configuration.
     * @param socksPort The port information.
     * @return The generated configuration file.
     */
    private fun genConfigHy2(context: Context, config: ProfileItem, socksPort: Int): File? {
        Log.i(AppConfig.TAG, "runPlugin $HYSTERIA2")

        val hy2Config = Hysteria2Fmt.toNativeConfig(config, socksPort) ?: return null

        val configFile = File(context.noBackupFilesDir, "hy2_${SystemClock.elapsedRealtime()}.json")
        Log.i(AppConfig.TAG, "runPlugin ${configFile.absolutePath}")

        configFile.parentFile?.mkdirs()
        configFile.writeText(JsonUtil.toJson(hy2Config))
        Log.i(AppConfig.TAG, JsonUtil.toJson(hy2Config))

        return configFile
    }

    /**
     * Generate the command to run Hysteria2.
     *
     * @param context The context to use.
     * @param configFile The configuration file.
     * @return The command to run Hysteria2.
     */
    private fun genCmdHy2(context: Context, configFile: File): MutableList<String> {
        return mutableListOf(
            File(context.applicationInfo.nativeLibraryDir, HYSTERIA2).absolutePath,
            "--disable-update-check",
            "--config",
            configFile.absolutePath,
            "--log-level",
            "warn",
            "client"
        )
    }

    /**
     * Stop the Hysteria2 process.
     */
    private fun stopHy2() {
        try {
            Log.i(AppConfig.TAG, "$HYSTERIA2 destroy")
            procService?.stopProcess()
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to stop Hysteria2 process", e)
        }
    }
}