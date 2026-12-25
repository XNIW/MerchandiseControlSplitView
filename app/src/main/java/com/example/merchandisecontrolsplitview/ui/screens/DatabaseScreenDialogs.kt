package com.example.merchandisecontrolsplitview.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.example.merchandisecontrolsplitview.data.PilotCommitTrace
import com.example.merchandisecontrolsplitview.ui.MobileSyncInteractionTestHooks
import com.example.merchandisecontrolsplitview.ui.observeMobileSyncDraw
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.runtime.collectAsState
import com.example.merchandisecontrolsplitview.viewmodel.DatabaseViewModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.os.ConfigurationCompat
import com.example.merchandisecontrolsplitview.R
import com.example.merchandisecontrolsplitview.data.CatalogEntityKind
import com.example.merchandisecontrolsplitview.data.CatalogListItem
import com.example.merchandisecontrolsplitview.data.Product
import com.example.merchandisecontrolsplitview.data.ProductPrice
import com.example.merchandisecontrolsplitview.util.DatabaseExportSheet
import com.example.merchandisecontrolsplitview.util.ExportSheetSelection
import com.example.merchandisecontrolsplitview.util.formatClPriceInput
import com.example.merchandisecontrolsplitview.util.formatClPricePlainDisplay
import com.example.merchandisecontrolsplitview.util.parseUserPriceInput
import com.example.merchandisecontrolsplitview.viewmodel.UiState
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val priceHistoryStorageFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

private const val LOADING_SAFETY_TIMEOUT_MS = 180_000L
private const val PRICE_HISTORY_CUSTOM_SOURCE_MAX_LENGTH = 24
private const val PRICE_HISTORY_ELLIPSIS = "\u2026"

internal data class CatalogPickerOption(
    val id: Long,
    val name: String
)

@Composable
internal fun LoadingDialog(
    loading: UiState.Loading,
    onSafetyTimeout: () -> Unit = {}
) {
    LoadingDialog(
        message = loading.message,
        progress = loading.progress,
        onSafetyTimeout = onSafetyTimeout
    )
}

@Composable
internal fun LoadingDialog(
    message: String?,
    progress: Int?,
    onSafetyTimeout: () -> Unit = {}
) {
    val currentOnSafetyTimeout by rememberUpdatedState(onSafetyTimeout)

    LaunchedEffect(Unit) {
        delay(LOADING_SAFETY_TIMEOUT_MS)
        currentOnSafetyTimeout()
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f)),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                tonalElevation = 6.dp,
                shadowElevation = 12.dp,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .padding(24.dp)
                    .widthIn(min = 280.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(64.dp),
                        strokeWidth = 6.dp
                    )

                    Text(
                        text = message ?: stringResource(R.string.operation_in_progress),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    val target = ((progress ?: 0).coerceIn(0, 100)) / 100f
                    val animated by animateFloatAsState(targetValue = target, label = "importProgress")

                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { animated },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp),
                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                        Text(
                            text = "${(animated * 100).toInt()}%",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DatabaseExportDialog(
    selection: ExportSheetSelection,
    exportInProgress: Boolean,
    onSelectionChange: (ExportSheetSelection) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val presets = remember {
        listOf(
            R.string.export_preset_all to ExportSheetSelection.full(),
            R.string.export_preset_products_only to ExportSheetSelection.productsOnly(),
            R.string.export_preset_catalog to ExportSheetSelection.catalogOnly(),
            R.string.export_preset_price_history_only to ExportSheetSelection.priceHistoryOnly()
        )
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.export_database_dialog_title))
                Text(
                    text = stringResource(R.string.export_database_dialog_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.export_database_dialog_presets_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presets.forEach { (labelRes, presetSelection) ->
                            FilterChip(
                                selected = selection == presetSelection,
                                onClick = { onSelectionChange(presetSelection) },
                                label = { Text(stringResource(labelRes)) }
                            )
                        }
                    }
                }

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.export_database_dialog_sheets_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DatabaseExportSheet.entries.forEach { sheet ->
                        ExportSheetSelectionRow(
                            sheet = sheet,
                            checked = when (sheet) {
                                DatabaseExportSheet.PRODUCTS -> selection.products
                                DatabaseExportSheet.SUPPLIERS -> selection.suppliers
                                DatabaseExportSheet.CATEGORIES -> selection.categories
                                DatabaseExportSheet.PRICE_HISTORY -> selection.priceHistory
                            },
                            onCheckedChange = { checked ->
                                onSelectionChange(selection.withSheet(sheet, checked))
                            }
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                ) {
                    Text(
                        text = stringResource(
                            if (selection.isFullExport) {
                                R.string.export_database_dialog_full_copy
                            } else {
                                R.string.export_database_dialog_partial_copy
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !selection.isEmpty && !exportInProgress,
                onClick = onConfirm
            ) {
                Text(stringResource(R.string.export_file))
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
private fun ExportSheetSelectionRow(
    sheet: DatabaseExportSheet,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(sheet.labelRes),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = sheet.technicalName,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun DeleteProductConfirmationDialog(
    product: Product,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = { Text(stringResource(R.string.delete_confirmation_title)) },
        text = {
            val trimmedName = product.productName?.trim().orEmpty()
            val nameLine = if (trimmedName.isEmpty()) {
                stringResource(R.string.unnamed_product)
            } else {
                trimmedName
            }
            val trimmedBarcode = product.barcode.trim()
            val barcodeLine = if (trimmedBarcode.isEmpty()) {
                stringResource(R.string.delete_confirmation_barcode_empty)
            } else {
                trimmedBarcode
            }
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.delete_confirmation_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = nameLine,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.barcode_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = barcodeLine,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                        product.id,"b6-source:delete:product-delete-confirm")
                    onConfirm()
                },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Text(stringResource(R.string.delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CatalogActionBottomSheet(
    kind: CatalogEntityKind,
    item: CatalogListItem,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.database_catalog_linked_products,
                        item.productCount,
                        item.productCount
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            CatalogSheetActionButton(
                title = stringResource(R.string.database_catalog_action_rename),
                supporting = stringResource(
                    R.string.database_catalog_action_rename_body,
                    stringResource(kind.entityLabelRes())
                ),
                onClick = onRename
            )

            CatalogSheetActionButton(
                title = stringResource(R.string.database_catalog_action_delete),
                supporting = stringResource(
                    R.string.database_catalog_action_delete_body,
                    stringResource(kind.entityLabelRes())
                ),
                onClick = onDelete,
                destructive = true
            )
        }
    }
}

@Composable
private fun CatalogSheetActionButton(
    title: String,
    supporting: String,
    onClick: () -> Unit,
    destructive: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = if (destructive) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (destructive) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.22f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (destructive) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodyMedium,
                color = if (destructive) {
                    MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.86f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
internal fun CatalogNameDialog(
    title: String,
    fieldLabel: String,
    confirmLabel: String,
    initialValue: String,
    supportingText: String? = null,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var value by remember(initialValue) { androidx.compose.runtime.mutableStateOf(initialValue) }
    val trimmedValue = value.trim()

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                supportingText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(fieldLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = trimmedValue.isNotEmpty(),
                onClick = { onConfirm(trimmedValue) }
            ) {
                Text(confirmLabel)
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
internal fun CatalogDeleteConfirmationDialog(
    kind: CatalogEntityKind,
    item: CatalogListItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = {
            Text(
                stringResource(
                    R.string.database_catalog_simple_delete_title,
                    stringResource(kind.entityLabelRes())
                )
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(
                        R.string.database_catalog_simple_delete_body,
                        item.name
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.database_catalog_linked_products,
                            item.productCount,
                            item.productCount
                        ),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Text(stringResource(R.string.delete))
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
internal fun CatalogDeleteStrategyDialog(
    kind: CatalogEntityKind,
    item: CatalogListItem,
    onReplaceWithExisting: () -> Unit,
    onCreateReplacement: () -> Unit,
    onClearAssignments: () -> Unit,
    onDismiss: () -> Unit
) {
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = {
            Text(
                stringResource(
                    R.string.database_catalog_guided_delete_title,
                    stringResource(kind.entityLabelRes())
                )
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = pluralStringResource(
                        R.plurals.database_catalog_guided_delete_body,
                        item.productCount,
                        item.name,
                        item.productCount
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                CatalogSheetActionButton(
                    title = stringResource(R.string.database_catalog_strategy_replace_existing),
                    supporting = stringResource(
                        R.string.database_catalog_strategy_replace_existing_body,
                        stringResource(kind.entityLabelRes())
                    ),
                    onClick = onReplaceWithExisting
                )
                CatalogSheetActionButton(
                    title = stringResource(R.string.database_catalog_strategy_create_new),
                    supporting = stringResource(
                        R.string.database_catalog_strategy_create_new_body,
                        stringResource(kind.entityLabelRes())
                    ),
                    onClick = onCreateReplacement
                )
                CatalogSheetActionButton(
                    title = stringResource(R.string.database_catalog_strategy_clear),
                    supporting = stringResource(
                        R.string.database_catalog_strategy_clear_body,
                        stringResource(kind.entityLabelRes())
                    ),
                    onClick = onClearAssignments,
                    destructive = true
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
internal fun CatalogClearAssignmentsConfirmationDialog(
    kind: CatalogEntityKind,
    item: CatalogListItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = {
            Text(
                stringResource(
                    R.string.database_catalog_clear_assignments_title,
                    stringResource(kind.entityLabelRes())
                )
            )
        },
        text = {
            Text(
                text = pluralStringResource(
                    R.plurals.database_catalog_clear_assignments_body,
                    item.productCount,
                    item.name,
                    item.productCount
                ),
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Text(stringResource(R.string.delete))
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
internal fun CatalogReplacementPickerDialog(
    kind: CatalogEntityKind,
    options: List<CatalogPickerOption>,
    onSelect: (CatalogPickerOption) -> Unit,
    onDismiss: () -> Unit,
    onCreateNew: ((String) -> Unit)? = null
) {
    var searchQuery by remember { androidx.compose.runtime.mutableStateOf("") }
    val filteredOptions = remember(options, searchQuery) {
        if (searchQuery.isBlank()) {
            options
        } else {
            options.filter { it.name.contains(searchQuery, ignoreCase = true) }
        }
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        title = {
            Text(
                stringResource(
                    R.string.database_catalog_replacement_picker_title,
                    stringResource(kind.entityLabelRes())
                )
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = {
                        Text(
                            stringResource(
                                R.string.database_catalog_replacement_picker_hint,
                                stringResource(kind.entityLabelRes())
                            )
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = null)
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (filteredOptions.isEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = stringResource(
                                R.string.database_catalog_replacement_picker_empty,
                                stringResource(kind.entityLabelRes())
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (onCreateNew != null && searchQuery.trim().isNotEmpty()) {
                            TextButton(
                                onClick = { onCreateNew(searchQuery.trim()) }
                            ) {
                                Text(
                                    stringResource(
                                        R.string.database_catalog_quick_create,
                                        searchQuery.trim()
                                    )
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(filteredOptions, key = { it.id }) { option ->
                            CatalogPickerOptionRow(
                                option = option,
                                onClick = { onSelect(option) }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun CatalogPickerOptionRow(
    option: CatalogPickerOption,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Text(
            text = option.name,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

// Keep the editor summary and the full history on the same pair of streams.
// Recomposition or typing must not restart the remote read.
@Composable
internal fun rememberPriceSeries(
    viewModel: DatabaseViewModel,
    productId: Long,
    showHistory: Boolean
): Pair<List<ProductPrice>, List<ProductPrice>> = androidx.compose.runtime.key(viewModel, productId) {
    val purchase by remember { viewModel.getPriceSeries(productId, "PURCHASE") }.collectAsState(emptyList())
    val retail by remember { viewModel.getPriceSeries(productId, "RETAIL") }.collectAsState(emptyList())
    val extra = if (showHistory && (purchase.isNotEmpty() || retail.isNotEmpty())) {
        remember { viewModel.additionalPriceHistory(productId) }.collectAsState(emptyList()).value
    } else emptyList()
    remember(purchase, retail, extra) {
        fun merged(base: List<ProductPrice>, type: String): List<ProductPrice> {
            if (extra.isEmpty()) return base
            // Extra rows arrive in descending acceptance order. Stable sort
            // keeps them ahead of the first accepted row in the same second.
            return (extra.filter { it.type == type } + base).sortedByDescending { it.effectiveAt }
        }
        merged(purchase, "PURCHASE") to merged(retail, "RETAIL")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PriceHistoryBottomSheet(
    product: Product,
    purchase: List<ProductPrice>,
    retail: List<ProductPrice>,
    onDismiss: () -> Unit,
    onUpdateCurrentPrice: ((String, Double) -> Unit)? = null
) {
    var tab by remember { mutableIntStateOf(0) }
    val priceHistoryListState = androidx.compose.foundation.lazy.rememberLazyListState()
    var updateDialogType by remember { mutableStateOf<String?>(null) }
    val configuration = LocalConfiguration.current
    val locale = remember(configuration) {
        ConfigurationCompat.getLocales(configuration)[0] ?: Locale.getDefault()
    }
    val dateTimeFormatter = remember(locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale)
    }

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(product.productName ?: stringResource(R.string.unnamed_product), style = MaterialTheme.typography.titleMedium)
            SecondaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(stringResource(R.string.tab_purchase)) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(stringResource(R.string.tab_retail)) })
            }
            val selectedType = if (tab == 0) "PURCHASE" else "RETAIL"
            PriceHistoryCurrentPricePanel(
                selectedType = selectedType,
                currentPrice = if (tab == 0) product.purchasePrice else product.retailPrice,
                onUpdateCurrentPrice = onUpdateCurrentPrice?.let {
                    { updateDialogType = selectedType }
                }
            )
            val list = if (tab == 0) purchase else retail
            if (list.isEmpty()) {
                Text(
                    text = stringResource(
                        R.string.price_history_empty_for_tab,
                        stringResource(if (tab == 0) R.string.tab_purchase else R.string.tab_retail)
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp)
                )
            } else {
                LazyColumn(state = priceHistoryListState) {
                    items(list) { pt ->
                        PriceHistoryRow(
                            pricePoint = pt,
                            dateTimeFormatter = dateTimeFormatter
                        )
                    }
                }
            }
        }
    }

    updateDialogType?.let { type ->
        PriceHistoryUpdateCurrentDialog(
            productId = product.id,
            initialType = type,
            purchasePrice = product.purchasePrice,
            retailPrice = product.retailPrice,
            onDismiss = { updateDialogType = null },
            onConfirm = { selectedType, price ->
                onUpdateCurrentPrice?.invoke(selectedType, price)
                updateDialogType = null
            }
        )
    }
}

@Composable
private fun PriceHistoryCurrentPricePanel(
    selectedType: String,
    currentPrice: Double?,
    onUpdateCurrentPrice: (() -> Unit)?
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(
                        if (selectedType == "PURCHASE") {
                            R.string.price_history_current_purchase
                        } else {
                            R.string.price_history_current_retail
                        }
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = currentPrice?.let(::formatClPricePlainDisplay)
                        ?: stringResource(R.string.price_history_no_current_price),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (onUpdateCurrentPrice != null) {
                Button(onClick = onUpdateCurrentPrice) {
                    Text(stringResource(R.string.price_history_update_current))
                }
            }
        }
    }
}

@Composable
private fun PriceHistoryUpdateCurrentDialog(
    productId: Long,
    initialType: String,
    purchasePrice: Double?,
    retailPrice: Double?,
    onDismiss: () -> Unit,
    onConfirm: (String, Double) -> Unit
) {
    var selectedType by remember(initialType) { mutableStateOf(initialType) }
    val selectedTab = if (selectedType == "PURCHASE") 0 else 1
    val currentPrice = if (selectedType == "PURCHASE") purchasePrice else retailPrice
    var priceText by remember(selectedType, currentPrice) {
        mutableStateOf(formatClPriceInput(currentPrice))
    }
    val parsedPrice = parseUserPriceInput(priceText)
    val isInvalid = priceText.isNotBlank() && (parsedPrice == null || parsedPrice <= 0)

    if (com.example.merchandisecontrolsplitview.ui.LocalBusinessRouteVisible.current) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.price_history_update_current_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.price_history_update_current_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SecondaryTabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedType == "PURCHASE",
                        onClick = { selectedType = "PURCHASE" },
                        text = { Text(stringResource(R.string.tab_purchase)) }
                    )
                    Tab(
                        selected = selectedType == "RETAIL",
                        onClick = { selectedType = "RETAIL" },
                        text = { Text(stringResource(R.string.tab_retail)) }
                    )
                }
                OutlinedTextField(
                    value = priceText,
                    onValueChange = { priceText = it },
                    label = { Text(stringResource(R.string.price_history_price_field)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    isError = isInvalid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = {
                        if (isInvalid) {
                            Text(stringResource(R.string.price_history_invalid_price))
                        }
                    }
                )
            }
        },
        confirmButton = {
            Button(
                enabled = parsedPrice != null && parsedPrice > 0,
                onClick = {
                    MobileSyncInteractionTestHooks.emit(MobileSyncInteractionTestHooks.Event.SAVE_CLICK,
                        productId,"b6-source:price:price-history-current-confirm")
                    parseUserPriceInput(priceText)
                        ?.takeIf { it > 0 }
                        ?.let { onConfirm(selectedType, it) }
                }
            ) {
                Text(stringResource(R.string.save))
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
private fun PriceHistoryRow(
    pricePoint: ProductPrice,
    dateTimeFormatter: DateTimeFormatter
) {
    val displayedPrice=formatClPricePlainDisplay(pricePoint.price)
    val displayedDateTime=formatPriceHistoryDateTime(pricePoint.effectiveAt,dateTimeFormatter)
    val displayedSource=priceHistorySourceLabel(pricePoint.source)
    Column(
        modifier = Modifier
            .observeMobileSyncDraw(MobileSyncInteractionTestHooks.Event.PRICE_HISTORY_DRAW,pricePoint.id,
                PilotCommitTrace.b6PriceHistoryRenderDetail(pricePoint,displayedPrice,displayedDateTime,displayedSource))
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Text(
            text = displayedPrice,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = displayedDateTime,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp)
        )
        Text(
            text = displayedSource,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
    HorizontalDivider()
}

private fun formatPriceHistoryDateTime(
    rawEffectiveAt: String,
    dateTimeFormatter: DateTimeFormatter
): String = runCatching {
    LocalDateTime.parse(rawEffectiveAt, priceHistoryStorageFormatter).format(dateTimeFormatter)
}.getOrDefault(rawEffectiveAt)

@Composable
private fun priceHistorySourceLabel(source: String?): String {
    val raw = source?.trim().orEmpty()
    if (raw.isEmpty()) {
        return stringResource(R.string.price_history_source_unspecified)
    }

    return when (raw) {
        "MANUAL" -> stringResource(R.string.price_history_source_manual)
        "IMPORT" -> stringResource(R.string.price_history_source_import)
        "IMPORT_PREV" -> stringResource(R.string.price_history_source_import_prev)
        "BACKFILL_CURR" -> stringResource(R.string.price_history_source_backfill)
        "IMPORT_SHEET" -> stringResource(R.string.price_history_source_sheet)
        else -> stringResource(
            R.string.price_history_source_custom,
            raw.toPriceHistoryCustomDisplaySegment()
        )
    }
}

private fun String.toPriceHistoryCustomDisplaySegment(): String {
    if (length <= PRICE_HISTORY_CUSTOM_SOURCE_MAX_LENGTH) {
        return this
    }

    return take(PRICE_HISTORY_CUSTOM_SOURCE_MAX_LENGTH) + PRICE_HISTORY_ELLIPSIS
}

private fun CatalogEntityKind.entityLabelRes(): Int = when (this) {
    CatalogEntityKind.SUPPLIER -> R.string.database_catalog_entity_supplier
    CatalogEntityKind.CATEGORY -> R.string.database_catalog_entity_category
}
