package com.nuvio.app.core.network

import androidx.compose.runtime.Composable
import com.nuvio.app.features.addons.httpRequestRaw
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.details_check_connection
import nuvio.composeapp.generated.resources.details_servers_unreachable
import nuvio.composeapp.generated.resources.network_cannot_reach_servers
import nuvio.composeapp.generated.resources.network_connection_issue
import nuvio.composeapp.generated.resources.network_no_internet_connection
import nuvio.composeapp.generated.resources.network_please_check_connection
import org.jetbrains.compose.resources.stringResource

enum class NetworkCondition {
    Unknown,
    Checking,
    Online,
    NoInternet,
    ServersUnreachable,
}

data class NetworkStatusUiState(
    val condition: NetworkCondition = NetworkCondition.Unknown,
) {
    val isOnline: Boolean
        get() = condition == NetworkCondition.Online

    val isOfflineLike: Boolean
        get() = condition == NetworkCondition.NoInternet || condition == NetworkCondition.ServersUnreachable

    /** The device itself has no internet (as opposed to Nuvio's own servers being unreachable). */
    val isNoInternet: Boolean
        get() = condition == NetworkCondition.NoInternet
}

@Composable
fun NetworkCondition.titleForEmptyState(): String =
    when (this) {
        NetworkCondition.ServersUnreachable -> stringResource(Res.string.network_cannot_reach_servers)
        NetworkCondition.NoInternet -> stringResource(Res.string.network_no_internet_connection)
        else -> stringResource(Res.string.network_connection_issue)
    }

@Composable
fun NetworkCondition.messageForEmptyState(): String =
    when (this) {
        NetworkCondition.ServersUnreachable -> stringResource(Res.string.details_servers_unreachable)
        NetworkCondition.NoInternet -> stringResource(Res.string.details_check_connection)
        else -> stringResource(Res.string.network_please_check_connection)
    }

object NetworkStatusRepository {
    private const val REQUEST_TIMEOUT_MS = 4_500L
    // A second look before declaring the connection lost waits longer for an answer: a busy link
    // (downloads, streaming) can delay a tiny probe by many seconds without being down.
    private const val CONFIRM_REQUEST_TIMEOUT_MS = 10_000L
    private const val FOREGROUND_REFRESH_DELAY_MS = 6_000L
    private const val FOREGROUND_FAILURE_CONFIRM_DELAY_MS = 2_000L
    private const val NATIVE_FIRST_REPORT_TIMEOUT_MS = 5_000L
    private const val PATH_RECHECK_MIN_GAP_MS = 60_000L
    private const val FALLBACK_OFFLINE_BASE_DELAY_MS = 10_000L
    private const val FALLBACK_OFFLINE_MAX_DELAY_MS = 60_000L
    private const val FALLBACK_ONLINE_DELAY_MS = 90_000L
    private const val PUBLIC_PROBE_PRIMARY = "https://www.gstatic.com/generate_204"
    private const val PUBLIC_PROBE_FALLBACK = "https://cloudflare.com/cdn-cgi/trace"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _uiState = MutableStateFlow(NetworkStatusUiState())
    val uiState: StateFlow<NetworkStatusUiState> = _uiState.asStateFlow()

    private var started = false
    private var probeInFlight = false
    private var pendingProbeAfterCurrent = false
    private var pendingProbeConfirmFailures = false
    private var foregroundRefreshJob: Job? = null

    /**
     * Whether the app is transferring data right now (a download making progress). A probe that
     * fails while this is true says nothing about the connection: the link is busy, not down.
     * Set by the downloads; null means no such signal.
     */
    var transferActivitySignal: (() -> Boolean)? = null

    // What the system listener last said, if it said anything.
    @kotlin.concurrent.Volatile
    private var pathConnected: Boolean? = null

    fun ensureStarted() {
        if (started) return
        started = true
        // The system tells us when the connection comes or goes, so while that works nothing is
        // checked in the background. Only if the listener cannot be set up, or never reports
        // anything, a bounded fallback takes over.
        val listening = runCatching { NetworkPathMonitor.start(::onNetworkPathChanged) }.getOrDefault(false)
        if (listening) {
            // A working system listener reports the current state right away. Silence means it is
            // not working.
            scope.launch {
                delay(NATIVE_FIRST_REPORT_TIMEOUT_MS)
                if (!nativeReportSeen) {
                    startFallbackChecks()
                    requestRefresh(force = true)
                }
            }
        } else {
            startFallbackChecks()
            requestRefresh(force = true)
        }
    }

    @kotlin.concurrent.Volatile
    private var lastProbeAtMs = 0L

    @kotlin.concurrent.Volatile
    private var nativeReportSeen = false
    private var fallbackJob: Job? = null

    /**
     * The system's word is final: no probes. A network without working internet (a dead router, a
     * captive portal) is already reported as "not connected" by the system on Android; on iOS a
     * path only says a route exists.
     */
    private fun onNetworkPathChanged(connected: Boolean) {
        nativeReportSeen = true
        val previouslyConnected = pathConnected
        pathConnected = connected
        // The system listener works after all: no fallback needed.
        fallbackJob?.cancel()
        fallbackJob = null

        val current = _uiState.value.condition
        if (!connected) {
            if (current != NetworkCondition.NoInternet) {
                _uiState.value = NetworkStatusUiState(condition = NetworkCondition.NoInternet)
            }
        } else if (NetworkPathMonitor.reportsValidatedInternet) {
            if (current != NetworkCondition.Online && current != NetworkCondition.ServersUnreachable) {
                _uiState.value = NetworkStatusUiState(condition = NetworkCondition.Online)
            }
        } else {
            // On iOS "connected" only means a route exists (a router without an uplink counts).
            // Confirm it once per event: when the path came back, or when the app returns to the
            // foreground and the last check is old. No timers.
            val pathChanged = previouslyConnected != true
            val staleCheck = GMTDate().timestamp - lastProbeAtMs > PATH_RECHECK_MIN_GAP_MS
            if (current == NetworkCondition.Unknown || current == NetworkCondition.NoInternet) {
                _uiState.value = NetworkStatusUiState(condition = NetworkCondition.Checking)
            }
            if (pathChanged || staleCheck) requestRefresh(force = true, confirmFailures = true)
        }
    }

    /**
     * Only used when the system listener does not work. While offline it re-checks with growing
     * pauses (10 s up to 60 s) until the connection is back; while online it checks every 90 s so
     * a lost connection is still noticed. Foreground refreshes keep working as before.
     */
    private fun startFallbackChecks() {
        if (fallbackJob?.isActive == true) return
        fallbackJob = scope.launch {
            var offlineChecks = 0
            while (true) {
                val offline = _uiState.value.isOfflineLike
                val wait = if (offline) {
                    (FALLBACK_OFFLINE_BASE_DELAY_MS shl minOf(offlineChecks, 3)).coerceAtMost(FALLBACK_OFFLINE_MAX_DELAY_MS)
                } else {
                    FALLBACK_ONLINE_DELAY_MS
                }
                offlineChecks = if (offline) offlineChecks + 1 else 0
                delay(wait)
                requestRefresh(force = true)
            }
        }
    }

    fun requestForegroundRefresh() {
        ensureStarted()
        // The system listener keeps the state current, also across the app being in the background.
        // Only a state that contradicts it (offline while the path is connected) is looked at once.
        if (nativeReportSeen && !(pathConnected == true && _uiState.value.isOfflineLike)) return
        foregroundRefreshJob?.cancel()
        foregroundRefreshJob = scope.launch {
            delay(FOREGROUND_REFRESH_DELAY_MS)
            requestRefresh(force = true, confirmFailures = true)
        }
    }

    fun requestRefresh(force: Boolean = false, confirmFailures: Boolean = false) {
        if (!started) started = true
        if (probeInFlight) {
            if (force) {
                pendingProbeAfterCurrent = true
                pendingProbeConfirmFailures = pendingProbeConfirmFailures || confirmFailures
            }
            return
        }

        scope.launch {
            var nextConfirmFailures = confirmFailures
            do {
                val runConfirmFailures = nextConfirmFailures || pendingProbeConfirmFailures
                nextConfirmFailures = false
                pendingProbeAfterCurrent = false
                pendingProbeConfirmFailures = false
                probeInFlight = true
                runProbe(confirmFailures = runConfirmFailures)
                probeInFlight = false
            } while (pendingProbeAfterCurrent)
        }
    }

    private suspend fun runProbe(confirmFailures: Boolean) {
        if (_uiState.value.condition == NetworkCondition.Unknown) {
            _uiState.value = NetworkStatusUiState(condition = NetworkCondition.Checking)
        }

        val previousCondition = _uiState.value.condition
        var nextCondition = probeCondition(REQUEST_TIMEOUT_MS)
        if (nextCondition.isOfflineLike() && !previousCondition.isOfflineLike()) {
            // Not offline before: never switch on one failed probe. Look again, more patiently.
            delay(FOREGROUND_FAILURE_CONFIRM_DELAY_MS)
            nextCondition = probeCondition(CONFIRM_REQUEST_TIMEOUT_MS)
        }
        if (nextCondition.isOfflineLike() && pathConnected != false && transferActivityRecently()) {
            // The system says there is a network and data is moving right now (a download is
            // making progress): the probes only lost against that traffic.
            nextCondition = NetworkCondition.Online
        }

        if (nextCondition == NetworkCondition.NoInternet && pathConnected == true &&
            NetworkPathMonitor.reportsValidatedInternet
        ) {
            // The system checked that the internet works, so what failed to answer is a server.
            nextCondition = NetworkCondition.ServersUnreachable
        }
        if (pathConnected == false) {
            // A system report that arrived while this probe ran wins over its (stale) result.
            nextCondition = NetworkCondition.NoInternet
        }
        lastProbeAtMs = GMTDate().timestamp

        _uiState.value = NetworkStatusUiState(condition = nextCondition)
    }

    private fun transferActivityRecently(): Boolean =
        runCatching { transferActivitySignal?.invoke() == true }.getOrDefault(false)

    private suspend fun probeCondition(timeoutMs: Long): NetworkCondition {
        val internetReachable = probePublicInternet(timeoutMs)
        if (!internetReachable) {
            return NetworkCondition.NoInternet
        }

        val supabaseReachable = SupabaseEndpointConfig.restEndpointUrls().any { url ->
            probeReachable(
                url = url,
                headers = mapOf("apikey" to ServerConfigurationRepository.active.value.publishableKey),
                timeoutMs = timeoutMs,
            )
        }
        if (!supabaseReachable) {
            return NetworkCondition.ServersUnreachable
        }

        return NetworkCondition.Online
    }

    private suspend fun probePublicInternet(timeoutMs: Long): Boolean =
        probeReachable(PUBLIC_PROBE_PRIMARY, timeoutMs = timeoutMs) ||
            probeReachable(PUBLIC_PROBE_FALLBACK, timeoutMs = timeoutMs)

    private suspend fun probeReachable(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
    ): Boolean {
        val response = withTimeoutOrNull(timeoutMs) {
            runCatching {
                httpRequestRaw(
                    method = "GET",
                    url = url,
                    headers = headers,
                    body = "",
                )
            }.getOrNull()
        } ?: return false

        return response.status in 100..599
    }

    private fun NetworkCondition.isOfflineLike(): Boolean =
        this == NetworkCondition.NoInternet || this == NetworkCondition.ServersUnreachable
}
