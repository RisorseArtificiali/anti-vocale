package com.antivocale.app.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.antivocale.app.R
import com.antivocale.app.ui.components.PipTranscriptionView
import com.antivocale.app.ui.onboarding.TourStep
import com.antivocale.app.ui.onboarding.TourStepState
import com.antivocale.app.ui.onboarding.ReadingModeTourCard
import com.antivocale.app.ui.onboarding.tourCardModifier
import com.antivocale.app.ui.onboarding.TourOverlayCard
import com.antivocale.app.ui.onboarding.revealWhenRegistered
import com.antivocale.app.ui.onboarding.tourRevealable
import com.antivocale.app.ui.tabs.HistoryTab
import com.antivocale.app.ui.tabs.ModelTab
import com.antivocale.app.ui.tabs.SettingsTab
import com.antivocale.app.ui.viewmodel.LogsViewModel
import com.antivocale.app.ui.viewmodel.SettingsViewModel
import com.svenjacobs.reveal.Reveal
import com.svenjacobs.reveal.effect.dim.DimRevealOverlayEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.svenjacobs.reveal.RevealCanvas
import com.svenjacobs.reveal.revealable
import com.svenjacobs.reveal.rememberRevealCanvasState
import com.svenjacobs.reveal.rememberRevealState
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.platform.LocalContext
import com.antivocale.app.BuildConfig
import com.antivocale.app.data.ReleaseNotes
import com.antivocale.app.ui.components.WhatsNewDialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    startOnModelTab: Boolean = false,
    navigateToModel: Boolean = false,
    isInPipMode: Boolean = false,
    activityDestination: AppNavigation.Destination.SettingsRow? = null,
    onActivityDestinationConsumed: () -> Unit = {}
) {
    // PiP mode: show compact transcription view
    if (isInPipMode) {
        // An intent-derived destination arriving while in PiP cannot run (the
        // tab UI is not composed): consume it instead of firing a stale jump
        // on PiP exit.
        LaunchedEffect(activityDestination) {
            if (activityDestination != null) onActivityDestinationConsumed()
        }
        PipTranscriptionView()
        return
    }

    // TASK-768 review: the index is saveable too (process death and the
    // config changes the manifest does not handle must not strand the
    // user on History with every other tab's state restored).
    var selectedTabIndex by rememberSaveable {
        mutableIntStateOf(
            if (startOnModelTab) AppNavigation.TAB_INDEX_MODELS else AppNavigation.TAB_INDEX_HISTORY)
    }
    // TASK-768 review: ONE shared holder, remembered ABOVE the PiP branch so
    // a PiP round trip (which recomposes through the early return) keeps the
    // per-tab saved maps; each tab's state lives under its TAB_KEYS identity.
    val tabStateHolder = rememberSaveableStateHolder()
    val viewModel: LogsViewModel = hiltViewModel()
    val highlightTaskId by viewModel.highlightTaskId.collectAsState()

    // TASK-491: the first-install welcome tour (reveal coach marks over the
    // real UI). The preference is never version-keyed, so an update never
    // replays it. The overlay intercepts all taps while visible: a
    // transcription arriving mid-tour dismisses it (AC#3).
    val settingsViewModel: SettingsViewModel = hiltViewModel()
    val onboardingCompleted by settingsViewModel.onboardingCompleted.collectAsState()
    val revealCanvasState = rememberRevealCanvasState()
    val revealState = rememberRevealState()
    // TASK-1315: hoisted from a composable-local remember into
    // TourStepState so the debug SPI can read and advance the tour; the
    // rendering, the reveal drive and the user experience are unchanged.
    val tourStep by TourStepState.step.collectAsState()

    fun finishTour() {
        TourStepState.step.value = null
        settingsViewModel.setOnboardingCompleted()
    }

    LaunchedEffect(onboardingCompleted) {
        if (!onboardingCompleted && tourStep == null) {
            TourStepState.step.value = TourStep.Welcome
        }
    }

    // A transcription ARRIVING while the tour is up dismisses it (AC#3):
    // arrival-based, not time-based. Snapshot the active entry's taskId at
    // tour start; dismiss only when a DIFFERENT taskId appears.
    val activeEntry by viewModel.activeTranscription.collectAsState()
    var tourStartTaskId by remember { mutableStateOf<String?>(null) }
    // TASK-898: the two tourStep-keyed effects merged: the snapshot must
    // land before the dismissal check reads it, and effect ordering inside
    // one coroutine makes that explicit instead of an accident of
    // composition order.
    LaunchedEffect(tourStep) {
        if (tourStep != null) tourStartTaskId = activeEntry?.taskId
        val entry = activeEntry
        if (tourStep != null && entry != null && entry.taskId != tourStartTaskId) {
            finishTour()
        }
        // Drive the reveal: each step's key revealed on entry; steps that
        // target a specific tab switch to it first so the revealable exists.
        // TASK-1029: revealWhenRegistered everywhere: the tab switched this
        // frame has composed but not laid out when this effect body runs,
        // and a bare reveal() throws on the unregistered key (the 1.16.1
        // step-mash crash).
        when (val step = tourStep) {
            null -> revealState.hide()
            TourStep.Welcome -> revealState.revealWhenRegistered(TourStep.Welcome.key)
            TourStep.ModelsTab -> {
                selectedTabIndex = AppNavigation.TAB_INDEX_MODELS
                revealState.revealWhenRegistered(TourStep.ModelsTab.key)
            }
            TourStep.HistoryTab, TourStep.BrowseFab -> {
                selectedTabIndex = AppNavigation.TAB_INDEX_HISTORY
                revealState.revealWhenRegistered(step.key)
            }
            // TASK-1210: the picker reveals its OWN cutout (chained on the
            // tab row): the overlay card renders by the revealed key.
            TourStep.ReadingMode ->
                revealState.revealWhenRegistered(TourStep.ReadingMode.key)
        }
    }

    // TASK-929: the What's-New one-shot, ONCE per process (LaunchedEffect
    // in the root composable, never a recomposition-prone spot). A
    // versionCode the preference has never seen pops the release notes; a
    // fresh install records the running version instead (the first launch
    // is not an update: nothing is "new" yet, and the welcome tour owns
    // that moment). The popup writes the versionCode on dismissal, so the
    // same version never re-pops, rotation included. notesFor owns the
    // blank-language fallback (one rule, one entry point).
    val context = LocalContext.current
    var whatsNewNotes by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(Unit) {
        if (settingsViewModel.readWhatsNewLastShownVersion() == BuildConfig.VERSION_CODE) {
            return@LaunchedEffect
        }
        if (!settingsViewModel.readOnboardingCompleted()) {
            settingsViewModel.saveWhatsNewLastShownVersion(BuildConfig.VERSION_CODE)
            return@LaunchedEffect
        }
        val notes = ReleaseNotes.notesFor(
            settingsViewModel.currentLanguage.value,
            BuildConfig.VERSION_NAME,
            context.assets,
        )
        if (notes.isNotEmpty()) whatsNewNotes = notes
    }
    // Force Logs tab when a highlight signal arrives
    LaunchedEffect(highlightTaskId) {
        if (highlightTaskId != null) {
            selectedTabIndex = AppNavigation.TAB_INDEX_HISTORY
        }
    }

    // Switch to Model tab when a late navigation signal arrives
    // (e.g. user tapped "Go to Model tab" in the native-crash dialog).
    LaunchedEffect(navigateToModel) {
        if (navigateToModel) {
            selectedTabIndex = AppNavigation.TAB_INDEX_MODELS
        }
    }

    // TASK-486: the debug-SPI navigation signal (consumed exactly once; the
    // settings-scoped remainder is handed to the Settings tab).
    val testNav by TestNavigation.pending.collectAsState()
    // TASK-995: the antivocale://import deep link rides the same consume-once
    // shape (MainActivity captures; this effect routes it to the Models tab
    // through the NavRequest's importUrl slot).
    val deepLinkImport by DeepLinkImport.pending.collectAsState()
    var settingsNavRequest by remember { mutableStateOf<AppNavigation.NavRequest?>(null) }
    var modelsNavRequest by remember { mutableStateOf<AppNavigation.NavRequest?>(null) }

    // One routing rule for settings destinations, shared by the TEST_SPI
    // effect and production callers (the capped-transcript auto-save hint):
    // switch to the Settings tab and hand the destination to SettingsTab
    // through the consume-once NavRequest, never through the pending token
    // (its write side is debug-only by contract, AppNavigation KDoc). The
    // tab index DERIVES from TAB_KEYS (checked at load, AppNavigation), like
    // every other tab-switch site in this file. Accepted race (debug-only):
    // a TEST_SPI settings destination landing between a hint tap and
    // SettingsTab's composition overwrites the single in-flight NavRequest slot.
    // TASK-617 F9: navigateToTab is the switch site the callback-based
    // routings delegate to; the LaunchedEffect handlers below still assign
    // selectedTabIndex directly (idiomatic there, same constants). No
    // remember wrappers: strong skipping (on by default in the Compose
    // compiler we ship) already memoizes the capturing lambdas.
    fun navigateToTab(index: Int) {
        selectedTabIndex = index
    }

    fun openSettings(destination: AppNavigation.Destination, scroll: AppNavigation.ScrollDirective? = null) {
        navigateToTab(AppNavigation.TAB_INDEX_SETTINGS)
        settingsNavRequest = AppNavigation.NavRequest.next(destination, scroll)
    }

    // TASK-929/1212: the What's-New popup (composed here, after
    // [openSettings]: a link tap IS a dismissal that records the shown
    // version, then routes through the ONE settings rule).
    whatsNewNotes?.let { notes ->
        val recordShownAndDismiss = {
            whatsNewNotes = null
            settingsViewModel.saveWhatsNewLastShownVersion(BuildConfig.VERSION_CODE)
        }
        WhatsNewDialog(
            notes = notes,
            onDismiss = recordShownAndDismiss,
            links = WhatsNewLinks.forVersion(BuildConfig.VERSION_NAME),
            onOpenLink = { destination ->
                recordShownAndDismiss()
                openSettings(destination)
            },
        )
    }
    // TASK-625/632: an intent-derived destination (today: the settings-row
    // deep link) routes through the ONE openSettings rule, which switches
    // the tab and mints the NavRequest SettingsTab already consumes.
    LaunchedEffect(activityDestination) {
        val dest = activityDestination ?: return@LaunchedEffect
        onActivityDestinationConsumed()
        openSettings(dest)
    }
    LaunchedEffect(testNav) {
        val dest = testNav ?: return@LaunchedEffect
        TestNavigation.pending.value = null
        // TASK-815: the scroll spec (when the SPI validated it against the
        // destination) rides the same request.
        val scrollSpec = TestNavigation.pendingScroll.value
        TestNavigation.pendingScroll.value = null
        val scroll = AppNavigation.parseScrollSpec(scrollSpec)
        when (val parsed = AppNavigation.parse(dest)) {
            is AppNavigation.Destination.Tab -> selectedTabIndex = parsed.index
            // TASK-1159: the tab switch is deliberately NOT here; the
            // highlightTaskId effect above forces History so the token rides
            // the exact channel the notification body tap rides.
            is AppNavigation.Destination.HistoryRow -> viewModel.highlightLogEntry(parsed.taskId)
            is AppNavigation.Destination.ModelTarget -> {
                selectedTabIndex = AppNavigation.TAB_INDEX_MODELS
                modelsNavRequest = AppNavigation.NavRequest.next(parsed, scroll)
            }
            // TASK-1159: a catalog card reveal rides the same Models-tab
            // NavRequest lane as ModelTarget; the tab-side reveal (curated
            // exit + scroll) is ModelTab's own nav arm. No scroll extra
            // reaches here (the receiver rejects one on a non-scrollable
            // destination), so none is minted.
            is AppNavigation.Destination.ModelCard -> {
                selectedTabIndex = AppNavigation.TAB_INDEX_MODELS
                modelsNavRequest = AppNavigation.NavRequest.next(parsed)
            }
            is AppNavigation.Destination.SettingsSubPage,
            is AppNavigation.Destination.SettingsSection,
            is AppNavigation.Destination.SettingsRow -> openSettings(parsed, scroll)
            null -> Unit
        }
    }
    LaunchedEffect(deepLinkImport) {
        val url = deepLinkImport ?: return@LaunchedEffect
        DeepLinkImport.pending.value = null
        navigateToTab(AppNavigation.TAB_INDEX_MODELS)
        modelsNavRequest = AppNavigation.NavRequest.next(
            AppNavigation.Destination.ModelTarget(AppNavigation.MODEL_KEY_IMPORT, importUrl = url),
        )
    }

    // Logs tab is first since it is the primary use case (viewing transcription history)
    val tabs = listOf(
        // GH #94 / TASK-548(B): the capped-transcript auto-save hint
        // navigates to the export sub-page (TASK-543), where the folder
        // and format cards live.
        TabItem(R.string.logs_tab, Icons.Default.History) {
            HistoryTab(
                highlightTaskId = highlightTaskId,
                tourRevealState = revealState,
                // TASK-617: the chip's destination; rationale on the
                // HistoryTab parameter it pairs with.
                onOpenLanguageSetting = {
                    openSettings(AppNavigation.Destination.SettingsSection("transcription"))
                },
                onNavigateToSettings = {
                    openSettings(
                        AppNavigation.Destination.SettingsSubPage(
                            AppNavigation.SUBPAGE_KEY_EXPORT
                        )
                    )
                },
            )
        },
        TabItem(R.string.model_tab, Icons.Default.Storage) { ModelTab(onNavigateToSettings = { navigateToTab(AppNavigation.TAB_INDEX_SETTINGS) }, navRequest = modelsNavRequest, onNavConsumed = { modelsNavRequest = null }) },
        TabItem(R.string.settings_tab, Icons.Default.Settings) { SettingsTab(onNavigateToModelTab = { navigateToTab(AppNavigation.TAB_INDEX_MODELS) }, navRequest = settingsNavRequest, onNavConsumed = { settingsNavRequest = null }) }
    )

    RevealCanvas(
        modifier = Modifier.fillMaxSize(),
        revealCanvasState = revealCanvasState,
    ) {
        Reveal(
            revealCanvasState = revealCanvasState,
            revealState = revealState,
            // Lighter than the default 80% black: in dark mode that
            // makes the underlying app almost invisible (maintainer
            // feedback 2026-09-12).
            overlayEffect = DimRevealOverlayEffect(
                color = Color.Black.copy(alpha = 0.55f),
            ),
            onOverlayClick = {
                // Overlay tap advances to the next step: a dead-end dismissal
                // (or worse, finishing + persisting) on an accidental tap
                // would be the most common way to lose the tour.
                // TASK-1315 review: the decision reads the CAPTURED step, not
                // the collected delegate (a write through the holder is not
                // visible to `tourStep` in this composition pass): the last
                // step's overlay tap finishes the tour exactly like the old
                // remember delegate did.
                val current = tourStep
                val next = current?.nextOrNull()
                if (current == null || next == null) {
                    finishTour()
                } else {
                    TourStepState.step.value = next
                }
            },
            overlayContent = { key ->
                val step = TourStep.entries.firstOrNull { it.key == key }
                if (step != null) {
                    if (step == TourStep.ReadingMode) {
                        // TASK-1210: the final step is a picker, not a text
                        // card; Done saves the picked mode through the
                        // tour-quiet setter (no Settings uiState theater),
                        // Skip keeps the shipped default (NOTIFICATION).
                        ReadingModeTourCard(
                            preselected = settingsViewModel.currentReadingMode
                                .collectAsState().value,
                            modifier = tourCardModifier(this, step),
                            onDone = { mode ->
                                settingsViewModel.saveReadingModeFromTour(mode)
                                finishTour()
                            },
                            onSkip = { finishTour() },
                        )
                        return@Reveal
                    }
                    val isLast = step == TourStep.entries.last()
                    val nextStep = step.nextOrNull()
                    TourOverlayCard(
                        step = step,
                        isLast = isLast,
                        // TASK-508: the alignment modifier MUST be passed. It was
                        // dropped during the TASK-491 debug round and the card
                        // fell back to the library's default top-start placement,
                        // covering the tab row the tour teaches the user to tap.
                        modifier = tourCardModifier(this, step),
                        onNext = {
                            if (nextStep != null) {
                                TourStepState.step.value = nextStep
                            } else finishTour()
                        },
                        onSkip = { finishTour() },
                    )
                }
            },
        ) {
            // TASK-565: the removed TopAppBar provided the status-bar inset;
            // without it the TabRow sits under the status-bar icons.
            // TASK-605 (f): the horizontal safe-drawing half is NOT folded in
            // (landscape cutout overlap): needs a device trial before any
            // inset change; recorded here so it is not forgotten.
            Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
                // TASK-565 (maintainer): the app-name bar is gone. The
                // launcher, recents, and Settings > About carry the name;
                // the TabRow says where you are. The freed space is where
                // the History search field and the Models filter sit.

                // TASK-508: the Welcome cutout is the WHOLE tab row, not the
                // app title. The title's cutout sits above the TabRow, so a
                // card placed "under" it landed on top of the tabs (verified
                // on device: card y440-1100 covered the tab row y505-575).
                // Revealing the tab row highlights all three tabs - what the
                // intro step actually introduces - and Bottom placement then
                // puts the card safely below them.
                TabRow(
                    selectedTabIndex = selectedTabIndex,
                    // Two cutouts on the same row: the Welcome step's and
                    // the final picker's. The overlay card renders BY THE
                    // REVEALED KEY, so the ReadingMode step must reveal its
                    // OWN key or the Welcome card re-renders and the tour
                    // walks backward (found in the emulator trial: the walk
                    // cycled through the last four steps forever).
                    modifier = Modifier
                        .tourRevealable(TourStep.Welcome.key, revealState)
                        .tourRevealable(TourStep.ReadingMode.key, revealState),
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    tabs.forEachIndexed { index, tab ->
                        val tourKey = when (index) {
                            AppNavigation.TAB_INDEX_HISTORY -> TourStep.HistoryTab.key
                            AppNavigation.TAB_INDEX_MODELS -> TourStep.ModelsTab.key
                            else -> null
                        }
                        Tab(
                            selected = selectedTabIndex == index,
                            onClick = { selectedTabIndex = index },
                            text = { Text(stringResource(tab.titleResId)) },
                            icon = { Icon(tab.icon, contentDescription = stringResource(tab.titleResId)) },
                            modifier = tourKey?.let { Modifier.tourRevealable(it, revealState) } ?: Modifier,
                        )
                    }
                }

                Crossfade(
                    targetState = selectedTabIndex,
                    animationSpec = tween(durationMillis = 150)
                ) { index ->
                    // TAB_KEYS identity, not position: a future tab insertion
                    // must not swap saved state between tabs.
                    tabStateHolder.SaveableStateProvider(AppNavigation.TAB_KEYS[index]) {
                        tabs[index].content()
                    }
                }
            }
        }
    }
}

data class TabItem(
    val titleResId: Int,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val content: @Composable () -> Unit
)
