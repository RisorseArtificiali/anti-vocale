package com.antivocale.app

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.content.ContextCompat
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.service.StartupSweepGate
import com.antivocale.app.service.SuspendedRunRecovery
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.service.InferenceService
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.util.MemoryKillStartupCheck
import com.antivocale.app.ui.DeepLinkImport
import com.antivocale.app.ui.MainScreen
import com.antivocale.app.ui.TestNavigation
import com.antivocale.app.ui.theme.AntiVocaleTheme
import com.antivocale.app.ui.theme.TextScale
import com.antivocale.app.ui.theme.fromName
import com.antivocale.app.ui.theme.ThemeMode
import com.antivocale.app.ui.theme.ThemeType
import com.antivocale.app.ui.viewmodel.LogsViewModel
import com.antivocale.app.util.DeviceCompatibility
import com.antivocale.app.util.NativeCrashDetector
import dagger.hilt.android.AndroidEntryPoint
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.activity.viewModels
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var shareShortcutManager: ShareShortcutManager
    private val logsViewModel: LogsViewModel by viewModels()

    companion object {
        /** Intent extra: when true, the app opens on the Model tab. */
        const val EXTRA_NAVIGATE_TO_MODEL_TAB = "navigate_to_model_tab"

        /** Intent extra: taskId of a log entry to highlight (scroll-to + expand). */
        const val EXTRA_HIGHLIGHT_TASK_ID = "highlight_task_id"

        /** Intent extra: an [com.antivocale.app.ui.AppNavigation] ROW_KEYS value to scroll to and highlight. */
        const val EXTRA_NAVIGATE_TO_SETTINGS_ROW = "navigate_to_settings_row"

        private const val PIP_ASPECT_RATIO_NUMERATOR = 9
        private const val PIP_ASPECT_RATIO_DENOMINATOR = 16
    }

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    /** Observable PiP mode state for Compose. */
    private val _isInPipMode = MutableStateFlow(false)
    val isInPipMode: kotlinx.coroutines.flow.StateFlow<Boolean> = _isInPipMode.asStateFlow()

    /** When true, the app opens on the Model tab. Set by native-crash dialog or intent extra. */
    private val _navigateToModelTab = MutableStateFlow(false)

    /**
     * TASK-625/632: the intent-derived destination pending hand-off to
     * MainScreen (today: the memory-failure notification's settings row).
     * Null once consumed, so a second tap on the same notification
     * re-delivers instead of being deduped. Routed through MainScreen's ONE
     * openSettings rule, never a parallel channel.
     */
    private val _pendingIntentDestination =
        MutableStateFlow<AppNavigation.Destination.SettingsRow?>(null)

    /**
     * Parses the settings-row extra; null when absent or unknown. The extra
     * is removed ONCE READ either way (review: an unknown value left in place
     * is re-parsed by every later onNewIntent forever), and the pre-TASK-632
     * enum-name token ("MEMORY_PROTECTION") is accepted so a PendingIntent
     * recorded by the previously installed version still deep-links.
     */
    private fun takeSettingsRowExtra(intent: Intent): AppNavigation.Destination.SettingsRow? {
        val key = intent.getStringExtra(EXTRA_NAVIGATE_TO_SETTINGS_ROW) ?: return null
        intent.removeExtra(EXTRA_NAVIGATE_TO_SETTINGS_ROW)
        // "MEMORY_PROTECTION" was the old enum name; "memory_protection" is
        // the ROW_KEYS value both new writers use.
        val rowKey = when (key) {
            AppNavigation.ROW_KEY_MEMORY_PROTECTION, "MEMORY_PROTECTION" ->
                AppNavigation.ROW_KEY_MEMORY_PROTECTION
            else -> return null
        }
        return AppNavigation.Destination.SettingsRow(rowKey)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (!checkDeviceCompatibility()) return

        // TASK-552: the static Models shortcut delivers its extra as a
        // String (static-shortcut extras are string-only), while the
        // notification writers use a Boolean; both forms navigate.
        val startOnModelTab = intent.getBooleanExtra(EXTRA_NAVIGATE_TO_MODEL_TAB, false) ||
            intent.getStringExtra(EXTRA_NAVIGATE_TO_MODEL_TAB) == "true"
        if (startOnModelTab) intent.removeExtra(EXTRA_NAVIGATE_TO_MODEL_TAB)
        captureTestNavigation(intent)
        // TASK-995: antivocale://import?url=... one-tap imports. capture()
        // validates and consumes; anything malformed is dropped silently.
        DeepLinkImport.capture(intent)

        // If the previous process died from a native crash (e.g. sherpa-onnx
        // exit(255) from a corrupt model) or a low-memory kill, explain what happened.
        // TASK-426: the memory-limiter advisory posts from this foreground
        // context, not the Application: a post from a background process
        // start (cold race, a broadcast) is silently dropped on 13+ and
        // would consume the once-per-kill mark without ever being shown.
        // TASK-426 review: ONE exit-history read serves both startup checks
        // (this used to be two binder calls per onCreate, rotation included).
        val startupExits = NativeCrashDetector.recentExits(this)
        MemoryKillStartupCheck.run(this, startupExits)
        when (val crash = NativeCrashDetector.checkForRecentCrash(this, startupExits)) {
            is NativeCrashDetector.CrashCheckResult.NativeCrash -> {
                // If the user had NNAPI selected, the crash was likely the NNAPI driver:
                // auto-fallback to CPU so the app is usable on the next launch (issue #26).
                if (kotlinx.coroutines.runBlocking { preferencesManager.inferenceProvider.first() } == InferenceProvider.NNAPI) {
                    Log.w("MainActivity", "Native crash with NNAPI active, resetting to CPU")
                    kotlinx.coroutines.runBlocking { preferencesManager.saveInferenceProvider(InferenceProvider.CPU) }
                }
                // TASK-1409 B2-fix2 (rule C): the TinyASR attribution waits
                // for the startup sweep and reads THIS launch's outcome
                // ([SuspendedRunRecovery.lastLaunchCrashSetAsideDir]). The
                // old synchronous store read plus a 60 s window around the
                // death record raced the sweep's async write and expired
                // for a user who reopened two minutes late, showing the
                // corrupt/re-download advice for an intact pack; deciding
                // on the sweep's own verdict cannot mismatch the set-aside
                // it explains.
                lifecycleScope.launch {
                    StartupSweepGate.await()
                    if (isFinishing || isDestroyed) {
                        // Release the dedupe mark the synchronous check
                        // already wrote: this death's explanation has not
                        // been seen, and the recreated activity must be
                        // able to re-offer it.
                        NativeCrashDetector.unmarkNativeCrashShown(this@MainActivity, crash.timestamp)
                        return@launch
                    }
                    val attributedToTinyAsr =
                        SuspendedRunRecovery.lastLaunchCrashSetAsideDir != null
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.native_crash_title)
                        .setMessage(if (attributedToTinyAsr) {
                            R.string.native_crash_tinyasr_warning
                        } else {
                            R.string.native_crash_model_warning
                        })
                        .setPositiveButton(R.string.native_crash_go_to_model) { _, _ ->
                            _navigateToModelTab.value = true
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            is NativeCrashDetector.CrashCheckResult.LowMemory -> {
                AlertDialog.Builder(this)
                    .setTitle(R.string.oom_crash_title)
                    .setMessage(R.string.oom_crash_warning)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            NativeCrashDetector.CrashCheckResult.None -> { /* no-op */ }
        }

        // Handle notification highlight (cold start)
        val highlightTaskId = intent.getStringExtra(EXTRA_HIGHLIGHT_TASK_ID)
        if (highlightTaskId != null) {
            logsViewModel.highlightLogEntry(highlightTaskId)
            intent.removeExtra(EXTRA_HIGHLIGHT_TASK_ID)
        }

        // TASK-625: Settings row focus (cold start); removed so a later
        // configuration-change recreation does not replay the scroll.
        takeSettingsRowExtra(intent)?.let { _pendingIntentDestination.value = it }

        requestNotificationPermissionIfNeeded()
        setContent {
            // Collect theme preference and convert to ThemeType
            val themeName by preferencesManager.themePreference.collectAsState(initial = PreferencesManager.DEFAULT_THEME)
            val theme = try {
                ThemeType.valueOf(themeName)
            } catch (e: IllegalArgumentException) {
                ThemeType.DEFAULT
            }

            // Collect theme mode (System / Dark / Light) and convert to ThemeMode
            val themeModeName by preferencesManager.themeMode.collectAsState(initial = PreferencesManager.DEFAULT_THEME_MODE)
            val themeMode = try {
                ThemeMode.valueOf(themeModeName)
            } catch (e: IllegalArgumentException) {
                ThemeMode.SYSTEM
            }

            // TASK-576: collect the text-size step and convert to TextScale
            val textScaleName by preferencesManager.textScalePreference.collectAsState(initial = PreferencesManager.DEFAULT_TEXT_SCALE)
            val textScale = TextScale.fromName(textScaleName)

            // Observe PiP mode state
            val isInPip by _isInPipMode.collectAsState()

            // Observe late navigation signals (e.g. the native-crash dialog button)
            val navigateToModel by _navigateToModelTab.collectAsState()

            // TASK-625: the Settings row-focus signal, cleared after delivery
            val pendingIntentDestination by _pendingIntentDestination.collectAsState()

            // Observe transcription state and update PiP auto-enter params
            LaunchedEffect(Unit) {
                InferenceService.pipEligibleTranscribing.collect { pipEligible ->
                    updatePipParams(pipEligible)
                }
            }

            AntiVocaleTheme(brand = theme, mode = themeMode, textScale = textScale) {
                Surface(
                    // TASK-1159: debug-only, so uiautomator dumps can
                    // address testTagged nodes as resource ids. The whole
                    // semantics modifier is gated (not just the flag inside
                    // it): release composes no empty config node either.
                    // Dialog windows compose their own semantics roots, so
                    // a future dialog tag needs its own flag there.
                    modifier = if (BuildConfig.DEBUG) {
                        Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }
                    } else {
                        Modifier.fillMaxSize()
                    },
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainScreen(
                        startOnModelTab = startOnModelTab,
                        navigateToModel = navigateToModel,
                        isInPipMode = isInPip,
                        activityDestination = pendingIntentDestination,
                        onActivityDestinationConsumed = { _pendingIntentDestination.value = null }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-derive the dynamic long-press share shortcuts on every foreground:
        // converges any state change made outside the hooked sync sites (model
        // path swaps that keep the alias enabled). refresh() shifts itself to
        // Dispatchers.Default for the icon rasterization.
        lifecycleScope.launch { shareShortcutManager.refresh() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_HIGHLIGHT_TASK_ID)?.let {
            logsViewModel.highlightLogEntry(it)
        }
        takeSettingsRowExtra(intent)?.let {
            _pendingIntentDestination.value = it
            // Stripped inside takeSettingsRowExtra so the retained intent cannot
            // replay the deep link on a later configuration-change recreation.
        }
        captureTestNavigation(intent)
        DeepLinkImport.capture(intent)
    }

    /**
     * TASK-486: the debug-only TEST_SPI navigation bridge. The receiver
     * (debug source set) starts this activity with [TestNavigation.EXTRA_TEST_NAV];
     * release builds never see the extra, and this read is compiled out of
     * them entirely (BuildConfig.DEBUG is a constant false under R8).
     */
    private fun captureTestNavigation(intent: Intent) {
        if (!BuildConfig.DEBUG) return
        intent.getStringExtra(TestNavigation.EXTRA_TEST_NAV)?.let {
            intent.removeExtra(TestNavigation.EXTRA_TEST_NAV)
            TestNavigation.pending.value = it
            // TASK-815: the optional scroll spec rides the same broadcast.
            intent.getStringExtra(TestNavigation.EXTRA_TEST_NAV_SCROLL)?.let { scroll ->
                intent.removeExtra(TestNavigation.EXTRA_TEST_NAV_SCROLL)
                TestNavigation.pendingScroll.value = scroll
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // On API 26-30 (before setAutoEnterEnabled), manually enter PiP during transcription
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            InferenceService.pipEligibleTranscribing.value
        ) {
            enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        _isInPipMode.value = isInPictureInPictureMode
    }

    /**
     * Public method to enter PiP mode, callable from Compose via LocalContext.
     */
    fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(PIP_ASPECT_RATIO_NUMERATOR, PIP_ASPECT_RATIO_DENOMINATOR))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    /**
     * Updates PiP parameters — enables/disables auto-enter on API 31+.
     */
    private fun updatePipParams(isTranscribing: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setPictureInPictureParams(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(PIP_ASPECT_RATIO_NUMERATOR, PIP_ASPECT_RATIO_DENOMINATOR))
                    .setAutoEnterEnabled(isTranscribing)
                    .build()
            )
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    /**
     * Checks device hardware compatibility before allowing the app to proceed.
     * Shows a non-dismissible dialog if the device is unsupported.
     *
     * @return true if the device is compatible, false otherwise (activity should not proceed)
     */
    private fun checkDeviceCompatibility(): Boolean {
        val result = DeviceCompatibility.check(this)
        if (result is DeviceCompatibility.CheckResult.Compatible) return true

        val reason = (result as DeviceCompatibility.CheckResult.Incompatible).reason
        val message = when (reason) {
            is DeviceCompatibility.CheckResult.Reason.UnsupportedArchitecture ->
                getString(R.string.device_incompatible_arch)
            is DeviceCompatibility.CheckResult.Reason.InsufficientRam ->
                getString(R.string.device_incompatible_ram)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.device_incompatible_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .show()

        return false
    }
}
