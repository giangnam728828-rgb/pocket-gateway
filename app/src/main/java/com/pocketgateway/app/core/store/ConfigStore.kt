package com.pocketgateway.app.core.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.pocketgateway.app.core.model.Channel
import com.pocketgateway.app.core.model.GatewayConfig
import com.pocketgateway.app.core.model.ProviderType
import com.pocketgateway.app.util.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "gateway_config")

/**
 * 配置仓库：把 [GatewayConfig] 序列化为 JSON 存入 DataStore。
 * 同时维护一份内存中的 StateFlow，UI 与网关引擎都读它。
 */
class ConfigStore(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val keyConfig = stringPreferencesKey("config_json")

    private val _config = MutableStateFlow(GatewayConfig())
    val config: StateFlow<GatewayConfig> = _config.asStateFlow()

    private val _ready = MutableStateFlow(false)

    /** 首次配置加载（DataStore 读取）完成后置为 true。 */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** 供需要一次性读取最新配置的调用方使用。 */
    val configFlow: Flow<GatewayConfig> = _config

    init {
        scope.launch {
            val stored = runCatching {
                context.dataStore.data.first()[keyConfig]?.let {
                    AppJson.decodeFromString<GatewayConfig>(it)
                }
            }.getOrNull()
            val base = stored ?: GatewayConfig()
            val normalized = normalize(base)
            _config.value = normalized
            // 账号编号 / 名称后缀只在首次归一化时落库一次，之后保持稳定
            if (stored != null && normalized != stored) {
                runCatching { persist(normalized) }
            }
            _ready.value = true
        }
    }

    /**
     * 配置迁移/归一化：
     * APP 直连渠道的 baseUrl 一律强制为官方域名，避免历史版本存错的地址
     * 导致 404 / 302（旧版曾把 baseUrl 存空或存成其它域）。
     */
    private fun normalize(cfg: GatewayConfig): GatewayConfig {
        val usedNos = mutableMapOf<ProviderType, MutableSet<Int>>()
        val fixed = cfg.channels.map { ch ->
            var out = ch
            when {
                ch.type == ProviderType.APP_NATIVE -> {
                    val global = ch.baseUrl.contains("workbuddy.ai", true) || ch.name.contains("国际")
                    val base = if (global) "https://www.workbuddy.ai" else "https://copilot.tencent.com"
                    if (ch.baseUrl != base) out = out.copy(baseUrl = base)
                }
                ch.type == ProviderType.TRAE && ch.baseUrl.isBlank() ->
                    out = out.copy(baseUrl = "https://trae-api-cn.mchost.guru")
            }

            if (isAppChannel(out)) {
                // 同一平台内分配稳定编号（已有编号保留；重复/缺失才补号）
                val set = usedNos.getOrPut(out.type) { mutableSetOf() }
                var no = out.accountNo
                if (no <= 0 || !set.add(no)) {
                    var n = 1
                    while (n in set) n++
                    no = n
                    set.add(n)
                }
                if (out.accountNo != no) out = out.copy(accountNo = no)

                // 旧渠道名没有区分标识时，补一次稳定的 ID 后缀
                val identity = out.appKind.ifBlank { out.apiKey.takeLast(6) }
                if (identity.length >= 4) {
                    val suffix = identity.takeLast(6)
                    if (!out.name.contains("ID:") && !out.name.contains(suffix)) {
                        out = out.copy(name = "${out.name} · ID:$suffix")
                    }
                }

                // 名称里补账号编号（例如 WorkBuddy #1），所有界面都能直接看到
                if (!out.name.contains("#$no")) {
                    out = out.copy(name = "${out.name} #$no")
                }
            }
            out
        }
        return if (fixed == cfg.channels) cfg else cfg.copy(channels = fixed)
    }

    private fun isAppChannel(ch: Channel): Boolean =
        ch.type == ProviderType.APP_NATIVE || ch.type == ProviderType.TRAE

    /** 等待初始化完成。 */
    suspend fun awaitReady() {
        // DataStore 读取在 init 中已 launch；这里简单等待 config 流首次有真实值。
        // 通过一次直接读取确保已落库/已加载。
        context.dataStore.data.first()
    }

    suspend fun update(transform: (GatewayConfig) -> GatewayConfig) = withContext(Dispatchers.Default) {
        mutex.withLock {
            val next = transform(_config.value)
            _config.value = next
            persist(next)
        }
    }

    suspend fun replace(next: GatewayConfig) = withContext(Dispatchers.Default) {
        mutex.withLock {
            _config.value = next
            persist(next)
        }
    }

    private suspend fun persist(config: GatewayConfig) {
        val json = AppJson.encodeToString(config)
        context.dataStore.edit { it[keyConfig] = json }
    }

    // ---- 渠道快捷操作 ----

    suspend fun upsertChannel(channel: Channel) = update { cfg ->
        val isNew = cfg.channels.none { it.id == channel.id }
        var toSave = channel
        if (isAppChannel(channel) && (channel.accountNo <= 0 || isNew)) {
            val used = cfg.channels
                .filter { it.type == channel.type && it.id != channel.id }
                .map { it.accountNo }
                .toMutableSet()
            var no = channel.accountNo
            if (no <= 0) {
                var n = 1
                while (n in used) n++
                no = n
            }
            toSave = toSave.copy(accountNo = no)
            if (!toSave.name.contains("#$no")) {
                toSave = toSave.copy(name = "${toSave.name} #$no")
            }
        }
        val list = cfg.channels.toMutableList()
        val idx = list.indexOfFirst { it.id == toSave.id }
        if (idx >= 0) list[idx] = toSave else list.add(toSave)
        cfg.copy(channels = list)
    }

    suspend fun deleteChannel(id: String) = update { cfg ->
        cfg.copy(channels = cfg.channels.filterNot { it.id == id })
    }

    suspend fun setChannelEnabled(id: String, enabled: Boolean) = update { cfg ->
        cfg.copy(channels = cfg.channels.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    // ---- 导入导出 ----

    fun exportJson(): String = AppJson.encodeToString(_config.value)

    suspend fun importJson(json: String): Result<Unit> = runCatching {
        val parsed = AppJson.decodeFromString<GatewayConfig>(json)
        replace(normalize(parsed))
    }
}
