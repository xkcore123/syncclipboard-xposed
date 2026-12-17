package io.github.erenche.syncclipboard.app.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.routeStatus
import io.github.erenche.syncclipboard.app.selectRuntimeServer
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun rememberRoute(config: AppConfig): RouteStatus? {
    if (!config.routing.enabled) return null
    val context = LocalContext.current
    var token by remember { mutableIntStateOf(0) }
    var status by remember(config) { mutableStateOf<RouteStatus?>(null) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (BridgeSecurity.isTrustedSender(ctx, this, BridgeSecurity.PERMISSION_SYSTEM_EVENT)) token++
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BridgeKeys.EVENT_SYNC_STATE_CHANGED),
            BridgeSecurity.PERMISSION_SYSTEM_EVENT, null, ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(config, token) {
        val (saved, revision) = Prefs.configSnapshot(context)
        if (saved == config) status = context.routeStatus(revision)
    }
    return status
}

private fun ServerConfig.label() = name?.takeIf { it.isNotBlank() } ?: url

internal fun Context.routeDescription(config: AppConfig, status: RouteStatus): String {
    val name = config.servers.getOrNull(status.index)?.label() ?: getString(R.string.route_pause)
    val reason = getString(when (status.reason) {
        RouteReason.BSSID -> R.string.route_bssid
        RouteReason.SSID -> R.string.route_ssid
        RouteReason.CIDR -> R.string.route_cidr
        RouteReason.WIFI -> R.string.route_wifi
        RouteReason.NO_SSID -> R.string.route_hidden
        RouteReason.MOBILE -> R.string.route_mobile
        RouteReason.OFFLINE -> R.string.route_offline
        RouteReason.OTHER -> R.string.route_unknown
        RouteReason.MANUAL -> R.string.route_manual
        RouteReason.MISSING -> R.string.route_missing
    })
    val rule = config.routing.rules.getOrNull(status.rule)
    val detail = if (rule?.kind == RuleKind.BSSID) "••:" + rule.value.takeLast(5) else rule?.value
    return listOfNotNull(name, reason, detail).joinToString(" · ")
}

private val RuleKind.title get() = when (this) {
    RuleKind.SSID -> R.string.route_ssid
    RuleKind.BSSID -> R.string.route_bssid
    RuleKind.CIDR -> R.string.route_cidr
}

@Composable
internal fun RoutingPreferences(config: AppConfig, status: RouteStatus?, save: (ServerRouting) -> Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val policy = config.routing
    val keys = config.servers.map { it.storageKey() }
    val names = config.servers.map { it.label() }
    val missing = stringResource(R.string.route_missing)
    var editing by remember(config) { mutableStateOf<Int?>(null) }
    Card(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp).fillMaxWidth()) {
        SwitchPreference(title = stringResource(R.string.route_title), checked = policy.enabled,
            summary = stringResource(R.string.route_help), onCheckedChange = { save(policy.copy(enabled = it)) })
        if (policy.enabled) {
            Text(status?.let { context.routeDescription(config, it) } ?: stringResource(R.string.route_unavailable),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)
            if (status?.reason == RouteReason.MANUAL) {
                TextButton(text = stringResource(R.string.route_resume), modifier = Modifier.padding(horizontal = 16.dp),
                    onClick = {
                        scope.launch {
                            if (!context.selectRuntimeServer(config, -1))
                                Toast.makeText(context, R.string.route_unavailable, Toast.LENGTH_SHORT).show()
                        }
                    })
            }
            policy.rules.forEachIndexed { index, rule ->
                if (editing == index) RuleEditor(config, index, keys, names, { editing = null }, save)
                else ArrowPreference(title = rule.value, summary =
                    stringResource(rule.kind.title) +
                        " → " + (names.getOrNull(keys.indexOf(rule.target)) ?: missing),
                    onClick = { editing = index })
            }
            if (editing == policy.rules.size) RuleEditor(config, policy.rules.size, keys, names, { editing = null }, save)
            else if (keys.isNotEmpty()) ArrowPreference(title = stringResource(R.string.route_add),
                onClick = { editing = policy.rules.size })
            for (mobile in listOf(false, true)) {
                val key = if (mobile) policy.mobile else policy.otherWifi
                val invalid = key != null && key !in keys
                val options = listOf(stringResource(R.string.route_pause)) + names + if (invalid) listOf(missing) else emptyList()
                OverlayDropdownPreference(title = stringResource(if (mobile) R.string.route_mobile else R.string.route_wifi),
                    items = options, selectedIndex = if (invalid) options.lastIndex else keys.indexOf(key) + 1,
                    onSelectedIndexChange = { i ->
                        if (i <= keys.size) {
                            val target = keys.getOrNull(i - 1)
                            save(if (mobile) policy.copy(mobile = target) else policy.copy(otherWifi = target))
                        }
                    })
            }
            Text(stringResource(R.string.route_hint), modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 13.sp)
        }
    }
}

/** Fetch a snapshot on demand. Check again on selection in case Wi-Fi changed while the picker was open. */
@Composable
private fun WifiPicker(policy: ServerRouting, kind: RuleKind, fill: (RuleKind, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<WifiRuleInfo?>(null) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }

    fun read(choice: Pair<RuleKind, String>? = null) {
        if (loading) return
        loading = true
        message = null
        scope.launch {
            try {
                val bundle = SyncClipboardBridge.with(context).to(PackageNames.SYSTEM_UI)
                    .key(BridgeKeys.GET_WIFI_RULE_INFO).await()
                val fresh = bundle.getString("wifi")?.let { Json.decodeFromString(WifiRuleInfo.serializer(), it) }
                info = fresh
                if (fresh == null) {
                    message = when (bundle.getString("kind")) {
                        LinkKind.MOBILE.name -> R.string.route_connect_wifi
                        LinkKind.OFFLINE.name -> R.string.route_offline
                        LinkKind.OTHER.name -> R.string.route_unknown
                        else -> R.string.route_unavailable
                    }
                } else if (choice != null) {
                    if (choice in fresh.choices()) {
                        fill(choice.first, choice.second)
                        info = null
                    } else message = R.string.route_changed
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                info = null
                message = R.string.route_unavailable
            } finally {
                loading = false
            }
        }
    }

    TextButton(text = stringResource(if (loading) R.string.route_reading else R.string.route_read),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), onClick = { read() })
    message?.let { Text(stringResource(it), modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) }
    info?.let { wifi ->
        if (wifi.bssid == null) Text(stringResource(R.string.route_no_bssid),
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp), fontSize = 14.sp)
        wifi.choices().forEach { choice ->
            ArrowPreference(title = choice.second, summary = stringResource(choice.first.title) +
                " · " + stringResource(R.string.route_fill), onClick = { read(choice) })
        }
        if (kind != RuleKind.BSSID && policy.rules.any { it.kind == RuleKind.SSID && it.value == wifi.ssid }) {
            Text(stringResource(R.string.route_fallback_warning),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                fontSize = 14.sp, color = MiuixTheme.colorScheme.error)
        }
    }
}

@Composable
private fun RuleEditor(config: AppConfig, index: Int, keys: List<String>, names: List<String>,
                       close: () -> Unit, save: (ServerRouting) -> Boolean) = key(index) {
    val policy = config.routing
    val rule = policy.rules.getOrNull(index)
    var kind by remember { mutableStateOf(rule?.kind ?: RuleKind.SSID) }
    var value by remember { mutableStateOf(rule?.value.orEmpty()) }
    var target by remember { mutableStateOf(if (rule == null) keys.firstOrNull() else rule.target) }
    var error by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        WifiPicker(policy, kind) { selected, field ->
            kind = selected
            value = field
            error = false
        }
        OverlayDropdownPreference(title = stringResource(R.string.route_type),
            items = RuleKind.entries.map { stringResource(it.title) },
            selectedIndex = kind.ordinal, onSelectedIndexChange = {
                if (kind != RuleKind.entries[it]) {
                    kind = RuleKind.entries[it]
                    value = ""
                    error = false
                }
            })
        TextField(value = value, onValueChange = { value = it; error = false }, singleLine = true,
            label = when (kind) {
                RuleKind.SSID -> stringResource(R.string.route_ssid)
                RuleKind.BSSID -> "aa:bb:cc:dd:ee:ff"
                RuleKind.CIDR -> "192.168.1.0/24"
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        if (kind == RuleKind.BSSID && policy.rules.any { it.kind == RuleKind.SSID }) {
            Text(stringResource(R.string.route_fallback_warning),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp), fontSize = 14.sp)
        }
        val next = remember(kind, value, target) { NetworkRule(kind, value, target.orEmpty()).normalized() }
        val duplicate = remember(next, policy, index) {
            policy.rules.withIndex().firstOrNull { (i, r) -> i != index && r.sameCondition(next) }?.value
        }
        val invalid = target !in keys
        OverlayDropdownPreference(title = stringResource(R.string.route_server),
            items = if (invalid) names + stringResource(R.string.route_missing) else names,
            selectedIndex = if (invalid) keys.size else keys.indexOf(target),
            onSelectedIndexChange = { target = keys.getOrNull(it); error = false })
        if (duplicate != null || error) {
            val message = if (duplicate != null) {
                val bound = names.getOrNull(keys.indexOf(duplicate.target)) ?: stringResource(R.string.route_missing)
                stringResource(R.string.route_duplicate, bound)
            } else stringResource(R.string.route_invalid)
            Text(message, modifier = Modifier.padding(horizontal = 16.dp),
                color = MiuixTheme.colorScheme.error, fontSize = 14.sp)
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(text = stringResource(R.string.action_cancel), onClick = close, modifier = Modifier.weight(1f))
            TextButton(text = stringResource(R.string.action_save), modifier = Modifier.weight(1f), onClick = {
                if (invalid || !next.valid() || duplicate != null) error = true
                else {
                    val updated = policy.rules.toMutableList()
                    if (rule == null) updated.add(next) else updated[index] = next
                    if (save(policy.copy(rules = updated))) close()
                }
            })
        }
        if (rule != null) TextButton(text = stringResource(R.string.route_remove),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), onClick = {
                if (save(policy.copy(rules = policy.rules.filterIndexed { i, _ -> i != index }))) close()
            })
    }
}
