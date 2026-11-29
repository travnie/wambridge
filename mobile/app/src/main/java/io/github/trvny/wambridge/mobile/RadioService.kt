package io.github.trvny.wambridge.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun radioOwnerActive(starting: Boolean, running: Boolean, recovering: Boolean): Boolean =
    starting || running || recovering

internal fun metadataPollMatchesSession(
    requestedAlias: String,
    activeAlias: String?,
    requestedSource: String,
    activeSource: String?,
    scheduledGeneration: Long,
    currentGeneration: Long,
): Boolean = scheduledGeneration == currentGeneration &&
    requestedSource == activeSource &&
    requestedAlias.equals(activeAlias, ignoreCase = true)

internal fun shouldIgnoreStartupVolumeZero(
    raw: Int,
    safeVolumeApplied: Boolean,
    ignoreUntilElapsedMs: Long,
    nowElapsedMs: Long,
): Boolean =
    raw == 0 &&
        (!safeVolumeApplied || (ignoreUntilElapsedMs > 0L && nowElapsedMs <= ignoreUntilElapsedMs))

/**
 * Volume a station start lifts to once the M5 has actually requested audio. A Wi-Fi recovery
 * restores what it saved; switching stations while one is already audible keeps the listener's
 * level; a cold start or a start after Stop begins at the safe step. Every start still passes
 * through volume 0 and mute first.
 */
/**
 * The level a station switch may carry over: only one the listener is hearing right now. A
 * station still in its silent startup, or one muted, paused or turned down to 0, carries
 * nothing, because the next start resets mute and pause and would otherwise surface a level
 * nobody is listening at.
 */
internal fun radioSwitchVolume(
    running: Boolean,
    safeVolumeApplied: Boolean,
    muted: Boolean,
    paused: Boolean,
    targetVolume: Int,
): Int? = targetVolume.takeIf { running && safeVolumeApplied && !muted && !paused && it > 0 }

internal fun radioStartVolume(
    recoveryVolume: Int?,
    switchingFromVolume: Int?,
    safeStartVolume: Int,
): Int = recoveryVolume ?: switchingFromVolume ?: safeStartVolume

class RadioService : Service(), RadioProxyServer.Listener, SamsungWamChannel.Listener {
    private data class StationRequest(val alias: String, val tuneInId: String?)
    private data class RecoveryControls(val volume: Int, val muted: Boolean, val paused: Boolean)
    private data class PreparedStation(
        val station: MobileRadioStation,
        val sources: List<String>,
        val canonicalSources: List<String>,
    )

    private val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, WORKER_THREAD_NAME).apply { isDaemon = true }
    }
    private val metadataWorker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, METADATA_THREAD_NAME).apply { isDaemon = true }
    }
    private val startPending = AtomicBoolean(false)
    private lateinit var mediaSession: RadioMediaSession

    private var proxy: RadioProxyServer? = null
    private var channel: SamsungWamChannel? = null
    @Volatile private var volumeChannel: SamsungWamChannel? = null
    private var station: MobileRadioStation? = null
    private var canonicalSources: List<String> = emptyList()
    private var activeSourceUrl: String? = null
    private var activeFallback: String? = null
    private var streamNowPlaying = RadioNowPlaying()
    private var providerNowPlaying = RadioNowPlaying()
    private var artworkRequestUrl: String? = null
    private var metadataRefresh: ScheduledFuture<*>? = null
    private var metadataGeneration = 0L
    private var safeVolumeApplied = false
    private var startupZeroIgnoreUntilMs = 0L
    private var targetVolume = SAFE_START_VOLUME
    private var muted = false
    private var speakerIp = ""
    private var wifiWatcher: AutoCloseable? = null
    private var wifiFallback: ScheduledFuture<*>? = null
    @Volatile private var desiredStation: StationRequest? = null
    private var wifiRetry: ScheduledFuture<*>? = null
    private var wifiRetryAttempt = 0
    private var wifiRecoveryControls: RecoveryControls? = null

    @Volatile
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        mediaSession = RadioMediaSession(this)
        createNotificationChannel()
        wifiWatcher = runCatching { WifiLan.watch(this, ::onWifiChanged) }.getOrElse {
            wifiFallback = worker.scheduleWithFixedDelay(
                { if (!destroyed) reconcileWifiEndpoint() },
                WIFI_FALLBACK_MS,
                WIFI_FALLBACK_MS,
                TimeUnit.MILLISECONDS,
            )
            null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopping = true
                desiredStation = null
                execute {
                    cancelWifiRecovery()
                    // Set first: stopRadio() notifies the UI, which reads this line.
                    lastStatus = "Stopped"
                    stopRadio()
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_PAUSE -> {
                execute { togglePause() }
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                execute { setPaused(true) }
                return START_NOT_STICKY
            }

            ACTION_RESUME -> {
                execute { setPaused(false) }
                return START_NOT_STICKY
            }

            ACTION_MUTE -> {
                execute { toggleMute() }
                return START_NOT_STICKY
            }

            ACTION_VOLUME_DOWN -> {
                execute { changeVolume(-1) }
                return START_NOT_STICKY
            }

            ACTION_VOLUME_UP -> {
                execute { changeVolume(1) }
                return START_NOT_STICKY
            }

            ACTION_SET_SLEEP_TIMER -> {
                val requestId = intent.getLongExtra(SleepTimerOwnerRequests.EXTRA_REQUEST_ID, 0L)
                val seconds = intent.getIntExtra(EXTRA_SLEEP_TIMER_SECONDS, -1)
                val command = runCatching { sleepTimerCommand(seconds) }.getOrElse {
                    SleepTimerOwnerRequests.complete(requestId, false)
                    lastStatus = "Invalid sleep timer."
                    publishRuntimeState(lastStatus)
                    return START_NOT_STICKY
                }
                if (!acceptsSleepTimerCommands || destroyed || channel == null) {
                    SleepTimerOwnerRequests.complete(requestId, false)
                    return START_NOT_STICKY
                }
                val accepted = try {
                    worker.execute {
                        if (!destroyed) {
                            runSleepTimerTask { applyAcceptedSleepTimer(command.seconds) }
                        }
                    }
                    true
                } catch (_: RejectedExecutionException) {
                    false
                }
                SleepTimerOwnerRequests.complete(requestId, accepted)
                if (accepted) {
                    SpeakerStateStore.update {
                        it.copy(
                            sleepTimer = SleepTimerState(
                                phase = SleepTimerPhase.REQUESTED,
                                seconds = command.seconds,
                            ),
                        )
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_GET_SLEEP_TIMER -> {
                val requestId = intent.getLongExtra(SleepTimerOwnerRequests.EXTRA_REQUEST_ID, 0L)
                if (!acceptsSleepTimerCommands || destroyed || channel == null) {
                    SleepTimerOwnerRequests.complete(requestId, false)
                    return START_NOT_STICKY
                }
                val accepted = try {
                    worker.execute {
                        if (!destroyed) {
                            runSleepTimerTask {
                                val activeChannel = channel
                                    ?: error("Radio control channel unavailable")
                                activeChannel.requestSleepTimer()
                            }
                        }
                    }
                    true
                } catch (_: RejectedExecutionException) {
                    false
                }
                SleepTimerOwnerRequests.complete(requestId, accepted)
                return START_NOT_STICKY
            }

            ACTION_PLAY -> {
                val alias = intent.getStringExtra(EXTRA_ALIAS).orEmpty().trim()
                val tuneInId = intent.getStringExtra(EXTRA_TUNEIN_ID)
                promoteToForeground("Starting radio…")
                if (alias.isBlank() && tuneInId.isNullOrBlank()) {
                    lastStatus = "Choose a radio station first."
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (startPending.compareAndSet(false, true)) {
                    cancelWifiRecovery()
                    desiredStation = StationRequest(alias, tuneInId)
                    wifiRecoveryControls = null
                    starting = true
                    publishRuntimeState(lastStatus)
                    WamBridgeWidget.updateAll(applicationContext)
                    execute {
                        try {
                            startStation(alias, tuneInId)
                        } finally {
                            startPending.set(false)
                            starting = false
                            publishRuntimeState(lastStatus)
                            WamBridgeWidget.updateAll(applicationContext)
                        }
                    }
                }
            }

            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        startPending.set(false)
        cancelWifiRecovery()
        runCatching { wifiWatcher?.close() }
        wifiWatcher = null
        wifiFallback?.cancel(false)
        wifiFallback = null
        try {
            worker.submit { stopRadio() }.get(TEARDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // Best effort during process teardown.
        }
        worker.shutdownNow()
        cancelMetadataProvider()
        metadataWorker.shutdownNow()
        mediaSession.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startStation(alias: String, tuneInId: String? = null) {
        if (destroyed) return
        val switchingFromVolume = radioSwitchVolume(
            running = running,
            safeVolumeApplied = safeVolumeApplied,
            muted = muted,
            paused = paused,
            targetVolume = targetVolume,
        )
        stopRadio(removeForeground = false, clearDesired = false)
        if (!releaseRendererForRadioStart()) return

        SpeakerControlGate.enter()
        try {
        val boundTarget = resolveRadioTarget() ?: return
        speakerIp = boundTarget.ip

        val prepared = prepareStation(alias, tuneInId) ?: return
        val selected = prepared.station
        val sources = prepared.sources
        canonicalSources = prepared.canonicalSources
        activeSourceUrl = null
        activeFallback = null
        streamNowPlaying = RadioNowPlaying()
        providerNowPlaying = RadioNowPlaying()

        val clientUuid = radioClientUuid()

        var activeProxy: RadioProxyServer? = null
        var activeChannel: SamsungWamChannel? = null
        try {
            activeProxy = RadioProxyServer(this, speakerIp, sources, this, boundTarget.wifi).also { it.start() }
            activeChannel = SamsungWamChannel(this, speakerIp, clientUuid, this, boundTarget.wifi).also { it.connect() }
            volumeChannel = activeChannel

            // Same startup rule as renderer and desktop radio: keep old firmware
            // silent while switching into URL playback. The proxy callback lifts
            // to step 3 only after the M5 has actually requested audio.
            startupZeroIgnoreUntilMs =
                SystemClock.elapsedRealtime() + STARTUP_ZERO_ECHO_WINDOW_MS
            activeChannel.setVolumeRaw(0)
            activeChannel.setMute(true)
            val recoveryControls = wifiRecoveryControls
            safeVolumeApplied = false
            targetVolume = radioStartVolume(
                recoveryVolume = recoveryControls?.volume,
                switchingFromVolume = switchingFromVolume,
                safeStartVolume = SAFE_START_VOLUME,
            )
            muted = recoveryControls?.muted ?: false
            paused = recoveryControls?.paused ?: false
            activeChannel.offerStream(activeProxy.url)

            station = selected
            desiredStation = requestForStation(selected)
            proxy = activeProxy
            channel = activeChannel
            activeProxy = null
            activeChannel = null
            // Start state belongs to the command, not to delayed speaker/proxy callbacks.
            // Recovery keeps pause/mute/volume; an explicit play starts unpaused and unmuted,
            // at the safe step unless it replaces a station that was already audible.
            running = true
            cancelWifiRecovery()
            // Wait for the proxy to confirm the actual stream before polling metadata.
            cancelMetadataProvider()
            lastStatus = "Starting ${selected.alias}…"
            publish(lastStatus)
        } catch (error: Exception) {
            if (volumeChannel === activeChannel) volumeChannel = null
            runCatching { activeChannel?.setVolumeRaw(0) }
            runCatching { activeChannel?.setMute(true) }
            runCatching { activeChannel?.close() }
            runCatching { activeProxy?.close() }
            if (!WifiLan.isCurrentPreferred(applicationContext, boundTarget.wifi)) {
                desiredStation = requestForStation(selected)
                beginWifiRecovery(WIFI_RECONNECTING)
                return
            }
            fail(
                "Could not start ${selected.alias}: ${error.message ?: error.javaClass.simpleName}",
                retryable = wifiRecovery,
            )
        }
        } finally {
            SpeakerControlGate.exit()
        }
    }

    private fun resolveRadioTarget(): SpeakerTarget.BoundResolution? {
        val target = SpeakerTarget.resolveBound(applicationContext)
        if (target == null) {
            fail("No WAM speaker found on the active Wi-Fi endpoint.", retryable = wifiRecovery)
        }
        return target
    }

    private fun radioClientUuid(): String {
        val preferences = getSharedPreferences(RendererService.PREFS, MODE_PRIVATE)
        return preferences.getString(KEY_CLIENT_UUID, null)
            ?: SamsungWamChannel.newClientUuid().also {
                preferences.edit().putString(KEY_CLIENT_UUID, it).apply()
            }
    }

    private fun prepareStation(alias: String, tuneInId: String?): PreparedStation? {
        val selected = radioStationToPlay(alias, tuneInId, RadioStationStore(this).all()) ?: run {
            fail("Radio station '$alias' is no longer saved.")
            return null
        }
        val canonicalSources = TuneInResolver.candidateUrls(this, selected)
        if (canonicalSources.isEmpty()) {
            val catalogueOnly = selected.urls.isEmpty() && selected.tuneInId != null
            fail(
                "TuneIn has no directly playable stream for ${selected.alias}.",
                retryable = wifiRecovery && catalogueOnly,
            )
            return null
        }
        val sources = RadioFallbackStore(this).ordered(selected.alias, canonicalSources)
        return PreparedStation(selected, sources, canonicalSources)
    }

    private fun releaseRendererForRadioStart(): Boolean = try {
        releaseRenderer()
        true
    } catch (error: IllegalStateException) {
        fail(
            "Could not release renderer: ${error.message ?: error.javaClass.simpleName}",
            retryable = wifiRecovery,
        )
        false
    }

    private fun releaseRenderer() {
        if (!RendererService.busy) return
        startService(
            Intent(this, RendererService::class.java).apply {
                action = RendererService.ACTION_STOP
            },
        )
        val deadline = SystemClock.elapsedRealtime() + RENDERER_STOP_TIMEOUT_MS
        while (RendererService.busy && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
        }
        check(!RendererService.busy) { "Renderer did not release the WAM control channel" }
    }

    private fun onWifiChanged() = execute { reconcileWifiEndpoint() }

    private fun reconcileWifiEndpoint() {
        val endpoints = WifiLan.endpoints(this)
        if (!running) {
            if (wifiRecovery && desiredStation != null) {
                if (endpoints.isEmpty()) waitForWifi() else attemptWifiRecovery()
            }
            return
        }
        val activeProxy = proxy ?: return
        val bound = WifiLan.Endpoint(activeProxy.networkHandle, activeProxy.localAddress.hostAddress.orEmpty())
        when (WifiLan.endpointChange(bound, endpoints)) {
            WifiLan.EndpointChange.STABLE,
            WifiLan.EndpointChange.UNBOUND,
            -> return
            WifiLan.EndpointChange.LOST -> beginWifiRecovery(WIFI_WAITING)
            WifiLan.EndpointChange.MOVED -> beginWifiRecovery(WIFI_RECONNECTING)
        }
    }

    private fun beginWifiRecovery(message: String) {
        if (desiredStation == null) {
            station?.let { desiredStation = requestForStation(it) }
        }
        if (desiredStation == null) return
        if (wifiRecoveryControls == null) {
            wifiRecoveryControls = RecoveryControls(targetVolume, muted, paused)
        }
        if (!wifiRecovery) wifiRetryAttempt = 0
        wifiRecovery = true
        starting = true
        stopRadio(removeForeground = false, clearDesired = false)
        lastStatus = message
        publish(lastStatus)
        if (WifiLan.endpoints(this).isEmpty()) scheduleWifiRetry(waitingForNetwork = true) else attemptWifiRecovery()
    }

    private fun waitForWifi() {
        if (!wifiRecovery || desiredStation == null) return
        lastStatus = WIFI_WAITING
        publish(lastStatus)
        scheduleWifiRetry(waitingForNetwork = true)
    }

    private fun attemptWifiRecovery() {
        if (!wifiRecovery || destroyed) return
        val request = desiredStation ?: return
        if (WifiLan.endpoints(this).isEmpty()) {
            waitForWifi()
            return
        }
        lastStatus = "Wi-Fi ready · reconnecting ${request.alias}…"
        publish(lastStatus)
        startStation(request.alias, request.tuneInId)
    }

    private fun scheduleWifiRetry(waitingForNetwork: Boolean = false) {
        wifiRetry?.cancel(false)
        if (!wifiRecovery || destroyed) return
        if (!canRetryWifi(wifiRetryAttempt, waitingForNetwork)) {
            abortWifiRecovery("Wi-Fi reconnect gave up after repeated failures.")
            return
        }
        val delayMs = wifiRetryDelayMs(wifiRetryAttempt, waitingForNetwork)
        if (!waitingForNetwork) wifiRetryAttempt += 1
        wifiRetry = worker.schedule({
            if (!destroyed && wifiRecovery) attemptWifiRecovery()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun cancelWifiRecovery() {
        wifiRetry?.cancel(false)
        wifiRetry = null
        wifiRetryAttempt = 0
        wifiRecovery = false
        wifiRecoveryControls = null
        starting = false
    }

    private fun shouldRecoverFromWifiChange(): Boolean {
        val activeProxy = proxy ?: return false
        val bound = WifiLan.Endpoint(activeProxy.networkHandle, activeProxy.localAddress.hostAddress.orEmpty())
        return WifiLan.endpointChange(bound, WifiLan.endpoints(this)) != WifiLan.EndpointChange.STABLE
    }

    override fun onStreamOpened(source: Any, sourceUrl: String) = execute {
        if (destroyed || !running || source !== proxy) return@execute
        val currentStation = station
        val alias = currentStation?.alias ?: "radio"
        if (!safeVolumeApplied) {
            val activeChannel = channel ?: return@execute
            activeChannel.setVolumeRaw(audibleVolume())
            activeChannel.setMute(false)
            safeVolumeApplied = true
        }
        val sourceChanged = activeSourceUrl != sourceUrl
        activeSourceUrl = sourceUrl
        if (sourceChanged) {
            // Initial stream metadata may arrive before the first audio bytes.
            if (currentStation != null) {
                startMetadataProvider(currentStation, sourceUrl)
            } else {
                cancelMetadataProvider()
            }
        }
        val position = radioFallbackPosition(sourceUrl, canonicalSources)
        activeFallback = position
            ?.takeIf { (current, _) -> current > 1 }
            ?.let { (current, total) -> "$current/$total" }
        currentStation?.let {
            RadioFallbackStore(this).recordSuccess(it.alias, sourceUrl)
            RadioStationStore(this).recordPlayed(it)
        }
        val suffix = activeFallback?.let { " · fallback $it" }.orEmpty()
        lastStatus = when {
            paused -> "Paused $alias$suffix"
            muted -> "Muted $alias$suffix"
            else -> "Playing $alias$suffix"
        }
        publish(lastStatus)
    }

    override fun onMetadata(source: Any, metadata: RadioNowPlaying) = execute {
        if (destroyed || !running || source !== proxy) return@execute
        streamNowPlaying = metadata
        publishMetadataUpdate()
    }

    override fun onSourceFailed(source: Any, sourceUrl: String, message: String) = execute {
        if (destroyed || source !== proxy) return@execute
        // A Wi-Fi handoff is a transport failure, not evidence that this station URL is bad.
        if (shouldRecoverFromWifiChange()) return@execute
        if (activeSourceUrl == sourceUrl) {
            // Clear the departed source before the next one's metadata can arrive.
            streamNowPlaying = RadioNowPlaying()
            cancelMetadataProvider()
            publishMetadataUpdate()
        }
        station?.let { RadioFallbackStore(this).recordFailure(it.alias, sourceUrl) }
    }

    override fun onStreamClosed(source: Any) = execute {
        if (destroyed || !running || source !== proxy) return@execute
        if (shouldRecoverFromWifiChange()) {
            beginWifiRecovery(WIFI_RECONNECTING)
            return@execute
        }
        val alias = station?.alias ?: "Radio"
        lastStatus = "$alias stream ended"
        stopRadio()
        stopSelf()
    }

    override fun onProxyError(source: Any, message: String) = execute {
        if (destroyed || !running || source !== proxy) return@execute
        if (shouldRecoverFromWifiChange()) {
            beginWifiRecovery(WIFI_RECONNECTING)
            return@execute
        }
        lastStatus = "Radio error: $message"
        stopRadio()
        stopSelf()
    }

    override fun onPlaybackStarted() = execute {
        if (destroyed || !running) return@execute
        val alias = station?.alias ?: "radio"
        lastStatus = when {
            paused -> "Paused $alias"
            muted -> "Muted $alias"
            else -> "Playing $alias · confirmed" +
                activeFallback?.let { " · fallback $it" }.orEmpty()
        }
        publish(lastStatus)
    }

    override fun onReportedError(source: Any, method: String?, code: String) = execute {
        if (destroyed || !running) return@execute
        val suffix = method?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
        lastStatus = "M5 error $code$suffix"
        publish(lastStatus)
    }

    override fun onVolumeChanged(source: Any, raw: Int) {
        // VolumeLevel has no request ID. Source identity rejects retired sessions.
        // The deliberate startup SetVolume(0) may be reported after the audible
        // SetVolume(3), so keep a short one-shot guard independent of safeVolumeApplied.
        if (destroyed || source !== volumeChannel || !running) return
        execute {
            if (destroyed || source !== volumeChannel || !running) return@execute
            val now = SystemClock.elapsedRealtime()
            if (
                shouldIgnoreStartupVolumeZero(
                    raw = raw,
                    safeVolumeApplied = safeVolumeApplied,
                    ignoreUntilElapsedMs = startupZeroIgnoreUntilMs,
                    nowElapsedMs = now,
                )
            ) {
                startupZeroIgnoreUntilMs = 0L
                return@execute
            }
            if (startupZeroIgnoreUntilMs > 0L && now > startupZeroIgnoreUntilMs) {
                startupZeroIgnoreUntilMs = 0L
            }
            if (paused || muted) {
                if (raw > 0) {
                    targetVolume = raw
                    // Physical buttons and other clients may lift a silent session.
                    // Remember their intent, then immediately restore transport-safe silence.
                    channel?.setVolumeRaw(0)
                }
            } else {
                targetVolume = raw
            }
        }
    }

    override fun onSleepTimerChanged(source: Any, state: SleepTimerState) {
        if (destroyed || source !== channel) return
        execute {
            if (destroyed || source !== channel) return@execute
            SpeakerStateStore.update { it.copy(sleepTimer = state) }
        }
    }

    private fun applyAcceptedSleepTimer(seconds: Int) {
        val activeChannel = channel ?: error("Radio control channel unavailable")
        activeChannel.setSleepTimer(seconds)
        activeChannel.requestSleepTimer()
    }

    private fun runSleepTimerTask(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            SpeakerStateStore.update {
                it.copy(
                    sleepTimer = SleepTimerState(),
                    lastError = "Sleep timer: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    private fun togglePause() {
        setPaused(!paused)
    }

    private fun setPaused(value: Boolean) = SpeakerControlGate.serial {
        if (!running || paused == value) return@serial
        val activeChannel = channel ?: return@serial
        val alias = station?.alias ?: "Radio"
        paused = value
        if (safeVolumeApplied) activeChannel.setVolumeRaw(audibleVolume())
        lastStatus = if (paused) "Paused $alias" else "Resuming $alias…"
        publish(lastStatus)
    }

    private fun toggleMute() = SpeakerControlGate.serial {
        if (!running) return@serial
        val activeChannel = channel ?: return@serial
        muted = !muted
        if (safeVolumeApplied) activeChannel.setVolumeRaw(audibleVolume())
        lastStatus = "${station?.alias ?: "Radio"} · ${if (muted) "muted" else "unmuted"}"
        publish(lastStatus)
    }

    private fun changeVolume(delta: Int) = SpeakerControlGate.serial {
        if (!running) return@serial
        val activeChannel = channel ?: return@serial
        targetVolume = (targetVolume + delta)
            .coerceIn(SamsungWamChannel.MIN_VOLUME_STEP, SamsungWamChannel.MAX_VOLUME_STEP)
        if (safeVolumeApplied) activeChannel.setVolumeRaw(audibleVolume())
        lastStatus = "${station?.alias ?: "Radio"} · volume $targetVolume/30"
        publish(lastStatus)
    }

    private fun audibleVolume(): Int = if (paused || muted) 0 else targetVolume

    private fun stopRadio(
        removeForeground: Boolean = true,
        clearDesired: Boolean = true,
    ) = SpeakerControlGate.serial {
        stopping = true
        try {
            if (channel != null) {
                runCatching { channel?.pause() }
            }
            safeVolumeApplied = false
            startupZeroIgnoreUntilMs = 0L
            targetVolume = SAFE_START_VOLUME
            muted = false
            paused = false
            volumeChannel = null
            activeSourceUrl = null
            activeFallback = null
            streamNowPlaying = RadioNowPlaying()
            artworkRequestUrl = null
            cancelMetadataProvider()
            canonicalSources = emptyList()
            runCatching { channel?.close() }
            channel = null
            runCatching { proxy?.close() }
            proxy = null
            station = null
            if (clearDesired) desiredStation = null
            speakerIp = ""
            running = false
            publishRuntimeState(if (active) lastStatus else "Stopped")
            WamBridgeWidget.updateAll(applicationContext)
            if (removeForeground) stopForeground(STOP_FOREGROUND_REMOVE)
        } finally {
            stopping = false
        }
    }

    private fun fail(message: String, retryable: Boolean = false) {
        if (wifiRecovery && desiredStation != null && retryable) {
            lastStatus = "Wi-Fi reconnect failed: $message"
            stopRadio(removeForeground = false, clearDesired = false)
            publish(lastStatus)
            scheduleWifiRetry()
            return
        }
        if (wifiRecovery) cancelWifiRecovery()
        lastStatus = message
        publish(message)
        stopRadio()
        stopSelf()
    }

    private fun abortWifiRecovery(message: String) {
        cancelWifiRecovery()
        lastStatus = message
        publish(message)
        stopRadio()
        stopSelf()
    }

    private fun requestForStation(value: MobileRadioStation): StationRequest =
        StationRequest(value.alias, value.tuneInId.takeIf { value.urls.isEmpty() })

    private fun execute(action: () -> Unit) {
        if (destroyed) return
        try {
            worker.execute {
                if (!destroyed) action()
            }
        } catch (_: RejectedExecutionException) {
            // Service teardown won the race.
        }
    }

    private fun promoteToForeground(message: String) {
        lastStatus = message
        startForeground(NOTIFICATION_ID, buildNotification(message))
    }

    private fun publishRuntimeState(message: String) {
        val nowPlaying = effectiveNowPlaying()
        SpeakerStateStore.update {
            speakerSnapshotForRadio(
                starting = starting,
                running = running,
                recovering = wifiRecovery,
                paused = paused,
                muted = muted,
                volume = targetVolume,
                stationAlias = station?.alias,
                metadata = nowPlaying.title,
                artworkUrl = nowPlaying.artworkUrl,
                source = activeSourceUrl,
                fallback = activeFallback,
                status = message,
                current = it,
            )
        }
        mediaSession.update(
            state = radioMediaState(
                starting = starting || (running && !safeVolumeApplied),
                running = running && safeVolumeApplied,
                recovering = wifiRecovery,
                paused = paused,
            ),
            title = nowPlaying.title ?: station?.alias ?: desiredStation?.alias,
            source = if (nowPlaying.title.isNullOrBlank()) {
                "Samsung M5"
            } else {
                station?.alias ?: desiredStation?.alias ?: "Samsung M5"
            },
            artworkUrl = nowPlaying.artworkUrl,
            artwork = ArtworkLoader.cached(nowPlaying.artworkUrl),
        )
    }

    private fun effectiveNowPlaying(): RadioNowPlaying = RadioNowPlaying(
        title = providerNowPlaying.title ?: streamNowPlaying.title,
        artworkUrl = providerNowPlaying.artworkUrl
            ?: streamNowPlaying.artworkUrl
            ?: station?.let(::radioStationArtworkUrl)
            ?: tuneInArtworkUrl(desiredStation?.tuneInId),
    )

    private fun publishMetadataUpdate() {
        publish(lastStatus)
    }

    private fun startMetadataProvider(selected: MobileRadioStation, sourceUrl: String) {
        cancelMetadataProvider()
        val openedStation = selected.copy(urls = listOf(sourceUrl))
        if (hasRadioParadiseMetadata(openedStation) || isTravnyRadioStream(sourceUrl)) {
            scheduleMetadataProvider(selected.alias, sourceUrl, 0L)
        }
    }

    private fun scheduleMetadataProvider(alias: String, sourceUrl: String, delayMs: Long) {
        if (destroyed) return
        val generation = metadataGeneration
        metadataRefresh?.cancel(false)
        metadataRefresh = metadataWorker.schedule(
            {
                val result = runCatching {
                    when {
                        isTravnyRadioStream(sourceUrl) ->
                            fetchTravnyRadioNowPlaying(applicationContext)
                        hasRadioParadiseMetadata(MobileRadioStation(alias, listOf(sourceUrl))) ->
                            fetchRadioParadiseNowPlaying(applicationContext)
                        else -> null
                    }
                }
                val poll = result.getOrNull()
                execute {
                    if (
                        destroyed ||
                        !running ||
                        !metadataPollMatchesSession(
                            alias, station?.alias, sourceUrl, activeSourceUrl,
                            generation, metadataGeneration,
                        )
                    ) {
                        return@execute
                    }
                    if (poll != null) {
                        providerNowPlaying = poll.nowPlaying
                        publishMetadataUpdate()
                        scheduleMetadataProvider(alias, sourceUrl, poll.refreshAfterMs)
                    } else {
                        scheduleMetadataProvider(alias, sourceUrl, METADATA_RETRY_MS)
                    }
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun cancelMetadataProvider() {
        metadataGeneration++
        metadataRefresh?.cancel(false)
        metadataRefresh = null
        providerNowPlaying = RadioNowPlaying()
    }

    private fun publish(message: String) {
        publishRuntimeState(message)
        startForeground(NOTIFICATION_ID, buildNotification(message))
        WamBridgeWidget.updateAll(applicationContext)
        requestArtworkIfNeeded()
    }

    private fun requestArtworkIfNeeded() {
        val url = effectiveNowPlaying().artworkUrl
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        if (ArtworkLoader.cached(url) != null || artworkRequestUrl == url) return

        artworkRequestUrl = url
        ArtworkLoader.prefetch(applicationContext, url) { bitmap ->
            execute {
                if (artworkRequestUrl == url) artworkRequestUrl = null
                if (
                    destroyed ||
                    bitmap == null ||
                    effectiveNowPlaying().artworkUrl != url
                ) {
                    return@execute
                }
                publishRuntimeState(lastStatus)
                startForeground(NOTIFICATION_ID, buildNotification(lastStatus))
                WamBridgeWidget.updateAll(applicationContext)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WAM Bridge radio",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            31,
            MainNavigation.intent(this, MainDestination.RADIO),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun action(requestCode: Int, action: String): PendingIntent = PendingIntent.getService(
            this,
            requestCode,
            Intent(this, RadioService::class.java).apply { this.action = action },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val current = effectiveNowPlaying()
        val nowPlaying = current.title?.takeIf(String::isNotBlank)
        val stationName = station?.alias ?: desiredStation?.alias
        val artwork = ArtworkLoader.cached(current.artworkUrl)
        return builder
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setLargeIcon(artwork)
            .setContentTitle(nowPlaying ?: stationName?.let { "WAM Bridge · $it" } ?: "WAM Bridge · Radio")
            .setContentText(if (nowPlaying != null) stationName ?: message else message)
            .setContentIntent(openIntent)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (paused) "Resume" else "Pause",
                    action(32, ACTION_TOGGLE_PAUSE),
                ).build(),
            )
            .addAction(Notification.Action.Builder(null, "−", action(33, ACTION_VOLUME_DOWN)).build())
            .addAction(Notification.Action.Builder(null, "+", action(34, ACTION_VOLUME_UP)).build())
            .addAction(Notification.Action.Builder(null, "Mute", action(35, ACTION_MUTE)).build())
            .addAction(Notification.Action.Builder(null, "Stop", action(36, ACTION_STOP)).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 3, 4),
            )
            .build()
    }

    companion object {
        const val ACTION_PLAY = "trvny.wambridge.mobile.RADIO_PLAY"
        const val ACTION_STOP = "trvny.wambridge.mobile.RADIO_STOP"
        const val ACTION_TOGGLE_PAUSE = "trvny.wambridge.mobile.RADIO_TOGGLE_PAUSE"
        const val ACTION_PAUSE = "trvny.wambridge.mobile.RADIO_PAUSE"
        const val ACTION_RESUME = "trvny.wambridge.mobile.RADIO_RESUME"
        const val ACTION_MUTE = "trvny.wambridge.mobile.RADIO_MUTE"
        const val ACTION_VOLUME_DOWN = "trvny.wambridge.mobile.RADIO_VOLUME_DOWN"
        const val ACTION_VOLUME_UP = "trvny.wambridge.mobile.RADIO_VOLUME_UP"
        const val ACTION_SET_SLEEP_TIMER = "trvny.wambridge.mobile.RADIO_SET_SLEEP_TIMER"
        const val ACTION_GET_SLEEP_TIMER = "trvny.wambridge.mobile.RADIO_GET_SLEEP_TIMER"
        const val EXTRA_SLEEP_TIMER_SECONDS = "sleep_timer_seconds"
        const val EXTRA_ALIAS = "station_alias"

        /**
         * Play a station that is not saved, straight from its TuneIn id - what the
         * speaker's own catalogue hands out as `mediaid`. Set alongside
         * [EXTRA_ALIAS], which is then only the name to show.
         */
        const val EXTRA_TUNEIN_ID = "station_tunein_id"

        private const val KEY_CLIENT_UUID = "radio_client_uuid"
        private const val CHANNEL_ID = "wambridge-radio"
        private const val NOTIFICATION_ID = 5102
        private const val SAFE_START_VOLUME = 3
        private const val STARTUP_ZERO_ECHO_WINDOW_MS = 5_000L
        private const val RENDERER_STOP_TIMEOUT_MS = 2_500L
        private const val TEARDOWN_TIMEOUT_MS = 1_500L
        private const val WIFI_FALLBACK_MS = 5_000L
        private const val WIFI_OFFLINE_POLL_MS = 5_000L
        private const val WIFI_RETRY_BASE_MS = 2_500L
        private const val WIFI_RETRY_MAX_MS = 60_000L
        private const val MAX_WIFI_RETRY_ATTEMPTS = 6
        private const val WIFI_RECONNECTING = "Wi-Fi changed · reconnecting radio…"
        private const val WIFI_WAITING = "Wi-Fi unavailable · waiting…"
        internal fun canRetryWifi(attempt: Int, waitingForNetwork: Boolean): Boolean =
            waitingForNetwork || attempt < MAX_WIFI_RETRY_ATTEMPTS

        internal fun wifiRetryDelayMs(attempt: Int, waitingForNetwork: Boolean): Long =
            if (waitingForNetwork) {
                WIFI_OFFLINE_POLL_MS
            } else {
                (WIFI_RETRY_BASE_MS shl attempt.coerceAtMost(5)).coerceAtMost(WIFI_RETRY_MAX_MS)
            }

        private const val WORKER_THREAD_NAME = "wam-mobile-radio"
        private const val METADATA_THREAD_NAME = "wam-mobile-radio-metadata"
        private const val METADATA_RETRY_MS = 30_000L

        @Volatile var starting = false
            private set
        @Volatile var running = false
            private set
        @Volatile private var wifiRecovery = false
        @Volatile private var stopping = false
        val acceptsSleepTimerCommands: Boolean
            get() = running && !starting && !wifiRecovery && !stopping
        val active: Boolean
            get() = radioOwnerActive(starting, running, wifiRecovery)
        @Volatile var paused = false
            private set
        @Volatile var lastStatus = "Stopped"
            private set

        /** Replaces the previous outcome before a requested start reaches the service. */
        fun announceStart(alias: String) {
            lastStatus = "Starting $alias…"
        }
    }
}
