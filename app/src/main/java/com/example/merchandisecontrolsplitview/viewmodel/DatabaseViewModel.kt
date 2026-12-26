package com.example.merchandisecontrolsplitview.viewmodel

import com.example.merchandisecontrolsplitview.ui.MobileSyncInteractionTestHooks
import com.example.merchandisecontrolsplitview.ui.MobileSyncInteractionTestHooks.Event
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.*
import com.example.merchandisecontrolsplitview.data.*
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import com.example.merchandisecontrolsplitview.R
import com.example.merchandisecontrolsplitview.util.DatabaseExportSheet
import com.example.merchandisecontrolsplitview.util.ExportSheetSelection
import com.example.merchandisecontrolsplitview.util.ImportAnalyzer
import com.example.merchandisecontrolsplitview.util.ImportDatasetFingerprint
import com.example.merchandisecontrolsplitview.util.SmartImportWorkbookOutcome
import com.example.merchandisecontrolsplitview.util.analyzeSmartImportWorkbook
import com.example.merchandisecontrolsplitview.util.analyzeFullDbImportStreaming
import com.example.merchandisecontrolsplitview.util.buildDatabaseSnapshotFingerprint
import com.example.merchandisecontrolsplitview.util.buildDatabaseExportSchema
import com.example.merchandisecontrolsplitview.util.readAndAnalyzeExcel
import com.example.merchandisecontrolsplitview.util.resolveExcelFileErrorMessage
import com.example.merchandisecontrolsplitview.util.CatalogTextValidationException
import com.example.merchandisecontrolsplitview.util.catalogTextErrorMessage
import com.example.merchandisecontrolsplitview.util.writeDatabaseExportStreaming
import java.io.IOException
import com.example.merchandisecontrolsplitview.data.InventoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.util.Log
import com.example.merchandisecontrolsplitview.BuildConfig
import com.example.merchandisecontrolsplitview.MerchandiseControlApplication
import com.example.merchandisecontrolsplitview.productimage.ProductImageBatchItem
import com.example.merchandisecontrolsplitview.productimage.ProductImageException
import com.example.merchandisecontrolsplitview.productimage.ProductImageLoadRequest
import com.example.merchandisecontrolsplitview.productimage.ProductImageLoadResult
import com.example.merchandisecontrolsplitview.productimage.ProductImageLoadSource
import com.example.merchandisecontrolsplitview.productimage.ProductImageMutationPhase
import com.example.merchandisecontrolsplitview.productimage.ProductImageProcessor
import com.example.merchandisecontrolsplitview.productimage.PreparedProductImage
import com.example.merchandisecontrolsplitview.productimage.PendingStagedProductImageStore
import com.example.merchandisecontrolsplitview.productimage.ProductImageService
import com.example.merchandisecontrolsplitview.productimage.ProductImageVariant
import com.example.merchandisecontrolsplitview.productimage.StorefrontPublicImageVariant
import com.example.merchandisecontrolsplitview.productimage.SharedPreferencesPendingStagedProductImageStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.example.merchandisecontrolsplitview.ui.navigation.ImportNavOrigin
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

sealed class UiState {
    data object Idle : UiState()
    data class Loading(val message: String? = null, val progress: Int? = null) : UiState()
    data class Success(val message: String) : UiState()
    data class Error(val message: String) : UiState()
}

sealed interface ProductEditorSaveResult {
    data class Saved(val productId: Long? = null) : ProductEditorSaveResult
    data class Failed(val message: String) : ProductEditorSaveResult
}

sealed interface ProductEditorOperationState {
    data object Idle : ProductEditorOperationState
    data object Saving : ProductEditorOperationState
    data object Saved : ProductEditorOperationState
    data class Failed(val message: String, val requiresReview: Boolean = false) : ProductEditorOperationState
}

/** Raw form values only. One in-memory entry, never a saved write or a new baseline. */
internal data class ProductFormInput(
    val barcode: String, val name: String, val secondName: String, val item: String,
    val purchase: String, val retail: String, val quantity: String,
    val supplier: Long?, val category: Long?, val showSecond: Boolean, val showItem: Boolean
)

internal class ProductFormMemory {
    private data class Entry(val key: LocalBusinessPresentationKey, val product: Product, val input: ProductFormInput)
    private var entry: Entry? = null

    fun clear() { entry = null }

    fun record(key: LocalBusinessPresentationKey, product: Product, input: ProductFormInput) {
        if (product.id > 0) entry = Entry(key, product, input)
    }

    fun restore(key: LocalBusinessPresentationKey, product: Product): ProductFormInput? =
        entry?.takeIf { it.key == key && it.product == product }?.input

    // A provisional selection has no qualified key. Only the original
    // presentation can use the entry before a replacement is confirmed.
    fun admit(key: LocalBusinessPresentationKey) {
        if (entry?.key != key) clear()
    }
}

internal data class DraftProductConflictReviewState(
    val sessionId: Long,
    val baseline: Product,
    val desired: Product,
    val current: Product? = null,
    val missingTarget: Boolean = false,
    val conflictingFields: Set<String> = emptySet(),
    val loading: Boolean = false,
    val message: String? = null
)

internal data class PersistedCatalogConflictReviewState(
    val target: PersistedCatalogConflictTarget,
    val context: PersistedCatalogConflictContext? = null,
    val loading: Boolean = false,
    val resolving: Boolean = false,
    val resolved: Boolean = false,
    val requiresRefresh: Boolean = false,
    val message: String? = null
)

sealed interface StagedProductImageState {
    data object Empty : StagedProductImageState
    data object Preparing : StagedProductImageState
    data class Ready(
        val fileUri: Uri,
        val previewBytes: ByteArray
    ) : StagedProductImageState
    data class Failed(val message: String) : StagedProductImageState
}

sealed interface ScannedBarcodeLookupResult {
    data class Resolved(val destination: Product) : ScannedBarcodeLookupResult
    data object AbsentOffline : ScannedBarcodeLookupResult
    class VerifyOnline internal constructor(
        internal val owner: com.example.merchandisecontrolsplitview.pos.PosScope
    ) : ScannedBarcodeLookupResult
    data object VerificationRequired : ScannedBarcodeLookupResult
    data object StaleScope : ScannedBarcodeLookupResult
    data object Failed : ScannedBarcodeLookupResult
}

sealed interface ImportFlowState {
    data object Idle : ImportFlowState
    data object PreviewLoading : ImportFlowState
    data class PreviewReady(val previewId: Long) : ImportFlowState
    data class Applying(val previewId: Long) : ImportFlowState
    data class Success(val previewId: Long) : ImportFlowState
    data class Error(
        val previewId: Long?,
        val message: String,
        val occurredDuringApply: Boolean
    ) : ImportFlowState
    data class Cancelled(val previewId: Long?) : ImportFlowState
}

data class ExportUiState(
    val inProgress: Boolean = false,
    val message: String? = null,
    val progress: Int? = null
)

data class ProductImageUiKey(
    val productId: Long,
    val variant: ProductImageVariant
)

enum class ProductImageUiStatus {
    ABSENT,
    LOADING,
    READY,
    UPLOADING,
    REMOVING,
    ERROR
}

data class ProductImageUiState(
    val status: ProductImageUiStatus,
    val bytes: ByteArray? = null,
    /** Preview JPEG bounded prodotta dalla stessa pipeline dell'upload, mai riferimento remoto. */
    val pendingPreviewBytes: ByteArray? = null,
    val versionId: String? = null,
    val source: ProductImageLoadSource? = null,
    val errorCode: String? = null,
    val mutationPhase: ProductImageMutationPhase? = null
)

enum class StorefrontListFilter {
    ALL,
    PUBLISHED,
    UNPUBLISHED,
    DRAFT,
    SCHEDULED,
    HIDDEN,
    NEEDS_UPDATE,
    CONFLICT
}

private fun StorefrontListFilter.toSummaryFilter(): StorefrontSummaryFilter? = when (this) {
    StorefrontListFilter.ALL, StorefrontListFilter.CONFLICT -> null
    StorefrontListFilter.PUBLISHED -> StorefrontSummaryFilter.PUBLISHED
    StorefrontListFilter.UNPUBLISHED -> StorefrontSummaryFilter.UNPUBLISHED
    StorefrontListFilter.DRAFT -> StorefrontSummaryFilter.DRAFT
    StorefrontListFilter.SCHEDULED -> StorefrontSummaryFilter.SCHEDULED
    StorefrontListFilter.HIDDEN -> StorefrontSummaryFilter.HIDDEN
    StorefrontListFilter.NEEDS_UPDATE -> StorefrontSummaryFilter.NEEDS_UPDATE
}

data class StorefrontPublicationSummary(
    val localProductId: Long,
    val syncedRemoteIdentity: Boolean,
    val status: StorefrontPublicationStatus = StorefrontPublicationStatus.UNPUBLISHED,
    val publicName: String? = null,
    val publicPrice: Long? = null,
    val storefrontCategoryId: String? = null,
    val publicImageId: String? = null,
    val version: Long? = null,
    val updatedAt: String? = null,
    val differsFromOperational: Boolean = false,
    val hasConflict: Boolean = false
)

data class StorefrontConflictState(
    val localDraft: StorefrontEditorDraft,
    val server: StorefrontPublication,
    val intendedOperation: StorefrontMutationOperation,
    val dirtyFields: Set<StorefrontDraftField>
)

data class StorefrontImportSummary(
    val internalProductsUpdated: Int,
    val publicProductsNowDifferent: Int
)

internal fun countStorefrontImportDifferences(
    updatedProducts: List<ProductUpdate>,
    remoteIds: Map<Long, String>,
    summariesByRemoteId: Map<String, StorefrontPublicationListSummary>
): Int = updatedProducts.count { update ->
    val remoteId = remoteIds[update.newProduct.id] ?: return@count false
    val summary = summariesByRemoteId[remoteId] ?: return@count false
    summary.publicationStatus != StorefrontPublicationStatus.UNPUBLISHED && (
        summary.publicName != update.newProduct.productName.orEmpty() ||
            update.newProduct.retailPrice?.takeIf {
                it.isFinite() && it >= 0.0 && it % 1.0 == 0.0
            }?.toLong() != summary.publicPrice
        )
}

data class StorefrontEditorUiState(
    val enabled: Boolean = false,
    val expanded: Boolean = false,
    val loading: Boolean = false,
    val remoteProductId: String? = null,
    val publication: StorefrontPublication? = null,
    val draft: StorefrontEditorDraft = StorefrontEditorDraft(),
    val baseDraft: StorefrontEditorDraft = StorefrontEditorDraft(),
    val dirtyFields: Set<StorefrontDraftField> = emptySet(),
    val categories: List<StorefrontCategory> = emptyList(),
    val pendingConnection: Boolean = false,
    val pendingOperation: StorefrontMutationOperation? = null,
    val pendingRecoveryRequired: Boolean = false,
    val serverVersionUnverified: Boolean = false,
    val busy: Boolean = false,
    val previewVisible: Boolean = false,
    val publicImageState: ProductImageUiState = ProductImageUiState(ProductImageUiStatus.ABSENT),
    val conflict: StorefrontConflictState? = null,
    val errorCode: String? = null
) {
    val canAuthor: Boolean get() = enabled && remoteProductId != null
}

private data class FullImportDbSnapshot(
    val products: List<Product>,
    val fingerprint: ImportDatasetFingerprint
)

private data class ExportProgressSnapshot(
    val message: String,
    val progress: Int
)

private class ExportProgressTracker(
    private val context: Context,
    selection: ExportSheetSelection
) {
    private val totalWeight = selection.selectedSheetsInOrder()
        .sumOf(DatabaseExportSheet::weight)
        .coerceAtLeast(1)
    private var completedWeight = 0f

    fun preparing(): ExportProgressSnapshot =
        ExportProgressSnapshot(
            message = context.getString(R.string.export_preparing),
            progress = 5
        )

    fun fetching(sheet: DatabaseExportSheet): ExportProgressSnapshot =
        ExportProgressSnapshot(
            message = context.getString(
                R.string.export_fetching_sheet,
                context.getString(sheet.labelRes)
            ),
            progress = progressFor(completedWeight)
        )

    fun fetched(sheet: DatabaseExportSheet): ExportProgressSnapshot =
        ExportProgressSnapshot(
            message = context.getString(
                R.string.export_writing_sheet,
                context.getString(sheet.labelRes)
            ),
            progress = progressFor(completedWeight + (sheet.weight * 0.4f))
        )

    fun sheetWritten(sheet: DatabaseExportSheet): ExportProgressSnapshot {
        completedWeight += sheet.weight.toFloat()
        return ExportProgressSnapshot(
            message = context.getString(
                R.string.export_writing_sheet,
                context.getString(sheet.labelRes)
            ),
            progress = progressFor(completedWeight)
        )
    }

    fun finishing(): ExportProgressSnapshot =
        ExportProgressSnapshot(
            message = context.getString(R.string.export_finishing),
            progress = 97
        )

    private fun progressFor(consumedWeight: Float): Int {
        val normalized = (consumedWeight / totalWeight).coerceIn(0f, 1f)
        return (5 + (normalized * 90f)).toInt().coerceIn(5, 95)
    }
}

private class FullImportAlreadyInProgressException : RuntimeException(null, null, false, false)

private const val PRODUCT_DETAILS_OVERRIDE_LIMIT = 100
private const val PRODUCT_SEARCH_DEBOUNCE_MS = 75L
private const val PRODUCT_IMAGE_VISIBLE_BATCH_WINDOW_MS = 16L
private val PRICE_HISTORY_MANUAL_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

private data class ProductImageOwnerShopScope(
    val accountId: String,
    val shopId: String?
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, FlowPreview::class)
class DatabaseViewModel(
    app: Application,
    private val repository: InventoryRepository,
    private val productImageService: ProductImageService =
        (app as MerchandiseControlApplication).productImageService,
    private val stagedImagePreparer: suspend (Context, Uri) -> PreparedProductImage =
        ProductImageProcessor()::prepare,
    private val stagedImageWriter: suspend (Context, ByteArray) -> Uri =
        ::writeStagedProductImage,
    private val pendingStagedImageStore: PendingStagedProductImageStore =
        SharedPreferencesPendingStagedProductImageStore(app),
    private val canStageProductImages: () -> Boolean =
        productImageService::canWriteNow,
    private val storefrontRemote: StorefrontAuthoringRemoteDataSource =
        (app as MerchandiseControlApplication).storefrontAuthoringRemoteDataSource,
    private val storefrontEnabled: Boolean = BuildConfig.STOREFRONT_AUTHORING_ENABLED,
    private val storefrontPendingStore: StorefrontPendingMutationStore = FileStorefrontPendingMutationStore(app),
    private val storefrontStorageDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val storefrontNetworkAvailable: () -> Boolean = {
        (app as MerchandiseControlApplication)
            .catalogSyncStateTracker.networkAvailable.value == true
    },
    private val storefrontScopeProvider: () -> Pair<String, String>? = {
        val application = app as MerchandiseControlApplication
        val auth = application.authManager.state.value
        val shop = application.shopContextRepository.state.value
        if (auth is AuthState.SignedIn &&
            shop.ownerUserId == auth.userId &&
            !shop.isLoading && shop.syncAllowed && shop.activeShopId != null
        ) {
            auth.userId to requireNotNull(shop.activeShopId)
        } else {
            null
        }
    }
) : AndroidViewModel(app) {
    private val localReadGate = LocalBusinessReadGate(app)
    private val importMutex = Mutex()
    private val exportMutex = Mutex()

    private val _uiState = MutableStateFlow<UiState>(UiState.Idle)
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()
    private val _importFlowState = MutableStateFlow<ImportFlowState>(ImportFlowState.Idle)
    val importFlowState: StateFlow<ImportFlowState> = _importFlowState.asStateFlow()
    private val _exportUiState = MutableStateFlow(ExportUiState())
    val exportUiState: StateFlow<ExportUiState> = _exportUiState.asStateFlow()
    private val _selectedHubTab = MutableStateFlow(DatabaseHubTab.PRODUCTS)
    val selectedHubTab: StateFlow<DatabaseHubTab> = _selectedHubTab.asStateFlow()
    private val _productEditorTarget = MutableStateFlow<Product?>(null)
    private var productEditorBaseline: Product? = null
    private val formMemory = ProductFormMemory()
    private var editorKey: LocalBusinessPresentationKey? = null

    private fun currentFormKey(session: Long, product: Product): LocalBusinessPresentationKey? {
        if (product.id <= 0L || _productEditorSessionId.value != session ||
            _productEditorTarget.value != product || productEditorBaseline != product ||
            _productEditorOperationState.value == ProductEditorOperationState.Saved) return null
        val gate = localReadGate.snapshot()
        return editorKey?.takeIf { gate.allowed && gate.writeStamp != null && gate.key == it }
    }

    internal fun formInput(session: Long, product: Product): ProductFormInput? =
        currentFormKey(session, product)?.let { formMemory.restore(it, product) }

    internal fun recordFormInput(session: Long, product: Product, input: ProductFormInput) {
        currentFormKey(session, product)?.let { formMemory.record(it, product, input) }
    }

    private val _draftProductConflictReview = MutableStateFlow<DraftProductConflictReviewState?>(null)
    internal val draftProductConflictReview = _draftProductConflictReview.asStateFlow()
    private var draftProductReviewJob: Job? = null
    private var draftProductReviewEpoch = 0L
    private val _productEditorRemoteChanged = MutableStateFlow(false)
    internal val productEditorRemoteChanged = _productEditorRemoteChanged.asStateFlow()
    val productEditorTarget: StateFlow<Product?> = _productEditorTarget.asStateFlow()
    private val _productEditorSessionId = MutableStateFlow(0L)
    val productEditorSessionId: StateFlow<Long> = _productEditorSessionId.asStateFlow()
    private val _productEditorOperationState =
        MutableStateFlow<ProductEditorOperationState>(ProductEditorOperationState.Idle)
    val productEditorOperationState: StateFlow<ProductEditorOperationState> =
        _productEditorOperationState.asStateFlow()
    private val _persistedCatalogConflictReview = MutableStateFlow<PersistedCatalogConflictReviewState?>(null)
    internal val persistedCatalogConflictReview: StateFlow<PersistedCatalogConflictReviewState?> =
        _persistedCatalogConflictReview.asStateFlow()
    private var persistedCatalogReviewJob: Job? = null
    private var persistedCatalogReviewScopeJob: Job? = null
    private var persistedCatalogReviewEpoch = 0L

    private val _stagedProductImageState =
        MutableStateFlow<StagedProductImageState>(StagedProductImageState.Empty)
    val stagedProductImageState: StateFlow<StagedProductImageState> =
        _stagedProductImageState.asStateFlow()

    fun consumeUiState() { _uiState.value = UiState.Idle }
    fun consumeStorefrontImportSummary() { _storefrontImportSummary.value = null }
    internal data class CatalogInput(
        val key: LocalBusinessPresentationKey?, val value: String?, val exact: Boolean = false
    ) {
        fun forScope(current: LocalBusinessPresentationKey?) = value.takeIf { current == key }
    }

    private val _filter = MutableStateFlow(CatalogInput(null, null))
    internal val catalogInput = _filter.asStateFlow()
    internal fun visibleFilter(input: CatalogInput): String? = input.forScope(localReadGate.snapshot().key)
    private val productDetailsOverrideMutex = Mutex()
    private val _productDetailsOverrides = MutableStateFlow<Map<Long, ProductWithDetails>>(emptyMap())
    val productDetailsOverrides: StateFlow<Map<Long, ProductWithDetails>> =
        _productDetailsOverrides.asStateFlow()
    private val lastSavedProductId=MutableStateFlow<Long?>(null)
    val lastProductSaveCloudConfirmed: StateFlow<Boolean?> = lastSavedProductId.flatMapLatest { id ->
        if(id==null) flowOf<Boolean?>(null) else repository.observeProductCloudConfirmed(id).map<Boolean,Boolean?> { it }
    }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(5_000L),null)

    private val appContext = getApplication<Application>().applicationContext

    private fun editorMessage(@StringRes id: Int): String {
        val configuration = Configuration(appContext.resources.configuration)
        appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("lang", null)?.let { language ->
                configuration.setLocale(Locale.forLanguageTag(language))
            }
        return appContext.createConfigurationContext(configuration).getString(id)
    }
    private val merchandiseApplication =
        getApplication<Application>() as MerchandiseControlApplication
    /** Freshness only: the repository still owns every read/write lease. */
    private data class LocalEditorAuthorityObservation(
        val identity: LocalAuthIdentity?, val identityCurrent: Boolean,
        val owner: String?, val shopId: String?, val stamp: Task126LocalPresentationStamp?, val admitted: Boolean
    )
    private var draftReviewAuthority: LocalEditorAuthorityObservation? = null
    private var persistedReviewAuthority: LocalEditorAuthorityObservation? = null
    private var productEditorLocalOwner: String? = null

    private fun localEditorAuthorityObservation(): LocalEditorAuthorityObservation {
        val manager = merchandiseApplication.authManager
        val identity = manager.localIdentity.value
        val identityCurrent = identity?.let(manager::isCurrentLocalIdentity) == true
        val shop = merchandiseApplication.shopContextRepository.state.value
        val tracker = merchandiseApplication.catalogSyncStateTracker
        val state = tracker.businessDataScopeState.value
        val owner = qualifiedLocalBusinessOwner(manager.state.value, identity, identityCurrent, shop, state)
        val admitted = state.allowsLocalOperations &&
            (state.status == com.example.merchandisecontrolsplitview.data.Task126BusinessDataScopeStatus.UNMANAGED_ALLOWED || owner != null)
        return LocalEditorAuthorityObservation(identity, identityCurrent, owner,
            shop.activeShopId, tracker.captureLocalPresentationStamp(state), admitted)
    }

    private fun observeLocalEditorAuthority() {
        viewModelScope.launch {
            var previous: LocalEditorAuthorityObservation? = null
            combine(merchandiseApplication.authManager.state, merchandiseApplication.authManager.localIdentity,
                merchandiseApplication.shopContextRepository.state,
                merchandiseApplication.catalogSyncStateTracker.businessDataScopeState) { _, _, _, _ ->
                localEditorAuthorityObservation()
            }.collect { current ->
                val old = previous
                previous = current
                val auth = merchandiseApplication.authManager.state.value
                val shop = merchandiseApplication.shopContextRepository.state.value
                if (auth is AuthState.SignedOut || auth is AuthState.ErrorRecoverable ||
                    (old != null && old.identity != current.identity) ||
                    (!shop.isLoading && !shop.localAccessAllowed && shop.ownerUserId != null)) {
                    formMemory.clear()
                } else if (current.admitted) {
                    localReadGate.snapshot().key?.let(formMemory::admit)
                }
                if (old == null || old == current) return@collect
                if (old.identity != current.identity || old.owner != current.owner || old.shopId != current.shopId) {
                    _productDetailsOverrides.value = emptyMap()
                }
                // Withdraw only stale actions/results; the draft stays in its editor until a confirmed scope switch.
                if (draftReviewAuthority != null && draftReviewAuthority != current) {
                    draftProductReviewEpoch += 1
                    draftProductReviewJob?.cancel()
                    _draftProductConflictReview.value = _draftProductConflictReview.value?.copy(loading = false,
                        message = editorMessage(R.string.catalog_conflict_scope_unavailable))
                }
                if (persistedReviewAuthority != null && persistedReviewAuthority != current) {
                    persistedCatalogReviewEpoch += 1
                    persistedCatalogReviewJob?.cancel()
                    _persistedCatalogConflictReview.value = null
                    persistedReviewAuthority = null
                }
                if (productEditorSaveJob?.isActive == true) {
                    productEditorSaveJob?.cancel()
                    productEditorSaveJob = null
                    _productEditorOperationState.value = ProductEditorOperationState.Failed(
                        editorMessage(R.string.product_editor_save_interrupted), requiresReview = true)
                }
            }
        }
    }

    private var currentProductImageScope = ProductImageOwnerShopScope("", null)
    private var productImageScopeGeneration = 0L
    private val _productImageScopeEpoch = MutableStateFlow(0L)
    val productImageScopeEpoch: StateFlow<Long> = _productImageScopeEpoch.asStateFlow()
    private val _productImageStates = MutableStateFlow<Map<ProductImageUiKey, ProductImageUiState>>(emptyMap())
    val productImageStates: StateFlow<Map<ProductImageUiKey, ProductImageUiState>> =
        _productImageStates.asStateFlow()
    private val desiredProductImageVersions = mutableMapOf<ProductImageUiKey, String?>()
    private val productImageLoadJobs = mutableMapOf<ProductImageUiKey, Job>()
    private val productImageMutationJobs = mutableMapOf<Long, Job>()
    private val failedProductImageRollbackStates =
        mutableMapOf<Long, Map<ProductImageUiKey, ProductImageUiState?>>()
    private val pendingStagedProductImages = mutableMapOf<Long, Uri>()
    private var stagedImagePreparationJob: Job? = null
    private var productEditorSaveJob: Job? = null
    private val visibleThumbVersions = linkedMapOf<Long, String?>()
    private val pendingVisibleThumbs = linkedMapOf<Long, String?>()
    private var inFlightVisibleThumbProductIds = emptySet<Long>()
    private var visibleThumbBatchJob: Job? = null
    private val _storefrontSummaries =
        MutableStateFlow<Map<Long, StorefrontPublicationSummary>>(emptyMap())
    val storefrontSummaries: StateFlow<Map<Long, StorefrontPublicationSummary>> =
        _storefrontSummaries.asStateFlow()
    private val _storefrontListFilter = MutableStateFlow(StorefrontListFilter.ALL)
    val storefrontListFilter: StateFlow<StorefrontListFilter> =
        _storefrontListFilter.asStateFlow()
    private val _storefrontFilteredProductIds = MutableStateFlow<Set<Long>?>(null)
    internal val storefrontFilteredProductIds: StateFlow<Set<Long>?> =
        _storefrontFilteredProductIds.asStateFlow()
    private val _storefrontFilterLoading = MutableStateFlow(false)
    val storefrontFilterLoading: StateFlow<Boolean> = _storefrontFilterLoading.asStateFlow()
    private val _storefrontEditorState = MutableStateFlow(
        StorefrontEditorUiState(enabled = storefrontEnabled && storefrontRemote.isConfigured)
    )
    val storefrontEditorState: StateFlow<StorefrontEditorUiState> =
        _storefrontEditorState.asStateFlow()
    private val _storefrontImportSummary = MutableStateFlow<StorefrontImportSummary?>(null)
    val storefrontImportSummary: StateFlow<StorefrontImportSummary?> =
        _storefrontImportSummary.asStateFlow()
    private val storefrontPublicationsByRemoteId = linkedMapOf<String, StorefrontPublication>()
    private val storefrontKnownUnpublishedRemoteIds = linkedSetOf<String>()
    private var storefrontSummaryJob: Job? = null
    private var storefrontEditorJob: Job? = null
    private var storefrontMutationJob: Job? = null
    private var previewAnchor: Pair<String?, String>? = null

    internal fun resumeCatalog(filter: String, barcode: String?, exact: Boolean) {
        _filter.value = CatalogInput(localReadGate.snapshot().key, filter.ifBlank { null }, exact)
        previewAnchor = barcode?.takeUnless { exact }?.let { filter.trim().ifEmpty { null } to it }
        if (previewAnchor != null) _storefrontPagingRefresh.value += 1
    }

    private val _storefrontPagingRefresh = MutableStateFlow(0L)
    val filter: StateFlow<String?> = _filter.map { it.value }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _supplierCatalogQuery = MutableStateFlow("")
    private val _supplierCatalogRefresh = MutableStateFlow(0)
    val supplierCatalogQuery: StateFlow<String> = _supplierCatalogQuery.asStateFlow()
    val supplierCatalogSection: StateFlow<CatalogSectionUiState> = catalogSectionState(
        kind = CatalogEntityKind.SUPPLIER,
        queryFlow = _supplierCatalogQuery,
        refreshFlow = _supplierCatalogRefresh
    )

    private val _categoryCatalogQuery = MutableStateFlow("")
    private val _categoryCatalogRefresh = MutableStateFlow(0)
    val categoryCatalogQuery: StateFlow<String> = _categoryCatalogQuery.asStateFlow()
    val categoryCatalogSection: StateFlow<CatalogSectionUiState> = catalogSectionState(
        kind = CatalogEntityKind.CATEGORY,
        queryFlow = _categoryCatalogQuery,
        refreshFlow = _categoryCatalogRefresh
    )

    private data class Search(val text: String?, val waiting: Boolean = false,
                              val key: LocalBusinessPresentationKey? = null, val exact: Boolean = false)

    // L'input invalida subito la ricerca precedente, incluso il passaggio A → B → A.
    // Solo la nuova lettura attende il debounce. La cancellazione è immediata.
    private val catalogSearch = _filter.map { if (it.exact) it else it.copy(value = it.value?.trim()?.takeIf(String::isNotEmpty)) }
        .distinctUntilChanged().transformLatest { normalized ->
            if (normalized.value != null && !normalized.exact) {
                emit(Search(normalized.value, waiting = true, key = normalized.key))
                delay(PRODUCT_SEARCH_DEBOUNCE_MS)
            }
            emit(Search(normalized.forScope(localReadGate.snapshot().key), key = normalized.key, exact = normalized.exact))
        }.stateIn(viewModelScope, SharingStarted.Eagerly, Search(null))

    internal val appliedInput = catalogSearch.filterNot { it.waiting }
        .map { CatalogInput(it.key, it.text, it.exact) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, CatalogInput(null, null))
    internal val appliedProductFilter: StateFlow<String?> = appliedInput.map { it.value }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    internal fun observeCatalogCopy(): Flow<CatalogCopy?> = localReadGate.observe<CatalogCopy?>(null) {
        val scope = localReadGate.snapshot().state?.boundScope
        if (scope != null && repository is DefaultInventoryRepository)
            repository.observeCatalogCopy(scope).catch { emit(CatalogCopy.UNAVAILABLE) }
        else flowOf(null)
    }

    internal fun observeQualifiedCatalog(
        key: LocalBusinessPresentationKey,
        scope: Task126OwnerStoreScope,
        pageSelection: StateFlow<QualifiedCatalogRequest?>
    ): Flow<QualifiedCatalogPage?> {
        val local = repository as? DefaultInventoryRepository ?: return flowOf(null)
        val requests = combine(catalogSearch, pageSelection) { search, selected ->
            if (search.key != key) QualifiedCatalogRequest(null, 0)
            else if (search.exact) QualifiedCatalogRequest(search.text, 0, exact = true)
            else if (search.waiting) QualifiedCatalogRequest(search.text, 0, pending = true)
            else selected?.takeIf { it.filter == search.text } ?: QualifiedCatalogRequest(search.text, 0)
        }.distinctUntilChanged()
        return local.observeQualifiedCatalog(scope, requests).map { page ->
            page?.takeIf { localReadGate.snapshot().key == key }
        }
    }

    val pager = localReadGate.observe(PagingData.empty<ProductWithDetails>()) {
      combine(
        catalogSearch,
        _storefrontListFilter,
        _storefrontFilteredProductIds,
        _productImageScopeEpoch,
        _storefrontPagingRefresh
    ) { filterStr, storefrontFilter, productIds, _, _ ->
        Triple(filterStr, storefrontFilter, productIds)
    }.flatMapLatest { (search, storefrontFilter, productIds) ->
        if (search.waiting) return@flatMapLatest flowOf(PagingData.empty<ProductWithDetails>(
            sourceLoadStates = LoadStates(LoadState.Loading, LoadState.NotLoading(false), LoadState.NotLoading(false))
        ))
        val filterStr = search.text.takeIf { search.key == localReadGate.snapshot().key }
        val remoteFilter = storefrontFilter.toSummaryFilter()
        val shopId = storefrontScopeProvider()?.second
        val admission = localReadGate.snapshot()
        val anchor = previewAnchor?.takeIf {
            search.key == admission.key && it.first == filterStr && storefrontFilter == StorefrontListFilter.ALL
        }
        val position = if (anchor != null && repository is DefaultInventoryRepository) {
            try {
                localReadGate.runReadIfCurrent(admission) { repository.catalogPosition(filterStr, anchor.second) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
        } else null
        if (anchor != null && previewAnchor === anchor) previewAnchor = null
        Pager(PagingConfig(pageSize = 20, initialLoadSize = 20, prefetchDistance = 5, maxSize = 100,
            enablePlaceholders = false), initialKey = position) {
          localReadGate.pagingSource(admission) {
            if (search.exact && filterStr != null && repository is DefaultInventoryRepository &&
                storefrontFilter == StorefrontListFilter.ALL) {
                repository.exactCatalogPage(filterStr)
            } else if (remoteFilter != null &&
                shopId != null &&
                storefrontEnabled &&
                storefrontRemote.isConfigured &&
                storefrontNetworkAvailable()
            ) {
                StorefrontProductPagingSource(
                    remote = storefrontRemote,
                    repository = repository,
                    shopId = shopId,
                    filter = remoteFilter,
                    query = filterStr
                )
            } else {
                val filteredIds = if (storefrontFilter == StorefrontListFilter.CONFLICT) productIds else null
                if (repository is DefaultInventoryRepository) {
                    repository.getCurrentDetailsPaged(filterStr, filteredIds)
                } else {
                    repository.getProductsWithDetailsPaged(filterStr, filteredIds)
                }
            }
          }
        }.flow
      }
    }.cachedIn(viewModelScope)

    init {
        viewModelScope.launch {
            localReadGate.presentationKeys().collect { key ->
                val previous = _filter.value
                if (previous.key != key && _filter.compareAndSet(previous, CatalogInput(key, null))) {
                    previewAnchor = null
                    activeScan = null
                }
            }
        }
        observeRemoteAppliedProductIds()
        observeProductImageScope()
        observeLocalEditorAuthority()
    }

    fun canManageProductImages(): Boolean = productImageService.canWriteNow()

    fun productImagesConfigured(): Boolean = productImageService.isConfigured

    private var listedEditorRequest = 0L

    // Paging can retain an earlier projection after Room has accepted a peer
    // change. Use the tapped row for identity only. Never rebase an open draft.
    internal suspend fun openListedProductEditor(row: Product) {
        if (row.id <= 0L || _productEditorTarget.value != null || productEditorSaveJob?.isActive == true) return
        val request = ++listedEditorRequest
        val session = _productEditorSessionId.value
        val admission = localReadGate.snapshot()
        if (!admission.allowed || admission.key == null) return
        val current = try {
            // The repository owns the local read flight, including offline access.
            repository.getProductForEditorReview(row.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (request != listedEditorRequest || session != _productEditorSessionId.value ||
            _selectedHubTab.value != DatabaseHubTab.PRODUCTS || !localReadGate.isCurrent(admission)) return
        if (current == null || current.id != row.id || current.barcode != row.barcode) {
            _uiState.value = UiState.Error(editorMessage(R.string.catalog_conflict_scope_unavailable))
            return
        }
        openProductEditor(current)
    }

    fun openProductEditor(product: Product) {
        MobileSyncInteractionTestHooks.emit(Event.EDITOR_OPEN, product.id)
        if (productEditorSaveJob?.isActive == true || _productEditorTarget.value != null) return
        clearStagedProductImage(deleteFile = true)
        productEditorBaseline = product
        editorKey = localReadGate.snapshot().key
        productEditorLocalOwner = localEditorAuthorityObservation().owner
        _draftProductConflictReview.value = null
        _productEditorRemoteChanged.value = false
        _productEditorTarget.value = product
        _productEditorSessionId.value += 1L
        _productEditorOperationState.value = ProductEditorOperationState.Idle
        loadStorefrontEditor(product)
    }

    /** Only a fresh scoped repository read supplies the comparison; it does not rebase the form. */
    internal fun reviewProductEditorDraft(desired: Product) {
        val baseline = productEditorBaseline?.takeIf { it.id == desired.id && it.id > 0L } ?: return
        if (productEditorSaveJob?.isActive == true) return
        val session = _productEditorSessionId.value
        val generation = productImageScopeGeneration
        val authority = localEditorAuthorityObservation()
        if (!authority.admitted || authority.stamp == null) return
        draftReviewAuthority = authority
        val disputed = _draftProductConflictReview.value?.conflictingFields.orEmpty()
        val reviewEpoch = ++draftProductReviewEpoch
        draftProductReviewJob?.cancel()
        fun requestCurrent() = reviewEpoch == draftProductReviewEpoch &&
            editorSessionCurrent(session, desired.id, generation, authority)
        _draftProductConflictReview.value = DraftProductConflictReviewState(
            session, baseline, desired, conflictingFields = disputed, loading = true)
        draftProductReviewJob = viewModelScope.launch {
            try {
                val current = repository.getProductForEditorReview(desired.id)
                if (!requestCurrent()) return@launch
                _draftProductConflictReview.value = DraftProductConflictReviewState(
                    session, baseline, desired, current = current, missingTarget = current == null,
                    conflictingFields = disputed,
                    message = if (current == null) editorMessage(R.string.product_editor_missing) else null)
            } catch (cancelled: CancellationException) {
                if (requestCurrent()) {
                    _draftProductConflictReview.value = _draftProductConflictReview.value?.copy(
                        loading = false, message = editorMessage(R.string.catalog_conflict_read_failed))
                }
                throw cancelled
            } catch (_: Exception) {
                if (requestCurrent()) {
                    _draftProductConflictReview.value = _draftProductConflictReview.value?.copy(
                        loading = false, message = editorMessage(R.string.catalog_conflict_read_failed))
                }
            }
        }
    }

    /** A deliberate preparation of the next Save, never a business write or persisted resolution. */
    internal fun prepareProductEditorDraftFromReview(selectedFields: Set<String>) {
        val review = _draftProductConflictReview.value ?: return
        val current = review.current ?: return
        if (draftReviewAuthority != null && draftReviewAuthority != localEditorAuthorityObservation()) return
        if (review.loading || review.missingTarget || review.message != null ||
            review.sessionId != _productEditorSessionId.value || _productEditorTarget.value?.id != current.id ||
            productEditorSaveJob?.isActive == true) return
        val desired = com.example.merchandisecontrolsplitview.ui.screens.selectCatalogReviewFields(
            current, review.desired, selectedFields)
        formMemory.clear()
        productEditorBaseline = current
        _productEditorTarget.value = desired
        _productEditorSessionId.value += 1L
        _productEditorOperationState.value = ProductEditorOperationState.Idle
        _draftProductConflictReview.value = null
        _productEditorRemoteChanged.value = false
    }

    internal fun dismissProductEditorDraftReview() {
        draftProductReviewEpoch += 1L
        draftProductReviewJob?.cancel()
        _draftProductConflictReview.value = null
        draftReviewAuthority = null
    }

    private fun editorSessionCurrent(session: Long, productId: Long, generation: Long,
        authority: LocalEditorAuthorityObservation? = null): Boolean =
        _productEditorSessionId.value == session && _productEditorTarget.value?.id == productId &&
            productImageScopeGeneration == generation &&
            (authority == null || authority == localEditorAuthorityObservation())

    /** Opens the real durable revision review. A navigation hint never supplies authority. */
    internal fun requestPersistedCatalogConflict(target: PersistedCatalogConflictTarget): Boolean {
        val editor = _productEditorTarget.value
        if (productEditorSaveJob?.isActive == true ||
            (editor != null && editor.id != target.productId)) return false
        val previous = _persistedCatalogConflictReview.value?.takeIf { it.target == target }
        if (previous?.resolving == true) return true
        val expectedEditorSession = _productEditorSessionId.value
        val expectedEditorId = editor?.id
        val epoch = ++persistedCatalogReviewEpoch
        persistedCatalogReviewJob?.cancel()
        if (!matchesPersistedCatalogReviewScope(target)) {
            _persistedCatalogConflictReview.value = PersistedCatalogConflictReviewState(target,
                requiresRefresh = true, message = editorMessage(R.string.catalog_conflict_scope_unavailable))
            return true
        }
        persistedReviewAuthority = localEditorAuthorityObservation()
        _persistedCatalogConflictReview.value = PersistedCatalogConflictReviewState(target,
            context = previous?.context, loading = true)
        observePersistedCatalogReviewScope()
        persistedCatalogReviewJob = viewModelScope.launch {
            try {
                val qualified = repository.preparePersistedCatalogConflict(
                    target.productId, target.ownerUserId, target.shopId)
                if (!persistedCatalogReviewCurrent(epoch, target)) return@launch
                if (_productEditorSessionId.value != expectedEditorSession ||
                    _productEditorTarget.value?.id != expectedEditorId) {
                    _persistedCatalogConflictReview.value = null
                    return@launch
                }
                check(qualified.productId == target.productId) { "Review target changed" }
                // Reopening the same record preserves its existing draft and opening base.
                if (_productEditorTarget.value == null) openProductEditor(qualified.local)
                _persistedCatalogConflictReview.value = PersistedCatalogConflictReviewState(target,
                    context = qualified,
                    message = qualified.blockingReason?.let(::persistedCatalogConflictMessage))
            } catch (cancelled: CancellationException) {
                if (persistedCatalogReviewCurrent(epoch, target)) {
                    _persistedCatalogConflictReview.value = _persistedCatalogConflictReview.value?.copy(
                        loading = false, requiresRefresh = true,
                        message = editorMessage(R.string.catalog_conflict_read_failed))
                }
                throw cancelled
            } catch (_: Exception) {
                if (persistedCatalogReviewCurrent(epoch, target)) {
                    _persistedCatalogConflictReview.value = _persistedCatalogConflictReview.value?.copy(
                        loading = false, requiresRefresh = true,
                        message = editorMessage(R.string.catalog_conflict_read_failed))
                }
            }
        }
        return true
    }

    internal fun refreshPersistedCatalogConflict() {
        val state = _persistedCatalogConflictReview.value ?: return
        if (!state.resolving) requestPersistedCatalogConflict(state.target)
    }

    internal fun resolvePersistedCatalogConflict(choice: PersistedCatalogConflictChoice) {
        val state = _persistedCatalogConflictReview.value ?: return
        val context = state.context ?: return
        if (state.loading || state.resolving || state.resolved || state.requiresRefresh || !context.canResolve) return
        if (!matchesPersistedCatalogReviewScope(state.target)) return
        val epoch = ++persistedCatalogReviewEpoch
        persistedReviewAuthority = localEditorAuthorityObservation()
        val editorSession = _productEditorSessionId.value
        val editorId = _productEditorTarget.value?.id
        _persistedCatalogConflictReview.value = state.copy(resolving = true, message = null)
        persistedCatalogReviewJob = viewModelScope.launch {
            try {
                val result = repository.resolvePersistedCatalogConflict(context, choice)
                if (!persistedCatalogReviewCurrent(epoch, state.target)) return@launch
                if (_productEditorSessionId.value != editorSession || _productEditorTarget.value?.id != editorId) {
                    _persistedCatalogConflictReview.value = null
                    return@launch
                }
                _persistedCatalogConflictReview.value = when (result) {
                    is PersistedCatalogConflictResult.Changed -> state.copy(context = result.context,
                        resolving = false, requiresRefresh = false,
                        message = editorMessage(R.string.catalog_conflict_changed))
                    is PersistedCatalogConflictResult.Blocked -> state.copy(resolving = false,
                        requiresRefresh = true, message = persistedCatalogConflictMessage(result.code))
                    is PersistedCatalogConflictResult.Resolved -> {
                        // Invalidate only this display override. A live editor draft is not rewritten.
                        _productDetailsOverrides.update { it - context.productId }
                        state.copy(resolving = false, resolved = true, message = editorMessage(when {
                            choice == PersistedCatalogConflictChoice.AdoptRemoteTombstone -> R.string.catalog_conflict_deletion_adopted
                            result.adoptedRemote -> R.string.catalog_conflict_remote_adopted
                            result.successorRevision != null -> R.string.catalog_conflict_choice_pending
                            else -> R.string.catalog_conflict_choice_saved
                        }))
                    }
                }
            } catch (cancelled: CancellationException) {
                if (persistedCatalogReviewCurrent(epoch, state.target)) {
                    _persistedCatalogConflictReview.value = state.copy(resolving = false,
                        requiresRefresh = true,
                        message = editorMessage(R.string.catalog_conflict_resolution_unconfirmed))
                }
                throw cancelled
            } catch (_: Exception) {
                if (persistedCatalogReviewCurrent(epoch, state.target)) {
                    _persistedCatalogConflictReview.value = state.copy(resolving = false,
                        requiresRefresh = true,
                        message = editorMessage(R.string.catalog_conflict_resolution_unconfirmed))
                }
            }
        }
    }

    internal fun dismissPersistedCatalogConflict() {
        if (_persistedCatalogConflictReview.value?.resolving == true) return
        persistedCatalogReviewEpoch += 1L
        persistedCatalogReviewJob?.cancel()
        persistedCatalogReviewScopeJob?.cancel()
        persistedCatalogReviewScopeJob = null
        _persistedCatalogConflictReview.value = null
        persistedReviewAuthority = null
    }

    private fun persistedCatalogReviewCurrent(epoch: Long, target: PersistedCatalogConflictTarget): Boolean =
        persistedCatalogReviewEpoch == epoch && _persistedCatalogConflictReview.value?.target == target &&
            matchesPersistedCatalogReviewScope(target) && persistedReviewAuthority == localEditorAuthorityObservation()

    private fun matchesPersistedCatalogReviewScope(target: PersistedCatalogConflictTarget): Boolean {
        val observation = localEditorAuthorityObservation()
        return target.productId > 0L && observation.owner == target.ownerUserId &&
            observation.shopId == target.shopId && observation.admitted && observation.stamp != null
    }

    private fun observePersistedCatalogReviewScope() {
        if (persistedCatalogReviewScopeJob?.isActive == true) return
        persistedCatalogReviewScopeJob = viewModelScope.launch {
            combine(merchandiseApplication.authManager.state, merchandiseApplication.authManager.localIdentity,
                merchandiseApplication.shopContextRepository.state,
                merchandiseApplication.catalogSyncStateTracker.businessDataScopeState) { _, _, _, _ -> Unit }
                .collect {
                    val state = _persistedCatalogConflictReview.value ?: return@collect
                    if (!matchesPersistedCatalogReviewScope(state.target)) {
                        persistedCatalogReviewEpoch += 1L
                        persistedCatalogReviewJob?.cancel()
                        _persistedCatalogConflictReview.value = null
                        persistedCatalogReviewScopeJob?.cancel()
                        persistedCatalogReviewScopeJob = null
                    }
                }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun persistedCatalogConflictMessage(code: String): String =
        editorMessage(R.string.catalog_conflict_blocked)

    fun dismissProductEditor() {
        listedEditorRequest++
        if (productEditorSaveJob?.isActive == true &&
            _productEditorOperationState.value != ProductEditorOperationState.Saved
        ) return
        formMemory.clear()
        _productEditorTarget.value?.id?.takeIf { it > 0L }?.let(::closeProductImageEditor)
        _productEditorTarget.value?.id?.let { id -> _productDetailsOverrides.update { it - id } }
        _productEditorTarget.value = null
        productEditorBaseline = null
        dismissProductEditorDraftReview()
        _productEditorRemoteChanged.value = false
        _productEditorOperationState.value = ProductEditorOperationState.Idle
        clearStorefrontEditor()
        clearStagedProductImage(deleteFile = true)
    }

    fun setStorefrontListFilter(filter: StorefrontListFilter) {
        _storefrontListFilter.value = filter
        _storefrontFilterLoading.value = false
        _storefrontFilteredProductIds.value = if (filter == StorefrontListFilter.CONFLICT) {
            _storefrontSummaries.value.values
                .filter(StorefrontPublicationSummary::hasConflict)
                .map(StorefrontPublicationSummary::localProductId)
                .toSet()
        } else {
            null
        }
    }

    fun setStorefrontExpanded(expanded: Boolean) {
        _storefrontEditorState.update { it.copy(expanded = expanded) }
    }

    fun updateStorefrontDraft(update: (StorefrontEditorDraft) -> StorefrontEditorDraft) {
        val current = _storefrontEditorState.value
        if (!current.canAuthor || current.busy) return
        val updated = update(current.draft)
        _storefrontEditorState.value = current.copy(
            draft = updated,
            dirtyFields = storefrontChangedDraftFields(current.baseDraft, updated),
            conflict = null,
            errorCode = null
        )
    }

    fun alignStorefrontWithOperational(product: Product) {
        val retail = product.retailPrice
        val clp = retail?.takeIf { it.isFinite() && it >= 0.0 && it % 1.0 == 0.0 }?.toLong()
        updateStorefrontDraft { draft ->
            draft.copy(
                publicName = product.productName.orEmpty(),
                publicBrand = draft.publicBrand,
                publicPrice = clp ?: draft.publicPrice
            )
        }
        if (retail != null && clp == null) {
            _storefrontEditorState.update { it.copy(errorCode = "public_price_requires_clp_integer") }
        }
    }

    fun setStorefrontPreviewVisible(visible: Boolean) {
        _storefrontEditorState.update { it.copy(previewVisible = visible) }
    }

    fun reloadStorefrontEditor() {
        _productEditorTarget.value?.takeIf { it.id > 0L }?.let(::loadStorefrontEditor)
    }

    fun reapplyStorefrontConflict() = resolveStorefrontConflict(reapply = true)

    fun cancelStorefrontConflict() {
        if (_storefrontEditorState.value.pendingRecoveryRequired) discardExpiredStorefrontIntent()
        else resolveStorefrontConflict(reapply = false)
    }

    private fun discardExpiredStorefrontIntent() {
        val current = _storefrontEditorState.value
        if (current.busy || !current.pendingRecoveryRequired) return
        val scope = storefrontScopeProvider() ?: return
        val remoteProductId = current.remoteProductId ?: return
        val generation = productImageScopeGeneration
        val session = _productEditorSessionId.value
        storefrontMutationJob = viewModelScope.launch {
            _storefrontEditorState.update { it.copy(busy = true) }
            try {
                withContext(storefrontStorageDispatcher) {
                    val saved = storefrontPendingStore.read(scope.first, scope.second, remoteProductId)
                    check(saved?.state == StorefrontIntentState.RECOVERY_REQUIRED)
                    // Explicit user discard affects the expired intent only; editable input survives.
                    storefrontPendingStore.remove(scope.first, scope.second, remoteProductId)
                }
                if (!storefrontScopeStillCurrent(scope, generation) || _productEditorSessionId.value != session) return@launch
                _storefrontEditorState.update {
                    it.copy(busy = false, pendingConnection = false, pendingOperation = null,
                        pendingRecoveryRequired = false, publication = null, errorCode = null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (storefrontScopeStillCurrent(scope, generation) && _productEditorSessionId.value == session) {
                    _storefrontEditorState.update { it.copy(busy = false, errorCode = "local_persistence_failed") }
                }
            }
        }
    }

    private fun resolveStorefrontConflict(reapply: Boolean) {
        val current = _storefrontEditorState.value
        val conflict = current.conflict ?: return
        if (current.busy) return
        val scope = storefrontScopeProvider() ?: return
        val remoteProductId = current.remoteProductId ?: return
        val generation = productImageScopeGeneration
        val session = _productEditorSessionId.value
        val serverDraft = StorefrontEditorDraft.fromPublication(conflict.server)
        val nextDraft = if (reapply) serverDraft.overlayChangedFields(conflict.localDraft, conflict.dirtyFields) else serverDraft
        storefrontMutationJob = viewModelScope.launch {
            _storefrontEditorState.update { it.copy(busy = true) }
            try {
                withContext(storefrontStorageDispatcher) {
                    if (reapply) storefrontPendingStore.write(StorefrontPendingMutation(
                        accountId = scope.first, shopId = scope.second, remoteProductId = remoteProductId,
                        operation = conflict.intendedOperation, draft = nextDraft, baseDraft = serverDraft,
                        basePublication = conflict.server, expectedVersion = conflict.server.version,
                        idempotencyKey = UUID.randomUUID().toString()
                    )) else storefrontPendingStore.remove(scope.first, scope.second, remoteProductId)
                }
                if (!storefrontScopeStillCurrent(scope, generation) || _productEditorSessionId.value != session) return@launch
                _storefrontEditorState.value = current.copy(
                    publication = conflict.server, draft = nextDraft, baseDraft = serverDraft,
                    dirtyFields = storefrontChangedDraftFields(serverDraft, nextDraft), conflict = null,
                    pendingConnection = reapply, pendingOperation = if (reapply) conflict.intendedOperation else null,
                    serverVersionUnverified = false, busy = false, errorCode = null
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (storefrontScopeStillCurrent(scope, generation) && _productEditorSessionId.value == session) {
                    _storefrontEditorState.update { it.copy(busy = false, errorCode = "local_persistence_failed") }
                }
            }
        }
    }

    fun mutateStorefront(operation: StorefrontMutationOperation) {
        val product = _productEditorTarget.value ?: return
        if (storefrontMutationJob?.isActive == true) return
        val current = _storefrontEditorState.value
        if (!current.canAuthor || current.loading || current.conflict != null || current.pendingRecoveryRequired) return
        if (!storefrontNetworkAvailable() && operation != StorefrontMutationOperation.SAVE_DRAFT) {
            _storefrontEditorState.value = current.copy(errorCode = "network_required")
            return
        }
        mutateStorefrontOnline(product, operation, current.draft)
    }

    fun retryPendingStorefrontDraft() {
        val current = _storefrontEditorState.value
        if (!current.pendingConnection) return
        if (!storefrontNetworkAvailable()) {
            _storefrontEditorState.value = current.copy(errorCode = "network_required")
            return
        }
        mutateStorefront(current.pendingOperation ?: StorefrontMutationOperation.SAVE_DRAFT)
    }

    fun adoptOperationalImageForStorefront(product: Product) {
        val current = _storefrontEditorState.value
        val publicationId = current.publication?.publicationId
        if (publicationId == null) {
            _storefrontEditorState.value = current.copy(errorCode = "save_draft_before_image")
            return
        }
        if (!storefrontNetworkAvailable()) {
            _storefrontEditorState.value = current.copy(errorCode = "network_or_image_required")
            return
        }
        if (storefrontMutationJob?.isActive == true) return
        val scope = storefrontScopeProvider() ?: return
        val generation = productImageScopeGeneration
        storefrontMutationJob = viewModelScope.launch {
            _storefrontEditorState.update { it.copy(busy = true, errorCode = null) }
            try {
                val imageId = productImageService.adoptForStorefront(product.id, publicationId)
                if (!storefrontScopeStillCurrent(scope, generation)) return@launch
                _storefrontEditorState.update {
                    val updatedDraft = it.draft.copy(publicImageId = imageId)
                    it.copy(
                        draft = updatedDraft,
                        dirtyFields = storefrontChangedDraftFields(it.baseDraft, updatedDraft),
                        publicImageState = ProductImageUiState(ProductImageUiStatus.ABSENT),
                        busy = false,
                        errorCode = null
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ProductImageException) {
                if (storefrontScopeStillCurrent(scope, generation)) {
                    _storefrontEditorState.update { it.copy(busy = false, errorCode = error.code) }
                }
            }
        }
    }

    fun loadStorefrontSummaries(products: List<Product>) {
        if (!storefrontEnabled || !storefrontRemote.isConfigured) return
        val missing = products
            .distinctBy(Product::id)
            .filterNot { _storefrontSummaries.value.containsKey(it.id) }
        if (missing.isEmpty()) return
        storefrontSummaryJob?.cancel()
        storefrontSummaryJob = viewModelScope.launch {
            for (bounded in missing.chunked(100)) {
                val remoteIds = try {
                    repository.getSyncedProductRemoteIds(bounded.map(Product::id))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyMap()
                }
                _storefrontSummaries.update { existing ->
                    bounded.fold(existing) { current, product ->
                        val remoteId = remoteIds[product.id]
                        val publication = remoteId?.let(storefrontPublicationsByRemoteId::get)
                        current + (product.id to storefrontSummary(product, remoteId, publication))
                    }
                }
                val scope = storefrontScopeProvider() ?: continue
                if (!storefrontNetworkAvailable()) continue
                val requested = remoteIds.values.distinct()
                if (requested.isEmpty()) continue
                val generation = productImageScopeGeneration
                val response = storefrontRemote.readSummary(
                    shopId = scope.second,
                    filter = StorefrontSummaryFilter.ALL,
                    sourceProductIds = requested,
                    pageSize = requested.size
                ).getOrNull()
                    ?: continue
                if (!response.ok || !storefrontScopeStillCurrent(scope, generation)) return@launch
                val summariesByRemoteId = response.rows.associateBy(
                    StorefrontPublicationListSummary::sourceProductId
                )
                response.rows.forEach { summary ->
                    if (summary.publicationStatus == StorefrontPublicationStatus.UNPUBLISHED) {
                        storefrontKnownUnpublishedRemoteIds.add(summary.sourceProductId)
                    } else {
                        storefrontKnownUnpublishedRemoteIds.remove(summary.sourceProductId)
                    }
                }
                _storefrontSummaries.update { existing ->
                    bounded.fold(existing) { current, product ->
                        val remoteId = remoteIds[product.id]
                        val summary = remoteId?.let(summariesByRemoteId::get)
                        current + (product.id to storefrontListSummary(product, remoteId, summary))
                    }
                }
            }
        }
    }

    private fun loadStorefrontEditor(product: Product) {
        storefrontEditorJob?.cancel()
        storefrontMutationJob?.cancel()
        val enabled = storefrontEnabled && storefrontRemote.isConfigured
        val initialDraft = StorefrontEditorDraft(publicName = product.productName.orEmpty())
        _storefrontEditorState.value = StorefrontEditorUiState(
            enabled = enabled, loading = enabled && product.id > 0L, draft = initialDraft, baseDraft = initialDraft
        )
        if (!enabled || product.id <= 0L) return
        val scope = storefrontScopeProvider()
        val generation = productImageScopeGeneration
        val session = _productEditorSessionId.value
        fun stillCurrent() = scope != null && storefrontScopeStillCurrent(scope, generation) &&
            _productEditorSessionId.value == session && _productEditorTarget.value?.id == product.id
        if (scope == null) {
            _storefrontEditorState.update { it.copy(loading = false, errorCode = "scope_unavailable") }
            return
        }
        storefrontEditorJob = viewModelScope.launch {
            try {
                val remoteProductId = repository.getSyncedProductRemoteIds(listOf(product.id))[product.id]
                if (!stillCurrent()) return@launch
                if (remoteProductId == null) {
                    _storefrontEditorState.update { it.copy(loading = false, errorCode = "product_not_synced") }
                    return@launch
                }
                val pending = withContext(storefrontStorageDispatcher) {
                    storefrontPendingStore.read(scope.first, scope.second, remoteProductId)
                }
                if (!stillCurrent()) return@launch
                val cached = storefrontPublicationsByRemoteId[remoteProductId]
                val base = pending?.baseDraft ?: cached?.let(StorefrontEditorDraft::fromPublication) ?: initialDraft
                val restored = pending?.desiredDraft ?: base
                _storefrontEditorState.update {
                    it.copy(remoteProductId = remoteProductId, publication = pending?.basePublication ?: cached,
                        draft = restored, baseDraft = base, dirtyFields = storefrontChangedDraftFields(base, restored),
                        pendingConnection = pending != null, pendingOperation = pending?.desiredOperation, serverVersionUnverified = true,
                        pendingRecoveryRequired = pending?.state == StorefrontIntentState.RECOVERY_REQUIRED,
                        conflict = pending?.server?.takeIf { pending.state == StorefrontIntentState.CONFLICT }?.let { server ->
                            StorefrontConflictState(restored, server, pending.desiredOperation, storefrontChangedDraftFields(base, restored))
                        })
                }
                if (!storefrontNetworkAvailable()) {
                    _storefrontEditorState.update {
                        it.copy(loading = false, errorCode = pending?.errorCode ?: if (pending == null && cached == null) "network_required" else null)
                    }
                    return@launch
                }
                val response = storefrontRemote.read(scope.second, listOf(remoteProductId)).getOrNull()
                if (!stillCurrent()) return@launch
                if (response == null || !response.ok) {
                    _storefrontEditorState.update { it.copy(loading = false, errorCode = response?.code ?: "backend_unavailable") }
                    return@launch
                }
                val publication = response.rows.singleOrNull()
                if (publication != null) {
                    storefrontKnownUnpublishedRemoteIds.remove(remoteProductId)
                    storefrontPublicationsByRemoteId[remoteProductId] = publication
                } else {
                    storefrontPublicationsByRemoteId.remove(remoteProductId)
                    storefrontKnownUnpublishedRemoteIds.add(remoteProductId)
                }
                val serverDraft = publication?.let(StorefrontEditorDraft::fromPublication) ?: initialDraft
                _storefrontEditorState.update {
                    if (pending != null) it.copy(loading = false, categories = response.categories, errorCode = pending.errorCode)
                    else it.copy(loading = false, publication = publication, draft = serverDraft, baseDraft = serverDraft,
                        dirtyFields = emptySet(), categories = response.categories, serverVersionUnverified = false, errorCode = null)
                }
                _storefrontSummaries.update { it + (product.id to storefrontSummary(product, remoteProductId, publication)) }
                if (pending == null && publication != null) loadStorefrontPublicPreview(publication, product.id, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (stillCurrent()) _storefrontEditorState.update {
                    it.copy(loading = false, errorCode = "local_persistence_failed")
                }
            }
        }
    }

    private fun mutateStorefrontOnline(
        product: Product,
        operation: StorefrontMutationOperation,
        draft: StorefrontEditorDraft
    ) {
        val current = _storefrontEditorState.value
        val validation = validateStorefrontDraft(operation, draft)
        if (validation != null) {
            _storefrontEditorState.value = current.copy(errorCode = validation)
            return
        }
        val scope = storefrontScopeProvider() ?: run {
            _storefrontEditorState.value = current.copy(errorCode = "scope_unavailable")
            return
        }
        val remoteProductId = current.remoteProductId ?: return
        val generation = productImageScopeGeneration
        val session = _productEditorSessionId.value
        fun stillCurrent() = storefrontScopeStillCurrent(scope, generation) &&
            _productEditorSessionId.value == session && _productEditorTarget.value?.id == product.id
        storefrontMutationJob = viewModelScope.launch {
            _storefrontEditorState.update { it.copy(busy = true, errorCode = null) }
            try {
                val previous = withContext(storefrontStorageDispatcher) {
                    storefrontPendingStore.read(scope.first, scope.second, remoteProductId)
                }
                if (!stillCurrent()) return@launch
                var intent = if (previous?.state == StorefrontIntentState.DISPATCHED) {
                    // A may already be committed. Persist B separately, then recover exactly A.
                    previous.copy(desiredDraft = draft, desiredOperation = operation)
                } else if (previous?.state == StorefrontIntentState.QUEUED && previous.matches(operation, draft)) {
                    previous
                } else {
                    StorefrontPendingMutation(
                        accountId = scope.first, shopId = scope.second, remoteProductId = remoteProductId,
                        operation = operation, draft = draft, baseDraft = current.baseDraft,
                        basePublication = current.publication, expectedVersion = current.publication?.version ?: 0L,
                        idempotencyKey = UUID.randomUUID().toString()
                    )
                }
                withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                if (!stillCurrent()) return@launch
                _storefrontEditorState.update { it.copy(pendingConnection = true, pendingOperation = operation, serverVersionUnverified = true) }
                if (!storefrontNetworkAvailable()) {
                    _storefrontEditorState.update { it.copy(busy = false) }
                    return@launch
                }
                // At most the unresolved request and the explicit successor saved by the user.
                repeat(2) {
                    val recovering = intent.state == StorefrontIntentState.DISPATCHED
                    if (recovering && System.currentTimeMillis() - (intent.dispatchedAtMs ?: 0L) >=
                        java.util.concurrent.TimeUnit.DAYS.toMillis(7)) {
                        val readback = storefrontRemote.read(scope.second, listOf(remoteProductId)).getOrNull()
                        if (!stillCurrent()) return@launch
                        val server = readback?.rows?.singleOrNull()
                        if (readback?.ok == true && server?.sourceProductId == remoteProductId) {
                            intent = intent.copy(state = StorefrontIntentState.CONFLICT, server = server, errorCode = "stale_revision")
                            withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                            if (!stillCurrent()) return@launch
                            _storefrontEditorState.update {
                                it.copy(busy = false, conflict = StorefrontConflictState(intent.desiredDraft, server,
                                    intent.desiredOperation, storefrontChangedDraftFields(intent.baseDraft, intent.desiredDraft)),
                                    errorCode = "stale_revision")
                            }
                        } else if (readback?.ok == true && readback.rows.isEmpty()) {
                            intent = intent.copy(state = StorefrontIntentState.RECOVERY_REQUIRED, errorCode = "mutation_recovery_required")
                            withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                            if (!stillCurrent()) return@launch
                            _storefrontEditorState.update {
                                it.copy(busy = false, pendingRecoveryRequired = true, errorCode = "mutation_recovery_required")
                            }
                        } else _storefrontEditorState.update { it.copy(busy = false, errorCode = "mutation_recovery_required") }
                        return@launch
                    }
                    intent = intent.copy(
                        state = StorefrontIntentState.DISPATCHED,
                        dispatchedAtMs = intent.dispatchedAtMs ?: System.currentTimeMillis()
                    )
                    withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                    if (!stillCurrent()) return@launch
                    val response = storefrontRemote.mutate(
                        shopId = scope.second, sourceProductId = remoteProductId,
                        operation = intent.operation, draft = intent.draft,
                        expectedVersion = intent.expectedVersion, idempotencyKey = intent.idempotencyKey
                    ).getOrNull()
                    if (!stillCurrent()) return@launch
                    if (response?.ok == true && response.payload != null) {
                        var publication = response.payload
                        if (publication.sourceProductId != remoteProductId ||
                            (response.shopId != null && response.shopId != scope.second)) {
                            _storefrontEditorState.update { it.copy(busy = false, errorCode = "scope_unavailable") }
                            return@launch
                        }
                        val receiptDraft = StorefrontEditorDraft.fromPublication(publication)
                        val hasSuccessor = !intent.matches(intent.desiredOperation, intent.desiredDraft)
                        if (recovering || response.idempotent) {
                            // Receipts return the original snapshot, even after another platform's write.
                            val readback = storefrontRemote.read(scope.second, listOf(remoteProductId)).getOrNull()
                            if (!stillCurrent()) return@launch
                            val latest = readback?.rows?.singleOrNull()
                            if (readback?.ok != true || latest == null || latest.sourceProductId != remoteProductId) {
                                _storefrontEditorState.update { it.copy(busy = false, errorCode = "mutation_recovery_required") }
                                return@launch
                            }
                            if (latest.version != publication.version && hasSuccessor) {
                                intent = intent.copy(state = StorefrontIntentState.CONFLICT, server = latest,
                                    baseDraft = receiptDraft, basePublication = publication, errorCode = "stale_revision")
                                withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                                if (!stillCurrent()) return@launch
                                _storefrontEditorState.update {
                                    it.copy(busy = false, publication = latest, baseDraft = receiptDraft,
                                        conflict = StorefrontConflictState(intent.desiredDraft, latest, intent.desiredOperation,
                                            storefrontChangedDraftFields(receiptDraft, intent.desiredDraft)), errorCode = "stale_revision")
                                }
                                return@launch
                            }
                            publication = latest
                        }
                        val acknowledgedDraft = StorefrontEditorDraft.fromPublication(publication)
                        if (hasSuccessor) {
                            val successorDraft = acknowledgedDraft.overlayChangedFields(
                                intent.desiredDraft, storefrontChangedDraftFields(intent.draft, intent.desiredDraft)
                            )
                            intent = StorefrontPendingMutation(
                                accountId = scope.first, shopId = scope.second, remoteProductId = remoteProductId,
                                operation = intent.desiredOperation, draft = successorDraft,
                                baseDraft = acknowledgedDraft, basePublication = publication,
                                expectedVersion = publication.version, idempotencyKey = UUID.randomUUID().toString()
                            )
                            withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                            if (!stillCurrent()) return@launch
                            _storefrontEditorState.update {
                                it.copy(publication = publication, draft = successorDraft, baseDraft = acknowledgedDraft,
                                    dirtyFields = storefrontChangedDraftFields(acknowledgedDraft, successorDraft))
                            }
                        } else {
                            withContext(storefrontStorageDispatcher) {
                                storefrontPendingStore.remove(scope.first, scope.second, remoteProductId)
                            }
                            if (!stillCurrent()) return@launch
                            storefrontKnownUnpublishedRemoteIds.remove(remoteProductId)
                            storefrontPublicationsByRemoteId[remoteProductId] = publication
                            _storefrontEditorState.update {
                                it.copy(publication = publication, draft = acknowledgedDraft, baseDraft = acknowledgedDraft,
                                    dirtyFields = emptySet(), pendingConnection = false, pendingOperation = null, serverVersionUnverified = false,
                                    busy = false, conflict = null, errorCode = null)
                            }
                            _storefrontSummaries.update { it + (product.id to storefrontSummary(product, remoteProductId, publication)) }
                            _storefrontPagingRefresh.value += 1L
                            loadStorefrontPublicPreview(publication, product.id, generation)
                            return@launch
                        }
                    } else if (response?.code == "stale_revision" && response.server != null) {
                        intent = intent.copy(state = StorefrontIntentState.CONFLICT, server = response.server, errorCode = response.code)
                        withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                        if (!stillCurrent()) return@launch
                        _storefrontEditorState.update {
                            it.copy(busy = false, pendingConnection = true, serverVersionUnverified = false,
                                conflict = StorefrontConflictState(intent.desiredDraft, response.server, intent.desiredOperation,
                                    storefrontChangedDraftFields(intent.baseDraft, intent.desiredDraft)), errorCode = response.code)
                        }
                        _storefrontSummaries.update { summaries ->
                            val summary = summaries[product.id] ?: storefrontSummary(product, remoteProductId, response.server)
                            summaries + (product.id to summary.copy(hasConflict = true))
                        }
                        if (_storefrontListFilter.value == StorefrontListFilter.CONFLICT) {
                            setStorefrontListFilter(StorefrontListFilter.CONFLICT)
                        }
                        return@launch
                    } else {
                        // Auth/product validation precedes receipt lookup: a denial while recovering
                        // does not establish that the earlier attempt never committed.
                        if (!recovering && response?.code in setOf("validation_failed", "permission_denied", "not_found", "invalid_state", "session_expired")) {
                            intent = intent.copy(state = StorefrontIntentState.REJECTED, errorCode = response?.code)
                            withContext(storefrontStorageDispatcher) { storefrontPendingStore.write(intent) }
                        }
                        if (stillCurrent()) _storefrontEditorState.update {
                            it.copy(busy = false, errorCode = response?.code ?: "backend_unavailable")
                        }
                        return@launch
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (stillCurrent()) _storefrontEditorState.update {
                    it.copy(busy = false, errorCode = "local_persistence_failed")
                }
            }
        }
    }

    private suspend fun loadStorefrontPublicPreview(
        publication: StorefrontPublication,
        localProductId: Long,
        generation: Long
    ) {
        val imageId = publication.publicImageId
        val publicUrl = publication.publicImageDetailUrl
        if (imageId == null || publicUrl == null) {
            _storefrontEditorState.update {
                if (_productEditorTarget.value?.id == localProductId) {
                    it.copy(publicImageState = ProductImageUiState(ProductImageUiStatus.ABSENT))
                } else {
                    it
                }
            }
            return
        }
        _storefrontEditorState.update {
            it.copy(publicImageState = ProductImageUiState(ProductImageUiStatus.LOADING))
        }
        try {
            val bytes = productImageService.loadStorefrontPublicImage(
                imagePublicationId = imageId,
                publicUrl = publicUrl,
                variant = StorefrontPublicImageVariant.DETAIL
            )
            if (generation != productImageScopeGeneration ||
                _productEditorTarget.value?.id != localProductId ||
                _storefrontEditorState.value.publication?.publicationId != publication.publicationId
            ) return
            _storefrontEditorState.update {
                it.copy(
                    publicImageState = ProductImageUiState(
                        status = ProductImageUiStatus.READY,
                        bytes = bytes,
                        versionId = imageId,
                        source = ProductImageLoadSource.NETWORK
                    )
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ProductImageException) {
            if (generation == productImageScopeGeneration &&
                _productEditorTarget.value?.id == localProductId
            ) {
                _storefrontEditorState.update {
                    it.copy(
                        publicImageState = ProductImageUiState(
                            status = ProductImageUiStatus.ERROR,
                            versionId = imageId,
                            errorCode = error.code
                        )
                    )
                }
            }
        }
    }

    private fun validateStorefrontDraft(
        operation: StorefrontMutationOperation,
        draft: StorefrontEditorDraft
    ): String? {
        if (operation == StorefrontMutationOperation.HIDE ||
            operation == StorefrontMutationOperation.ARCHIVE
        ) return null
        if (draft.publicName.trim().length !in 1..200) return "public_name_invalid"
        if (draft.publicDescription.length > 5000 || draft.publicBrand.length > 120) {
            return "public_text_invalid"
        }
        val price = draft.publicPrice ?: return "public_price_required"
        if (price !in 0..999_999_999_999L) return "public_price_invalid"
        if (draft.compareAtPrice != null && draft.compareAtPrice < price) {
            return "compare_at_price_invalid"
        }
        if (draft.priceSourceMode !in setOf("override", "operational", "promotion")) {
            return "price_source_invalid"
        }
        if ((draft.promotionStartsAt == null) != (draft.promotionEndsAt == null)) {
            return "promotion_window_invalid"
        }
        if (draft.priceSourceMode == "promotion" &&
            (draft.promotionStartsAt == null || draft.promotionEndsAt == null)
        ) return "promotion_window_invalid"
        if (operation in setOf(StorefrontMutationOperation.PUBLISH, StorefrontMutationOperation.SCHEDULE)) {
            if (draft.storefrontCategoryId == null) return "storefront_category_required"
            if (!draft.pickupEnabled && !draft.deliveryEnabled && !draft.reservationEnabled) {
                return "storefront_fulfillment_required"
            }
        }
        return null
    }

    private fun storefrontSummary(
        product: Product,
        remoteProductId: String?,
        publication: StorefrontPublication?
    ): StorefrontPublicationSummary {
        val publicPriceDiffers = publication?.publicPrice?.let { publicPrice ->
            val operational = product.retailPrice
            operational == null || !operational.isFinite() || operational % 1.0 != 0.0 ||
                operational.toLong() != publicPrice
        } ?: false
        return StorefrontPublicationSummary(
            localProductId = product.id,
            syncedRemoteIdentity = remoteProductId != null,
            status = publication?.publicationStatus ?: StorefrontPublicationStatus.UNPUBLISHED,
            publicName = publication?.publicName,
            publicPrice = publication?.publicPrice,
            storefrontCategoryId = publication?.storefrontCategoryId,
            publicImageId = publication?.publicImageId,
            version = publication?.version,
            updatedAt = publication?.updatedAt,
            differsFromOperational = publication != null &&
                (publication.publicName != product.productName.orEmpty() || publicPriceDiffers),
            hasConflict = _storefrontEditorState.value.conflict != null &&
                _productEditorTarget.value?.id == product.id
        )
    }

    private fun storefrontListSummary(
        product: Product,
        remoteProductId: String?,
        summary: StorefrontPublicationListSummary?
    ): StorefrontPublicationSummary = StorefrontPublicationSummary(
        localProductId = product.id,
        syncedRemoteIdentity = remoteProductId != null,
        status = summary?.publicationStatus ?: StorefrontPublicationStatus.UNPUBLISHED,
        publicName = summary?.publicName,
        publicPrice = summary?.publicPrice,
        storefrontCategoryId = summary?.storefrontCategoryId,
        publicImageId = summary?.publicImageId,
        version = summary?.version,
        updatedAt = summary?.updatedAt,
        differsFromOperational = summary?.differsFromOperational ?: false,
        hasConflict = _storefrontEditorState.value.conflict != null &&
            _productEditorTarget.value?.id == product.id
    )

    private fun storefrontScopeStillCurrent(
        scope: Pair<String, String>,
        generation: Long
    ): Boolean = generation == productImageScopeGeneration && storefrontScopeProvider() == scope

    private fun clearStorefrontEditor() {
        storefrontEditorJob?.cancel()
        storefrontMutationJob?.cancel()
        storefrontEditorJob = null
        storefrontMutationJob = null
        _storefrontEditorState.value = StorefrontEditorUiState(
            enabled = storefrontEnabled && storefrontRemote.isConfigured
        )
    }

    fun stageNewProductImage(sourceUri: Uri, onFinished: () -> Unit = {}) {
        if (_productEditorTarget.value?.id != 0L || !canStageProductImages()) {
            onFinished()
            return
        }
        stagedImagePreparationJob?.cancel()
        clearStagedProductImage(deleteFile = true)
        _stagedProductImageState.value = StagedProductImageState.Preparing
        stagedImagePreparationJob = viewModelScope.launch {
            try {
                val prepared = stagedImagePreparer(appContext, sourceUri)
                _stagedProductImageState.value = StagedProductImageState.Ready(
                    fileUri = stagedImageWriter(appContext, prepared.main.bytes),
                    previewBytes = prepared.main.bytes
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _stagedProductImageState.value = StagedProductImageState.Failed(
                    appContext.getString(R.string.product_image_operation_failed)
                )
            } finally {
                onFinished()
            }
        }
    }

    fun discardStagedProductImage() {
        if (stagedImagePreparationJob?.isActive == true) {
            stagedImagePreparationJob?.cancel()
        }
        clearStagedProductImage(deleteFile = true)
    }

    fun hasPendingStagedProductImage(productId: Long): Boolean =
        pendingStagedProductImages.containsKey(productId)

    fun retryPendingStagedProductImage(productId: Long) {
        uploadPendingStagedProductImage(productId)
    }

    fun discardPendingStagedProductImage(productId: Long) {
        pendingStagedProductImages.remove(productId)?.let { fileUri ->
            pendingStagedImageStore.remove(fileUri)
            deleteStagedImageFile(fileUri)
        }
        discardFailedProductImageOperation(productId)
    }

    fun startProductEditorSave(
        product: Product,
        save: suspend (Product) -> ProductEditorSaveResult = ::saveProductFromEditor
    ) {
        if (productEditorSaveJob?.isActive == true ||
            (_productEditorOperationState.value as? ProductEditorOperationState.Failed)?.requiresReview == true) return
        val staged = if (product.id == 0L) {
            _stagedProductImageState.value as? StagedProductImageState.Ready
        } else {
            null
        }
        val authority = localEditorAuthorityObservation()
        if (!authority.admitted || authority.stamp == null) {
            _productEditorOperationState.value = ProductEditorOperationState.Failed(
                editorMessage(R.string.catalog_conflict_scope_unavailable))
            return
        }
        val durableScope = authority.owner?.let { ProductImageOwnerShopScope(it, authority.shopId) }
            ?: resolveProductImageScope()
        if (staged != null && !pendingStagedImageStore.prepare(
                fileUri = staged.fileUri,
                barcode = product.barcode,
                accountId = durableScope.accountId,
                shopId = durableScope.shopId
            )
        ) {
            _productEditorOperationState.value = ProductEditorOperationState.Failed(
                editorMessage(R.string.product_editor_save_failed)
            )
            return
        }
        val editorSession = _productEditorSessionId.value
        val editorGeneration = productImageScopeGeneration
        _productEditorOperationState.value = ProductEditorOperationState.Saving
        productEditorSaveJob = viewModelScope.launch {
            val result = try {
                save(product)
            } catch (cancelled: CancellationException) {
                if (editorSessionCurrent(editorSession, product.id, editorGeneration, authority)) {
                    _productEditorOperationState.value = ProductEditorOperationState.Failed(
                        editorMessage(R.string.product_editor_save_interrupted), requiresReview = true)
                }
                throw cancelled
            } catch (_: Exception) {
                ProductEditorSaveResult.Failed(
                    editorMessage(R.string.product_editor_save_failed)
                )
            }
            if (!editorSessionCurrent(editorSession, product.id, editorGeneration, authority)) return@launch
            when (result) {
                is ProductEditorSaveResult.Saved -> {
                    formMemory.clear()
                    _productEditorOperationState.value = ProductEditorOperationState.Saved
                    if (staged != null) {
                        val persistedId = result.productId
                        if (persistedId == null || persistedId <= 0L) {
                            pendingStagedImageStore.remove(staged.fileUri)
                            _productEditorOperationState.value = ProductEditorOperationState.Failed(
                                editorMessage(R.string.product_editor_save_failed)
                            )
                            return@launch
                        }
                        if (!pendingStagedImageStore.bind(staged.fileUri, persistedId)) {
                            Log.w(
                                "DB_PRODUCT_IMAGE",
                                "Staged image remains recoverable by barcode; id binding was deferred"
                            )
                        }
                        pendingStagedProductImages[persistedId] = staged.fileUri
                        _stagedProductImageState.value = StagedProductImageState.Empty
                        val hasRemoteReference = try {
                            repository.hasSyncedProductRemoteRef(persistedId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (hasRemoteReference) {
                            uploadPendingStagedProductImage(persistedId)
                        }
                    }
                }
                is ProductEditorSaveResult.Failed -> {
                    staged?.fileUri?.let(pendingStagedImageStore::remove)
                    _productEditorOperationState.value =
                        ProductEditorOperationState.Failed(result.message)
                }
            }
        }
    }

    fun resetProductEditorOperation() {
        if (productEditorSaveJob?.isActive != true &&
            (_productEditorOperationState.value as? ProductEditorOperationState.Failed)?.requiresReview != true) {
            _productEditorOperationState.value = ProductEditorOperationState.Idle
        }
    }

    fun currentProductImageScopeEpoch(): Long = productImageScopeGeneration

    private fun resolveProductImageScope(): ProductImageOwnerShopScope {
        val auth = merchandiseApplication.authManager.state.value
        val shopContext = merchandiseApplication.shopContextRepository.state.value
        return if (
            auth is AuthState.SignedIn &&
            shopContext.ownerUserId == auth.userId &&
            shopContext.localAccessAllowed
        ) {
            ProductImageOwnerShopScope(auth.userId, shopContext.activeShopId)
        } else {
            ProductImageOwnerShopScope("", null)
        }
    }

    internal class ScanTicket(
        val epoch: Long, val admission: LocalBusinessReadSnapshot, val editorSession: Long
    ) {
        var complete = false
        var cameraId: String? = java.util.UUID.randomUUID().toString()
        val localOnly get() = admission.state?.status == Task126BusinessDataScopeStatus.UNMANAGED_ALLOWED
    }
    private var activeScan: ScanTicket? = null

    internal fun beginScan(): ScanTicket =
        ScanTicket(productImageScopeGeneration, localReadGate.snapshot(), _productEditorSessionId.value)
            .also { activeScan = it }

    internal fun consumeCamera(id: String?): ScanTicket? {
        val scan = activeScan ?: return null
        if (id == null || scan.cameraId != id) return null
        scan.cameraId = null
        return scan.takeIf(::scanIsCurrent)
    }

    internal fun scanIsCurrent(ticket: ScanTicket): Boolean =
        ticket === activeScan && ticket.epoch == productImageScopeGeneration &&
            ticket.editorSession == _productEditorSessionId.value && _productEditorTarget.value == null &&
            localReadGate.isCurrent(ticket.admission)

    suspend fun lookupScannedBarcode(barcode: String, expectedScopeEpoch: Long): ScannedBarcodeLookupResult {
        if (expectedScopeEpoch != productImageScopeGeneration) return ScannedBarcodeLookupResult.StaleScope
        return lookupScannedBarcode(barcode, beginScan())
    }

    internal suspend fun lookupScannedBarcode(barcode: String, ticket: ScanTicket): ScannedBarcodeLookupResult {
        if (!scanIsCurrent(ticket)) return ScannedBarcodeLookupResult.StaleScope
        if (barcode.isBlank()) return ScannedBarcodeLookupResult.Failed
        // Il valore assente è un risultato della query. Un volo invalidato
        // restituisce invece null e non autorizza mai una nuova scheda.
        return try {
            val result = localReadGate.runReadIfCurrent(ticket.admission) {
                val row = repository.findProductByBarcode(barcode)
                val bound = ticket.admission.state?.boundScope
                ticket.complete = ticket.localOnly || (row == null && bound != null &&
                    repository is DefaultInventoryRepository && repository.catalogCopy(bound) == CatalogCopy.COMPLETE)
                when {
                    row == null -> ScannedBarcodeLookupResult.VerificationRequired
                    row.barcode == barcode -> ScannedBarcodeLookupResult.Resolved(row)
                    else -> ScannedBarcodeLookupResult.Failed
                }
            }
            when {
                result == null || !scanIsCurrent(ticket) -> ScannedBarcodeLookupResult.StaleScope
                result == ScannedBarcodeLookupResult.VerificationRequired &&
                    canCreateAfterOfflineMiss(ticket) -> ScannedBarcodeLookupResult.AbsentOffline
                result == ScannedBarcodeLookupResult.VerificationRequired &&
                    ticket.admission.state?.boundScope != null -> {
                    val scope = merchandiseApplication.currentPosScope()
                    if (scope != null && scope == merchandiseApplication.currentCatalogScope() && scanIsCurrent(ticket))
                        ScannedBarcodeLookupResult.VerifyOnline(scope)
                    else ScannedBarcodeLookupResult.VerificationRequired
                }
                else -> result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (scanIsCurrent(ticket)) ScannedBarcodeLookupResult.Failed else ScannedBarcodeLookupResult.StaleScope
        }
    }

    internal fun canCreateAfterRemoteMiss(ticket: ScanTicket): Boolean =
        ticket.complete && scanIsCurrent(ticket) && localReadGate.isWriteCurrent(ticket.admission)

    internal fun canCreateAfterOfflineMiss(ticket: ScanTicket): Boolean =
        canCreateAfterRemoteMiss(ticket) &&
            (ticket.localOnly || merchandiseApplication.catalogSyncStateTracker.networkAvailable.value == false)

    suspend fun hasSyncedProductImageReference(productId: Long): Boolean =
        productId > 0L && repository.hasSyncedProductRemoteRef(productId)

    fun setProductImageVisible(
        productId: Long,
        expectedVersionId: String?,
        visible: Boolean
    ) {
        val key = ProductImageUiKey(productId, ProductImageVariant.THUMB)
        if (!visible) {
            visibleThumbVersions.remove(productId)
            pendingVisibleThumbs.remove(productId)
            desiredProductImageVersions.remove(key)
            productImageLoadJobs.remove(key)?.cancel()
            _productImageStates.update { current -> current - key }
            if (inFlightVisibleThumbProductIds.isNotEmpty() &&
                inFlightVisibleThumbProductIds.none(visibleThumbVersions::containsKey)
            ) {
                visibleThumbBatchJob?.cancel()
                visibleThumbBatchJob = null
                inFlightVisibleThumbProductIds = emptySet()
            }
            return
        }

        visibleThumbVersions[productId] = expectedVersionId
        desiredProductImageVersions[key] = expectedVersionId
        if (expectedVersionId == null) {
            pendingVisibleThumbs.remove(productId)
            updateProductImageState(key, ProductImageUiState(ProductImageUiStatus.ABSENT))
            return
        }
        val current = _productImageStates.value[key]
        if (current?.status == ProductImageUiStatus.READY &&
            current.versionId == expectedVersionId
        ) {
            return
        }
        if (current?.versionId != expectedVersionId) {
            updateProductImageState(
                key,
                ProductImageUiState(
                    status = ProductImageUiStatus.LOADING,
                    versionId = expectedVersionId
                )
            )
        }
        pendingVisibleThumbs[productId] = expectedVersionId
        scheduleVisibleThumbBatch()
    }

    fun loadProductImage(
        productId: Long,
        variant: ProductImageVariant,
        expectedVersionId: String?,
        force: Boolean = false
    ) {
        val key = ProductImageUiKey(productId, variant)
        desiredProductImageVersions[key] = expectedVersionId
        if (expectedVersionId == null) {
            productImageLoadJobs.remove(key)?.cancel()
            updateProductImageState(key, ProductImageUiState(ProductImageUiStatus.ABSENT))
            return
        }
        val current = _productImageStates.value[key]
        if (!force &&
            ((productImageLoadJobs[key]?.isActive == true &&
                current?.versionId == expectedVersionId) ||
                (current?.status == ProductImageUiStatus.READY && current.versionId == expectedVersionId))
        ) {
            return
        }
        productImageLoadJobs.remove(key)?.cancel()
        val keepCurrentBytes = current?.versionId == expectedVersionId
        updateProductImageState(
            key,
            ProductImageUiState(
                status = ProductImageUiStatus.LOADING,
                bytes = current?.bytes.takeIf { keepCurrentBytes },
                versionId = expectedVersionId
            )
        )
        val generation = productImageScopeGeneration
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                loadProductImageNow(key, expectedVersionId, generation)
            } finally {
                val runningJob = currentCoroutineContext()[Job]
                if (productImageLoadJobs[key] === runningJob) {
                    productImageLoadJobs.remove(key)
                }
            }
        }
        productImageLoadJobs[key] = job
        job.start()
    }

    fun loadProductImageProgressively(
        productId: Long,
        expectedVersionId: String?,
        force: Boolean = false
    ) {
        val thumbKey = ProductImageUiKey(productId, ProductImageVariant.THUMB)
        val mainKey = ProductImageUiKey(productId, ProductImageVariant.MAIN)
        val keys = listOf(thumbKey, mainKey)
        keys.forEach { desiredProductImageVersions[it] = expectedVersionId }
        if (expectedVersionId == null) {
            keys.mapNotNull(productImageLoadJobs::remove).toSet().forEach(Job::cancel)
            keys.forEach { key ->
                updateProductImageState(key, ProductImageUiState(ProductImageUiStatus.ABSENT))
            }
            return
        }

        val mainState = _productImageStates.value[mainKey]
        if (!force &&
            ((mainState?.status == ProductImageUiStatus.READY &&
                mainState.versionId == expectedVersionId) ||
                (productImageLoadJobs[mainKey]?.isActive == true &&
                    mainState?.versionId == expectedVersionId))
        ) {
            return
        }

        keys.mapNotNull(productImageLoadJobs::remove).toSet().forEach(Job::cancel)
        val thumbState = _productImageStates.value[thumbKey]
        val thumbReady = thumbState?.status == ProductImageUiStatus.READY &&
            thumbState.versionId == expectedVersionId
        if (!thumbReady) {
            updateProductImageState(
                thumbKey,
                ProductImageUiState(
                    status = ProductImageUiStatus.LOADING,
                    bytes = thumbState?.takeIf { it.versionId == expectedVersionId }?.bytes,
                    versionId = expectedVersionId
                )
            )
        }
        updateProductImageState(
            mainKey,
            ProductImageUiState(
                status = ProductImageUiStatus.LOADING,
                bytes = mainState?.takeIf { it.versionId == expectedVersionId }?.bytes,
                versionId = expectedVersionId
            )
        )

        val generation = productImageScopeGeneration
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!thumbReady) {
                    loadProductImageNow(thumbKey, expectedVersionId, generation)
                }
                currentCoroutineContext().ensureActive()
                loadProductImageNow(mainKey, expectedVersionId, generation)
            } finally {
                val runningJob = currentCoroutineContext()[Job]
                keys.forEach { key ->
                    if (productImageLoadJobs[key] === runningJob) {
                        productImageLoadJobs.remove(key)
                    }
                }
            }
        }
        keys.forEach { key -> productImageLoadJobs[key] = job }
        job.start()
    }

    fun cancelProductImageLoad(productId: Long, variant: ProductImageVariant) {
        val key = ProductImageUiKey(productId, variant)
        desiredProductImageVersions.remove(key)
        productImageLoadJobs.remove(key)?.cancel()
        if (variant == ProductImageVariant.THUMB) {
            visibleThumbVersions.remove(productId)
            pendingVisibleThumbs.remove(productId)
        }
        _productImageStates.update { current -> current - key }
    }

    fun uploadProductImage(
        productId: Long,
        sourceUri: Uri,
        onFinished: () -> Unit = {},
        onCommitted: () -> Unit = {}
    ) {
        if (productImageMutationJobs[productId]?.isActive == true) return
        val keys = ProductImageVariant.entries.map { ProductImageUiKey(productId, it) }
        val previousStates = keys.associateWith { key -> _productImageStates.value[key] }
        cancelProductImageLoadsForMutation(keys)
        failedProductImageRollbackStates.remove(productId)
        keys.forEach { key ->
            val current = _productImageStates.value[key]
            updateProductImageState(
                key,
                ProductImageUiState(
                    status = ProductImageUiStatus.UPLOADING,
                    bytes = current?.bytes,
                    versionId = current?.versionId,
                    mutationPhase = ProductImageMutationPhase.PREPROCESSING
                )
            )
        }
        val job = viewModelScope.launch {
            val generation = productImageScopeGeneration
            try {
                val result = productImageService.upload(
                    localProductId = productId,
                    sourceUri = sourceUri,
                    onProgress = { phase ->
                        if (generation == productImageScopeGeneration) {
                            keys.forEach { key ->
                                val current = _productImageStates.value[key]
                                updateProductImageState(
                                    key,
                                    ProductImageUiState(
                                        status = ProductImageUiStatus.UPLOADING,
                                        bytes = current?.bytes,
                                        pendingPreviewBytes = current?.pendingPreviewBytes,
                                        versionId = current?.versionId,
                                        mutationPhase = phase
                                    )
                                )
                            }
                        }
                    },
                    onPrepared = onPrepared@{ prepared ->
                        if (generation != productImageScopeGeneration) return@onPrepared
                        val pendingByVariant = mapOf(
                            ProductImageVariant.MAIN to prepared.main.bytes,
                            ProductImageVariant.THUMB to prepared.thumb.bytes
                        )
                        keys.forEach { key ->
                            val current = _productImageStates.value[key]
                            updateProductImageState(
                                key,
                                ProductImageUiState(
                                    status = ProductImageUiStatus.UPLOADING,
                                    bytes = current?.bytes,
                                    pendingPreviewBytes = pendingByVariant.getValue(key.variant),
                                    versionId = current?.versionId,
                                    mutationPhase = current?.mutationPhase
                                        ?: ProductImageMutationPhase.PREPROCESSING
                                )
                            )
                        }
                    }
                )
                if (generation != productImageScopeGeneration) return@launch
                onCommitted()
                keys.forEach { key ->
                    desiredProductImageVersions[key] = result.versionId
                    updateProductImageState(
                        key,
                        ProductImageUiState(
                            status = ProductImageUiStatus.LOADING,
                            pendingPreviewBytes = _productImageStates.value[key]
                                ?.pendingPreviewBytes,
                            versionId = result.versionId,
                            mutationPhase = ProductImageMutationPhase.COMPLETED
                        )
                    )
                    loadProductImageNow(
                        key = key,
                        expectedVersionId = result.versionId,
                        generation = generation,
                        completedMutation = true
                    )
                }
            } catch (error: CancellationException) {
                if (generation == productImageScopeGeneration) {
                    restoreProductImageStates(previousStates)
                }
                failedProductImageRollbackStates.remove(productId)
                throw error
            } catch (error: ProductImageException) {
                if (generation != productImageScopeGeneration) return@launch
                if (BuildConfig.DEBUG) {
                    val failedPhase = keys.asSequence()
                        .mapNotNull { key -> _productImageStates.value[key]?.mutationPhase }
                        .firstOrNull()
                    val retriable = error.code == "image_upload_failed" &&
                        (error.httpStatus == null || error.httpStatus in 500..599)
                    Log.w(
                        "ProductImage",
                        "operation=upload outcome=failed " +
                            "errorCode=${error.code} " +
                            "httpStatus=${error.httpStatus ?: "none"} " +
                            "phase=${failedPhase?.name ?: "UNKNOWN"} " +
                            "retriable=$retriable"
                    )
                }
                failedProductImageRollbackStates[productId] = previousStates
                keys.forEach { key ->
                    val previous = previousStates[key]
                    updateProductImageState(
                        key,
                        ProductImageUiState(
                            status = ProductImageUiStatus.ERROR,
                            bytes = previous?.bytes,
                            versionId = previous?.versionId,
                            source = previous?.source,
                            errorCode = error.code
                        )
                    )
                }
            } finally {
                onFinished()
                val runningJob = currentCoroutineContext()[Job]
                if (productImageMutationJobs[productId] === runningJob) {
                    productImageMutationJobs.remove(productId)
                }
            }
        }
        productImageMutationJobs[productId] = job
    }

    /**
     * Scarta soltanto lo stato transitorio di un tentativo fallito. L'immagine
     * corrente resta quella fotografata prima della mutation e il source URI
     * non viene conservato per un retry implicito.
     */
    fun discardFailedProductImageOperation(productId: Long) {
        if (productImageMutationJobs[productId]?.isActive == true) return
        val rollback = failedProductImageRollbackStates.remove(productId) ?: return
        val keys = ProductImageVariant.entries.map { ProductImageUiKey(productId, it) }
        cancelProductImageLoadsForMutation(keys)
        restoreProductImageStates(rollback)
    }

    fun closeProductImageEditor(productId: Long) {
        cancelProductImageOperation(productId)
        val keys = ProductImageVariant.entries.map { ProductImageUiKey(productId, it) }
        cancelProductImageLoadsForMutation(keys)
        failedProductImageRollbackStates.remove(productId)?.let(::restoreProductImageStates)
    }

    fun cancelProductImageOperation(productId: Long) {
        val phase = _productImageStates.value[
            ProductImageUiKey(productId, ProductImageVariant.MAIN)
        ]?.mutationPhase
        if (phase in setOf(
                ProductImageMutationPhase.PREPROCESSING,
                ProductImageMutationPhase.UPLOAD_MAIN,
                ProductImageMutationPhase.UPLOAD_THUMB
            )
        ) {
            productImageMutationJobs.remove(productId)?.cancel()
        }
    }

    fun removeProductImage(productId: Long) {
        if (productImageMutationJobs[productId]?.isActive == true) return
        val keys = ProductImageVariant.entries.map { ProductImageUiKey(productId, it) }
        val previousStates = keys.associateWith { key -> _productImageStates.value[key] }
        cancelProductImageLoadsForMutation(keys)
        failedProductImageRollbackStates.remove(productId)
        keys.forEach { key ->
            val current = _productImageStates.value[key]
            updateProductImageState(
                key,
                ProductImageUiState(
                    status = ProductImageUiStatus.REMOVING,
                    bytes = current?.bytes,
                    versionId = current?.versionId
                )
            )
        }
        val job = viewModelScope.launch {
            val generation = productImageScopeGeneration
            try {
                productImageService.remove(productId)
                if (generation != productImageScopeGeneration) return@launch
                keys.forEach { key ->
                    desiredProductImageVersions[key] = null
                    updateProductImageState(key, ProductImageUiState(ProductImageUiStatus.ABSENT))
                }
            } catch (error: CancellationException) {
                if (generation == productImageScopeGeneration) {
                    restoreProductImageStates(previousStates)
                }
                throw error
            } catch (error: ProductImageException) {
                if (generation != productImageScopeGeneration) return@launch
                keys.forEach { key ->
                    val current = _productImageStates.value[key]
                    updateProductImageState(
                        key,
                        ProductImageUiState(
                            status = ProductImageUiStatus.ERROR,
                            bytes = current?.bytes,
                            versionId = current?.versionId,
                            errorCode = error.code
                        )
                    )
                }
            } finally {
                val runningJob = currentCoroutineContext()[Job]
                if (productImageMutationJobs[productId] === runningJob) {
                    productImageMutationJobs.remove(productId)
                }
            }
        }
        productImageMutationJobs[productId] = job
    }

    private suspend fun loadProductImageNow(
        key: ProductImageUiKey,
        expectedVersionId: String?,
        generation: Long,
        completedMutation: Boolean = false
    ) {
        val request = ProductImageLoadRequest(key.productId, key.variant, expectedVersionId)
        val item = try {
            productImageService.loadBatch(listOf(request)).single()
        } catch (error: ProductImageException) {
            ProductImageBatchItem(request, errorCode = error.code)
        }
        applyProductImageBatchItem(key, expectedVersionId, generation, item, completedMutation)
    }

    private fun scheduleVisibleThumbBatch() {
        if (visibleThumbBatchJob?.isActive == true) return
        visibleThumbBatchJob = viewModelScope.launch {
            try {
                while (pendingVisibleThumbs.isNotEmpty()) {
                    delay(PRODUCT_IMAGE_VISIBLE_BATCH_WINDOW_MS)
                    val snapshot = pendingVisibleThumbs.toMap()
                    pendingVisibleThumbs.keys.removeAll(snapshot.keys)
                    val requests = snapshot.mapNotNull { (productId, versionId) ->
                        if (visibleThumbVersions[productId] == versionId && versionId != null) {
                            ProductImageLoadRequest(
                                localProductId = productId,
                                variant = ProductImageVariant.THUMB,
                                expectedVersionId = versionId
                            )
                        } else {
                            null
                        }
                    }
                    if (requests.isEmpty()) continue
                    inFlightVisibleThumbProductIds = requests
                        .mapTo(linkedSetOf()) { it.localProductId }
                    requests.forEach { request ->
                        val key = ProductImageUiKey(request.localProductId, request.variant)
                        val current = _productImageStates.value[key]
                        updateProductImageState(
                            key,
                            ProductImageUiState(
                                status = ProductImageUiStatus.LOADING,
                                bytes = current
                                    ?.takeIf { it.versionId == request.expectedVersionId }
                                    ?.bytes,
                                versionId = request.expectedVersionId
                            )
                        )
                    }
                    val generation = productImageScopeGeneration
                    val items = try {
                        productImageService.loadBatch(requests)
                    } catch (error: ProductImageException) {
                        requests.map { request ->
                            ProductImageBatchItem(request, errorCode = error.code)
                        }
                    } finally {
                        inFlightVisibleThumbProductIds = emptySet()
                    }
                    items.forEach { item ->
                        val key = ProductImageUiKey(
                            item.request.localProductId,
                            item.request.variant
                        )
                        if (visibleThumbVersions[item.request.localProductId] ==
                            item.request.expectedVersionId
                        ) {
                            applyProductImageBatchItem(
                                key,
                                item.request.expectedVersionId,
                                generation,
                                item
                            )
                        }
                    }
                }
            } finally {
                visibleThumbBatchJob = null
                if (pendingVisibleThumbs.isNotEmpty()) scheduleVisibleThumbBatch()
            }
        }
    }

    private fun applyProductImageBatchItem(
        key: ProductImageUiKey,
        expectedVersionId: String?,
        generation: Long,
        item: ProductImageBatchItem,
        completedMutation: Boolean = false
    ) {
        if (generation != productImageScopeGeneration ||
            (!completedMutation && productImageMutationJobs[key.productId]?.isActive == true) ||
            !desiredProductImageVersions.containsKey(key) ||
            desiredProductImageVersions[key] != expectedVersionId
        ) {
            return
        }
        when (val result = item.result) {
            ProductImageLoadResult.Absent ->
                updateProductImageState(key, ProductImageUiState(ProductImageUiStatus.ABSENT))

            is ProductImageLoadResult.Ready -> updateProductImageState(
                key,
                ProductImageUiState(
                    status = ProductImageUiStatus.READY,
                    bytes = result.bytes,
                    versionId = result.versionId,
                    source = result.source,
                    mutationPhase = ProductImageMutationPhase.COMPLETED.takeIf {
                        completedMutation
                    }
                )
            )

            null -> {
                val current = _productImageStates.value[key]
                updateProductImageState(
                    key,
                    ProductImageUiState(
                        status = ProductImageUiStatus.ERROR,
                        bytes = current?.takeIf { it.versionId == expectedVersionId }?.bytes,
                        versionId = expectedVersionId,
                        errorCode = item.errorCode ?: "image_request_failed"
                    )
                )
            }
        }
    }

    private fun observeProductImageScope() {
        viewModelScope.launch {
            var previousScope: ProductImageOwnerShopScope? = null
            combine(
                merchandiseApplication.authManager.state,
                merchandiseApplication.shopContextRepository.state
            ) { auth, shopContext ->
                when (auth) {
                    AuthState.Checking -> null
                    AuthState.SignedOut,
                    is AuthState.ErrorRecoverable -> ProductImageOwnerShopScope("", null)
                    is AuthState.SignedIn -> {
                        if (
                            shopContext.ownerUserId != auth.userId ||
                            !shopContext.localAccessAllowed ||
                            // A missing selection during checking/retry is not a confirmed switch to legacy.
                            (shopContext.selectedShop==null && !shopContext.syncAllowed)
                        ) {
                            null
                        } else {
                            ProductImageOwnerShopScope(auth.userId, shopContext.activeShopId)
                        }
                    }
                }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { currentScope ->
                    val oldScope = previousScope
                    previousScope = currentScope
                    currentProductImageScope = currentScope
                    if (oldScope != currentScope) previewAnchor = null
                    if (oldScope == null) {
                        if (currentScope.accountId.isNotBlank()) {
                            recoverPendingStagedProductImages(
                                currentScope.accountId,
                                currentScope.shopId
                            )
                        }
                        return@collect
                    }
                    if (oldScope == currentScope) return@collect
                    lastSavedProductId.value=null
                    if (oldScope.accountId.isBlank() && currentScope.accountId.isNotBlank()) {
                        productImageScopeGeneration += 1
                        _productImageScopeEpoch.value = productImageScopeGeneration
                        storefrontPublicationsByRemoteId.clear()
                        storefrontKnownUnpublishedRemoteIds.clear()
                        _storefrontListFilter.value = StorefrontListFilter.ALL
                        _storefrontFilteredProductIds.value = null
                        _storefrontFilterLoading.value = false
                        _storefrontSummaries.value = emptyMap()
                        _storefrontImportSummary.value = null
                        val sameQualifiedLocalDraft = productEditorLocalOwner == currentScope.accountId &&
                            localEditorAuthorityObservation().let { it.owner == currentScope.accountId && it.shopId == currentScope.shopId }
                        if (_productEditorTarget.value != null && !sameQualifiedLocalDraft) {
                            _productEditorTarget.value = null
                            productEditorBaseline = null
                            dismissProductEditorDraftReview()
                            _productEditorRemoteChanged.value = false
                        }
                        clearStorefrontEditor()
                        recoverPendingStagedProductImages(
                            currentScope.accountId,
                            currentScope.shopId
                        )
                        return@collect
                    }

                    productImageScopeGeneration += 1
                    _productImageScopeEpoch.value = productImageScopeGeneration
                    productEditorSaveJob?.cancel()
                    productEditorSaveJob = null
                    _productEditorTarget.value = null
                    productEditorBaseline = null
                    dismissProductEditorDraftReview()
                    _productEditorRemoteChanged.value = false
                    _productEditorOperationState.value = ProductEditorOperationState.Idle
                    storefrontPublicationsByRemoteId.clear()
                    storefrontKnownUnpublishedRemoteIds.clear()
                    _storefrontListFilter.value = StorefrontListFilter.ALL
                    _storefrontFilteredProductIds.value = null
                    _storefrontFilterLoading.value = false
                    _storefrontSummaries.value = emptyMap()
                    _storefrontImportSummary.value = null
                    clearStorefrontEditor()
                    clearStagedProductImage(deleteFile = true)
                    pendingStagedImageStore.clear().forEach(::deleteStagedImageFile)
                    pendingStagedProductImages.values.forEach(::deleteStagedImageFile)
                    pendingStagedProductImages.clear()
                    val jobsToJoin = buildSet {
                        addAll(productImageLoadJobs.values)
                        addAll(productImageMutationJobs.values)
                        visibleThumbBatchJob?.let { add(it) }
                    }
                    jobsToJoin.forEach(Job::cancel)
                    productImageLoadJobs.clear()
                    productImageMutationJobs.clear()
                    failedProductImageRollbackStates.clear()
                    visibleThumbBatchJob?.cancel()
                    visibleThumbBatchJob = null
                    inFlightVisibleThumbProductIds = emptySet()
                    desiredProductImageVersions.clear()
                    visibleThumbVersions.clear()
                    pendingVisibleThumbs.clear()
                    _productImageStates.value = emptyMap()

                    jobsToJoin.joinAll()

                    val oldAccountId = oldScope.accountId
                    if (oldAccountId.isNotBlank()) {
                        try {
                            val oldShopOnly = oldScope.shopId.takeIf {
                                currentScope.accountId == oldAccountId &&
                                    currentScope.accountId.isNotBlank()
                            }
                            productImageService.purgeScope(oldAccountId, oldShopOnly)
                        } catch (_: ProductImageException) {
                            // Separazione memoria immediata; purge disco best-effort.
                        }
                    }
                }
        }
    }

    private fun updateProductImageState(key: ProductImageUiKey, state: ProductImageUiState) {
        _productImageStates.update { current -> current + (key to state) }
    }

    private fun cancelProductImageLoadsForMutation(keys: List<ProductImageUiKey>) {
        keys.mapNotNull(productImageLoadJobs::remove).toSet().forEach(Job::cancel)
        keys.forEach(desiredProductImageVersions::remove)
    }

    private fun restoreProductImageStates(
        states: Map<ProductImageUiKey, ProductImageUiState?>
    ) {
        _productImageStates.update { current ->
            states.entries.fold(current) { restored, (key, state) ->
                if (state == null) restored - key else restored + (key to state)
            }
        }
    }

    private val _supplierInputText = MutableStateFlow("")
    val supplierInputText: StateFlow<String> = _supplierInputText.asStateFlow()

    fun onSupplierSearchQueryChanged(query: String) {
        _supplierInputText.value = query
    }

    val suppliers: StateFlow<List<Supplier>> = localReadGate.observe(emptyList<Supplier>()) {
        _supplierInputText.debounce(300L).distinctUntilChanged()
            .flatMapLatest { query -> repository.observeSuppliersForHubSearch(query) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _categoryInputText = MutableStateFlow("")
    val categoryInputText: StateFlow<String> = _categoryInputText.asStateFlow()

    fun onCategorySearchQueryChanged(query: String) {
        _categoryInputText.value = query
    }

    val categories: StateFlow<List<Category>> = localReadGate.observe(emptyList<Category>()) {
        _categoryInputText.debounce(300L).distinctUntilChanged()
            .flatMapLatest { query -> repository.observeCategoriesForHubSearch(query) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private var pendingPriceHistory: List<ImportPriceHistoryEntry> = emptyList()
    private var pendingSupplierNames: Set<String> = emptySet()
    private var pendingCategoryNames: Set<String> = emptySet()
    private var pendingTempSuppliers: Map<Long, String> = emptyMap()
    private var pendingTempCategories: Map<Long, String> = emptyMap()
    private var pendingPriceHistoryRepresentsFullDatabase: Boolean = false
    private var pendingImportDiagnostics: ImportApplyDiagnostics? = null
    private var pendingDbSnapshotFingerprint: ImportDatasetFingerprint? = null
    private var activePreviewId: Long? = null
    private var nextPreviewId = 1L
    private var nextPendingSupplierTempId = -1L
    private var nextPendingCategoryTempId = -1L

    private fun analysisErrorMessage(context: Context, throwable: Throwable): String {
        return resolveExcelFileErrorMessage(
            context = context,
            throwable = throwable,
            unknownFallbackResId = R.string.error_data_analysis_generic
        )
    }

    private fun importErrorMessage(context: Context, throwable: Throwable): String {
        return resolveExcelFileErrorMessage(
            context = context,
            throwable = throwable,
            unknownFallbackResId = R.string.error_import_generic
        )
    }

    private fun exportErrorMessage(context: Context, throwable: Throwable): String {
        return when (throwable) {
            is OutOfMemoryError -> context.getString(R.string.error_file_too_large_or_complex)
            is SecurityException, is IOException ->
                context.getString(R.string.error_file_access_denied)
            else -> context.getString(R.string.error_export_generic)
        }
    }

    private fun updateExportUiState(snapshot: ExportProgressSnapshot) {
        _exportUiState.value = ExportUiState(
            inProgress = true,
            message = snapshot.message,
            progress = snapshot.progress
        )
    }

    private fun clearExportUiState() {
        _exportUiState.value = ExportUiState()
    }

    fun selectHubTab(tab: DatabaseHubTab) {
        _selectedHubTab.value = tab
    }

    fun onCatalogQueryChanged(kind: CatalogEntityKind, query: String) {
        when (kind) {
            CatalogEntityKind.SUPPLIER -> _supplierCatalogQuery.value = query
            CatalogEntityKind.CATEGORY -> _categoryCatalogQuery.value = query
        }
    }

    fun retryCatalogSection(kind: CatalogEntityKind) {
        refreshCatalogSection(kind)
    }

    private fun allocatePreviewId(): Long = nextPreviewId++

    private fun updatePendingTempCounters() {
        nextPendingSupplierTempId = (pendingTempSuppliers.keys.minOrNull() ?: 0L) - 1L
        nextPendingCategoryTempId = (pendingTempCategories.keys.minOrNull() ?: 0L) - 1L
    }

    private fun publishPreviewAnalysis(
        analysis: ImportAnalysis,
        pendingPriceHistory: List<ImportPriceHistoryEntry> = emptyList(),
        pendingSupplierNames: Set<String> = emptySet(),
        pendingCategoryNames: Set<String> = emptySet(),
        pendingTempSuppliers: Map<Long, String> = emptyMap(),
        pendingTempCategories: Map<Long, String> = emptyMap(),
        priceHistoryRepresentsFullDatabase: Boolean = false,
        diagnostics: ImportApplyDiagnostics? = null,
        navigationOrigin: ImportNavOrigin = ImportNavOrigin.HOME
    ) {
        _importNavigationOrigin.value = navigationOrigin
        _importAnalysisResult.value = analysis
        this.pendingPriceHistory = pendingPriceHistory
        this.pendingSupplierNames = pendingSupplierNames
        this.pendingCategoryNames = pendingCategoryNames
        this.pendingTempSuppliers = pendingTempSuppliers
        this.pendingTempCategories = pendingTempCategories
        this.pendingPriceHistoryRepresentsFullDatabase = priceHistoryRepresentsFullDatabase
        this.pendingImportDiagnostics = diagnostics
        updatePendingTempCounters()
        val previewId = allocatePreviewId()
        activePreviewId = previewId
        _importFlowState.value = ImportFlowState.PreviewReady(previewId)
    }

    private fun clearPendingImportState(clearAnalysisResult: Boolean) {
        if (clearAnalysisResult) {
            _importAnalysisResult.value = null
            _importNavigationOrigin.value = ImportNavOrigin.HOME
        }
        pendingPriceHistory = emptyList()
        pendingSupplierNames = emptySet()
        pendingCategoryNames = emptySet()
        pendingTempSuppliers = emptyMap()
        pendingTempCategories = emptyMap()
        pendingPriceHistoryRepresentsFullDatabase = false
        pendingImportDiagnostics = null
        pendingDbSnapshotFingerprint = null
        activePreviewId = null
        nextPendingSupplierTempId = -1L
        nextPendingCategoryTempId = -1L
    }

    fun cancelImportPreview() {
        val previewId = activePreviewId
        clearPendingImportState(clearAnalysisResult = true)
        _importFlowState.value = if (previewId != null) {
            ImportFlowState.Cancelled(previewId)
        } else {
            ImportFlowState.Idle
        }
    }

    fun dismissImportPreview() {
        clearPendingImportState(clearAnalysisResult = true)
        _importFlowState.value = ImportFlowState.Idle
    }

    private fun markPreviewLoading() {
        _importFlowState.value = ImportFlowState.PreviewLoading
    }

    private fun markPreviewError(message: String) {
        _importFlowState.value = ImportFlowState.Error(
            previewId = activePreviewId,
            message = message,
            occurredDuringApply = false
        )
    }

    suspend fun resolveImportPreviewSupplierId(name: String): Long? {
        val normalizedName = name.trim()
        if (normalizedName.isBlank()) return null
        repository.findSupplierByName(normalizedName)?.let { return it.id }
        pendingTempSuppliers.entries.firstOrNull { (_, value) ->
            value.equals(normalizedName, ignoreCase = true)
        }?.let { return it.key }

        val tempId = nextPendingSupplierTempId--
        pendingTempSuppliers = pendingTempSuppliers + (tempId to normalizedName)
        return tempId
    }

    suspend fun resolveImportPreviewCategoryId(name: String): Long? {
        val normalizedName = name.trim()
        if (normalizedName.isBlank()) return null
        repository.findCategoryByName(normalizedName)?.let { return it.id }
        pendingTempCategories.entries.firstOrNull { (_, value) ->
            value.equals(normalizedName, ignoreCase = true)
        }?.let { return it.key }

        val tempId = nextPendingCategoryTempId--
        pendingTempCategories = pendingTempCategories + (tempId to normalizedName)
        return tempId
    }

    suspend fun getSupplierDisplayName(id: Long?): String? {
        if (id == null) return null
        if (id < 0L) return pendingTempSuppliers[id]
        return getSupplierById(id)?.name
    }

    suspend fun getCategoryDisplayName(id: Long?): String? {
        if (id == null) return null
        if (id < 0L) return pendingTempCategories[id]
        return getCategoryById(id)?.name
    }

    fun setFilter(text: String) {
        previewAnchor = null
        MobileSyncInteractionTestHooks.emit(Event.FILTER_INPUT, detail = text)
        _filter.value = CatalogInput(localReadGate.snapshot().key, text.ifBlank { null })
    }

    private fun catalogSectionState(
        kind: CatalogEntityKind,
        queryFlow: StateFlow<String>,
        refreshFlow: StateFlow<Int>
    ): StateFlow<CatalogSectionUiState> {
        val debouncedQuery = queryFlow
            .debounce(250L)
            .distinctUntilChanged()

        return localReadGate.observe(CatalogSectionUiState(isLoading = true)) {
          combine(debouncedQuery, refreshFlow) { query, _ -> query }
            .flatMapLatest { query ->
                val trimmedQuery = query.trim().takeIf { it.isNotEmpty() }
                repository.observeCatalogItems(kind, trimmedQuery)
                    .map { items ->
                        CatalogSectionUiState(query = query, isLoading = false, items = items)
                    }
                    .onStart {
                        emit(CatalogSectionUiState(query = query, isLoading = true))
                    }
                    .catch { throwable ->
                        Log.e("DATABASE_HUB", "Unable to load catalog section: $kind", throwable)
                        emit(
                            CatalogSectionUiState(
                                query = query,
                                isLoading = false,
                                errorMessage = catalogLoadErrorMessage(kind)
                            )
                        )
                    }
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = CatalogSectionUiState(isLoading = true)
        )
    }

    private fun refreshCatalogSection(kind: CatalogEntityKind) {
        when (kind) {
            CatalogEntityKind.SUPPLIER -> _supplierCatalogRefresh.value += 1
            CatalogEntityKind.CATEGORY -> _categoryCatalogRefresh.value += 1
        }
    }

    private fun catalogEntityLabel(kind: CatalogEntityKind): String =
        appContext.getString(
            when (kind) {
                CatalogEntityKind.SUPPLIER -> R.string.database_catalog_entity_supplier
                CatalogEntityKind.CATEGORY -> R.string.database_catalog_entity_category
            }
        )

    private fun catalogLoadErrorMessage(kind: CatalogEntityKind): String =
        appContext.getString(
            when (kind) {
                CatalogEntityKind.SUPPLIER -> R.string.database_suppliers_load_failed
                CatalogEntityKind.CATEGORY -> R.string.database_categories_load_failed
            }
        )

    private fun catalogOperationErrorMessage(
        kind: CatalogEntityKind,
        throwable: Throwable
    ): String = when (throwable) {
        is CatalogTextValidationException ->
            appContext.catalogTextErrorMessage(throwable.rejection)

        is CatalogBlankNameException -> appContext.getString(
            R.string.database_catalog_name_required,
            catalogEntityLabel(kind)
        )

        is CatalogNameConflictException -> appContext.getString(
            R.string.database_catalog_name_exists,
            catalogEntityLabel(kind)
        )

        is CatalogEntityInUseException -> appContext.resources.getQuantityString(
            R.plurals.database_catalog_delete_requires_resolution,
            throwable.productCount,
            catalogEntityLabel(kind),
            throwable.productCount
        )

        is CatalogInvalidReplacementException -> appContext.getString(
            R.string.database_catalog_replacement_invalid,
            catalogEntityLabel(kind)
        )

        is CatalogNotFoundException -> appContext.getString(
            R.string.database_catalog_item_missing,
            catalogEntityLabel(kind)
        )

        else -> appContext.getString(
            R.string.database_catalog_operation_failed,
            catalogEntityLabel(kind)
        )
    }

    private fun catalogDeleteSuccessMessage(
        kind: CatalogEntityKind,
        result: CatalogDeleteResult
    ): String = when (result.strategy) {
        CatalogDeleteStrategy.DeleteIfUnused -> appContext.getString(
            R.string.database_catalog_deleted,
            catalogEntityLabel(kind)
        )

        is CatalogDeleteStrategy.ReplaceWithExisting,
        is CatalogDeleteStrategy.CreateNewAndReplace -> appContext.resources.getQuantityString(
            R.plurals.database_catalog_deleted_reassigned,
            result.affectedProducts,
            catalogEntityLabel(kind),
            result.affectedProducts,
            result.replacementName.orEmpty()
        )

        CatalogDeleteStrategy.ClearAssignments -> appContext.resources.getQuantityString(
            R.plurals.database_catalog_deleted_cleared,
            result.affectedProducts,
            catalogEntityLabel(kind),
            result.affectedProducts
        )
    }

    private suspend fun <T> runCatalogMutation(
        kind: CatalogEntityKind,
        successMessage: (T) -> String,
        action: suspend () -> T
    ): T? = try {
        val result = action()
        _uiState.value = UiState.Success(successMessage(result))
        result
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) {
            throw throwable
        }
        throwable.printStackTrace()
        _uiState.value = UiState.Error(catalogOperationErrorMessage(kind, throwable))
        null
    }

    private val _importAnalysisResult = MutableStateFlow<ImportAnalysis?>(null)
    val importAnalysisResult: StateFlow<ImportAnalysis?> = _importAnalysisResult.asStateFlow()

    private val _importNavigationOrigin = MutableStateFlow(ImportNavOrigin.HOME)
    val importNavigationOrigin: StateFlow<ImportNavOrigin> = _importNavigationOrigin.asStateFlow()

    fun startSmartImport(context: Context, uri: Uri, navigationOrigin: ImportNavOrigin = ImportNavOrigin.DATABASE) {
        if (importFlowState.value is ImportFlowState.Applying) return
        viewModelScope.launch {
            var fullImportLockAcquired = false
            try {
                when (val outcome = withContext(Dispatchers.IO) {
                    analyzeSmartImportWorkbook(
                        context = context,
                        uri = uri,
                        repository = repository,
                        loadCurrentDbProducts = {
                            if (!importMutex.tryLock()) {
                                throw FullImportAlreadyInProgressException()
                            }
                            fullImportLockAcquired = true
                            prepareSmartFullImportAnalysis(context, uri)
                        }
                    )
                }) {
                    SmartImportWorkbookOutcome.SingleSheet -> startImportAnalysis(context, uri, navigationOrigin)
                    is SmartImportWorkbookOutcome.FullDatabaseAnalyzed ->
                        finalizeFullImportAnalysisSuccess(outcome.result, navigationOrigin)
                }
            } catch (_: FullImportAlreadyInProgressException) {
                return@launch
            } catch (e: CancellationException) {
                if (fullImportLockAcquired) {
                    handleSmartFullImportCancelled()
                }
                throw e
            } catch (e: OutOfMemoryError) {
                if (fullImportLockAcquired) {
                    handleSmartFullImportFailure(context, e)
                } else {
                    e.printStackTrace()
                    clearPendingImportState(clearAnalysisResult = true)
                    val userMessage = analysisErrorMessage(context, e)
                    _uiState.value = UiState.Error(userMessage)
                    markPreviewError(userMessage)
                }
            } catch (e: Exception) {
                if (fullImportLockAcquired) {
                    handleSmartFullImportFailure(context, e)
                } else {
                    handleImportAnalysisError(context, e)
                }
            } finally {
                if (fullImportLockAcquired) {
                    importMutex.unlock()
                }
            }
        }
    }

    private suspend fun prepareSmartFullImportAnalysis(
        context: Context,
        uri: Uri
    ): List<Product> {
        clearPendingImportState(clearAnalysisResult = true)
        markPreviewLoading()
        withContext(Dispatchers.Main) {
            _uiState.value = UiState.Loading(
                message = context.getString(R.string.import_loading_file),
                progress = 5
            )
        }

        Log.d("DB_IMPORT", "FULL_IMPORT START uri=$uri")

        withContext(Dispatchers.Main) {
            _uiState.value = UiState.Loading(
                message = context.getString(R.string.import_fetching_db),
                progress = 55
            )
        }
        val dbSnapshot = loadFullImportDbSnapshot()
        pendingDbSnapshotFingerprint = dbSnapshot.fingerprint

        withContext(Dispatchers.Main) {
            _uiState.value = UiState.Loading(
                message = context.getString(R.string.import_analyzing),
                progress = 85
            )
        }

        return dbSnapshot.products
    }

    private suspend fun loadFullImportDbSnapshot(): FullImportDbSnapshot {
        val products = repository.getAllProducts()
        val productDetails = repository.getAllProductsWithDetails()
        val suppliers = repository.getAllSuppliers()
        val categories = repository.getAllCategories()
        val priceHistoryRows = repository.getAllPriceHistoryRows()
        return FullImportDbSnapshot(
            products = products,
            fingerprint = buildDatabaseSnapshotFingerprint(
                products = productDetails,
                suppliers = suppliers,
                categories = categories,
                priceHistoryRows = priceHistoryRows
            )
        )
    }

    private fun buildImportApplyDiagnostics(
        importResult: com.example.merchandisecontrolsplitview.util.FullDbImportStreamingResult
    ): ImportApplyDiagnostics? {
        val dbSnapshot = pendingDbSnapshotFingerprint ?: return null
        val importFingerprint = importResult.datasetFingerprint
        return ImportApplyDiagnostics(
            fileProductCount = importFingerprint.productCount,
            fileSupplierCount = importFingerprint.supplierCount,
            fileCategoryCount = importFingerprint.categoryCount,
            filePriceHistoryCount = importFingerprint.priceHistoryCount,
            dbProductCountBefore = dbSnapshot.productCount,
            dbSupplierCountBefore = dbSnapshot.supplierCount,
            dbCategoryCountBefore = dbSnapshot.categoryCount,
            dbPriceHistoryCountBefore = dbSnapshot.priceHistoryCount,
            importFingerprintShort = importFingerprint.fingerprintShort,
            dbSnapshotFingerprintShort = dbSnapshot.fingerprintShort
        )
    }

    private fun logFullImportSuccess(
        importResult: com.example.merchandisecontrolsplitview.util.FullDbImportStreamingResult,
        diagnostics: ImportApplyDiagnostics?
    ) {
        val diagnosticsLog = diagnostics?.let {
            "fileProductCount=${it.fileProductCount} " +
                "fileSupplierCount=${it.fileSupplierCount} " +
                "fileCategoryCount=${it.fileCategoryCount} " +
                "filePriceHistoryCount=${it.filePriceHistoryCount} " +
                "dbProductCountBefore=${it.dbProductCountBefore} " +
                "dbSupplierCountBefore=${it.dbSupplierCountBefore} " +
                "dbCategoryCountBefore=${it.dbCategoryCountBefore} " +
                "dbPriceHistoryCountBefore=${it.dbPriceHistoryCountBefore} " +
                "importFingerprintShort=${it.importFingerprintShort} " +
                "dbSnapshotFingerprintShort=${it.dbSnapshotFingerprintShort} " +
                "classificazione_risultato=${it.resultClassification}"
        }.orEmpty()
        Log.d(
            "DB_IMPORT",
            "FULL_IMPORT SUCCESS products=${importResult.productsRowCount} " +
                "suppliers=${importResult.supplierRowCount} " +
                "categories=${importResult.categoryRowCount} " +
                "priceHistory=${importResult.hasPriceHistorySheet} " +
                diagnosticsLog
        )
    }

    private suspend fun finalizeFullImportAnalysisSuccess(
        importResult: com.example.merchandisecontrolsplitview.util.FullDbImportStreamingResult,
        navigationOrigin: ImportNavOrigin
    ) {
        val diagnostics = buildImportApplyDiagnostics(importResult)
        publishPreviewAnalysis(
            analysis = importResult.analysis.analysis,
            pendingPriceHistory = importResult.pendingPriceHistory,
            pendingSupplierNames = importResult.pendingSupplierNames,
            pendingCategoryNames = importResult.pendingCategoryNames,
            pendingTempSuppliers = importResult.analysis.pendingSuppliers,
            pendingTempCategories = importResult.analysis.pendingCategories,
            diagnostics = diagnostics,
            navigationOrigin = navigationOrigin
        )
        _uiState.value = UiState.Idle
        logFullImportSuccess(importResult, diagnostics)
    }

    private suspend fun handleSmartFullImportCancelled() {
        cancelImportPreview()
        _uiState.value = UiState.Idle
        Log.w("DB_IMPORT", "FULL_IMPORT CANCELLED")
    }

    private suspend fun handleSmartFullImportFailure(
        context: Context,
        throwable: Throwable
    ) {
        clearPendingImportState(clearAnalysisResult = true)
        val userMessage = analysisErrorMessage(context, throwable)
        _uiState.value = UiState.Error(userMessage)
        markPreviewError(userMessage)
        Log.e("DB_IMPORT", "FULL_IMPORT FAILED message=$userMessage", throwable)
    }

    fun startImportAnalysis(
        context: Context,
        uri: Uri,
        navigationOrigin: ImportNavOrigin = ImportNavOrigin.HOME
    ) {
        if (importFlowState.value is ImportFlowState.Applying) return
        clearPendingImportState(clearAnalysisResult = true)
        markPreviewLoading()
        _uiState.value = UiState.Loading(message = context.getString(R.string.import_loading_file), progress = 5)
        viewModelScope.launch {
            try {
                val (normalizedHeader, dataRows) = parseImportFile(context, uri)
                if (!validateImportFile(context, normalizedHeader, dataRows)) return@launch

                _uiState.value = UiState.Loading(message = context.getString(R.string.import_mapping_rows), progress = 30)

                val currentDbProducts = fetchCurrentDatabaseProducts()

                _uiState.value = UiState.Loading(message = context.getString(R.string.import_analyzing), progress = 85)

                val chunks = buildChunkedRows(normalizedHeader, dataRows)
                val analysis = analyzeImportStreaming(context, chunks, currentDbProducts)

                publishPreviewAnalysis(
                    analysis = analysis.analysis,
                    pendingTempSuppliers = analysis.pendingSuppliers,
                    pendingTempCategories = analysis.pendingCategories,
                    navigationOrigin = navigationOrigin
                )
                _uiState.value = UiState.Idle
            } catch (e: OutOfMemoryError) {
                e.printStackTrace()
                clearPendingImportState(clearAnalysisResult = true)
                val userMessage = analysisErrorMessage(context, e)
                _uiState.value = UiState.Error(userMessage)
                markPreviewError(userMessage)
            } catch (e: Exception) {
                handleImportAnalysisError(context, e)
            }
        }
    }

    private suspend fun parseImportFile(
        context: Context,
        uri: Uri
    ): Pair<List<String>, List<List<String>>> {
        val (normalizedHeader, dataRows, _) = withContext(Dispatchers.IO) {
            readAndAnalyzeExcel(context, uri)
        }
        return normalizedHeader to dataRows
    }

    private fun validateImportFile(
        context: Context,
        normalizedHeader: List<String>,
        dataRows: List<List<String>>
    ): Boolean {
        if (normalizedHeader.isEmpty() || dataRows.isEmpty()) {
            val userMessage = context.getString(R.string.error_file_empty_or_invalid)
            _uiState.value = UiState.Error(userMessage)
            markPreviewError(userMessage)
            return false
        }
        return true
    }

    private suspend fun fetchCurrentDatabaseProducts(): List<Product> {
        _uiState.value = UiState.Loading(message = appContext.getString(R.string.import_fetching_db), progress = 55)
        return withContext(Dispatchers.IO) {
            repository.getAllProducts()
        }
    }

    private fun buildChunkedRows(
        normalizedHeader: List<String>,
        dataRows: List<List<String>>
    ): Sequence<List<Map<String, String>>> {
        return sequence {
            val seq = dataRows.asSequence().map { row ->
                normalizedHeader.mapIndexed { index, headerKey ->
                    headerKey to (row.getOrNull(index) ?: "")
                }.toMap()
            }
            for (block in seq.chunked(1000)) yield(block)
        }
    }

    private suspend fun analyzeImportStreaming(
        context: Context,
        chunks: Sequence<List<Map<String, String>>>,
        currentDbProducts: List<Product>
    ): ImportAnalyzer.DeferredRelationImportAnalysis {
        return withContext(Dispatchers.Default) {
            ImportAnalyzer.analyzeStreamingDeferredRelations(
                context = context,
                currentDbProducts = currentDbProducts,
                repository = repository
            ) { consumer ->
                chunks.forEach { chunk -> chunk.forEach(consumer) }
            }
        }
    }

    private fun handleImportAnalysisError(context: Context, e: Exception) {
        e.printStackTrace()
        clearPendingImportState(clearAnalysisResult = true)
        val userMessage = analysisErrorMessage(context, e)
        _uiState.value = UiState.Error(userMessage)
        markPreviewError(userMessage)
    }

    fun clearImportAnalysis() {
        when (importFlowState.value) {
            is ImportFlowState.Applying -> Unit
            is ImportFlowState.PreviewReady,
            is ImportFlowState.PreviewLoading -> cancelImportPreview()
            else -> dismissImportPreview()
        }
    }

    /**
     * Dopo un errore in fase di apply: torna a preview senza perdere l’analisi (task 044C).
     */
    fun recoverImportPreviewAfterApplyError() {
        val previewId = activePreviewId
        if (previewId != null && _importAnalysisResult.value != null) {
            _importFlowState.value = ImportFlowState.PreviewReady(previewId)
        }
        _uiState.value = UiState.Idle
    }

    fun importProducts(
        previewId: Long,
        newProducts: List<Product>,
        updatedProducts: List<ProductUpdate>,
        context: Context
    ) {
        val hasMatchingPreview = when (val state = importFlowState.value) {
            is ImportFlowState.PreviewReady -> state.previewId == previewId
            is ImportFlowState.Error -> state.previewId == previewId
            else -> false
        }
        if (!hasMatchingPreview || activePreviewId != previewId) {
            val message = context.getString(R.string.import_preview_invalidated)
            _uiState.value = UiState.Error(message)
            _importFlowState.value = ImportFlowState.Error(
                previewId = activePreviewId,
                message = message,
                occurredDuringApply = false
            )
            return
        }
        if (newProducts.isEmpty() && updatedProducts.isEmpty()) {
            val message = context.getString(R.string.import_no_valid_rows_to_apply)
            _uiState.value = UiState.Error(message)
            _importFlowState.value = ImportFlowState.Error(
                previewId = previewId,
                message = message,
                occurredDuringApply = false
            )
            return
        }

        val importRequest = ImportApplyRequest(
            newProducts = newProducts,
            updatedProducts = updatedProducts,
            pendingSupplierNames = pendingSupplierNames.toSet(),
            pendingCategoryNames = pendingCategoryNames.toSet(),
            pendingTempSuppliers = pendingTempSuppliers.toMap(),
            pendingTempCategories = pendingTempCategories.toMap(),
            pendingPriceHistory = pendingPriceHistory.toList(),
            priceHistoryRepresentsFullDatabase = pendingPriceHistoryRepresentsFullDatabase,
            diagnostics = pendingImportDiagnostics
        )
        _importFlowState.value = ImportFlowState.Applying(previewId)

        _uiState.value = UiState.Loading(
            message = context.getString(R.string.import_applying_changes),
            progress = 90
        )

        viewModelScope.launch {
            Log.d(
                "DB_IMPORT",
                "APPLY_IMPORT START previewId=$previewId new=${newProducts.size} updated=${updatedProducts.size}"
            )

            try {
                when (val outcome = withContext(Dispatchers.IO) {
                    repository.applyImport(importRequest)
                }) {
                    ImportApplyResult.Success -> {
                        _uiState.value = UiState.Loading(
                            message = context.getString(R.string.import_applying_changes),
                            progress = 98
                        )

                        Log.d("DB_IMPORT", "APPLY_IMPORT SUCCESS previewId=$previewId")
                        val storefrontSummary = buildStorefrontImportSummary(
                            internalProductsUpdated = newProducts.size + updatedProducts.size,
                            updatedProducts = updatedProducts
                        )
                        _storefrontImportSummary.value = storefrontSummary
                        _importFlowState.value = ImportFlowState.Success(previewId)
                        _uiState.value = UiState.Idle
                    }
                    ImportApplyResult.AlreadyRunning -> {
                        val userMessage = context.getString(R.string.operation_in_progress)
                        _uiState.value = UiState.Error(userMessage)
                        _importFlowState.value = ImportFlowState.Error(
                            previewId = previewId,
                            message = userMessage,
                            occurredDuringApply = true
                        )
                    }
                    is ImportApplyResult.Failure -> {
                        val userMessage = importErrorMessage(context, outcome.cause)
                        _uiState.value = UiState.Error(userMessage)
                        _importFlowState.value = ImportFlowState.Error(
                            previewId = previewId,
                            message = userMessage,
                            occurredDuringApply = true
                        )
                        Log.e("DB_IMPORT", "APPLY_IMPORT FAILED previewId=$previewId", outcome.cause)
                    }
                }
            } catch (e: CancellationException) {
                val userMessage = importErrorMessage(context, e)
                _uiState.value = UiState.Error(userMessage)
                _importFlowState.value = ImportFlowState.Error(
                    previewId = previewId,
                    message = userMessage,
                    occurredDuringApply = true
                )
                Log.e("DB_IMPORT", "APPLY_IMPORT CANCELLED previewId=$previewId", e)
            } catch (e: Exception) {
                val userMessage = importErrorMessage(context, e)
                _uiState.value = UiState.Error(userMessage)
                _importFlowState.value = ImportFlowState.Error(
                    previewId = previewId,
                    message = userMessage,
                    occurredDuringApply = true
                )
                Log.e("DB_IMPORT", "APPLY_IMPORT FAILED previewId=$previewId", e)
            }
        }
    }

    private suspend fun buildStorefrontImportSummary(
        internalProductsUpdated: Int,
        updatedProducts: List<ProductUpdate>
    ): StorefrontImportSummary {
        if (!storefrontEnabled || updatedProducts.isEmpty()) {
            return StorefrontImportSummary(internalProductsUpdated, 0)
        }
        val productsById = updatedProducts.associateBy { it.newProduct.id }
        val remoteIds = try {
            repository.getSyncedProductRemoteIds(productsById.keys.toList())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
        val summariesByRemoteId = linkedMapOf<String, StorefrontPublicationListSummary>()
        val scope = storefrontScopeProvider()
        val generation = productImageScopeGeneration
        if (scope != null && storefrontNetworkAvailable()) {
            for (chunk in remoteIds.values.distinct().chunked(100)) {
                val response = storefrontRemote.readSummary(
                    shopId = scope.second,
                    filter = StorefrontSummaryFilter.ALL,
                    sourceProductIds = chunk,
                    pageSize = 100
                ).getOrNull()
                if (response?.ok != true || !storefrontScopeStillCurrent(
                        scope,
                        generation
                    )
                ) break
                response.rows.associateByTo(
                    summariesByRemoteId,
                    StorefrontPublicationListSummary::sourceProductId
                )
            }
        }
        productsById.keys.forEach { localId ->
            val remoteId = remoteIds[localId] ?: return@forEach
            if (remoteId !in summariesByRemoteId) {
                storefrontPublicationsByRemoteId[remoteId]?.let { publication ->
                    summariesByRemoteId[remoteId] = StorefrontPublicationListSummary(
                        sourceProductId = publication.sourceProductId,
                        status = publication.status,
                        publicName = publication.publicName,
                        publicPrice = publication.publicPrice
                    )
                }
            }
        }
        val different = countStorefrontImportDifferences(
            updatedProducts,
            remoteIds,
            summariesByRemoteId
        )
        return StorefrontImportSummary(internalProductsUpdated, different)
    }

    fun exportDatabase(
        context: Context,
        uri: Uri,
        selection: ExportSheetSelection
    ) {
        if (selection.isEmpty || !exportMutex.tryLock()) return

        val progressTracker = ExportProgressTracker(context, selection)
        updateExportUiState(progressTracker.preparing())

        viewModelScope.launch {
            try {
                val schema = buildDatabaseExportSchema(context)

                val suppliers = if (selection.suppliers) {
                    updateExportUiState(progressTracker.fetching(DatabaseExportSheet.SUPPLIERS))
                    repository.getAllSuppliers().also {
                        updateExportUiState(progressTracker.fetched(DatabaseExportSheet.SUPPLIERS))
                    }
                } else {
                    emptyList()
                }

                val categories = if (selection.categories) {
                    updateExportUiState(progressTracker.fetching(DatabaseExportSheet.CATEGORIES))
                    repository.getAllCategories().also {
                        updateExportUiState(progressTracker.fetched(DatabaseExportSheet.CATEGORIES))
                    }
                } else {
                    emptyList()
                }

                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                        writeDatabaseExportStreaming(
                            outputStream = outputStream,
                            selection = selection,
                            schema = schema,
                            suppliers = suppliers,
                            categories = categories,
                            fetchProductPage = { limit, offset ->
                                repository.getProductsWithDetailsPage(limit, offset)
                            },
                            fetchPriceHistoryPage = { limit, offset ->
                                repository.getPriceHistoryRowsPage(limit, offset)
                            },
                            onBeforeProductsSheet = {
                                if (selection.products) {
                                    updateExportUiState(progressTracker.fetching(DatabaseExportSheet.PRODUCTS))
                                }
                            },
                            onAfterFirstProductPageFetched = {
                                if (selection.products) {
                                    updateExportUiState(progressTracker.fetched(DatabaseExportSheet.PRODUCTS))
                                }
                            },
                            onBeforePriceHistorySheet = {
                                if (selection.priceHistory) {
                                    updateExportUiState(progressTracker.fetching(DatabaseExportSheet.PRICE_HISTORY))
                                }
                            },
                            onAfterFirstPriceHistoryPageFetched = {
                                if (selection.priceHistory) {
                                    updateExportUiState(progressTracker.fetched(DatabaseExportSheet.PRICE_HISTORY))
                                }
                            },
                            onSheetWritten = { sheet ->
                                updateExportUiState(progressTracker.sheetWritten(sheet))
                            }
                        )
                    } ?: throw IOException("Unable to open output stream for $uri")
                }

                updateExportUiState(progressTracker.finishing())
                _uiState.value = UiState.Success(context.getString(R.string.export_success))
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                _uiState.value = UiState.Error(exportErrorMessage(context, e))
            } catch (e: Exception) {
                _uiState.value = UiState.Error(exportErrorMessage(context, e))
            } finally {
                clearExportUiState()
                exportMutex.unlock()
            }
        }
    }

    fun addProduct(product: Product) {
        viewModelScope.launch {
            when (val result = persistProductFromEditor(product, isNewProduct = true)) {
                is ProductEditorSaveResult.Saved -> Unit
                is ProductEditorSaveResult.Failed -> _uiState.value = UiState.Error(result.message)
            }
        }
    }

    fun updateProduct(product: Product) {
        viewModelScope.launch {
            when (val result = persistProductFromEditor(product, isNewProduct = false)) {
                is ProductEditorSaveResult.Saved -> Unit
                is ProductEditorSaveResult.Failed -> _uiState.value = UiState.Error(result.message)
            }
        }
    }

    /**
     * Salvataggio atteso dall'editor: il chiamante riceve l'esito reale prima di chiudere
     * il dialog. Il repository mantiene prodotto, history e dirty marker nella stessa
     * transazione; un retry parte quindi da uno stato interamente precedente o successivo.
     */
    suspend fun saveProductFromEditor(product: Product): ProductEditorSaveResult {
        val authority = localEditorAuthorityObservation()
        if (!authority.admitted || authority.stamp == null)
            return ProductEditorSaveResult.Failed(editorMessage(R.string.catalog_conflict_scope_unavailable))
        val baseline = productEditorBaseline?.takeIf { it.id == product.id }
        if (product.id != 0L && baseline == null) {
            return ProductEditorSaveResult.Failed(editorMessage(R.string.product_editor_conflict))
        }
        return persistProductFromEditor(product, isNewProduct = product.id == 0L, baseline = baseline)
    }

    private suspend fun persistProductFromEditor(
        product: Product,
        isNewProduct: Boolean,
        baseline: Product? = null
    ): ProductEditorSaveResult {
        val expectedSession = _productEditorSessionId.value
        val expectedGeneration = productImageScopeGeneration
        val expectedAuthority = localEditorAuthorityObservation()
        val editorOwned = _productEditorTarget.value?.id == product.id
        val committed = AtomicReference<ProductEditorSaveReceipt?>(null)
        var returnedProductId: Long? = null
        fun confirmedProductId(): Long? = committed.get()?.takeIf {
            it.product.id == product.id && it.mutationId.isNotBlank()
        }?.product?.id ?: returnedProductId
        fun savedResult(productId: Long): ProductEditorSaveResult {
            // A late completion may describe a committed write, but never updates another editor/scope.
            if (!editorOwned || editorSessionCurrent(expectedSession, product.id, expectedGeneration, expectedAuthority)) {
                lastSavedProductId.value = productId
                _uiState.value = UiState.Success(editorMessage(
                    if (isNewProduct) R.string.success_product_added else R.string.success_product_updated))
            }
            return ProductEditorSaveResult.Saved(productId)
        }
        return try {
            if (isNewProduct) {
                val productId = repository.addProductAndReturnId(product)
                if (productId <= 0L) error("Inserted product id is unavailable")
                returnedProductId = productId
                MobileSyncInteractionTestHooks.emit(Event.SAVE_DURABLE_RETURN, productId)
                return savedResult(productId)
            }
            productDetailsOverrideMutex.withLock {
                if (baseline != null) repository.updateProductFromEditor(baseline, product) { receipt ->
                    // The writer invokes this immediately after its Room transaction returns on IO.
                    // Only capture immutable evidence here; Compose/Flow state remains on the caller.
                    committed.set(receipt)
                } else repository.updateProduct(product)
                returnedProductId = product.id
                MobileSyncInteractionTestHooks.emit(Event.SAVE_DURABLE_RETURN, product.id)
                if (!editorOwned || editorSessionCurrent(expectedSession, product.id, expectedGeneration, expectedAuthority)) {
                    try {
                        refreshProductDetailsOverridesLocked(listOf(product.id))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (refreshFailure: Exception) {
                        _productDetailsOverrides.update { current -> current - product.id }
                        Log.w("DB_PRODUCT_SAVE", "Product saved; details override refresh deferred", refreshFailure)
                    }
                }
            }
            savedResult(product.id)
        } catch (cancelled: CancellationException) {
            val confirmedId = confirmedProductId()
            if (confirmedId != null) {
                if (!editorOwned || editorSessionCurrent(expectedSession, product.id, expectedGeneration, expectedAuthority)) {
                    _productDetailsOverrides.update { it - product.id }
                }
                savedResult(confirmedId)
            } else throw cancelled // Absence of receipt is not evidence of rollback.
        } catch (conflict: ProductEditConflictException) {
            if (baseline != null && editorSessionCurrent(expectedSession, product.id, expectedGeneration, expectedAuthority)) {
                draftReviewAuthority = expectedAuthority
                _draftProductConflictReview.value = DraftProductConflictReviewState(
                    expectedSession, baseline, product, conflict.currentProduct,
                    conflict.missingTarget, conflict.conflictingFields)
            }
            ProductEditorSaveResult.Failed(editorMessage(
                if (conflict.missingTarget) R.string.product_editor_missing else R.string.product_editor_conflict))
        } catch (_: android.database.sqlite.SQLiteConstraintException) {
            ProductEditorSaveResult.Failed(editorMessage(R.string.error_barcode_already_exists))
        } catch (_: Exception) {
            confirmedProductId()?.let { savedResult(it) } ?: ProductEditorSaveResult.Failed(
                editorMessage(if (isNewProduct) R.string.error_product_added else R.string.error_product_updated))
        }
    }

    suspend fun updateCurrentPriceFromHistory(
        productId: Long,
        type: String,
        price: Double
    ): Product? {
        return try {
            val timestamp = LocalDateTime.now().format(PRICE_HISTORY_MANUAL_FORMATTER)
            val updatedProduct = productDetailsOverrideMutex.withLock {
                repository.updateCurrentPriceFromHistory(
                    productId = productId,
                    type = type,
                    price = price,
                    at = timestamp,
                    source = "MANUAL"
                ).also { updated ->
                    if (updated != null) {
                        refreshProductDetailsOverridesLocked(listOf(productId))
                    }
                }
            }
            if (updatedProduct != null) {
                _uiState.value = UiState.Success(
                    appContext.getString(R.string.price_history_current_price_updated)
                )
            }
            updatedProduct
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            _uiState.value = UiState.Error(
                appContext.getString(R.string.price_history_update_failed)
            )
            null
        }
    }

    private fun observeRemoteAppliedProductIds() {
        viewModelScope.launch {
            repository.remoteAppliedProductIds
                .map { productIds -> productIds.filter { it > 0L }.distinct() }
                .filter { it.isNotEmpty() }
                .collect { productIds ->
                    if (_productEditorTarget.value?.id in productIds) _productEditorRemoteChanged.value = true
                    try {
                        refreshProductDetailsOverrides(productIds)
                        productIds.forEach { productId ->
                            if (pendingStagedProductImages.containsKey(productId)) {
                                uploadPendingStagedProductImage(productId)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("DB_REMOTE_REFRESH", "Unable to refresh remote product overrides", e)
                    }
                }
        }
    }

    private fun uploadPendingStagedProductImage(productId: Long) {
        val sourceUri = pendingStagedProductImages[productId] ?: return
        if (productImageMutationJobs[productId]?.isActive == true) return
        viewModelScope.launch {
            val hasRemoteReference = try {
                repository.hasSyncedProductRemoteRef(productId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!hasRemoteReference || pendingStagedProductImages[productId] != sourceUri) {
                return@launch
            }
            uploadProductImage(
                productId = productId,
                sourceUri = sourceUri,
                onCommitted = {
                    if (pendingStagedProductImages[productId] == sourceUri) {
                        pendingStagedProductImages.remove(productId)
                        pendingStagedImageStore.remove(sourceUri)
                        deleteStagedImageFile(sourceUri)
                    }
                },
                onFinished = {}
            )
        }
    }

    private fun clearStagedProductImage(deleteFile: Boolean) {
        val staged = _stagedProductImageState.value as? StagedProductImageState.Ready
        _stagedProductImageState.value = StagedProductImageState.Empty
        if (deleteFile && staged != null) {
            pendingStagedImageStore.remove(staged.fileUri)
            deleteStagedImageFile(staged.fileUri)
        }
    }

    internal fun recoverPendingStagedProductImages(accountId: String, shopId: String?) {
        if (accountId.isBlank()) return
        viewModelScope.launch {
            pendingStagedImageStore.records().forEach { record ->
                val stagedFile = record.fileUri.path?.let(::File)
                if (record.accountId != accountId || record.shopId != shopId || stagedFile?.isFile != true) {
                    pendingStagedImageStore.remove(record.fileUri)
                    deleteStagedImageFile(record.fileUri)
                    return@forEach
                }
                val productId = record.productId ?: try {
                    repository.findProductByBarcode(record.barcode)?.id
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (productId != null && productId > 0L) {
                    pendingStagedImageStore.bind(record.fileUri, productId)
                    pendingStagedProductImages[productId] = record.fileUri
                    uploadPendingStagedProductImage(productId)
                }
            }
        }
    }

    private fun deleteStagedImageFile(uri: Uri) {
        if (uri.scheme != "file") return
        runCatching { uri.path?.let(::File)?.delete() }
    }

    private suspend fun refreshProductDetailsOverrides(productIds: Iterable<Long>) {
        productDetailsOverrideMutex.withLock {
            refreshProductDetailsOverridesLocked(productIds)
        }
    }

    private suspend fun refreshProductDetailsOverridesLocked(productIds: Iterable<Long>) {
        val admission = localReadGate.snapshot()
        for (productId in productIds.distinct()) {
            val result = localReadGate.runReadIfCurrent(admission) {
                val details = if (repository is DefaultInventoryRepository) {
                    repository.getCurrentProductDetails(productId)
                } else {
                    repository.getProductDetailsById(productId)
                }
                listOf(details)
            } ?: return
            if (!localReadGate.isCurrent(admission)) return
            val details = result.single()
            _productDetailsOverrides.update { current ->
                if (details != null) {
                    current.withCappedProductDetailsOverride(productId, details)
                } else if (current.containsKey(productId)) {
                    current - productId
                } else {
                    current
                }
            }
        }
    }

    fun deleteProduct(product: Product) {
        viewModelScope.launch {
            try {
                if (!operationalDeleteAllowedByStorefront(product)) {
                    _uiState.value = UiState.Error(
                        appContext.getString(R.string.storefront_delete_archive_required)
                    )
                    return@launch
                }
                productDetailsOverrideMutex.withLock {
                    repository.deleteProduct(product)
                    _productDetailsOverrides.update { current ->
                        if (current.containsKey(product.id)) current - product.id else current
                    }
                }
                _uiState.value = UiState.Success(appContext.getString(R.string.success_product_deleted))
            } catch (e: Exception) {
                e.printStackTrace()
                _uiState.value = UiState.Error(appContext.getString(R.string.error_product_deleted))
            }
        }
    }

    private suspend fun operationalDeleteAllowedByStorefront(product: Product): Boolean {
        if (!storefrontEnabled || !storefrontRemote.isConfigured) return true
        val remoteId = repository.getSyncedProductRemoteIds(listOf(product.id))[product.id]
            ?: return true
        val cached = storefrontPublicationsByRemoteId[remoteId]
        if (cached?.publicationStatus == StorefrontPublicationStatus.ARCHIVED) return true
        if (!storefrontNetworkAvailable()) return false
        val scope = storefrontScopeProvider() ?: return false
        val generation = productImageScopeGeneration
        val response = storefrontRemote.read(scope.second, listOf(remoteId)).getOrNull()
            ?: return false
        if (!response.ok || !storefrontScopeStillCurrent(scope, generation)) return false
        val publication = response.rows.singleOrNull()
        if (publication != null) storefrontPublicationsByRemoteId[remoteId] = publication
        return publication == null || publication.publicationStatus == StorefrontPublicationStatus.ARCHIVED
    }

    fun analyzeGridData(
        gridData: List<Map<String, String>>,
        navigationOrigin: ImportNavOrigin = ImportNavOrigin.HOME
    ) {
        if (importFlowState.value is ImportFlowState.Applying) return
        clearPendingImportState(clearAnalysisResult = true)
        markPreviewLoading()
        _uiState.value = UiState.Loading(message = appContext.getString(R.string.import_analyzing), progress = 10)
        viewModelScope.launch {
            try {
                val currentDbProducts = withContext(Dispatchers.IO) {
                    _uiState.value = UiState.Loading(message = appContext.getString(R.string.import_fetching_db), progress = 30)
                    repository.getAllProducts()
                }
                _uiState.value = UiState.Loading(message = appContext.getString(R.string.import_analyzing), progress = 70)
                val analysis = withContext(Dispatchers.Default) {
                    ImportAnalyzer.analyzeStreamingDeferredRelations(
                        context = appContext,
                        currentDbProducts = currentDbProducts,
                        repository = repository
                    ) { consumer ->
                        gridData.forEach(consumer)
                    }
                }
                publishPreviewAnalysis(
                    analysis = analysis.analysis,
                    pendingTempSuppliers = analysis.pendingSuppliers,
                    pendingTempCategories = analysis.pendingCategories,
                    navigationOrigin = navigationOrigin
                )
                _uiState.value = UiState.Idle
            } catch (e: Exception) {
                clearPendingImportState(clearAnalysisResult = true)
                val userMessage = analysisErrorMessage(appContext, e)
                _uiState.value = UiState.Error(userMessage)
                markPreviewError(userMessage)
            }
        }
    }

    suspend fun addSupplier(name: String): Supplier? {
        return repository.addSupplier(name)
    }

    suspend fun addCategory(name: String): Category? {
        return repository.addCategory(name)
    }

    suspend fun createCatalogEntry(
        kind: CatalogEntityKind,
        name: String
    ): CatalogListItem? = runCatalogMutation(
        kind = kind,
        successMessage = {
            appContext.getString(
                R.string.database_catalog_created,
                catalogEntityLabel(kind)
            )
        }
    ) {
        repository.createCatalogEntry(kind, name)
    }

    suspend fun renameCatalogEntry(
        kind: CatalogEntityKind,
        id: Long,
        newName: String
    ): CatalogListItem? = runCatalogMutation(
        kind = kind,
        successMessage = {
            appContext.getString(
                R.string.database_catalog_renamed,
                catalogEntityLabel(kind)
            )
        }
    ) {
        repository.renameCatalogEntry(kind, id, newName)
    }

    suspend fun deleteCatalogEntry(
        kind: CatalogEntityKind,
        id: Long,
        strategy: CatalogDeleteStrategy
    ): CatalogDeleteResult? = runCatalogMutation(
        kind = kind,
        successMessage = { result -> catalogDeleteSuccessMessage(kind, result) }
    ) {
        repository.deleteCatalogEntry(kind, id, strategy)
    }

    suspend fun getSupplierById(id: Long): Supplier? {
        val admission = localReadGate.snapshot()
        return localReadGate.runReadIfCurrent(admission) { repository.getSupplierById(id) }
    }

    suspend fun getCategoryById(id: Long): Category? {
        val admission = localReadGate.snapshot()
        return localReadGate.runReadIfCurrent(admission) { repository.getCategoryById(id) }
    }

    suspend fun findProductByBarcode(barcode: String): Product? {
        val admission = localReadGate.snapshot()
        return localReadGate.runReadIfCurrent(admission) { repository.findProductByBarcode(barcode) }
    }
    internal fun observePriceSummaryForProduct(productId: Long): Flow<ProductPriceSummary?> =
        localReadGate.observe<ProductPriceSummary?>(null) {
            if (repository is DefaultInventoryRepository) repository.observePriceSummaryForProduct(productId)
            else flowOf(null)
        }

    fun additionalPriceHistory(productId: Long) =
        localReadGate.observe(emptyList<ProductPrice>()) { repository.additionalPriceHistory(productId) }

    fun getPriceSeries(productId: Long, type: String) =
        localReadGate.observe(emptyList<ProductPrice>()) { repository.getPriceSeries(productId, type) }

    // ⬇️ IMPORT COMPLETO: nuovo metodo pubblico
    fun startFullDbImport(
        context: Context,
        uri: Uri,
        navigationOrigin: ImportNavOrigin = ImportNavOrigin.DATABASE
    ) {
        if (importFlowState.value is ImportFlowState.Applying) return
        // blocca se c'è già un import in corso
        if (!importMutex.tryLock()) return
        clearPendingImportState(clearAnalysisResult = true)
        markPreviewLoading()
        _uiState.value = UiState.Loading(message = context.getString(R.string.operation_in_progress))

        viewModelScope.launch {
            try {
                Log.d("DB_IMPORT", "FULL_IMPORT START uri=$uri")

                // 2) lettura/analisi su IO
                _uiState.value = UiState.Loading(
                    message = context.getString(R.string.import_loading_file),
                    progress = 5
                )

                _uiState.value = UiState.Loading(
                    message = context.getString(R.string.import_fetching_db),
                    progress = 55
                )
                val dbSnapshot = withContext(Dispatchers.IO) {
                    loadFullImportDbSnapshot()
                }
                pendingDbSnapshotFingerprint = dbSnapshot.fingerprint
                val currentDbProducts = dbSnapshot.products

                _uiState.value = UiState.Loading(
                    message = context.getString(R.string.import_analyzing),
                    progress = 85
                )

                val importResult = withContext(Dispatchers.IO) {
                    analyzeFullDbImportStreaming(
                        context = context,
                        uri = uri,
                        currentDbProducts = currentDbProducts,
                        repository = repository
                    )
                }

                publishPreviewAnalysis(
                    analysis = importResult.analysis.analysis,
                    pendingPriceHistory = importResult.pendingPriceHistory,
                    pendingSupplierNames = importResult.pendingSupplierNames,
                    pendingCategoryNames = importResult.pendingCategoryNames,
                    pendingTempSuppliers = importResult.analysis.pendingSuppliers,
                    pendingTempCategories = importResult.analysis.pendingCategories,
                    priceHistoryRepresentsFullDatabase = importResult.hasPriceHistorySheet,
                    diagnostics = buildImportApplyDiagnostics(importResult),
                    navigationOrigin = navigationOrigin
                )
                _uiState.value = UiState.Idle
                logFullImportSuccess(importResult, pendingImportDiagnostics)

            } catch (e: CancellationException) {
                cancelImportPreview()
                _uiState.value = UiState.Idle
                Log.w("DB_IMPORT", "FULL_IMPORT CANCELLED")
                throw e

            } catch (e: OutOfMemoryError) {
                clearPendingImportState(clearAnalysisResult = true)
                val userMessage = analysisErrorMessage(context, e)
                _uiState.value = UiState.Error(userMessage)
                markPreviewError(userMessage)
                Log.e("DB_IMPORT", "FULL_IMPORT OOM message=$userMessage", e)

            } catch (e: Exception) {
                clearPendingImportState(clearAnalysisResult = true)
                val userMessage = analysisErrorMessage(context, e)
                _uiState.value = UiState.Error(userMessage)
                markPreviewError(userMessage)
                Log.e("DB_IMPORT", "FULL_IMPORT FAILED message=$userMessage", e)

            } finally {
                importMutex.unlock()
            }
        }
    }

    companion object {
        fun factory(app: Application, repository: InventoryRepository): androidx.lifecycle.ViewModelProvider.Factory {
            return object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(DatabaseViewModel::class.java)) {
                        return DatabaseViewModel(app, repository) as T
                    }
                    throw IllegalArgumentException("Unknown ViewModel class")
                }
            }
        }
    }

    private fun Map<Long, ProductWithDetails>.withCappedProductDetailsOverride(
        productId: Long,
        details: ProductWithDetails
    ): Map<Long, ProductWithDetails> {
        val updated = LinkedHashMap(this)
        updated.remove(productId)
        updated[productId] = details
        while (updated.size > PRODUCT_DETAILS_OVERRIDE_LIMIT) {
            val oldestProductId = updated.keys.firstOrNull() ?: break
            updated.remove(oldestProductId)
        }
        return updated.toMap()
    }
}

internal suspend fun writeStagedProductImage(context: Context, bytes: ByteArray): Uri =
    withContext(Dispatchers.IO) {
        val stageDirectory = File(context.filesDir, "product-image-stage")
        if (!stageDirectory.exists() && !stageDirectory.mkdirs()) {
            throw IOException("Unable to create staged image directory")
        }
        val stageFile = File(stageDirectory, "${UUID.randomUUID()}.jpg")
        stageFile.outputStream().use { output -> output.write(bytes) }
        Uri.fromFile(stageFile)
    }
