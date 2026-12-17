package io.github.erenche.syncclipboard.app

import android.content.Context
import android.os.Bundle
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

internal suspend fun Context.routeStatus(revision: Long): RouteStatus? = try {
    SyncClipboardBridge.with(this).to(PackageNames.SYSTEM_UI)
        .key(BridgeKeys.GET_SYNC_STATUS).await(timeout = 3000)
        .getString("overview")?.let { Json.decodeFromString(SyncOverview.serializer(), it) }
        ?.takeIf { it.revision == revision && revision == Prefs.configRevision(this) }?.route
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** Resolve against the exact snapshot acknowledged by the engine. Never save this copy. */
internal suspend fun Context.runtimeServer(expected: String? = null): AppConfig? {
    val (saved, revision) = Prefs.configSnapshot(this)
    if (Prefs.configStorageError) return null
    val effective = if (saved.routing.enabled) saved.routed(routeStatus(revision)) else saved
    return effective.takeIf { it.activeServer() != null && (expected == null || expected == it.serverStorageKey()) }
}

internal suspend fun Context.selectRuntimeServer(saved: AppConfig, index: Int): Boolean {
    val (current, revision) = Prefs.configSnapshot(this)
    if (current != saved) return false
    return try {
        SyncClipboardBridge.with(this).to(PackageNames.SYSTEM_UI)
            .key(BridgeKeys.SET_ACTIVE_SERVER).payload(Bundle().apply {
                putLong("revision", revision)
                putInt("index", index)
            }).await(timeout = 3000).getBoolean("selected")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
