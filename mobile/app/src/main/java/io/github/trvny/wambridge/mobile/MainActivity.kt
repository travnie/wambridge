package io.github.trvny.wambridge.mobile

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The launcher alias, spelled as `AndroidManifest.xml` declares it.
 *
 * `LauncherAliasNameTest` pins the two together, because nothing else would notice them drifting:
 * `setComponentEnabledSetting` on a component that does not exist is a silent no-op.
 */
internal const val LAUNCHER_ALIAS_CLASS = "trvny.wambridge.mobile.LauncherAlias"
private const val REQUEST_NOTIFICATIONS = 4101
private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
private const val STATE_RADIO_FOLLOWS_STATION = "radio_status_follows_station"
private const val STATE_DESTINATION = "main_destination_state"

class MainActivity : Activity() {
    private lateinit var launcherButton: Button
    private lateinit var discoverButton: Button
    private lateinit var homeDlnaButton: Button
    private lateinit var statusView: TextView
    private lateinit var homeStatusView: TextView
    private lateinit var homeArtworkView: ImageView
    private lateinit var homeNowPlayingTitle: TextView
    private lateinit var homeNowPlayingMeta: TextView
    private lateinit var homePlayPauseButton: Button
    private lateinit var homeMuteButton: Button
    private lateinit var sleepTimerStatusView: TextView
    private lateinit var radioPresetStatusView: TextView
    // After a saved station is started, the Radio status line belongs to it until the next preset action.
    private var radioStatusFollowsStation = false
    private lateinit var radioPhysicalView: LinearLayout
    private lateinit var radioTuneInView: LinearLayout
    private lateinit var radioStationsView: LinearLayout
    private lateinit var homePane: View
    private lateinit var radioPane: View
    private lateinit var settingsPane: View
    private lateinit var homeNavButton: Button
    private lateinit var radioNavButton: Button
    private lateinit var settingsNavButton: Button
    private var currentDestination = MainDestination.HOME
    private var speakerStateSubscription: AutoCloseable? = null
    private var rendererStatusSubscription: AutoCloseable? = null
    private var physicalPresetSubscription: AutoCloseable? = null
    private val speakerControlButtons = mutableMapOf<Button, SpeakerControls.Action>()
    private var speakerControlRunning = false

    private val autoDiscoveryGeneration = AtomicInteger()
    private val speakerInputRevision = AtomicInteger()
    private val discoveryExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wam-mobile-auto-discovery").apply { isDaemon = true }
    }
    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wam-mobile-speaker-control").apply { isDaemon = true }
    }
    private val presetExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wam-mobile-physical-presets").apply { isDaemon = true }
    }
    private val timerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wam-mobile-sleep-timer").apply { isDaemon = true }
    }
    private val shortcutExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wam-mobile-shortcuts").apply { isDaemon = true }
    }
    private val presetWorkRunning = AtomicBoolean(false)
    private var discoveryOwnsStatus = false
    private var autoDiscoveryRetriesRemaining = 1
    private var wifiDiscoveryWatcher: AutoCloseable? = null
    @Volatile private var wifiDiscoveryEndpoints: Set<WifiLan.Endpoint> = emptySet()
    private var wifiDiscoveryInitialized = false
    private var manualDiscoveryActive = false
    private var activityStarted = false
    private var autoDiscoveryRetryPending = false
    private val autoDiscoveryRetry = Runnable {
        if (activityStarted && !isFinishing && !isDestroyed) {
            if (!RendererService.busy && !RadioService.active && !manualDiscoveryActive) {
                autoDiscoveryRetryPending = false
                autoDiscoverSpeaker()
            } else {
                autoDiscoveryRetryPending = true
            }
        }
    }

    private fun scheduleAutoDiscoveryRetry(delayMs: Long = 500L) {
        autoDiscoveryRetryPending = true
        if (activityStarted && !RendererService.busy && !RadioService.active && !manualDiscoveryActive) {
            window.decorView.removeCallbacks(autoDiscoveryRetry)
            window.decorView.postDelayed(autoDiscoveryRetry, delayMs)
        }
    }

    private val preferences by lazy {
        getSharedPreferences(RendererService.PREFS, MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        radioStatusFollowsStation =
            savedInstanceState?.getBoolean(STATE_RADIO_FOLLOWS_STATION) == true
        MobileUi.applyWindow(this)
        requestNotificationPermission()

        // On recreation the tab the user was on beats the one the launch intent asked for.
        currentDestination = mainDestination(
            intent?.action,
            savedInstanceState?.getString(STATE_DESTINATION)
                ?: intent?.getStringExtra(MainNavigation.EXTRA_DESTINATION),
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.wam_background))
        }
        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        homePane = buildHomePane()
        radioPane = buildRadioPane()
        settingsPane = buildSettingsPane()
        contentHost.addView(homePane)
        contentHost.addView(radioPane)
        contentHost.addView(settingsPane)

        val navigation = MobileUi.bottomNavigation(this).apply {
            homeNavButton = MobileUi.navigationButton(this@MainActivity, "Home") {
                showDestination(MainDestination.HOME)
            }
            radioNavButton = MobileUi.navigationButton(this@MainActivity, "Radio") {
                showDestination(MainDestination.RADIO)
            }
            settingsNavButton = MobileUi.navigationButton(this@MainActivity, "Settings") {
                showDestination(MainDestination.SETTINGS)
            }
            MobileUi.addWeighted(this, homeNavButton)
            MobileUi.addWeighted(this, radioNavButton)
            MobileUi.addWeighted(this, settingsNavButton, marginDp = 0)
        }

        root.addView(contentHost)
        root.addView(navigation)
        setContentView(root)
        showDestination(currentDestination)

        refreshLauncherButton()
        refreshStatus()
        handleQuickAction(intent)
        window.decorView.post(autoDiscoveryRetry)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showDestination(
            mainDestination(
                intent.action,
                intent.getStringExtra(MainNavigation.EXTRA_DESTINATION),
            ),
        )
        handleQuickAction(intent)
    }

    private fun buildHomePane(): View {
        val content = MobileUi.page(this)
        content.addView(
            MobileUi.header(
                this,
                getString(R.string.app_name),
                "Your M5, without the archaeology.",
            ),
        )

        val nowPlaying = MobileUi.card(this)
        nowPlaying.addView(MobileUi.label(this, "Now Playing"))
        nowPlaying.addView(MobileUi.row(this).apply {
            homeArtworkView = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(R.mipmap.ic_launcher)
                background = MobileUi.rounded(
                    this@MainActivity,
                    fill = getColor(R.color.wam_accent_soft),
                    stroke = getColor(R.color.wam_accent_soft),
                    radiusDp = 22,
                )
                clipToOutline = true
                contentDescription = "Now playing artwork"
            }
            addView(
                homeArtworkView,
                LinearLayout.LayoutParams(
                    MobileUi.dp(this@MainActivity, 76),
                    MobileUi.dp(this@MainActivity, 76),
                ).apply { marginEnd = MobileUi.dp(this@MainActivity, 14) },
            )
            addView(
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    homeNowPlayingTitle = MobileUi.heroTitle(this@MainActivity, "Samsung M5")
                    homeNowPlayingMeta = MobileUi.heroMeta(this@MainActivity, "Connecting…")
                    addView(homeNowPlayingTitle)
                    addView(homeNowPlayingMeta)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        })
        fun homeControl(
            label: String,
            action: SpeakerControls.Action,
            kind: MobileUi.ButtonKind = MobileUi.ButtonKind.SECONDARY,
        ): Button = MobileUi.button(this, label, kind) {
            runSpeakerControl(action, homeStatusView)
        }.also { speakerControlButtons[it] = action }

        nowPlaying.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 14), 0, 0)
            val stopButton = MobileUi.button(
                this@MainActivity,
                "Stop",
                MobileUi.ButtonKind.DANGER,
            ) { stopHomePlayback() }
            homePlayPauseButton = homeControl(
                "Play / pause",
                SpeakerControls.Action.PLAY_PAUSE,
                MobileUi.ButtonKind.PRIMARY,
            )
            homeMuteButton = homeControl("Mute", SpeakerControls.Action.MUTE)
            MobileUi.addWeighted(this, stopButton, 0.85f)
            MobileUi.addWeighted(this, homePlayPauseButton, 1.35f)
            MobileUi.addWeighted(this, homeMuteButton, 1f, marginDp = 0)
        })
        nowPlaying.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 8), 0, 0)
            MobileUi.addWeighted(
                this,
                homeControl("Volume −", SpeakerControls.Action.VOLUME_DOWN),
            )
            MobileUi.addWeighted(
                this,
                homeControl("Volume +", SpeakerControls.Action.VOLUME_UP),
                marginDp = 0,
            )
        })
        content.addView(nowPlaying)

        homeStatusView = MobileUi.status(this, "Connecting…")
        content.addView(homeStatusView)

        content.addView(MobileUi.sectionTitle(this, "DLNA renderer"))
        val dlna = MobileUi.card(this)
        dlna.addView(
            MobileUi.body(
                this,
                "Expose the M5 as a DLNA renderer. The button shows the current renderer state.",
            ),
        )
        homeDlnaButton = MobileUi.button(
            this,
            "DLNA ○ Off",
            MobileUi.ButtonKind.SECONDARY,
        ) { toggleRenderer() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = MobileUi.dp(this@MainActivity, 10) }
        }
        dlna.addView(homeDlnaButton)
        content.addView(dlna)

        content.addView(MobileUi.sectionTitle(this, "Quick actions"))
        val quickActions = MobileUi.card(this)
        quickActions.addView(MobileUi.row(this).apply {
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Stations") {
                    showDestination(MainDestination.RADIO)
                },
            )
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Sleep") {
                    showSleepTimerChooser()
                },
            )
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Reconnect") {
                    runDiscovery(manual = false)
                },
                marginDp = 0,
            )
        })
        content.addView(quickActions)

        return ScrollView(this).apply { addView(content) }
    }

    private fun buildRadioPane(): View {
        val content = MobileUi.page(this)
        content.addView(
            MobileUi.header(
                this,
                "Radio",
                "One place for the M5 radio buttons, TuneIn presets and saved streams.",
            ),
        )

        radioPresetStatusView = MobileUi.status(this, "Waiting for M5…")
        content.addView(radioPresetStatusView)
        // Stations start from this tab, so stopping one must not need a trip back to Home.
        content.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 10), 0, 0)
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Stop", MobileUi.ButtonKind.DANGER) {
                    stopHomePlayback(radioPresetStatusView)
                },
                marginDp = 0,
            )
        })

        content.addView(MobileUi.sectionTitle(this, "Physical Radio buttons"))
        val physical = MobileUi.card(this)
        physical.addView(
            MobileUi.body(
                this,
                "These are the three speaker-owned slots cycled by the physical Radio button on the M5.",
            ),
        )
        radioPhysicalView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, MobileUi.dp(this@MainActivity, 10), 0, 0)
        }
        physical.addView(radioPhysicalView)
        content.addView(physical)

        content.addView(MobileUi.sectionTitle(this, "TuneIn presets"))
        val tuneIn = MobileUi.card(this)
        tuneIn.addView(
            MobileUi.body(
                this,
                "The remaining presets stored on the M5. Artwork and playback use the same cards as the TuneIn browser.",
            ),
        )
        radioTuneInView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, MobileUi.dp(this@MainActivity, 10), 0, 0)
        }
        tuneIn.addView(radioTuneInView)
        tuneIn.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 10), 0, 0)
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Browse TuneIn", MobileUi.ButtonKind.PRIMARY) {
                    startActivity(Intent(this@MainActivity, CatalogueActivity::class.java))
                },
            )
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Refresh") {
                    radioStatusFollowsStation = false
                    refreshPhysicalPresets()
                },
                marginDp = 0,
            )
        })
        content.addView(tuneIn)

        content.addView(MobileUi.sectionTitle(this, "Saved stations"))
        val stations = MobileUi.card(this)
        stations.addView(
            MobileUi.body(
                this,
                "Your TuneIn/direct/fallback library. Play here; editing lives in Station manager.",
            ),
        )
        radioStationsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, MobileUi.dp(this@MainActivity, 10), 0, 0)
        }
        stations.addView(radioStationsView)
        stations.addView(
            MobileUi.button(this, "Station manager") {
                startActivity(Intent(this, RadioStationsActivity::class.java))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = MobileUi.dp(this@MainActivity, 10) }
            },
        )
        content.addView(stations)

        return ScrollView(this).apply { addView(content) }
    }

    private fun buildSettingsPane(): View {
        val content = MobileUi.page(this)
        content.addView(
            MobileUi.header(
                this,
                "Settings",
                "Speaker setup, Android integration and troubleshooting.",
            ),
        )

        statusView = MobileUi.status(this)
        content.addView(statusView)

        content.addView(MobileUi.sectionTitle(this, "Speaker"))
        val speakerCard = MobileUi.card(this)
        speakerCard.addView(MobileUi.label(this, "Samsung M5"))
        speakerCard.addView(
            MobileUi.body(
                this,
                "Discovery follows the saved M5 across DHCP changes. Manual IP lives under Advanced.",
            ),
        )
        speakerCard.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 12), 0, 0)
            discoverButton = MobileUi.button(
                this@MainActivity,
                "Discover",
                MobileUi.ButtonKind.PRIMARY,
            ) { runDiscovery(manual = true) }
            MobileUi.addWeighted(this, discoverButton)
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Test connection") { testConnection() },
                marginDp = 0,
            )
        })
        content.addView(speakerCard)

        content.addView(MobileUi.sectionTitle(this, "System integration"))
        val playbackCard = MobileUi.card(this)
        playbackCard.addView(
            MobileUi.body(
                this,
                "DLNA on/off lives on Home. Settings only keeps Android shortcuts and app integration.",
            ),
        )
        sleepTimerStatusView = MobileUi.status(this, "Sleep timer · unknown")
        playbackCard.addView(sleepTimerStatusView)
        playbackCard.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 8), 0, 0)
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Add DLNA tile") {
                    requestQuickSettingsTile(
                        WamBridgeTileService::class.java,
                        getString(R.string.widget_toggle_name),
                    )
                },
            )
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Add Radio tile") {
                    requestQuickSettingsTile(
                        WamBridgeRadioTileService::class.java,
                        getString(R.string.tile_radio_name),
                    )
                },
                marginDp = 0,
            )
        })
        launcherButton = MobileUi.button(this, "Launcher icon") {
            if (isLauncherHidden()) setLauncherVisible(true) else confirmHideLauncher()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = MobileUi.dp(this@MainActivity, 8) }
        }
        playbackCard.addView(launcherButton)
        content.addView(playbackCard)

        content.addView(MobileUi.sectionTitle(this, "Diagnostics"))
        val diagnosticsCard = MobileUi.card(this)
        diagnosticsCard.addView(
            MobileUi.body(
                this,
                "Readable runtime/network state first; manual IP and low-level setup stay tucked away.",
            ),
        )
        diagnosticsCard.addView(MobileUi.row(this).apply {
            setPadding(0, MobileUi.dp(this@MainActivity, 10), 0, 0)
            MobileUi.addWeighted(
                this,
                MobileUi.button(
                    this@MainActivity,
                    "Diagnostics",
                    MobileUi.ButtonKind.PRIMARY,
                ) {
                    startActivity(Intent(this@MainActivity, DiagnosticsActivity::class.java))
                },
            )
            MobileUi.addWeighted(
                this,
                MobileUi.button(this@MainActivity, "Advanced") {
                    startActivity(Intent(this@MainActivity, AdvancedSettingsActivity::class.java))
                },
                marginDp = 0,
            )
        })
        content.addView(diagnosticsCard)

        return ScrollView(this).apply { addView(content) }
    }

    private fun showDestination(destination: MainDestination) {
        currentDestination = destination
        val visibility = mainPaneVisibility(destination)
        homePane.visibility = if (visibility.home) View.VISIBLE else View.GONE
        radioPane.visibility = if (visibility.radio) View.VISIBLE else View.GONE
        settingsPane.visibility = if (visibility.settings) View.VISIBLE else View.GONE
        MobileUi.setNavigationSelected(homeNavButton, visibility.home)
        MobileUi.setNavigationSelected(radioNavButton, visibility.radio)
        MobileUi.setNavigationSelected(settingsNavButton, visibility.settings)
        if (visibility.radio) {
            val presets = PhysicalPresetStore.current()
            if (!presets.loading && presets.allPresets.isEmpty()) {
                refreshPhysicalPresets()
            } else {
                renderPhysicalPresets(presets)
            }
            renderRadioStations()
        }
        if (visibility.settings) {
            refreshStatus()
            refreshSleepTimerState()
        }
    }

    private fun renderHomeState(snapshot: SpeakerSnapshot) {
        if (!::homeStatusView.isInitialized) return

        val owner = when (snapshot.owner) {
            SpeakerOwner.IDLE -> "M5"
            SpeakerOwner.RADIO -> "Radio"
            SpeakerOwner.RENDERER -> "DLNA"
        }
        val playback = when (snapshot.playback) {
            SpeakerPlaybackState.STOPPED -> "idle"
            SpeakerPlaybackState.STARTING -> "starting"
            SpeakerPlaybackState.PLAYING -> "playing"
            SpeakerPlaybackState.PAUSED -> "paused"
            SpeakerPlaybackState.STOPPING -> "stopping"
            SpeakerPlaybackState.UNKNOWN -> "status unknown"
        }

        homeNowPlayingTitle.text = snapshot.stationAlias
            ?: when (snapshot.owner) {
                SpeakerOwner.RENDERER -> "DLNA player"
                SpeakerOwner.RADIO -> "Radio"
                SpeakerOwner.IDLE -> "Samsung M5"
            }

        val detail = buildList {
            snapshot.source?.takeIf(String::isNotBlank)?.let(::add)
            snapshot.metadata?.takeIf(String::isNotBlank)?.let(::add)
            add(playback)
            snapshot.volume?.let { add("volume $it/30") }
            if (snapshot.muted == true) add("muted")
        }.joinToString(" · ")
        homeNowPlayingMeta.text = detail

        if (::homeArtworkView.isInitialized) {
            homeArtworkView.contentDescription = snapshot.stationAlias
                ?.takeIf(String::isNotBlank)
                ?.let { "Artwork for $it" }
                ?: "WAM Bridge"
            ArtworkLoader.load(
                context = this,
                view = homeArtworkView,
                url = snapshot.artworkUrl,
                placeholderRes = R.mipmap.ic_launcher,
            )
        }

        if (::homePlayPauseButton.isInitialized) {
            homePlayPauseButton.text = when (snapshot.playback) {
                SpeakerPlaybackState.PLAYING -> "Pause"
                SpeakerPlaybackState.PAUSED, SpeakerPlaybackState.STOPPED -> "Play"
                else -> "Play / pause"
            }
        }
        if (::homeMuteButton.isInitialized) {
            homeMuteButton.text = if (snapshot.muted == true) "Unmute" else "Mute"
        }

        val connectionText = when (snapshot.discovery) {
            SpeakerDiscoveryStage.READY ->
                "● $owner connected" + snapshot.speakerIp?.let { " · $it" }.orEmpty()
            SpeakerDiscoveryStage.FAILED ->
                snapshot.lastError?.let { "M5 not found · $it" } ?: "M5 not found"
            else -> discoveryStatus(snapshot.discovery)
        }
        val kind = when (snapshot.discovery) {
            SpeakerDiscoveryStage.FAILED -> MobileUi.StatusKind.ERROR
            SpeakerDiscoveryStage.READY -> MobileUi.StatusKind.SUCCESS
            else -> MobileUi.StatusKind.INFO
        }
        MobileUi.setStatus(homeStatusView, connectionText, kind)
        renderSleepTimerState(snapshot.sleepTimer)
    }

    private fun renderSleepTimerState(state: SleepTimerState) {
        if (!::sleepTimerStatusView.isInitialized) return
        val text = when (state.phase) {
            SleepTimerPhase.UNKNOWN -> "Sleep timer · unknown"
            SleepTimerPhase.REQUESTED -> "Sleep timer · request sent"
            SleepTimerPhase.OFF -> "Sleep timer · off"
            SleepTimerPhase.ARMED -> "Sleep timer · M5 reports ${state.seconds ?: "?"}s"
        }
        MobileUi.setStatus(
            sleepTimerStatusView,
            text,
            if (state.phase == SleepTimerPhase.ARMED) {
                MobileUi.StatusKind.SUCCESS
            } else {
                MobileUi.StatusKind.INFO
            },
        )
    }

    private fun showSleepTimerChooser() {
        val labels = arrayOf("15 min", "30 min", "45 min", "60 min", "Off", "Standby now")
        AlertDialog.Builder(this)
            .setTitle("Sleep timer")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> runSleepTimerAction { SleepTimerControls.set(applicationContext, sleepTimerSeconds(15)) }
                    1 -> runSleepTimerAction { SleepTimerControls.set(applicationContext, sleepTimerSeconds(30)) }
                    2 -> runSleepTimerAction { SleepTimerControls.set(applicationContext, sleepTimerSeconds(45)) }
                    3 -> runSleepTimerAction { SleepTimerControls.set(applicationContext, sleepTimerSeconds(60)) }
                    4 -> runSleepTimerAction { SleepTimerControls.set(applicationContext, 0) }
                    5 -> runSleepTimerAction { SleepTimerControls.standbyNow(applicationContext) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runSleepTimerAction(action: () -> SleepTimerControls.Outcome) {
        if (timerExecutor.isShutdown) return
        if (::homeStatusView.isInitialized) {
            MobileUi.setStatus(homeStatusView, "Updating M5 sleep timer…")
        }
        timerExecutor.execute {
            val result = runCatching(action)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderSleepTimerState(SpeakerStateStore.current().sleepTimer)
                result.fold(
                    onSuccess = { outcome ->
                        val kind = when (outcome.state.phase) {
                            SleepTimerPhase.REQUESTED, SleepTimerPhase.UNKNOWN ->
                                MobileUi.StatusKind.INFO
                            SleepTimerPhase.ARMED, SleepTimerPhase.OFF ->
                                MobileUi.StatusKind.SUCCESS
                        }
                        MobileUi.setStatus(
                            homeStatusView,
                            outcome.message,
                            kind,
                        )
                    },
                    onFailure = { error ->
                        MobileUi.setStatus(
                            homeStatusView,
                            error.message ?: error.javaClass.simpleName,
                            MobileUi.StatusKind.ERROR,
                        )
                    },
                )
            }
        }
    }

    private fun refreshSleepTimerState() {
        if (timerExecutor.isShutdown) return
        timerExecutor.execute {
            runCatching { SleepTimerControls.refresh(applicationContext) }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderSleepTimerState(SpeakerStateStore.current().sleepTimer)
                }
            }
        }
    }

    private fun renderPhysicalPresets(snapshot: PhysicalPresetSnapshot) {
        if (
            !::radioPresetStatusView.isInitialized ||
            !::radioPhysicalView.isInitialized ||
            !::radioTuneInView.isInitialized
        ) return
        val busy = presetWorkRunning.get()
        val enabled = !snapshot.loading && !busy
        val status = when {
            busy -> "Working with M5 TuneIn…"
            snapshot.loading -> "Reading M5 radio presets…"
            snapshot.error != null -> snapshot.error
            snapshot.allPresets.isNotEmpty() ->
                "${snapshot.allPresets.size} M5 preset${if (snapshot.allPresets.size == 1) "" else "s"} ready."
            else -> "No M5 presets loaded yet."
        }
        val statusKind = when {
            snapshot.error != null -> MobileUi.StatusKind.ERROR
            snapshot.allPresets.isNotEmpty() && !snapshot.loading -> MobileUi.StatusKind.SUCCESS
            else -> MobileUi.StatusKind.INFO
        }
        if (!radioStatusFollowsStation) {
            MobileUi.setStatus(radioPresetStatusView, status, statusKind)
        }

        fun presetCard(preset: SamsungTuneIn.Preset, badge: String? = null): View =
            tuneInPresetCard(this, preset, badge = badge, enabled = enabled) {
                playTuneInPreset(preset)
            }

        radioPhysicalView.removeAllViews()
        snapshot.slots.forEachIndexed { index, preset ->
            radioPhysicalView.addView(
                if (preset == null) {
                    MobileUi.body(this, "Button ${index + 1} · empty / unavailable")
                } else {
                    presetCard(preset, badge = "Physical button ${index + 1}")
                },
            )
        }

        radioTuneInView.removeAllViews()
        snapshot.allPresets.forEach { preset ->
            if (!preset.kind.equals("speaker", ignoreCase = true)) {
                radioTuneInView.addView(presetCard(preset))
            }
        }
        if (radioTuneInView.childCount == 0) {
            radioTuneInView.addView(MobileUi.body(this, "No additional TuneIn presets."))
        }
    }

    private fun refreshPhysicalPresets() {
        if (presetExecutor.isShutdown || !presetWorkRunning.compareAndSet(false, true)) return
        renderPhysicalPresets(PhysicalPresetStore.current())
        presetExecutor.execute {
            runCatching { PhysicalPresetController.refresh(applicationContext) }
            presetWorkRunning.set(false)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderPhysicalPresets(PhysicalPresetStore.current())
            }
        }
    }

    private fun playTuneInPreset(preset: SamsungTuneIn.Preset) {
        if (presetExecutor.isShutdown || !presetWorkRunning.compareAndSet(false, true)) return
        radioStatusFollowsStation = false
        renderPhysicalPresets(PhysicalPresetStore.current())
        MobileUi.setStatus(radioPresetStatusView, "Starting ${preset.title}…")
        presetExecutor.execute {
            val result = runCatching {
                PhysicalPresetController.play(applicationContext, preset)
            }
            presetWorkRunning.set(false)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderPhysicalPresets(PhysicalPresetStore.current())
                // A saved station started meanwhile owns the status line now.
                if (radioStatusFollowsStation) return@runOnUiThread
                result.fold(
                    onSuccess = {
                        MobileUi.setStatus(
                            radioPresetStatusView,
                            "Playing · ${preset.title}",
                            MobileUi.StatusKind.SUCCESS,
                        )
                    },
                    onFailure = { error ->
                        MobileUi.setStatus(
                            radioPresetStatusView,
                            error.message ?: error.javaClass.simpleName,
                            MobileUi.StatusKind.ERROR,
                        )
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_RADIO_FOLLOWS_STATION, radioStatusFollowsStation)
        outState.putString(STATE_DESTINATION, currentDestination.name)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        speakerStateSubscription?.close()
        rendererStatusSubscription?.close()
        physicalPresetSubscription?.close()
        val currentEndpoints = WifiLan.endpoints(applicationContext)
        if (wifiDiscoveryInitialized && currentEndpoints != wifiDiscoveryEndpoints &&
            !manualDiscoveryActive
        ) {
            autoDiscoveryRetriesRemaining = 1
            scheduleAutoDiscoveryRetry()
        }
        wifiDiscoveryInitialized = true
        wifiDiscoveryEndpoints = currentEndpoints
        wifiDiscoveryWatcher = runCatching {
            WifiLan.watch(applicationContext) {
                val endpoints = WifiLan.endpoints(applicationContext)
                if (endpoints != wifiDiscoveryEndpoints) {
                    wifiDiscoveryEndpoints = endpoints
                    if (!manualDiscoveryActive) {
                        autoDiscoveryRetriesRemaining = 1
                        scheduleAutoDiscoveryRetry()
                    }
                }
            }
        }.onFailure { error ->
            Log.w("WamBridgeDiscovery", "Wi-Fi callback unavailable; discovery will retry on resume", error)
        }.getOrNull()
        speakerStateSubscription = SpeakerStateStore.subscribe { snapshot ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderHomeState(snapshot)
                    renderRadioStationStatus()
                    if (currentDestination == MainDestination.SETTINGS && !discoveryOwnsStatus) {
                        refreshStatus()
                    }
                    if (autoDiscoveryRetryPending) scheduleAutoDiscoveryRetry(0L)
                }
            }
        }
        rendererStatusSubscription = RendererService.subscribeStatus {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    refreshStatus()
                    if (autoDiscoveryRetryPending) scheduleAutoDiscoveryRetry(0L)
                }
            }
        }
        physicalPresetSubscription = PhysicalPresetStore.subscribe { snapshot ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderPhysicalPresets(snapshot)
                    if (currentDestination == MainDestination.RADIO) renderRadioStations()
                }
            }
        }
        if (autoDiscoveryRetryPending) scheduleAutoDiscoveryRetry()
    }

    override fun onStop() {
        activityStarted = false
        window.decorView.removeCallbacks(autoDiscoveryRetry)
        wifiDiscoveryWatcher?.close()
        wifiDiscoveryWatcher = null
        speakerStateSubscription?.close()
        speakerStateSubscription = null
        rendererStatusSubscription?.close()
        rendererStatusSubscription = null
        physicalPresetSubscription?.close()
        physicalPresetSubscription = null
        super.onStop()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (preferences.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) return

        preferences.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    override fun onResume() {
        super.onResume()
        val appContext = applicationContext
        shortcutExecutor.execute { LauncherQuickActions.sync(appContext) }
        if (::statusView.isInitialized) refreshStatus()
        if (currentDestination == MainDestination.RADIO) renderRadioStations()
        if (currentDestination == MainDestination.SETTINGS) refreshSleepTimerState()
    }

    override fun onDestroy() {
        autoDiscoveryGeneration.incrementAndGet()
        window.decorView.removeCallbacks(autoDiscoveryRetry)
        discoveryExecutor.shutdownNow()
        controlExecutor.shutdownNow()
        presetExecutor.shutdownNow()
        timerExecutor.shutdownNow()
        shortcutExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun clearActiveDiscoveryStage() {
        SpeakerStateStore.update { snapshot ->
            if (snapshot.discovery in setOf(
                    SpeakerDiscoveryStage.CHECKING_SAVED,
                    SpeakerDiscoveryStage.SSDP,
                    SpeakerDiscoveryStage.LAN_SCAN,
                )
            ) {
                snapshot.copy(discovery = SpeakerDiscoveryStage.IDLE, status = "Discovery cancelled")
            } else snapshot
        }
    }

    private fun cancelAutoDiscovery() {
        autoDiscoveryGeneration.incrementAndGet()
        manualDiscoveryActive = false
        autoDiscoveryRetryPending = false
        if (discoveryOwnsStatus) clearActiveDiscoveryStage()
        discoveryOwnsStatus = false
        window.decorView.removeCallbacks(autoDiscoveryRetry)
        if (::discoverButton.isInitialized) MobileUi.setEnabled(discoverButton, true)
    }

    private fun autoDiscoverSpeaker() = runDiscovery(manual = false)

    private fun runDiscovery(manual: Boolean) {
        if (isFinishing || isDestroyed || discoveryExecutor.isShutdown) return
        window.decorView.removeCallbacks(autoDiscoveryRetry)
        if (manual) autoDiscoveryRetryPending = false

        if (RendererService.busy || RadioService.active) {
            if (manual) {
                Toast.makeText(
                    this,
                    "Stop renderer/radio playback before discovery.",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            if (!manual) autoDiscoveryRetryPending = true
            return
        }

        val savedBefore = preferences.getString(RendererService.KEY_SPEAKER_IP, "").orEmpty().trim()
        val networkAtStart = WifiLan.endpoints(applicationContext)
        val previous = savedBefore
        val inputRevision = speakerInputRevision.get()
        val generation = autoDiscoveryGeneration.incrementAndGet()

        discoveryOwnsStatus = true
        manualDiscoveryActive = manual
        MobileUi.setEnabled(discoverButton, false)
        MobileUi.setStatus(
            statusView,
            if (manual) "Discovering WAM speakers on Wi-Fi…" else "Finding M5 on Wi-Fi…",
        )

        discoveryExecutor.execute {
            val result = runCatching {
                SpeakerTarget.resolveDetailed(
                    context = applicationContext,
                    persist = false,
                    forceDiscovery = manual,
                    shouldContinue = {
                        autoDiscoveryStillCurrent(generation, inputRevision, savedBefore) &&
                            wifiDiscoveryEndpoints == networkAtStart
                    },
                    onStage = { stage ->
                        if (autoDiscoveryStillCurrent(generation, inputRevision, savedBefore) &&
                            wifiDiscoveryEndpoints == networkAtStart
                        ) {
                            SpeakerStateStore.update {
                                it.copy(
                                    discovery = stage,
                                    status = discoveryStatus(stage),
                                    lastError = null,
                                )
                            }
                        }
                    },
                )
            }

            runOnUiThread {
                if (isFinishing || isDestroyed || autoDiscoveryGeneration.get() != generation) {
                    return@runOnUiThread
                }
                if (RendererService.busy || RadioService.active) {
                    MobileUi.setEnabled(discoverButton, true)
                    manualDiscoveryActive = false
                    discoveryOwnsStatus = false
                    clearActiveDiscoveryStage()
                    refreshStatus()
                    return@runOnUiThread
                }
                if (WifiLan.endpoints(applicationContext) != networkAtStart) {
                    MobileUi.setEnabled(discoverButton, true)
                    manualDiscoveryActive = false
                    discoveryOwnsStatus = false
                    clearActiveDiscoveryStage()
                    scheduleAutoDiscoveryRetry()
                    return@runOnUiThread
                }
                MobileUi.setEnabled(discoverButton, true)
                manualDiscoveryActive = false
                // Keep the speaker-selection instruction visible until resolved.
                discoveryOwnsStatus = result.getOrNull() is SpeakerTarget.ResolveOutcome.Ambiguous

                result.fold(
                    onSuccess = { outcome ->
                        applyDiscoveryOutcome(
                            manual = manual,
                            generation = generation,
                            inputRevision = inputRevision,
                            savedBefore = savedBefore,
                            previous = previous,
                            outcome = outcome,
                        )
                    },
                    onFailure = { error ->
                        val message = error.message ?: error.javaClass.simpleName
                        SpeakerStateStore.update {
                            it.copy(
                                discovery = SpeakerDiscoveryStage.FAILED,
                                status = "M5 not found",
                                lastError = message,
                            )
                        }
                        MobileUi.setStatus(
                            statusView,
                            "Discovery failed: $message",
                            MobileUi.StatusKind.ERROR,
                        )
                    },
                )
                if (!manual && autoDiscoveryRetriesRemaining > 0 &&
                    (result.isFailure || result.getOrNull() is SpeakerTarget.ResolveOutcome.NotFound)
                ) {
                    autoDiscoveryRetriesRemaining--
                    scheduleAutoDiscoveryRetry(5_000L)
                }
                if (result.getOrNull() is SpeakerTarget.ResolveOutcome.Cancelled) {
                    clearActiveDiscoveryStage()
                    refreshStatus()
                }
            }
        }
    }

    private fun autoDiscoveryStillCurrent(
        generation: Int,
        inputRevision: Int,
        savedBefore: String,
    ): Boolean = autoDiscoveryGeneration.get() == generation &&
        speakerInputRevision.get() == inputRevision &&
        preferences.getString(RendererService.KEY_SPEAKER_IP, "").orEmpty().trim() == savedBefore &&
        !RendererService.busy && !RadioService.active &&
        !Thread.currentThread().isInterrupted

    private fun applyDiscoveryOutcome(
        manual: Boolean,
        generation: Int,
        inputRevision: Int,
        savedBefore: String,
        previous: String,
        outcome: SpeakerTarget.ResolveOutcome,
    ) {
        if (isFinishing || isDestroyed || autoDiscoveryGeneration.get() != generation) return
        if (speakerInputRevision.get() != inputRevision) return

        when (outcome) {
            is SpeakerTarget.ResolveOutcome.Found -> {
                val savedNow = preferences.getString(
                    RendererService.KEY_SPEAKER_IP,
                    "",
                ).orEmpty().trim()
                if (savedNow != savedBefore && savedNow != outcome.resolution.ip) return

                SpeakerTarget.rememberResolved(applicationContext, outcome.resolution)
                SpeakerStateStore.publishSpeaker(
                    outcome.resolution.ip,
                    outcome.resolution.deviceId,
                )
                MobileUi.setStatus(
                    statusView,
                    if (outcome.resolution.ip == previous) {
                        "M5 ready at " + outcome.resolution.ip + "."
                    } else {
                        "Found M5 at " + outcome.resolution.ip + " and updated the saved address."
                    },
                    MobileUi.StatusKind.SUCCESS,
                )
                refreshPhysicalPresets()
            }

            is SpeakerTarget.ResolveOutcome.Ambiguous -> {
                SpeakerStateStore.update {
                    it.copy(
                        discovery = SpeakerDiscoveryStage.AMBIGUOUS,
                        status = discoveryStatus(SpeakerDiscoveryStage.AMBIGUOUS),
                        lastError = null,
                    )
                }
                if (manual) {
                    chooseDiscoveredSpeaker(outcome.speakers)
                } else {
                    MobileUi.setStatus(
                        statusView,
                        "Multiple WAM speakers found. Tap Discover to choose one.",
                        MobileUi.StatusKind.INFO,
                    )
                }
            }

            is SpeakerTarget.ResolveOutcome.NotFound -> {
                val message = emptyScanMessage(outcome.scan)
                val stage = finalDiscoveryStage(outcome.scan)
                SpeakerStateStore.update {
                    it.copy(
                        discovery = stage,
                        status = discoveryStatus(stage),
                        lastError = message.takeIf { stage == SpeakerDiscoveryStage.FAILED },
                    )
                }
                MobileUi.setStatus(
                    statusView,
                    message,
                    if (stage == SpeakerDiscoveryStage.FAILED) {
                        MobileUi.StatusKind.ERROR
                    } else {
                        MobileUi.StatusKind.INFO
                    },
                )
            }

            SpeakerTarget.ResolveOutcome.Cancelled -> Unit
        }
    }

    /**
     * What to say when the sweep came back empty. Only a full sweep licenses
     * "not found"; a narrowed one has to admit it did not look, or the reader
     * goes hunting for a network problem that is not there.
     */
    private fun emptyScanMessage(scan: WamDiscovery.Scan): String = when (scan) {
        is WamDiscovery.Scan.Narrowed ->
            "Scanned ${scan.hosts} addresses around this phone. This Wi-Fi is a /${scan.prefixLength} " +
                "(${scan.subnetHosts} addresses), too wide to sweep, so a speaker outside that range " +
                "was not checked. Enter the IP manually."

        is WamDiscovery.Scan.Overlapping ->
            "Scanned ${scan.hosts} addresses, but ${scan.shared} of them exist on more than one " +
                "Wi-Fi network here and were checked on only one. Enter the IP manually."

        WamDiscovery.Scan.NoAddresses ->
            "This Wi-Fi has no other addresses to scan. Enter the speaker IP manually."

        WamDiscovery.Scan.NotRun ->
            "No Wi-Fi network available for discovery. Enter the speaker IP manually."

        is WamDiscovery.Scan.Full ->
            "No WAM speaker found on any of the ${scan.hosts} addresses on this Wi-Fi. " +
                "Enter the IP manually if discovery is blocked by the network."
    }

    private fun chooseDiscoveredSpeaker(speakers: List<WamDiscovery.Speaker>) {
        if (speakers.size == 1) {
            useDiscoveredSpeaker(speakers.single())
            return
        }
        val labels = speakers.map { "${it.ip} · ${it.source}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose WAM speaker")
            .setItems(labels) { _, which -> useDiscoveredSpeaker(speakers[which]) }
            .setNegativeButton("Cancel", null)
            .show()
        MobileUi.setStatus(
            statusView,
            "Found ${speakers.size} WAM speakers.",
            MobileUi.StatusKind.SUCCESS,
        )
    }

    private fun useDiscoveredSpeaker(speaker: WamDiscovery.Speaker) {
        if (discoveryExecutor.isShutdown) return
        MobileUi.setEnabled(discoverButton, false)
        MobileUi.setStatus(statusView, "Reading M5 identity at ${speaker.ip}…")

        discoveryExecutor.execute {
            val result = runCatching {
                SpeakerTarget.acceptDiscovered(applicationContext, speaker)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                MobileUi.setEnabled(discoverButton, true)
                discoveryOwnsStatus = false
                result.fold(
                    onSuccess = { resolution ->
                        MobileUi.setStatus(
                            statusView,
                            "Found WAM speaker at ${resolution.ip} via ${speaker.source}.",
                            MobileUi.StatusKind.SUCCESS,
                        )
                    },
                    onFailure = { error ->
                        MobileUi.setStatus(
                            statusView,
                            error.message ?: error.javaClass.simpleName,
                            MobileUi.StatusKind.ERROR,
                        )
                    },
                )
            }
        }
    }

    private fun testConnection() {
        if (RendererService.busy || RadioService.active) {
            Toast.makeText(
                this,
                "Stop renderer/radio playback before testing the M5 connection.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        if (discoveryExecutor.isShutdown) return

        cancelAutoDiscovery()
        MobileUi.setStatus(statusView, "Testing saved M5…")
        discoveryExecutor.execute {
            val saved = preferences.getString(
                RendererService.KEY_SPEAKER_IP,
                "",
            ).orEmpty().trim()
            val reachable = if (RendererService.isReasonableIpv4(saved)) {
                runCatching {
                    SpeakerTarget.withDiscoveryLock {
                        SamsungWamChannel.probe(applicationContext, saved)
                    }
                }.getOrDefault(false)
            } else {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (reachable) {
                    null -> MobileUi.setStatus(
                        statusView,
                        "No saved M5 yet. Run Discover first.",
                        MobileUi.StatusKind.INFO,
                    )
                    true -> MobileUi.setStatus(
                        statusView,
                        "M5 answered at " + saved + ".",
                        MobileUi.StatusKind.SUCCESS,
                    )
                    false -> MobileUi.setStatus(
                        statusView,
                        "No WAM response from " + saved + ". Try Discover.",
                        MobileUi.StatusKind.ERROR,
                    )
                }
            }
        }
    }

    private fun renderRadioStations() {
        if (!::radioStationsView.isInitialized) return
        val stations = RadioStationStore(this).all()
        val m5ArtworkByTuneInId = PhysicalPresetStore.current().allPresets
            .mapNotNull { preset ->
                val id = preset.mediaId?.trim()?.takeIf(String::isNotEmpty)
                val artwork = preset.thumbnail?.trim()?.takeIf(String::isNotEmpty)
                if (id != null && artwork != null) id to artwork else null
            }
            .toMap()
        radioStationsView.removeAllViews()
        stations.forEach { station ->
            radioStationsView.addView(
                savedRadioStationCard(
                    context = this,
                    station = station,
                    artworkUrl = station.artworkUrl
                        ?: station.tuneInId?.let(m5ArtworkByTuneInId::get),
                ) { playSavedStation(station) },
            )
        }
        if (stations.isEmpty()) {
            radioStationsView.addView(MobileUi.body(this, "No saved stations yet."))
        }
    }

    private fun renderRadioStationStatus() {
        if (!radioStatusFollowsStation || !::radioPresetStatusView.isInitialized) return
        val status = RadioService.lastStatus
        MobileUi.setStatus(radioPresetStatusView, status, radioStationStatusKind(status, RadioService.active))
    }

    private fun followRadioStation(alias: String) {
        RadioService.announceStart(alias)
        radioStatusFollowsStation = true
        renderRadioStationStatus()
    }

    private fun playSavedStation(station: MobileRadioStation) {
        followRadioStation(station.alias)
        startForegroundService(
            Intent(this, RadioService::class.java).apply {
                action = RadioService.ACTION_PLAY
                putExtra(RadioService.EXTRA_ALIAS, station.alias)
            },
        )
    }

    private fun toggleRenderer() {
        discoveryOwnsStatus = false
        if (RendererService.busy) {
            startService(
                Intent(this, RendererService::class.java).apply {
                    action = RendererService.ACTION_STOP
                },
            )
            MobileUi.setStatus(homeStatusView, "Stopping DLNA renderer…")
            refreshStatus()
        } else {
            startRenderer()
            MobileUi.setStatus(homeStatusView, "Starting DLNA renderer…")
        }
    }

    private fun startRenderer() {
        discoveryOwnsStatus = false
        cancelAutoDiscovery()
        val intent = Intent(this, RendererService::class.java).apply {
            action = RendererService.ACTION_START
        }
        startForegroundService(intent)
        MobileUi.setStatus(statusView, "Finding M5 and starting renderer…")
        refreshStatus()
    }

    private fun refreshStatus() {
        // External tile/widget starts also take over status from manual discovery.
        if (RendererService.busy) discoveryOwnsStatus = false
        val snapshot = SpeakerStateStore.current()
        val marker = when (RendererService.phase) {
            RendererService.Phase.RUNNING -> "●"
            RendererService.Phase.STARTING, RendererService.Phase.STOPPING -> "◐"
            RendererService.Phase.STOPPED -> "○"
        }
        if (!discoveryOwnsStatus) {
            val message = when {
                RendererService.busy -> "$marker ${RendererService.lastStatus}"
                snapshot.discovery == SpeakerDiscoveryStage.READY &&
                    preferences.getString(RendererService.KEY_SPEAKER_IP, "").orEmpty().trim() == snapshot.speakerIp ->
                    "● M5 ready" + snapshot.speakerIp?.let { " at $it" }.orEmpty()
                snapshot.discovery == SpeakerDiscoveryStage.READY ->
                    "○ Configured M5 changed; test the connection"
                snapshot.discovery == SpeakerDiscoveryStage.FAILED ->
                    "○ " + (snapshot.lastError ?: "M5 not found")
                snapshot.discovery == SpeakerDiscoveryStage.AMBIGUOUS ||
                    snapshot.discovery == SpeakerDiscoveryStage.NEEDS_VERIFICATION ->
                    "○ " + discoveryStatus(snapshot.discovery)
                snapshot.discovery == SpeakerDiscoveryStage.WAITING_FOR_WIFI ->
                    "○ Waiting for Wi-Fi…"
                else -> "$marker ${RendererService.lastStatus}"
            }
            val kind = when {
                RendererService.running ||
                    (!RendererService.busy && snapshot.discovery == SpeakerDiscoveryStage.READY) ->
                    MobileUi.StatusKind.SUCCESS
                !RendererService.busy && snapshot.discovery == SpeakerDiscoveryStage.FAILED ->
                    MobileUi.StatusKind.ERROR
                else -> MobileUi.StatusKind.INFO
            }
            MobileUi.setStatus(statusView, message, kind)
        }
        if (::homeDlnaButton.isInitialized) {
            homeDlnaButton.text = when (RendererService.phase) {
                RendererService.Phase.RUNNING -> "DLNA ● On"
                RendererService.Phase.STARTING -> "DLNA ◐ Starting…"
                RendererService.Phase.STOPPING -> "DLNA ◐ Stopping…"
                RendererService.Phase.STOPPED -> "DLNA ○ Off"
            }
            MobileUi.setToggleSelected(
                homeDlnaButton,
                selected = RendererService.phase == RendererService.Phase.RUNNING,
                transitioning = RendererService.transitioning,
            )
            MobileUi.setEnabled(homeDlnaButton, !RendererService.transitioning)
        }
        refreshSpeakerControlButtons()
    }

    private fun handleQuickAction(sourceIntent: Intent?) {
        if (!LauncherQuickActions.isTrusted(this, sourceIntent)) return
        val action = appQuickAction(
            sourceIntent?.action,
            sourceIntent?.getStringExtra(LauncherQuickActions.EXTRA_ALIAS),
        ) ?: return

        setIntent(
            Intent(sourceIntent).apply {
                this.action = Intent.ACTION_MAIN
                removeExtra(LauncherQuickActions.EXTRA_ALIAS)
                removeExtra(LauncherQuickActions.EXTRA_TOKEN)
            },
        )
        cancelAutoDiscovery()

        when (action) {
            is AppQuickAction.PlayStation -> {
                val station = RadioStationStore(this).all().firstOrNull {
                    it.alias.equals(action.alias, ignoreCase = true)
                }
                if (station == null) {
                    showDestination(MainDestination.RADIO)
                    Toast.makeText(this, "Station is no longer available.", Toast.LENGTH_SHORT).show()
                    return
                }
                showDestination(MainDestination.RADIO)
                followRadioStation(station.alias)
                startForegroundService(
                    Intent(this, RadioService::class.java).apply {
                        this.action = RadioService.ACTION_PLAY
                        putExtra(RadioService.EXTRA_ALIAS, station.alias)
                    },
                )
                MobileUi.setStatus(homeStatusView, "Starting ${station.alias}…")
            }

            AppQuickAction.Stop -> stopHomePlayback()

            AppQuickAction.Standby ->
                runSleepTimerAction { SleepTimerControls.standbyNow(applicationContext) }
        }
    }

    private fun stopHomePlayback(feedbackView: TextView = homeStatusView) {
        MobileUi.setStatus(feedbackView, "Stopping playback…")
        when {
            RadioService.active -> {
                startService(
                    Intent(this, RadioService::class.java).apply {
                        action = RadioService.ACTION_STOP
                    },
                )
            }

            RendererService.busy -> {
                startService(
                    Intent(this, RendererService::class.java).apply {
                        action = RendererService.ACTION_STOP
                    },
                )
            }

            else -> {
                startActivity(
                    Intent(this, TuneInActivity::class.java).apply {
                        action = TuneInActivity.ACTION_STOP_PLAYBACK
                    },
                )
            }
        }
    }

    private fun runSpeakerControl(
        action: SpeakerControls.Action,
        feedbackView: TextView = statusView,
    ) {
        if (controlExecutor.isShutdown || speakerControlRunning) return
        speakerControlRunning = true
        refreshSpeakerControlButtons()
        MobileUi.setStatus(feedbackView, "Sending speaker command…")

        controlExecutor.execute {
            val result = runCatching { SpeakerControls.perform(applicationContext, action) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                speakerControlRunning = false
                refreshSpeakerControlButtons()
                result.fold(
                    onSuccess = { outcome ->
                        when (outcome.destination) {
                            SpeakerControls.Destination.RADIO ->
                                showDestination(MainDestination.RADIO)
                            SpeakerControls.Destination.SETTINGS ->
                                showDestination(MainDestination.SETTINGS)
                            null -> Unit
                        }
                        val message = outcome.message
                            ?: if (outcome.destination == null) "Radio control sent." else null
                        if (message != null) {
                            MobileUi.setStatus(
                                feedbackView,
                                message,
                                if (outcome.destination == SpeakerControls.Destination.SETTINGS) {
                                    MobileUi.StatusKind.ERROR
                                } else {
                                    MobileUi.StatusKind.SUCCESS
                                },
                            )
                        }
                    },
                    onFailure = { error ->
                        MobileUi.setStatus(
                            feedbackView,
                            error.message ?: error.javaClass.simpleName,
                            MobileUi.StatusKind.ERROR,
                        )
                    },
                )
            }
        }
    }

    private fun refreshSpeakerControlButtons() {
        speakerControlButtons.forEach { (button, action) ->
            val allowed = SpeakerControls.rendererAllows(
                action,
                RendererService.phase,
                RendererService.holdsSpeaker,
            )
            MobileUi.setEnabled(button, allowed && !speakerControlRunning)
        }
    }

    private fun requestQuickSettingsTile(
        serviceClass: Class<out android.service.quicksettings.TileService>,
        label: String,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(
                this,
                "Add the WAM Bridge tile manually from Android Quick Settings.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        val statusBar = getSystemService(StatusBarManager::class.java)
        val component = ComponentName(this, serviceClass)
        val icon = Icon.createWithResource(this, R.drawable.ic_qs_tile)

        statusBar.requestAddTileService(
            component,
            label,
            icon,
            mainExecutor,
        ) { result ->
            val ready = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
            if (serviceClass == WamBridgeTileService::class.java) {
                preferences.edit().putBoolean("recovery_tile_ready", ready).apply()
            }
            Toast.makeText(
                this,
                if (ready) "$label ready." else "$label was not added.",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun confirmHideLauncher() {
        val recoveryReady = preferences.getBoolean("recovery_tile_ready", false)
        val message = if (recoveryReady) {
            "The launcher icon will disappear. Tap the WAM Bridge Quick Settings tile to start/stop the renderer; long-press it to reopen this screen."
        } else {
            "The launcher icon will disappear. Add the WAM Bridge Quick Settings tile first. Its long-press opens this screen even after the launcher icon is hidden."
        }

        AlertDialog.Builder(this)
            .setTitle("Hide launcher icon?")
            .setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Hide") { _, _ -> setLauncherVisible(false) }
            .show()
    }

    /**
     * The launcher alias, named exactly as the manifest declares it.
     *
     * **Do not rebuild this from `packageName`.** The alias is declared with an absolute name, so
     * it stays `trvny.wambridge.mobile.LauncherAlias` in every variant, while `packageName` is the
     * applicationId and a debug build suffixes that to `trvny.wambridge.mobile.debug`. Deriving one
     * from the other pointed the hide/show control at a component that does not exist, and
     * `setComponentEnabledSetting` on a missing component is a silent no-op - the button would have
     * looked fine and done nothing. Caught in review on the commit that added the suffix.
     */
    private fun launcherAliasComponent(): ComponentName =
        ComponentName(this, LAUNCHER_ALIAS_CLASS)

    private fun setLauncherVisible(visible: Boolean) {
        val launcher = launcherAliasComponent()
        packageManager.setComponentEnabledSetting(
            launcher,
            if (visible) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            },
            PackageManager.DONT_KILL_APP,
        )

        Toast.makeText(
            this,
            if (visible) "Launcher icon restored." else "Launcher icon hidden.",
            Toast.LENGTH_SHORT,
        ).show()
        refreshLauncherButton()
    }

    private fun isLauncherHidden(): Boolean {
        val launcher = launcherAliasComponent()
        return packageManager.getComponentEnabledSetting(launcher) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    private fun refreshLauncherButton() {
        launcherButton.text = if (isLauncherHidden()) {
            "Restore icon"
        } else {
            "Hide icon"
        }
    }
}
