package dev.pocketdock.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.ThemePalette
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.model.WakePolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore by preferencesDataStore(name = "pocketdock_prefs")

class PreferencesStore(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val vmConfigFlow: Flow<VmConfig> = context.dataStore.data.map { prefs ->
        VmConfig(
            vcpus = (prefs[KEY_VCPUS] ?: 2).coerceIn(1, 4),
            ramMb = (prefs[KEY_RAM_MB] ?: 2048).coerceIn(512, 8192),
            wakePolicy = runCatching {
                WakePolicy.valueOf(prefs[KEY_WAKE_POLICY] ?: WakePolicy.ALWAYS.name)
            }.getOrDefault(WakePolicy.ALWAYS),
            autoStartOnBoot = prefs[KEY_AUTO_BOOT] ?: false,
            amoledDark = prefs[KEY_AMOLED] ?: false,
            dynamicColor = prefs[KEY_DYNAMIC_COLOR] ?: false,
            palette = runCatching {
                ThemePalette.valueOf(prefs[KEY_PALETTE] ?: ThemePalette.OCEAN.name)
            }.getOrDefault(ThemePalette.OCEAN)
        )
    }

    val portRulesFlow: Flow<List<PortForwardRule>> = context.dataStore.data.map { prefs ->
        val raw = prefs[KEY_PORT_RULES] ?: return@map defaultPortRules()
        runCatching { json.decodeFromString<List<PortForwardRule>>(raw) }
            .getOrDefault(defaultPortRules())
    }

    val stackPrioritiesFlow: Flow<Map<String, Int>> = context.dataStore.data.map { prefs ->
        val raw = prefs[KEY_STACK_PRIORITIES] ?: return@map emptyMap()
        runCatching { json.decodeFromString<Map<String, Int>>(raw) }
            .getOrDefault(emptyMap())
    }

    suspend fun saveVmConfig(config: VmConfig) {
        context.dataStore.edit { prefs ->
            prefs[KEY_VCPUS] = config.vcpus.coerceIn(1, 4)
            prefs[KEY_RAM_MB] = config.ramMb.coerceIn(512, 8192)
            prefs[KEY_WAKE_POLICY] = config.wakePolicy.name
            prefs[KEY_AUTO_BOOT] = config.autoStartOnBoot
            prefs[KEY_AMOLED] = config.amoledDark
            prefs[KEY_DYNAMIC_COLOR] = config.dynamicColor
            prefs[KEY_PALETTE] = config.palette.name
        }
    }

    suspend fun savePortRules(rules: List<PortForwardRule>) {
        context.dataStore.edit { prefs ->
            prefs[KEY_PORT_RULES] = json.encodeToString(rules)
        }
    }

    suspend fun saveStackPriority(stackName: String, priority: Int) {
        context.dataStore.edit { prefs ->
            val current = prefs[KEY_STACK_PRIORITIES]
                ?.let { runCatching { json.decodeFromString<Map<String, Int>>(it) }.getOrNull() }
                .orEmpty()
                .toMutableMap()
            current[stackName] = priority
            prefs[KEY_STACK_PRIORITIES] = json.encodeToString(current)
        }
    }

    val backupInfoFlow: Flow<dev.pocketdock.data.model.BackupInfo> = context.dataStore.data.map { prefs ->
        dev.pocketdock.data.model.BackupInfo(
            lastBackupAtMs = prefs[KEY_BACKUP_AT]?.toLongOrNull() ?: 0L,
            lastBackupName = prefs[KEY_BACKUP_NAME].orEmpty()
        )
    }

    suspend fun saveBackupInfo(timestampMs: Long, name: String) {
        context.dataStore.edit { prefs ->
            prefs[KEY_BACKUP_AT] = timestampMs.toString()
            prefs[KEY_BACKUP_NAME] = name
        }
    }

    companion object {
        private val KEY_VCPUS = intPreferencesKey("vm_vcpus")
        private val KEY_RAM_MB = intPreferencesKey("vm_ram_mb")
        private val KEY_WAKE_POLICY = stringPreferencesKey("wake_policy")
        private val KEY_AUTO_BOOT = booleanPreferencesKey("auto_start_boot")
        private val KEY_AMOLED = booleanPreferencesKey("amoled_dark")
        private val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color_v2")
        private val KEY_PALETTE = stringPreferencesKey("theme_palette")
        private val KEY_PORT_RULES = stringPreferencesKey("user_port_rules_json")
        private val KEY_STACK_PRIORITIES = stringPreferencesKey("stack_priorities_json")
        private val KEY_BACKUP_AT = stringPreferencesKey("last_backup_at_ms")
        private val KEY_BACKUP_NAME = stringPreferencesKey("last_backup_name")

        fun defaultPortRules(): List<PortForwardRule> = emptyList()
    }
}
