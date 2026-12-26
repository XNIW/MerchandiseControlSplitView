package com.example.merchandisecontrolsplitview.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.paging.compose.collectAsLazyPagingItems
import com.example.merchandisecontrolsplitview.PortraitCaptureActivity
import com.example.merchandisecontrolsplitview.R
import com.example.merchandisecontrolsplitview.data.CatalogDeleteStrategy
import com.example.merchandisecontrolsplitview.data.CatalogEntityKind
import com.example.merchandisecontrolsplitview.data.CatalogListItem
import com.example.merchandisecontrolsplitview.data.Product
import com.example.merchandisecontrolsplitview.ui.theme.appSpacing
import com.example.merchandisecontrolsplitview.util.ExportSheetSelection
import com.example.merchandisecontrolsplitview.util.buildDatabaseExportDisplayName
import com.example.merchandisecontrolsplitview.viewmodel.DatabaseHubTab
import com.example.merchandisecontrolsplitview.viewmodel.DatabaseViewModel
import com.example.merchandisecontrolsplitview.viewmodel.ScannedBarcodeLookupResult
import com.example.merchandisecontrolsplitview.viewmodel.UiState
import com.example.merchandisecontrolsplitview.viewmodel.StorefrontListFilter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.ScanOptions.ALL_CODE_TYPES
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

private val RootBottomClearance = 104.dp

private data class CatalogDialogTarget(
    val kind: CatalogEntityKind,
    val item: CatalogListItem
)

internal sealed interface ScannedBarcodeDestination {
    data class ExistingProduct(val product: Product) : ScannedBarcodeDestination
    data class NewProduct(val barcode: String) : ScannedBarcodeDestination
}

internal fun scannedBarcodeDestination(
    barcode: String,
    existingProduct: Product?
): ScannedBarcodeDestination = existingProduct
    ?.let { ScannedBarcodeDestination.ExistingProduct(it) }
    ?: ScannedBarcodeDestination.NewProduct(barcode)

private sealed interface CatalogNameRequest {
    val kind: CatalogEntityKind
    val initialName: String

    data class Create(
        override val kind: CatalogEntityKind,
        override val initialName: String = ""
    ) : CatalogNameRequest

    data class Rename(
        val target: CatalogDialogTarget
    ) : CatalogNameRequest {
        override val kind: CatalogEntityKind = target.kind
        override val initialName: String = target.item.name
    }

    data class CreateReplacement(
        val target: CatalogDialogTarget,
        override val initialName: String = ""
    ) : CatalogNameRequest {
        override val kind: CatalogEntityKind = target.kind
    }
}

@Composable
fun DatabaseScreen(
    contentPadding: PaddingValues = PaddingValues(),
    viewModel: DatabaseViewModel
) {
    val spacing = androidx.compose.material3.MaterialTheme.appSpacing
    val uiState by viewModel.uiState.collectAsState()
    val lastProductSaveCloudConfirmed by viewModel.lastProductSaveCloudConfirmed.collectAsState()
    val exportUiState by viewModel.exportUiState.collectAsState()
    val filter = viewModel.visibleFilter(viewModel.catalogInput.collectAsState().value)
    val appliedProductFilter = viewModel.visibleFilter(viewModel.appliedInput.collectAsState().value)
    val selectedHubTab by viewModel.selectedHubTab.collectAsState()
    val supplierCatalogQuery by viewModel.supplierCatalogQuery.collectAsState()
    val categoryCatalogQuery by viewModel.categoryCatalogQuery.collectAsState()
    val productDetailsOverrides by viewModel.productDetailsOverrides.collectAsState()
    val productImageStates by viewModel.productImageStates.collectAsState()
    val storefrontSummaries by viewModel.storefrontSummaries.collectAsState()
    val storefrontFilter by viewModel.storefrontListFilter.collectAsState()
    val storefrontFilterLoading by viewModel.storefrontFilterLoading.collectAsState()
    val storefrontImportSummary by viewModel.storefrontImportSummary.collectAsState()
    val productEditorTarget by viewModel.productEditorTarget.collectAsState()
    val productEditorSessionId by viewModel.productEditorSessionId.collectAsState()
    val persistedConflictReview by viewModel.persistedCatalogConflictReview.collectAsState()
    val products = viewModel.pager.collectAsLazyPagingItems()
    val productListState = key(appliedProductFilter.orEmpty()) { rememberLazyListState() }
    // A replacement PagingData can temporarily contain fewer rows than the
    // viewport. Keep only the stable identity and pixel offset behind the
    // modal editor. Do not retain product data or override user scrolling.
    LaunchedEffect(productListState, storefrontFilter, productEditorSessionId, productEditorTarget?.id) {
        if (productEditorTarget == null) return@LaunchedEffect
        val initial = productListState.firstVisibleItemIndex
        val anchor = products.itemSnapshotList.getOrNull(initial)?.product?.id ?: return@LaunchedEffect
        val offset = productListState.firstVisibleItemScrollOffset
        snapshotFlow { products.itemSnapshotList }.collect { snapshot ->
            val index = snapshot.items.indexOfFirst { it.product.id == anchor }
            if (index >= 0) {
                val position = index + snapshot.placeholdersBefore
                if (position != productListState.firstVisibleItemIndex ||
                    offset != productListState.firstVisibleItemScrollOffset) {
                    productListState.scrollToItem(position, offset)
                }
            }
        }
    }
    if (selectedHubTab == DatabaseHubTab.PRODUCTS) {
        val nearby by remember(productListState, products) {
            derivedStateOf {
                val rows = products.itemSnapshotList.items
                val visible = productListState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long }.toSet()
                val start = rows.indexOfFirst { it.product.id in visible }.coerceAtLeast(0)
                val end = rows.indexOfLast { it.product.id in visible }.coerceAtLeast(start)
                // Gruppi di dieci evitano di sostituire la richiesta a ogni riga.
                rows.subList(((start / 10 - 1) * 10).coerceAtLeast(0), minOf(rows.size, (end / 10 + 2) * 10))
                    .toList()
            }
        }
        val visibleStorefrontProducts = nearby.map { details ->
            (productDetailsOverrides[details.product.id] ?: details).productWithCurrentPrices()
        }
        LaunchedEffect(visibleStorefrontProducts.map { Triple(it.id, it.productName, it.retailPrice) }) {
            viewModel.loadStorefrontSummaries(visibleStorefrontProducts)
        }
    }
    val supplierListState = key(supplierCatalogQuery) { rememberLazyListState() }
    val categoryListState = key(categoryCatalogQuery) { rememberLazyListState() }
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val scanPromptText = stringResource(R.string.scan_prompt)

    var itemToDelete by remember { mutableStateOf<Product?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var requestedExportSelection by remember { mutableStateOf(ExportSheetSelection.full()) }
    var exportLoadingTimedOut by remember { mutableStateOf(false) }
    var uiLoadingTimedOut by remember { mutableStateOf(false) }
    var showHistoryFor by remember { mutableStateOf<Product?>(null) }
    var imagePreviewProduct by remember { mutableStateOf<Product?>(null) }

    var catalogActionTarget by remember { mutableStateOf<CatalogDialogTarget?>(null) }
    var catalogNameRequest by remember { mutableStateOf<CatalogNameRequest?>(null) }
    var catalogSimpleDeleteTarget by remember { mutableStateOf<CatalogDialogTarget?>(null) }
    var catalogGuidedDeleteTarget by remember { mutableStateOf<CatalogDialogTarget?>(null) }
    var catalogReplacementTarget by remember { mutableStateOf<CatalogDialogTarget?>(null) }
    var catalogClearAssignmentsTarget by remember { mutableStateOf<CatalogDialogTarget?>(null) }

    val supplierOptions = if (productEditorTarget != null || catalogReplacementTarget?.kind == CatalogEntityKind.SUPPLIER)
        viewModel.suppliers.collectAsState().value else emptyList()
    val categoryOptions = if (productEditorTarget != null || catalogReplacementTarget?.kind == CatalogEntityKind.CATEGORY)
        viewModel.categories.collectAsState().value else emptyList()

    fun openNewProductEditor(barcode: String = "") {
        viewModel.openProductEditor(Product(
            id = 0L,
            barcode = barcode,
            productName = ""
        ))
    }

    fun openScannedProduct(code: String, product: Product?) {
        when (val target = scannedBarcodeDestination(code, product)) {
            is ScannedBarcodeDestination.NewProduct -> openNewProductEditor(target.barcode)
            is ScannedBarcodeDestination.ExistingProduct -> viewModel.openProductEditor(target.product)
        }
    }

    fun openCatalogCreate(kind: CatalogEntityKind, initialName: String = "") {
        catalogNameRequest = CatalogNameRequest.Create(kind = kind, initialName = initialName)
    }

    fun openCatalogDelete(target: CatalogDialogTarget) {
        if (target.item.productCount == 0) {
            catalogSimpleDeleteTarget = target
        } else {
            catalogGuidedDeleteTarget = target
        }
    }

    val uploadLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            try {
                context.contentResolver.takePersistableUriPermission(it, flags)
            } catch (_: SecurityException) {
            }
            viewModel.startSmartImport(context, it)
        }
    }

    val isUiLoading = uiState is UiState.Loading
    val showExportLoadingDialog = exportUiState.inProgress && !exportLoadingTimedOut
    val showUiLoadingDialog = isUiLoading && !uiLoadingTimedOut
    val isLoading = showExportLoadingDialog || showUiLoadingDialog

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        onResult = { uri: Uri? ->
            uri?.let { viewModel.exportDatabase(context, it, requestedExportSelection) }
        }
    )

    val scannerLookupFailedMessage = stringResource(R.string.scanner_product_lookup_failed)
    val verificationRequired = stringResource(R.string.catalog_verification_required)
    val offlineMiss = stringResource(R.string.catalog_missing_offline)
    val addProduct = stringResource(R.string.add_product)
    var pendingScan by remember(viewModel) { mutableStateOf<PendingScan?>(null) }
    pendingScan?.let { pending ->
        CatalogScanDialog(pending, viewModel, { pendingScan = null }) { code ->
            scope.launch {
                // Il catalogo potrebbe essersi aggiornato mentre il server rispondeva.
                when (val fresh = viewModel.lookupScannedBarcode(code, pending.ticket)) {
                    is ScannedBarcodeLookupResult.Resolved -> openScannedProduct(code, fresh.destination)
                    is ScannedBarcodeLookupResult.VerifyOnline ->
                        if (fresh.owner == pending.owner && viewModel.canCreateAfterRemoteMiss(pending.ticket))
                            openScannedProduct(code, null)
                    else -> Unit
                }
            }
        }
    }
    var cameraTicket by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val ticket = viewModel.consumeCamera(cameraTicket)
        cameraTicket = null
        val code = result?.contents ?: return@rememberLauncherForActivityResult
        if (ticket == null || !viewModel.scanIsCurrent(ticket)) return@rememberLauncherForActivityResult
        scope.launch {
            when (val lookup = viewModel.lookupScannedBarcode(code, ticket)) {
                is ScannedBarcodeLookupResult.Resolved -> openScannedProduct(code, lookup.destination)
                ScannedBarcodeLookupResult.AbsentOffline -> {
                    val choice = snackbarHostState.showSnackbar(offlineMiss, actionLabel = addProduct,
                        withDismissAction = true, duration = SnackbarDuration.Long)
                    if (choice == SnackbarResult.ActionPerformed && viewModel.canCreateAfterOfflineMiss(ticket)) {
                        when (val confirmed = viewModel.lookupScannedBarcode(code, ticket)) {
                            is ScannedBarcodeLookupResult.Resolved -> openScannedProduct(code, confirmed.destination)
                            ScannedBarcodeLookupResult.AbsentOffline -> openScannedProduct(code, null)
                            ScannedBarcodeLookupResult.StaleScope -> Unit
                            else -> snackbarHostState.showSnackbar(verificationRequired)
                        }
                    }
                }
                is ScannedBarcodeLookupResult.VerifyOnline -> {
                    viewModel.resumeCatalog(code, null, exact = true)
                    pendingScan = PendingScan(code, ticket, lookup.owner)
                }
                ScannedBarcodeLookupResult.VerificationRequired -> {
                    viewModel.resumeCatalog(code, null, exact = true)
                    snackbarHostState.showSnackbar(verificationRequired)
                }
                ScannedBarcodeLookupResult.Failed -> snackbarHostState.showSnackbar(
                    message = scannerLookupFailedMessage, withDismissAction = true, duration = SnackbarDuration.Short)
                ScannedBarcodeLookupResult.StaleScope -> Unit
            }
        }
    }

    LaunchedEffect(uiState) {
        when (val state = uiState) {
            is UiState.Success -> {
                snackbarHostState.showSnackbar(
                    message = state.message,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short
                )
                viewModel.consumeUiState()
            }

            is UiState.Error -> {
                snackbarHostState.showSnackbar(
                    message = state.message,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short
                )
                viewModel.consumeUiState()
            }

            is UiState.Idle, is UiState.Loading -> Unit
        }
    }

    val cloudConfirmedMessage=stringResource(R.string.product_save_cloud_confirmed)
    LaunchedEffect(lastProductSaveCloudConfirmed) {
        if(lastProductSaveCloudConfirmed==true) snackbarHostState.showSnackbar(
            message=cloudConfirmedMessage,withDismissAction=true,duration=SnackbarDuration.Short)
    }

    val storefrontImportVerifyLabel = stringResource(R.string.storefront_import_verify)
    val storefrontImportMessage = storefrontImportSummary?.let { summary ->
        stringResource(
            R.string.storefront_import_summary,
            summary.internalProductsUpdated,
            summary.publicProductsNowDifferent
        )
    }
    LaunchedEffect(storefrontImportSummary, storefrontImportMessage) {
        if (storefrontImportSummary == null) return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = storefrontImportMessage ?: return@LaunchedEffect,
            actionLabel = storefrontImportVerifyLabel,
            withDismissAction = true,
            duration = SnackbarDuration.Long
        )
        if (result == SnackbarResult.ActionPerformed) {
            viewModel.setStorefrontListFilter(StorefrontListFilter.NEEDS_UPDATE)
        }
        viewModel.consumeStorefrontImportSummary()
    }

    LaunchedEffect(exportUiState.inProgress) {
        if (!exportUiState.inProgress) {
            exportLoadingTimedOut = false
        }
    }

    LaunchedEffect(isUiLoading) {
        if (!isUiLoading) {
            uiLoadingTimedOut = false
        }
    }

    LaunchedEffect(catalogReplacementTarget?.kind) {
        when (catalogReplacementTarget?.kind) {
            CatalogEntityKind.SUPPLIER -> viewModel.onSupplierSearchQueryChanged("")
            CatalogEntityKind.CATEGORY -> viewModel.onCategorySearchQueryChanged("")
            null -> Unit
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .statusBarsPadding()
                .blur(if (isLoading) 10.dp else 0.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                DatabaseRootHeader(
                    selectedTab = selectedHubTab,
                    onTabSelected = viewModel::selectHubTab,
                    onImportClick = {
                        uploadLauncher.launch(
                            arrayOf(
                                "application/vnd.ms-excel",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                            )
                        )
                    },
                    onExportClick = { showExportDialog = true },
                    exportEnabled = !exportUiState.inProgress,
                    modifier = Modifier.padding(
                        start = spacing.xl,
                        top = spacing.lg,
                        end = spacing.xl,
                        bottom = spacing.xs
                    )
                )

                DatabaseSearchField(
                    value = when (selectedHubTab) {
                        DatabaseHubTab.PRODUCTS -> filter.orEmpty()
                        DatabaseHubTab.SUPPLIERS -> supplierCatalogQuery
                        DatabaseHubTab.CATEGORIES -> categoryCatalogQuery
                    },
                    placeholder = stringResource(
                        when (selectedHubTab) {
                            DatabaseHubTab.PRODUCTS -> R.string.database_products_search_hint
                            DatabaseHubTab.SUPPLIERS -> R.string.database_suppliers_search_hint
                            DatabaseHubTab.CATEGORIES -> R.string.database_categories_search_hint
                        }
                    ),
                    onValueChange = { query ->
                        when (selectedHubTab) {
                            DatabaseHubTab.PRODUCTS -> viewModel.setFilter(query)
                            DatabaseHubTab.SUPPLIERS -> viewModel.onCatalogQueryChanged(
                                CatalogEntityKind.SUPPLIER,
                                query
                            )
                            DatabaseHubTab.CATEGORIES -> viewModel.onCatalogQueryChanged(
                                CatalogEntityKind.CATEGORY,
                                query
                            )
                        }
                    },
                    onClear = {
                        when (selectedHubTab) {
                            DatabaseHubTab.PRODUCTS -> viewModel.setFilter("")
                            DatabaseHubTab.SUPPLIERS -> viewModel.onCatalogQueryChanged(
                                CatalogEntityKind.SUPPLIER,
                                ""
                            )
                            DatabaseHubTab.CATEGORIES -> viewModel.onCatalogQueryChanged(
                                CatalogEntityKind.CATEGORY,
                                ""
                            )
                        }
                    },
                    modifier = Modifier.padding(
                        start = spacing.xl,
                        end = spacing.xl,
                        bottom = spacing.xs
                    )
                )

                when (selectedHubTab) {
                    DatabaseHubTab.PRODUCTS -> {
                        DatabaseProductListSection(
                            filter = filter.orEmpty(),
                            appliedFilterForObservation = appliedProductFilter,
                            products = products,
                            productDetailsOverrides = productDetailsOverrides,
                            observePriceSummary = viewModel::observePriceSummaryForProduct,
                            productImageStates = productImageStates,
                            storefrontSummaries = storefrontSummaries,
                            storefrontFilter = storefrontFilter,
                            onStorefrontFilterChange = viewModel::setStorefrontListFilter,
                            storefrontFilterLoading = storefrontFilterLoading,
                            listState = productListState,
                            onProductImageVisibilityChanged = { product, visible ->
                                viewModel.setProductImageVisible(
                                    productId = product.id,
                                    expectedVersionId = product.primaryImageVersionId,
                                    visible = visible
                                )
                            },
                            onProductClick = { product ->
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    viewModel.openListedProductEditor(product)
                                }
                            },
                            onProductImageClick = { product ->
                                imagePreviewProduct = product
                                viewModel.loadProductImageProgressively(
                                    productId = product.id,
                                    expectedVersionId = product.primaryImageVersionId
                                )
                            },
                            onRetry = products::retry,
                            onDeleteRequest = {
                                itemToDelete = it
                                showDeleteDialog = true
                            },
                            onShowHistory = { showHistoryFor = it },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    DatabaseHubTab.SUPPLIERS -> {
                        DatabaseCatalogListSection(
                            kind = CatalogEntityKind.SUPPLIER,
                            sectionState = viewModel.supplierCatalogSection.collectAsState().value,
                            listState = supplierListState,
                            onItemClick = {
                                catalogActionTarget = CatalogDialogTarget(
                                    kind = CatalogEntityKind.SUPPLIER,
                                    item = it
                                )
                            },
                            onRetry = { viewModel.retryCatalogSection(CatalogEntityKind.SUPPLIER) },
                            onQuickCreate = { initialName ->
                                openCatalogCreate(CatalogEntityKind.SUPPLIER, initialName)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    DatabaseHubTab.CATEGORIES -> {
                        DatabaseCatalogListSection(
                            kind = CatalogEntityKind.CATEGORY,
                            sectionState = viewModel.categoryCatalogSection.collectAsState().value,
                            listState = categoryListState,
                            onItemClick = {
                                catalogActionTarget = CatalogDialogTarget(
                                    kind = CatalogEntityKind.CATEGORY,
                                    item = it
                                )
                            },
                            onRetry = { viewModel.retryCatalogSection(CatalogEntityKind.CATEGORY) },
                            onQuickCreate = { initialName ->
                                openCatalogCreate(CatalogEntityKind.CATEGORY, initialName)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            DatabaseHubFab(
                selectedTab = selectedHubTab,
                onScan = {
                    val options = ScanOptions().apply {
                        setDesiredBarcodeFormats(ALL_CODE_TYPES)
                        setCaptureActivity(PortraitCaptureActivity::class.java)
                        addExtra(PortraitCaptureActivity.EXTRA_DATABASE_EAN13_FALLBACK, true)
                        setOrientationLocked(true)
                        setBeepEnabled(true)
                        setPrompt(scanPromptText)
                    }
                    cameraTicket = viewModel.beginScan().cameraId
                    scanLauncher.launch(options)
                },
                onAddProduct = { openNewProductEditor() },
                onAddCatalog = { kind -> openCatalogCreate(kind) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = 24.dp,
                        bottom = 16.dp
                    )
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = RootBottomClearance + 64.dp
                )
        )
    }

    when {
        showExportLoadingDialog -> {
            LoadingDialog(
                message = exportUiState.message,
                progress = exportUiState.progress,
                onSafetyTimeout = { exportLoadingTimedOut = true }
            )
        }

        showUiLoadingDialog -> {
            LoadingDialog(
                loading = uiState as UiState.Loading,
                onSafetyTimeout = {
                    uiLoadingTimedOut = true
                    viewModel.consumeUiState()
                }
            )
        }
    }

    if (showExportDialog) {
        DatabaseExportDialog(
            selection = requestedExportSelection,
            exportInProgress = exportUiState.inProgress,
            onSelectionChange = { requestedExportSelection = it },
            onConfirm = {
                showExportDialog = false
                exportLauncher.launch(buildDatabaseExportDisplayName(requestedExportSelection))
            },
            onDismiss = { showExportDialog = false }
        )
    }

    if (productEditorTarget != null) {
        val editorProduct = productEditorTarget!!
        val isNewProduct = editorProduct.id == 0L
        EditProductDialog(
            product = editorProduct,
            sessionId = productEditorSessionId,
            viewModel = viewModel,
            enablePriceHistory = !isNewProduct,
            onDismiss = viewModel::dismissProductEditor,
            onSave = viewModel::saveProductFromEditor
        )
    }

    persistedConflictReview?.let { review ->
        PersistedCatalogConflictReview(
            context = review.context, loading = review.loading, resolving = review.resolving,
            resolved = review.resolved, requiresRefresh = review.requiresRefresh, message = review.message,
            suppliers = supplierOptions, categories = categoryOptions,
            onRefresh = viewModel::refreshPersistedCatalogConflict,
            onResolve = viewModel::resolvePersistedCatalogConflict,
            onDismiss = viewModel::dismissPersistedCatalogConflict
        )
    }

    imagePreviewProduct?.let { previewProduct ->
        val mainState = productImageStates[
            com.example.merchandisecontrolsplitview.viewmodel.ProductImageUiKey(
                previewProduct.id,
                com.example.merchandisecontrolsplitview.productimage.ProductImageVariant.MAIN
            )
        ]
        val thumbState = productImageStates[
            com.example.merchandisecontrolsplitview.viewmodel.ProductImageUiKey(
                previewProduct.id,
                com.example.merchandisecontrolsplitview.productimage.ProductImageVariant.THUMB
            )
        ]
        ProductImageFullscreenDialog(
            state = productImagePreviewState(mainState, thumbState),
            contentDescription = stringResource(R.string.product_image_main),
            onDismiss = { imagePreviewProduct = null },
            onRetry = {
                viewModel.loadProductImageProgressively(
                    productId = previewProduct.id,
                    expectedVersionId = previewProduct.primaryImageVersionId,
                    force = true
                )
            }
        )
    }

    if (showDeleteDialog && itemToDelete != null) {
        val productToDelete = itemToDelete!!
        DeleteProductConfirmationDialog(
            product = productToDelete,
            onConfirm = {
                viewModel.deleteProduct(productToDelete)
                showDeleteDialog = false
                itemToDelete = null
            },
            onDismiss = {
                showDeleteDialog = false
                itemToDelete = null
            }
        )
    }

    catalogActionTarget?.let { target ->
        CatalogActionBottomSheet(
            kind = target.kind,
            item = target.item,
            onRename = {
                catalogActionTarget = null
                catalogNameRequest = CatalogNameRequest.Rename(target)
            },
            onDelete = {
                catalogActionTarget = null
                openCatalogDelete(target)
            },
            onDismiss = { catalogActionTarget = null }
        )
    }

    catalogNameRequest?.let { request ->
        CatalogNameDialog(
            title = when (request) {
                is CatalogNameRequest.Create -> stringResource(
                    R.string.database_catalog_create_title,
                    catalogEntityLabel(request.kind)
                )

                is CatalogNameRequest.Rename -> stringResource(
                    R.string.database_catalog_rename_title,
                    catalogEntityLabel(request.kind)
                )

                is CatalogNameRequest.CreateReplacement -> stringResource(
                    R.string.database_catalog_create_replacement_title,
                    catalogEntityLabel(request.kind)
                )
            },
            fieldLabel = stringResource(
                R.string.database_catalog_name_field_label,
                catalogEntityLabel(request.kind)
            ),
            confirmLabel = stringResource(
                when (request) {
                    is CatalogNameRequest.Rename -> R.string.save
                    is CatalogNameRequest.Create,
                    is CatalogNameRequest.CreateReplacement -> R.string.add
                }
            ),
            initialValue = request.initialName,
            supportingText = (request as? CatalogNameRequest.CreateReplacement)?.let {
                stringResource(
                    R.string.database_catalog_create_replacement_body,
                    catalogEntityLabel(it.kind),
                    it.target.item.name
                )
            },
            onConfirm = { enteredName ->
                scope.launch {
                    val success = when (request) {
                        is CatalogNameRequest.Create -> {
                            viewModel.createCatalogEntry(request.kind, enteredName) != null
                        }

                        is CatalogNameRequest.Rename -> {
                            viewModel.renameCatalogEntry(
                                kind = request.kind,
                                id = request.target.item.id,
                                newName = enteredName
                            ) != null
                        }

                        is CatalogNameRequest.CreateReplacement -> {
                            viewModel.deleteCatalogEntry(
                                kind = request.kind,
                                id = request.target.item.id,
                                strategy = CatalogDeleteStrategy.CreateNewAndReplace(enteredName)
                            ) != null
                        }
                    }

                    if (success) {
                        catalogNameRequest = null
                        catalogGuidedDeleteTarget = null
                        catalogReplacementTarget = null
                        catalogClearAssignmentsTarget = null
                    }
                }
            },
            onDismiss = { catalogNameRequest = null }
        )
    }

    catalogSimpleDeleteTarget?.let { target ->
        CatalogDeleteConfirmationDialog(
            kind = target.kind,
            item = target.item,
            onConfirm = {
                scope.launch {
                    val success = viewModel.deleteCatalogEntry(
                        kind = target.kind,
                        id = target.item.id,
                        strategy = CatalogDeleteStrategy.DeleteIfUnused
                    ) != null
                    if (success) {
                        catalogSimpleDeleteTarget = null
                    }
                }
            },
            onDismiss = { catalogSimpleDeleteTarget = null }
        )
    }

    catalogGuidedDeleteTarget?.let { target ->
        CatalogDeleteStrategyDialog(
            kind = target.kind,
            item = target.item,
            onReplaceWithExisting = {
                catalogGuidedDeleteTarget = null
                catalogReplacementTarget = target
            },
            onCreateReplacement = {
                catalogGuidedDeleteTarget = null
                catalogNameRequest = CatalogNameRequest.CreateReplacement(target)
            },
            onClearAssignments = {
                catalogGuidedDeleteTarget = null
                catalogClearAssignmentsTarget = target
            },
            onDismiss = { catalogGuidedDeleteTarget = null }
        )
    }

    catalogClearAssignmentsTarget?.let { target ->
        CatalogClearAssignmentsConfirmationDialog(
            kind = target.kind,
            item = target.item,
            onConfirm = {
                scope.launch {
                    val success = viewModel.deleteCatalogEntry(
                        kind = target.kind,
                        id = target.item.id,
                        strategy = CatalogDeleteStrategy.ClearAssignments
                    ) != null
                    if (success) {
                        catalogClearAssignmentsTarget = null
                    }
                }
            },
            onDismiss = { catalogClearAssignmentsTarget = null }
        )
    }

    catalogReplacementTarget?.let { target ->
        val options = when (target.kind) {
            CatalogEntityKind.SUPPLIER -> supplierOptions.map {
                CatalogPickerOption(id = it.id, name = it.name)
            }

            CatalogEntityKind.CATEGORY -> categoryOptions.map {
                CatalogPickerOption(id = it.id, name = it.name)
            }
        }.filter { it.id != target.item.id }

        CatalogReplacementPickerDialog(
            kind = target.kind,
            options = options,
            onSelect = { option ->
                scope.launch {
                    val success = viewModel.deleteCatalogEntry(
                        kind = target.kind,
                        id = target.item.id,
                        strategy = CatalogDeleteStrategy.ReplaceWithExisting(option.id)
                    ) != null
                    if (success) {
                        catalogReplacementTarget = null
                    }
                }
            },
            onDismiss = { catalogReplacementTarget = null },
            onCreateNew = { initialName ->
                catalogReplacementTarget = null
                catalogNameRequest = CatalogNameRequest.CreateReplacement(
                    target = target,
                    initialName = initialName
                )
            }
        )
    }

    showHistoryFor?.let { product ->
        PriceHistoryBottomSheetHost(
            product = product,
            viewModel = viewModel,
            onDismiss = { showHistoryFor = null }
        )
    }
}

@Composable
private fun catalogEntityLabel(kind: CatalogEntityKind): String = stringResource(
    when (kind) {
        CatalogEntityKind.SUPPLIER -> R.string.database_catalog_entity_supplier
        CatalogEntityKind.CATEGORY -> R.string.database_catalog_entity_category
    }
)

@Composable
private fun PriceHistoryBottomSheetHost(
    product: Product,
    viewModel: DatabaseViewModel,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var sheetProduct by remember(product.id) { mutableStateOf(product) }
    val (purchase, retail) = rememberPriceSeries(viewModel, product.id, true)

    key(product.id) {
        PriceHistoryBottomSheet(
            product = sheetProduct,
            purchase = purchase,
            retail = retail,
            onDismiss = onDismiss,
            onUpdateCurrentPrice = { type, price ->
                scope.launch {
                    viewModel.updateCurrentPriceFromHistory(
                        productId = sheetProduct.id,
                        type = type,
                        price = price
                    )?.let { updated ->
                        sheetProduct = updated
                    }
                }
            }
        )
    }
}
