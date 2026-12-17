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
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.*
import kotlinx.coroutines.launch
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
    return listOfNotNull(name, reason, config.routing.rules.getOrNull(status.rule)?.value).joinToString(" · ")
}

@Composable
internal fun RoutingPreferences(config: AppConfig, status: RouteStatus?, save: (ServerRouting) -> Unit) {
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
                    stringResource(if (rule.kind == RuleKind.SSID) R.string.route_ssid else R.string.route_cidr) +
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

@Composable
private fun RuleEditor(config: AppConfig, index: Int, keys: List<String>, names: List<String>,
                       close: () -> Unit, save: (ServerRouting) -> Unit) = key(index) {
    val policy = config.routing
    val rule = policy.rules.getOrNull(index)
    var kind by remember { mutableStateOf(rule?.kind ?: RuleKind.SSID) }
    var value by remember { mutableStateOf(rule?.value.orEmpty()) }
    var target by remember { mutableStateOf(if (rule == null) keys.firstOrNull() else rule.target) }
    var error by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        OverlayDropdownPreference(title = stringResource(R.string.route_type),
            items = listOf(stringResource(R.string.route_ssid), stringResource(R.string.route_cidr)),
            selectedIndex = kind.ordinal, onSelectedIndexChange = { kind = RuleKind.entries[it] })
        TextField(value = value, onValueChange = { value = it; error = false }, singleLine = true,
            label = if (kind == RuleKind.SSID) stringResource(R.string.route_ssid) else "192.168.1.0/24",
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        val invalid = target !in keys
        OverlayDropdownPreference(title = stringResource(R.string.route_server),
            items = if (invalid) names + stringResource(R.string.route_missing) else names,
            selectedIndex = if (invalid) keys.size else keys.indexOf(target),
            onSelectedIndexChange = { target = keys.getOrNull(it) })
        if (error) Text(stringResource(R.string.route_invalid), modifier = Modifier.padding(horizontal = 16.dp),
            color = MiuixTheme.colorScheme.error, fontSize = 13.sp)
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(text = stringResource(R.string.action_cancel), onClick = close, modifier = Modifier.weight(1f))
            TextButton(text = stringResource(R.string.action_save), modifier = Modifier.weight(1f), onClick = {
                val next = NetworkRule(kind, if (kind == RuleKind.CIDR) value.trim() else value, target.orEmpty())
                if (invalid || !next.valid() || policy.rules.withIndex().any { (i, r) ->
                        index != i && r.kind == kind && r.value == next.value
                    }) error = true
                else {
                    val updated = policy.rules.toMutableList()
                    if (rule == null) updated.add(next) else updated[index] = next
                    save(policy.copy(rules = updated))
                    close()
                }
            })
        }
        if (rule != null) TextButton(text = stringResource(R.string.route_remove),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), onClick = {
                save(policy.copy(rules = policy.rules.filterIndexed { i, _ -> i != index }))
                close()
            })
    }
}
