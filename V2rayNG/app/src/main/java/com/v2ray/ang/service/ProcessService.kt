package com.v2ray.ang.service

import android.content.Context
import android.os.Build
import android.util.Log
import com.v2ray.ang.AppConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class ProcessService {
    private var process: Process? = null

    /**
     * Runs a process with the given command.
     * @param context The context.
     * @param cmd The command to run.
     */
    fun runProcess(context: Context, cmd: MutableList<String>) {
        Log.i(AppConfig.TAG, cmd.toString())

        try {
            val proBuilder = ProcessBuilder(cmd)
            proBuilder.redirectErrorStream(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proBuilder.redirectOutput(File("/dev/null"))
            }
            val startedProcess = proBuilder
                .directory(context.filesDir)
                .start()
            process = startedProcess

            CoroutineScope(Dispatchers.IO).launch {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    try {
                        startedProcess.inputStream.use { stream ->
                            val buf = ByteArray(4096)
                            while (stream.read(buf) != -1) {
                                // Drain merged output to prevent 64KB pipe deadlock on API 21-25
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                Thread.sleep(50L)
                Log.i(AppConfig.TAG, "runProcess check")
                startedProcess.waitFor()
                Log.i(AppConfig.TAG, "runProcess exited")
            }
            Log.i(AppConfig.TAG, startedProcess.toString())

        } catch (e: Exception) {
            Log.e(AppConfig.TAG, e.toString(), e)
        }
    }

    /**
     * Stops the running process.
     */
    fun stopProcess() {
        try {
            Log.i(AppConfig.TAG, "runProcess destroy")
            process?.destroy()
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to destroy process", e)
        }
    }
}
