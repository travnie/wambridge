package io.github.trvny.wambridge.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RendererService : Service(), RendererCallbacks, SamsungWamChannel.Listener {
    enum class Phase { STOPPED, STARTING, RUNNING, STOPPING }

    @Volatile private var renderer: UpnpRenderer? = null
    private val diagnosticSourceLock = Any()
    private var wamChannel: SamsungWamChannel? = null
        set(value) {
            val changed = (field == null) != (value == null)
            field = value
            holdsSpeaker = value != null
            // The app's volume buttons follow this, and not every release publishes a status.
            if (changed) notifyStatusObservers()
        }
    private var rendererState: RendererState? = null
        set(value) {
            field = value
            liveState = value
        }
    private var speakerIp: String = ""
    private var clientUuid: String = ""
    private var ownsPlayback = false
    private var safeVolumeApplied = false

    /** Raw step this renderer session last played at; null until it has played. */
    private var playedStep: Int? = null
    private var startBase = SAFE_START_VOLUME
    private val channelLock = Any()
    private val idleLock = Any()
    private var idleRelease: ScheduledFuture<*>? = null
    private var timerReplyRelease: ScheduledFuture<*>? = null
    private var wifiWatcher: AutoCloseable? = null
    private var wifiFallback: ScheduledFuture<*>? = null
    private val startPending = AtomicBoolean(false)
    private val desiredRunning = AtomicBoolean(false)
    private var releaseTimerChannelAfterReply = false
    private val commandGeneration = AtomicInteger(0)
    @Volatile private var latestStartId = 0
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, WORKER_THREAD_NAME).apply { isDaemon = true }
    }
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "wam-mobile-idle-release").apply { isDaemon = true }
    }

    @Volatile
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        ExtendedRelayDiagnostics.timeline.setEnabled(
            getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(ExtendedRelayDiagnostics.PREF, true),
        )
        createNotificationChannel()
        wifiWatcher = runCatching { WifiLan.watch(this, ::onWifiChanged) }.getOrElse { error ->
            Log.w(TAG, "Wi-Fi callback unavailable; using polling fallback", error)
            wifiFallback = idleScheduler.scheduleWithFixedDelay(
                { onWifiChanged() }, WIFI_FALLBACK_SECONDS, WIFI_FALLBACK_SECONDS, TimeUnit.SECONDS,
            )
            null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                latestStartId = startId
                if (desiredRunning.getAndSet(false)) commandGeneration.incrementAndGet()
                if (phase != Phase.STOPPED) {
                    lastStatus = "Stopping renderer…"
                    setPhase(Phase.STOPPING)
                    publish(lastStatus)
                }
                worker.execute {
                    if (!desiredRunning.get()) {
                        stopRenderer()
                        if (!desiredRunning.get()) stopSelfResult(startId)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_SET_SLEEP_TIMER -> {
                val requestId = intent?.getLongExtra(
                    SleepTimerOwnerRequests.EXTRA_REQUEST_ID,
                    0L,
                ) ?: 0L
                val seconds = intent?.getIntExtra(EXTRA_SLEEP_TIMER_SECONDS, -1) ?: -1
                val command = runCatching { sleepTimerCommand(seconds) }.getOrElse {
                    SleepTimerOwnerRequests.complete(requestId, false)
                    lastStatus = "Invalid sleep timer."
                    publish(lastStatus)
                    return START_NOT_STICKY
                }
                if (phase != Phase.RUNNING || destroyed) {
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
                val requestId = intent?.getLongExtra(
                    SleepTimerOwnerRequests.EXTRA_REQUEST_ID,
                    0L,
                ) ?: 0L
                if (phase != Phase.RUNNING || destroyed) {
                    SleepTimerOwnerRequests.complete(requestId, false)
                    return START_NOT_STICKY
                }
                val accepted = try {
                    worker.execute {
                        if (!destroyed) {
                            runSleepTimerTask { requestSleepTimerFromOwner() }
                        }
                    }
                    true
                } catch (_: RejectedExecutionException) {
                    false
                }
                SleepTimerOwnerRequests.complete(requestId, accepted)
                return START_NOT_STICKY
            }

            ACTION_START -> {
                latestStartId = startId
                if (!desiredRunning.getAndSet(true)) commandGeneration.incrementAndGet()
                promoteToForeground("Starting...")
                if (running) {
                    publish(lastStatus)
                } else {
                    setPhase(Phase.STARTING)
                    enqueueStart()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        desiredRunning.set(false)
        commandGeneration.incrementAndGet()
        startPending.set(false)
        setPhase(Phase.STOPPING)
        cancelIdleRelease()
        runCatching { wifiWatcher?.close() }
        wifiWatcher = null
        wifiFallback?.cancel(false)
        wifiFallback = null

        try {
            worker.submit { stopRenderer() }.get(DESTROY_RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // Best effort. The worker is stopped below even if teardown times out.
        }

        idleScheduler.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun enqueueStart() {
        if (destroyed || !desiredRunning.get() || running) return
        if (!startPending.compareAndSet(false, true)) return
        val generation = commandGeneration.get()
        val startId = latestStartId
        worker.execute {
            try {
                if (shouldKeepStarting(generation)) startRenderer(generation, startId)
            } finally {
                startPending.set(false)
                if (desiredRunning.get() && !running && !destroyed && WifiLan.addresses(this).isNotEmpty()) {
                    enqueueStart()
                } else if (!desiredRunning.get() && !running) {
                    stopSelfResult(startId)
                }
            }
        }
    }

    private fun startRenderer(generation: Int, startId: Int) {
        if (!shouldKeepStarting(generation)) return

        releaseRadio()
        if (!shouldKeepStarting(generation)) return

        SpeakerControlGate.enter()
        try {
        val preferences = getSharedPreferences(PREFS, MODE_PRIVATE)
        lastStatus = "Finding WAM speaker on Wi-Fi…"
        publish(lastStatus)
        val boundTarget = SpeakerTarget.resolveBound(
            context = applicationContext,
            shouldContinue = { shouldKeepStarting(generation) },
            onStage = { stage ->
                SpeakerStateStore.update {
                    it.copy(
                        discovery = stage,
                        status = discoveryStatus(stage),
                        lastError = null,
                    )
                }
            },
        )
        if (!shouldKeepStarting(generation)) return
        if (boundTarget == null) {
            if (WifiLan.addresses(this).isEmpty()) {
                lastStatus = "Waiting for Wi-Fi…"
                publish(lastStatus)
                return
            }
            lastStatus = "No WAM speaker found on Wi-Fi."
            publish(lastStatus)
            SpeakerStateStore.update {
                it.copy(
                    discovery = SpeakerDiscoveryStage.FAILED,
                    status = "M5 not found",
                    lastError = lastStatus,
                )
            }
            failCurrentStart(generation, startId)
            return
        }
        val target = boundTarget.ip

        val currentRenderer = renderer
        if (currentRenderer != null && speakerIp == target &&
            currentRenderer.wifiTarget.endpoint == boundTarget.wifi.endpoint
        ) {
            lastStatus = "Ready · ${currentRenderer.localAddress.hostAddress}:${currentRenderer.port} → $speakerIp · speaker released"
            setPhase(Phase.RUNNING)
            publish(lastStatus)
            return
        }
        stopRenderer(removeForeground = false, updatePhase = false)

        speakerIp = target
        clientUuid = preferences.getString(KEY_CLIENT_UUID, null)
            ?: SamsungWamChannel.newClientUuid().also {
                preferences.edit().putString(KEY_CLIENT_UUID, it).apply()
            }
        val rendererUdn = preferences.getString(KEY_RENDERER_UDN, null)
            ?: SamsungWamChannel.newClientUuid().also {
                preferences.edit().putString(KEY_RENDERER_UDN, it).apply()
            }

        var activeRenderer: UpnpRenderer? = null
        try {
            val state = RendererState(rendererUdn)
            activeRenderer = UpnpRenderer(this, state, this, target, boundTarget.wifi)
            activeRenderer.start()
            if (!shouldKeepStarting(generation)) return

            val startedRenderer = activeRenderer ?: error("Renderer did not start")
            rendererState = state
            synchronized(diagnosticSourceLock) { renderer = startedRenderer }
            activeRenderer = null

            ownsPlayback = false
            safeVolumeApplied = false
            playedStep = null
            startBase = SAFE_START_VOLUME
            lastStatus = "Ready · ${startedRenderer.localAddress.hostAddress}:${startedRenderer.port} → $speakerIp · speaker released"
            setPhase(Phase.RUNNING)
            publish(lastStatus)
        } catch (error: Exception) {
            if (shouldKeepStarting(generation)) {
                if (!WifiLan.isCurrentPreferred(applicationContext, boundTarget.wifi)) {
                    if (WifiLan.endpoints(this).isEmpty()) {
                        waitForWifi()
                    } else {
                        lastStatus = "Wi-Fi changed · rebuilding renderer…"
                        setPhase(Phase.STARTING)
                        publish(lastStatus)
                    }
                } else {
                    lastStatus = "Could not start adapter: ${error.message ?: error.javaClass.simpleName}"
                    failCurrentStart(generation, startId)
                }
            }
        } finally {
            try {
                activeRenderer?.close()
            } catch (_: Exception) {
                // Best effort while abandoning a partially started renderer.
            }
        }
        } finally {
            SpeakerControlGate.exit()
        }
    }

    private fun onWifiChanged() {
        if (destroyed || !desiredRunning.get()) return
        try {
            worker.execute {
                if (!destroyed && desiredRunning.get()) reconcileWifiEndpoint()
            }
        } catch (_: RejectedExecutionException) {
            // Service teardown won the race.
        }
    }

    private fun reconcileWifiEndpoint() {
        val endpoints = WifiLan.endpoints(this)
        val activeRenderer = renderer
        val bound = activeRenderer?.localAddress?.hostAddress?.let {
            WifiLan.Endpoint(activeRenderer.networkHandle, it)
        }
        when (WifiLan.endpointChange(bound, endpoints)) {
            WifiLan.EndpointChange.STABLE -> return
            WifiLan.EndpointChange.UNBOUND -> {
                if (endpoints.isEmpty() || phase != Phase.STARTING) return
                lastStatus = "Wi-Fi ready · rebuilding renderer…"
                publish(lastStatus)
                enqueueStart()
            }
            WifiLan.EndpointChange.LOST -> waitForWifi()
            WifiLan.EndpointChange.MOVED -> rebuildForWifiChange()
        }
    }

    private fun waitForWifi() {
        stopRenderer(removeForeground = false, updatePhase = false)
        lastStatus = "Wi-Fi unavailable · waiting…"
        setPhase(Phase.STARTING)
        publish(lastStatus)
    }

    private fun rebuildForWifiChange() {
        stopRenderer(removeForeground = false, updatePhase = false)
        lastStatus = "Wi-Fi changed · rebuilding renderer…"
        setPhase(Phase.STARTING)
        publish(lastStatus)
        enqueueStart()
    }

    private fun shouldKeepStarting(generation: Int): Boolean =
        !destroyed && desiredRunning.get() && commandGeneration.get() == generation &&
            !Thread.currentThread().isInterrupted

    private fun failCurrentStart(generation: Int, startId: Int) {
        if (commandGeneration.get() == generation) desiredRunning.set(false)
        stopRenderer()
        stopSelfResult(startId)
    }

    private fun releaseRadio() {
        if (!RadioService.active) return
        startService(
            Intent(this, RadioService::class.java).apply {
                action = RadioService.ACTION_STOP
            },
        )
        val deadline = SystemClock.elapsedRealtime() + RADIO_STOP_TIMEOUT_MS
        while (RadioService.active && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
        }
        check(!RadioService.active) { "Radio did not release the WAM control channel" }
    }

    private fun ensureChannel(): SamsungWamChannel = synchronized(channelLock) {
        wamChannel?.let { return it }
        check(speakerIp.isNotBlank()) { "Speaker is not configured" }
        check(clientUuid.isNotBlank()) { "Client UUID is not configured" }
        val wifi = renderer?.wifiTarget ?: error("Renderer Wi-Fi endpoint is not configured")
        SamsungWamChannel(applicationContext, speakerIp, clientUuid, this, wifi).also {
            it.connect()
            wamChannel = it
        }
    }

    private fun closeWamChannel() {
        cancelTimerChannelRelease()
        synchronized(channelLock) {
            releaseTimerChannelAfterReply = false
            try {
                wamChannel?.close()
            } catch (_: Exception) {
                // Best effort while releasing the speaker.
            }
            wamChannel = null
        }
    }

    private fun applyAcceptedSleepTimer(seconds: Int) {
        val activeChannel = wamChannel ?: run {
            releaseTimerChannelAfterReply = !ownsPlayback
            ensureChannel()
        }
        try {
            activeChannel.setSleepTimer(seconds)
            activeChannel.requestSleepTimer()
            if (releaseTimerChannelAfterReply) {
                scheduleTimerChannelRelease(activeChannel)
            }
        } catch (error: Exception) {
            if (
                releaseTimerChannelAfterReply &&
                wamChannel === activeChannel &&
                !ownsPlayback
            ) {
                closeWamChannel()
            }
            throw error
        }
    }

    private fun requestSleepTimerFromOwner() {
        val activeChannel = wamChannel ?: run {
            releaseTimerChannelAfterReply = !ownsPlayback
            ensureChannel()
        }
        try {
            activeChannel.requestSleepTimer()
            if (releaseTimerChannelAfterReply) {
                scheduleTimerChannelRelease(activeChannel)
            }
        } catch (error: Exception) {
            if (
                releaseTimerChannelAfterReply &&
                wamChannel === activeChannel &&
                !ownsPlayback
            ) {
                closeWamChannel()
            }
            throw error
        }
    }

    private fun runSleepTimerTask(action: () -> Unit) {
        try {
            SpeakerControlGate.serial(action)
        } catch (error: Exception) {
            SpeakerStateStore.update {
                it.copy(
                    sleepTimer = SleepTimerState(),
                    lastError = "Sleep timer: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    private fun scheduleTimerChannelRelease(activeChannel: SamsungWamChannel) {
        cancelTimerChannelRelease()
        timerReplyRelease = idleScheduler.schedule({
            try {
                worker.execute {
                    synchronized(channelLock) {
                        val shouldClose =
                            releaseTimerChannelAfterReply &&
                                wamChannel === activeChannel &&
                                !ownsPlayback
                        releaseTimerChannelAfterReply = false
                        timerReplyRelease = null
                        if (shouldClose) {
                            try {
                                activeChannel.close()
                            } catch (_: Exception) {
                                // Best effort after an unanswered timer readback.
                            }
                            if (wamChannel === activeChannel) wamChannel = null
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                // Service teardown won the race.
            }
        }, TIMER_REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelTimerChannelRelease() {
        timerReplyRelease?.cancel(false)
        timerReplyRelease = null
    }

    private fun cancelIdleRelease() {
        synchronized(idleLock) {
            idleRelease?.cancel(false)
            idleRelease = null
        }
    }

    private fun scheduleIdleRelease() {
        if (destroyed) return
        synchronized(idleLock) {
            if (destroyed) return
            idleRelease?.cancel(false)
            idleRelease = idleScheduler.schedule({
                try {
                    worker.execute {
                        if (destroyed || !ownsPlayback) return@execute
                        SpeakerControlGate.serial {
                            // A replaced stream can report closed after its successor reported
                            // open, arming this behind the cancel. The successor's own close arms
                            // it again. Checked after acquiring the gate: a stream can open while
                            // this task waits for it.
                            if (renderer?.hasActiveStream == true) {
                                ExtendedRelayDiagnostics.timeline.record("Idle release skipped: stream active")
                                return@serial
                            }
                            ExtendedRelayDiagnostics.timeline.record("Idle release")
                            try {
                                wamChannel?.pause()
                            } catch (_: Exception) {
                                // Closing the channel still prevents the adapter from holding resources.
                            } finally {
                                endPlayback()
                                closeWamChannel()
                                rendererState?.transportState = "STOPPED"
                                publish("Stream ended · speaker released")
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    // Service teardown won the race.
                }
            }, STREAM_RELEASE_GRACE_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun endPlayback() {
        // A volume asked for while it played is on the speaker already; only newer ones bear on a
        // start. Mute stays held: SetUrlPlayback clears it on the speaker.
        if (safeVolumeApplied) rendererState?.requestedVolumePercent = null
        ownsPlayback = false
        safeVolumeApplied = false
    }

    /** SetVolume clears mute on the M5, so a held mute has to follow it. */
    private fun applyVolume(channel: SamsungWamChannel, step: Int, muted: Boolean) {
        if (muted) channel.setVolumeMuted(step, MUTE_AFTER_VOLUME_TIMEOUT_MS) else channel.setVolumeRaw(step)
    }

    /** Short wait: Play allows only a few seconds for the whole start. */
    private fun readLevelBeforeStart(channel: SamsungWamChannel): Int? = runCatching {
        requireNotNull(channel.readVolume(START_READ_TIMEOUT_MS)) { "No reply to GetVolume" }
    }.onFailure { Log.w(TAG, "Could not read the speaker level before starting", it) }
        .getOrNull()

    private fun stopRenderer(
        removeForeground: Boolean = true,
        updatePhase: Boolean = true,
    ) = SpeakerControlGate.serial {
        if (updatePhase && phase != Phase.STOPPED) setPhase(Phase.STOPPING)
        cancelIdleRelease()
        rendererState?.transportState = "STOPPED"
        if (ownsPlayback) {
            try {
                wamChannel?.pause()
            } catch (_: Exception) {
                // Best effort: teardown must not keep the foreground service alive.
            }
        }
        ownsPlayback = false
        safeVolumeApplied = false
        closeWamChannel()
        try {
            renderer?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        synchronized(diagnosticSourceLock) { renderer = null }
        rendererState = null
        if (updatePhase) {
            lastStatus = "Stopped"
            setPhase(Phase.STOPPED)
        }
        speakerIp = ""
        clientUuid = ""
        if (removeForeground) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun runOnWorker(action: () -> Unit) {
        if (destroyed) return
        if (Thread.currentThread().name == WORKER_THREAD_NAME) {
            SpeakerControlGate.serial(action)
            return
        }

        try {
            worker.submit {
                if (!destroyed) SpeakerControlGate.serial(action)
            }.get(CONTROL_ACTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            throw IllegalStateException("Adapter control action failed", error)
        }
    }

    private fun dispatchWamEvent(action: () -> Unit) {
        if (destroyed) return
        try {
            worker.execute {
                if (!destroyed) action()
            }
        } catch (_: RejectedExecutionException) {
            // Service teardown won the race.
        }
    }

    override fun onPlay(rendererStreamUrl: String) = runOnWorker {
        diagnosticHistory.begin(speakerIp)
        cancelIdleRelease()
        val channel = ensureChannel()
        // Choose the start level right before the speaker is silenced below. A start that has not
        // opened its stream yet already left it silent, so that one keeps the base it chose.
        val played = playedStep
        if (played != null && !(ownsPlayback && !safeVolumeApplied)) {
            startBase = RendererVolume.resumeBase(readLevelBeforeStart(channel), played, SAFE_START_VOLUME)
            // A request made during the playback being replaced is on the speaker already.
            if (safeVolumeApplied) rendererState?.requestedVolumePercent = null
        }

        // Old WAM firmware may jump volume while switching into URL playback.
        // Keep it silent through SetUrlPlayback and only lift to the bounded
        // start step after the speaker has actually requested the proxy stream.
        channel.setVolumeRaw(0)
        safeVolumeApplied = false
        ownsPlayback = true
        try {
            channel.offerStream(rendererStreamUrl)
        } catch (error: Exception) {
            ownsPlayback = false
            closeWamChannel()
            throw error
        }

        rendererState?.transportState = "TRANSITIONING"
        publish("Starting playback…")
    }

    override fun onStreamOpened() = runOnWorker {
        cancelIdleRelease()
        if (ownsPlayback && !safeVolumeApplied) {
            val channel = ensureChannel()
            val state = rendererState
            val step = RendererVolume.startStep(state?.requestedVolumePercent, startBase)
            applyVolume(channel, step, state?.requestedMute == true)
            playedStep = step
            // Report what the speaker got, not what the controller asked for before the start.
            state?.volumePercent = RendererVolume.percent(step)
            safeVolumeApplied = true
        }
        if (ownsPlayback) {
            rendererState?.transportState = "PLAYING"
            publish("Streaming player → M5")
        }
    }

    override fun onStreamDiagnostic(source: Any, message: String) {
        synchronized(diagnosticSourceLock) {
            if (renderer !== source) return@synchronized
            diagnosticHistory.recordRelay((source as UpnpRenderer).speakerIp, message)
        }
    }

    override fun onStreamClosed() {
        if (destroyed) return
        runOnWorker {
            if (ownsPlayback) scheduleIdleRelease()
        }
    }

    override fun onPause() = runOnWorker {
        cancelIdleRelease()
        if (ownsPlayback) {
            try {
                wamChannel?.pause()
            } finally {
                endPlayback()
                closeWamChannel()
            }
        } else {
            closeWamChannel()
        }
        rendererState?.transportState = "PAUSED_PLAYBACK"
        publish("Paused · speaker released")
    }

    override fun onStop() = runOnWorker {
        cancelIdleRelease()
        if (ownsPlayback) {
            try {
                wamChannel?.pause()
            } finally {
                endPlayback()
                closeWamChannel()
            }
        } else {
            closeWamChannel()
        }
        rendererState?.transportState = "STOPPED"
        publish("Stopped · speaker released")
    }

    override fun onVolume(percent: Int) = runOnWorker {
        val normalized = percent.coerceIn(0, 100)
        if (ownsPlayback && safeVolumeApplied) {
            val step = RendererVolume.rawStep(normalized)
            applyVolume(ensureChannel(), step, rendererState?.requestedMute == true)
            playedStep = step
        }
        rendererState?.requestedVolumePercent = normalized
        rendererState?.volumePercent = normalized
    }

    override fun onMute(muted: Boolean) = runOnWorker {
        if (ownsPlayback && safeVolumeApplied) {
            ensureChannel().setMute(muted)
        }
        rendererState?.requestedMute = muted
        rendererState?.muted = muted
    }

    override fun onPlaybackStarted() = dispatchWamEvent {
        if (!ownsPlayback) return@dispatchWamEvent
        rendererState?.transportState = "PLAYING"
        publish("Streaming player → M5 · confirmed")
    }

    override fun onPlaybackEvent(source: Any, method: String) {
        if (!ExtendedRelayDiagnostics.timeline.enabled) return
        synchronized(channelLock) {
            if (source === wamChannel) ExtendedRelayDiagnostics.timeline.record("M5 $method")
        }
    }

    override fun onReportedError(source: Any, method: String?, code: String) {
        val suffix = method?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        val message = "M5 error $code$suffix"
        // Keep accepted errors even if teardown wins before the UI worker runs.
        synchronized(channelLock) {
            if (source !== wamChannel) return
            diagnosticHistory.recordSpeakerError(speakerIp, message)
            if (ExtendedRelayDiagnostics.timeline.enabled) {
                ExtendedRelayDiagnostics.timeline.record("M5 error ${code.take(80)}")
            }
        }
        dispatchWamEvent {
            if (source !== wamChannel) return@dispatchWamEvent
            rendererState?.lastError = message
            Log.w(TAG, message)
            publish("M5 reported error $code$suffix")
            SpeakerStateStore.update { it.copy(lastError = message) }
        }
    }

    override fun onSleepTimerChanged(source: Any, state: SleepTimerState) = dispatchWamEvent {
        if (source !== wamChannel) return@dispatchWamEvent
        SpeakerStateStore.update { it.copy(sleepTimer = state) }
        cancelTimerChannelRelease()
        val releaseAfterReply = releaseTimerChannelAfterReply
        releaseTimerChannelAfterReply = false
        if (releaseAfterReply && !ownsPlayback) {
            closeWamChannel()
        }
    }

    private fun promoteToForeground(message: String) {
        lastStatus = message
        startForeground(NOTIFICATION_ID, buildNotification(message))
    }

    private fun publish(message: String) {
        lastStatus = message
        SpeakerStateStore.update {
            speakerSnapshotForRenderer(
                phase = phase,
                ownsPlayback = ownsPlayback,
                transportState = rendererState?.transportState,
                status = message,
                speakerIp = speakerIp.takeIf(String::isNotBlank),
                current = it,
            )
        }
        startForeground(NOTIFICATION_ID, buildNotification(message))
        notifyStatusObservers()
    }

    /**
     * Tell the widget and the quick-settings tile that [running] has changed.
     * Both read the flag themselves, so they only need waking up; neither call
     * needs the main thread, and neither may take playback down if it fails.
     */
    private fun setPhase(value: Phase) {
        if (phase == value) return
        phase = value
        SpeakerStateStore.update {
            speakerSnapshotForRenderer(
                phase = value,
                ownsPlayback = ownsPlayback,
                transportState = rendererState?.transportState,
                status = lastStatus,
                speakerIp = speakerIp.takeIf(String::isNotBlank),
                current = it,
            )
        }
        notifyRendererStateChanged()
        notifyStatusObservers()
    }

    private fun notifyRendererStateChanged() {
        val context = applicationContext
        try {
            WamBridgeWidget.updateAll(context)
        } catch (error: Exception) {
            Log.d(TAG, "Could not refresh the widget", error)
        }
        try {
            TileService.requestListeningState(
                context,
                ComponentName(context, WamBridgeTileService::class.java),
            )
        } catch (error: Exception) {
            Log.d(TAG, "Could not refresh the quick-settings tile", error)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Mobile UPnP adapter status"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, RendererService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopPendingIntent).build())
            .build()
    }

    companion object {
        const val ACTION_START = "trvny.wambridge.mobile.START"
        const val ACTION_STOP = "trvny.wambridge.mobile.STOP"
        const val ACTION_SET_SLEEP_TIMER = "trvny.wambridge.mobile.SET_SLEEP_TIMER"
        const val ACTION_GET_SLEEP_TIMER = "trvny.wambridge.mobile.GET_SLEEP_TIMER"
        const val EXTRA_SLEEP_TIMER_SECONDS = "sleep_timer_seconds"
        const val PREFS = "mobile-adapter"
        const val KEY_SPEAKER_IP = "speaker_ip"
        const val KEY_CLIENT_UUID = "wam_client_uuid"
        private const val KEY_RENDERER_UDN = "renderer_udn"
        private const val CHANNEL_ID = "wambridge-renderer"
        private const val NOTIFICATION_ID = 5101
        private const val SAFE_START_VOLUME = 3
        private const val START_READ_TIMEOUT_MS = 1_000L
        private const val STREAM_RELEASE_GRACE_SECONDS = 15L
        private const val MUTE_AFTER_VOLUME_TIMEOUT_MS = 1_000L
        private const val DESTROY_RELEASE_TIMEOUT_MS = 1_500L
        private const val RADIO_STOP_TIMEOUT_MS = 2_500L
        private const val CONTROL_ACTION_TIMEOUT_MS = 5_000L
        private const val TIMER_REPLY_TIMEOUT_MS = 3_000L
        private const val WORKER_THREAD_NAME = "wam-mobile-service"
        private const val WIFI_FALLBACK_SECONDS = 5L
        private const val TAG = "WamBridgeRenderer"

        @Volatile var phase: Phase = Phase.STOPPED
            private set
        val running: Boolean
            get() = phase == Phase.RUNNING
        val active: Boolean
            get() = phase == Phase.STARTING || phase == Phase.RUNNING
        val transitioning: Boolean
            get() = phase == Phase.STARTING || phase == Phase.STOPPING
        val busy: Boolean
            get() = phase != Phase.STOPPED

        /** True while the renderer has a control connection to the speaker. */
        @Volatile var holdsSpeaker = false
            private set

        @Volatile private var liveState: RendererState? = null

        /**
         * The app wrote a level beside the idle renderer: newer than anything a controller held.
         * Any level below the safe start is held, or the next start would raise it.
         */
        fun noteAppVolume(rawStep: Int) {
            liveState?.let {
                it.requestedVolumePercent =
                    RendererVolume.percent(rawStep).takeIf { rawStep < SAFE_START_VOLUME }
                it.volumePercent = RendererVolume.percent(rawStep)
            }
        }

        /** Held as the next start's mute too: SetUrlPlayback clears it on the speaker. */
        fun noteAppMute(muted: Boolean) {
            liveState?.let {
                it.requestedMute = muted
                it.muted = muted
            }
        }
        @Volatile var lastStatus: String = "Stopped"
            private set
        private val diagnosticHistory = RendererDiagnosticHistory()
        internal val diagnosticSnapshot: RendererDiagnosticSnapshot get() = diagnosticHistory.snapshot()
        val lastStreamDiagnostic: String get() = diagnosticHistory.relayStatus
        val lastStreamSpeakerIp: String get() = diagnosticHistory.relaySpeakerIp
        val lastRelayFailure: String get() = diagnosticHistory.lastFailure
        val lastRelayFailureSpeakerIp: String get() = diagnosticHistory.failureSpeakerIp
        val lastSpeakerError: String get() = diagnosticHistory.lastSpeakerError
        val lastSpeakerErrorSpeakerIp: String get() = diagnosticHistory.errorSpeakerIp

        private val statusObservers = CopyOnWriteArraySet<() -> Unit>()

        fun subscribeStatus(observer: () -> Unit): AutoCloseable {
            statusObservers += observer
            observer()
            return AutoCloseable { statusObservers -= observer }
        }

        private fun notifyStatusObservers() {
            statusObservers.forEach { observer -> runCatching { observer() } }
        }

        fun isReasonableIpv4(value: String): Boolean {
            val parts = value.split('.')
            return parts.size == 4 && parts.all { part ->
                val number = part.toIntOrNull()
                part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) &&
                    number != null && number in 0..255
            }
        }
    }
}
