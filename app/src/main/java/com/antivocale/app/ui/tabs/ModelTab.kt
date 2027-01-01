package com.antivocale.app.ui.tabs

import com.antivocale.app.transcription.LanguageFlags
import com.antivocale.app.util.launchDocumentPick
import android.annotation.SuppressLint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import android.net.Uri
import com.antivocale.app.transcription.ModelFamilyDetector
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.style.TextDecoration
import com.antivocale.app.R
import com.antivocale.app.ui.TestTags
import com.antivocale.app.ui.DeviceFitSuggestion
import com.antivocale.app.ui.MetricAwards
import com.antivocale.app.ui.variantMetricPlacementFor
import com.antivocale.app.ui.VariantMetricPlacement
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.DeepLinkImport
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.antivocale.app.data.ExternalCatalogRepository
import com.antivocale.app.data.ModelAccuracy
import com.antivocale.app.data.ModelDownloader
import com.antivocale.app.data.ExternalCatalog
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogDisplay
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogStringKeys
import com.antivocale.app.ui.components.MetricAwardChip
import com.antivocale.app.ui.components.VariantMetricLine
import com.antivocale.app.ui.components.toLinkAnnotatedString
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.service.InferenceService
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.transcription.descriptionFormatArgs
import com.antivocale.app.transcription.resourceTitlePair
import com.antivocale.app.transcription.Language
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Color
import com.antivocale.app.util.DeviceCompatibility
import com.antivocale.app.util.LanguageNames
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.ModelFamilySupport
import com.antivocale.app.transcription.AudioLimit
import com.antivocale.app.transcription.ModelInfoProvider
import com.antivocale.app.transcription.audioLimitForCatalogEntry
import com.antivocale.app.transcription.ModelVariant
import com.antivocale.app.transcription.SherpaModelDownloader
import androidx.compose.ui.text.style.TextOverflow
import com.antivocale.app.ui.components.ReadOnlyDropdownField
import com.antivocale.app.ui.components.DownloadButtonState
import com.antivocale.app.ui.components.RevisionNoticeUi
import com.antivocale.app.ui.components.DownloadProgressView
import com.antivocale.app.ui.components.InfoIconButton
import com.antivocale.app.ui.components.VariantOverflowMenu
import com.antivocale.app.ui.components.LanguageFilterBar
import com.antivocale.app.ui.components.ModelVariantCard
import com.antivocale.app.ui.components.ModelVariantCardState
import com.antivocale.app.ui.components.UnloadModelButton
import com.antivocale.app.ui.components.UseModelButton
import com.antivocale.app.ui.components.BenchmarkDialog
import com.antivocale.app.ui.components.DeleteConfirmationDialog
import com.antivocale.app.ui.components.DownloadConfirmationDialog
import com.antivocale.app.ui.components.ModelInfoOverlay
import com.antivocale.app.benchmark.BenchmarkState
import com.antivocale.app.ui.viewmodel.BenchmarkViewModel
import com.antivocale.app.ui.viewmodel.ModelViewModel
import com.antivocale.app.transcription.standaloneVariantTitle
import com.antivocale.app.ui.components.titleRes
import com.antivocale.app.ui.components.placeholderAwareStringResource
import com.antivocale.app.util.FeedbackHelper

/**
 * The ONE CTC-subtype to label mapping for this screen: the ambiguous-pick
 * dialog, the read-only field text, and the dropdown menu items all iterate
 * it, so a subtype added to [ModelFamilySupport.validModelTypes] surfaces
 * everywhere the moment it lands here (TASK-667 review: the previous three
 * hand copies missed omnilingual and paraformer between them).
 */
private val CTC_SUBTYPE_LABELS = listOf(
    ModelFamilySupport.CTC_TYPE_NEMO to R.string.external_ctc_subtype_nemo,
    ModelFamilySupport.CTC_TYPE_ZIPFORMER to R.string.external_ctc_subtype_zipformer,
    ModelFamilySupport.CTC_TYPE_OMNILINGUAL to R.string.external_ctc_subtype_omnilingual,
    ModelFamilySupport.CTC_TYPE_PARAFORMER to R.string.external_ctc_subtype_paraformer,
)

private fun <T> filterVariants(
    entries: List<T>,
    languageCode: String?,
    getCodes: (T) -> Set<String>
): List<T> {
    if (languageCode == null) return entries
    return entries.filter { languageCode in getCodes(it) }
}

/**
 * TASK-1222: the offering pipeline every language-filtered enumeration
 * composes, so the fit counts and the card list share ONE derivation (the
 * counts-match-by-construction invariant) and a new surface cannot apply
 * the language filter while silently skipping the deprecation filter.
 */
private fun offeredVariantsFor(
    entryId: String,
    diskPresent: Set<String>?,
    languageCode: String?,
): List<CatalogVariantUi> =
    filterVariants(
        CatalogVariantUi.offered(
            CatalogVariantUi.forEntry(entryId),
            diskPresent ?: emptySet(),
        ),
        languageCode,
    ) { it.supportedLanguageCodes }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelTab(
    viewModel: ModelViewModel = hiltViewModel(),
    benchmarkViewModel: BenchmarkViewModel = hiltViewModel(),
    onNavigateToSettings: () -> Unit = {},
    navRequest: AppNavigation.NavRequest? = null,
    onNavConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val activeBackendId by viewModel.activeBackendId.collectAsState()
    val activeModelLabel by viewModel.activeModelLabel.collectAsState()
    val catalogStates by viewModel.catalogStates.collectAsState()

    // TASK-1222 (Fable F2): per-entry disk-presence sets for the deprecation
    // filter. Structural Set equality is what makes these useful as remember
    // keys: a download progress tick rewrites variantDownloadStates (so the
    // outer map rebuilds every tick) but never changes these sets, and the
    // three remember sites below stay cold through a tick that used to
    // invalidate only through the whole-Map key.
    val diskPresentSets: Map<String, Set<String>> =
        catalogStates.mapValues { (_, state) -> state.diskPresentVariantNames }

    // Transcription active state — used to warn about destructive operations
    val isTranscribing by InferenceService.isTranscribing.collectAsState()
    var pendingModelSwitch by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showUnloadDialog by remember { mutableStateOf(false) }

    var showLitertLmUrlDialog by remember { mutableStateOf(false) }

    var modelInfoVariant by remember { mutableStateOf<ModelVariant?>(null) }
    var externalToDelete by remember { mutableStateOf<com.antivocale.app.data.ExternalModelRecord?>(null) }
    // Shared family selection + import options for both import paths (folder and URL).
    var externalImport by remember { mutableStateOf(ExternalImportUiState()) }

    // Folder picker launcher for external-model imports (OpenDocumentTree; SAF copy in the VM).
    // TASK-513: the picked folder is probed BEFORE importing. One family consumes
    // every file: auto-select it and report it with the detected chip (the
    // import fires immediately; the chip documents which family won). A
    // Whisper/Canary-shaped set is first narrowed by the folder name, and
    // only a still-ambiguous pick opens the chooser: detect then confirm,
    // never a silent family guess (GH #93). CTC is the one exception to
    // auto-import: its nemo/zipformer subtype changes the sherpa config and
    // a wrong pick dies at native load (exit 255, no import-time metadata
    // check), so a detected CTC opens the chooser for a conscious subtype
    // pick instead of importing with the stale UI default. (The manual URL
    // path keeps its subtype dropdown as the conscious pick; the in-flight
    // import itself is not cancellable, only the detect probe is.)
    val externalImportScope = rememberCoroutineScope()
    var detectedExternalFamily by remember { mutableStateOf<ModelFamily?>(null) }
    var ambiguousPick by remember { mutableStateOf<AmbiguousFamilyPick?>(null) }
    var bundlePick by remember { mutableStateOf<List<BundleZipPick>?>(null) }
    var detectJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun importFolder(picked: Uri, family: ModelFamily, ctcSubtype: String? = null) {
        // A chooser subtype is written back so the section dropdown (and a
        // follow-up manual import) starts from what the user chose.
        externalImport = if (ctcSubtype != null)
            externalImport.withFamily(family).copy(ctcModelType = ctcSubtype)
        else externalImport.withFamily(family)
        viewModel.importExternalFromFolder(
            context, picked, family,
            ctcModelType = ctcSubtype ?: externalImport.ctcModelType,
            options = externalImport.options(),
            languages = externalImport.languageCodes(),
        )
    }
    // TASK-925: the one-zip and chosen-zip branches share this entry (the
    // chooser tap runs it too, after the dialog state clears).
    fun importBundle(tree: Uri, bundle: Uri) {
        // TASK-761 hygiene (review F5): the folder picker persisted a read
        // grant; the import reads through the transient one, so release the
        // persisted slot before importing.
        com.antivocale.app.util.TreeUris.releasePersistableReadGrant(context, tree)
        viewModel.importExternalFromBundle(context, bundle)
    }
    fun routeDetection(picked: Uri, family: ModelFamily) {
        // The chip shows the detected family in every branch: for CTC it is
        // the surviving feedback if the user dismisses the subtype chooser.
        detectedExternalFamily = family
        if (family == ModelFamily.CTC) {
            ambiguousPick = AmbiguousFamilyPick(picked, listOf(ModelFamily.CTC))
        } else {
            importFolder(picked, family)
        }
    }
    // TASK-742 (GH #124): the offline-transfer share. The chosen target URI,
    // the pending export (model dir + metadata), and the launcher callback
    // that streams the bundle into the user-picked file.
    // TASK-742 (GH #124): the offline-transfer share. The remembered
    // pending write streams the bundle once the user picks a target.
    // TASK-763: the pending export travels as SAVEABLE primitives, not a
    // lambda (a config change while the picker is open used to null a
    // remembered lambda and drop the picked target silently). The variant
    // keys on its stable dirName; unresolvable state fails soft.
    var pendingExportDir by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportDirName by rememberSaveable { mutableStateOf<String?>(null) }
    val bundleExportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val dirPath = pendingExportDir
        val entryId = pendingExportEntryId
        val dirName = pendingExportDirName
        pendingExportDir = null; pendingExportEntryId = null; pendingExportDirName = null
        if (uri != null && dirPath != null && entryId != null && dirName != null) {
            val entry = BundledCatalog.byId(entryId)
            val variant = entry?.variants?.firstOrNull { it.dirName == dirName }
            if (entry == null || variant == null) {
                android.util.Log.w("ModelTab", "pending bundle export dropped: entry/variant no longer resolve")
            } else {
                viewModel.exportBundle(
                    uri, java.io.File(dirPath), entry,
                    CatalogVariantUi.of(entry.id, variant.name))
            }
        }
    }
    fun launchBundleExport(dir: java.io.File, entry: CatalogEntry, variant: CatalogVariantUi) {
        // TASK-761: the ViewModel owns the write (viewModelScope + IO).
        pendingExportDir = dir.path
        pendingExportEntryId = entry.id
        pendingExportDirName = variant.dirName
        launchDocumentPick(
            context, bundleExportPicker, exportFileName(entry.id, variant.variantName))
    }

    val externalFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let { picked ->
            // Some third-party/OEM pickers return a grant without the
            // persistable flag; the unguarded call would throw directly in
            // the callback (SettingsTab guards the identical call).
            com.antivocale.app.util.TreeUris.takePersistableReadGrant(context, picked)
            detectedExternalFamily = null
            ambiguousPick = null
            bundlePick = null
            // A rapid re-pick must not race the previous detect probe; the
            // import phase itself is not cancellable (viewModelScope).
            detectJob?.cancel()
            detectJob = externalImportScope.launch {
                // A broken grant can also fail the SAF listing itself; route
                // that through the import path so the error surfaces in the
                // snackbar instead of crashing the coroutine scope.
                val detection = runCatching {
                    viewModel.detectExternalFamily(context, picked)
                }.getOrElse {
                    android.util.Log.w("ModelTab", "folder detect failed for $picked", it)
                    ModelFamilyDetector.Result.Unknown
                }
                when (detection) {
                    is ModelFamilyDetector.Result.Detected ->
                        routeDetection(picked, detection.family)
                    is ModelFamilyDetector.Result.Ambiguous -> {
                        // The tree URI's last segment usually carries the
                        // folder name: "canary-180m" resolves without asking.
                        val narrowed = ModelFamilyDetector.narrow(
                            detection.candidates, picked.lastPathSegment)
                        if (narrowed != null) {
                            routeDetection(picked, narrowed)
                        } else {
                            ambiguousPick = AmbiguousFamilyPick(picked, detection.candidates)
                        }
                    }
                    ModelFamilyDetector.Result.Unknown -> {
                        // TASK-796 round 3 (maintainer): one import path,
                        // no family choice. A folder that is not itself a
                        // model dir may be where a bundle lives (Downloads,
                        // say). TASK-925 (GH #124 reopen 2): exactly one
                        // .zip child still imports as the bundle, but
                        // several zips is the user's call after all, as a
                        // one-tap chooser (the old fall-through to the
                        // folder import reported a misleading
                        // missing-files error). The scan runs in the VM on
                        // IO (review F1/F2); a broken grant must not
                        // escape this scope either.
                        val zips = runCatching {
                            viewModel.zipChildren(context, picked)
                        }.getOrElse { emptyList() }
                        when (zips.size) {
                            0 -> importFolder(picked, externalImport.family)
                            1 -> importBundle(picked, zips.first())
                            else -> bundlePick = zips.map { child ->
                                BundleZipPick(picked, child,
                                    viewModel.bundleZipDisplayName(context, child))
                            }
                        }
                    }
                }
            }
        }
    }

    // Snackbar host state for displaying errors
    val snackbarHostState = remember { SnackbarHostState() }

    // File picker launcher
    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { viewModel.onModelSelected(context, it) }
    }

    // Handle file picker event
    LaunchedEffect(viewModel.filePickerEvent) {
        viewModel.filePickerEvent.collect {
            launchDocumentPick(context, filePickerLauncher, arrayOf("*/*"))
        }
    }

    val scrollState = rememberScrollState()

    // TASK-365: set by the models:gemma nav token; the llm entry's positioned
    // callback fills the Ref (a PLAIN holder: writes cause no recomposition,
    // so the per-scroll-frame callbacks stay free) and the effect scrolls on
    // the armed request alone. positionInParent is the exact content offset
    // (the card is a direct child of the scrolled Column), so no container
    // math. TASK-1159 review: isAttached, the same guard the per-entry
    // reveal below carries. A fit or language filter that hides the llm
    // entry leaves DETACHED coordinates in the Ref; the reveal stays pending
    // instead of clearing the flag on a disposed node's stale offset.
    // TASK-1308: the armed value is the REQUEST identity (PendingReveal
    // carrying the NavRequest seq), never a bare boolean: a second
    // models:gemma while one is still pending is a state CHANGE, so the
    // effect re-keys and refires where a same-value write could not
    // relaunch it.
    var pendingGemmaReveal by remember { mutableStateOf<PendingReveal?>(null) }
    val gemmaRevealCoords = remember { arrayOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    LaunchedEffect(pendingGemmaReveal) {
        if (pendingGemmaReveal == null) return@LaunchedEffect
        when (val action = revealAction(gemmaRevealCoords[0], androidx.compose.ui.layout.LayoutCoordinates::isAttached)) {
            is RevealAction.ScrollAndConsume -> {
                pendingGemmaReveal = null
                scrollState.scrollTo(action.coords.positionInParent().y.toInt())
            }
            RevealAction.StayPending -> Unit
        }
    }
    // TASK-1159: the per-entry reveal the models:<entry id> nav token drives,
    // the gemma mechanism generalized (a plain coords map, no recomposition
    // on writes; the flag consumes only on success, so an entry that never
    // composes would leave it armed, which is exactly why the receiver
    // probes build-visibility BEFORE the activity start). The card has no
    // collapsed state: the reveal is the whole contract (the variant rows
    // are always composed when the card is).
    // TASK-1308: like gemma above, the armed state is the REQUEST identity
    // (PendingReveal with the NavRequest seq), so a repeat token for an
    // entry whose reveal is still pending re-keys the effect instead of
    // silencing it. isAttached rides inside the decision (an entry that
    // composed once and was then hidden by a filter leaves DETACHED
    // coordinates behind; the reveal stays pending, the documented
    // contract, never scrolls a disposed node's stale offset).
    var pendingCardReveal by remember { mutableStateOf<PendingReveal?>(null) }
    val entryRevealCoords =
        remember { mutableMapOf<String, androidx.compose.ui.layout.LayoutCoordinates>() }
    LaunchedEffect(pendingCardReveal) {
        val pending = pendingCardReveal ?: return@LaunchedEffect
        when (val action = revealAction(entryRevealCoords[pending.target], androidx.compose.ui.layout.LayoutCoordinates::isAttached)) {
            is RevealAction.ScrollAndConsume -> {
                pendingCardReveal = null
                scrollState.scrollTo(action.coords.positionInParent().y.toInt())
            }
            RevealAction.StayPending -> Unit
        }
    }
    val coroutineScope = rememberCoroutineScope()

    // Language filter state. TASK-685 (GH #112): the selection is persisted
    // (it is the first-run favorite-seed target), so a first-run seed or a
    // user choice survives tab switches and restarts; "All languages" clears
    // it by writing the explicit-clear value (""), never the untouched one.
    val filterLanguageCode by viewModel.modelFilterLanguage.collectAsState()

    // Auto-scroll when download error occurs (license requirement, auth error, etc.)
    // This scrolls to the error area so user can see what went wrong

    // TASK-373: a repo with exactly one .litertlm asset imports directly,
    // skipping the candidate picker.
    LaunchedEffect(uiState.litertLmCandidates.size) {
        if (uiState.litertLmCandidates.size == 1) {
            viewModel.importLitertLmFile(
                uiState.litertLmUrlInput, uiState.litertLmCandidates.first())
        }
    }

    // Collect one-time Snackbar events from ViewModel (Channel-based for guaranteed delivery)
    // The collector is a non-composable coroutine, so both strings
    // resolve here in composition.
    val authRequiredMessage = stringResource(R.string.model_requires_auth)
    val settingsActionLabel = stringResource(R.string.settings_action)
    LaunchedEffect(Unit) {
        viewModel.snackbarEvent.collect { event ->
            snackbarHostState.currentSnackbarData?.dismiss()
            when (event) {
                is ModelViewModel.SnackbarEvent.AuthRequired -> {
                    snackbarHostState.showSnackbar(
                        message = authRequiredMessage,
                        actionLabel = settingsActionLabel,
                        duration = SnackbarDuration.Long
                    ).let { result ->
                        if (result == SnackbarResult.ActionPerformed) {
                            onNavigateToSettings()
                        }
                    }
                }
                is ModelViewModel.SnackbarEvent.Message -> {
                    snackbarHostState.showSnackbar(
                        message = event.text,
                        duration = SnackbarDuration.Long
                    )
                }
            }
        }
    }

    // External-model delete confirmation dialog
    externalToDelete?.let { record ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { externalToDelete = null },
            title = { Text(stringResource(R.string.external_delete_confirm, record.displayName)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    externalToDelete = null
                    viewModel.deleteExternalModel(record)
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { externalToDelete = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    // TASK-373: litert-lm HF url import. URL entry first; when the repo offers
    // multiple .litertlm files the candidate picker follows.
    if (showLitertLmUrlDialog) {
        AlertDialog(
            onDismissRequest = { showLitertLmUrlDialog = false },
            title = { Text(stringResource(R.string.litertlm_import_from_url)) },
            text = {
                OutlinedTextField(
                    value = uiState.litertLmUrlInput,
                    onValueChange = { viewModel.updateLitertLmUrl(it) },
                    label = { Text(stringResource(R.string.litertlm_url_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.listLitertLmModels(uiState.litertLmUrlInput)
                        showLitertLmUrlDialog = false
                    },
                    enabled = uiState.litertLmUrlInput.isNotBlank() && !uiState.litertLmImporting,
                    // 2026-12-18 sweep: the busy gate holds this disabled
                    // through a multi-GB import.
                    colors = com.antivocale.app.ui.components.accessibleTextButtonColors(),
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showLitertLmUrlDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
    if (uiState.litertLmCandidates.size > 1) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissLitertLmCandidates() },
            title = { Text(stringResource(R.string.litertlm_pick_file)) },
            text = {
                Column {
                    uiState.litertLmCandidates.forEach { candidate ->
                        TextButton(
                            onClick = {
                                viewModel.importLitertLmFile(uiState.litertLmUrlInput, candidate)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                Text(candidate.fileName, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    com.antivocale.app.util.formatFileSize(candidate.sizeBytes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { viewModel.dismissLitertLmCandidates() }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // Unload model confirmation dialog
    if (showUnloadDialog) {
        AlertDialog(
            onDismissRequest = { showUnloadDialog = false },
            title = { Text(stringResource(R.string.dialog_unload_title)) },
            text = { Text(stringResource(R.string.dialog_unload_message, uiState.modelName)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.unloadModel()
                        showUnloadDialog = false
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.action_unload))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnloadDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // Model switch warning during active transcription
    if (pendingModelSwitch != null) {
        AlertDialog(
            onDismissRequest = {
                pendingModelSwitch = null
            },
            title = { Text(stringResource(R.string.dialog_transcription_active_title)) },
            text = { Text(stringResource(R.string.dialog_switch_model_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingModelSwitch?.invoke()
                        pendingModelSwitch = null
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.action_switch_anyway))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingModelSwitch = null
                }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // Benchmark dialog
    val benchmarkState by benchmarkViewModel.benchmarkState.collectAsState()
    val benchmarkTargetName by benchmarkViewModel.benchmarkTargetName.collectAsState()
    if (benchmarkState !is BenchmarkState.Idle || benchmarkTargetName.isNotEmpty()) {
        BenchmarkDialog(
            modelName = benchmarkTargetName,
            state = benchmarkState,
            onDismiss = { benchmarkViewModel.dismissBenchmark() },
            onCancel = { benchmarkViewModel.cancelBenchmark() },
            onRerun = {
                benchmarkViewModel.rerunBenchmark()
            }
        )
    }

    // Model info overlay
    val infoVariant = modelInfoVariant
    if (infoVariant != null) {
        ModelInfoOverlay(
            variant = infoVariant,
            info = ModelInfoProvider.getInfo(infoVariant),
            onDismiss = { modelInfoVariant = null }
        )
    }

    // TASK-846: SAVEABLE with an explicit key (the Settings subpage family
    // lesson, applied to the Models equivalent): a process death or
    // unhandled config change while this screen's flows are in flight must
    // re-compose the screen so pending results land in place; the explicit
    // key keeps the slot stable across future flag insertions.
    // TASK-815: the programmatic scroll riding a models:gemma nav request.

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(16.dp)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
        // Guarded model switch: warns if transcription is active
        val guardedSwitch: (() -> Unit) -> Unit = { action ->
            if (isTranscribing) {
                pendingModelSwitch = action
            } else {
                action()
            }
        }

        // TASK-1023: the recovery banner, FIRST thing in the tab body: it
        // is effectively a notification and outranks the controls
        // (maintainer direction). Renders in the curated view too: it
        // repairs imports, it does not browse the catalog.
        val wipedState by viewModel.externalModelState.collectAsState()
        if (wipedState.recoverableNames.isNotEmpty()) {
            WipedImportsBanner(
                names = wipedState.recoverableNames,
                onRecover = { viewModel.recoverWipedImports() },
                onForget = { viewModel.forgetWipedImports() },
            )
        }

        // TASK-1226 slice 3: the ONE revision-probe gesture (the
        // maintainer's mockup choice: the explicit action lives at the
        // Models-tab level, not inside an entry). Visible in the curated
        // view too: it inspects installed models, it does not browse the
        // catalog. Disabled while a sweep runs or an update is in flight
        // (a re-probe mid-update would clobber its notice).
        val revisionNotices by viewModel.revisionNotices.collectAsState()
        val checkingUpdates by viewModel.checkingUpdates.collectAsState()
        val updatesInFlight = revisionNotices.values.any { it is RevisionNoticeUi.InProgress }
        OutlinedButton(
            onClick = { viewModel.checkCatalogRevisions() },
            enabled = !checkingUpdates && !updatesInFlight,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (checkingUpdates) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(Icons.Default.Refresh, contentDescription = null)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.models_check_updates_action))
        }

        // TASK-1021 (trial round 2): the header stack (language filter,
        // tier line, active model, fit chips, summary) grew taller than one
        // screen-third on small phones; the whole block is now COLLAPSIBLE.
        // Collapsed leaves this one toggle row; expanded is everything as
        // before. The state survives tab switches and process death like
        // the filter itself.
        var modelsHeaderExpanded by rememberSaveable { mutableStateOf(true) }
        ModelHeaderCollapseToggle(expanded = modelsHeaderExpanded) {
            modelsHeaderExpanded = !modelsHeaderExpanded
        }
        // GH #70: curated "For your language" elevation. The language comes
        // from the UI configuration (the per-app locale when one is set, else
        // the system one): the reactive equivalent of
        // LocaleManager.effectiveLocale, so a locale change recomposes the
        // section. Two rules keep the mechanisms from stacking: an explicit
        // language-filter choice always beats the automatic curation (the
        // filter stays the primary tool), and one "Browse all languages" tap
        // returns to the universal tab for the rest of this tab visit (the
        // filter preference itself IS persisted since TASK-685, but clearing
        // it returns to the curation on the next tab entry).
        val curatedAppLanguage = LocalConfiguration.current.locales[0]?.language
        val curatedProfile =
            if (filterLanguageCode == null) CuratedProfiles.forLanguage(curatedAppLanguage) else null
        var browseAllModels by remember { mutableStateOf(false) }
        val showCuratedSection = curatedProfile != null && !browseAllModels
        // While the curation is on screen it IS the tab: the catalog and Gemma
        // sections hide behind "Browse all languages" (their installed models
        // still surface as fully functional cards inside the recommendations).
        val catalogEntriesVisible = if (showCuratedSection) emptyList() else viewModel.catalogEntries

        // TASK-1021: the device-fit suggestion filter, derived ONCE here
        // (outside the collapse guard: the list and the badge must react
        // with the header collapsed; an earlier edit kept a second copy
        // inside the expanded header whose shadowed fitFilterOn left the
        // chips toggling a state nothing read). Advisory only: it hides
        // nothing the user cannot reach ("Tutti i modelli" restores the
        // full catalog); on the HIGH band it does not exist at all. The
        // quality axis reads ModelAccuracy internally and NEVER renders
        // inline (TASK-658).
        val fitContext = LocalContext.current
        // TASK-1161: the Cohere entry hides when the runner binary is not
        // packaged in this build (release/nightly until the distribution
        // decision); static for the process lifetime, so remembered bare.
        val cohereRunnerPresent = remember(fitContext) {
            com.antivocale.app.transcription.OmniRunnerExecutor.runnerPresent(fitContext)
        }
        val fitTier = remember(fitContext) {
            DeviceCompatibility.ramTier(fitContext)
        }
        val fitBudgetMb = fitTier?.let { DeviceFitSuggestion.budgetMb[it] }
        // Default OFF (maintainer, trial round 2): the suggestion is an
        // opt-in discovery tool, never a pre-emptive limit - the TASK-631
        // principle applied to what the user SEES. At start the catalog is
        // whole (heavy models carry the badge); one tap on the chip narrows it.
        // TASK-1159: the selection now lives on the ModelsSurfaceState
        // process singleton (exposed through the ViewModel), the ONE owner
        // the debug readback can read without a mirror state. Deliberately
        // still not persisted: the advisory contract above is session-scoped.
        val fitFilterOn by viewModel.fitFilterOn.collectAsState()
        // The review round's rule, enforced at the DERIVATION instead of at
        // each consumer: everything below runs ONLY when a budget exists
        // (never on the HIGH band) AND the catalog view is on screen (in
        // curated mode the toggle would filter nothing and the summary
        // would count a list that is not rendered). The derivation is
        // remembered on its inputs so download progress ticks never
        // re-derive it; the asset parses once per process (ModelAccuracy's
        // own cache). Eligibility = the language filter AND the budget cut,
        // the same two gates the visible cards apply, so the counts match
        // the rendered entries by construction; the language is modern-coded
        // (iw->he) so it matches the catalog's codes.
        val fitActive = fitBudgetMb != null && !showCuratedSection
        val fitLanguageRaw = filterLanguageCode
            ?: LocalConfiguration.current.locales[0]?.language.orEmpty()
        val fitLanguage = DeviceFitSuggestion.orderingLanguage(fitLanguageRaw)
        val fitEligible: ((CatalogEntry) -> List<CatalogVariantUi>)? =
            if (!fitActive) null
            else remember(fitBudgetMb, fitLanguageRaw, filterLanguageCode, diskPresentSets) {
                { entry: CatalogEntry ->
                    offeredVariantsFor(entry.id, diskPresentSets[entry.id], filterLanguageCode)
                        .filter { DeviceFitSuggestion.fits(it.estimatedSizeMB, fitBudgetMb) }
                }
            }
        val fitMeasurements = if (fitEligible == null) null
            else remember(fitContext) { ModelAccuracy.load(fitContext) }
        // Both counts mirror the render loop's entry gates: the language
        // filter (the review finding: raw entry size counted
        // language-hidden entries) and the stub-build hide (the whistle
        // card absent from a stub build must not inflate the summary; the
        // rare orphan-cleanup card that still renders stays uncounted).
        val fitVisibleTotal = if (!fitActive) 0
            else remember(viewModel.catalogEntries, filterLanguageCode, cohereRunnerPresent, diskPresentSets) {
                viewModel.catalogEntries.count { entry ->
                    !BuiltInBackendIds.hiddenOnThisBuild(entry.id, cohereRunnerPresent) &&
                        offeredVariantsFor(entry.id, diskPresentSets[entry.id], filterLanguageCode).isNotEmpty()
                }
            }
        val fitEligibleCount = remember(viewModel.catalogEntries, fitEligible, cohereRunnerPresent) {
            if (fitEligible == null) 0
            else viewModel.catalogEntries.count {
                !BuiltInBackendIds.hiddenOnThisBuild(it.id, cohereRunnerPresent) && fitEligible(it).isNotEmpty()
            }
        }

        if (modelsHeaderExpanded) {
            LanguageFilterBar(
                selectedLanguageCode = filterLanguageCode,
                onLanguageSelected = { viewModel.setModelFilterLanguage(it) }
            )

            // TASK-996: the device RAM-class line, one honest frame for every
            // fit chip below (curated and full views share this header).
            DeviceTierLine()

            // TASK-786: states the active model once, right under the filter;
            // the dot pairs with the external cards' badge (catalog cards carry
            // the "Active" pill).
            activeModelLabel?.let { name ->
                MetaLineRow(
                    icon = Icons.Default.RadioButtonChecked,
                    tint = MaterialTheme.colorScheme.primary,
                    text = stringResource(R.string.models_active_model_line, name),
                )
            }

            // TASK-1021 (review): the chips render only when the derivation
            // is live; fitEligible is nulled in curated mode and on HIGH.
            if (fitEligible != null) {
                DeviceFitFilterRow(
                    suggested = fitFilterOn,
                    onToggle = { viewModel.setFitFilterOn(it) },
                )
                DeviceFitSummaryLine(
                    suggested = fitFilterOn,
                    inBandCount = fitEligibleCount,
                    totalCount = fitVisibleTotal,
                )
            }
        }
        if (showCuratedSection) {
            CuratedLanguageSection(
                profile = curatedProfile,
                viewModel = viewModel,
                benchmarkViewModel = benchmarkViewModel,
                catalogStates = catalogStates,
                activeBackendId = activeBackendId,
                isTranscribing = isTranscribing,
                guardedModelSwitch = guardedSwitch,
                onInfoClick = { modelInfoVariant = it },
                onBrowseAll = { browseAllModels = true },
                onExportBundle = ::launchBundleExport,
            )
        }

        // Unload Model button — only shown when model is actually loaded in memory
        if (uiState.status == ModelViewModel.ModelStatus.READY) {
            UnloadModelButton(
                onClick = { showUnloadDialog = true },
                isTranscribing = isTranscribing
            )
        }

        // Catalog-driven model sections (Parakeet, Whisper, Qwen3-ASR, Nemotron, GigaAM).
        // One generic section per catalog entry — all model-specific behavior lives in the
        // catalog, never in hard-coded per-model UI.
        // TASK-1021: with the suggestion filter on, entries whose variants
        // ALL sit outside the device budget leave the view (reachable via
        // "Tutti i modelli"); the remaining entries order by the suggestion
        // rule. fitEligible being live already implies the catalog view is
        // on screen (fitActive), so the curated conjunct folded into the
        // derivation; the measurements check stays because the type cannot
        // carry the implication.
        val catalogEntriesShown =
            if (fitEligible != null && fitFilterOn && fitMeasurements != null) {
                remember(viewModel.catalogEntries, fitLanguage, fitMeasurements, fitEligible) {
                    DeviceFitSuggestion.orderEntries(
                        viewModel.catalogEntries, fitLanguage, fitMeasurements, fitEligible,
                    )
                }
            } else {
                catalogEntriesVisible
            }
        catalogEntriesShown.forEach { entry ->
            // TASK-865/C: stub builds hide the Whistle card, EXCEPT when
            // on-disk cleanup work keeps the card on stub builds: the
            // variant card is the only removal surface (the startup cleaner
            // deliberately keeps current-named dirs), so hiding it would
            // strand up to 17 MB after a same-keystore flavor switch.
            // TASK-870 closes the stub-build corner of this exception: an
            // orphaned dir offers Clear, never a fresh download of an
            // unloadable engine. (A corrupted dir on a FULL build still
            // hits Idle; there the re-download is loadable, so benign.)
            if (BuiltInBackendIds.hiddenOnThisBuild(entry.id, cohereRunnerPresent)
                && !catalogStates[entry.id].hasCleanupWork()) return@forEach
            // F2: the per-entry set (not the whole catalogStates map) is the
            // key, so a progress tick on any entry never rebuilds this list.
            val entryDiskPresent = diskPresentSets[entry.id]
            val visibleVariants = remember(entry.id, filterLanguageCode, fitFilterOn, fitBudgetMb, entryDiskPresent) {
                val afterLanguage = offeredVariantsFor(entry.id, entryDiskPresent, filterLanguageCode)
                // One predicate with the eligibility lambda above (the
                // counts-match-by-construction invariant); a null budget
                // (HIGH band) fits everything, which is the advisory
                // contract, and the chips that could set fitFilterOn
                // there do not render.
                if (fitFilterOn) {
                    afterLanguage.filter { DeviceFitSuggestion.fits(it.estimatedSizeMB, fitBudgetMb) }
                } else afterLanguage
            }
            if (visibleVariants.isNotEmpty()) {
                CatalogModelSection(
                    viewModel = viewModel,
                    benchmarkViewModel = benchmarkViewModel,
                    entry = entry,
                    onExportBundle = ::launchBundleExport,
                    // TASK-365: the models:gemma reveal scrolls here. The
                    // positioned callback may fire BEFORE the nav flag lands
                    // (first layout precedes the broadcast's effect), so the
                    // coordinates are HELD and a LaunchedEffect on the flag
                    // performs the scroll when both exist.
                    // TASK-1159: the callback is now UNCONDITIONAL and fills
                    // the per-entry map the models:<entry id> reveal reads;
                    // the gemma write folds into the same callback so one
                    // modifier serves both tokens (TASK-898 still applies:
                    // onPlaced, not onGloballyPositioned; positionInParent
                    // does not change with scroll inside this Column).
                    modifier = Modifier.onPlaced { coords ->
                        entryRevealCoords[entry.id] = coords
                        if (BuiltInBackendIds.isLlm(entry.id)) {
                            gemmaRevealCoords[0] = coords
                        }
                    },
                    state = catalogStates[entry.id] ?: ModelViewModel.ModelEntryUiState(),
                    // TASK-1021: the heavy-model badge budget; null (HIGH
                    // band, curated mode, or the filter ON: the out-of-band
                    // card is simply absent then) renders no badge.
                    heavyFitBudgetMb = if (fitFilterOn) null else fitBudgetMb,
                    activeBackendId = activeBackendId,
                    isTranscribing = isTranscribing,
                    visibleVariants = visibleVariants,
                    guardedModelSwitch = guardedSwitch,
                    onInfoClick = { modelInfoVariant = it },
                )
                // TASK-365 (2b): the .litertlm import card, relocated VERBATIM
                // from the deleted Gemma sub-page (my placement call: directly
                // under the entry it belongs to; the maintainer's eye pending).
                if (BuiltInBackendIds.isLlm(entry.id)) {
                Card(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
                ) {
            Column(modifier = Modifier.padding(16.dp)) {
                // TASK-796 (approved mockup): title-only; the
                // TASK-779 de-jargoned text stays.
                Text(
            text = stringResource(R.string.litert_card_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
                )
                // TASK-796 trial round 2 (maintainer): the card
                // states what it is for before the buttons.
                Spacer(modifier = Modifier.height(4.dp))
                Text(
            stringResource(R.string.litert_card_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
            onClick = { viewModel.openFilePicker() },
            modifier = Modifier.fillMaxWidth()
                ) {
            ImportActionLabel(Icons.Default.FolderOpen, R.string.select_model_from_device)
                }
                OutlinedButton(
            onClick = { showLitertLmUrlDialog = true },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            enabled = !uiState.litertLmImporting,
            // 2026-12-18 sweep: a multi-GB import disables this for minutes.
            colors = com.antivocale.app.ui.components.accessibleOutlinedButtonColors(),
                ) {
            ImportActionLabel(Icons.Default.CloudDownload, R.string.litertlm_import_from_url)
                }
                if (uiState.litertLmImporting) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp
                )
                // TASK-384: spinner alone is silent for talkback users
                Text(
                    stringResource(R.string.litertlm_importing),
                    style = MaterialTheme.typography.bodySmall
                )
            }
                }
            }
                }

                }
            }
        }

        // TASK-681: the LAN-offload configured-service card. Not a catalog
        // entry and not downloadable: it exists only while the service is
        // enabled in Settings, and the endpoint line is its "model".
        val remoteOmnivoiceEndpoint by viewModel.remoteOmnivoiceEndpoint.collectAsState()
        remoteOmnivoiceEndpoint?.let { endpoint ->
            if (!showCuratedSection) {
                RemoteOmnivoiceServiceCard(
                    endpoint = endpoint,
                    isActive = BuiltInBackendIds.isRemoteOmnivoice(activeBackendId),
                    isTranscribing = isTranscribing,
                    onUse = { guardedSwitch { viewModel.useRemoteOmnivoice() } },
                )
            }
        }

        // Select Model Button - secondary option for local files.
        // SAF (OpenDocument) grants its own URI access, so no storage permission
        // Advanced section: manual model imports, collapsed by default to hide
        // complexity from users who just want the curated backends above.
        var advancedExpanded by remember { mutableStateOf(false) }
        // TASK-486: models:import must compose the import UI first: the
        // Advanced section renders its content only when expanded, so this
        // effect expands it and the section's own effect opens the catalog
        // dialog once it exists. Consumption is one-shot at the source (the
        // request is nulled by the FIRST consumer): a tab re-entry sees null
        // and cannot replay. Both levels act on the same request on purpose.
        LaunchedEffect(navRequest) {
            // TASK-617 F3: the stale debug gate is gone. No production writer
            // hands ModelTab a NavRequest today, and the gate made the
            // AppNavigation KDoc's release-posture contract false.
            val request = navRequest ?: return@LaunchedEffect
            when (request.destination) {
                is AppNavigation.Destination.ModelTarget -> {
                    // TASK-752 follow-up (maintainer directive: every reachable
                    // surface gets an SPI nav token): models:gemma consumes HERE
                    // and opens the Gemma sub-page, which overlays the tab and
                    // needs the Advanced section neither to open nor to render
                    // (expanding here would leak a state change on back-out).
                    // models:import stays consumed one level down and expands
                    // Advanced because the catalog dialog only composes then.
                    if (request.destination.key == AppNavigation.MODEL_KEY_GEMMA) {
                        // TASK-365 (maintainer nudge): the sub-page is gone; the
                        // token now SCROLLS the main list to the folded entry
                        // (the reveal consumes the coordinates the entry's
                        // positioned callback fills below) instead of
                        // swallowing silently.
                        // TASK-1308: armed with the request's seq identity.
                        pendingGemmaReveal = PendingReveal(request.seq, AppNavigation.MODEL_KEY_GEMMA)
                        // The curated view hides the catalog list (and with it the
                        // llm entry): the token means SHOW me the entry, so leave
                        // the curated mode too (and the reveal can never stay
                        // armed: the entry composes immediately after).
                        browseAllModels = true
                        onNavConsumed()
                    } else {
                        advancedExpanded = true
                    }
                }
                is AppNavigation.Destination.ModelCard -> {
                    // TASK-1159: the models:<entry id> reveal, the gemma
                    // semantics generalized. The curated view hides the
                    // catalog list, so the token means SHOW me the entry and
                    // leaves it like gemma does. The reveal consumes HERE (a
                    // catalog card has no second-level consumer, unlike
                    // models:import's dialog). The card has no collapsed
                    // state: scrolling it into view IS the expansion. Two
                    // script-side gates can still hide the entry and leave
                    // the reveal pending (the isAttached guards below): the
                    // language filter (clear it with op=set
                    // model_filter_language) and the device-fit chip, which
                    // has NO scripted clear (it is read-only over the SPI;
                    // only the "Tutti i modelli" tap or a fresh process
                    // restores it), so a trial toggling it must restore it
                    // by tap before relying on this token.
                    browseAllModels = true
                    pendingCardReveal = PendingReveal(request.seq, request.destination.entryId)
                    onNavConsumed()
                }
                else -> Unit
            }
        }
        // TASK-746 (review F1): the Gemma downloads now live behind this
        // collapse, so a download in flight (or failed) must expand it: the
        // progress/cancel/error UI otherwise composes nowhere, and the
        // error auto-scroll above scrolls to a collapsed button. Fires on
        // the transition only; the user can collapse again freely.
        Column(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { advancedExpanded = !advancedExpanded },
                modifier = Modifier.fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp)
            ) {
                Icon(
                    if (advancedExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(stringResource(R.string.model_advanced_section))
                    Text(
                        stringResource(R.string.model_advanced_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
            }

            if (advancedExpanded) {
                // Semantic grouping: LiteRT-LM (Gemma) and ONNX (sherpa) are
                // distinct ecosystems, each with its own import flow.
                Text(
                    stringResource(R.string.external_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 12.dp, bottom = 2.dp)
                )
                // TASK-745: what "external" means, stated where the word
                // appears (the maintainer's morning trial).
                Text(
                    stringResource(R.string.external_section_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                // Maintainer direction (2026-10-07 road test): a section
                // lead-in, ABOVE the import flows, so "the list below"
                // covers them, the imported models, and the catalog dialog
                // the link import opens (as a list caption under the
                // buttons it described a dialog that sits above it).
                Text(
                    text = stringResource(R.string.external_models_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp)
                )

                // ONNX (sherpa): the section Card carries the header; no
                // separate label needed here.
                ExternalModelsSection(
            navRequest = navRequest,
            onNavConsumed = onNavConsumed,
                    viewModel = viewModel,
                    activeBackendId = activeBackendId,
                    folderPicker = {
                        launchDocumentPick(context, externalFolderPicker, null)
                    },
                    detectedFamily = detectedExternalFamily,
                    selection = externalImport,
                    onSelectionChange = { externalImport = it; detectedExternalFamily = null },
                    onDeleteRequest = { externalToDelete = it },
                    onBenchmark = { record ->
                        benchmarkViewModel.startBenchmark(
                            record.backendId, record.dir, record.displayName)
                    },
                )

                if (ambiguousPick != null) {
                    // TASK-513 (GH #93): the folder shape fits more than one
                    // family and the folder name did not resolve it; the
                    // user picks, the import runs with the choice. A CTC
                    // pick (offered here for detected-CTC sets and
                    // CTC-bearing ambiguous sets) splits into its
                    // sherpa subtypes: the subtype decides the config and a
                    // wrong guess dies at native load, so it is never taken
                    // from a default.
                    AlertDialog(
                        onDismissRequest = { ambiguousPick = null },
                        title = { Text(stringResource(R.string.external_family_pick_title)) },
                        text = {
                            Column {
                                ambiguousPick?.candidates?.forEach { family ->
                                    if (family == ModelFamily.CTC) {
                                        // Every subtype, from the screen's ONE
                                        // mapping: the subtype decides the config and
                                        // a wrong guess dies at native load, so every
                                        // valid one is offered.
                                        CTC_SUBTYPE_LABELS.forEach { (subtype, labelRes) ->
                                            TextButton(onClick = {
                                                val picked = ambiguousPick?.uri
                                                ambiguousPick = null
                                                picked?.let { importFolder(it, family, subtype) }
                                            }) { Text(stringResource(labelRes)) }
                                        }
                                    } else {
                                        TextButton(onClick = {
                                            val picked = ambiguousPick?.uri
                                            ambiguousPick = null
                                            picked?.let { importFolder(it, family) }
                                        }) { Text(familyLabel(family)) }
                                    }
                                }
                            }
                        },
                        confirmButton = {},
                        dismissButton = {
                            TextButton(onClick = { ambiguousPick = null }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        },
                    )
                }

                if (bundlePick != null) {
                    // TASK-925 (GH #124 reopen 2): the picked folder holds
                    // several .zip bundles; a row's tap imports that one,
                    // dismiss cancels with nothing imported.
                    fun dismissBundleChooser() {
                        // TASK-933: the non-consuming exits give the pick's
                        // persisted read grant back, the same TASK-761
                        // hygiene the consuming paths enforce through
                        // importBundle. Every row shares the one picked
                        // tree, so its single release covers the chooser.
                        bundlePick?.firstOrNull()?.let {
                            com.antivocale.app.util.TreeUris.releasePersistableReadGrant(context, it.treeUri)
                        }
                        bundlePick = null
                    }
                    AlertDialog(
                        onDismissRequest = { dismissBundleChooser() },
                        title = { Text(stringResource(R.string.external_bundles_pick_title)) },
                        text = {
                            Column {
                                Text(stringResource(R.string.external_bundles_pick_subtitle))
                                bundlePick?.forEach { pick ->
                                    TextButton(onClick = {
                                        bundlePick = null
                                        importBundle(pick.treeUri, pick.zipUri)
                                    }) { Text(pick.name) }
                                }
                            }
                        },
                        confirmButton = {},
                        dismissButton = {
                            TextButton(onClick = { dismissBundleChooser() }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        },
                    )
                }
            }
        }

        // Extra spacer to ensure downloading card can be fully scrolled into view
        Spacer(modifier = Modifier.height(200.dp))
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 24.dp)
        ) { snackbarData ->
            AnimatedVisibility(
                visible = true,
                enter = slideInVertically(
                    initialOffsetY = { it },
                    animationSpec = spring(dampingRatio = 0.75f, stiffness = 300f)
                ) + fadeIn(animationSpec = spring(dampingRatio = 0.75f, stiffness = 300f)),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut()
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    modifier = Modifier.padding(4.dp)
                ) {
                    // TASK-379: the default SnackbarHost launches performAction()
                    // in a scope; ours must too or the Settings action is dead.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp)
                    ) {
                        Text(
                            text = snackbarData.visuals.message,
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 8.dp),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        snackbarData.visuals.actionLabel?.let { actionLabel ->
                            TextButton(
                                onClick = { coroutineScope.launch { snackbarData.performAction() } }
                            ) {
                                Text(text = actionLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ==================== Curated language section (GH #70) ====================

/** Bundled community-index snapshot the curated profiles resolve against. */
private val CURATED_COMMUNITY_INDEX = ExternalCatalogRepository.BUNDLED_INDEX

/**
 * The "For your language" elevation (GH #70): the profile's ranked
 * recommendations, each rendered as the reason line plus the same card the
 * universal tab shows (bundled entries) or a one-tap import card (community
 * entries), closed by the community-input link and the "Browse all
 * languages" escape.
 */
@Composable
private fun CuratedLanguageSection(
    profile: CuratedProfiles.Profile,
    viewModel: ModelViewModel,
    benchmarkViewModel: BenchmarkViewModel,
    catalogStates: Map<String, ModelViewModel.ModelEntryUiState>,
    activeBackendId: String,
    isTranscribing: Boolean,
    guardedModelSwitch: (() -> Unit) -> Unit,
    onInfoClick: (ModelVariant) -> Unit,
    onBrowseAll: () -> Unit,
    onExportBundle: ((java.io.File, CatalogEntry, CatalogVariantUi) -> Unit)? = null,
) {
    val context = LocalContext.current
    // Community references resolve against the BUNDLED index snapshot: static
    // data (no fetch at render time) that a catalog-URL override cannot
    // rewrite. A name that vanished from the snapshot drops its row (the
    // CuratedProfilesTest contract keeps the seeds resolvable).
    val communityIndex = remember {
        runCatching {
            context.assets.open(CURATED_COMMUNITY_INDEX)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
            ?.let { ExternalCatalog.parseIndex(it).associateBy { entry -> entry.name } }
            ?: emptyMap()
    }
    // TASK-675: a model demoted for silent decodes is not a recommendation.
    // Its card (with the honest line) stays reachable through "Browse all
    // languages", and re-selecting it there clears the demotion.
    val demotedBackendIds by viewModel.demotedBackendIds.collectAsState()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // TASK-796 (approved mockup): the star is gone; the heading's own
        // semantics mark stays.
        Text(
            text = stringResource(R.string.curated_section_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )

        profile.recommendations.forEach { recommendation ->
            when (recommendation) {
                is CuratedProfiles.Recommendation.Bundled -> {
                    // TASK-675: skip demoted entries (see demotedBackendIds above).
                    if (recommendation.entryId in demotedBackendIds) return@forEach
                    // No profile recommends whistle today; a future one
                    // inherits the hide (a curated card would offer the
                    // download, which the present-state exception above
                    // deliberately does not extend here). TASK-1161: the
                    // same hide covers a Cohere recommendation on builds
                    // without the runner binary.
                    if (BuiltInBackendIds.hiddenOnThisBuild(
                            recommendation.entryId,
                            com.antivocale.app.transcription.OmniRunnerExecutor
                                .runnerPresent(context),
                        )
                    ) return@forEach
                    val entry = BundledCatalog.byId(recommendation.entryId)
                    val variants = entry?.let {
                        CatalogVariantUi.offered(
                            CatalogVariantUi.forEntry(it.id),
                            catalogStates[it.id]?.diskPresentVariantNames ?: emptySet(),
                        ).filter { variant ->
                            recommendation.variantNames == null ||
                                variant.variantName in recommendation.variantNames
                        }
                    }
                    if (entry != null && !variants.isNullOrEmpty()) {
                        CuratedWhyLine(whyResId = recommendation.whyResId)
                        CatalogModelSection(
                            viewModel = viewModel,
                            benchmarkViewModel = benchmarkViewModel,
                            entry = entry,
                            state = catalogStates[entry.id] ?: ModelViewModel.ModelEntryUiState(),
                            activeBackendId = activeBackendId,
                            isTranscribing = isTranscribing,
                            visibleVariants = variants,
                            guardedModelSwitch = guardedModelSwitch,
                            onInfoClick = onInfoClick,
                            // TASK-924 device trial: the curated section never
                            // wired the export hook (pre-924 its gate made
                            // that invisible for transferable types too), so
                            // a present curated card offered no Export.
                            onExportBundle = onExportBundle,
                        )
                    }
                }
                is CuratedProfiles.Recommendation.Community ->
                    communityIndex[recommendation.catalogName]?.let { catalogEntry ->
                        CuratedWhyLine(whyResId = recommendation.whyResId)
                        CuratedCommunityCard(
                            entry = catalogEntry,
                            viewModel = viewModel,
                        )
                    }
            }
        }

        // The community-input angle of GH #70: curation invites suggestions.
        Text(
            text = stringResource(R.string.curated_suggest_model),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable(role = Role.Button) {
                    FeedbackHelper.openUrlOrToast(
                        context, CuratedProfiles.SUGGESTION_ISSUE_URL)
                }
                .padding(vertical = 4.dp),
        )

        OutlinedButton(
            onClick = onBrowseAll,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp),
        ) {
            Icon(Icons.Default.ExpandMore, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.curated_browse_all))
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}

/** One recommendation's reason line, rendered above its card. */
@Composable
private fun CuratedWhyLine(@StringRes whyResId: Int) {
    Text(
        text = stringResource(whyResId),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/**
 * In-flight external-import state, shared by the Advanced section and the
 * curated community cards: the file-progress row while importing (TASK-398:
 * same progress widget as catalog downloads, so a stalled import is visible
 * instead of a static label) and the persistent error line on failure. Idle
 * renders nothing.
 */
@Composable
private fun ExternalImportStateView(
    state: ModelViewModel.ExternalImportState,
    // TASK-969 level 2: the Retry affordance renders at the ONE canonical
    // home (the import section) so a shared error state cannot stack N
    // identical buttons under every community card that also shows it.
    allowRetry: Boolean = false,
    // TASK-979: the in-flight import's cancel handle.
    onCancel: () -> Unit = {},
) {
    when (state) {
        is ModelViewModel.ExternalImportState.Importing -> Column(
            modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.fileCount > 0)
                        stringResource(
                            R.string.external_importing_file,
                            state.fileName, state.fileIndex + 1, state.fileCount)
                    else
                        stringResource(R.string.external_importing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // TASK-979: the missing abort. Built-in downloads always
                // had one; a multi-GB community import on mobile data was
                // unstoppable except by killing the app. Prompt on the
                // download path (the 971 cooperative seam); the cancelled
                // URL import then offers the SAME Retry a failed one does
                // (a from-scratch re-dispatch; see cancelExternalImport).
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
            if (state.fileCount > 0) {
                DownloadProgressView(
                    downloadState = DownloadState.Downloading(
                        bytesDownloaded = state.bytes,
                        totalBytes = state.totalBytes,
                        // progressPercent is the 0..100 scale (ResumeDownloadHelper convention)
                        progressPercent = state.progress * 100,
                    ),
                    downloadProgress = state.progress,
                )
            }
        }
        is ModelViewModel.ExternalImportState.Error -> TerminalImportLine(
            // Unbounded on purpose: this line is the failure detail a user
            // debugging the flaky-network scenario needs in full (the
            // review pass caught a maxLines cap sneaking in with the row
            // layout; the button goes BELOW instead).
            text = stringResource(R.string.external_import_failed, state.message),
            color = MaterialTheme.colorScheme.error,
            retry = if (allowRetry) state.retry else null,
        )
        is ModelViewModel.ExternalImportState.Cancelled -> TerminalImportLine(
            // TASK-979: the bare cancelled line, NOT the "Import failed:"
            // wrapper or the error color (the review pass caught the
            // failure template swallowing the cancel: the user chose to
            // stop, nothing broke).
            text = state.message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            retry = if (allowRetry) state.retry else null,
        )
        else -> {}
    }
}

/**
 * TASK-969/979: the ONE terminal shape both import end-states render (the
 * review pass caught the two near-duplicate Columns drifting): an
 * unbounded line in the state's color, with the shared retry button
 * below when the state carries one.
 */
@Composable
private fun TerminalImportLine(text: String, color: Color, retry: (() -> Unit)?) {
    Column(modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth()) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
        if (retry != null) {
            RetryTextButton(retry, Modifier.align(Alignment.End))
        }
    }
}

/**
 * TASK-969/979: the ONE retry button both terminal import states render
 * (Error and Cancelled share it; the review pass caught the two inline
 * copies drifting into near-duplicate territory). The dispatch window
 * between tap and the Importing flip still reads the terminal state, so a
 * second tap would enqueue a duplicate multi-GB import; the state-keyed
 * flag disables the button until the state actually moves (review
 * finding). The label reuses the tab's existing localized Retry string
 * (a fifth near-copy retry string was a review finding).
 */
@Composable
private fun RetryTextButton(retry: () -> Unit, modifier: Modifier) {
    var retryDispatched by androidx.compose.runtime.remember(retry) {
        androidx.compose.runtime.mutableStateOf(false)
    }
    TextButton(
        onClick = {
            retryDispatched = true
            retry()
        },
        enabled = !retryDispatched,
        modifier = modifier,
    ) {
        Text(stringResource(R.string.external_catalog_retry))
    }
}

/**
 * One community-catalog recommendation: the index entry as a compact card
 * with a one-tap import (the same import the catalog dialog runs) and the
 * shared import progress/error state.
 */
@Composable
private fun CuratedCommunityCard(
    entry: ExternalCatalog.CatalogEntry,
    viewModel: ModelViewModel,
) {
    val importState by viewModel.externalImportState.collectAsState()
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                // Catalog pick: the entry's metadata (languages for both
                // dialects per importExternalFromCatalogEntry, plus the
                // schema-1 name/licence/streaming transport) rides the import.
                onClick = { viewModel.importExternalFromCatalogEntry(entry) },
                enabled = importState !is ModelViewModel.ExternalImportState.Importing,
                // 2026-12-18 sweep: whole-import disabled window.
                colors = com.antivocale.app.ui.components.accessibleButtonColors(),
            ) {
                Icon(Icons.Default.CloudDownload, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.external_import))
            }
            // TASK-979: the card wires its own cancel too; the review pass
            // caught the default no-op here, a dead Cancel button on exactly
            // the multi-GB download the card itself started. Unlike Retry
            // (allowRetry: N cards must not stack N identical retry
            // buttons), cancel renders wherever the progress renders: the
            // abort matters at the surface the user is looking at.
            ExternalImportStateView(importState, onCancel = viewModel::cancelExternalImport)
        }
    }
}

// ==================== Model Download Section ====================

/**
 * TASK-681: the LAN-offload service card (the user's own OmniVoice box).
 * A configured service, not a downloadable model: the endpoint is the
 * identity line and Use just selects the backend (no download states).
 */
@Composable
private fun RemoteOmnivoiceServiceCard(
    endpoint: String,
    isActive: Boolean,
    isTranscribing: Boolean,
    onUse: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        // TASK-774: the button gets its own row below the text; the old
        // same-row layout stole horizontal space from the description.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // TASK-796 (approved mockup): no leading icon; the Active
                // badge text is the state signal.
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.remote_omnivoice_name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = endpoint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isActive) {
                    Text(
                        text = stringResource(R.string.active_badge),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.remote_offload_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!isActive) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onUse,
                    enabled = !isTranscribing,
                    modifier = Modifier.align(Alignment.End),
                    // 2026-12-18 sweep: disabled through whole live runs.
                    colors = com.antivocale.app.ui.components.accessibleOutlinedButtonColors(),
                ) {
                    Text(stringResource(R.string.use_model))
                }
            }
        }
    }
}

// ==================== Catalog model section (generic) ====================

/**
 * One section for a bundled catalog model (Parakeet, Whisper, Qwen3-ASR, Nemotron,
 * GigaAM). Everything — header title/description, variant cards, download/delete
 * dialogs, info and comparison buttons — is driven by the [CatalogEntry] and the
 * per-entry UI state, so there is no per-model code left in the UI layer.
 */
@Composable
private fun CatalogModelSection(
    viewModel: ModelViewModel,
    benchmarkViewModel: BenchmarkViewModel,
    entry: CatalogEntry,
    /** TASK-365: the models:gemma reveal scrolls to the entry via this. */
    modifier: Modifier = Modifier,
    /** TASK-742: the bundle-export hook (launcher arm + remembered target). */
    onExportBundle: ((java.io.File, CatalogEntry, CatalogVariantUi) -> Unit)? = null,
    state: ModelViewModel.ModelEntryUiState,
    activeBackendId: String,
    isTranscribing: Boolean,
    visibleVariants: List<CatalogVariantUi>,
    /** TASK-1021: the tier budget the heavy-model badge compares against; null = no badge. */
    heavyFitBudgetMb: Long? = null,
    guardedModelSwitch: (() -> Unit) -> Unit,
    onInfoClick: (ModelVariant) -> Unit,
) {
    val context = LocalContext.current
    val savedPath by viewModel.savedModelPath(entry.id).collectAsState()
    // TASK-1226 slice 3: the update notices, keyed "$entryId/$variantName".
    val revisionNotices by viewModel.revisionNotices.collectAsState()
    val isEntryActive = activeBackendId == entry.id
    // TASK-675: demoted entries keep their card (the Use button is the
    // give-it-another-chance path) but say why auto-selection skips them.
    val demotedBackendIds by viewModel.demotedBackendIds.collectAsState()
    val isEntryDemoted = entry.id in demotedBackendIds
    var showSpeedComparison by remember(entry.id) { mutableStateOf(false) }

    // TASK-949: the entry title resolves through resourceTitlePair (resId
    // and args PAIRED, one policy owner). The defensive fallback (an entry
    // whose display is not a resource, kept defensively though the catalog
    // contract forbids it) rides the default variant's OWN title AND its
    // own args, computed only on that branch, so a slot-bearing fallback
    // title can never reach a bare render with mismatched entry-level args.
    // The resolve and its fallback land in ONE remembered pair (never split,
    // per resourceTitlePair's contract): the entry's own resource title with
    // its args, or the default variant's title with ITS OWN args on the
    // contract-forbidden non-resource branch.
    val entryTitleResolved = remember(entry) {
        entry.resourceTitlePair()
            ?: CatalogVariantUi.of(entry.id).let { it.titleResId to it.titleFormatArgs }
    }
    val entryTitleResId = entryTitleResolved.first
    val entryDescriptionResId = remember(entry) {
        (entry.description as? CatalogDisplay.Resource)?.key?.let { CatalogStringKeys.resolve(it) }
    }
    // TASK-946: catalog displays may format catalog-derived values (the
    // language count; a variant's download size) in their declared slot
    // order (see PlaceholderSlot); the args DERIVE from the catalog here
    // instead of riding the string as hand-pinned literals that drift on
    // model updates (the 52/53/59 split).
    val entryTitleFormatArgs = entryTitleResolved.second
    // The render site consumes this pair through placeholderAwareStringResource
    // (titleResId + args in one resolve), never as a bare getString.
    // TASK-949 note: the sibling DESCRIPTION resolve has no fallback tier on
    // purpose; the contract-forbidden non-Resource shape is defended where a
    // slot-bearing title can actually exist (whistle_name), and the
    // description path renders plain when its resId is null.
    val entryDescriptionFormatArgs = remember(entry) { entry.descriptionFormatArgs() }
    // Round 3: a pure function of the SHOWN variants; since TASK-1197 the
    // placement gates only the per-variant metric line (the header
    // comparison block and the chip placement gate are gone).
    val metricPlacement = remember(entry, visibleVariants) {
        variantMetricPlacementFor(entry, visibleVariants.mapNotNull { entry.variant(it.variantName) })
    }
    // Entries this BUILD hides from the Models tab (stub whistle, runner-less
    // Cohere) cannot carry a category badge: the winners scan skips them so
    // the badge lands on a visible card instead of vanishing.
    val visibleEntryIds = remember(context) {
        val runnerPresent = com.antivocale.app.transcription.OmniRunnerExecutor.runnerPresent(context)
        BundledCatalog.entries()
            .filter { !BuiltInBackendIds.hiddenOnThisBuild(it.id, runnerPresent) }
            .map { it.id }
            .toSet()
    }
    // TASK-796: the entry title carries FLAG EMOJI for its languages when
    // it is monolingual/few-language (the shared LanguageFlags.titled;
    // multilingual entries render the title unchanged).
    val entryTitleWithFlags = remember(entry) {
        LanguageFlags.titled("", entry.variants.flatMap(entry::languagesFor))
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = when {
                state.isAnyDownloading -> MaterialTheme.colorScheme.secondaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Locale-safe: weight keeps the trailing info button anchored when
                // longer locales expand the title/description column (TASK-345)
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // TASK-796 (approved mockup): the icon slot is gone.
                    // The language signal is FLAG EMOJI in the entry
                    // title (monolingual/few-language entries only); the
                    // downloaded state lives in the variant rows below
                    // and the Active pill.
                    Column {
                        Text(
                            text = entryTitleWithFlags + placeholderAwareStringResource(
                                entryTitleResId, entryTitleFormatArgs),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (entryDescriptionResId != null) {
                            Text(
                                text = placeholderAwareStringResource(
                                    entryDescriptionResId, entryDescriptionFormatArgs),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // TASK-1411 AC3: the TinyASR attribution line (engine
                        // and packs Apache-2.0; models trained on YODAS v3,
                        // CC BY 3.0). There is no in-app third-party licences
                        // page, so the line rides the entry card where the
                        // packs are offered (maintainer decision 2027-01-01,
                        // option B); the Settings licences subpage is the
                        // tracked follow-up (TASK-1421).
                        if (BuiltInBackendIds.isTinyAsr(entry.id)) {
                            TinyasrAttributionLine()
                        }
                        // TASK-1197 follow-up (maintainer, 2026-12-15): the
                        // benchmark sheet that explained the award chips is
                        // gone with the histogram section, so the chips would
                        // render with no source. One caption states where the
                        // rankings come from, only when a visible variant of
                        // this entry actually carries an award.
                        if (remember(entry, visibleEntryIds) {
                                visibleVariants.any {
                                    MetricAwards.forVariant(entry.id, it.variantName, visibleEntryIds).any()
                                }
                            }) {
                            Text(
                                text = stringResource(R.string.metric_awards_provenance),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // GH #49: declare the audio-length capability BEFORE download
                        val entryLimit = remember(entry) { audioLimitForCatalogEntry(entry) }
                        AudioLimitLabel(entryLimit)
                        // TASK-675: the honest one-line reason on a demoted card.
                        if (isEntryDemoted) {
                            Text(
                                text = stringResource(R.string.model_demoted_notice),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
                when {
                    entry.speedComparison -> IconButton(onClick = { showSpeedComparison = true }) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = stringResource(R.string.speed_comparison_title),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    entry.noteKey != null -> InfoIconButton(onClick = { onInfoClick(CatalogVariantUi.of(entry.id)) })
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Model variant cards
            visibleVariants.forEach { variant ->
                val variantState = state.variantDownloadStates[variant.variantName]
                val needsExtraction = state.variantsNeedingExtraction.contains(variant.variantName)
                val isOrphaned = state.orphanedVariants.contains(variant.variantName)
                // TASK-1226 slice 3: the update notice exists only for a
                // variant the disk still holds (a delete after the probe
                // must not keep offering an update of nothing).
                val revisionNotice = if (state.downloadedVariants.contains(variant.variantName)) {
                    revisionNotices[RevisionNoticeUi.key(entry.id, variant.variantName)]
                } else null
                ModelVariantCard(
                    // TASK-1159: entry id + variant name, the pair the
                    // download/use dialogs key on; entry id alone would
                    // collide across a multi-variant entry's cards.
                    modifier = Modifier.testTag(TestTags.modelCard(entry.id, variant.variantName)),
                    state = ModelVariantCardState(
                        variant = variant,
                        // The whole entry resolves to one active backend; mark the card active
                        // only if this entry is the active backend AND this variant's directory
                        // is the saved (auto-resolved) one, OR the active backend is this
                        // variant's linked record (a bundle-imported copy, TASK-801).
                        // A single-FILE layout (the litertlm entry: the saved
                        // path is the file, not the variant dir) matches by
                        // file name too; dir-based entries are unaffected.
                        isActive = (isEntryActive && (
                            savedPath?.endsWith(variant.dirName) == true ||
                                variant.singleFileName?.let { savedPath?.endsWith(it) } == true)) ||
                            activeBackendId == state.linkedVariantBackendIds[variant.dirName],
                        downloadProgress = variantState?.downloadProgress ?: 0f,
                        downloadState = variantState?.downloadState ?: DownloadState.Idle,
                        errorMessage = variantState?.errorMessage,
                        partialDownload = variantState?.partialDownload,
                        // TASK-1409 B2-fix (rule 3): the set-aside slot,
                        // computed by the same sweep that computed presence.
                        setAside = state.setAsideVariants.contains(variant.variantName),
                        buttonState = when {
                            variantState?.isDownloading == true -> DownloadButtonState.Downloading
                            // TASK-1226 slice 3: the offer state (Use +
                            // Aggiorna + Delete; the reviewed UpdateAvailable
                            // layout, the recorded mockup deviation P4).
                            revisionNotice is RevisionNoticeUi.Available ->
                                DownloadButtonState.UpdateAvailable
                            state.downloadedVariants.contains(variant.variantName) -> DownloadButtonState.Downloaded
                            // TASK-870: on stub builds an orphaned dir
                            // must offer the clear affordance, never a
                            // fresh download of an unloadable engine (the
                            // 866 hide-exception's residual corner);
                            // TASK-1161 extends the same corner to builds
                            // without the Cohere runner binary.
                            isOrphaned && (needsExtraction
                                || BuiltInBackendIds.hiddenOnThisBuild(
                                    entry.id,
                                    com.antivocale.app.transcription.OmniRunnerExecutor
                                        .runnerPresent(context),
                                )) -> DownloadButtonState.Orphaned
                            needsExtraction -> DownloadButtonState.NeedsExtraction
                            variantState?.partialDownload != null -> DownloadButtonState.PartiallyDownloaded
                            else -> DownloadButtonState.Idle
                        }
                    ),
                    downloadButtonTextResId = R.string.download,
                    // Round 7: badgesPresent mirrors, as DATA, everything the
                    // lambda below can emit (the empty-FlowRow trap: gating on
                    // lambda nullability would leave the line's padding as a
                    // stray gap when nothing renders).
                    badgesPresent =
                        MetricAwards.forVariant(entry.id, variant.variantName, visibleEntryIds)
                            .isNotEmpty() ||
                            !DeviceFitSuggestion.fits(variant.estimatedSizeMB, heavyFitBudgetMb) ||
                            variant.badgeKey != null ||
                            fitBadgeWillRender(context, variant.estimatedSizeMB),
                    extraBadges = {
                        // TASK-1179 round 3: the variant's award chips ride
                        // the badges line under the title (round 7: off the
                        // title row, which the chips starved), whenever the
                        // variant carries an award. TASK-1197 removed the
                        // header block that used to carry the single-variant
                        // cards' chips, so this row is now their only home;
                        // the placement gate is gone with it (a language or
                        // device filter that narrows a family to one variant
                        // used to lose the chips entirely).
                        MetricAwards.forVariant(
                            entry.id, variant.variantName, visibleEntryIds,
                        ).forEach { award -> MetricAwardChip(award) }
                        // TASK-1021: the advisory heavy-model badge, only when
                        // the suggestion filter is OFF (with the filter on the
                        // out-of-band card is simply not shown) and a real
                        // budget exists (a null budget fits everything, so
                        // the badge is simply !fits). Same badge row as the
                        // catalog badge.
                        if (!DeviceFitSuggestion.fits(variant.estimatedSizeMB, heavyFitBudgetMb)) {
                            FitChip(
                                R.string.models_fit_badge_heavy,
                                MaterialTheme.colorScheme.tertiaryContainer,
                                MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                        // TASK-996: the fit chip rides the same badge row as
                        // the catalog badge (same verdict the download dialog
                        // hints with; fits-comfortably renders nothing).
                        variant.badgeKey?.let { badgeKey ->
                            // TASK-1222: the Legacy badge is muted and
                            // outlined, not the recommendation pill beside
                            // it, so a retirement notice never reads as an
                            // award.
                            if (variant.deprecated) {
                                FitChip(
                                    CatalogStringKeys.resolve(badgeKey),
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                )
                            } else {
                                FitChip(
                                    CatalogStringKeys.resolve(badgeKey),
                                    MaterialTheme.colorScheme.secondary,
                                    MaterialTheme.colorScheme.onSecondary,
                                )
                            }
                        }
                        FitBadge(variant.estimatedSizeMB)
                    },
                    cancelTextExtractor = { downloadState ->
                        if (downloadState is DownloadState.Extracting)
                            stringResource(R.string.cancel_extract)
                        else
                            stringResource(R.string.cancel_download)
                    },
                    revisionNotice = revisionNotice,
                    onUpdateClick = { viewModel.startRevisionUpdate(entry.id, variant.variantName) },
                    onRetryClick = { viewModel.startRevisionUpdate(entry.id, variant.variantName) },
                    onKeepCurrentClick = { viewModel.keepCurrentRevision(entry.id, variant.variantName) },
                    onDownloadClick = { viewModel.showDownloadDialog(entry.id, variant.variantName) },
                    onCancelClick = { viewModel.cancelDownload(entry.id, variant.variantName) },
                    onResumeClick = { viewModel.resumeDownload(entry.id, variant.variantName) },
                    // TASK-1222: a deprecated variant's partial offers Clear
                    // only; Resume would re-open the closed download lane.
                    partialResumeAvailable = !variant.deprecated,
                    onClearPartialClick = { viewModel.clearPartialDownload(entry.id, variant.variantName) },
                    onExtraActionClick = { viewModel.clearOrphanedFiles(entry.id, variant.variantName) },
                    onUseClick = { guardedModelSwitch { viewModel.useModel(entry.id, variant.variantName) } },
                    // TASK-1409 B2-fix (rule 3): the retry IS the Use tap
                    // (the activator owner's explicit-choice lift); the
                    // banner state comes from the sweep-computed slot.
                    onRetrySetAsideClick = if (entry.id == BuiltInBackendIds.TINYASR) {
                        { guardedModelSwitch { viewModel.useModel(entry.id, variant.variantName) } }
                    } else null,
                    onDeleteClick = { viewModel.showDeleteDialog(entry.id, variant.variantName) },
                    // TASK-853: the benchmark infra builds a SHERPA config;
                    // whistle would unload the warm engine and then fail the
                    // config-type check. TASK-365: the LLM entry joins the
                    // same gate (no benchmark config builder for it either).
                    // TASK-1273: the coordinator now refuses the bare llm id
                    // at the same root, so the op (the only arm that can
                    // dispatch it) and this hidden button agree.
                    // TASK-1176: the Cohere entry's gate is FLIPPED (the
                    // TASK-1164 interim removed): the benchmark drives the
                    // exec lane through the llm backend instance routed to
                    // the omni_runner subprocess (BenchmarkCoordinator's
                    // cohere arm since TASK-912; BenchmarkViewModel is the
                    // thin relay).
                    onBenchmarkClick = if (BuiltInBackendIds.isWhistle(entry.id)
                        || BuiltInBackendIds.isTinyAsr(entry.id)
                        || BuiltInBackendIds.isLlm(entry.id)) null else {
                        {
                        val path = SherpaModelDownloader.of(entry.id).getModelPath(context, variant.variantName)
                        if (path != null) {
                            // TASK-1225: the dialog titles through the shared
                            // standalone resolver (a cohere variant title alone
                            // is a bare language name).
                            benchmarkViewModel.startBenchmark(
                                entry.id,
                                path,
                                context.standaloneVariantTitle(entry.id, variant.variantName)
                            )
                        }
                        }
                    },
                    // TASK-742: offer the bundle share only for a present dir.
                    // TASK-924: the import-family gate is gone. A bundle whose
                    // bytes match the receiving device's catalog restores onto
                    // the built-in card directly, so every PRESENT variant
                    // exports. The dir resolves at COMPOSITION time (review
                    // R2): the click-time variant left a visible menu entry
                    // that silently did nothing in the linked-record and
                    // flat-layout Gemma states, which is worse than the
                    // per-recomposition stat walk it was avoiding.
                    onExportClick = onExportBundle?.let { hook ->
                        entryDirFor(context, entry.id, variant.variantName)?.let { dir ->
                            { hook(dir, entry, variant) }
                        }
                    },
                    onInfoClick = { onInfoClick(variant) },
                    // Round 3: the compact strip only where the placement
                    // function says PER_VARIANT.
                    variantMetrics = if (metricPlacement == VariantMetricPlacement.PER_VARIANT) {
                        entry.variant(variant.variantName)?.let { catalogVariant ->
                            { VariantMetricLine(entry, catalogVariant) }
                        }
                    } else null,
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }

    // Download confirmation dialog (extraction-aware: a downloaded-but-unextracted
    // Whisper tar prompts to extract instead of re-downloading).
    if (state.showDownloadDialog) {
        val selectedName = state.selectedVariant?.let {
            val v = CatalogVariantUi.of(entry.id, it)
            v.titleRes()
        } ?: placeholderAwareStringResource(entryTitleResId, entryTitleFormatArgs)
        val isExtract = state.selectedVariant != null && state.variantsNeedingExtraction.contains(state.selectedVariant)
        val sizeMb = state.selectedVariant?.let { CatalogVariantUi.of(entry.id, it).estimatedSizeMB.toInt() } ?: 0
        // TASK-427: advise before the download, from the same budget the
        // selection gate uses. Fits renders nothing; unreadable RAM too.
        // The extract branch would show it as well were that flow live
        // (it is currently disabled); a compressed tar underestimates the
        // resident model, same proxy the gate itself uses.
        // No remember: the dialog recomposes rarely and the underlying
        // ActivityManager read is one cheap binder call (keying a cache on
        // sizeMb would just add a staleness trap).
        val (fitHintRes, fitHintColor) = variantFitHint(context, sizeMb.toLong())
        DownloadConfirmationDialog(
            title = stringResource(
                if (isExtract) R.string.catalog_extract_confirm_title else R.string.catalog_download_confirm_title,
                selectedName
            ),
            message = stringResource(
                if (isExtract) R.string.catalog_extract_confirm_message else R.string.catalog_download_confirm_message,
                sizeMb
            ),
            confirmButtonText = stringResource(if (isExtract) R.string.extract_model else R.string.download),
            fitHintRes = fitHintRes,
            fitHintColor = fitHintColor,
            onConfirm = { viewModel.confirmDownload(entry.id) },
            onDismiss = { viewModel.dismissDownloadDialog(entry.id) }
        )
    }

    // Delete confirmation dialog
    if (state.showDeleteDialog) {
        val variant = state.variantToDelete?.let { CatalogVariantUi.of(entry.id, it) }
        val variantDisplayName = variant?.let { it.titleRes() }
            ?: placeholderAwareStringResource(entryTitleResId, entryTitleFormatArgs)
        // TASK-1315: the ONE active-model predicate (the debug SPI's dialog
        // op reads the same derivation), moved here from the inline copy.
        val isVariantActive = viewModel.isDeleteVariantActive(entry.id, state.variantToDelete)
        DeleteConfirmationDialog(
            modelName = variantDisplayName,
            isTranscribing = isTranscribing,
            isActiveModel = isVariantActive,
            onConfirm = { viewModel.confirmDelete(entry.id) },
            onDismiss = { viewModel.dismissDeleteDialog(entry.id) }
        )
    }

    // Speed comparison dialog (catalog-flagged entry: Whisper)
    if (showSpeedComparison) {
        SpeedComparisonDialog(onDismiss = { showSpeedComparison = false })
    }
}

/** The YODAS v3 dataset card the TinyASR attribution line links to
 *  (TASK-1411 AC3; the corpus sentence on it is the CC BY 3.0 source). */
private const val TINYASR_YODAS_DATASET_URL = "https://huggingface.co/datasets/espnet/yodas3"

/** The line's one link destination, keyed by the annotation tag value. */
private val TINYASR_YODAS_LINKS = mapOf("yodas" to TINYASR_YODAS_DATASET_URL)

/**
 * TASK-1411 AC3: the attribution line on the TinyASR card. Engine and packs
 * are Apache-2.0 (the upstream licences name no copyright holder, so the
 * entry names the project and licence, never an invented owner); the models
 * were trained primarily on the YODAS v3 corpus (ESPnet), which asks CC BY
 * 3.0 attribution, so the dataset name links to its card. Every locale
 * string carries the link range as an <annotation link="yodas"> tag (the
 * i18n-safe form: translators keep the tag around their own words); a
 * locale that drops the tag renders the line linkless, which
 * TinyasrAttributionStringsTest pins at the XML level.
 */
@Composable
private fun TinyasrAttributionLine() {
    val context = LocalContext.current
    // LocalResources (not LocalContext resources): composition-local reads
    // invalidate on configuration changes, so a locale switch re-reads the
    // spanned text (the LocalContextGetResourceValueCall lint error this
    // line first shipped with). stringResource is not an option here: it
    // drops the annotation spans the link is wired onto.
    val text = LocalResources.current.getText(R.string.tinyasr_license_attribution)
    // A locale whose translation dropped the annotation tag yields a plain
    // CharSequence: the converter renders it linkless (its own KDoc
    // promise), never vanishing.
    val line = text.toLinkAnnotatedString(
        urls = TINYASR_YODAS_LINKS,
        linkStyle = TextLinkStyles(
            style = SpanStyle(
                color = MaterialTheme.colorScheme.primary,
                textDecoration = TextDecoration.Underline)),
        onLinkClick = { url -> FeedbackHelper.openUrlOrToast(context, url) })
    Text(
        text = line,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** TASK-427: verdict to (hint string, color) for the download dialogs; a
 *  plain Fits (or unreadable RAM) renders nothing. */
@Composable
private fun variantFitHint(
    context: android.content.Context,
    sizeMB: Long,
): Pair<Int?, Color?> = when (DeviceCompatibility.modelFit(context, sizeMB)) {
    DeviceCompatibility.ModelFit.Tight ->
        R.string.model_fit_tight to MaterialTheme.colorScheme.onSurfaceVariant
    DeviceCompatibility.ModelFit.DoesNotFit ->
        R.string.model_fit_no_fit to MaterialTheme.colorScheme.error
    else -> null to null
}

/**
 * TASK-996: the device RAM-class line. One honest frame ("this is the
 * machine every chip below is judged against"); ONE cached binder read
 * yields tier and GB together (review E1/E2); fail-open renders nothing
 * when total RAM is unreadable. Purely informational, like the chips.
 */
@Composable
private fun DeviceTierLine() {
    val context = LocalContext.current
    val totalBytes = com.antivocale.app.audio.MemoryReadings.totalRamBytesCached(context) ?: return
    val tier = DeviceCompatibility.ramTier(context) ?: return
    val label = stringResource(
        when (tier) {
            DeviceCompatibility.RamTier.CONSTRAINED -> R.string.device_tier_constrained
            DeviceCompatibility.RamTier.STANDARD -> R.string.device_tier_standard
            DeviceCompatibility.RamTier.HIGH -> R.string.device_tier_high
        })
    MetaLineRow(
        icon = Icons.Default.Storage,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        // DECIMAL GB, rounded: totalMem reports binary bytes but the spec
        // sheet says decimal, and the bands are calibrated to the marketing
        // classes - a 4GB-marketed phone reporting 3.6GiB is 3.87 decimal GB
        // (reads "4 GB, mid-range") and an 8GB-marketed one reporting
        // 7.2GiB is 7.73 (reads "8 GB, high-end"). Binary GiB flooring
        // showed "7 GB" beside "high-end", the contradiction the review
        // caught twice.
        text = stringResource(
            R.string.device_tier_line,
            Math.round(totalBytes / 1e9).toInt(), label),
    )
}

/**
 * TASK-996 extraction (review R1): the header meta-line recipe the
 * active-model line and the tier line share (icon + one bodySmall line,
 * 14dp icon, single line, ellipsized).
 */
@Composable
private fun MetaLineRow(icon: androidx.compose.ui.graphics.vector.ImageVector?, tint: Color, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        icon?.let { Icon(it, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp)) }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * TASK-996: the per-row fit chip, the SAME one-definition verdict the
 * download dialog hints with. Tight/DoesNotFit only (the dialog's own
 * convention): a model that fits comfortably needs no warning, and the
 * chip INFORMS, never hides. The PROCESS-cached RAM read feeds the pure,
 * already-tested core (one binder round trip per process, never per row);
 * null (unreadable) renders nothing, fail-open.
 */
@Composable
private fun FitBadge(sizeMB: Long) {
    // The PROCESS-cached read (MemoryReadings.totalRamBytesCached: totalMem
    // is a device constant) feeds the pure, already-tested core: one binder
    // round trip per process for every chip on screen, never per row.
    // Null (unreadable) renders nothing, fail-open.
    val deviceRamBytes = com.antivocale.app.audio.MemoryReadings.totalRamBytesCached(LocalContext.current) ?: return
    when (DeviceCompatibility.modelFitForRam(deviceRamBytes, sizeMB)) {
        DeviceCompatibility.ModelFit.Tight ->
            FitChip(R.string.model_fit_chip_tight, MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
        DeviceCompatibility.ModelFit.DoesNotFit ->
            FitChip(R.string.model_fit_chip_no_fit, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        else -> {}
    }
}

/**
 * Round 7: whether [FitBadge] would emit anything for this size, the data
 * twin of the composable's own null/comfortable early-outs. Feeds the
 * variant card's badgesPresent flag (an empty badges line must not leave
 * its padding behind).
 */
private fun fitBadgeWillRender(context: android.content.Context, sizeMB: Long): Boolean {
    val deviceRamBytes = com.antivocale.app.audio.MemoryReadings.totalRamBytesCached(context) ?: return false
    val fit = DeviceCompatibility.modelFitForRam(deviceRamBytes, sizeMB) ?: return false
    return fit != DeviceCompatibility.ModelFit.Fits
}

@Composable
private fun FitChip(
    textRes: Int,
    container: Color,
    content: Color,
    /** TASK-1222: the Legacy badge's muted outlined form. */
    border: BorderStroke? = null,
) {
    Surface(color = container, border = border, shape = MaterialTheme.shapes.small) {
        Text(
            text = stringResource(textRes),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

// ==================== External models section (v2a) ====================

/** TASK-513: an ambiguous family pick waiting on the user's choice. */
private data class AmbiguousFamilyPick(val uri: Uri, val candidates: List<ModelFamily>)

/** TASK-925: one row of the multi-zip chooser; treeUri releases the
 *  folder grant at tap time, exactly like the single-zip path. */
private data class BundleZipPick(val treeUri: Uri, val zipUri: Uri, val name: String)

/** Family label table (TASK-513 hoisted from the section: compile-time
 *  constant, shared by the dropdown, the detected chip, and the chooser). */
private val FAMILY_OPTIONS = listOf(
    Triple(ModelFamily.TRANSDUCER, R.string.external_family_transducer, R.string.external_family_transducer_help),
    Triple(ModelFamily.WHISPER, R.string.external_family_whisper, R.string.external_family_whisper_help),
    Triple(ModelFamily.CTC, R.string.external_family_ctc, R.string.external_family_ctc_help),
    Triple(ModelFamily.SENSE_VOICE, R.string.external_family_sense_voice, R.string.external_family_sense_voice_help),
    Triple(ModelFamily.CANARY, R.string.external_family_canary, R.string.external_family_canary_help),
    Triple(ModelFamily.MOONSHINE, R.string.external_family_moonshine, R.string.external_family_moonshine_help),
    Triple(ModelFamily.DOLPHIN, R.string.external_family_dolphin, R.string.external_family_dolphin_help),
)

/** One label lookup, loud on a missing row (a family without a label must
 *  fail, not silently leak the untranslated enum into the UI). */
@Composable
private fun familyLabel(family: ModelFamily): String = stringResource(
    FAMILY_OPTIONS.first { it.first == family }.second)

/**
 * TASK-866: true when the entry has on-disk work whose removal or repair
 * runs through the variant card (downloaded weights, an orphaned dir the
 * startup cleaner deliberately keeps, or a pending extraction). Such an
 * entry must stay visible even on stub builds; a null state (refresh not
 * landed) counts as no work, hiding as before. On stub builds an
 * orphaned dir renders the clear affordance (TASK-870), so the
 * corrupted-dir corner only survives on FULL builds, where the Idle
 * re-download is at least loadable and therefore benign.
 */
internal fun ModelViewModel.ModelEntryUiState?.hasCleanupWork(): Boolean =
    this != null && (
        downloadedVariants.isNotEmpty()
            || orphanedVariants.isNotEmpty()
            || variantsNeedingExtraction.isNotEmpty()
        )

/**
 * Family selection + conditional options for external-model imports. One immutable
 * holder so both import paths (folder and URL) share a single selection state.
 */
internal data class ExternalImportUiState(
    val family: ModelFamily = ModelFamily.TRANSDUCER,
    val ctcModelType: String = ModelFamilySupport.CTC_TYPE_NEMO,
    /** TASK-401 alternative A: one "Decode language" choice replaces the old twin
     *  free-text fields. It feeds the family's language option AND derives the
     *  record's language tags (one value, both purposes); blank = auto-detect. */
    val decodeLanguage: String = "",
    val sensevoiceItn: Boolean = false,
) {
    /** Family-specific importer options; blank optional fields are omitted. */
    fun options(): Map<String, String> = when (family) {
        ModelFamily.WHISPER ->
            if (decodeLanguage.isBlank()) emptyMap()
            else mapOf(ModelFamilySupport.OPTION_WHISPER_LANGUAGE to decodeLanguage.trim())
        ModelFamily.SENSE_VOICE -> buildMap {
            if (decodeLanguage.isNotBlank()) {
                put(ModelFamilySupport.OPTION_SENSEVOICE_LANGUAGE, decodeLanguage.trim())
            }
            put(ModelFamilySupport.OPTION_SENSEVOICE_ITN, sensevoiceItn.toString())
        }
        // Canary has no auto-detect: the chosen language conditions the recognizer
        // itself (srcLang = tgtLang), so a blank choice falls through to "en" at
        // config time rather than staying empty here.
        ModelFamily.CANARY ->
            if (decodeLanguage.isBlank()) emptyMap()
            else mapOf(ModelFamilySupport.OPTION_CANARY_LANGUAGE to decodeLanguage.trim())
        else -> emptyMap()
    }

    /** The decode language doubles as the record's language tags. */
    fun languageCodes(): List<String> =
        if (decodeLanguage.isBlank()) emptyList() else listOf(decodeLanguage.trim())

    /**
     * Family switch that never carries an incompatible language into Canary.
     * The recognizer is conditioned on canary.language and sherpa silently
     * substitutes "en" for unknown codes, so a value picked under another
     * family (e.g. "it" for a whisper import) must not survive the switch as a
     * plausible-looking but silently-wrong conditioning (review finding,
     * TASK-408); it is blanked, which falls back to the displayed "en" default.
     */
    fun withFamily(newFamily: ModelFamily): ExternalImportUiState {
        if (newFamily == family) return this
        return if (newFamily == ModelFamily.CANARY && decodeLanguage !in CANARY_LANGUAGES) {
            copy(family = newFamily, decodeLanguage = "")
        } else {
            copy(family = newFamily)
        }
    }

    companion object {
        val CANARY_LANGUAGES = listOf("en", "es", "de", "fr")
    }
}

/**
 * TASK-408: the canary family's fixed language set. Unlike whisper/sensevoice,
 * canary has no auto-detect: the chosen language conditions the recognizer at
 * build time (srcLang = tgtLang), so the dropdown offers exactly the languages
 * the 180M Flash export covers, defaulting to en (the value
 * [ExternalImportUiState.options] omits when blank).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CanaryLanguageDropdown(
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val languages = ExternalImportUiState.CANARY_LANGUAGES
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier,
    ) {
        ReadOnlyDropdownField(
            // endonyms everywhere (PR #66 policy): the field shows the native
            // name of the selected code, defaulting to English's.
            value = LanguageNames.nativeLanguageName(selected.ifBlank { "en" }),
            label = { Text(stringResource(R.string.external_decode_language)) },
            expanded = expanded,
            modifier = Modifier.fillMaxWidth().menuAnchor()
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            languages.forEach { lang ->
                DropdownMenuItem(
                    text = { Text(LanguageNames.nativeLanguageName(lang)) },
                    onClick = {
                        onSelect(lang)
                        expanded = false
                    }
                )
            }
        }
    }
}

/**
 * TASK-401 alternative A: a language dropdown (not free text: users had to know
 * ISO codes), first entry Auto-detect (blank selection), entries from
 * Language.FILTER_ENTRIES rendered as native endonyms per the platform-picker
 * policy (PR #66). Shared by the import form's decode language and the URL
 * dialog's discovery filter; only the label differs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageEndonymDropdown(
    selected: String,
    onSelect: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    /** Text for the blank selection. Discovery contexts read "All languages";
     *  the manual import's decode option reads "Auto-detect". */
    blankText: String,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier
    ) {
        ReadOnlyDropdownField(
            value = if (selected.isBlank()) blankText
            else LanguageNames.nativeLanguageName(selected),
            label = { Text(label) },
            expanded = expanded,
            modifier = Modifier.fillMaxWidth().menuAnchor()
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(blankText) },
                onClick = { onSelect(""); expanded = false }
            )
            // TASK-790: endonym order, one shared sort at read time with
            // the active app locale (Language.entriesByEndonym); remember it
            // like LanguageFilterBar does, the menu recomposes per open.
            val appLocale = LocalConfiguration.current.locales[0]
            val sortedEntries = remember(appLocale) { Language.entriesByEndonym(appLocale) }
            sortedEntries.forEach { code ->
                DropdownMenuItem(
                    text = { Text(LanguageNames.nativeLanguageName(code)) },
                    onClick = { onSelect(code); expanded = false }
                )
            }
        }
    }
}

/**
 * Imported external models: one card per record plus the two import actions and the
 * shared family selector with its conditional options panel. The two standing notices
 * (single-pass risk, wrong-family crash) ride along every card.
 */
/** TASK-779: the icon + 8dp + label content every import action button
 *  shares (one owner of the spacing idiom, five former inline copies). */
@Composable
private fun ImportActionLabel(icon: ImageVector, labelRes: Int) {
    Icon(icon, contentDescription = null)
    Spacer(modifier = Modifier.width(8.dp))
    Text(stringResource(labelRes))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExternalModelsSection(
    viewModel: ModelViewModel,
    navRequest: AppNavigation.NavRequest? = null,
    onNavConsumed: () -> Unit = {},
    activeBackendId: String,
    folderPicker: () -> Unit,
    selection: ExternalImportUiState,
    onSelectionChange: (ExternalImportUiState) -> Unit,
    detectedFamily: ModelFamily? = null,
    onDeleteRequest: (ExternalModelRecord) -> Unit,
    /** TASK-742: opens the bundle (.zip) import picker. */
    /** 2026-10-08: benchmark rides the kebab (the BenchmarkViewModel now
     *  has an external-record branch building ExternalConfig). */
    onBenchmark: ((ExternalModelRecord) -> Unit)? = null,
) {
    val externalModelState by viewModel.externalModelState.collectAsState()
    val records = externalModelState.records
    // TASK-675: the honest one-line reason travels to external cards too.
    val demotedBackendIds by viewModel.demotedBackendIds.collectAsState()
    val importState by viewModel.externalImportState.collectAsState()
    var urlDialogOpen by remember { mutableStateOf(false) }
    // TASK-995: the deep-link prefill riding an open dialog request. The
    // dialog content is keyed on this value, so a link arriving while the
    // dialog is open re-initializes it with the new URL, and a manual open
    // (which sets it to null first) can never resurrect a consumed link.
    var urlDialogPrefill by remember { mutableStateOf<String?>(null) }
    // TASK-486: op=nav models:import opens the catalog dialog directly.
    // This effect OWNS consumption (the ModelTab-level effect only expands
    // the section and must stay re-fire-free); consuming here means a later
    // manual collapse/re-expand of Advanced cannot resurrect the request.
    LaunchedEffect(navRequest) {
        val request = navRequest ?: return@LaunchedEffect
        if (request.destination is AppNavigation.Destination.ModelTarget) {
            onNavConsumed()
            if (request.destination.key == AppNavigation.MODEL_KEY_IMPORT) {
                // TASK-995 review: EVERY deep link opens the dialog with the
                // URL pre-filled (the dialog is the consent surface; a link
                // never dispatches an import on its own, so the busy gate and
                // the mobile-data cost stay under the user's tap). Entry and
                // repo URLs part ways INSIDE the dialog (family selector).
                urlDialogPrefill = request.destination.importUrl
                urlDialogOpen = true
            }
        }
    }
    // Outer section Card matching the curated sections (GigaAM, Nemotron):
    // surfaceVariant background, shared card-title header, 16dp padding.
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // TASK-796 (D1): the hardcoded "ONNX Sherpa" card header is
            // gone; the outer section title + subtitle announce this card.

            detectedFamily?.let { detected ->
                // TASK-513 (GH #93): the detected-family chip. The import
                // fires immediately; the chip documents which family the
                // files picked, and clears on the next pick or a manual
                // family change.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(
                            R.string.external_family_detected,
                            familyLabel(detected),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            // TASK-779 (maintainer road test): the import actions stack
            // vertically, one full-width row each, with task-oriented
            // labels; the 744 two-per-row split still ellipsized the
            // labels on narrow screens and named nothing the user does.
            // TASK-796 (maintainer design review): the catalog is the
            // featured path (the only filled button, first); folder and
            // the phone-transfer bundle are outlined equals below.
            Button(
                onClick = {
                    // A manual open never inherits a consumed link's prefill.
                    urlDialogPrefill = null
                    urlDialogOpen = true
                },
                enabled = importState !is ModelViewModel.ExternalImportState.Importing,
                modifier = Modifier.fillMaxWidth(),
                // 2026-12-18 sweep: whole-import disabled window.
                colors = com.antivocale.app.ui.components.accessibleButtonColors(),
            ) {
                ImportActionLabel(Icons.Default.Link, R.string.external_import_catalog)
            }
            // TASK-796 trial round 3 (maintainer): ONE import path, no
            // choice dialog. The tree picker opens; a model folder imports
            // as itself, a folder holding an Anti-Vocale bundle zip
            // imports the bundle (the Unknown branch auto-detects).
            OutlinedButton(
                onClick = folderPicker,
                enabled = importState !is ModelViewModel.ExternalImportState.Importing,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                // 2026-12-18 sweep: whole-import disabled window.
                colors = com.antivocale.app.ui.components.accessibleOutlinedButtonColors(),
            ) {
                ImportActionLabel(Icons.Default.FolderOpen, R.string.external_import_device)
            }

            // TASK-796 (D2, maintainer design review): the family selector
            // demoted behind an advanced disclosure. Manual choice is the
            // rare path: catalog entries carry their family, folder picks
            // detect it (the chip above), and the manual-link import is the
            // one flow that still consumes this hidden selection (plus a
            // folder pick whose detection stays Unknown, which falls back
            // to the selector's default).
            var familyAdvanced by remember { mutableStateOf(false) }
            TextButton(onClick = { familyAdvanced = !familyAdvanced }) {
                Icon(
                    // AutoMirrored: the collapsed chevron must flip in RTL
                    // like the Gemma entry arrow (review F2).
                    if (familyAdvanced) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.external_family_advanced))
            }
            if (familyAdvanced) {
                // TASK-995: the selector body lives in FamilySelectorPanel
                // (shared with the import dialog, where a deep-linked repo
                // URL must expose the family choice inside the modal).
                FamilySelectorPanel(
                    selection = selection,
                    onSelectionChange = onSelectionChange,
                )
            }


        ExternalImportStateView(importState, allowRetry = true, onCancel = viewModel::cancelExternalImport)

        // Gap between the import buttons/state and the first card
        if (records.isNotEmpty()) Spacer(modifier = Modifier.height(8.dp))

        // Maintainer direction (2026-10-08): the imported list reads in
        // alphabetical order, like a catalog, not in import order.
        // Case-insensitive (mixed-case names would split at the capitals)
        // and remembered (the section recomposes on unrelated state).
        val sortedRecords = remember(records) {
            records.sortedBy { it.displayName.lowercase() }
        }
        sortedRecords.forEachIndexed { index, record ->
            if (index > 0) Spacer(modifier = Modifier.height(8.dp))
            ExternalModelCard(
                record = record,
                isActive = activeBackendId == record.backendId,
                demoted = record.backendId in demotedBackendIds,
                wiped = record.id in externalModelState.wipedIds,
                onUse = { viewModel.useExternalModel(record) },
                onDelete = { onDeleteRequest(record) },
                // A quarantined record can never resolve a benchmark: hide
                // the entry instead of erroring on tap. (A dir-missing
                // record still shows it: the loader fails with a readable
                // "directory not found" reason.)
                onBenchmark = onBenchmark?.takeIf { !record.quarantined }
                    ?.let { cb -> { cb(record) } },
            )
        }

        // Standing notices rendered once at the section level, not per card.
        if (records.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Info, contentDescription = null,
                    modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.external_notice_single_pass),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
                Icon(Icons.Default.Warning, contentDescription = null,
                    modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.external_notice_family),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        }
    }

    // TASK-995: keyed on the prefill so a deep link arriving while the
    // dialog is already open re-initializes the LINK fields with the new
    // URL (remember blocks re-run inside a key change), and a manual open
    // (prefill set to null first) starts from a blank dialog. The
    // catalog-pick state stays OUTSIDE the key (review round 3): a second
    // link re-targets the link fields, it must not silently discard the
    // user's in-progress catalog selection or override form.
    if (urlDialogOpen) {
        var catalogLanguage by remember { mutableStateOf("") }
        var selectedEntry by remember { mutableStateOf<ExternalCatalog.CatalogEntry?>(null) }
        var overrideMode by remember { mutableStateOf(false) }
        var overrideUrl by remember { mutableStateOf("") }
        key(urlDialogPrefill) {
        val catalogState by viewModel.catalogUiState.collectAsState()
        LaunchedEffect(urlDialogOpen) {
            if (urlDialogOpen) viewModel.loadExternalCatalog()
        }
        // TASK-995: a deep-link URL pre-fills the advanced link field; the
        // key(urlDialogPrefill) above re-runs these initializers per link.
        var linkMode by remember { mutableStateOf(urlDialogPrefill != null) }
        var linkUrl by remember { mutableStateOf(urlDialogPrefill.orEmpty()) }

        androidx.compose.material3.AlertDialog(
            onDismissRequest = { urlDialogOpen = false },
            title = { Text(stringResource(R.string.external_catalog_dialog_title)) },
            text = {
                Column {
                    // Source row: the catalog IS the subject of the dialog. The URL
                    // exists only behind "change" (TASK-401: initial information,
                    // not something to keep looking at).
                    when (val cs = catalogState) {
                        is ModelViewModel.CatalogUiState.Loading ->
                            Text(stringResource(R.string.external_catalog_loading),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp))
                        is ModelViewModel.CatalogUiState.Error -> Column {
                            Text(
                                stringResource(R.string.external_catalog_error, cs.message),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(vertical = 4.dp))
                            TextButton(onClick = { viewModel.loadExternalCatalog(true) }) {
                                Text(stringResource(R.string.external_catalog_retry))
                            }
                        }
                        is ModelViewModel.CatalogUiState.Ready -> Unit
                    }
                    if (!overrideMode) {
                        val ready = catalogState as? ModelViewModel.CatalogUiState.Ready
                        if (ready != null) Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                        ) {
                            val label = if (ready.isOverride)
                                stringResource(R.string.external_catalog_custom)
                            else stringResource(R.string.external_catalog_official)
                            Text(
                                stringResource(R.string.external_catalog_source) + ": " + label +
                                    if (ready?.offline == true) " (" +
                                        stringResource(R.string.external_catalog_offline) + ")" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                stringResource(R.string.external_catalog_change),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clickable { overrideMode = true; selectedEntry = null }
                                    .padding(4.dp))
                        }
                        if (ready != null) {
                            LanguageEndonymDropdown(
                                selected = catalogLanguage,
                                onSelect = { catalogLanguage = it; selectedEntry = null },
                                label = stringResource(R.string.external_catalog_language),
                                modifier = Modifier.fillMaxWidth(),
                                blankText = stringResource(R.string.external_catalog_all)
                            )
                            // TASK-790: a real filter, not a sort. The selected
                            // language's entries only; everything else hidden
                            // (remember: recomposition on every row tap).
                            val shown = remember(ready, catalogLanguage) {
                                ExternalCatalog.filterByLanguage(ready.entries, catalogLanguage)
                            }
                            LazyColumn(modifier = Modifier.heightIn(max = 220.dp)) {
                                items(shown, key = { it.entryUrl },
                                    contentType = { "catalog_entry" }) { entry ->
                                    // TASK-898: the selection read moved to the
                                    // row (provider form): a tap invalidates one
                                    // row, not every visible one.
                                    val isSelected = entry.entryUrl == selectedEntry?.entryUrl
                                    CatalogPickRow(entry, isSelected) {
                                        selectedEntry = entry
                                    }
                                }
                                if (shown.isEmpty() && catalogLanguage.isNotBlank()) {
                                    // Blank-language emptiness is an empty
                                    // catalog, not a language miss (review F6).
                                    item {
                                        Text(
                                            stringResource(R.string.external_catalog_no_matches),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 6.dp))
                                    }
                                }
                            }
                        }
                    } else {
                        // Override mode: the one place a URL is typed, pointing at an
                        // INDEX (a list), not a single model.
                        OutlinedTextField(
                            value = overrideUrl,
                            onValueChange = { overrideUrl = it },
                            label = { Text(stringResource(R.string.external_catalog_url)) },
                            placeholder = { Text("https://…/index.json") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row {
                            TextButton(onClick = { overrideMode = false }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                            TextButton(
                                enabled = overrideUrl.isNotBlank(),
                                onClick = {
                                    viewModel.saveExternalCatalogUrl(overrideUrl.trim()) { ok ->
                                        if (ok) overrideMode = false
                                    }
                                }
                            ) { Text(stringResource(R.string.external_catalog_apply)) }
                        }
                        TextButton(onClick = { viewModel.resetExternalCatalogUrl() }) {
                            Text(stringResource(R.string.external_catalog_restore))
                        }
                    }
                    // Selection row: the model is the state, never a URL written
                    // into a field.
                    selectedEntry?.let { entry ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp)
                                .clickable { selectedEntry = null }
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(entry.name, style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold)
                                Text(entry.languages.joinToString(", "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("×", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(4.dp))
                        }
                    }
                    // Advanced branch: an existing link (entry JSON or HF repo), for
                    // the expert path. Never visible in the main flow.
                    if (!linkMode) {
                        Text(
                            stringResource(R.string.external_link_advanced),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable { linkMode = true; selectedEntry = null }
                                .padding(top = 4.dp))
                    } else {
                        OutlinedTextField(
                            value = linkUrl,
                            onValueChange = { linkUrl = it },
                            label = { Text(stringResource(R.string.external_url_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        )
                        // TASK-995: a link URL that is not an entry document
                        // cannot declare its family, and the section's
                        // selector sits behind this modal, so the choice
                        // renders HERE, visible where the import is confirmed
                        // (a hidden default is the GH #93 wrong-family crash
                        // class). Keyed on the LIVE field, not the prefill:
                        // editing an entry URL into a repo URL (or typing
                        // one) must expose the choice; entry/manifest URLs
                        // hide it (their document drives family, a picker
                        // would override it).
                        if (!ExternalModelImporter.isCatalogEntryUrl(linkUrl.trim())) {
                            FamilySelectorPanel(
                                selection = selection,
                                onSelectionChange = onSelectionChange,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    // TASK-995: the busy gate every section button honors; a
                    // deep link may open this dialog while an import runs.
                    enabled = (selectedEntry != null || (linkMode && linkUrl.isNotBlank())) &&
                        importState !is ModelViewModel.ExternalImportState.Importing,
                    // 2026-12-18 sweep: TASK-995 deep links open this dialog
                    // mid-import; the busy gate can hold it disabled for the
                    // whole import.
                    colors = com.antivocale.app.ui.components.accessibleTextButtonColors(),
                    onClick = {
                        val entry = selectedEntry
                        val manual = if (linkMode) linkUrl.trim().isNotBlank() else false
                        urlDialogOpen = false
                        when {
                            entry != null -> viewModel.importExternalFromCatalogEntry(entry)
                            manual -> viewModel.importExternalFromUrl(
                                linkUrl.trim(), selection.family,
                                ctcModelType = selection.ctcModelType,
                                options = selection.options(),
                                languages = selection.languageCodes(),
                            )
                        }
                    }
                ) { Text(stringResource(R.string.external_import)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { urlDialogOpen = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
        } // key(urlDialogPrefill)
    }
}

/**
 * TASK-995 extraction: the import family selector (dropdown + per-family
 * option panels), shared by the Advanced disclosure in the models section
 * and the import dialog's link branch. A deep-linked repo URL cannot
 * declare its family, so the dialog renders this panel in place: the
 * choice must be visible where the import is confirmed, never a hidden
 * default (the GH #93 wrong-family crash class).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FamilySelectorPanel(
    selection: ExternalImportUiState,
    onSelectionChange: (ExternalImportUiState) -> Unit,
) {
    var dropdownExpanded by remember { mutableStateOf(false) }
    var ctcExpanded by remember { mutableStateOf(false) }

    // Each entry carries a help line listing the expected files, mirroring
    // the label + description pattern of the advanced-section button.
    ExposedDropdownMenuBox(
                    expanded = dropdownExpanded,
                    onExpandedChange = { dropdownExpanded = it },
                    modifier = Modifier.padding(bottom = 8.dp)
                ) {
                    ReadOnlyDropdownField(
                        value = familyLabel(selection.family),
                        label = { Text(stringResource(R.string.external_family)) },
                        expanded = dropdownExpanded,
                        modifier = Modifier.fillMaxWidth().menuAnchor()
                    )
                    ExposedDropdownMenu(expanded = dropdownExpanded, onDismissRequest = { dropdownExpanded = false }) {
                        FAMILY_OPTIONS.forEach { (value, labelRes, helpRes) ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(stringResource(labelRes))
                                        Text(
                                            stringResource(helpRes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {
                                    onSelectionChange(selection.withFamily(value))
                                    dropdownExpanded = false
                                }
                            )
                        }
                    }
                }

                // Conditional options panel below the selector.
                when (selection.family) {
                    ModelFamily.CANARY -> CanaryLanguageDropdown(
                        selected = selection.decodeLanguage,
                        onSelect = { onSelectionChange(selection.copy(decodeLanguage = it)) },
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    ModelFamily.WHISPER -> LanguageEndonymDropdown(
                        selected = selection.decodeLanguage,
                        onSelect = { onSelectionChange(selection.copy(decodeLanguage = it)) },
                        label = stringResource(R.string.external_decode_language),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        blankText = stringResource(R.string.external_decode_auto)
                    )
                    ModelFamily.SENSE_VOICE -> {
                        LanguageEndonymDropdown(
                            selected = selection.decodeLanguage,
                            onSelect = { onSelectionChange(selection.copy(decodeLanguage = it)) },
                            label = stringResource(R.string.external_decode_language),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            blankText = stringResource(R.string.external_decode_auto)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.external_option_itn),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = selection.sensevoiceItn,
                                onCheckedChange = { onSelectionChange(selection.copy(sensevoiceItn = it)) }
                            )
                        }
                    }
                    ModelFamily.CTC -> ExposedDropdownMenuBox(
                        expanded = ctcExpanded,
                        onExpandedChange = { ctcExpanded = it },
                        modifier = Modifier.padding(bottom = 8.dp)
                    ) {
                        ReadOnlyDropdownField(
                            value = stringResource(
                                CTC_SUBTYPE_LABELS.firstOrNull { it.first == selection.ctcModelType }
                                    ?.second ?: R.string.external_ctc_subtype_nemo),
                            label = { Text(stringResource(R.string.external_ctc_subtype)) },
                            expanded = ctcExpanded,
                            modifier = Modifier.fillMaxWidth().menuAnchor()
                        )
                        ExposedDropdownMenu(expanded = ctcExpanded, onDismissRequest = { ctcExpanded = false }) {
                            CTC_SUBTYPE_LABELS.forEach { (subtype, labelRes) ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(labelRes)) },
                                    onClick = {
                                        onSelectionChange(selection.copy(ctcModelType = subtype))
                                        ctcExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    else -> {}
                }
}

/** One pickable catalog row: name + declared languages; tapping SELECTS it. */
@Composable
private fun CatalogPickRow(
    entry: ExternalCatalog.CatalogEntry,
    selected: Boolean,
    onTap: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onTap() }
            .padding(vertical = 8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            // TASK-820 follow-up (maintainer): the flags ride the modal rows
            // too, the same derivation as the cards.
            Text(LanguageFlags.titled(entry.name, entry.languages),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface)
            Text(entry.languages.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun ExternalModelCard(
    record: com.antivocale.app.data.ExternalModelRecord,
    isActive: Boolean,
    /** TASK-675: renders the honest silent-decode reason; Use stays available. */
    demoted: Boolean = false,
    /** TASK-965: renders the storage-cleaner cause; the recovery
     *  notification (TASK-963) and the import actions restore it. */
    wiped: Boolean = false,
    onUse: () -> Unit,
    onDelete: () -> Unit,
    onBenchmark: (() -> Unit)? = null,
) {
    // Same container, padding, and button-row pattern as ModelVariantCard:
    // surface color, 12dp inner padding, buttons aligned End with 8dp spacing.
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // TASK-384: expose the active state to talkback (selected) alongside the badge icon
            Row(
                modifier = Modifier.fillMaxWidth().semantics { selected = isActive },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    // TASK-796 (approved mockup): no leading icon; the record's
                    // languages carry flag emoji in the name instead. The plain
                    // name rides the semantics: TalkBack must not read regional
                    // indicators (the TASK-386 class).
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                LanguageFlags.titled(record.displayName, record.languages),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics {
                                    contentDescription = record.displayName
                                })
                            // TASK-996: the fit chip rides beside the title
                            // (the catalog badge-row pattern) and judges the
                            // REAL on-disk size (better truth than the
                            // catalog's estimates).
                            FitBadge(record.sizeBytes / (1024L * 1024))
                        }
                        // TASK-386: plain comma join instead of the middot chain:
                        // " · " was announced as "middle dot" by TalkBack in some locales.
                        Text(
                            // Maintainer direction (2026-10-08): size first
                            // (the deciding fact before a download/use),
                            // then the family, then languages when known.
                            // TASK-797 (GH #128): the family renders through
                            // familyLabel like every import surface - the
                            // raw record.modelType ("nemo_transducer") is
                            // engine data, not display text.
                            (listOf(com.antivocale.app.util.formatFileSize(record.sizeBytes),
                                familyLabel(record.family)) +
                                listOfNotNull(record.languages.joinToString(", ") { code ->
                                    // Display names like every other language
                                    // surface (the filter dropdown; code
                                    // review F7).
                                    com.antivocale.app.util.LanguageNames.nativeLanguageName(code)
                                }.takeIf { record.languages.isNotEmpty() }))
                                .joinToString(", "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (isActive) {
                    // TASK-786: the radio dot marks the active external
                    // model and the in-use line; catalog cards carry the
                    // "Active" pill instead (text wins where there is room).
                    Icon(
                        Icons.Default.RadioButtonChecked,
                        contentDescription = stringResource(R.string.active_badge),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            // TASK-675: the honest one-line reason on a demoted card.
            if (demoted) {
                Text(
                    text = stringResource(R.string.model_demoted_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // TASK-965: the storage-cleaner cause on a wiped card (the
            // bare "the model is gone" was the reporter's complaint).
            if (wiped) {
                Text(
                    text = stringResource(R.string.external_model_wiped_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // Action buttons: same arrangement as ModelVariantCard since the
            // 2026-10-08 road test (Use primary, the rest behind the kebab).
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (!isActive) {
                    // 2026-10-08 road test: weight(1f) like the base cards' Use,
                    // so the button shape matches across the two card families.
                    UseModelButton(onClick = onUse, modifier = Modifier.weight(1f))
                }
                VariantOverflowMenu(
                    onBenchmarkClick = onBenchmark,
                    onDeleteClick = onDelete,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

// ==================== Speed comparison dialog ====================

/**
 * Static model speed/quality comparison shown from the Whisper section header.
 * Pure informational content — no model state involved.
 */

/** TASK-942: the table's size column is catalog data, composed per row
 *  (the old speed_comparison_*_size strings baked one copy per locale). A
 *  missing pair degrades to a dash instead of crashing composition: the
 *  dialog is informational, and ModelSpeedRowsTest pins the eight pairs. */
@Composable
private fun catalogSpeedSize(entryId: String, variantName: String): String {
    val size = BundledCatalog.byId(entryId)?.variant(variantName)?.estimatedSizeMB
        ?: return stringResource(R.string.speed_comparison_size_missing)
    return stringResource(R.string.speed_comparison_size_format, size)
}

@Composable
private fun SpeedComparisonDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.speed_comparison_title),
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.speed_comparison_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))

                // Comparison table
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        // Header row. TASK-386 (WCAG 1.3.1): header cells carry
                        // heading semantics so TalkBack users can jump past the
                        // table header instead of hearing four flat cells.
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                stringResource(R.string.speed_comparison_header_model),
                                modifier = Modifier.weight(2f).semantics { heading() },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                stringResource(R.string.speed_comparison_header_size),
                                modifier = Modifier.weight(1f).semantics { heading() },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                stringResource(R.string.speed_comparison_header_speed),
                                modifier = Modifier.weight(1f).semantics { heading() },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                stringResource(R.string.speed_comparison_header_quality),
                                modifier = Modifier.weight(1.5f).semantics { heading() },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        // Whisper Turbo (best Whisper speed/quality balance)
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_turbo_name),
                            size = catalogSpeedSize("whisper", "turbo"),
                            speed = stringResource(R.string.speed_comparison_turbo_speed),
                            quality = stringResource(R.string.speed_comparison_turbo_quality)
                        )
                        // Whisper Medium
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_medium_name),
                            size = catalogSpeedSize("whisper", "medium"),
                            speed = stringResource(R.string.speed_comparison_medium_speed),
                            quality = stringResource(R.string.speed_comparison_medium_quality)
                        )
                        // Whisper Small
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_small_name),
                            size = catalogSpeedSize("whisper", "small"),
                            speed = stringResource(R.string.speed_comparison_small_speed),
                            quality = stringResource(R.string.speed_comparison_small_quality)
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        // Distil Italian (best Italian quality)
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_distil_it_name),
                            size = catalogSpeedSize("whisper", "distil-large-v3-it"),
                            speed = stringResource(R.string.speed_comparison_distil_it_speed),
                            quality = stringResource(R.string.speed_comparison_distil_it_quality),
                            badge = stringResource(R.string.speed_comparison_distil_it_note),
                            muted = false
                        )
                        // Parakeet TDT (recommended)
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_parakeet_name),
                            size = catalogSpeedSize("sherpa-onnx", "stock-int8"),
                            speed = stringResource(R.string.speed_comparison_parakeet_speed),
                            quality = stringResource(R.string.speed_comparison_parakeet_quality),
                            badge = stringResource(R.string.speed_comparison_parakeet_note),
                            muted = false
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        // Qwen3-ASR (broadest language coverage)
                        val qwen3LanguageCount = BundledCatalog
                            .byId(BuiltInBackendIds.QWEN3_ASR)?.languages?.size
                            ?: error("bundled catalog is missing qwen3-asr")
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_qwen3_name),
                            size = catalogSpeedSize("qwen3-asr", "0.6b-int4"),
                            speed = stringResource(R.string.speed_comparison_qwen3_speed),
                            quality = stringResource(
                                R.string.speed_comparison_qwen3_quality, qwen3LanguageCount)
                        )
                        // GigaAM v4 (Russian and English)
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_gigaam_name),
                            size = catalogSpeedSize("gigaam", "v4"),
                            speed = stringResource(R.string.speed_comparison_gigaam_speed),
                            quality = stringResource(R.string.speed_comparison_gigaam_quality)
                        )
                        // Nemotron (streaming, experimental)
                        ComparisonRow(
                            name = stringResource(R.string.speed_comparison_nemotron_name),
                            size = catalogSpeedSize("nemotron-streaming", "1120ms-int8"),
                            speed = stringResource(R.string.speed_comparison_nemotron_speed),
                            quality = stringResource(R.string.speed_comparison_nemotron_quality)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dismiss))
            }
        }
    )
}

@Composable
private fun ComparisonRow(
    name: String,
    size: String,
    speed: String,
    quality: String,
    badge: String? = null,
    muted: Boolean = false
) {
    val textColor = if (muted) MaterialTheme.colorScheme.onSurfaceVariant
                     else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Text(name, modifier = Modifier.weight(2f), style = MaterialTheme.typography.bodySmall, color = textColor)
        Text(size, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(speed, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (badge != null) {
            Column(modifier = Modifier.weight(1.5f)) {
                Text(quality, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(badge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        } else {
            Text(quality, modifier = Modifier.weight(1.5f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * GH #49: one-line audio-length capability shown in the model list BEFORE the
 * download, so users can make an informed decision (metadata-driven; see
 * [audioLimit]). Terminology mirrors FAQ.md.
 */
@Composable
private fun AudioLimitLabel(limit: AudioLimit) {
    // The model_info_max_audio* family (translated in all locales); the
    // capped form is the model's own limit, the no-limit form states the
    // app ceilings for the path such models actually take (GH #49 origin,
    // TASK-1036 wording).
    // TASK-1122 increment 4 (GH #190): the streaming path refuses no
    // duration, so chunk-capable models carry no hours claim at all and
    // the whole-file-only rows name the device-memory bound. The refusal
    // error (error_audio_too_long_whole_file) carries the exact per-device
    // minutes; README/FAQ prose and the fastlane full_description listings
    // state the no-length-limit claim.
    val text = when (limit) {
        is AudioLimit.HardCap ->
            stringResource(R.string.model_info_max_audio) + ": " +
                pluralStringResource(R.plurals.model_info_max_audio_seconds, limit.seconds, limit.seconds)
        AudioLimit.ChunkedAnyLength ->
            stringResource(R.string.model_limit_chunked)
        // TASK-1059 (GH #190): forced VAD alignment pins the decode to
        // whole-file PCM; a no-length-limit claim would promise a path
        // this model can never take. No device-dependent number here
        // (TASK-1036 rule): the refusal error carries the exact device
        // ceiling.
        AudioLimit.ChunkedMemoryCapped ->
            stringResource(R.string.model_limit_chunked_memory_capped)
        AudioLimit.NoKnownLimit ->
            stringResource(R.string.model_info_max_audio_unlimited)
    }
    // TASK-383 (1.4.3/1.4.4): 11sp tertiary-on-surfaceVariant was below 4.5:1 in
    // most palettes (2.5-5.7); labelMedium + primary improves it but is STILL
    // under 4.5:1 on surfaceVariant in DefaultDark (3.5), WhatsAppLight (3.1)
    // and TelegramLight (3.3). onSurfaceVariant-style fixes rejected; needs a
    // follow-up (GH #49's capability line).
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary
    )
}


// ---- TASK-742 (GH #124): bundle-export helpers ----

/** The installed dir of a catalog variant, or null when absent. */
private fun entryDirFor(
    context: android.content.Context,
    entryId: String,
    variantName: String,
): java.io.File? =
    SherpaModelDownloader.of(entryId).getModelPath(context, variantName)?.let { java.io.File(it) }

private fun exportFileName(entryId: String, variantName: String?): String =
    "antivocale-model-$entryId-${variantName ?: "default"}.zip"

/**
 * TASK-1021 (trial round 2): the header stack's collapse toggle. Collapsed
 * leaves only this row so the model cards start one tap earlier; expanded
 * restores the full controls. The chevron announces expand/collapse.
 */
@Composable
private fun ModelHeaderCollapseToggle(expanded: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.models_header_toggle_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onToggle, modifier = Modifier.size(28.dp)) {
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) R.string.a11y_collapse else R.string.a11y_expand),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * TASK-1023: the Models-tab recovery banner (the wiped-imports notice's
 * landing context; the friction story lives on
 * [com.antivocale.app.data.ExternalImportRepairer.forgetWipedImports]).
 * The title row EXPANDS to name every missing model (the maintainer's
 * trial finding: with five gone, "which ones?" is the decision's other
 * half); collapsed keeps the card one line tall. No confirm dialog on
 * Forget: the notification's own Remove action already deletes without
 * one and the records are re-importable. Recover is the filled button:
 * recovery, not removal, is the happy path.
 */
@Composable
private fun WipedImportsBanner(names: List<String>, onRecover: () -> Unit, onForget: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val expandStateText = stringResource(
        if (expanded) R.string.a11y_collapse else R.string.a11y_expand)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.MODEL_RECOVERY_BANNER),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // The whole title row toggles the list (TASK-382's idiom:
            // whole-target clickable, Role.Button, and the expanded state
            // announced on the ROW, which is the focus target, not the
            // chevron).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .semantics { stateDescription = expandStateText },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.wiped_banner_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.a11y_collapse else R.string.a11y_expand),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                text = stringResource(R.string.wiped_banner_text, names.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (expanded) {
                // Bullet as its own column with a hanging indent: a long
                // unbroken name (an id-like displayName) wraps under
                // ITSELF, never orphaning the bullet on a line of its own
                // (the in-text 'bullet space' prefix breaks only at the
                // space). The Row mirrors with the layout direction; the
                // bullet itself is invisible to TalkBack.
                names.forEach { name ->
                    Row {
                        Text(
                            text = "•",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .clearAndSetSemantics { }
                                .padding(top = 1.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.align(Alignment.End),
            ) {
                TextButton(onClick = onForget) {
                    Text(stringResource(R.string.wiped_imports_remove_action))
                }
                Button(onClick = onRecover) {
                    Text(stringResource(R.string.wiped_imports_recover_action))
                }
            }
        }
    }
}

/**
 * TASK-1021: the suggestion filter's two chips. "Tutti i modelli" and the
 * suggestion chip are one segmented pair (never both off); the marker
 * signals curation, not a mere filter, per the maintainer's copy direction.
 */
@Composable
private fun DeviceFitFilterRow(
    suggested: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = !suggested,
            onClick = { onToggle(false) },
            label = { Text(stringResource(R.string.models_fit_filter_all)) },
        )
        FilterChip(
            selected = suggested,
            onClick = { onToggle(true) },
            label = { Text(stringResource(R.string.models_fit_filter_suggested)) },
            leadingIcon = { Text("✦", style = MaterialTheme.typography.labelMedium) },
        )
    }
}

/**
 * TASK-1021: the dynamic summary above the list. Filtered: what fits and
 * where the rest went; unfiltered: how many fit and what the filter does.
 */
@Composable
private fun DeviceFitSummaryLine(
    suggested: Boolean,
    inBandCount: Int,
    totalCount: Int,
) {
    MetaLineRow(
        icon = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        text = if (suggested) {
            stringResource(R.string.models_fit_summary_on, inBandCount)
        } else {
            stringResource(R.string.models_fit_summary_off, inBandCount, totalCount)
        },
    )
}
