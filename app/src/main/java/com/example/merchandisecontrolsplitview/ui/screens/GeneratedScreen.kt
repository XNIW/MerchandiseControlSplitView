package com.example.merchandisecontrolsplitview.ui.screens

import com.example.merchandisecontrolsplitview.ui.MobileSyncInteractionTestHooks

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.animateContentSize
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.ScanOptions.ALL_CODE_TYPES
import com.example.merchandisecontrolsplitview.PortraitCaptureActivity
import com.example.merchandisecontrolsplitview.viewmodel.ExcelViewModel
import com.example.merchandisecontrolsplitview.ui.components.ZoomableExcelGrid
import com.example.merchandisecontrolsplitview.ui.theme.appColors
import com.example.merchandisecontrolsplitview.ui.theme.appSpacing
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Calculate
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Sync
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import com.example.merchandisecontrolsplitview.R
import com.example.merchandisecontrolsplitview.data.SyncStatus
import com.example.merchandisecontrolsplitview.ui.navigation.GeneratedExitReason
import com.example.merchandisecontrolsplitview.util.formatClCount
import com.example.merchandisecontrolsplitview.util.formatClSummaryMoney
import com.example.merchandisecontrolsplitview.util.formatClPriceInput
import com.example.merchandisecontrolsplitview.util.formatClPricePlainDisplay
import com.example.merchandisecontrolsplitview.util.formatClQuantityDisplayReadOnly
import com.example.merchandisecontrolsplitview.util.normalizeClPriceInput
import com.example.merchandisecontrolsplitview.util.normalizeClQuantityInput
import com.example.merchandisecontrolsplitview.util.parseUserNumericInput
import com.example.merchandisecontrolsplitview.util.parseUserPriceInput
import com.example.merchandisecontrolsplitview.util.parseUserQuantityInput
import com.example.merchandisecontrolsplitview.util.OptionalNumericInputStatus
import com.example.merchandisecontrolsplitview.util.validateOptionalUserPriceInput
import com.example.merchandisecontrolsplitview.util.validateOptionalUserQuantityInput
import com.example.merchandisecontrolsplitview.util.getLocalizedHeader
import com.example.merchandisecontrolsplitview.viewmodel.DatabaseViewModel
import com.example.merchandisecontrolsplitview.viewmodel.ScannedBarcodeLookupResult
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.animation.AnimatedVisibility
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalFocusManager
import com.example.merchandisecontrolsplitview.viewmodel.UiState
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import android.content.Intent
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.ui.text.style.TextOverflow

/**
 * Whether auxiliary old-price UI should show: old parses to a non-zero price and differs
 * from the current value the user can see.
 */
private fun oldPurchasePriceDiffersFromCurrent(current: String, old: String): Boolean {
    val oldPrice = parseUserPriceInput(old.trim()) ?: return false
    if (oldPrice.isZeroPriceForDisplay()) return false
    val currentPrice = parseUserPriceInput(current.trim())
    return currentPrice == null || !currentPrice.matchesPriceForDisplay(oldPrice)
}

private fun Double.isZeroPriceForDisplay(): Boolean =
    this == 0.0 || formatClPricePlainDisplay(this) == formatClPricePlainDisplay(0.0)

private fun Double.matchesPriceForDisplay(other: Double): Boolean =
    compareTo(other) == 0 || formatClPricePlainDisplay(this) == formatClPricePlainDisplay(other)

/**
 * UI-local summary aligned with History `paymentTotal`, kept here to avoid widening the
 * ViewModel API for a presentation-only refinement.
 */
private fun calculateCurrentEffectivePaymentTotal(
    data: List<List<String>>,
    editable: List<List<MutableState<String>>>,
    complete: List<Boolean>
): Double {
    val header = data.firstOrNull() ?: return 0.0
    val purchasePriceIndex = header.indexOf("purchasePrice")
    val originalQuantityIndex = header.indexOf("quantity")
    val discountedPriceIndex = header.indexOf("discountedPrice")
    val discountIndex = header.indexOf("discount")
    var paymentTotal = 0.0

    data.drop(1).forEachIndexed { index, rowData ->
        val modelIndex = index + 1
        if (complete.getOrNull(modelIndex) != true) return@forEachIndexed

        val effectiveQuantityInput = editable.getOrNull(modelIndex)?.getOrNull(0)?.value.orEmpty()
        val originalQuantityInput = rowData.getOrNull(originalQuantityIndex).orEmpty()
        val quantity = parseUserQuantityInput(
            effectiveQuantityInput.ifBlank { originalQuantityInput }
        ) ?: 0.0

        if (quantity <= 0.0) return@forEachIndexed

        val purchasePrice = parseUserPriceInput(rowData.getOrNull(purchasePriceIndex)) ?: 0.0
        val discountedPrice = parseUserPriceInput(rowData.getOrNull(discountedPriceIndex))
        val discountPercent = parseUserNumericInput(rowData.getOrNull(discountIndex))
        val effectivePaymentPrice = when {
            discountedPrice != null -> discountedPrice
            discountPercent != null -> purchasePrice * (1 - (discountPercent / 100))
            else -> purchasePrice
        }

        paymentTotal += effectivePaymentPrice * quantity
    }

    return paymentTotal
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GeneratedScreen(
    excelViewModel: ExcelViewModel,
    databaseViewModel: DatabaseViewModel,
    onExit: (GeneratedExitReason) -> Unit,
    onNavigateToDatabase: () -> Unit,
    entryUid: Long,
    isNewEntry: Boolean,
    isManualEntry: Boolean
) {
    val spacing = MaterialTheme.appSpacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val productAlreadyInListText = stringResource(R.string.product_already_in_list)
    val productFoundInDbText = stringResource(R.string.product_found_in_db)
    val notFoundText = stringResource(R.string.not_found)
    val noScannerResultText = stringResource(R.string.no_scanner_result)
    val fileExportedSuccessfullyText = stringResource(R.string.file_exported_successfully)
    val exportFailedText = stringResource(R.string.error_export_generic)
    val appNameText = stringResource(R.string.app_name)
    val shareXlsxText = stringResource(R.string.share_xlsx)
    val shareExportMessageText = stringResource(
        R.string.share_export_message,
        appNameText
    )
    val scanPromptText = stringResource(R.string.scan_prompt)
    val supplierManualText = stringResource(R.string.supplier_manual)
    val syncAnalysisStartedText = stringResource(R.string.sync_analysis_started)
    val noValidRowsToSyncText = stringResource(R.string.no_valid_rows_to_sync)
    val openDatabaseText = stringResource(R.string.open_database)
    val generatedExitSaveFailedText = stringResource(R.string.generated_exit_save_failed)
    val exportDatabaseFilenamePrefix = stringResource(R.string.export_database_filename_prefix)
        .replace(Regex("""[\\/:*?"<>|]"""), "_")
    val historyActionMessage by excelViewModel.historyActionMessage

    DisposableEffect(Unit) {
        onDispose {
            excelViewModel.clearOriginalState()
        }
    }

    val excelData by remember { derivedStateOf { excelViewModel.excelData } }
    val editableValues by remember { derivedStateOf { excelViewModel.editableValues } }
    val completeStates by remember { derivedStateOf { excelViewModel.completeStates } }
    val generated by excelViewModel.generated
    val historyListEntries by excelViewModel.historyListEntries.collectAsState()
    val (syncStatus, wasExported, _) = excelViewModel.currentEntryStatus.value
    val errorIndexes by excelViewModel.errorRowIndexes
    val validErrorIndexes = remember(excelData, errorIndexes) {
        errorIndexes.filter { it in 1 until excelData.size }.toSet()
    }
    val currentEffectivePaymentTotal by remember(excelData, editableValues, completeStates) {
        derivedStateOf {
            calculateCurrentEffectivePaymentTotal(
                data = excelData,
                editable = editableValues,
                complete = completeStates
            )
        }
    }
    val initialOrderTotalText by remember {
        derivedStateOf { formatClSummaryMoney(excelViewModel.initialOrderTotal) }
    }
    val initialTotalQuantityText by remember {
        derivedStateOf { formatClQuantityDisplayReadOnly(excelViewModel.initialTotalQuantity) }
    }
    val currentEffectiveTotalText by remember {
        derivedStateOf { formatClSummaryMoney(currentEffectivePaymentTotal) }
    }

    // Dialog & search state
    var showSearchDialog by remember { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
    var searchMatches by remember { mutableStateOf(setOf<Pair<Int, Int>>()) }
    var showInfoDialog by remember { mutableStateOf(false) }
    var infoRowIndex by remember { mutableIntStateOf(-1) }
    var infoDialogFocusField by remember { mutableIntStateOf(0) }
    var showCalcDialog by remember { mutableStateOf(false) }
    var calcInput by remember { mutableStateOf("") }
    var calcRowIndex by remember { mutableIntStateOf(-1) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var titleText by remember { mutableStateOf("") }
    var renameText by remember { mutableStateOf("") }

    var supplierNameForRename by remember { mutableStateOf(excelViewModel.supplierName) }
    var categoryNameForRename by remember { mutableStateOf(excelViewModel.categoryName) }
    var supplierExpanded by remember { mutableStateOf(false) }
    var categoryExpanded by remember { mutableStateOf(false) }

    // Precarica le liste quando apro il dialog
    LaunchedEffect(showRenameDialog) {
        if (showRenameDialog) {
            databaseViewModel.onSupplierSearchQueryChanged("")
            databaseViewModel.onCategorySearchQueryChanged("")
        }
    }

    val currentEntryName by excelViewModel.currentEntryName
    val currentEntryFileName by excelViewModel.currentEntryFileName
    val currentConfiguration = LocalConfiguration.current
    val currentLocale = remember(currentConfiguration) { Locale.getDefault() }
    val currentEntryListItem = remember(historyListEntries, entryUid) {
        historyListEntries.firstOrNull { it.uid == entryUid }
    }
    val currentEntryTimestampText = remember(currentEntryListItem, currentLocale) {
        currentEntryListItem
            ?.timestamp
            ?.takeIf { it.isNotBlank() }
            ?.let { formatHistoryEntryContextTimestamp(it, currentLocale) }
    }
    val genericTitleFallback = stringResource(R.string.history_session_title_fallback_generic)
    val titleSupplier = currentEntryListItem?.supplier ?: excelViewModel.supplierName
    val titleTimestamp = currentEntryListItem?.timestamp.orEmpty()
    val titleTimestampText = remember(titleTimestamp, currentLocale) {
        formatHistoryEntryContextTimestamp(titleTimestamp, currentLocale)
    }
    val contextTitleFallback = stringResource(
        R.string.history_session_title_fallback_context,
        titleSupplier.trim(),
        titleTimestampText
    )
    val displayTitleText = remember(
        titleText,
        titleSupplier,
        titleTimestamp,
        currentLocale,
        contextTitleFallback,
        genericTitleFallback
    ) {
        formatHistorySessionDisplayTitle(
            displayName = titleText,
            supplier = titleSupplier,
            timestamp = titleTimestamp,
            locale = currentLocale,
            contextFallback = contextTitleFallback,
            genericFallback = genericTitleFallback
        )
    }

    var showManualEntryDialog by remember { mutableStateOf(false) }
    var productToEditIndex by remember { mutableStateOf<Int?>(null) }

    var productDataToPrefill by remember { mutableStateOf<com.example.merchandisecontrolsplitview.data.Product?>(null) }
    LaunchedEffect(entryUid, currentEntryName) {
        titleText = currentEntryName
    }

    var showGenericCalcDialog by remember { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }
    var showCompleteExitSyncDialog by rememberSaveable(entryUid) { mutableStateOf(false) }
    var pendingExitAfterSuccessfulSync by rememberSaveable(entryUid) { mutableStateOf(false) }
    var completionCardDismissedInVisit by rememberSaveable(entryUid) { mutableStateOf(false) }
    var completionCardResetCounter by rememberSaveable(entryUid) { mutableIntStateOf(0) }
    var wasSheetCompleteInVisit by rememberSaveable(entryUid) { mutableStateOf(false) }
    var syncActionInFlight by rememberSaveable(entryUid) { mutableStateOf(false) }
    var syncLoadingObserved by rememberSaveable(entryUid) { mutableStateOf(false) }
    var exportActionPending by rememberSaveable(entryUid) { mutableStateOf(false) }
    var pendingGeneratedExitReason by rememberSaveable(entryUid) {
        mutableStateOf(GeneratedExitReason.Done)
    }
    // Stato per mostrare il caricamento durante il salvataggio o il ripristino
    var isSavingOrReverting by remember { mutableStateOf(false) }
    var isExiting by remember { mutableStateOf(false) }

    var headerDialogIndex by remember { mutableStateOf<Int?>(null) }
    var showCustomHeaderDialog by remember { mutableStateOf(false) }
    var customHeader by remember { mutableStateOf("") }

    var isInfoDialogInEditMode by remember { mutableStateOf(false) }

    // TASK-047: filter errori + column picker overflow
    var showOnlyErrorRows by remember { mutableStateOf(false) }
    var progressCardExpanded by rememberSaveable(entryUid) { mutableStateOf(false) }
    var showColumnPickerDialog by remember { mutableStateOf(false) }
    // Auto-reset filter when there are no error rows
    LaunchedEffect(validErrorIndexes) {
        if (validErrorIndexes.isEmpty()) showOnlyErrorRows = false
    }

    val secondProductNameState = remember { mutableStateOf(TextFieldValue()) }
    val barcodeState = remember { mutableStateOf(TextFieldValue()) }
    val itemNumberState = remember { mutableStateOf(TextFieldValue()) }
    val quantityState = remember { mutableStateOf(TextFieldValue()) }
    val totalPriceState = remember { mutableStateOf(TextFieldValue()) }
    val purchasePriceState = remember { mutableStateOf(TextFieldValue()) }
    val oldPurchasePriceState = remember { mutableStateOf(TextFieldValue()) }
    val oldRetailPriceState = remember { mutableStateOf(TextFieldValue()) }
    val productNameState = remember { mutableStateOf(TextFieldValue()) }

    var scannedBarcodeForManualAdd by remember { mutableStateOf<String?>(null) }

    val possibleKeys = listOf(
        "barcode", "quantity", "purchasePrice", "retailPrice", "totalPrice",
        "productName", "secondProductName", "itemNumber", "supplier", "rowNumber",
        "discount", "discountedPrice"
    )
    val snackbarHostState = remember { SnackbarHostState() }
    val importAnalysisResult by databaseViewModel.importAnalysisResult.collectAsState()
    val dbUiState by databaseViewModel.uiState.collectAsState()
    val isExporting by excelViewModel.isExporting
    val exportProgress by excelViewModel.exportProgress
    val isManualDraftEmpty = isManualEntry && excelData.size <= 1
    val isSheetComplete by remember(generated, isManualEntry, excelData, completeStates) {
        derivedStateOf {
            val dataSize = excelData.size
            val manualDraftEmpty = isManualEntry && dataSize <= 1
            generated &&
                dataSize > 1 &&
                !manualDraftEmpty &&
                completeStates.size >= dataSize &&
                (1 until dataSize).all { row -> completeStates.getOrNull(row) == true }
        }
    }
    val canOfferSync = syncStatus != SyncStatus.SYNCED_SUCCESSFULLY
    val canOfferExport = !wasExported
    val isExportActionInProgress = isExporting || exportActionPending
    val canRunSyncAction = !syncActionInFlight && !pendingExitAfterSuccessfulSync && !isExiting && !isSavingOrReverting
    val canRunExportAction = !isExportActionInProgress && !isExiting && !isSavingOrReverting
    val shouldShowSyncBeforeExitDialog =
        isSheetComplete &&
            canOfferSync &&
            !isManualDraftEmpty &&
            !isExiting &&
            !isSavingOrReverting &&
            !pendingExitAfterSuccessfulSync
    val showCompletionCard =
        isSheetComplete &&
            (canOfferSync || canOfferExport) &&
            !completionCardDismissedInVisit &&
            !isExiting &&
            !isSavingOrReverting &&
            !pendingExitAfterSuccessfulSync
    val syncNowText = stringResource(R.string.sync_with_database)
    val exportNowText = stringResource(R.string.export_now)
    val completionCardTitle = stringResource(R.string.generated_complete_card_title)
    val completionCardDismissText = stringResource(R.string.generated_complete_card_dismiss)
    val completionCardMessage = when {
        !canOfferSync && canOfferExport -> stringResource(R.string.generated_complete_card_message_export_only)
        syncStatus == SyncStatus.ATTEMPTED_WITH_ERRORS && wasExported ->
            stringResource(R.string.generated_complete_card_message_sync_retry_exported)
        syncStatus == SyncStatus.ATTEMPTED_WITH_ERRORS ->
            stringResource(R.string.generated_complete_card_message_sync_retry)
        wasExported -> stringResource(R.string.generated_complete_card_message_sync_pending_exported)
        else -> stringResource(R.string.generated_complete_card_message_sync_pending)
    }

    fun performGeneratedExit(exitReason: GeneratedExitReason = pendingGeneratedExitReason) {
        MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
            entryUid,"b6-source:history:generated-exit")
        if (isSavingOrReverting || isExiting) return

        isExiting = true
        scope.launch {
            val saveSucceeded = try {
                excelViewModel.saveCurrentStateToHistory(entryUid)
            } catch (_: Exception) {
                false
            }

            if (!saveSucceeded) {
                isExiting = false
                pendingExitAfterSuccessfulSync = false
                snackbarHostState.showSnackbar(
                    message = generatedExitSaveFailedText,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short
                )
                return@launch
            }

            try {
                onExit(exitReason)
            } finally {
                pendingExitAfterSuccessfulSync = false
                isExiting = false
            }
        }
    }

    var exportLoadingTimedOut by remember { mutableStateOf(false) }
    var databaseLoadingTimedOut by remember { mutableStateOf(false) }
    val isDatabaseLoading = dbUiState is UiState.Loading
    val showExportLoadingDialog = isExporting && !exportLoadingTimedOut
    val showDatabaseLoadingDialog = isDatabaseLoading && !databaseLoadingTimedOut

    LaunchedEffect(isExporting) {
        if (!isExporting) {
            exportLoadingTimedOut = false
        }
    }

    LaunchedEffect(isDatabaseLoading) {
        if (!isDatabaseLoading) {
            databaseLoadingTimedOut = false
        }
    }

    LaunchedEffect(entryUid, isSheetComplete) {
        if (isSheetComplete && !wasSheetCompleteInVisit) {
            completionCardDismissedInVisit = false
            completionCardResetCounter++
        }
        if (!isSheetComplete) {
            showCompleteExitSyncDialog = false
        }
        wasSheetCompleteInVisit = isSheetComplete
    }

    LaunchedEffect(syncActionInFlight, importAnalysisResult, dbUiState) {
        if (!syncActionInFlight) {
            syncLoadingObserved = false
            return@LaunchedEffect
        }

        when {
            importAnalysisResult != null -> {
                syncActionInFlight = false
                syncLoadingObserved = false
            }
            dbUiState is UiState.Loading -> syncLoadingObserved = true
            syncLoadingObserved -> {
                syncActionInFlight = false
                syncLoadingObserved = false
            }
        }
    }

    LaunchedEffect(syncStatus, importAnalysisResult, syncActionInFlight, pendingExitAfterSuccessfulSync) {
        if (!pendingExitAfterSuccessfulSync) return@LaunchedEffect

        when {
            syncStatus == SyncStatus.SYNCED_SUCCESSFULLY -> performGeneratedExit()
            !syncActionInFlight && importAnalysisResult == null -> pendingExitAfterSuccessfulSync = false
        }
    }

    fun requestGeneratedExit(exitReason: GeneratedExitReason) {
        if (
            isSavingOrReverting ||
            isExiting ||
            pendingExitAfterSuccessfulSync ||
            showExitDialog ||
            showCompleteExitSyncDialog
        ) {
            return
        }

        pendingGeneratedExitReason = exitReason

        if (isManualDraftEmpty) {
            showExitDialog = true
            return
        }

        if (shouldShowSyncBeforeExitDialog) {
            showCompleteExitSyncDialog = true
            return
        }

        performGeneratedExit(exitReason)
    }

    BackHandler(enabled = !showExitDialog && !showCompleteExitSyncDialog && !pendingExitAfterSuccessfulSync) {
        requestGeneratedExit(GeneratedExitReason.SystemBack)
    }

    var pendingScan by remember(databaseViewModel) { mutableStateOf<PendingScan?>(null) }
    pendingScan?.takeIf { isManualEntry && !showManualEntryDialog }?.let { pending ->
        CatalogScanDialog(pending, databaseViewModel, { pendingScan = null }) { code ->
            scope.launch {
                val fresh = databaseViewModel.lookupScannedBarcode(code, pending.ticket)
                if (!databaseViewModel.scanIsCurrent(pending.ticket) || showManualEntryDialog ||
                    !isManualEntry || excelData.firstOrNull()?.contains("barcode") != true) return@launch
                val index = manualBarcodeIndex(excelData, code)
                if (index < 0 && fresh !is ScannedBarcodeLookupResult.Resolved &&
                    !(fresh is ScannedBarcodeLookupResult.VerifyOnline && fresh.owner == pending.owner &&
                        databaseViewModel.canCreateAfterRemoteMiss(pending.ticket))) return@launch
                productToEditIndex = index.takeIf { it >= 0 }
                productDataToPrefill = (fresh as? ScannedBarcodeLookupResult.Resolved)?.destination?.takeIf { index < 0 }
                scannedBarcodeForManualAdd = code.takeIf { index < 0 && productDataToPrefill == null }
                showManualEntryDialog = true
            }
        }
    }
    var cameraTicket by rememberSaveable(entryUid) { mutableStateOf<String?>(null) }
    val scanFailure = stringResource(R.string.scanner_product_lookup_failed)
    val scanNeedsVerification = stringResource(R.string.catalog_verification_required)
    fun resolveManualBarcode(code: String, ticket: DatabaseViewModel.ScanTicket) {
        if (!databaseViewModel.scanIsCurrent(ticket) || showManualEntryDialog) return
        fun openGridMatch(): Boolean {
            val index = manualBarcodeIndex(excelData, code)
            if (index < 0) return false
            productToEditIndex = index
            productDataToPrefill = null
            scannedBarcodeForManualAdd = null
            Toast.makeText(context, productAlreadyInListText, Toast.LENGTH_SHORT).show()
            showManualEntryDialog = true
            return true
        }
        if (excelData.firstOrNull()?.contains("barcode") != true || openGridMatch()) return
        scope.launch {
            val lookup = databaseViewModel.lookupScannedBarcode(code, ticket)
            if (!databaseViewModel.scanIsCurrent(ticket) || showManualEntryDialog ||
                excelData.firstOrNull()?.contains("barcode") != true || openGridMatch()) return@launch
            when (lookup) {
                is ScannedBarcodeLookupResult.Resolved -> {
                    productToEditIndex = null
                    scannedBarcodeForManualAdd = null
                    productDataToPrefill = lookup.destination
                    Toast.makeText(context, productFoundInDbText, Toast.LENGTH_SHORT).show()
                }
                is ScannedBarcodeLookupResult.VerifyOnline -> {
                    pendingScan = PendingScan(code, ticket, lookup.owner)
                    return@launch
                }
                ScannedBarcodeLookupResult.AbsentOffline -> {
                    productToEditIndex = null
                    productDataToPrefill = null
                    scannedBarcodeForManualAdd = code
                }
                ScannedBarcodeLookupResult.StaleScope -> return@launch
                else -> {
                    Toast.makeText(context, if (lookup == ScannedBarcodeLookupResult.Failed)
                        scanFailure else scanNeedsVerification, Toast.LENGTH_LONG).show()
                    return@launch
                }
            }
            showManualEntryDialog = true
        }
    }

    var keyboardTicket by remember(entryUid, databaseViewModel) { mutableStateOf<DatabaseViewModel.ScanTicket?>(null) }
    keyboardTicket?.takeIf { isManualEntry && !showManualEntryDialog }?.let { ticket ->
        if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) {
            ManualBarcodeDialog(onDismiss = { keyboardTicket = null }) { code ->
                keyboardTicket = null
                if (!isExiting && !isSavingOrReverting && !pendingExitAfterSuccessfulSync) {
                    resolveManualBarcode(code, ticket)
                }
            }
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val camera = databaseViewModel.consumeCamera(cameraTicket)
        cameraTicket = null
        result?.contents?.let { code ->
            if (isManualEntry) {
                val ticket = camera ?: return@let
                resolveManualBarcode(code, ticket)
            } else {
                val matches =
                    excelData.flatMapIndexed { r, row -> row.mapIndexedNotNull { c, v -> if (v == code) r to c else null } }
                        .toSet()
                if (matches.isNotEmpty()) {
                    searchMatches = matches
                    val (r, c) = matches.first()
                    infoRowIndex = r
                    infoDialogFocusField =
                        if (c >= excelData[0].size - 2) c - (excelData[0].size - 2) else 0
                    showInfoDialog = true
                    showSearchDialog = false
                } else {
                    Toast.makeText(
                        context,
                        notFoundText,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        } ?: Toast.makeText(context, noScannerResultText, Toast.LENGTH_SHORT).show()
    }

    val dialogScanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result?.contents?.let { code ->
            // Aggiorna direttamente lo stato del TextField del codice a barre
            barcodeState.value = TextFieldValue(code)
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri ->
        if (uri == null) {
            exportActionPending = false
            return@rememberLauncherForActivityResult
        }

        scope.launch {
            try {
                excelViewModel.exportToUri(context, uri)
                excelViewModel.markCurrentEntryAsExported(entryUid)
                Toast.makeText(context, fileExportedSuccessfullyText, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(context, exportFailedText, Toast.LENGTH_SHORT).show()
            } finally {
                exportActionPending = false
            }
        }
    }
    val requestExcelExport: () -> Unit = {
        if (canRunExportAction) {
            exportActionPending = true
            saveLauncher.launch(currentEntryFileName.ifBlank { titleText })
        }
    }

    fun shareXlsx() {
        if (!canRunExportAction) return

        exportActionPending = true
        scope.launch {
            try {
                val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                val ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
                val file = File(dir, "${exportDatabaseFilenamePrefix}${ts}.xlsx")
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                excelViewModel.exportToUri(context, uri)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(Intent.EXTRA_SUBJECT, appNameText)
                    putExtra(Intent.EXTRA_TEXT, shareExportMessageText)
                }
                Toast.makeText(context, fileExportedSuccessfullyText, Toast.LENGTH_SHORT).show()
                context.startActivity(Intent.createChooser(share, shareXlsxText))
                excelViewModel.markCurrentEntryAsExported(entryUid)
            } catch (_: Exception) {
                Toast.makeText(context, exportFailedText, Toast.LENGTH_SHORT).show()
            } finally {
                exportActionPending = false
            }
        }
    }

    fun launchMainScanner() {
        cameraTicket = if (isManualEntry) databaseViewModel.beginScan().cameraId else null
        scanLauncher.launch(
            ScanOptions().apply {
                setDesiredBarcodeFormats(ALL_CODE_TYPES)
                setCaptureActivity(PortraitCaptureActivity::class.java)
                setOrientationLocked(true)
                setBeepEnabled(true)
                setPrompt(scanPromptText)
            }
        )
    }

    fun openRenameDialog() {
        renameText = titleText
        supplierNameForRename = excelViewModel.supplierName
        categoryNameForRename = excelViewModel.categoryName
        supplierExpanded = false
        categoryExpanded = false
        showRenameDialog = true
    }

    fun analyzeCurrentGrid(): Boolean {
        excelViewModel.errorRowIndexes.value = emptySet()
        val header = excelData.firstOrNull() ?: return false
        val barcodeIdx = header.indexOf("barcode")
        val productNameIdx = header.indexOf("productName")
        val quantityIdx = header.indexOf("quantity")
        val retailPriceIdx = header.indexOf("retailPrice")
        val categoryIdx = header.indexOf("category")
        val purchaseIdx = header.indexOf("purchasePrice")

        val dataRows = excelData.drop(1)
        val gridDataForAnalysis = if (isManualEntry) {
            dataRows.map { rowData ->
                mapOf(
                    "barcode" to (rowData.getOrNull(barcodeIdx) ?: ""),
                    "productName" to (rowData.getOrNull(productNameIdx) ?: ""),
                    "quantity" to (rowData.getOrNull(quantityIdx) ?: ""),
                    "purchasePrice" to (rowData.getOrNull(purchaseIdx) ?: ""),
                    "retailPrice" to (rowData.getOrNull(retailPriceIdx) ?: ""),
                    "category" to (rowData.getOrNull(categoryIdx) ?: ""),
                    "supplier" to supplierManualText
                )
            }
        } else {
            dataRows.mapIndexed { rowIndex, rowData ->
                val actualRowIndex = rowIndex + 1
                val finalQuantityStr = editableValues.getOrNull(actualRowIndex)
                    ?.getOrNull(0)?.value ?: ""
                val finalPriceStr = editableValues.getOrNull(actualRowIndex)
                    ?.getOrNull(1)?.value ?: ""
                val map = header.mapIndexed { colIndex, headerKey ->
                    headerKey to (rowData.getOrNull(colIndex) ?: "")
                }.toMap().toMutableMap()

                map["realQuantity"] = finalQuantityStr
                map["retailPrice"] = finalPriceStr
                map["supplier"] = excelViewModel.supplierName.trim()
                map["category"] = excelViewModel.categoryName.trim()
                map.toMap()
            }
        }

        if (gridDataForAnalysis.isNotEmpty()) {
            databaseViewModel.analyzeGridData(
                gridDataForAnalysis,
                excelViewModel.peekImportOriginForGeneratedSession()
            )
            Toast.makeText(
                context,
                syncAnalysisStartedText,
                Toast.LENGTH_SHORT
            ).show()
            return true
        } else {
            Toast.makeText(
                context,
                noValidRowsToSyncText,
                Toast.LENGTH_SHORT
            ).show()
            return false
        }
    }

    fun requestSyncAnalysis(exitAfterSuccess: Boolean = false) {
        if (!canRunSyncAction) return

        val didStart = analyzeCurrentGrid()
        if (didStart) {
            syncActionInFlight = true
            syncLoadingObserved = false
            pendingExitAfterSuccessfulSync = exitAfterSuccess
            showCompleteExitSyncDialog = false
        } else if (exitAfterSuccess) {
            pendingExitAfterSuccessfulSync = false
        }
    }

    fun performSearch() {
        val query = searchText.trim()
        if (query.isBlank()) {
            Toast.makeText(context, notFoundText, Toast.LENGTH_SHORT).show()
            return
        }

        val matches = excelData.flatMapIndexed { r, row ->
            row.mapIndexedNotNull { c, v ->
                val cell = v.trim()
                if (cell.contains(query, ignoreCase = true)) r to c else null
            }
        }.toSet()

        if (matches.isNotEmpty()) {
            searchMatches = matches
            val (r, c) = matches.first()
            infoRowIndex = r
            infoDialogFocusField = if (c >= excelData[0].size - 2) c - (excelData[0].size - 2) else 0
            showInfoDialog = true
            showSearchDialog = false
        } else {
            searchText = ""
            Toast.makeText(context, notFoundText, Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(Unit) {
        onDispose { snackbarHostState.currentSnackbarData?.dismiss() }
    }

    LaunchedEffect(dbUiState) {
        when (val s = dbUiState) {
            is UiState.Success -> {
                val msg = s.message
                // 1. MOSTRA la snackbar (operazione sospensiva)
                val res = snackbarHostState.showSnackbar(
                    message = msg,
                    actionLabel = openDatabaseText,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short
                )
                // 2. DOPO, consuma lo stato
                databaseViewModel.consumeUiState()

                // La logica successiva resta invariata
                if (res == SnackbarResult.ActionPerformed) onNavigateToDatabase()
            }
            is UiState.Error -> {
                val msg = s.message
                // 1. MOSTRA la snackbar
                snackbarHostState.showSnackbar(
                    message = msg,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short
                )
                // 2. DOPO, consuma lo stato
                databaseViewModel.consumeUiState()
            }
            is UiState.Idle, is UiState.Loading -> Unit
        }
    }

    LaunchedEffect(historyActionMessage) {
        historyActionMessage?.let { message ->
            snackbarHostState.showSnackbar(
                message = message,
                withDismissAction = true,
                duration = SnackbarDuration.Short
            )
            excelViewModel.consumeHistoryActionMessage()
        }
    }

    // Derived state used by progress card and summary footer
    val totalDataRows by remember {
        derivedStateOf { (excelData.size - 1).coerceAtLeast(0) }
    }
    val completedCount by remember {
        derivedStateOf {
            (1 until excelData.size).count { row ->
                completeStates.getOrNull(row) == true
            }
        }
    }
    val showProgressCard = generated && excelData.size > 1 && !isManualDraftEmpty

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            GeneratedScreenTopBar(
                displayTitleText = displayTitleText,
                isGenerated = generated && excelData.isNotEmpty(),
                wasExported = wasExported,
                syncStatus = syncStatus,
                isActionEnabled = !isExiting && !isSavingOrReverting,
                isFinishEnabled = !pendingExitAfterSuccessfulSync,
                isSyncActionEnabled = !syncActionInFlight && !pendingExitAfterSuccessfulSync,
                isExportActionEnabled = !isExportActionInProgress,
                onFinish = { requestGeneratedExit(GeneratedExitReason.Done) },
                onAnalyzeSync = { requestSyncAnalysis() },
                onExport = requestExcelExport,
                onShare = { shareXlsx() },
                onRename = { openRenameDialog() },
                onOpenColumnMapping = { showColumnPickerDialog = true }
            )
        }
    ) { paddingValues ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(top = spacing.xxs)
                .background(MaterialTheme.colorScheme.background),
            verticalArrangement = Arrangement.spacedBy(spacing.xs)
        ) {
            AnimatedVisibility(visible = showCompletionCard) {
                key(completionCardResetCounter) {
                    GeneratedScreenCompletionCard(
                        title = completionCardTitle,
                        message = completionCardMessage,
                        syncActionText = syncNowText,
                        exportActionText = exportNowText,
                        showSyncAction = canOfferSync,
                        showExportAction = canOfferExport,
                        syncEnabled = canRunSyncAction,
                        exportEnabled = canRunExportAction,
                        dismissContentDescription = completionCardDismissText,
                        onSync = { requestSyncAnalysis() },
                        onExport = requestExcelExport,
                        onDismiss = { completionCardDismissedInVisit = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = spacing.md,
                                end = spacing.md,
                                top = spacing.sm
                            )
                    )
                }
            }
            // Progress card — stato lavoro sopra la griglia, con gerarchia più chiara e meno rumore.
            AnimatedVisibility(visible = showProgressCard) {
                GeneratedScreenProgressCard(
                    supplierName = excelViewModel.supplierName.ifBlank { null },
                    categoryName = excelViewModel.categoryName.ifBlank { null },
                    completed = completedCount,
                    total = totalDataRows,
                    errorCount = validErrorIndexes.size,
                    showOnlyErrors = showOnlyErrorRows,
                    onToggleErrors = { showOnlyErrorRows = !showOnlyErrorRows },
                    initialOrderTotal = initialOrderTotalText,
                    initialTotalQuantity = initialTotalQuantityText,
                    currentEffectiveTotal = currentEffectiveTotalText,
                    isExpanded = progressCardExpanded,
                    onExpandedChange = { progressCardExpanded = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = spacing.md)
                )
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = spacing.xxs),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                    color = MaterialTheme.colorScheme.surfaceColorAtElevation(0.5.dp),
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.18f)
                    )
                ) {
                    GeneratedScreenGridHost(
                        excelData = excelData,
                        selectedColumns = excelViewModel.selectedColumns,
                        editableValues = editableValues,
                        completeStates = completeStates,
                        searchMatches = searchMatches,
                        errorIndexes = validErrorIndexes,
                        isManualEntry = isManualEntry,
                        showOnlyErrors = showOnlyErrorRows,
                        onCompleteToggle = { row ->
                            MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                                entryUid,"b6-source:history:generated-complete-toggle")
                            completeStates[row] = !completeStates[row]
                            excelViewModel.updateHistoryEntry(entryUid)
                        },
                        onQuantityClick = { row ->
                            infoRowIndex = row
                            infoDialogFocusField = 0
                            showInfoDialog = true
                        },
                        onPriceClick = { row ->
                            infoRowIndex = row
                            infoDialogFocusField = 1
                            showInfoDialog = true
                        },
                        onGeneratedRowClick = { row ->
                            infoRowIndex = row
                            infoDialogFocusField = 0
                            showInfoDialog = true
                        },
                        onManualRowClick = { row ->
                            productToEditIndex = row - 1
                            showManualEntryDialog = true
                        },
                    )
                }

                GeneratedScreenDiscardDraftDialog(
                    visible = showExitDialog,
                    isSavingOrReverting = isSavingOrReverting,
                    onDismissRequest = { if (!isSavingOrReverting) showExitDialog = false },
                    onConfirmDiscard = {
                        showExitDialog = false
                        scope.launch {
                            isSavingOrReverting = true
                            excelViewModel.deleteHistoryEntry(entryUid)
                            excelViewModel.revertToPreGenerateState()
                            isSavingOrReverting = false
                            onExit(pendingGeneratedExitReason)
                        }
                    },
                    onCancel = { if (!isSavingOrReverting) showExitDialog = false }
                )

                GeneratedScreenSyncBeforeExitDialog(
                    visible = showCompleteExitSyncDialog && !showExitDialog,
                    syncActionEnabled = canRunSyncAction,
                    onDismissRequest = {
                        if (!pendingExitAfterSuccessfulSync) showCompleteExitSyncDialog = false
                    },
                    onConfirmSyncAndExit = { requestSyncAnalysis(exitAfterSuccess = true) },
                    onConfirmExit = {
                        showCompleteExitSyncDialog = false
                        performGeneratedExit()
                    },
                    onCancel = { showCompleteExitSyncDialog = false }
                )

                GeneratedScreenFabArea(
                    visible = excelData.isNotEmpty() && generated,
                    isManualEntry = isManualEntry,
                    onLaunchScanner = { launchMainScanner() },
                    onEnterBarcode = {
                        if (!isExiting && !isSavingOrReverting && !pendingExitAfterSuccessfulSync &&
                            !showManualEntryDialog && pendingScan == null && keyboardTicket == null) {
                            keyboardTicket = databaseViewModel.beginScan()
                        }
                    },
                    onOpenSearch = {
                        showSearchDialog = true
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = spacing.xl, bottom = spacing.xl)
                )

                if (showManualEntryDialog) {
                    ManualEntryDialog(
                        viewModel = excelViewModel,
                        databaseViewModel = databaseViewModel,
                        rowIndexToEdit = productToEditIndex,
                        entryUid = entryUid,
                        initialBarcode = scannedBarcodeForManualAdd,
                        productToPrefill = productDataToPrefill,
                        onDismiss = {
                            showManualEntryDialog = false
                            scannedBarcodeForManualAdd = null
                            productDataToPrefill = null
                        },
                        onScanNext = {
                            showManualEntryDialog = false
                            val portraitScanOptions = ScanOptions().apply {
                                setDesiredBarcodeFormats(ALL_CODE_TYPES)
                                setBeepEnabled(true)
                                setPrompt(scanPromptText)
                                setOrientationLocked(true)
                                setCaptureActivity(PortraitCaptureActivity::class.java)
                            }
                            cameraTicket = databaseViewModel.beginScan().cameraId
                            scanLauncher.launch(portraitScanOptions)
                        }
                    )
                }

                GeneratedScreenSearchDialog(
                    visible = showSearchDialog,
                    searchText = searchText,
                    onSearchTextChange = { searchText = it },
                    onDismiss = { showSearchDialog = false },
                    onPerformSearch = { performSearch() },
                    onLaunchScanner = { launchMainScanner() }
                )

                if (showInfoDialog && infoRowIndex in excelData.indices) {
                    GeneratedScreenInfoDialog(
                        excelViewModel = excelViewModel,
                        entryUid = entryUid,
                        infoRowIndex = infoRowIndex,
                        infoDialogFocusField = infoDialogFocusField,
                        editableValues = editableValues,
                        completeStates = completeStates,
                        productNameState = productNameState,
                        secondProductNameState = secondProductNameState,
                        barcodeState = barcodeState,
                        itemNumberState = itemNumberState,
                        quantityState = quantityState,
                        totalPriceState = totalPriceState,
                        purchasePriceState = purchasePriceState,
                        oldPurchasePriceState = oldPurchasePriceState,
                        oldRetailPriceState = oldRetailPriceState,
                        isInfoDialogInEditMode = isInfoDialogInEditMode,
                        onInfoDialogEditModeChange = { isInfoDialogInEditMode = it },
                        onDismiss = {
                            showInfoDialog = false
                            isInfoDialogInEditMode = false
                        },
                        onLaunchBarcodeScanner = {
                            dialogScanLauncher.launch(
                                ScanOptions().apply {
                                    setDesiredBarcodeFormats(ALL_CODE_TYPES)
                                    setCaptureActivity(PortraitCaptureActivity::class.java)
                                    setOrientationLocked(true)
                                    setBeepEnabled(true)
                                    setPrompt(scanPromptText)
                                }
                            )
                        },
                        onOpenGenericCalculator = { showGenericCalcDialog = true },
                        onOpenPurchaseCalculator = { value ->
                            calcInput = value
                            calcRowIndex = infoRowIndex
                            showCalcDialog = true
                        }
                    )
                }

                if (showCalcDialog && calcRowIndex == infoRowIndex) {
                    CalculatorDialog(
                        title = stringResource(R.string.calc_title),
                        value = calcInput,
                        onValueChange = { calcInput = it },
                        onResult = { res ->
                            MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                                entryUid,"b6-source:history:generated-calculator-result")
                            val formattedRes = normalizeClPriceInput(res)
                            // Aggiorna sia lo stato del dialogo che i dati reali del ViewModel
                            purchasePriceState.value = TextFieldValue(formattedRes)
                            val idx = excelViewModel.excelData.first().indexOf("purchasePrice")
                            if (idx > -1) {
                                excelViewModel.excelData[infoRowIndex] =
                                    excelViewModel.excelData[infoRowIndex].toMutableList()
                                        .also { it[idx] = formattedRes }
                                excelViewModel.updateHistoryEntry(entryUid)
                            }
                        },
                        onDismiss = { showCalcDialog = false }
                    )
                }
            }
        }
    }

    // in fondo allo screen (fuori dallo Scaffold)
    if (showExportLoadingDialog) {
        LoadingDialog(
            loading = UiState.Loading(
                message = stringResource(R.string.export_in_progress),
                progress = exportProgress
            ),
            onSafetyTimeout = { exportLoadingTimedOut = true }
        )
    }
    if (showDatabaseLoadingDialog) {
        (dbUiState as? UiState.Loading)?.let { loadingState ->
            LoadingDialog(
                loading = loadingState,
                onSafetyTimeout = {
                    databaseLoadingTimedOut = true
                    databaseViewModel.consumeUiState()
                }
            )
        }
    }

    if (showRenameDialog) {
        val suppliers by databaseViewModel.suppliers.collectAsState()
        val categories by databaseViewModel.categories.collectAsState()

        GeneratedScreenRenameDialog(
            renameText = renameText,
            onRenameTextChange = { renameText = it },
            createdAtText = currentEntryTimestampText,
            supplierName = supplierNameForRename,
            onSupplierNameChange = { supplierNameForRename = it },
            categoryName = categoryNameForRename,
            onCategoryNameChange = { categoryNameForRename = it },
            supplierExpanded = supplierExpanded,
            onSupplierExpandedChange = { supplierExpanded = it },
            categoryExpanded = categoryExpanded,
            onCategoryExpandedChange = { categoryExpanded = it },
            suppliers = suppliers,
            categories = categories,
            onConfirm = {
                MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                    entryUid,"b6-source:history:generated-rename-confirm")
                supplierExpanded = false
                categoryExpanded = false
                if (renameText.isNotBlank()) {
                    excelViewModel.renameHistoryEntry(
                        entryUid = entryUid,
                        newName = renameText,
                        newSupplier = supplierNameForRename,
                        newCategory = categoryNameForRename
                    )
                    showRenameDialog = false
                }
            },
            onDismiss = {
                supplierExpanded = false
                categoryExpanded = false
                showRenameDialog = false
            }
        )
    }

    if (showGenericCalcDialog) {
        var genericCalcInput by remember { mutableStateOf("") }
        CalculatorDialog(
            title = stringResource(R.string.generic_calculator_title),
            value = genericCalcInput,
            onValueChange = { genericCalcInput = it },
            onResult = { /* Non fa nulla con il risultato */ },
            onDismiss = { showGenericCalcDialog = false }
        )
    }

    // TASK-047: Column picker — escape hatch dal menu overflow per mapping colonne legacy
    if (showColumnPickerDialog && excelData.isNotEmpty()) {
        val context = LocalContext.current
        val headerRow = excelData[0]
        // Exclude last 3 system-generated cols (quantity, price, complete)
        val mappableColCount = (headerRow.size - 3).coerceAtLeast(0)
        if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
            onDismissRequest = { showColumnPickerDialog = false },
            title = { Text(stringResource(R.string.column_mapping_overflow)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    repeat(mappableColCount) { ci ->
                        val localizedName = com.example.merchandisecontrolsplitview.util.getLocalizedHeader(context, headerRow[ci])
                        TextButton(
                            onClick = {
                                headerDialogIndex = ci
                                showColumnPickerDialog = false
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = localizedName,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Start
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showColumnPickerDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // Dialog per la selezione del tipo di colonna
    if (showCustomHeaderDialog && headerDialogIndex != null) {
        GeneratedScreenCustomHeaderDialog(
            customHeader = customHeader,
            onCustomHeaderChange = { customHeader = it },
            onDismissRequest = {
                showCustomHeaderDialog = false
                customHeader = ""
                headerDialogIndex = null
            },
            onConfirm = {
                headerDialogIndex?.let { idx ->
                    if (customHeader.isNotBlank()) {
                        excelViewModel.setHeaderType(idx, customHeader.trim())
                        showCustomHeaderDialog = false
                        customHeader = ""
                        headerDialogIndex = null
                    }
                }
            },
            onCancel = {
                showCustomHeaderDialog = false
                customHeader = ""
            }
        )
    }

    if (!showCustomHeaderDialog) {
        headerDialogIndex?.let { colIdx ->
            GeneratedScreenHeaderTypeDialog(
                possibleKeys = possibleKeys,
                onSelectHeaderType = { key ->
                    excelViewModel.setHeaderType(colIdx, key)
                    headerDialogIndex = null
                },
                onOpenCustomHeader = {
                    showCustomHeaderDialog = true
                    headerDialogIndex = colIdx
                },
                onDismiss = { headerDialogIndex = null }
            )
        }
    }

}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratedScreenCompletionCard(
    title: String,
    message: String,
    syncActionText: String,
    exportActionText: String,
    showSyncAction: Boolean,
    showExportAction: Boolean,
    syncEnabled: Boolean,
    exportEnabled: Boolean,
    dismissContentDescription: String,
    onSync: () -> Unit,
    onExport: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = MaterialTheme.appSpacing
    val appColors = MaterialTheme.appColors
    val cardShape = MaterialTheme.shapes.extraLarge
    val dismissState = rememberSwipeToDismissBoxState()

    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            onDismiss()
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {},
        modifier = modifier
    ) {
        Surface(
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp),
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            )
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.lg, vertical = spacing.lg)
            ) {
                val hasSecondaryAction = showSyncAction && showExportAction
                val forceStackActions = hasSecondaryAction && maxWidth < 320.dp

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(spacing.md)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(spacing.md),
                        verticalAlignment = Alignment.Top
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = appColors.success.copy(alpha = 0.14f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = appColors.success,
                                modifier = Modifier
                                    .padding(spacing.sm)
                                    .size(20.dp)
                            )
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(spacing.xxs)
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                            )
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = dismissContentDescription
                            )
                        }
                    }

                    if (forceStackActions) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm)
                        ) {
                            if (showSyncAction) {
                                Button(
                                    onClick = onSync,
                                    enabled = syncEnabled,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(syncActionText)
                                }
                            } else if (showExportAction) {
                                Button(
                                    onClick = onExport,
                                    enabled = exportEnabled,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(exportActionText)
                                }
                            }

                            if (hasSecondaryAction) {
                                FilledTonalButton(
                                    onClick = onExport,
                                    enabled = exportEnabled,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(exportActionText)
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(spacing.sm, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (hasSecondaryAction) {
                                FilledTonalButton(
                                    onClick = onExport,
                                    enabled = exportEnabled,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = exportActionText,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }

                            if (showSyncAction) {
                                Button(
                                    onClick = onSync,
                                    enabled = syncEnabled,
                                    modifier = if (hasSecondaryAction) {
                                        Modifier.weight(1f)
                                    } else {
                                        Modifier
                                    }
                                ) {
                                    Text(
                                        text = syncActionText,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            } else if (showExportAction) {
                                Button(
                                    onClick = onExport,
                                    enabled = exportEnabled
                                ) {
                                    Text(exportActionText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratedScreenTopBar(
    displayTitleText: String,
    isGenerated: Boolean,
    wasExported: Boolean,
    syncStatus: SyncStatus,
    isActionEnabled: Boolean,
    isFinishEnabled: Boolean,
    isSyncActionEnabled: Boolean,
    isExportActionEnabled: Boolean,
    onFinish: () -> Unit,
    onAnalyzeSync: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onOpenColumnMapping: () -> Unit,
) {
    val spacing = MaterialTheme.appSpacing
    CenterAlignedTopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            scrolledContainerColor = MaterialTheme.colorScheme.surface,
        ),
        title = {
            var tapKey by remember { mutableIntStateOf(0) }
            key(tapKey) {
                Text(
                    text = displayTitleText.ifBlank { stringResource(R.string.untitled) },
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier
                        .padding(horizontal = spacing.xs)
                        .clickable { tapKey++ }
                        .basicMarquee(
                            animationMode = MarqueeAnimationMode.Immediately,
                            iterations = 1
                        )
                )
            }
        },
        actions = {
            if (isGenerated) {
                var menuOpen by remember { mutableStateOf(false) }
                LaunchedEffect(isActionEnabled) {
                    if (!isActionEnabled) {
                        menuOpen = false
                    }
                }
                Box {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(0.dp)
                        ) {
                            IconButton(
                                onClick = { menuOpen = true },
                                enabled = isActionEnabled,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = stringResource(R.string.more_actions)
                                )
                            }
                            VerticalDivider(
                                modifier = Modifier.height(20.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
                            )
                            TextButton(
                                onClick = onFinish,
                                enabled = isActionEnabled && isFinishEnabled,
                                contentPadding = PaddingValues(
                                    start = spacing.sm,
                                    end = spacing.md,
                                    top = spacing.xs,
                                    bottom = spacing.xs
                                )
                            ) {
                                Text(
                                    text = stringResource(R.string.finish),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false }
                    ) {
                        // Workflow: sync + export + share
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.sync_with_database)) },
                            leadingIcon = {
                                StatusIcon(
                                    baseIcon = Icons.Default.Sync,
                                    badgeType = when (syncStatus) {
                                        SyncStatus.SYNCED_SUCCESSFULLY -> BadgeType.SUCCESS
                                        SyncStatus.ATTEMPTED_WITH_ERRORS -> BadgeType.WARNING
                                        SyncStatus.NOT_ATTEMPTED -> BadgeType.NONE
                                    },
                                    contentDescription = stringResource(R.string.sync_with_database)
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onAnalyzeSync()
                            },
                            enabled = isActionEnabled && isSyncActionEnabled
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.export_file)) },
                            leadingIcon = {
                                MenuIconWithTick(
                                    base = Icons.Default.FileDownload,
                                    showTick = wasExported
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onExport()
                            },
                            enabled = isActionEnabled && isExportActionEnabled
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.share_xlsx)) },
                            leadingIcon = { Icon(Icons.Default.Share, null) },
                            onClick = {
                                menuOpen = false
                                onShare()
                            },
                            enabled = isActionEnabled && isExportActionEnabled
                        )
                        HorizontalDivider()
                        // Admin
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.rename_file)) },
                            leadingIcon = { Icon(Icons.Default.Edit, null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                            enabled = isActionEnabled
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.column_mapping_overflow)) },
                            leadingIcon = { Icon(Icons.Default.Calculate, null) },
                            onClick = {
                                menuOpen = false
                                onOpenColumnMapping()
                            },
                            enabled = isActionEnabled
                        )
                    }
                }
            }
        }
    )
}

@Composable
private fun GeneratedScreenGridHost(
    excelData: List<List<String>>,
    selectedColumns: androidx.compose.runtime.snapshots.SnapshotStateList<Boolean>,
    editableValues: List<List<MutableState<String>>>,
    completeStates: androidx.compose.runtime.snapshots.SnapshotStateList<Boolean>,
    searchMatches: Set<Pair<Int, Int>>,
    errorIndexes: Set<Int>,
    isManualEntry: Boolean,
    showOnlyErrors: Boolean,
    onCompleteToggle: (Int) -> Unit,
    onQuantityClick: (Int) -> Unit,
    onPriceClick: (Int) -> Unit,
    onGeneratedRowClick: (Int) -> Unit,
    onManualRowClick: (Int) -> Unit,
) {
    val context = LocalContext.current

    Column(Modifier.fillMaxSize()) {
        if (isManualEntry && excelData.size <= 1) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.PlaylistAdd,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
                Text(
                    text = stringResource(R.string.no_products_add_new),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        } else if (excelData.isNotEmpty()) {
            val localizedHeader = excelData[0].map { getLocalizedHeader(context, it) }

            // Filter support: when showOnlyErrors is active, build a pre-filtered data list
            // and a rowIndexMapping so ZoomableExcelGrid still reads state at the real row index.
            val isFiltered = showOnlyErrors && errorIndexes.isNotEmpty()
            val realRowIndexes: List<Int>? = if (isFiltered) errorIndexes.toList().sorted() else null
            val displayData: List<List<String>> = if (realRowIndexes != null) {
                listOf(localizedHeader) + realRowIndexes.map { excelData[it] }
            } else {
                listOf(localizedHeader) + excelData.drop(1)
            }

            ZoomableExcelGrid(
                data = displayData,
                cellWidth = 120.dp,
                cellHeight = 48.dp,
                selectedColumns = selectedColumns,
                editableValues = editableValues,
                completeStates = completeStates,
                searchMatches = searchMatches,
                errorRowIndexes = errorIndexes,
                generated = true,
                editMode = false,
                onCompleteToggle = onCompleteToggle,
                onCellEditRequest = { _, _ -> },
                onQuantityCellClick = onQuantityClick,
                onPriceCellClick = onPriceClick,
                onRowCellClick = { row ->
                    if (isManualEntry) onManualRowClick(row) else onGeneratedRowClick(row)
                },
                columnKeys = excelData.firstOrNull(),
                onHeaderClick = null,
                isColumnEssential = { false },
                onHeaderEditClick = null,
                isManualEntry = isManualEntry,
                rowIndexMapping = realRowIndexes
            )
        }
    }
}

/** Keyboard and camera share admission, exact lookup and duplicate handling. */
@Composable
internal fun ManualBarcodeDialog(onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_product)) },
        text = {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text(stringResource(R.string.header_barcode)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("inventory.manual.barcode")
            )
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(code) }, enabled = code.isNotBlank()) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
private fun GeneratedScreenFabArea(
    visible: Boolean,
    isManualEntry: Boolean,
    onLaunchScanner: () -> Unit,
    onEnterBarcode: () -> Unit,
    onOpenSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    val spacing = MaterialTheme.appSpacing

    Column(
        modifier = modifier.navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(spacing.md),
        horizontalAlignment = Alignment.End
    ) {
        if (isManualEntry) {
            SmallFloatingActionButton(
                onClick = onEnterBarcode,
                containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(4.dp),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = stringResource(R.string.add_product))
            }
        } else {
            SmallFloatingActionButton(
                onClick = onOpenSearch,
                containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(4.dp),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = stringResource(R.string.search_icon_desc)
                )
            }
        }

        FloatingActionButton(
            onClick = onLaunchScanner,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ) {
            Icon(
                Icons.Filled.CameraAlt,
                contentDescription = stringResource(
                    if (isManualEntry) R.string.scanner else R.string.scan_icon_desc
                )
            )
        }
    }
}

// TASK-047 ─────────────────────────────────────────────────────────────────────────────────────

/**
 * Compact progress summary above the grid.
 * Default collapsed keeps the card stable and lightweight; expanded reveals secondary context inline.
 */
@Composable
private fun GeneratedScreenProgressCard(
    supplierName: String?,
    categoryName: String?,
    completed: Int,
    total: Int,
    errorCount: Int,
    showOnlyErrors: Boolean,
    onToggleErrors: () -> Unit,
    initialOrderTotal: String,
    initialTotalQuantity: String,
    currentEffectiveTotal: String,
    isExpanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = MaterialTheme.appSpacing
    val progress = if (total > 0) completed.toFloat() / total.toFloat() else 0f
    val pending = (total - completed).coerceAtLeast(0)
    val hasErrors = errorCount > 0
    val metaText = buildList {
        supplierName?.let { add(it) }
        categoryName?.let { add(it) }
    }.joinToString(" · ")
    val completedText = formatClCount(completed)
    val totalText = formatClCount(total)
    val toggleActionLabel = stringResource(if (isExpanded) R.string.collapse else R.string.expand)
    val expansionStateLabel = stringResource(
        if (isExpanded) {
            R.string.generated_progress_expanded_state
        } else {
            R.string.generated_progress_collapsed_state
        }
    )
    val progressSummaryContentDescription = stringResource(
        R.string.generated_progress_summary_content_description,
        completedText,
        totalText
    )
    val quantitySummaryText = stringResource(
        R.string.label_value_format,
        stringResource(R.string.total_quantity_label),
        initialTotalQuantity
    )
    val supportText = if (pending > 0) {
        "${stringResource(R.string.generated_progress_pending_compact, formatClCount(pending))} · $quantitySummaryText"
    } else {
        "${stringResource(R.string.generated_progress_all_complete)} · $quantitySummaryText"
    }

    Surface(
        modifier = modifier.animateContentSize(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.md, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(spacing.xs)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .clip(MaterialTheme.shapes.large)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = toggleActionLabel
                    ) { onExpandedChange(!isExpanded) }
                    .semantics(mergeDescendants = true) {
                        contentDescription = progressSummaryContentDescription
                        stateDescription = expansionStateLabel
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.sm)
            ) {
                Text(
                    text = "$completedText/$totalText",
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ) {
                    Icon(
                        imageVector = if (isExpanded) {
                            Icons.Filled.KeyboardArrowUp
                        } else {
                            Icons.Filled.KeyboardArrowDown
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(2.dp)
                    )
                }
            }

            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(CircleShape),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
            )

            if (hasErrors && !isExpanded) {
                GeneratedScreenProgressErrorToggle(
                    errorCount = errorCount,
                    showOnlyErrors = showOnlyErrors,
                    expanded = isExpanded,
                    onToggleErrors = onToggleErrors
                )
            } else if (!isExpanded) {
                Text(
                    text = supportText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(spacing.xs)
                ) {
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val singleColumnDetailsLayout = maxWidth < 292.dp
                        val pendingValue = formatClCount(pending)
                        if (singleColumnDetailsLayout) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(spacing.xs)
                            ) {
                                GeneratedScreenProgressDetailTile(
                                    label = stringResource(R.string.payment_total_label),
                                    value = currentEffectiveTotal,
                                    valueColor = MaterialTheme.colorScheme.primary,
                                    emphasize = true,
                                    prominent = true,
                                    compact = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                GeneratedScreenProgressDetailTile(
                                    label = stringResource(R.string.initial_order_total_label),
                                    value = initialOrderTotal,
                                    valueColor = MaterialTheme.colorScheme.onSurface,
                                    compact = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                GeneratedScreenProgressDetailTile(
                                    label = stringResource(R.string.summary_pending_label),
                                    value = pendingValue,
                                    valueColor = MaterialTheme.colorScheme.onSurface,
                                    compact = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                GeneratedScreenProgressDetailTile(
                                    label = stringResource(R.string.total_quantity_label),
                                    value = initialTotalQuantity,
                                    valueColor = MaterialTheme.colorScheme.onSurface,
                                    compact = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(spacing.xs)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(spacing.xs),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    GeneratedScreenProgressDetailTile(
                                        label = stringResource(R.string.payment_total_label),
                                        value = currentEffectiveTotal,
                                        valueColor = MaterialTheme.colorScheme.primary,
                                        emphasize = true,
                                        prominent = true,
                                        compact = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    GeneratedScreenProgressDetailTile(
                                        label = stringResource(R.string.initial_order_total_label),
                                        value = initialOrderTotal,
                                        valueColor = MaterialTheme.colorScheme.onSurface,
                                        compact = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(spacing.xs),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    GeneratedScreenProgressDetailTile(
                                        label = stringResource(R.string.summary_pending_label),
                                        value = pendingValue,
                                        valueColor = MaterialTheme.colorScheme.onSurface,
                                        compact = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    GeneratedScreenProgressDetailTile(
                                        label = stringResource(R.string.total_quantity_label),
                                        value = initialTotalQuantity,
                                        valueColor = MaterialTheme.colorScheme.onSurface,
                                        compact = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    if (hasErrors) {
                        GeneratedScreenProgressErrorToggle(
                            errorCount = errorCount,
                            showOnlyErrors = showOnlyErrors,
                            expanded = true,
                            onToggleErrors = onToggleErrors
                        )
                    }

                    if (metaText.isNotBlank()) {
                        Text(
                            text = metaText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GeneratedScreenProgressDetailTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color,
    emphasize: Boolean = false,
    prominent: Boolean = false,
    compact: Boolean = false,
) {
    val spacing = MaterialTheme.appSpacing

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = if (emphasize || prominent) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (prominent) 0.5f else 0.34f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (compact) 0.34f else 0.42f)
        },
        border = BorderStroke(
            width = if (compact) 0.8.dp else 1.dp,
            color = if (emphasize || prominent) {
                MaterialTheme.colorScheme.primary.copy(alpha = if (prominent) 0.22f else 0.16f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (compact) 0.22f else 0.28f)
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (compact) spacing.sm else spacing.md,
                    vertical = if (compact) 8.dp else 10.dp
                ),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = when {
                    prominent && compact -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    prominent -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                    compact -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                    else -> MaterialTheme.typography.titleMedium.copy(
                        fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Medium
                    )
                },
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GeneratedScreenProgressErrorToggle(
    errorCount: Int,
    showOnlyErrors: Boolean,
    expanded: Boolean,
    onToggleErrors: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = MaterialTheme.appSpacing

    if (expanded) {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.sm, vertical = spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.sm)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (showOnlyErrors) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    }
                ) {
                    Icon(
                        imageVector = Icons.Filled.Error,
                        contentDescription = null,
                        tint = if (showOnlyErrors) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.padding(6.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = pluralStringResource(R.plurals.n_error_rows, errorCount, errorCount),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (showOnlyErrors) {
                            stringResource(R.string.errors_filter_active)
                        } else {
                            stringResource(R.string.show_only_errors)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = showOnlyErrors,
                    onCheckedChange = { onToggleErrors() }
                )
            }
        }
        return
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .toggleable(
                value = showOnlyErrors,
                role = Role.Switch,
                onValueChange = { onToggleErrors() }
            )
            .semantics(mergeDescendants = true) {},
        shape = MaterialTheme.shapes.large,
        color = if (showOnlyErrors) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f)
        },
        border = if (showOnlyErrors) {
            null
        } else {
            BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
            )
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 34.dp)
                .padding(horizontal = spacing.sm, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.sm)
        ) {
            Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = null,
                tint = if (showOnlyErrors) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            Text(
                text = stringResource(R.string.show_only_errors),
                style = MaterialTheme.typography.labelMedium,
                color = if (showOnlyErrors) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Surface(
                shape = CircleShape,
                color = if (showOnlyErrors) {
                    MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.14f)
                } else {
                    MaterialTheme.colorScheme.errorContainer
                }
            ) {
                Text(
                    text = formatClCount(errorCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = spacing.xs, vertical = 2.dp)
                )
            }
            if (showOnlyErrors) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}


// ──────────────────────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratedScreenInfoDialog(
    excelViewModel: ExcelViewModel,
    entryUid: Long,
    infoRowIndex: Int,
    infoDialogFocusField: Int,
    editableValues: List<List<MutableState<String>>>,
    completeStates: androidx.compose.runtime.snapshots.SnapshotStateList<Boolean>,
    productNameState: MutableState<TextFieldValue>,
    secondProductNameState: MutableState<TextFieldValue>,
    barcodeState: MutableState<TextFieldValue>,
    itemNumberState: MutableState<TextFieldValue>,
    quantityState: MutableState<TextFieldValue>,
    totalPriceState: MutableState<TextFieldValue>,
    purchasePriceState: MutableState<TextFieldValue>,
    oldPurchasePriceState: MutableState<TextFieldValue>,
    oldRetailPriceState: MutableState<TextFieldValue>,
    isInfoDialogInEditMode: Boolean,
    onInfoDialogEditModeChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onLaunchBarcodeScanner: () -> Unit,
    onOpenGenericCalculator: () -> Unit,
    onOpenPurchaseCalculator: (String) -> Unit,
) {
    val spacing = MaterialTheme.appSpacing
    val context = LocalContext.current
    val rowUpdatedText = stringResource(R.string.row_updated)
    val header = excelViewModel.excelData.firstOrNull() ?: return
    val row = excelViewModel.excelData.getOrNull(infoRowIndex) ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val infoScrollState = rememberScrollState()
    val routeWindowVisible = com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current

    LaunchedEffect(infoRowIndex) {
        fun getValue(key: String): String = row.getOrNull(header.indexOf(key)) ?: ""
        productNameState.value = TextFieldValue(getValue("productName"))
        secondProductNameState.value = TextFieldValue(getValue("secondProductName"))
        barcodeState.value = TextFieldValue(getValue("barcode"))
        itemNumberState.value = TextFieldValue(getValue("itemNumber"))
        quantityState.value = TextFieldValue(getValue("quantity"))
        totalPriceState.value = TextFieldValue(getValue("totalPrice"))
        purchasePriceState.value = TextFieldValue(getValue("purchasePrice"))
        oldPurchasePriceState.value = TextFieldValue(getValue("oldPurchasePrice"))
        oldRetailPriceState.value = TextFieldValue(getValue("oldRetailPrice"))
    }

    val qtyReq = remember { FocusRequester() }
    val priceReq = remember { FocusRequester() }
    val backgroundFocusRequester = remember { FocusRequester() }

    LaunchedEffect(infoRowIndex, infoDialogFocusField, routeWindowVisible) {
        if (routeWindowVisible) {
            delay(150)
            if (infoDialogFocusField == 0) qtyReq.requestFocus() else priceReq.requestFocus()
        }
    }

    fun persistRowChanges() {
        MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
            entryUid,"b6-source:history:generated-persist-row")
        val updatedRow = excelViewModel.excelData[infoRowIndex].toMutableList()
        fun setValue(key: String, value: String) {
            val idx = header.indexOf(key)
            if (idx != -1) updatedRow[idx] = value
        }

        setValue("productName", productNameState.value.text)
        setValue("secondProductName", secondProductNameState.value.text)
        setValue("barcode", barcodeState.value.text)
        setValue("itemNumber", itemNumberState.value.text)
        setValue("quantity", quantityState.value.text)
        setValue("totalPrice", totalPriceState.value.text)
        setValue("purchasePrice", purchasePriceState.value.text)

        excelViewModel.excelData[infoRowIndex] = updatedRow
        excelViewModel.updateHistoryEntry(entryUid)
        Toast.makeText(
            context,
            rowUpdatedText,
            Toast.LENGTH_SHORT
        ).show()
    }

    var qtyTf by remember(infoRowIndex) {
        mutableStateOf(
            TextFieldValue(
                editableValues[infoRowIndex][0].value,
                TextRange(editableValues[infoRowIndex][0].value.length)
            )
        )
    }
    var priceTf by remember(infoRowIndex) {
        mutableStateOf(
            TextFieldValue(
                editableValues[infoRowIndex][1].value,
                TextRange(editableValues[infoRowIndex][1].value.length)
            )
        )
    }

    val isCurrentlyComplete = completeStates.getOrNull(infoRowIndex) == true
    val completionStatusText = if (isCurrentlyComplete) {
        stringResource(R.string.status_completed)
    } else {
        stringResource(R.string.status_incomplete)
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.lg),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    FilledTonalIconButton(
                        onClick = {
                            if (isInfoDialogInEditMode) {
                                persistRowChanges()
                            }
                            onInfoDialogEditModeChange(!isInfoDialogInEditMode)
                        }
                    ) {
                        Icon(
                            imageVector = if (isInfoDialogInEditMode) Icons.Default.Check else Icons.Default.Edit,
                            contentDescription = if (isInfoDialogInEditMode) {
                                stringResource(R.string.save_changes)
                            } else {
                                stringResource(R.string.edit_row)
                            }
                        )
                    }
                }
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.row_info),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 1
                    )
                }
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    GeneratedScreenStatusToggleButton(
                        text = completionStatusText,
                        isComplete = isCurrentlyComplete,
                        onClick = {
                            MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                                entryUid,"b6-source:history:generated-status-toggle")
                            completeStates[infoRowIndex] = !completeStates[infoRowIndex]
                            excelViewModel.updateHistoryEntry(entryUid)
                            onDismiss()
                        }
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(infoScrollState)
                    .padding(horizontal = spacing.lg, vertical = spacing.sm)
                    .focusRequester(backgroundFocusRequester)
                    .focusable()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        backgroundFocusRequester.requestFocus()
                    },
                verticalArrangement = Arrangement.spacedBy(spacing.md)
            ) {
                GeneratedScreenDetailCard(
                    contentPadding = PaddingValues(horizontal = spacing.md, vertical = spacing.md),
                    verticalSpacing = spacing.sm
                ) {
                    if (isInfoDialogInEditMode) {
                        if (header.contains("productName")) {
                            GeneratedScreenEditableInfoRow(
                                label = stringResource(R.string.header_product_name),
                                state = productNameState,
                                isEditMode = true
                            )
                        }

                        if (header.contains("secondProductName")) {
                            GeneratedScreenEditableInfoRow(
                                label = stringResource(R.string.header_second_product_name),
                                state = secondProductNameState,
                                isEditMode = true
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
                            Text(
                                text = stringResource(R.string.header_barcode),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            OutlinedTextField(
                                value = barcodeState.value,
                                onValueChange = { barcodeState.value = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                trailingIcon = {
                                    IconButton(onClick = onLaunchBarcodeScanner) {
                                        Icon(
                                            imageVector = Icons.Filled.CameraAlt,
                                            contentDescription = stringResource(R.string.scan_barcode_for_editing),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            )
                        }

                        if (header.contains("itemNumber")) {
                            GeneratedScreenEditableInfoRow(
                                label = stringResource(R.string.header_item_number),
                                state = itemNumberState,
                                isEditMode = true,
                                keyboardType = KeyboardType.Number
                            )
                        }
                    } else {
                        val productName = productNameState.value.text.ifBlank { "—" }
                        val secondName = secondProductNameState.value.text
                            .takeIf { it.isNotBlank() && !it.equals(productNameState.value.text, ignoreCase = true) }
                        val barcode = barcodeState.value.text
                        val itemNumber = itemNumberState.value.text

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = productName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )

                                secondName?.let {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        BoxWithConstraints {
                            val useInlineMeta = maxWidth >= 260.dp && barcode.isNotBlank() && itemNumber.isNotBlank()

                            if (useInlineMeta) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(spacing.md)
                                ) {
                                    GeneratedScreenCompactMetaBlock(
                                        label = stringResource(R.string.header_barcode),
                                        value = barcode,
                                        modifier = Modifier.weight(1f),
                                        monospaced = true
                                    )
                                    GeneratedScreenCompactMetaBlock(
                                        label = stringResource(R.string.header_item_number),
                                        value = itemNumber,
                                        modifier = Modifier.weight(1f),
                                        monospaced = true
                                    )
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
                                    if (barcode.isNotBlank()) {
                                        GeneratedScreenCompactMetaBlock(
                                            label = stringResource(R.string.header_barcode),
                                            value = barcode,
                                            monospaced = true
                                        )
                                    }
                                    if (itemNumber.isNotBlank()) {
                                        GeneratedScreenCompactMetaBlock(
                                            label = stringResource(R.string.header_item_number),
                                            value = itemNumber,
                                            monospaced = true
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                GeneratedScreenDetailCard(
                    contentPadding = PaddingValues(horizontal = spacing.md, vertical = spacing.md),
                    verticalSpacing = 10.dp
                ) {
                    BoxWithConstraints {
                        val useSideBySideEditors = maxWidth >= 260.dp

                        val purchaseBlock: @Composable () -> Unit = {
                            if (isInfoDialogInEditMode) {
                                GeneratedScreenCompactInputField(
                                    label = stringResource(R.string.header_purchase_price),
                                    value = purchasePriceState.value,
                                    onValueChange = { purchasePriceState.value = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    normalizeOnBlur = ::normalizeClPriceInput,
                                    supportingText = {
                                        if (oldPurchasePriceDiffersFromCurrent(
                                                purchasePriceState.value.text,
                                                oldPurchasePriceState.value.text
                                            )
                                        ) {
                                            Text(
                                                text = "${stringResource(R.string.header_old_purchase_price_short)}: ${formatClPricePlainDisplay(parseUserPriceInput(oldPurchasePriceState.value.text))}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                textDecoration = TextDecoration.LineThrough
                                            )
                                        }
                                    },
                                    trailingIcon = {
                                        IconButton(
                                            onClick = { onOpenPurchaseCalculator(purchasePriceState.value.text) }
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Calculate,
                                                contentDescription = stringResource(R.string.calculate_new_value)
                                            )
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                )
                            } else {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(spacing.xs)
                                ) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = MaterialTheme.shapes.large,
                                        color = MaterialTheme.colorScheme.secondaryContainer
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                start = spacing.md,
                                                end = spacing.xxs,
                                                top = 10.dp,
                                                bottom = 10.dp
                                            ),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(spacing.sm)
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.header_purchase_price),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(
                                                        alpha = 0.75f
                                                    )
                                                )
                                                Text(
                                                    text = parseUserPriceInput(purchasePriceState.value.text)
                                                        ?.let(::formatClPricePlainDisplay)
                                                        ?: purchasePriceState.value.text.ifBlank { "—" },
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                            IconButton(
                                                onClick = { onOpenPurchaseCalculator(purchasePriceState.value.text) }
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Calculate,
                                                    contentDescription = stringResource(R.string.calculate_new_value),
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                    }
                                    if (oldPurchasePriceDiffersFromCurrent(
                                            purchasePriceState.value.text,
                                            oldPurchasePriceState.value.text
                                        )
                                    ) {
                                        Text(
                                            text = "${stringResource(R.string.header_old_purchase_price_short)}: ${formatClPricePlainDisplay(parseUserPriceInput(oldPurchasePriceState.value.text))}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textDecoration = TextDecoration.LineThrough
                                        )
                                    }
                                }
                            }
                        }

                        val countedField: @Composable (Modifier) -> Unit = { modifier ->
                            GeneratedScreenCompactInputField(
                                label = getLocalizedHeader(context, "realQuantity"),
                                value = qtyTf,
                                onValueChange = { newValue ->
                                    MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                                        entryUid,"b6-source:history:generated-counted-value")
                                    qtyTf = newValue
                                    editableValues[infoRowIndex][0].value = newValue.text
                                    excelViewModel.updateHistoryEntry(entryUid)
                                },
                                modifier = modifier,
                                fieldModifier = Modifier.focusRequester(qtyReq),
                                normalizeOnBlur = ::normalizeClQuantityInput,
                                supportingText = {
                                    if (quantityState.value.text.isNotBlank()) {
                                        Text("${stringResource(R.string.header_quantity)}: ${formatClQuantityDisplayReadOnly(parseUserQuantityInput(quantityState.value.text))}")
                                    }
                                },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Decimal,
                                    imeAction = ImeAction.Next
                                ),
                                keyboardActions = KeyboardActions(onNext = { priceReq.requestFocus() })
                            )
                        }

                        val retailField: @Composable (Modifier) -> Unit = { modifier ->
                            GeneratedScreenCompactInputField(
                                label = getLocalizedHeader(context, "retailPrice"),
                                value = priceTf,
                                onValueChange = { newValue ->
                                    MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                                        entryUid,"b6-source:history:generated-retail-value")
                                    priceTf = newValue
                                    editableValues[infoRowIndex][1].value = newValue.text
                                    excelViewModel.updateHistoryEntry(entryUid)
                                },
                                modifier = modifier,
                                normalizeOnBlur = ::normalizeClPriceInput,
                                supportingText = {
                                    if (oldPurchasePriceDiffersFromCurrent(
                                            priceTf.text,
                                            oldRetailPriceState.value.text
                                        )
                                    ) {
                                        Text("${stringResource(R.string.header_old_retail_price)}: ${formatClPricePlainDisplay(parseUserPriceInput(oldRetailPriceState.value.text))}")
                                    }
                                },
                                fieldModifier = Modifier.focusRequester(priceReq),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Decimal,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                                            entryUid,"b6-source:history:generated-editor-done")
                                        val normalizedCountedQty = normalizeClQuantityInput(editableValues[infoRowIndex][0].value)
                                        qtyTf = TextFieldValue(normalizedCountedQty, TextRange(normalizedCountedQty.length))
                                        editableValues[infoRowIndex][0].value = normalizedCountedQty

                                        val normalizedRetailPrice = normalizeClPriceInput(editableValues[infoRowIndex][1].value)
                                        priceTf = TextFieldValue(normalizedRetailPrice, TextRange(normalizedRetailPrice.length))
                                        editableValues[infoRowIndex][1].value = normalizedRetailPrice

                                        val originalQtyString = quantityState.value.text
                                        val countedQty = parseUserQuantityInput(normalizedCountedQty)
                                        val originalQty = parseUserQuantityInput(originalQtyString)

                                        if (countedQty != null && countedQty == originalQty) {
                                            completeStates[infoRowIndex] = true
                                            excelViewModel.updateHistoryEntry(entryUid)
                                        }
                                        onDismiss()
                                    }
                                )
                            )
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            purchaseBlock()
                            if (useSideBySideEditors) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(spacing.md),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    countedField(Modifier.weight(1f))
                                    retailField(Modifier.weight(1f))
                                }
                            } else {
                                countedField(Modifier.fillMaxWidth())
                                retailField(Modifier.fillMaxWidth())
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = onOpenGenericCalculator,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Filled.Calculate,
                        contentDescription = stringResource(R.string.fast_calculator_desc)
                    )
                    Spacer(Modifier.width(spacing.sm))
                    Text(text = stringResource(R.string.generic_calculator_title))
                }

                GeneratedScreenDetailCard(
                    contentPadding = PaddingValues(horizontal = spacing.md, vertical = spacing.md),
                    verticalSpacing = spacing.sm
                ) {
                    GeneratedScreenDetailValueRow(
                        label = stringResource(R.string.header_quantity),
                        value = formatClQuantityDisplayReadOnly(parseUserQuantityInput(quantityState.value.text))
                    )
                    GeneratedScreenDetailValueRow(
                        label = stringResource(R.string.header_total_price),
                        value = formatClPricePlainDisplay(parseUserPriceInput(totalPriceState.value.text))
                    )
                }

                Spacer(modifier = Modifier.height(spacing.sm))
            }
        }
    }
}

@Composable
private fun GeneratedScreenEditableInfoRow(
    label: String,
    state: MutableState<TextFieldValue>,
    isEditMode: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val spacing = MaterialTheme.appSpacing
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing.xs)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (isEditMode) {
            OutlinedTextField(
                value = state.value,
                onValueChange = { state.value = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                textStyle = MaterialTheme.typography.bodyLarge,
                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = keyboardType
                                )
            )
        } else {
            Text(
                text = state.value.text.ifBlank { "—" },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun GeneratedScreenDetailCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    verticalSpacing: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp)
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(verticalSpacing),
            content = content
        )
    }
}

@Composable
private fun GeneratedScreenCompactInputField(
    label: String,
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier,
    normalizeOnBlur: ((String) -> String)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val spacing = MaterialTheme.appSpacing
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(spacing.xxs)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = fieldModifier
                .fillMaxWidth()
                .onFocusChanged { state ->
                    if (!state.isFocused && normalizeOnBlur != null) {
                        val normalized = normalizeOnBlur(value.text)
                        if (normalized != value.text) {
                            onValueChange(TextFieldValue(normalized, TextRange(normalized.length)))
                        }
                    }
                },
            placeholder = { Text("—") },
            supportingText = supportingText,
            trailingIcon = trailingIcon,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions
        )
    }
}

@Composable
private fun GeneratedScreenStatusToggleButton(
    text: String,
    isComplete: Boolean,
    onClick: () -> Unit
) {
    val spacing = MaterialTheme.appSpacing
    FilledTonalButton(
        onClick = onClick,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (isComplete) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
            },
            contentColor = if (isComplete) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.primary
            }
        ),
        contentPadding = PaddingValues(horizontal = spacing.md, vertical = spacing.sm)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun GeneratedScreenCompactMetaBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospaced: Boolean = false
) {
    val spacing = MaterialTheme.appSpacing
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(spacing.xxs)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value.ifBlank { "—" },
            style = if (monospaced) {
                MaterialTheme.typography.bodyMedium
            } else {
                MaterialTheme.typography.bodyLarge
            },
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun GeneratedScreenDetailValueRow(
    label: String,
    value: String,
    strikeThrough: Boolean = false
) {
    val spacing = MaterialTheme.appSpacing
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(spacing.md),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value.ifBlank { "—" },
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            textDecoration = if (strikeThrough) TextDecoration.LineThrough else TextDecoration.None,
            color = if (strikeThrough) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratedScreenRenameDialog(
    renameText: String,
    onRenameTextChange: (String) -> Unit,
    createdAtText: String?,
    supplierName: String,
    onSupplierNameChange: (String) -> Unit,
    categoryName: String,
    onCategoryNameChange: (String) -> Unit,
    supplierExpanded: Boolean,
    onSupplierExpandedChange: (Boolean) -> Unit,
    categoryExpanded: Boolean,
    onCategoryExpandedChange: (Boolean) -> Unit,
    suppliers: List<com.example.merchandisecontrolsplitview.data.Supplier>,
    categories: List<com.example.merchandisecontrolsplitview.data.Category>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val spacing = MaterialTheme.appSpacing
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_file)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(spacing.md)) {
                createdAtText?.let { createdAt ->
                    Text(
                        text = stringResource(R.string.history_entry_created_at, createdAt),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = renameText,
                    onValueChange = onRenameTextChange,
                    label = { Text(stringResource(R.string.new_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                ExposedDropdownMenuBox(
                    expanded = supplierExpanded,
                    onExpandedChange = { onSupplierExpandedChange(!supplierExpanded) }
                ) {
                    OutlinedTextField(
                        readOnly = true,
                        value = supplierName.ifBlank { stringResource(R.string.no_supplier) },
                        onValueChange = {},
                        label = { Text(stringResource(R.string.supplier_label)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = supplierExpanded)
                        },
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = true)
                            .fillMaxWidth()
                    )
                    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) ExposedDropdownMenu(
                        expanded = supplierExpanded,
                        onDismissRequest = { onSupplierExpandedChange(false) }
                    ) {
                        suppliers.forEach { supplier ->
                            DropdownMenuItem(
                                text = { Text(supplier.name) },
                                onClick = {
                                    onSupplierNameChange(supplier.name)
                                    onSupplierExpandedChange(false)
                                }
                            )
                        }
                    }
                }

                ExposedDropdownMenuBox(
                    expanded = categoryExpanded,
                    onExpandedChange = { onCategoryExpandedChange(!categoryExpanded) }
                ) {
                    OutlinedTextField(
                        readOnly = true,
                        value = categoryName.ifBlank { stringResource(R.string.no_category) },
                        onValueChange = {},
                        label = { Text(stringResource(R.string.category_label)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = categoryExpanded)
                        },
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = true)
                            .fillMaxWidth()
                    )
                    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) ExposedDropdownMenu(
                        expanded = categoryExpanded,
                        onDismissRequest = { onCategoryExpandedChange(false) }
                    ) {
                        categories.forEach { category ->
                            DropdownMenuItem(
                                text = { Text(category.name) },
                                onClick = {
                                    onCategoryNameChange(category.name)
                                    onCategoryExpandedChange(false)
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun GeneratedScreenCustomHeaderDialog(
    customHeader: String,
    onCustomHeaderChange: (String) -> Unit,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.custom_header_dialog_title)) },
        text = {
            OutlinedTextField(
                value = customHeader,
                onValueChange = onCustomHeaderChange,
                label = { Text(stringResource(R.string.custom_header_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun GeneratedScreenHeaderTypeDialog(
    possibleKeys: List<String>,
    onSelectHeaderType: (String) -> Unit,
    onOpenCustomHeader: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.select_column_type)) },
        text = {
            Column {
                possibleKeys.forEach { key ->
                    TextButton(onClick = { onSelectHeaderType(key) }) {
                        Text(getLocalizedHeader(context, key))
                    }
                }
                TextButton(onClick = onOpenCustomHeader) {
                    Text(stringResource(R.string.custom_column_type))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

fun evalSimpleExpr(expr: String): Double {
    val clean = expr.replace(",", ".").replace(" ", "")
    return object : Any() {
        var pos = -1; var ch = 0
        fun nextChar() { ch = if (++pos < clean.length) clean[pos].code else -1 }
        fun eat(charToEat: Int): Boolean {
            while (ch == ' '.code) nextChar()
            if (ch == charToEat) { nextChar(); return true }
            return false
        }
        fun parse(): Double {
            nextChar()
            val x = parseExpression()
            if (pos < clean.length) throw RuntimeException("Unexpected: " + clean[pos])
            return x
        }
        fun parseExpression(): Double {
            var x = parseTerm()
            while (true) {
                when {
                    eat('+'.code) -> x += parseTerm()
                    eat('-'.code) -> x -= parseTerm()
                    else -> return x
                }
            }
        }
        fun parseTerm(): Double {
            var x = parseFactor()
            while (true) {
                when {
                    eat('*'.code) -> x *= parseFactor()
                    eat('/'.code) -> x /= parseFactor()
                    else -> return x
                }
            }
        }
        fun parseFactor(): Double {
            if (eat('+'.code)) return parseFactor()
            if (eat('-'.code)) return -parseFactor()
            val x: Double
            val startPos = pos
            if (eat('('.code)) {
                x = parseExpression()
                eat(')'.code)
            } else if ((ch in '0'.code..'9'.code) || ch == '.'.code) {
                while ((ch in '0'.code..'9'.code) || ch == '.'.code) nextChar()
                x = clean.substring(startPos, pos).toDouble()
            } else throw RuntimeException("Unexpected: " + ch.toChar())
            return x
        }
    }.parse()
}

@Composable
fun CalculatorDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    onResult: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val spacing = MaterialTheme.appSpacing
    var input by remember { mutableStateOf(value) }
    var result by remember { mutableStateOf("") }

    val errorText = stringResource(R.string.error_label)

    fun updateResult(str: String) {
        result = try {
            if (str.trim().endsWith("=")) {
                evalSimpleExpr(str.trim().removeSuffix("=")).toString()
            } else ""
        } catch (_: Exception) { errorText }
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        updateResult(it)
                        onValueChange(it)
                    },
                    label = { Text(stringResource(R.string.calc_label)) },
                    singleLine = true,
                    readOnly = true, // SOLO tramite tastiera custom
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = spacing.xs)
                )
                val errorText = stringResource(R.string.error_label)
                Text(
                    text = if (result.isNotBlank() && result != errorText) {
                        stringResource(R.string.result) + " ${parseUserNumericInput(result)?.let(::formatClQuantityDisplayReadOnly) ?: result}"
                    } else stringResource(R.string.result),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = spacing.xxl)
                        .background(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.04f),
                            RoundedCornerShape(6.dp)
                        )
                        .padding(spacing.sm)
                )
                Spacer(Modifier.height(spacing.sm))
                CalculatorKeyboard(
                    onKey = { key ->
                        when (key) {
                            "C" -> { input = ""; result = ""; onValueChange("") }
                            "<" -> {
                                if (input.isNotEmpty()) {
                                    input = input.dropLast(1)
                                    updateResult(input)
                                    onValueChange(input)
                                }
                            }
                            "=" -> {
                                if (input.isNotBlank()) {
                                    val toEval = if (input.trim().endsWith("=")) input.trim() else input.trim() + "="
                                    updateResult(toEval)
                                    input = toEval
                                    onValueChange(toEval)
                                }
                            }
                            else -> {
                                input += key
                                updateResult(input)
                                onValueChange(input)
                            }
                        }
                    },
                    buttonSize = 68.dp,
                    buttonFontSize = MaterialTheme.typography.headlineSmall.fontSize
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (result.isNotBlank() && result != errorText) {
                    onResult(result)
                } else {
                    onResult(input)
                }
                onDismiss()
            }) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
fun CalculatorKeyboard(
    onKey: (String) -> Unit,
    buttonSize: Dp = 56.dp,
    buttonFontSize: TextUnit = MaterialTheme.typography.titleLarge.fontSize
) {
    val buttons = listOf(
        listOf("C", "<"),
        listOf("+", "7", "8", "9"),
        listOf("-", "4", "5", "6"),
        listOf("*", "1", "2", "3"),
        listOf("/", ".", "0", "="),

        )
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        buttons.forEach { row ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp), // più spazio tra righe
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                row.forEach { label ->
                    Button(
                        onClick = { onKey(label) },
                        modifier = Modifier
                            .size(buttonSize)
                            .padding(2.dp),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Text(label, fontWeight = FontWeight.Bold, fontSize = buttonFontSize)
                    }
                }
                // Per le righe più corte, aggiungi spaziatori
                repeat(4 - row.size) { Spacer(Modifier.size(buttonSize)) }
            }
        }
    }
}

@Composable
private fun StatusIcon(
    baseIcon: ImageVector,
    badgeType: BadgeType,
    contentDescription: String
) {
    val appColors = MaterialTheme.appColors
    val spacing = MaterialTheme.appSpacing
    Box {
        Icon(
            imageVector = baseIcon,
            contentDescription = contentDescription,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // Usa un when per decidere quale badge mostrare
        when (badgeType) {
            BadgeType.SUCCESS -> {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = stringResource(R.string.status_completed),
                    modifier = Modifier
                        .size(12.dp)
                        .align(Alignment.TopEnd)
                        .offset(x = spacing.xxs, y = -spacing.xxs),
                    tint = appColors.success
                )
            }
            BadgeType.WARNING -> {
                Icon(
                    imageVector = Icons.Default.Error, // Icona di errore/avviso
                    contentDescription = stringResource(R.string.status_warning),
                    modifier = Modifier
                        .size(12.dp)
                        .align(Alignment.TopEnd)
                        .offset(x = spacing.xxs, y = -spacing.xxs),
                    tint = appColors.warning
                )
            }
            BadgeType.NONE -> { /* Non mostrare nulla */ }
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManualEntryDialog(
    viewModel: ExcelViewModel,
    databaseViewModel: DatabaseViewModel,
    rowIndexToEdit: Int?,
    entryUid: Long,
    initialBarcode: String?,
    productToPrefill: com.example.merchandisecontrolsplitview.data.Product?,
    onDismiss: () -> Unit,
    onScanNext: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val spacing = MaterialTheme.appSpacing
    val focusManager = LocalFocusManager.current
    val noScannerResultText = stringResource(R.string.no_scanner_result)
    val productAlreadyInListText = stringResource(R.string.product_already_in_list)
    val productFoundInDbText = stringResource(R.string.product_found_in_db)
    val scanPromptText = stringResource(R.string.scan_prompt)
    val invalidPurchasePriceText = stringResource(R.string.error_invalid_purchase_price)
    val negativePriceText = stringResource(R.string.error_negative_prices)
    val invalidRetailPriceText = stringResource(R.string.error_invalid_or_missing_retail_price)
    val invalidQuantityText = stringResource(R.string.error_invalid_quantity)
    val negativeQuantityText = stringResource(R.string.error_negative_quantity)

    val quantityFocusRequester = remember { FocusRequester() }
    val priceFocusRequester = remember { FocusRequester() }
    val nameFocusRequester = remember { FocusRequester() }

    val categoryInputText by databaseViewModel.categoryInputText.collectAsState()
    var selectedCategory by remember { mutableStateOf<com.example.merchandisecontrolsplitview.data.Category?>(null) }
    var isCategoryDropdownExpanded by remember { mutableStateOf(false) }
    val categorySuggestions by databaseViewModel.categories.collectAsState()

    var barcode by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf(TextFieldValue("1")) }
    var purchasePrice by remember { mutableStateOf("") }
    var retailPrice by remember { mutableStateOf(TextFieldValue("")) }
    var productName by remember { mutableStateOf("") }

    var originalProductData by remember { mutableStateOf<com.example.merchandisecontrolsplitview.data.Product?>(null) }

    var productFromDb by remember { mutableStateOf<com.example.merchandisecontrolsplitview.data.Product?>(null) }
    var dbLookupJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    var barcodeError by remember { mutableStateOf<String?>(null) }
    var barcodeInfo by remember { mutableStateOf<String?>(null) }
    var originalBarcodeForEdit by remember { mutableStateOf<String?>(null) }

    val isEditMode = rowIndexToEdit != null
    val manualEntryDefaultCategoryText = stringResource(R.string.manual_entry_default_category)
    val header = viewModel.excelData.firstOrNull() ?: return
    val catName = selectedCategory?.name ?: manualEntryDefaultCategoryText

    val (barIdx, nameIdx, priceIdx, qtyIdx, catIdx) = remember(header) {
        listOf("barcode", "productName", "retailPrice", "quantity", "category").map { header.indexOf(it) }
    }

    val context = LocalContext.current
    val dialogScanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result?.contents?.let { code ->
            barcode = code
        } ?: Toast.makeText(context, noScannerResultText, Toast.LENGTH_SHORT).show()
    }

    val purchIdx = remember(header) { header.indexOf("purchasePrice") }
    val currentNormalized = remember(
        barcode,
        productName,
        purchasePrice,
        retailPrice,
        quantity,
        selectedCategory,
    ) {
        toNormalizedProduct(
            barcode = barcode,
            name = productName,
            purchasePriceStr = purchasePrice,
            retailPriceStr = retailPrice.text,
            qtyStr = quantity.text,
            categoryId = selectedCategory?.id
        )
    }

    val hasChangesAgainstDb = remember(currentNormalized, productFromDb) {
        !equalProductsForDb(currentNormalized, productFromDb)
    }
    val hasChangesAgainstOriginal = remember(currentNormalized, originalProductData) {
        !equalProducts(currentNormalized, originalProductData)
    }

    val keyboardController = LocalSoftwareKeyboardController.current
    val manualScrollState = rememberScrollState()
    val routeWindowVisible = com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current

    LaunchedEffect(routeWindowVisible) {
        if (routeWindowVisible) {
            // Let the newly mounted window settle without resetting its draft.
            delay(50)
            priceFocusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    LaunchedEffect(rowIndexToEdit, productToPrefill, initialBarcode) {
        productName = ""
        purchasePrice = ""
        retailPrice = TextFieldValue("")
        quantity = TextFieldValue("1")
        selectedCategory = null
        databaseViewModel.onCategorySearchQueryChanged("")

        barcodeError = null
        originalBarcodeForEdit = null
        originalProductData = null

        if (isEditMode) {
            val rowData = viewModel.excelData[rowIndexToEdit + 1]
            val catName = if (catIdx != -1) rowData.getOrNull(catIdx) ?: "" else ""
            barcode = if (barIdx != -1) rowData.getOrNull(barIdx) ?: "" else ""
            originalBarcodeForEdit = barcode
            productName = if (nameIdx != -1) rowData.getOrNull(nameIdx) ?: "" else ""
            purchasePrice = if (purchIdx != -1) rowData.getOrNull(purchIdx) ?: "" else ""
            val priceFromRow = if (priceIdx != -1) rowData.getOrNull(priceIdx) ?: "" else ""
            retailPrice = TextFieldValue(priceFromRow, TextRange(priceFromRow.length))
            val qtyText = if (qtyIdx != -1) rowData.getOrNull(qtyIdx).takeIf { !it.isNullOrBlank() } ?: "1" else "1"
            quantity = TextFieldValue(qtyText)

            databaseViewModel.onCategorySearchQueryChanged(catName)

            scope.launch {
                repeat(5) {
                    val foundCategory = databaseViewModel.categories.value.find { it.name.equals(catName, true) }
                    if (foundCategory != null) {
                        selectedCategory = foundCategory

                        originalProductData = com.example.merchandisecontrolsplitview.data.Product(
                            barcode = barcode,
                            productName = productName,
                            purchasePrice = parseUserPriceInput(purchasePrice),
                            retailPrice = parseUserPriceInput(retailPrice.text),
                            stockQuantity = parseUserQuantityInput(quantity.text),
                            categoryId = foundCategory.id
                        )
                        return@launch
                    }
                    delay(200)
                }
                originalProductData = com.example.merchandisecontrolsplitview.data.Product(
                    barcode = barcode,
                    productName = productName,
                    purchasePrice = parseUserPriceInput(purchasePrice),
                    retailPrice = parseUserPriceInput(retailPrice.text),
                    stockQuantity = parseUserQuantityInput(quantity.text),
                    categoryId = null
                )
            }

        } else if (productToPrefill != null) {
            val initialBarcode = productToPrefill.barcode
            val initialProductName = productToPrefill.productName ?: ""
            val initialPurchasePrice =
                formatClPriceInput(productToPrefill.purchasePrice)
            val initialRetailPrice =
                formatClPriceInput(productToPrefill.retailPrice)
            val initialQuantity = "1"

            barcode = initialBarcode
            productName = initialProductName
            purchasePrice = initialPurchasePrice
            retailPrice = TextFieldValue(initialRetailPrice, TextRange(initialRetailPrice.length))
            quantity = TextFieldValue(initialQuantity)

            productToPrefill.categoryId?.let { catId ->
                scope.launch {
                    val category = databaseViewModel.getCategoryById(catId)
                    selectedCategory = category
                    databaseViewModel.onCategorySearchQueryChanged(category?.name ?: "")

                    originalProductData = com.example.merchandisecontrolsplitview.data.Product(
                        barcode = initialBarcode,
                        productName = initialProductName,
                        purchasePrice = parseUserPriceInput(initialPurchasePrice),
                        retailPrice = parseUserPriceInput(initialRetailPrice),
                        stockQuantity = parseUserQuantityInput(initialQuantity),
                        categoryId = category?.id,
                        id = productToPrefill.id
                    )
                }
            } ?: run {
                originalProductData = com.example.merchandisecontrolsplitview.data.Product(
                    barcode = initialBarcode,
                    productName = initialProductName,
                    purchasePrice = parseUserPriceInput(initialPurchasePrice),
                    retailPrice = parseUserPriceInput(initialRetailPrice),
                    stockQuantity = parseUserQuantityInput(initialQuantity),
                    categoryId = null,
                    id = productToPrefill.id
                )
            }

        } else {
            barcode = initialBarcode ?: ""
            viewModel.lastUsedCategory.value?.let {
                databaseViewModel.onCategorySearchQueryChanged(it)
                selectedCategory = databaseViewModel.categories.value.find { c -> c.name.equals(it, true) }
            }
            originalProductData = null
        }
    }

    // This separate effect correctly handles moving focus after a scan
    LaunchedEffect(initialBarcode, productToPrefill, routeWindowVisible) {
        if (routeWindowVisible && (initialBarcode != null || productToPrefill != null)) {
            delay(50)
            priceFocusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    // This effect for debounced DB lookup remains unchanged
    LaunchedEffect(barcode) {
        // Reset stato quando vuoto o (in edit) è l'originale
        if (barcode.isBlank() || (isEditMode && barcode == originalBarcodeForEdit)) {
            barcodeError = null
            barcodeInfo = null
            productFromDb = null
            dbLookupJob?.cancel()
            return@LaunchedEffect
        }

        delay(350) // debounce

        // 1) DUPLICATO NELLA GRIGLIA (vero errore: blocca i bottoni)
        val isDuplicateInGrid = manualBarcodeIndex(viewModel.excelData, barcode, rowIndexToEdit) >= 0
        if (isDuplicateInGrid) {
            barcodeError = productAlreadyInListText
            barcodeInfo = null
            productFromDb = null
            dbLookupJob?.cancel()
            return@LaunchedEffect
        }

        // 2) LOOKUP NEL DB (info, NON errore)
        barcodeError = null
        barcodeInfo = null
        productFromDb = null
        dbLookupJob?.cancel()
        dbLookupJob = if (barcode.length > 5) {
            scope.launch {
                val inDb = databaseViewModel.findProductByBarcode(barcode)
                productFromDb = inDb
                barcodeInfo = inDb?.let { productFoundInDbText }
            }
        } else {
            null
        }
    }

    LaunchedEffect(productFromDb) {
        val dbCatId = productFromDb?.categoryId
        if (dbCatId != null && selectedCategory?.id != dbCatId) {
            val cat = databaseViewModel.getCategoryById(dbCatId)
            selectedCategory = cat
            databaseViewModel.onCategorySearchQueryChanged(cat?.name ?: "")
        }
    }

    val purchaseValidation = validateOptionalUserPriceInput(purchasePrice)
    val quantityValidation = validateOptionalUserQuantityInput(quantity.text)
    val retailPriceValue = parseUserPriceInput(retailPrice.text)
    val purchasePriceError = when (purchaseValidation.status) {
        OptionalNumericInputStatus.INVALID -> invalidPurchasePriceText
        OptionalNumericInputStatus.NEGATIVE -> negativePriceText
        OptionalNumericInputStatus.EMPTY,
        OptionalNumericInputStatus.VALID -> null
    }
    val retailPriceError = when {
        retailPrice.text.isBlank() -> null
        retailPriceValue == null || retailPriceValue <= 0.0 -> invalidRetailPriceText
        else -> null
    }
    val quantityError = when (quantityValidation.status) {
        OptionalNumericInputStatus.INVALID -> invalidQuantityText
        OptionalNumericInputStatus.NEGATIVE -> negativeQuantityText
        OptionalNumericInputStatus.EMPTY,
        OptionalNumericInputStatus.VALID -> null
    }

    val basicValid = barcode.isNotBlank() &&
        barcodeError == null &&
        retailPriceValue != null &&
        retailPriceValue > 0.0 &&
        purchaseValidation.isAccepted &&
        quantityValidation.isAccepted

    val passChangesGate = when {
        // Counting an existing product adds a row to this inventory. Its catalog
        // fields can be unchanged. Check the grid immediately, even during lookup.
        !isEditMode -> manualBarcodeIndex(viewModel.excelData, barcode) < 0
        productFromDb != null -> hasChangesAgainstDb
        else -> hasChangesAgainstOriginal
    }

    val isConfirmEnabled = basicValid && passChangesGate

    fun resetFieldsForNext() {
        barcode = ""
        quantity = TextFieldValue("1")
        purchasePrice = ""
        retailPrice = TextFieldValue("")
        productName = ""
        productFromDb = null
        // The category is kept for the next entry
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEditMode) stringResource(R.string.edit_product) else stringResource(R.string.add_product)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(manualScrollState),
                verticalArrangement = Arrangement.spacedBy(spacing.md)
            ) {
                ExposedDropdownMenuBox(
                    expanded = isCategoryDropdownExpanded,
                    onExpandedChange = { isCategoryDropdownExpanded = !isCategoryDropdownExpanded }
                ) {
                    OutlinedTextField(
                        value = categoryInputText,
                        onValueChange = {
                            databaseViewModel.onCategorySearchQueryChanged(it)
                            isCategoryDropdownExpanded = true
                            selectedCategory = null
                        },
                        label = { Text(stringResource(R.string.category_label)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = true)
                    )
                    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) ExposedDropdownMenu(
                        expanded = isCategoryDropdownExpanded,
                        onDismissRequest = { isCategoryDropdownExpanded = false }
                    ) {
                        categorySuggestions.forEach { suggestion ->
                            DropdownMenuItem(text = { Text(suggestion.name) }, onClick = {
                                databaseViewModel.onCategorySearchQueryChanged(suggestion.name)
                                selectedCategory = suggestion
                                isCategoryDropdownExpanded = false
                            })
                        }
                        if (categorySuggestions.none { it.name.equals(categoryInputText, true) } && categoryInputText.isNotBlank()) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.add_new_category_prompt, categoryInputText)) },
                                onClick = {
                                    scope.launch {
                                        databaseViewModel.addCategory(categoryInputText)?.let {
                                            databaseViewModel.onCategorySearchQueryChanged(it.name)
                                            selectedCategory = it
                                            isCategoryDropdownExpanded = false
                                        }
                                    }
                                }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = barcode,
                    onValueChange = { barcode = it },
                    label = { Text(stringResource(R.string.header_barcode) + "*") },
                    trailingIcon = {
                        IconButton(onClick = {
                            productName = ""
                            retailPrice = TextFieldValue("")
                            quantity = TextFieldValue("1")
                            productFromDb = null
                            barcodeError = null

                            val options = ScanOptions().apply {
                                setDesiredBarcodeFormats(ALL_CODE_TYPES)
                                setBeepEnabled(true)
                                setPrompt(scanPromptText)
                                setCaptureActivity(PortraitCaptureActivity::class.java)
                            }
                            dialogScanLauncher.launch(options)
                        }) {
                            Icon(
                                Icons.Default.CameraAlt,
                                contentDescription = stringResource(R.string.scan_barcode)
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { priceFocusRequester.requestFocus() }),
                    isError = barcodeError != null,
                    supportingText = {
                        if (barcodeError != null) {
                            Text(text = barcodeError!!, color = MaterialTheme.colorScheme.error)
                        } else if (barcodeInfo != null) {
                            Text(text = barcodeInfo!!, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                )

                ManualEntryPriceQuantityBlock(
                    purchasePrice = purchasePrice,
                    onPurchasePriceChange = { purchasePrice = it },
                    purchasePriceError = purchasePriceError,
                    retailPrice = retailPrice,
                    onRetailPriceChange = { retailPrice = it },
                    retailPriceError = retailPriceError,
                    quantity = quantity,
                    onQuantityChange = { quantity = it },
                    quantityError = quantityError,
                    priceFocusRequester = priceFocusRequester,
                    quantityFocusRequester = quantityFocusRequester,
                    nameFocusRequester = nameFocusRequester
                )

                OutlinedTextField(
                    value = productName,
                    onValueChange = { productName = it },
                    label = { Text(stringResource(R.string.header_product_name)) },
                    modifier = Modifier.fillMaxWidth().focusRequester(nameFocusRequester),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() })
                )

                AnimatedVisibility(visible = productFromDb != null) {
                    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(Modifier.padding(spacing.sm), verticalArrangement = Arrangement.spacedBy(spacing.xxs)) {
                            Text(stringResource(R.string.data_from_database), style = MaterialTheme.typography.labelMedium)
                            val formattedPrice = formatClPricePlainDisplay(productFromDb?.retailPrice)
                            val retailPriceInput = formatClPriceInput(productFromDb?.retailPrice)
                            val databaseProductName = productFromDb?.productName?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.untitled)
                            Text(
                                stringResource(
                                    R.string.database_lookup_price_summary,
                                    databaseProductName,
                                    formattedPrice
                                )
                            )
                            TextButton(onClick = {
                                purchasePrice = formatClPriceInput(productFromDb?.purchasePrice)
                                retailPrice = TextFieldValue(retailPriceInput, TextRange(retailPriceInput.length))
                                productName = productFromDb?.productName ?: ""
                            }) { Text(stringResource(R.string.copy_data)) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val newRowData = header.map { key ->
                when (key) {
                    "barcode" -> barcode
                    "productName" -> productName.ifBlank { selectedCategory?.name ?: manualEntryDefaultCategoryText }
                    "purchasePrice" -> {
                        val rp = parseUserPriceInput(retailPrice.text)
                        val pp = parseUserPriceInput(purchasePrice) ?: (rp?.div(2.0))
                        pp?.let(::formatClPriceInput).orEmpty()
                    }
                    "retailPrice" -> normalizeClPriceInput(retailPrice.text)
                    "quantity" -> normalizeClQuantityInput(quantity.text)
                    "category" -> selectedCategory?.name ?: manualEntryDefaultCategoryText
                    else -> ""
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
                if (isEditMode) {
                    TextButton(
                        onClick = {
                            viewModel.deleteManualRow(entryUid, rowIndexToEdit)
                            onDismiss()
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.delete)) }
                }

                if (!isEditMode) {
                    TextButton(
                        onClick = {
                            viewModel.addManualRow(entryUid, newRowData, catName)
                            focusManager.clearFocus(true)
                            resetFieldsForNext()
                            onScanNext()
                        },
                        enabled = isConfirmEnabled
                    ) { Text(stringResource(R.string.add_and_next)) }
                }

                Button(
                    onClick = {
                        if (isEditMode) {
                            viewModel.updateManualRow(entryUid, rowIndexToEdit, newRowData, catName)
                        } else {
                            viewModel.addManualRow(entryUid, newRowData, catName)
                        }
                        onDismiss()
                    },
                    enabled = isConfirmEnabled
                ) { Text(stringResource(R.string.confirm)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun ManualEntryPriceQuantityBlock(
    purchasePrice: String,
    onPurchasePriceChange: (String) -> Unit,
    purchasePriceError: String?,
    retailPrice: TextFieldValue,
    onRetailPriceChange: (TextFieldValue) -> Unit,
    retailPriceError: String?,
    quantity: TextFieldValue,
    onQuantityChange: (TextFieldValue) -> Unit,
    quantityError: String?,
    priceFocusRequester: FocusRequester,
    quantityFocusRequester: FocusRequester,
    nameFocusRequester: FocusRequester
) {
    val fieldSpacing = MaterialTheme.appSpacing.sm

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val useVerticalLayout = maxWidth < 400.dp

        val purchasePriceField: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = purchasePrice,
                onValueChange = onPurchasePriceChange,
                label = { Text(stringResource(R.string.header_purchase_price)) },
                modifier = modifier
                    .testTag("task141.manual.purchase-price")
                    .onFocusChanged { state ->
                        if (!state.isFocused) {
                            onPurchasePriceChange(normalizeClPriceInput(purchasePrice))
                        }
                    },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { quantityFocusRequester.requestFocus() }),
                isError = purchasePriceError != null,
                supportingText = { purchasePriceError?.let { Text(it) } },
            )
        }

        val retailPriceField: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = retailPrice,
                onValueChange = onRetailPriceChange,
                label = { Text(stringResource(R.string.header_retail_price) + "*") },
                modifier = modifier
                    .testTag("task141.manual.retail-price")
                    .focusRequester(priceFocusRequester)
                    .onFocusChanged { state ->
                        if (!state.isFocused) {
                            val normalized = normalizeClPriceInput(retailPrice.text)
                            onRetailPriceChange(TextFieldValue(normalized, TextRange(normalized.length)))
                        }
                    },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { quantityFocusRequester.requestFocus() }),
                isError = retailPriceError != null,
                supportingText = { retailPriceError?.let { Text(it) } },
            )
        }

        val quantityField: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = quantity,
                onValueChange = onQuantityChange,
                label = { Text(stringResource(R.string.header_quantity)) },
                modifier = modifier
                    .testTag("task141.manual.quantity")
                    .focusRequester(quantityFocusRequester)
                    .onFocusChanged { state ->
                        if (!state.isFocused) {
                            val normalized = normalizeClQuantityInput(quantity.text)
                            onQuantityChange(TextFieldValue(normalized, TextRange(normalized.length)))
                        }
                    },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { nameFocusRequester.requestFocus() }),
                isError = quantityError != null,
                supportingText = { quantityError?.let { Text(it) } },
            )
        }

        if (useVerticalLayout) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(fieldSpacing)
            ) {
                purchasePriceField(Modifier.fillMaxWidth())
                retailPriceField(Modifier.fillMaxWidth())
                quantityField(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(fieldSpacing)
            ) {
                purchasePriceField(Modifier.weight(1f))
                retailPriceField(Modifier.weight(1f))
                quantityField(Modifier.weight(1f))
            }
        }
    }
}

fun toNormalizedProduct(
    barcode: String,
    name: String,
    purchasePriceStr: String,
    retailPriceStr: String,
    qtyStr: String,
    categoryId: Long?
): com.example.merchandisecontrolsplitview.data.Product {
    return com.example.merchandisecontrolsplitview.data.Product(
        barcode = barcode,
        productName = name.ifBlank { null },
        purchasePrice = parseUserPriceInput(purchasePriceStr),
        retailPrice = parseUserPriceInput(retailPriceStr),
        stockQuantity = parseUserQuantityInput(qtyStr),
        categoryId = categoryId
    )
}

fun almostEqual(a: Double?, b: Double?, eps: Double = 0.005): Boolean =
    if (a == null && b == null) true
    else if (a == null || b == null) false
    else kotlin.math.abs(a - b) <= eps

fun equalProducts(
    a: com.example.merchandisecontrolsplitview.data.Product?,
    b: com.example.merchandisecontrolsplitview.data.Product?
): Boolean {
    if (a == null && b == null) return true
    if (a == null || b == null) return false
    return a.barcode == b.barcode &&
            (a.productName.orEmpty() == b.productName.orEmpty()) &&
            almostEqual(a.purchasePrice, b.purchasePrice) &&
            almostEqual(a.retailPrice, b.retailPrice) &&
            almostEqual(a.stockQuantity, b.stockQuantity) &&
            a.categoryId == b.categoryId
}
private fun equalProductsForDb(
    a: com.example.merchandisecontrolsplitview.data.Product?,
    b: com.example.merchandisecontrolsplitview.data.Product?
): Boolean {
    if (a == null && b == null) return true
    if (a == null || b == null) return false
    // come equalProducts ma IGNORA stockQuantity
    return a.barcode == b.barcode &&
            (a.productName.orEmpty() == b.productName.orEmpty()) &&
            almostEqual(a.purchasePrice, b.purchasePrice) &&
            almostEqual(a.retailPrice, b.retailPrice) &&
            a.categoryId == b.categoryId
}
@Composable
private fun MenuIconWithTick(
    base: ImageVector,
    showTick: Boolean
) {
    val appColors = MaterialTheme.appColors
    Box(Modifier.size(24.dp)) {
        Icon(base, contentDescription = null)
        if (showTick) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = appColors.success,
                modifier = Modifier
                    .size(12.dp)
                    .align(Alignment.TopEnd)
                    .offset(x = 2.dp, y = (-2).dp)
            )
        }
    }
}

/** L'indice restituito esclude la testata, anche se due righe hanno valori identici. */
internal fun manualBarcodeIndex(rows: List<List<String>>, barcode: String, except: Int? = null): Int {
    val column = rows.firstOrNull()?.indexOf("barcode") ?: return -1
    if (column < 0) return -1
    for (row in 1 until rows.size) {
        if (row - 1 != except && rows[row].getOrNull(column) == barcode) return row - 1
    }
    return -1
}
