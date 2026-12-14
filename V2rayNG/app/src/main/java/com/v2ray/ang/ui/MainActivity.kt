package com.v2ray.ang.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import com.google.android.material.tabs.TabLayout
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.VPN
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ActivityMainBinding
import com.v2ray.ang.dto.EConfigType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MigrateManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.PluginServiceManager
import com.v2ray.ang.handler.UpdateCheckHandler
import com.v2ray.ang.handler.V2RayNativeManager
import com.v2ray.ang.helper.SimpleItemTouchHelperCallback
import com.v2ray.ang.handler.V2RayServiceManager
import com.v2ray.ang.util.Utils
import com.v2ray.ang.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : BaseActivity() {
    private val binding by lazy {
        ActivityMainBinding.inflate(layoutInflater)
    }

    private val adapter by lazy { MainRecyclerAdapter(this) }
    private val countrySelectorAdapter by lazy { CountrySelectorAdapter() }
    private val requestVpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) {
            startV2Ray()
        }
    }
    private val requestSubSettingActivity = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        initGroupTab()
    }
    private val tabGroupListener = object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab?) {
            val selectId = tab?.tag.toString()
            if (selectId != mainViewModel.subscriptionId) {
                mainViewModel.subscriptionIdChanged(selectId)
            }
        }

        override fun onTabUnselected(tab: TabLayout.Tab?) {
        }

        override fun onTabReselected(tab: TabLayout.Tab?) {
        }
    }
    private var mItemTouchHelper: ItemTouchHelper? = null
    val mainViewModel: MainViewModel by viewModels()

    // 换区相关变量
    private var isSwitching = false          // 换区状态标记
    private var wasVpnOn = false             // 记录换区前VPN状态
    private var currentRegion: String? = null // 当前区域
    private var targetRegion: String? = null  // 目标区域
    private var pollAttempts = 0             // 轮询次数
    private val maxPollAttempts = 120        // 最多轮询120次（10分钟）
    private var userUuid: String? = null     // 当前用户UUID
    private var maxProgress = 0              // 最大进度值，确保进度只增不减（参考Windows客户端）

    companion object {
        private const val SUB_DOMAIN = "sub.xiexievpn.com"
    }

    // 国家代码到AWS区域的映射 - 6 核心区域
    private val FLAG_TO_REGION = mapOf(
        "jp" to "ap-northeast-2",  // 韩国
        "us" to "us-west-2",       // 美国
        "jj" to "ap-northeast-1",  // 日本
        "si" to "ap-southeast-1",  // 新加坡
        "ge" to "eu-central-1"     // 德国
    )




    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        binding.fab.setOnClickListener {
            if (mainViewModel.isRunning.value == true) {
                V2RayServiceManager.stopVService(this)
            } else if ((MmkvManager.decodeSettingsString(AppConfig.PREF_MODE) ?: VPN) == VPN) {
                val intent = VpnService.prepare(this)
                if (intent == null) {
                    startV2Ray()
                } else {
                    requestVpnPermission.launch(intent)
                }
            } else {
                startV2Ray()
            }
        }

        // 设置国家选择器RecyclerView
        binding.countryRecyclerView.setHasFixedSize(true)
        binding.countryRecyclerView.layoutManager = GridLayoutManager(this, 1)
        addCustomDividerToRecyclerView(binding.countryRecyclerView, this, R.drawable.custom_divider)
        countrySelectorAdapter.initializeCountries(this)
        binding.countryRecyclerView.adapter = countrySelectorAdapter

        // 设置国家点击监听器
        countrySelectorAdapter.setOnCountryClickListener(object : CountrySelectorAdapter.OnCountryClickListener {
            override fun onCountryClick(countryCode: String) {
                switchRegion(countryCode)
            }
        })

        // 原服务器列表RecyclerView（隐藏）
        binding.recyclerView.setHasFixedSize(true)
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, false)) {
            binding.recyclerView.layoutManager = GridLayoutManager(this, 2)
        } else {
            binding.recyclerView.layoutManager = GridLayoutManager(this, 1)
        }
        addCustomDividerToRecyclerView(binding.recyclerView, this, R.drawable.custom_divider)
        binding.recyclerView.adapter = adapter

        mItemTouchHelper = ItemTouchHelper(SimpleItemTouchHelperCallback(adapter))
        mItemTouchHelper?.attachToRecyclerView(binding.recyclerView)


        initGroupTab()
        setupViewModel()
        migrateLegacy()

        // 启动时检查更新
        checkForUpdates()

        // Get UUID from login intent (or fallback to MMKV) and fetch configuration
        val intentUuid = intent.getStringExtra("user_uuid")
        val previousUuid = MmkvManager.decodeUserUuid()
        val resolvedUuid = if (!intentUuid.isNullOrEmpty()) intentUuid else previousUuid
        if (!resolvedUuid.isNullOrEmpty()) {
            this.userUuid = resolvedUuid  // 保存UUID供换区功能使用
            MmkvManager.encodeUserUuid(resolvedUuid)  // 保存到持久化存储供 watchdog 使用
            val existingServers = MmkvManager.decodeServerList()
            val isSameUser = previousUuid.isNullOrEmpty() || previousUuid == resolvedUuid
            if (isSameUser && existingServers.isNotEmpty() && (intentUuid.isNullOrEmpty() || isSystemVpnActive())) {
                Log.d("MainActivity", "Re-entering MainActivity with active VPN or notification, skipping clearAllConfigs")
                mainViewModel.reloadServerList()
                restoreCurrentRegionHighlight()
            } else {
                fetchAndImportConfig(resolvedUuid)
            }
        }

        if (BuildConfig.IS_LEGACY_MIGRATION) {
            showLegacyMigrationDialog()
        }


        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(false)
            }
        })
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun setupViewModel() {
        mainViewModel.updateListAction.observe(this) { index ->
            if (index >= 0) {
                adapter.notifyItemChanged(index)
            } else {
                adapter.notifyDataSetChanged()
            }
        }
        mainViewModel.isRunning.observe(this) { isRunning ->
            adapter.isRunning = isRunning
            if (isRunning) {
                binding.fab.setImageResource(R.drawable.ic_stop_24dp)
                binding.fab.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.color_fab_active))
            } else {
                binding.fab.setImageResource(R.drawable.ic_play_24dp)
                binding.fab.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.color_fab_inactive))
            }
        }
        
        // 监听 Watchdog 配置刷新事件，更新国旗高亮
        mainViewModel.configRefreshAction.observe(this) { newV2rayUrl ->
            if (!newV2rayUrl.isNullOrEmpty()) {
                Log.d("MainActivity", "Watchdog refreshed config, updating UI")
                highlightCountryFromUrl(newV2rayUrl)
                toast("连接已自动恢复")
            }
        }
        
        mainViewModel.startListenBroadcast()
        mainViewModel.initAssets(assets)
    }

    private fun migrateLegacy() {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = MigrateManager.migrateServerConfig2Profile()
            launch(Dispatchers.Main) {
                if (result) {
                    toast(getString(R.string.migration_success))
                    mainViewModel.reloadServerList()
                } else {
                    //toast(getString(R.string.migration_fail))
                }
            }

        }
    }

    private fun initGroupTab() {
        binding.tabGroup.removeOnTabSelectedListener(tabGroupListener)
        binding.tabGroup.removeAllTabs()
        binding.tabGroup.isVisible = false

        val (listId, listRemarks) = mainViewModel.getSubscriptions(this)
        if (listId == null || listRemarks == null) {
            return
        }

        for (it in listRemarks.indices) {
            val tab = binding.tabGroup.newTab()
            tab.text = listRemarks[it]
            tab.tag = listId[it]
            binding.tabGroup.addTab(tab)
        }
        val selectIndex =
            listId.indexOf(mainViewModel.subscriptionId).takeIf { it >= 0 } ?: (listId.count() - 1)
        binding.tabGroup.selectTab(binding.tabGroup.getTabAt(selectIndex))
        binding.tabGroup.addOnTabSelectedListener(tabGroupListener)
        binding.tabGroup.isVisible = true
    }

    private fun startV2Ray() {
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }
        V2RayServiceManager.startVService(this)
    }


    public override fun onResume() {
        super.onResume()
        mainViewModel.reloadServerList()
    }

    public override fun onPause() {
        super.onPause()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
        R.id.import_clipboard -> {
            importClipboard()
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    /**
     * import config from clipboard
     */
    private fun importClipboard()
            : Boolean {
        try {
            val clipboard = Utils.getClipboard(this)
            importBatchConfig(clipboard)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to import config from clipboard", e)
            return false
        }
        return true
    }

    private fun importBatchConfig(server: String?) {
        binding.pbWaiting.show()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val (count, countSub) = AngConfigManager.importBatchConfig(server, mainViewModel.subscriptionId, true)
                delay(500L)
                withContext(Dispatchers.Main) {
                    when {
                        count > 0 -> {
                            toast(getString(R.string.title_import_config_count, count))
                            mainViewModel.reloadServerList()
                            // 解析v2rayurl并高亮对应国家
                            server?.let { highlightCountryFromUrl(it) }
                        }

                        countSub > 0 -> initGroupTab()
                        else -> toastError(R.string.toast_failure)
                    }
                    binding.pbWaiting.hide()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    toastError(R.string.toast_failure)
                    binding.pbWaiting.hide()
                }
                Log.e(AppConfig.TAG, "Failed to import batch config", e)
            }
        }
    }



    private fun setTestState(content: String?) {
        // Test state functionality removed
    }

    /**
     * Clear all existing configurations for fresh login
     */
    private fun clearAllConfigs() {
        // Get all server list and remove them
        val serverList = MmkvManager.decodeServerList()
        serverList.forEach { guid ->
            MmkvManager.removeServer(guid)
        }
        // Clear selected server
        MmkvManager.setSelectServer("")
        // Important: refresh UI display
        mainViewModel.reloadServerList()
        Log.d("MainActivity", "All configs cleared")
    }

    /**
     * 通用控制面 POST 请求（主备双域名容灾：先 payapi.xiexievpn.com 再 vvv.xiexievpn.com）
     */
    private fun postJsonWithFailover(
        path: String,
        jsonBody: JSONObject,
        connectTimeouts: Pair<Int, Int> = Pair(7000, 10000),
        readTimeouts: Pair<Int, Int> = Pair(10000, 15000),
        stopStatuses: Set<Int> = emptySet(),
        treatReadTimeoutAsSent: Boolean = false
    ): HttpResponse {
        val payloadBytes = jsonBody.toString().toByteArray(Charsets.UTF_8)
        var lastException: Exception? = null
        var lastResponse: HttpResponse? = null

        for ((index, baseUrl) in AppConfig.API_ENDPOINTS.withIndex()) {
            val connTimeout = if (index == 0) connectTimeouts.first else connectTimeouts.second
            val rdTimeout = if (index == 0) readTimeouts.first else readTimeouts.second
            var connection: HttpURLConnection? = null
            var requestSent = false
            try {
                val url = URL("$baseUrl$path")
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "application/json")
                connection.doOutput = true
                connection.connectTimeout = connTimeout
                connection.readTimeout = rdTimeout

                connection.outputStream.use { os ->
                    os.write(payloadBytes, 0, payloadBytes.size)
                    os.flush()
                }
                requestSent = true

                val responseCode = connection.responseCode
                val responseBody = if (responseCode in 200..299) {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } else {
                    connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                }

                val httpResp = HttpResponse(responseCode, responseBody)
                if (responseCode in 200..299 || responseCode in 400..499 || stopStatuses.contains(responseCode)) {
                    return httpResp
                }
                lastResponse = httpResp
            } catch (e: java.net.SocketTimeoutException) {
                if (requestSent && treatReadTimeoutAsSent) {
                    Log.d("MainActivity", "Read timeout on $baseUrl$path after request sent")
                    return HttpResponse(202, "")
                }
                Log.w("MainActivity", "Timeout on $baseUrl$path (requestSent=$requestSent)", e)
                lastException = e
            } catch (e: Exception) {
                Log.w("MainActivity", "Request failed on $baseUrl$path", e)
                lastException = e
            } finally {
                connection?.disconnect()
            }
        }

        if (lastResponse != null) {
            return lastResponse
        }
        throw lastException ?: RuntimeException("Network error")
    }

    /**
     * Add user to the system (similar to Windows client do_adduser)
     */
    private fun addUser(uuid: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val jsonObject = JSONObject().apply { put("code", uuid) }
                val resp = postJsonWithFailover(
                    path = "/adduser",
                    jsonBody = jsonObject,
                    connectTimeouts = Pair(2000, 3000),
                    readTimeouts = Pair(2000, 3000),
                    treatReadTimeoutAsSent = true
                )
                Log.d("MainActivity", "AddUser response code: ${resp.code}")
            } catch (e: Exception) {
                Log.e("MainActivity", "AddUser error: $e")
            }
        }
    }

    /**
     * Poll user info until v2rayurl is available (similar to Windows client poll_getuserinfo)
     */
    private fun pollUserInfo(uuid: String) {
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    getUserInfoRequest(uuid)
                }

                withContext(Dispatchers.Main) {
                    result?.let { v2rayUrl ->
                        if (v2rayUrl.isNotEmpty()) {
                            val (count, countSub) = AngConfigManager.importBatchConfig(
                                v2rayUrl,
                                mainViewModel.subscriptionId,
                                false
                            )

                            if (count > 0) {
                                mainViewModel.reloadServerList()
                                toast("配置获取成功")
                                Log.d("MainActivity", "Config poll success, count: $count")
                                autoSelectBestServer()
                                highlightCountryFromUrl(v2rayUrl)
                                enableUserInteraction()
                            } else {
                                Log.w("MainActivity", "Config poll failed - no configs imported")
                                toast("配置导入失败")
                                enableUserInteraction()
                            }
                        } else {
                            Log.d("MainActivity", "Config polling - v2rayurl still empty, retrying in 3s")
                            lifecycleScope.launch {
                                delay(3000)
                                pollUserInfo(uuid)
                            }
                        }
                    } ?: run {
                        Log.d("MainActivity", "Config polling - null response, retrying in 3s")
                        lifecycleScope.launch {
                            delay(3000)
                            pollUserInfo(uuid)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Config polling error: $e")
                lifecycleScope.launch {
                    delay(3000)
                    pollUserInfo(uuid)
                }
            }
        }
    }

//    val mConnection = object : ServiceConnection {
//        override fun onServiceDisconnected(name: ComponentName?) {
//        }
//
//        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
//            sendMsg(AppConfig.MSG_REGISTER_CLIENT, "")
//        }
//    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun fetchAndImportConfig(uuid: String) {
        disableUserInteraction()
        clearAllConfigs()

        lifecycleScope.launch {
            try {
                val (linksText, zone) = withContext(Dispatchers.IO) {
                    fetchDualChannel(uuid)
                }

                withContext(Dispatchers.Main) {
                    if (linksText.isNotEmpty()) {
                        if (!zone.isNullOrEmpty()) {
                            highlightCountryFromZone(zone)
                        }
                        val (count, _) = AngConfigManager.importBatchConfig(
                            linksText, mainViewModel.subscriptionId, false
                        )
                        if (count > 0) {
                            mainViewModel.reloadServerList()
                            toast("配置导入成功，共导入 $count 个服务器")
                            Log.d("MainActivity", "Config imported via dual-channel, count: $count")
                            autoSelectBestServer()
                            enableUserInteraction()
                        } else {
                            Log.w("MainActivity", "No configuration imported")
                            toast("配置导入失败")
                            enableUserInteraction()
                        }
                    } else {
                        Log.w("MainActivity", "No links from dual-channel, calling adduser")
                        addUser(uuid)
                        lifecycleScope.launch { delay(10); pollUserInfo(uuid) }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error fetching config", e)
                addUser(uuid)
                lifecycleScope.launch { delay(10); pollUserInfo(uuid) }
            }
        }
    }

    /**
     * 双通道配置拉取：Worker 订阅优先，/getuserinfo 兜底
     * @return Pair<链接文本, zone?>
     */
    private fun fetchDualChannel(uuid: String): Pair<String, String?> {
        var linksText = ""
        var zone: String? = null

        // 通道 1：Worker 订阅
        try {
            val url = URL("https://$SUB_DOMAIN/sub/$uuid?t=${System.currentTimeMillis()}")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (conn.responseCode == 200) {
                linksText = conn.inputStream.bufferedReader().use { it.readText() }.trim()
            }
            conn.disconnect()
        } catch (_: Exception) {}

        // 通道 2：/getuserinfo（zone + v2rayurl 兜底 + phUnlockDomains）
        try {
            val fullInfo = getUserInfoFullRequest(uuid)
            if (fullInfo != null) {
                zone = fullInfo.optString("zone", "")
                val v2rayurl = fullInfo.optString("v2rayurl", "")
                if (linksText.isEmpty() && v2rayurl.isNotEmpty()) {
                    linksText = v2rayurl
                }
                // phUnlockDomains 处理
                val phArr = fullInfo.optJSONArray("phUnlockDomains")
                if (phArr != null) {
                    val domains = (0 until phArr.length()).mapNotNull {
                        phArr.optString(it)?.takeIf { d -> d.isNotEmpty() }
                    }
                    MmkvManager.encodePhUnlockDomains(domains)
                } else {
                    MmkvManager.encodePhUnlockDomains(emptyList())
                }
            }
        } catch (_: Exception) {}

        return Pair(linksText, zone)
    }

    /**
     * 真实测速选优：触发 Real Ping → 轮询结果 → 选延迟最低节点
     */
    private fun autoSelectBestServer(onComplete: (() -> Unit)? = null) {
        val serverList = MmkvManager.decodeServerList()
        if (serverList.isEmpty()) {
            onComplete?.invoke()
            return
        }
        if (serverList.size == 1) {
            MmkvManager.setSelectServer(serverList.first())
            val cfg = MmkvManager.decodeServerConfig(serverList.first())
            toast("仅1个节点: ${cfg?.remarks} | ${cfg?.configType?.name}")
            onComplete?.invoke()
            return
        }

        toast("正在测速选优（${serverList.size}个节点）...")

        lifecycleScope.launch(Dispatchers.IO) {
            // 分离 HY2 和非 HY2 节点
            val hy2Guids = mutableListOf<String>()
            val otherGuids = mutableListOf<String>()
            serverList.forEach { guid ->
                val cfg = MmkvManager.decodeServerConfig(guid)
                if (cfg?.configType == EConfigType.HYSTERIA2) {
                    hy2Guids.add(guid)
                } else {
                    otherGuids.add(guid)
                }
            }

            // 1. 非 HY2 节点走 Service 进程测速（V2RayTestService 在独立进程中）
            if (otherGuids.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    mainViewModel.testRealPing(otherGuids)
                }
            }

            // 2. HY2 节点直接在主进程内联测速（绕过进程隔离）
            // 注意：V2RayTestService 运行在 :RunSoLibV2RayDaemon 进程，
            // 静态变量在主进程不可见，所以 HY2 必须在这里测
            val hy2Errors = mutableMapOf<String, String>()
            for (guid in hy2Guids) {
                try {
                    val cfg = MmkvManager.decodeServerConfig(guid)
                    if (cfg == null) {
                        hy2Errors[guid] = "config=null"
                        MmkvManager.encodeServerTestDelayMillis(guid, -1L)
                        continue
                    }

                    // 初始化 Xray 核心（主进程可能还没初始化过）
                    V2RayNativeManager.initCoreEnv(this@MainActivity)

                    val result = PluginServiceManager.realPingHy2(this@MainActivity, cfg)
                    if (result <= 0) {
                        hy2Errors[guid] = PluginServiceManager.lastHy2Error
                    }
                    MmkvManager.encodeServerTestDelayMillis(guid, result)
                } catch (e: Exception) {
                    hy2Errors[guid] = "异常:${e.javaClass.simpleName}:${e.message?.take(50)}"
                    MmkvManager.encodeServerTestDelayMillis(guid, -1L)
                }
            }

            // 3. 等待非 HY2 结果完成，最多 15 秒
            if (otherGuids.isNotEmpty()) {
                for (i in 0..30) {
                    delay(500)
                    val allDone = otherGuids.all { guid ->
                        val d = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                        d != 0L
                    }
                    if (allDone) break
                }
            }

            // 4. 收集所有结果
            val penalizedType = V2RayServiceManager.getPenalizedConfigType()
            data class NodeResult(val guid: String, val name: String, val protocol: EConfigType?, val rawDelay: Long, var effectiveDelay: Long)

            val results = serverList.map { guid ->
                val cfg = MmkvManager.decodeServerConfig(guid)
                val raw = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                var effective = raw
                if (penalizedType != null && cfg?.configType == penalizedType && effective > 0) {
                    effective += 5000
                }
                NodeResult(guid, cfg?.remarks ?: guid.take(8), cfg?.configType, raw, effective)
            }

            // 详细诊断 toast
            val diagLines = results.joinToString("\n") { r ->
                val dStr = if (r.rawDelay > 0) "${r.rawDelay}ms" else "失败"
                val extra = if (r.protocol == EConfigType.HYSTERIA2 && r.rawDelay <= 0) {
                    val err = hy2Errors[r.guid] ?: "未知"
                    " [$err]"
                } else ""
                "${r.name}|${r.protocol?.name}: $dStr$extra"
            }
            withContext(Dispatchers.Main) {
                toast(diagLines)
            }

            // 5. 选最优节点
            val valid = results.filter { it.effectiveDelay > 0 }
            val best = if (valid.isNotEmpty()) {
                val sorted = valid.sortedBy { it.effectiveDelay }
                val fastest = sorted.first()
                val hy2Candidate = sorted.firstOrNull {
                    it.protocol == EConfigType.HYSTERIA2 && it.effectiveDelay - fastest.effectiveDelay <= 50
                }
                hy2Candidate ?: fastest
            } else {
                results.first()
            }

            // 6. 应用选择
            withContext(Dispatchers.Main) {
                val current = MmkvManager.getSelectServer()
                val delayStr = if (best.rawDelay > 0) "${best.rawDelay}ms" else "失败"
                val penaltyNote = if (penalizedType != null) " [${penalizedType.name}已降级]" else ""
                toast("已选: ${best.name} | ${best.protocol?.name} ($delayStr)$penaltyNote")

                if (current != best.guid) {
                    MmkvManager.setSelectServer(best.guid)
                    mainViewModel.reloadServerList()
                    if (mainViewModel.isRunning.value == true) {
                        V2RayServiceManager.stopVService(this@MainActivity)
                        delay(500)
                        V2RayServiceManager.startVServiceFromToggle(this@MainActivity)
                    }
                }
                onComplete?.invoke()
            }
        }
    }

    /**
     * 从后端 zone 字段高亮国旗
     * zone 字段是国旗代码（如 "jp", "us"），直接用于高亮
     */
    private fun highlightCountryFromZone(zone: String) {
        if (zone.isEmpty()) return
        // zone 是国旗代码（如 "jp"），如果在 FLAG_TO_REGION 的 key 中就直接使用
        val flagCode = if (FLAG_TO_REGION.containsKey(zone)) {
            zone
        } else {
            // 兜底：尝试反查 AWS region
            FLAG_TO_REGION.entries.find { it.value == zone }?.key ?: return
        }
        countrySelectorAdapter.setSelectedCountry(flagCode)
        currentRegion = flagCode
        Log.d("MainActivity", "Highlighted country from zone: $zone -> $flagCode")
    }

    private fun getUserInfoRequest(uuid: String): String? {
        try {
            val jsonObject = JSONObject().apply { put("code", uuid) }
            val resp = postJsonWithFailover(
                path = "/getuserinfo",
                jsonBody = jsonObject,
                connectTimeouts = Pair(7000, 10000),
                readTimeouts = Pair(10000, 15000)
            )

            if (resp.code == HttpURLConnection.HTTP_OK) {
                val jsonResponse = JSONObject(resp.body)

                // 提取并存储PH解锁域名列表
                val phUnlockDomainsArray = jsonResponse.optJSONArray("phUnlockDomains")
                if (phUnlockDomainsArray != null) {
                    val phUnlockDomains = mutableListOf<String>()
                    for (i in 0 until phUnlockDomainsArray.length()) {
                        phUnlockDomainsArray.optString(i)?.let { domain ->
                            if (domain.isNotEmpty()) {
                                phUnlockDomains.add(domain)
                            }
                        }
                    }
                    MmkvManager.encodePhUnlockDomains(phUnlockDomains)
                    Log.d("MainActivity", "Stored ${phUnlockDomains.size} PH unlock domains")
                } else {
                    // 如果没有返回phUnlockDomains，清空存储
                    MmkvManager.encodePhUnlockDomains(emptyList())
                }

                return jsonResponse.optString("v2rayurl", "")
            } else {
                Log.e("MainActivity", "HTTP error: ${resp.code}")
                return null
            }

        } catch (e: Exception) {
            Log.e("MainActivity", "Request failed", e)
            throw e
        }
    }

    /**
     * 从v2rayurl中解析国家代码并高亮对应国家
     * v2rayurl格式示例: vless://...@server.com:443?...#us
     */
    private fun highlightCountryFromUrl(v2rayUrl: String) {
        try {
            val firstLine = v2rayUrl.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: ""
            val index = firstLine.lastIndexOf("#")
            val countryCode = if (index != -1 && index < firstLine.length - 1) {
                firstLine.substring(index + 1)
                    .trim()
                    .replace(Regex("-hy2$", RegexOption.IGNORE_CASE), "")
            } else {
                ""
            }
            if (countryCode.isNotEmpty()) {
                Log.d("MainActivity", "Parsed country code from v2rayurl: $countryCode")
                // 更新适配器中对应国家的高亮状态
                countrySelectorAdapter.setSelectedCountry(countryCode)
                // 记录当前区域
                currentRegion = countryCode
            } else {
                Log.w("MainActivity", "No country code found in v2rayurl: $v2rayUrl")
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Error parsing country code from v2rayurl", e)
        }
    }

    // ==================== 换区功能实现 ====================

    /**
     * 切换到新区域
     * @param newZone 目标国家代码
     */
    private fun switchRegion(newZone: String) {
        if (isSwitching || newZone == currentRegion) {
            Log.d("MainActivity", "Switch ignored: isSwitching=$isSwitching, newZone=$newZone, currentRegion=$currentRegion")
            return
        }

        Log.d("MainActivity", "Starting region switch to: $newZone")
        isSwitching = true
        V2RayServiceManager.setSwitchingState(true)  // 通知 watchdog 暂停检测
        targetRegion = newZone
        maxProgress = 0  // 重置最大进度值（参考Windows客户端）

        // 显示进度指示器
        showProgressIndicator("正在切换区域...", 0)

        // 禁用用户交互
        disableUserInteraction()
        toast("正在切换区域...")

        // 检查并记录VPN状态
        wasVpnOn = (mainViewModel.isRunning.value == true)
        Log.d("MainActivity", "VPN was on before switch: $wasVpnOn")

        // 如果VPN开启，先关闭
        if (wasVpnOn) {
            Log.d("MainActivity", "Stopping VPN before region switch")
            binding.fab.performClick()
            // 等待VPN关闭后再发送换区请求
            lifecycleScope.launch {
                delay(1000)  // 等待1秒确保VPN完全关闭
                sendSwitchRequest(newZone)
            }
        } else {
            // 直接发送换区请求
            sendSwitchRequest(newZone)
        }
    }

    /**
     * 发送换区请求到后端
     */
    private fun sendSwitchRequest(newZone: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val maxRetries = 2
            for (attempt in 1..maxRetries) {
                try {
                    Log.d("MainActivity", "Sending switch request for $newZone (attempt $attempt/$maxRetries)")

                    val response = switchRegionRequest(newZone)

                    when (response.code) {
                        200 -> {
                            Log.d("MainActivity", "Switch request successful (200)")
                            val directUrl = try {
                                JSONObject(response.body).optString("v2rayurl", "").trim()
                            } catch (_: Exception) { "" }
                            withContext(Dispatchers.Main) {
                                if (directUrl.isNotEmpty()) {
                                    onSwitchSuccess(directUrl)
                                } else {
                                    startPollingStatus()
                                }
                            }
                            return@launch
                        }
                        403 -> {
                            val limitMsg = try {
                                val errJson = JSONObject(response.body)
                                if (errJson.optString("code") == "TRIAL_SWITCH_LIMIT") {
                                    val isZh = java.util.Locale.getDefault().language == "zh"  // 兼容 minSdk 21（locales[0] 需 API 24）
                                    val nameMap = if (isZh) {
                                        mapOf("jp" to "韩国", "us" to "美国", "jj" to "东京", "si" to "新加坡", "ge" to "德国")
                                    } else {
                                        mapOf("jp" to "Korea", "us" to "USA", "jj" to "Tokyo", "si" to "Singapore", "ge" to "Germany")
                                    }
                                    val arr = errJson.optJSONArray("availableZones")
                                    val names = mutableListOf<String>()
                                    if (arr != null) {
                                        for (i in 0 until arr.length()) {
                                            val z = arr.optString(i)
                                            if (z.isNotEmpty()) names.add(nameMap[z] ?: z)
                                        }
                                    }
                                    if (isZh) {
                                        if (names.isNotEmpty()) {
                                            "⚡ 单机严限 8 人以保障带宽，该区试用席位已满。当前可秒切：【${names.joinToString("、")}】，或升级会员解锁全区。"
                                        } else {
                                            "⚡ 单机严限 8 人以保障带宽，各区试用席位暂满。请稍后再试，或升级会员解锁全区。"
                                        }
                                    } else {
                                        if (names.isNotEmpty()) {
                                            "⚡ Max 8 users/node for bandwidth — trial slots full here. Instant switch: [${names.joinToString(", ")}], or upgrade to unlock all."
                                        } else {
                                            "⚡ Max 8 users/node for bandwidth — trial slots full. Please try later, or upgrade to unlock all."
                                        }
                                    }
                                } else null
                            } catch (_: Exception) { null }

                            withContext(Dispatchers.Main) {
                                if (limitMsg != null) {
                                    onSwitchFailed(limitMsg, isLimitTip = true)
                                } else {
                                    onSwitchFailed("切换失败 (HTTP 403)")
                                }
                            }
                            return@launch
                        }
                        202 -> {
                            Log.d("MainActivity", "Switch request accepted (202), starting polling")
                            withContext(Dispatchers.Main) {
                                startPollingStatus()
                            }
                            return@launch
                        }
                        504 -> {
                            Log.d("MainActivity", "Gateway timeout (504), starting polling anyway")
                            withContext(Dispatchers.Main) {
                                startPollingStatus()
                            }
                            return@launch
                        }
                        else -> {
                            if (attempt < maxRetries) {
                                Log.w("MainActivity", "Switch failed with code ${response.code}, retrying...")
                                delay(3000)
                                // 继续下一次重试
                            } else {
                                Log.e("MainActivity", "Switch failed with code ${response.code}")
                                withContext(Dispatchers.Main) {
                                    onSwitchFailed("切换失败 (HTTP ${response.code})")
                                }
                                return@launch
                            }
                        }
                    }

                } catch (e: Exception) {
                    Log.e("MainActivity", "Switch request error (attempt $attempt)", e)
                    if (attempt < maxRetries) {
                        delay(3000)
                        // 继续下一次重试
                    } else {
                        withContext(Dispatchers.Main) {
                            onSwitchFailed("网络请求失败: ${e.message}")
                        }
                        return@launch
                    }
                }
            }
        }
    }

    /**
     * 发送换区HTTP请求
     */
    private fun switchRegionRequest(newZone: String): HttpResponse {
        return try {
            val jsonObject = JSONObject().apply {
                put("code", getUserUuid())
                put("newZone", newZone)
            }
            postJsonWithFailover(
                path = "/switch",
                jsonBody = jsonObject,
                connectTimeouts = Pair(8000, 10000),
                readTimeouts = Pair(10000, 10000),
                stopStatuses = setOf(504),
                treatReadTimeoutAsSent = true
            )
        } catch (e: Exception) {
            Log.e("MainActivity", "Switch request network error", e)
            throw e
        }
    }

    /**
     * HTTP响应数据类
     */
    private data class HttpResponse(val code: Int, val body: String)

    /**
     * 获取当前用户UUID（内存为空时回退读取 MMKV 持久化存储）
     */
    private fun getUserUuid(): String {
        if (userUuid.isNullOrEmpty()) {
            userUuid = MmkvManager.decodeUserUuid()
        }
        return userUuid ?: ""
    }

    /**
     * 检查当前系统 VPN 隧道是否处于活跃状态（兼容 :RunSoLibV2RayDaemon 独立进程）
     */
    private fun isSystemVpnActive(): Boolean {
        if (mainViewModel.isRunning.value == true || V2RayServiceManager.isRunning()) {
            return true
        }
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 从本地已保存的节点配置中恢复当前国家国旗高亮
     */
    private fun restoreCurrentRegionHighlight() {
        val selectedGuid = MmkvManager.getSelectServer()
        val candidates = mutableListOf<String>()
        if (!selectedGuid.isNullOrEmpty()) {
            candidates.add(selectedGuid)
        }
        candidates.addAll(MmkvManager.decodeServerList())
        for (guid in candidates) {
            val remarks = MmkvManager.decodeServerConfig(guid)?.remarks?.trim() ?: continue
            if (FLAG_TO_REGION.containsKey(remarks)) {
                highlightCountryFromZone(remarks)
                return
            }
        }
    }

    /**
     * 获取用户完整信息（返回JSONObject）
     */
    private fun getUserInfoFullRequest(uuid: String): JSONObject? {
        return try {
            val jsonObject = JSONObject().apply { put("code", uuid) }
            val resp = postJsonWithFailover(
                path = "/getuserinfo",
                jsonBody = jsonObject,
                connectTimeouts = Pair(7000, 10000),
                readTimeouts = Pair(10000, 15000)
            )
            if (resp.code == HttpURLConnection.HTTP_OK) {
                JSONObject(resp.body)
            } else {
                Log.e("MainActivity", "HTTP error: ${resp.code}")
                null
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Request failed", e)
            null
        }
    }

    /**
     * 禁用用户交互
     */
    private fun disableUserInteraction() {
        binding.fab.isEnabled = false
        binding.countryRecyclerView.isEnabled = false
        countrySelectorAdapter.isSwitching = true
        binding.pbWaiting.isVisible = true
        Log.d("MainActivity", "User interaction disabled")
    }

    /**
     * 恢复用户交互
     */
    private fun enableUserInteraction() {
        binding.fab.isEnabled = true
        binding.countryRecyclerView.isEnabled = true
        countrySelectorAdapter.isSwitching = false
        binding.pbWaiting.isVisible = false
        Log.d("MainActivity", "User interaction enabled")
    }

    /**
     * 开始轮询切换状态
     */
    private fun startPollingStatus() {
        pollAttempts = 0
        Log.d("MainActivity", "Starting polling for region switch to $targetRegion")
        pollSwitchStatus()
    }

    /**
     * 轮询切换状态
     */
    private fun pollSwitchStatus() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val jsonResponse = getUserInfoFullRequest(getUserUuid())

                withContext(Dispatchers.Main) {
                    jsonResponse?.let { json ->
                        val zone = json.optString("zone", "")
                        val vmname = json.optString("vmname", "")
                        val v2rayurl = json.optString("v2rayurl", "")

                        Log.d("MainActivity", "Poll attempt $pollAttempts: zone=$zone, vmname=$vmname, v2rayurl_empty=${v2rayurl.isEmpty()}")

                        // 检查切换完成条件
                        // 条件1：zone已更新到目标区域且v2rayurl可用
                        if (zone == targetRegion && v2rayurl.isNotEmpty()) {
                            Log.d("MainActivity", "Switch completed: zone matches target and v2rayurl available")
                            onSwitchSuccess(v2rayurl)
                            return@withContext
                        }

                        // 条件2：vmname属于目标区域（韩国jp机器名为tt1/tt2，其余为{zone}tt*）
                        val target = targetRegion ?: ""
                        val vmMatchesTarget = if (target == "jp") {
                            vmname.startsWith("tt") && vmname.getOrNull(2)?.isDigit() == true
                        } else {
                            target.isNotEmpty() && vmname.startsWith("${target}tt")
                        }
                        if (vmMatchesTarget) {
                            Log.d("MainActivity", "VM name contains target region: $vmname")

                            // 获取VM创建进度（为未来进度条准备）
                            fetchVmProgress(vmname)

                            // 如果v2rayurl也可用，则切换完成
                            if (v2rayurl.isNotEmpty()) {
                                Log.d("MainActivity", "Switch completed: vmname matches and v2rayurl available")
                                onSwitchSuccess(v2rayurl)
                                return@withContext
                            }
                        }

                        // 继续轮询
                        pollAttempts++

                        // 更新估算进度（参考Windows客户端逻辑）
                        if (pollAttempts % 2 == 0) { // 每10秒更新一次进度显示
                            val estimatedProgress = minOf(10 + pollAttempts, 90)
                            updateProgress("正在等待切换完成...", estimatedProgress)
                        }

                        if (pollAttempts < maxPollAttempts) {
                            delay(5000)  // 5秒后重试
                            pollSwitchStatus()
                        } else {
                            Log.e("MainActivity", "Polling timeout after ${maxPollAttempts * 5} seconds")
                            onSwitchFailed("切换超时，请检查网络连接")
                        }
                    } ?: run {
                        // 轮询失败，继续重试
                        pollAttempts++
                        if (pollAttempts < maxPollAttempts) {
                            delay(5000)
                            pollSwitchStatus()
                        } else {
                            onSwitchFailed("切换超时，请检查网络连接")
                        }
                    }
                }

            } catch (e: Exception) {
                Log.e("MainActivity", "Polling error", e)
                withContext(Dispatchers.Main) {
                    pollAttempts++
                    if (pollAttempts < maxPollAttempts) {
                        delay(5000)
                        pollSwitchStatus()
                    } else {
                        onSwitchFailed("网络连接异常")
                    }
                }
            }
        }
    }

    /**
     * 获取VM创建进度（为未来进度指示器准备）
     */
    private fun fetchVmProgress(vmname: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val jsonObject = JSONObject().apply { put("vmname", vmname) }
                val resp = postJsonWithFailover(
                    path = "/createvmloading",
                    jsonBody = jsonObject,
                    connectTimeouts = Pair(5000, 7000),
                    readTimeouts = Pair(7000, 10000)
                )

                if (resp.code == HttpURLConnection.HTTP_OK) {
                    val jsonResponse = JSONObject(resp.body)
                    val progress = jsonResponse.optInt("progress", 0)

                    Log.d("MainActivity", "VM creation progress: $progress%")

                    // 更新进度指示器
                    withContext(Dispatchers.Main) {
                        val displayProgress = maxOf(10, progress) // 确保至少显示10%
                        updateProgress("正在创建服务器...", displayProgress)
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error fetching VM progress", e)
            }
        }
    }

    /**
     * 切换成功处理
     */
    private fun onSwitchSuccess(v2rayurl: String) {
        Log.d("MainActivity", "Region switch successful, importing new config")

        // 清除旧配置并导入新配置
        clearAllConfigs()
        val (count, _) = AngConfigManager.importBatchConfig(
            v2rayurl,
            mainViewModel.subscriptionId,
            false  // 替换而不是追加
        )

        if (count > 0) {
            mainViewModel.reloadServerList()
            val shouldRestoreVpn = wasVpnOn
            autoSelectBestServer {
                if (shouldRestoreVpn && mainViewModel.isRunning.value != true) {
                    Log.d("MainActivity", "Restoring VPN connection after speed test")
                    binding.fab.performClick()
                }
            }

            // 确保成功时达到100%（参考Windows客户端）
            maxProgress = 100
            updateProgress("切换成功", 100)

            // 更新高亮显示
            targetRegion?.let { region ->
                countrySelectorAdapter.setSelectedCountry(region)
                currentRegion = region
                Log.d("MainActivity", "Updated highlight to region: $region")
            }

            // 延迟隐藏进度指示器
            lifecycleScope.launch {
                delay(1000)  // 显示成功状态1秒
                hideProgressIndicator()
            }

            // 恢复用户交互
            enableUserInteraction()
            isSwitching = false
            V2RayServiceManager.setSwitchingState(false)  // 通知 watchdog 恢复检测

            toast("区域切换成功")
            Log.d("MainActivity", "Region switch completed successfully")
        } else {
            Log.e("MainActivity", "Failed to import new configuration")
            onSwitchFailed("配置导入失败")
        }
    }

    // ==================== 进度显示相关方法 ====================

    /**
     * 显示进度指示器
     */
    private fun showProgressIndicator(status: String, progress: Int) {
        runOnUiThread {
            binding.progressOverlay.visibility = android.view.View.VISIBLE
            binding.progressStatus.text = status
            binding.progressText.text = "${progress}%"
            binding.circularProgress.setProgressCompat(progress, true)
        }
    }

    /**
     * 更新进度（参考Windows客户端逻辑，确保进度只增不减）
     */
    private fun updateProgress(status: String, progress: Int) {
        runOnUiThread {
            // 只有当新进度大于当前最大进度时才更新（参考Windows客户端）
            if (progress > maxProgress) {
                maxProgress = progress
            }

            binding.progressStatus.text = status
            binding.progressText.text = "${maxProgress}%"
            binding.circularProgress.setProgressCompat(maxProgress, true)
        }
    }

    /**
     * 隐藏进度指示器
     */
    private fun hideProgressIndicator() {
        runOnUiThread {
            binding.progressOverlay.visibility = android.view.View.GONE
        }
    }

    /**
     * 切换失败处理
     */
    private fun onSwitchFailed(errorMsg: String, isLimitTip: Boolean = false) {
        Log.e("MainActivity", "Region switch failed: $errorMsg")

        // 隐藏进度指示器
        hideProgressIndicator()

        // 恢复原高亮状态
        currentRegion?.let { region ->
            countrySelectorAdapter.setSelectedCountry(region)
        }

        // 恢复用户交互
        enableUserInteraction()
        isSwitching = false
        V2RayServiceManager.setSwitchingState(false)  // 通知 watchdog 恢复检测

        // 若换区前 VPN 处于开启状态，恢复连接
        if (wasVpnOn && mainViewModel.isRunning.value != true) {
            if (isLimitTip) {
                binding.fab.performClick()
            } else {
                val uuid = getUserUuid()
                if (uuid.isNotEmpty()) {
                    lifecycleScope.launch {
                        try {
                            val (linksText, zone) = withContext(Dispatchers.IO) { fetchDualChannel(uuid) }
                            if (linksText.isNotEmpty()) {
                                clearAllConfigs()
                                val (count, _) = AngConfigManager.importBatchConfig(linksText, mainViewModel.subscriptionId, false)
                                if (count > 0) {
                                    if (!zone.isNullOrEmpty()) highlightCountryFromZone(zone)
                                    mainViewModel.reloadServerList()
                                    autoSelectBestServer()
                                    delay(3000)
                                }
                            }
                        } catch (_: Exception) {}
                        if (mainViewModel.isRunning.value != true) {
                            binding.fab.performClick()
                        }
                    }
                } else {
                    binding.fab.performClick()
                }
            }
        }

        if (isLimitTip) {
            android.widget.Toast.makeText(this, errorMsg, android.widget.Toast.LENGTH_LONG).show()
        } else {
            toast("切换失败: $errorMsg")
        }
    }

    // ==================== 更新检查功能 ====================

    /**
     * 检查应用更新
     * 在后台线程中执行，避免阻塞UI
     */
    private fun checkForUpdates() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                Log.d("MainActivity", "Checking for app updates...")

                val result = UpdateCheckHandler.checkForUpdate(this@MainActivity)

                withContext(Dispatchers.Main) {
                    if (result.hasUpdate && result.downloadUrl != null) {
                        Log.d("MainActivity", "Force update triggered: ${result.latestVersion}")
                        // 直接显示强制更新对话框
                        showForceUpdateDialog(
                            result.latestVersion ?: "",
                            result.downloadUrl
                        )
                    } else if (result.error != null) {
                        Log.e("MainActivity", "Update check error: ${result.error}")
                    } else {
                        Log.d("MainActivity", "Already at latest version")
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error during update check", e)
            }
        }
    }

    /**
     * 显示强制更新对话框（用户无法取消）
     */
    private fun showForceUpdateDialog(latestVersion: String, downloadUrl: String) {
        val locale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            resources.configuration.locale
        } ?: java.util.Locale.getDefault()
        val isChinese = locale.language == "zh"

        val title = if (isChinese) "必须更新" else "Update Required"
        val message = if (isChinese) {
            "您的应用版本过低，必须更新到 $latestVersion 才能继续使用。"
        } else {
            "Your app version is too old. You must update to $latestVersion to continue."
        }
        val positiveBtn = if (isChinese) "立即更新" else "Update Now"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveBtn) { _, _ ->
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl))
                    startActivity(intent)
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error opening download URL", e)
                }
                // 关闭应用
                finish()
            }
            .setCancelable(false) // 不允许取消
            .show()
    }

    /**
     * Legacy migration dialog shown ONLY in the one-time com.xiexievpn.app transition build
     * (BuildConfig.IS_LEGACY_MIGRATION == true). Lets existing users copy their 32-char UUID
     * and download the new hardened com.xiexievpn.client APK without terminating VPN service.
     */
    private fun showLegacyMigrationDialog() {
        val prefsUuid = getSharedPreferences("xiexie_vpn_prefs", MODE_PRIVATE)
            .getString("saved_uuid", "")
            ?.trim()
            .orEmpty()
        val savedUuid = sequenceOf(
            this.userUuid?.trim(),
            MmkvManager.decodeUserUuid()?.trim(),
            prefsUuid
        ).firstOrNull { !it.isNullOrEmpty() }.orEmpty()

        val locale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            resources.configuration.locale
        } ?: java.util.Locale.getDefault()
        val isChinese = locale.language == "zh"

        val title = if (isChinese) "重要安全升级：迁移至新版客户端" else "Important Security Upgrade"
        val uuidBlock = if (savedUuid.isNotEmpty()) {
            if (isChinese) {
                "\n\n您的当前账号代码（UUID）：\n$savedUuid"
            } else {
                "\n\nYour current access code (UUID):\n$savedUuid"
            }
        } else {
            if (isChinese) {
                "\n\n（请先记下您登录时使用的 32 位账号代码）"
            } else {
                "\n\n(Please keep your 32-character access code handy)"
            }
        }
        val message = if (isChinese) {
            "为了提升签名与通信安全，Xiexie VPN 已发布全新加固版客户端（com.xiexievpn.client）。\n\n" +
                "由于更换了全新安全签名与包名，新版需要独立安装。请先复制下方账号代码，再下载并安装新版客户端登录即可。迁移完成前，当前 VPN 仍可正常使用。" +
                uuidBlock
        } else {
            "For stronger signing and transport security, Xiexie VPN has released a new hardened Android client (com.xiexievpn.client).\n\n" +
                "Because the package ID and release signing key changed, the new app installs side-by-side. Copy your access code below, download the new client, and sign in. Your current VPN will keep working until you switch." +
                uuidBlock
        }
        val downloadBtn = if (isChinese) "下载新版客户端" else "Download New App"
        val copyBtn = if (isChinese) "一键复制 UUID" else "Copy UUID"
        val laterBtn = if (isChinese) "稍后处理" else "Later"
        val downloadPageUrl = if (isChinese) {
            "https://xiexievpn.com/cn/helpandroid.html"
        } else {
            "https://xiexievpn.com/en/helpandroid.html"
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(downloadBtn) { _, _ ->
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadPageUrl))
                    startActivity(intent)
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error opening migration download page", e)
                }
            }
            .setNegativeButton(laterBtn, null)
            .setCancelable(true)

        if (savedUuid.isNotEmpty()) {
            builder.setNeutralButton(copyBtn, null)
        }

        val dialog = builder.create()
        dialog.show()

        if (savedUuid.isNotEmpty()) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                Utils.setClipboard(this, savedUuid)
                toast(if (isChinese) "账号代码已复制到剪贴板" else "UUID copied to clipboard")
            }
        }
    }

}