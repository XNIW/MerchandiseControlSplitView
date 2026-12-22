package com.example.merchandisecontrolsplitview.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.merchandisecontrolsplitview.MerchandiseControlApplication
import com.example.merchandisecontrolsplitview.PortraitCaptureActivity
import com.example.merchandisecontrolsplitview.R
import com.example.merchandisecontrolsplitview.data.*
import com.example.merchandisecontrolsplitview.pos.PosScope
import com.example.merchandisecontrolsplitview.viewmodel.DatabaseViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class PendingScan(val code: String, val ticket: DatabaseViewModel.ScanTicket, val owner: PosScope)

@Composable
internal fun CatalogScanDialog(
    pending: PendingScan, model: DatabaseViewModel, close: () -> Unit, create: (String) -> Unit
) {
    val app = LocalContext.current.applicationContext as? MerchandiseControlApplication ?: return
    val current = app.currentCatalogScope()
    val editor by model.productEditorSessionId.collectAsState()
    fun active() = model.scanIsCurrent(pending.ticket) && current == pending.owner
    if (!active()) {
        LaunchedEffect(editor, pending) { close() }
        return
    }
    AlertDialog(
        onDismissRequest = close,
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } },
        text = {
            key(pending) {
                val allowCreation = model.canCreateAfterRemoteMiss(pending.ticket)
                CatalogPreview(app, pending.owner, scan = pending.code, isActive = ::active,
                    allowCreation = allowCreation) {
                    if (model.canCreateAfterRemoteMiss(pending.ticket) && app.currentCatalogScope() == pending.owner) {
                        close()
                        create(pending.code)
                    }
                }
            }
        }
    )
}

@Composable
internal fun CatalogPreview(
    app: MerchandiseControlApplication,
    scope: PosScope,
    scan: String? = null,
    position: (String, String?, Boolean) -> Unit = { _, _, _ -> },
    allowCreation: Boolean = false,
    isActive: () -> Boolean = { true },
    create: (() -> Unit)? = null
) {
    val online by app.catalogSyncStateTracker.networkAvailable.collectAsState()
    var input by remember(scope) { mutableStateOf(scan.orEmpty()) }
    var exact by remember(scope) { mutableStateOf(scan) }
    var cursors by remember(scope) { mutableStateOf(listOf<CatalogCursor?>(null)) }
    var destination by remember(scope) { mutableStateOf<List<CatalogCursor?>?>(null) }
    var revision by remember(scope) { mutableLongStateOf(0L) }
    var result by remember(scope) { mutableStateOf<PreviewResult?>(null) }
    var retained by remember(scope) { mutableStateOf<PreviewPage?>(null) }
    var detail by remember(scope) { mutableStateOf<PreviewRow?>(null) }
    var notice by remember(scope) { mutableIntStateOf(0) }
    val active by rememberUpdatedState(isActive)
    val version = revision
    val target = destination ?: cursors
    val request = remember(input, exact, target) {
        runCatching { PreviewRequest(if (exact == null) input.trim() else "", exact, target.last()) }.getOrNull()
    }
    fun reset(value: String, code: String? = null) {
        if (code == null && input == value && exact == null) return
        revision++
        input = value
        position(value, null, code != null)
        destination = null
        exact = code
        cursors = listOf(null)
        detail = null
        retained = null
        result = null
        notice = 0
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) {
        val code = it.contents ?: return@rememberLauncherForActivityResult
        if (code.isNotBlank() && app.currentCatalogScope() == scope) reset(code, code)
    }
    val repo = app.catalogPreview
    var confirming by remember(scope, scan) { mutableStateOf(false) }
    LaunchedEffect(scope, version, online) {
        if (online == false || request == null || repo == null) {
            confirming = false
            if (result !is PreviewResult.Ready || scan != null) result = PreviewResult.Unavailable
            return@LaunchedEffect
        }
        if (result is PreviewResult.Ready && online != false) return@LaunchedEffect
        if (result == PreviewResult.Denied) return@LaunchedEffect
        result = null
        notice = 0
        val feedback = launch {
            delay(1000)
            notice = 1
            delay(2000)
            notice = 2
        }
        try {
            if (request.term.isNotEmpty() && request.after == null) delay(250)
            val reply = repo.read(scope, request) { revision == version && active() }
            if (reply == PreviewResult.Denied && version == revision) {
                retained = null
                detail = null
                result = reply
            } else if (version == revision && active() && app.currentCatalogScope() == scope) {
                result = reply
                if (reply is PreviewResult.Ready) {
                    cursors = target
                    destination = null
                    retained = reply.page
                    position(input, reply.page.rows.firstOrNull()?.key?.barcode, exact != null)
                    if (confirming && reply.page.rows.isEmpty() && scan != null &&
                        app.catalogSyncStateTracker.networkAvailable.value == true) create?.invoke()
                }
                confirming = false
            }
        } finally {
            feedback.cancel()
        }
    }
    if (!active() || app.currentCatalogScope() != scope) return
    val loaded = retained
    val page = (result as? PreviewResult.Ready)?.page
    val failed = result == PreviewResult.Unavailable || result == PreviewResult.Obsolete
    val busy = result == null
    val message = when {
        result == PreviewResult.Denied -> R.string.catalog_denied
        failed || online == false -> R.string.catalog_unavailable
        busy && notice == 2 -> R.string.catalog_verifying
        else -> R.string.catalog_partial
    }
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (busy && notice > 0) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (scan == null) {
            Row {
                OutlinedTextField(input, { reset(it) }, Modifier.weight(1f), singleLine = true,
                    label = { Text(stringResource(R.string.catalog_search)) })
                TextButton(onClick = {
                    scanner.launch(ScanOptions().apply {
                        setDesiredBarcodeFormats(ScanOptions.ALL_CODE_TYPES)
                        setCaptureActivity(PortraitCaptureActivity::class.java)
                        addExtra(PortraitCaptureActivity.EXTRA_DATABASE_EAN13_FALLBACK, true)
                        setOrientationLocked(true)
                    })
                }) { Text(stringResource(R.string.scanner)) }
            }
        } else Text(scan)
        if (failed || result == PreviewResult.Denied) {
            TextButton(onClick = {
                if (result != null) { revision++; result = null; notice = 0 }
            }) { Text(stringResource(R.string.retry)) }
        }
        if (loaded != null) {
            Text(stringResource(R.string.catalog_received,
                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(loaded.receivedAt))))
            if (loaded.rows.isEmpty()) {
                Text(stringResource(R.string.catalog_no_match))
                if (allowCreation && create != null && page != null && online == true) {
                    TextButton(onClick = {
                        if (!confirming && result is PreviewResult.Ready) {
                            confirming = true
                            revision++
                            notice = 0
                            result = null
                        }
                    }) { Text(stringResource(R.string.add_product)) }
                }
            }
            if (scan != null) {
                loaded.rows.singleOrNull()?.let { PreviewDetails(it) }
            } else {
                Row {
                    fun move(to: List<CatalogCursor?>) {
                        if (result == null) return
                        revision++
                        destination = to
                        result = null
                        notice = 0
                    }
                    if (cursors.size > 1) TextButton(onClick = { move(cursors.dropLast(1)) },
                        enabled = !busy) { Text(stringResource(R.string.back)) }
                    loaded.next?.let { cursor ->
                        TextButton(onClick = { move(cursors + cursor) }) { Text(stringResource(R.string.next)) }
                    }
                }
                key(loaded) {
                    val listState = rememberLazyListState()
                    LaunchedEffect(listState, busy, detail, revision) {
                        if (busy) return@LaunchedEffect
                        snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
                            if (active() && app.currentCatalogScope() == scope) {
                                val first = loaded.rows.getOrNull(index)
                                position(input, (detail ?: first)?.key?.barcode, exact != null)
                            }
                        }
                    }
                    LazyColumn(Modifier.weight(1f), state = listState) {
                        items(loaded.rows, key = { it.key.id }) { row ->
                            TextButton(onClick = { detail = row }, modifier = Modifier.fillMaxWidth()) {
                                Text(listOfNotNull(row.key.barcode, row.name, row.retail).joinToString(" · "))
                            }
                        }
                    }
                }
            }
        }
    }
    detail?.let { row ->
        AlertDialog(onDismissRequest = { detail = null }, text = { PreviewDetails(row) },
            confirmButton = { TextButton(onClick = { detail = null }) { Text(stringResource(R.string.close)) } })
    }
}

@Composable
private fun PreviewDetails(row: PreviewRow) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        for (field in listOfNotNull(row.key.barcode, row.name, row.secondName, row.item, row.category, row.supplier))
            Text(field)
        row.purchase?.let { Text(stringResource(R.string.header_purchase_price) + " " + it) }
        row.retail?.let { Text(stringResource(R.string.header_retail_price) + " " + it) }
        row.stock?.let { Text(stringResource(R.string.catalog_stock) + " " + it) }
    }
}
