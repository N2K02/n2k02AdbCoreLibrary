package dev.n2k02.adb.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetSocketAddress
import java.net.Socket

/** App-specific privileged capabilities are callbacks; transport and recovery remain shared. */
interface AdbHostHooks {
    suspend fun onVerifiedShell() {}
    suspend fun onRestoreAfterRestartChanged(enabled: Boolean) {}
}

class AdbCore(
    private val wire: AdbWire,
    val preferences: AdbPreferenceStore,
    private val discovery: AdbDiscovery,
    private val hooks: AdbHostHooks = object : AdbHostHooks {},
    private val listenerAvailable: () -> Boolean = { localListenerAvailable() },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val _state = MutableStateFlow(AdbState(lastVerifiedAt = preferences.lastVerifiedAt()))
    val state: StateFlow<AdbState> = _state.asStateFlow()
    private var owners = 0
    private var serviceOwners = 0
    @Volatile private var stopped = false
    private var watchdog: Job? = null
    private var retryJob: Job? = null
    private var pairingSession: Job? = null
    @Volatile private var connectingPort: Int? = null
    private val discoveredPortRetry = DiscoveryPortRetryGate()

    init {
        scope.launch {
            discovery.events.collect { event ->
                if (stopped || preferences.manuallyStopped()) return@collect
                _state.update { previous ->
                    when (event.service) {
                        AdbService.PAIRING -> previous.copy(pairingPort = event.port)
                        AdbService.CONNECTION -> previous.copy(connectionPort = event.port)
                    }
                }
                if (event.service == AdbService.PAIRING) {
                    SharedAdbPairingAccessibilityService.notifyPairingPortDiscovered()
                }
                if (event.service == AdbService.CONNECTION && !_state.value.connected) {
                    // Duplicate mDNS resolves must not cancel an in-flight TLS handshake.
                    if (_state.value.phase == AdbPhase.PAIRING ||
                        (connectingPort == event.port && retryJob?.isActive == true) ||
                        !discoveredPortRetry.mayAttempt(event.port)) return@collect
                    retryJob?.cancel()
                    connectingPort = event.port
                    retryJob = scope.launch {
                        try { connectTls(event.port) }
                        finally { if (connectingPort == event.port) connectingPort = null }
                    }
                }
            }
        }
    }

    /** Any shared page can safely share one instance; late callbacks are ignored on shutdown. */
    @Synchronized fun enterPage() {
        if (stopped) return
        owners++
        if (owners == 1) scope.launch { retry(auto = true) }
        configureWatchdog()
    }

    @Synchronized fun leavePage() {
        owners = (owners - 1).coerceAtLeast(0)
        if (owners == 0 && serviceOwners == 0) {
            stopDiscovery()
            // App background work is driven by its own service/worker, not a hidden Settings page.
            watchdog?.cancel()
            watchdog = null
        }
    }

    /**
     * Services retain recovery independently from visible pages.
     * Acquire at service start and release at service shutdown, including Quit.
     */
    @Synchronized fun acquireService() {
        if (stopped) return
        serviceOwners++
        if (serviceOwners == 1) scope.launch { retry(auto = true) }
        configureWatchdog()
    }

    @Synchronized fun releaseService() {
        serviceOwners = (serviceOwners - 1).coerceAtLeast(0)
        if (owners == 0 && serviceOwners == 0) {
            stopDiscovery()
            watchdog?.cancel()
            watchdog = null
        }
    }

    /**
     * Temporarily keep mDNS discovery alive while Android's system pairing
     * dialog is visible, even if the host Activity is backgrounded. The
     * Accessibility reader supplies the code; no app collects or stores it.
     * One bounded lease per pairing attempt prevents owner/watchdog leaks.
     */
    @Synchronized fun beginAutomaticPairingDiscovery() {
        if (stopped || preferences.manuallyStopped() ||
            !preferences.enabled(AdbOption.AUTO_PAIR) ||
            pairingSession?.isActive == true) return
        acquireService()
        pairingSession = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { delay(120_000L) }
            finally { releaseService() }
        }
    }

    /** Release the temporary pairing owner when verification succeeds or UI closes. */
    @Synchronized fun endAutomaticPairingDiscovery() {
        pairingSession?.cancel()
        pairingSession = null
    }

    /** ADB failures must never turn coroutine cancellation into retry/success. */
    private suspend fun <T> guarded(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private fun recoveryStopped(): Boolean = stopped || preferences.manuallyStopped()

    /** Stop/Idle interrupt the wire before waiting for the core lock. A command
     * or connection that returned from blocking I/O afterward cannot make a
     * stopped core verified or start another recovery attempt. */
    private suspend fun stopInterruptedRecovery(): Boolean {
        if (!recoveryStopped()) return false
        guarded { wire.close() }
        return true
    }

    /** Called from the host boot receiver, never silently overriding deliberate Stop. */
    suspend fun startAfterBoot(): Boolean {
        if (stopped || preferences.manuallyStopped() ||
            !preferences.enabled(AdbOption.START_ON_BOOT) || !preferences.wasAuthorized()) return false
        return retry(auto = true)
    }

    /** Manual action clears saved Stop; automatic recovery never does. */
    suspend fun retry(auto: Boolean = false): Boolean = lock.withLock {
        if (stopped || (auto && preferences.manuallyStopped())) return@withLock false
        if (!auto) preferences.setManuallyStopped(false)
        if (wire.connected && wire.mode != AdbTransportMode.NONE) {
            val promote = wire.mode == AdbTransportMode.WIRELESS_TLS &&
                preferences.enabled(AdbOption.TCP_5555)
            if (verifyCurrent(wire.mode, notifyHost = !promote)) {
                // An already verified TLS connection must still honor the TCP
                // preference. Do not silently report TLS as the final transport.
                return@withLock if (promote) promoteTlsToTcp() else true
            }
        }
        if (recoveryStopped()) return@withLock false
        _state.value = _state.value.copy(phase = AdbPhase.CONNECTING, verifiedUid = null,
            transport = AdbTransportMode.NONE, message = "Checking authorized local ADB…")
        if (AdbVerification.mayConnectTcp(preferences.enabled(AdbOption.TCP_5555),
                preferences.manuallyStopped()) && listenerAvailable() &&
            guarded { wire.connectTcp() }.getOrDefault(false) &&
            verifyCurrent(AdbTransportMode.LOCAL_TCP_5555)) return@withLock true
        if (recoveryStopped()) return@withLock false
        val tlsPort = preferences.lastTlsPort()
        if (tlsPort != null && attachTls(tlsPort)) return@withLock true
        if (recoveryStopped()) return@withLock false
        _state.value = _state.value.copy(phase = AdbPhase.NEEDS_SETUP,
            verifiedUid = null, message = "Pair or enable Wireless debugging on this phone")
        startDiscovery()
        false
    }

    suspend fun pair(port: Int, code: String): Boolean = lock.withLock {
        if (stopped || !AdbVerification.validPairing(port, code)) return@withLock false
        preferences.setManuallyStopped(false)
        _state.value = _state.value.copy(phase = AdbPhase.PAIRING, message = "Pairing with this phone…")
        val paired = guarded { wire.pair(port, code) }.getOrDefault(false)
        if (stopInterruptedRecovery()) return@withLock false
        _state.value = _state.value.copy(phase = if (paired) AdbPhase.SEARCHING else AdbPhase.NEEDS_SETUP,
            message = if (paired) "Paired. Looking for the Wireless debugging connection port…"
                else "Pairing failed; check the six-digit code")
        if (paired) {
            // mDNS may have announced the connection port before pairing.
            // Reuse it immediately instead of waiting for a second broadcast.
            val knownPort = _state.value.connectionPort
            if (knownPort != null && AdbVerification.validPort(knownPort)) {
                attachTls(knownPort)
            } else {
                startDiscovery()
            }
        }
        paired
    }

    suspend fun connectTls(port: Int): Boolean = lock.withLock {
        if (stopped || preferences.manuallyStopped() || !AdbVerification.validPort(port)) return@withLock false
        attachTls(port)
    }

    private suspend fun attachTls(port: Int): Boolean {
        if (recoveryStopped()) return false
        _state.value = _state.value.copy(phase = AdbPhase.CONNECTING,
            message = "Connecting to authorized Wireless debugging…", verifiedUid = null)
        val connected = guarded { wire.connectTls(port) }.getOrDefault(false)
        if (stopInterruptedRecovery()) return false
        val promote = preferences.enabled(AdbOption.TCP_5555)
        if (!connected || !verifyCurrent(AdbTransportMode.WIRELESS_TLS,
                notifyHost = !promote)) return false
        preferences.setLastTlsPort(port)
        if (!promote) return true
        return promoteTlsToTcp()
    }

    /**
     * The tcpip:5555 control stream may reset because adbd restarted
     * successfully. Treat the response as advisory; trust only a freshly
     * connected TCP socket with a live UID-2000 result.
     * Never restart a TCP listener already used by another ADB client.
     */
    private suspend fun promoteTlsToTcp(): Boolean {
        if (recoveryStopped()) return false
        _state.value = _state.value.copy(phase = AdbPhase.CONNECTING,
            message = "Checking authorized TCP/5555…", verifiedUid = null)

        if (listenerAvailable()) {
            // A different authorized ADB client may already have opened 5555.
            // Try our key, but do not issue tcpip:5555 against its listener.
            if (guarded { wire.connectTcp() }.getOrDefault(false) &&
                verifyCurrent(AdbTransportMode.LOCAL_TCP_5555)) return true

            // Our key is not accepted at that listener. Reattach this app's
            // already-authorized TLS identity, rather than disrupting VRec/SEQ.
            if (stopInterruptedRecovery()) return false
            val savedTlsPort = preferences.lastTlsPort()
            if (savedTlsPort != null &&
                guarded { wire.connectTls(savedTlsPort) }.getOrDefault(false) &&
                verifyCurrent(AdbTransportMode.WIRELESS_TLS)) {
                _state.value = _state.value.copy(
                    message = "Authorized TLS ready; existing TCP/5555 listener left unchanged")
                return true
            }
            _state.value = _state.value.copy(phase = AdbPhase.NEEDS_SETUP,
                transport = AdbTransportMode.NONE, verifiedUid = null,
                message = "TCP/5555 belongs to an inaccessible ADB session; TLS reconnect unavailable")
            return false
        }

        if (recoveryStopped()) return false
        val acknowledged = guarded { wire.switchToTcp() }.getOrDefault(false)
        if (stopInterruptedRecovery()) return false
        // The old socket may be lost during adbd restart: an error here is
        // uncertain, not proof the switch failed. Bound the listener probe to
        // 15 seconds and re-verify shell identity on the new connection.
        repeat(20) { attempt ->
            if (recoveryStopped()) return false
            delay(750L)
            if (recoveryStopped()) return false
            if ((attempt == 0 && acknowledged) || listenerAvailable()) {
                if (guarded { wire.connectTcp() }.getOrDefault(false) &&
                    verifyCurrent(AdbTransportMode.LOCAL_TCP_5555)) return true
            }
        }
        _state.value = _state.value.copy(phase = AdbPhase.NEEDS_SETUP,
            message = "TCP/5555 was not UID-2000 verified after adbd restart",
            transport = AdbTransportMode.NONE, verifiedUid = null)
        return false
    }

    /** Only UID 2000 is accepted; cached UI badges are never proof of privilege. */
    private suspend fun verifyCurrent(mode: AdbTransportMode, notifyHost: Boolean = true): Boolean {
        if (stopInterruptedRecovery()) return false
        val uid = guarded { AdbVerification.verifiedUid(wire.run("id -u", 3_000)) }.getOrNull()
        if (stopInterruptedRecovery()) return false
        if (uid != 2000) {
            guarded { wire.close() }
            _state.value = _state.value.copy(phase = AdbPhase.NEEDS_SETUP,
                verifiedUid = null, transport = AdbTransportMode.NONE,
                message = "ADB connection failed shell UID 2000 verification")
            return false
        }
        val now = System.currentTimeMillis()
        preferences.setAuthorized()
        preferences.setLastVerifiedAt(now)
        _state.value = _state.value.copy(phase = AdbPhase.VERIFIED, verifiedUid = uid,
            transport = mode, lastVerifiedAt = now, scanning = false,
            message = "ADB ready • shell UID 2000")
        stopDiscovery()
        endAutomaticPairingDiscovery()
        // Host hooks may call execVerified(), which takes lock. Never invoke a
        // suspend host callback while retry()/connectTls() still holds that lock.
        // Scope cancellation on Quit prevents callbacks from surviving shutdown.
        if (notifyHost) {
            scope.launch {
                if (stopped || preferences.manuallyStopped()) return@launch
                guarded { hooks.onVerifiedShell() }
                if (!stopped && !preferences.manuallyStopped() &&
                    preferences.enabled(AdbOption.RESTORE_AFTER_RESTART)) {
                    guarded { hooks.onRestoreAfterRestartChanged(true) }
                }
            }
        }
        return true
    }

    suspend fun setOption(option: AdbOption, enabled: Boolean) {
        if (stopped) return
        preferences.setEnabled(option, enabled)
        when (option) {
            AdbOption.TCP_5555 -> if (!enabled && state.value.transport == AdbTransportMode.LOCAL_TCP_5555) {
                disableTcp()
            }
            AdbOption.WATCHDOG -> configureWatchdog()
            AdbOption.RESTORE_AFTER_RESTART ->
                if (state.value.connected) hooks.onRestoreAfterRestartChanged(enabled)
            else -> Unit
        }
    }

    /**
     * Privileged shell execution is guarded for EVERY command, not just when a
     * badge was last drawn. Identity proof and the command share the core lock,
     * while the wire serializes the actual shell stream.
     */
    suspend fun execVerified(command: String, timeoutMs: Long = 15_000): String = lock.withLock {
        check(!stopped && !preferences.manuallyStopped()) { "ADB stopped by user" }
        check(wire.connected && wire.mode != AdbTransportMode.NONE) { "ADB is not connected" }
        val uid = guarded { AdbVerification.verifiedUid(wire.run("id -u", 3_000)) }.getOrNull()
        if (uid != 2000) {
            wire.close()
            _state.value = _state.value.copy(phase = AdbPhase.NEEDS_SETUP,
                verifiedUid = null, transport = AdbTransportMode.NONE,
                message = "Privileged command blocked: shell UID 2000 unavailable")
            throw SecurityException("ADB shell UID 2000 not verified")
        }
        // UID proof may finish after the user pressed Stop. Never enqueue the
        // privileged command solely from a late successful proof.
        check(!recoveryStopped()) { "ADB stopped by user" }
        wire.run(command, timeoutMs)
    }

    /** TCP disable is device-wide; it may affect other ADB clients. Always explicit. */
    suspend fun disableTcp(): Boolean = lock.withLock {
        preferences.setEnabled(AdbOption.TCP_5555, false)
        if (stopped || state.value.transport != AdbTransportMode.LOCAL_TCP_5555) return@withLock true
        val result = guarded { wire.switchToUsb() }.getOrDefault(false)
        guarded { wire.close() }
        _state.value = _state.value.copy(phase = AdbPhase.IDLE, verifiedUid = null,
            transport = AdbTransportMode.NONE, message = if (result)
                "TCP/5555 disabled. Reconnect through Wireless debugging."
                else "Could not confirm TCP/5555 shutdown; check Android settings.")
        result
    }

    /**
     * Release an on-demand shell without interpreting ordinary cleanup completion
     * as a user-requested Stop. Used by bounded Workers (e.g. SDCleaner).
     *
     * Retire the socket before waiting for the command mutex, so blocking native
     * stream reads are interrupted. Authorization, pairing, and recovery options
     * remain persisted; the next automatic or explicit retry is permitted.
     * Unlike quit(), the core remains reusable after this operation.
     */
    suspend fun disconnectIdle() {
        if (stopped || preferences.manuallyStopped()) return
        retryJob?.cancel()
        retryJob = null
        // LibAdbWire.close() retires the current session without waiting for a
        // native readLine() that cancellation alone cannot unblock.
        wire.close()
        lock.withLock {
            if (!stopped && !preferences.manuallyStopped()) {
                // A connection that was still opening can return after the
                // first interruption. Close once more under the core lock.
                wire.close()
                _state.value = AdbState(
                    phase = AdbPhase.IDLE,
                    message = "ADB disconnected; saved authorization retained"
                )
                if (owners + serviceOwners == 0) stopDiscovery()
            }
        }
    }

    /** Explicit manual disconnect persists a deliberate Stop across reboot. */
    suspend fun stop() {
        preferences.setManuallyStopped(true)
        stopDiscovery()
        watchdog?.cancel(); watchdog = null
        retryJob?.cancel(); retryJob = null
        endAutomaticPairingDiscovery()
        owners = 0
        serviceOwners = 0
        // Interrupt a blocking native read BEFORE waiting for the connection lock.
        wire.close()
        lock.withLock {
            wire.close() // Idempotent: also retire a connection that returned late.
            _state.value = AdbState(phase = AdbPhase.STOPPED, message = "Stopped by user")
        }
    }

    suspend fun quit() {
        stopped = true
        stop()
        scope.cancel()
    }

    /** A health probe uses the same mutex as verified shell execution. */
    internal suspend fun probeVerifiedShell(): Boolean = lock.withLock {
        guarded {
            !recoveryStopped() && wire.connected && wire.mode != AdbTransportMode.NONE &&
                AdbVerification.verifiedUid(wire.run("id -u", 3_000)) == 2000 && !recoveryStopped()
        }.getOrDefault(false)
    }

    private fun configureWatchdog() {
        watchdog?.cancel()
        watchdog = null
        if (stopped || owners + serviceOwners <= 0 || preferences.manuallyStopped() ||
            !preferences.enabled(AdbOption.WATCHDOG)) return
        watchdog = scope.launch {
            while (isActive && !stopped && !preferences.manuallyStopped()) {
                delay(45_000)
                if (!preferences.enabled(AdbOption.WATCHDOG)) break
                // Health probes must serialize with privileged commands and
                // transport switches. Probing the wire outside the core lock
                // can consume a command response or race with a disconnect.
                val healthy = probeVerifiedShell()
                if (!healthy && isActive && !recoveryStopped()) retry(auto = true)
            }
        }
    }

    private fun startDiscovery() {
        if (stopped || preferences.manuallyStopped() || owners + serviceOwners == 0) return
        val blocker = discovery.unavailableReason()
        if (blocker != null) {
            _state.value = _state.value.copy(
                phase = AdbPhase.NEEDS_SETUP, scanning = false, message = blocker)
            return
        }
        _state.value = _state.value.copy(scanning = true)
        discovery.start()
    }

    private fun stopDiscovery() {
        discovery.stop()
        _state.value = _state.value.copy(scanning = false)
    }

    companion object {
        fun localListenerAvailable(): Boolean = runCatching {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5555), 350) }
            true
        }.getOrDefault(false)
    }
}
