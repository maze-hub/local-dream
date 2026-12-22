package io.github.xororz.localdream.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import io.github.xororz.localdream.R
import io.github.xororz.localdream.navigation.popBackStackIfResumed
import io.github.xororz.localdream.ui.components.OverlayIconButton
import io.github.xororz.localdream.ui.components.ZoomableImageOverlay
import io.github.xororz.localdream.utils.saveImageFromFile
import io.github.xororz.localdream.web.InputImage
import io.github.xororz.localdream.web.InputLibrary
import io.github.xororz.localdream.web.dropInputThumbnails
import io.github.xororz.localdream.web.inputLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The input library on the phone: the pictures that were uploaded from the web
// page. It offers what the generation history offers: look at a picture, save
// it to the gallery one at a time or as a batch, and delete it.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InputLibraryScreen(navController: NavController) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    val msgImageSaved = stringResource(R.string.image_saved)
    val msgDeleted = stringResource(R.string.delete_success)
    val msgDeleteFailed = stringResource(R.string.delete_failed)
    val msgSavedCountWithFailed = stringResource(R.string.saved_count_with_failed)
    val msgDeletedCountWithFailed = stringResource(R.string.deleted_count_with_failed)

    var items by remember { mutableStateOf<List<InputImage>>(emptyList()) }
    var folders by remember { mutableStateOf<List<String>>(emptyList()) }
    // null shows every picture; otherwise only the pictures of that folder.
    var currentFolder by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }

    var isSelectionMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<Long>() }
    var showBatchSaveDialog by remember { mutableStateOf(false) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var isBatchSaving by remember { mutableStateOf(false) }
    var batchSaveCurrent by remember { mutableStateOf(0) }
    var batchSaveTotal by remember { mutableStateOf(0) }
    var batchSaveFailed by remember { mutableStateOf(0) }

    var preview by remember { mutableStateOf<InputImage?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // Every read goes to the folder itself: the web page may be adding or
    // removing pictures while this screen is open.
    val reload: () -> Unit = {
        scope.launch(Dispatchers.IO) {
            val library = inputLibrary(context)
            val fresh = library.list()
            val names = library.folders()
            withContext(Dispatchers.Main) {
                items = fresh
                folders = names
                // A folder removed on the web page meanwhile stops being a filter.
                if (currentFolder != null && currentFolder !in names) {
                    currentFolder = null
                    isSelectionMode = false
                    selectedIds.clear()
                }
                // A selection may not point at pictures that are gone.
                selectedIds.removeAll { id -> fresh.none { it.id == id } }
                if (selectedIds.isEmpty()) isSelectionMode = false
                loaded = true
            }
        }
    }
    LaunchedEffect(Unit) { reload() }

    fun exitSelection() {
        isSelectionMode = false
        selectedIds.clear()
    }

    fun showFolder(folder: String?) {
        // A selection may point at pictures that the filter then hides.
        exitSelection()
        currentFolder = folder
    }

    val shown = if (currentFolder == null) items else items.filter { it.folder == currentFolder }
    val unfiled = items.count { it.folder == InputLibrary.NO_FOLDER }

    BackHandler(enabled = isSelectionMode && !isBatchSaving) { exitSelection() }

    val locale = LocalConfiguration.current.locales[0]
    val timestampFormat = remember(locale) { java.text.SimpleDateFormat("MM/dd HH:mm", locale) }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.input_library_title)) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStackIfResumed() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            stringResource(R.string.back),
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            // Folders are made on the web page; here they narrow what is shown.
            if (folders.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ToneFilterChip(
                        selected = currentFolder == null,
                        onClick = { showFolder(null) },
                        label = { Text(stringResource(R.string.input_library_all) + " " + items.size) },
                    )
                    ToneFilterChip(
                        selected = currentFolder == InputLibrary.NO_FOLDER,
                        onClick = { showFolder(InputLibrary.NO_FOLDER) },
                        label = { Text(stringResource(R.string.input_library_unfiled) + " " + unfiled) },
                    )
                    folders.forEach { name ->
                        ToneFilterChip(
                            selected = currentFolder == name,
                            onClick = { showFolder(name) },
                            label = { Text("$name " + items.count { it.folder == name }) },
                        )
                    }
                }
            }

            // Nothing to show: the library is empty, or the folder that is open is.
            if (loaded && shown.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        // The full width less a margin, so a long hint wraps inside the screen.
                        modifier = Modifier
                            .offset(y = (-60).dp)
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            if (items.isEmpty()) {
                                stringResource(R.string.input_library_empty)
                            } else {
                                currentFolder ?: stringResource(R.string.input_library_unfiled)
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            stringResource(
                                if (items.isEmpty()) R.string.input_library_empty_hint else R.string.input_library_folder_empty,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                Text(
                    text = stringResource(
                        R.string.input_library_count,
                        shown.size,
                        Formatter.formatShortFileSize(context, shown.sumOf { it.bytes }),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                Box(
                    modifier = Modifier.fillMaxSize(),
                ) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(shown, key = { it.id }) { image ->
                            HistoryGridTile(
                                imageFile = image.file,
                                timestamp = image.createdAt,
                                isFavorite = false,
                                isSelected = image.id in selectedIds,
                                isSelectionMode = isSelectionMode,
                                timestampFormat = timestampFormat,
                                caption = image.name,
                                onClick = {
                                    if (isSelectionMode) {
                                        if (image.id in selectedIds) selectedIds.remove(image.id) else selectedIds.add(image.id)
                                        if (selectedIds.isEmpty()) isSelectionMode = false
                                    } else {
                                        preview = image
                                    }
                                },
                                onLongClick = {
                                    if (!isSelectionMode) {
                                        isSelectionMode = true
                                        selectedIds.clear()
                                        selectedIds.add(image.id)
                                    }
                                },
                            )
                        }
                    }

                    if (isSelectionMode) {
                        val allSelected = shown.isNotEmpty() && selectedIds.size >= shown.size
                        HistorySelectionToolbar(
                            selectedCount = selectedIds.size,
                            allSelected = allSelected,
                            isBatchSaving = isBatchSaving,
                            onExit = { exitSelection() },
                            onToggleSelectAll = {
                                if (allSelected) {
                                    exitSelection()
                                } else {
                                    selectedIds.clear()
                                    selectedIds.addAll(shown.map { it.id })
                                }
                            },
                            onBatchSave = { showBatchSaveDialog = true },
                            onBatchDelete = { showBatchDeleteDialog = true },
                        )
                    }
                }
            }
        }
    }

    preview?.let { image ->
        val imagePath = image.file.absolutePath
        val previewBitmap by produceState<Bitmap?>(null, imagePath) {
            value = withContext(Dispatchers.IO) {
                BitmapFactory.decodeFile(imagePath)
            }
        }
        ZoomableImageOverlay(
            bitmap = previewBitmap,
            onDismiss = { preview = null },
            topEndContent = {
                // The stored file is copied as it is, under the name it came with.
                OverlayIconButton(
                    icon = Icons.Default.Save,
                    contentDescription = stringResource(R.string.save_image),
                    onClick = {
                        scope.launch {
                            saveImageFromFile(
                                context = context,
                                sourceFile = image.file,
                                onSuccess = {
                                    Toast.makeText(context, msgImageSaved, Toast.LENGTH_SHORT).show()
                                },
                                onError = { errorMsg ->
                                    Toast.makeText(context, errorMsg, Toast.LENGTH_SHORT).show()
                                },
                                displayName = image.name,
                            )
                        }
                    },
                )
                OverlayIconButton(
                    icon = Icons.Default.Delete,
                    contentDescription = stringResource(R.string.delete),
                    onClick = { showDeleteDialog = true },
                )
            },
        )

        if (showDeleteDialog) {
            ModelRunConfirmDialog(
                title = stringResource(R.string.delete_image),
                text = stringResource(R.string.delete_image_confirm),
                confirmText = stringResource(R.string.delete),
                destructiveConfirm = true,
                onConfirm = {
                    scope.launch(Dispatchers.IO) {
                        val deleted = inputLibrary(context).delete(listOf(image.id)) == 1
                        dropInputThumbnails(context, listOf(image.id))
                        withContext(Dispatchers.Main) {
                            showDeleteDialog = false
                            preview = null
                            Toast.makeText(
                                context,
                                if (deleted) msgDeleted else msgDeleteFailed,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        reload()
                    }
                },
                onDismiss = { showDeleteDialog = false },
            )
        }
    }

    if (showBatchSaveDialog && selectedIds.isNotEmpty()) {
        ModelRunConfirmDialog(
            title = stringResource(R.string.batch_save),
            text = pluralStringResource(
                R.plurals.batch_save_confirm,
                selectedIds.size,
                selectedIds.size,
            ),
            confirmText = stringResource(R.string.yes),
            onConfirm = {
                val ids = selectedIds.toSet()
                showBatchSaveDialog = false
                batchSaveTotal = ids.size
                batchSaveCurrent = 0
                batchSaveFailed = 0
                isBatchSaving = true
                scope.launch(Dispatchers.IO) {
                    // A picture removed meanwhile counts as not saved.
                    val chosen = items.filter { it.id in ids }
                    withContext(Dispatchers.Main) {
                        batchSaveFailed = ids.size - chosen.size
                        batchSaveCurrent = ids.size - chosen.size
                    }
                    chosen.forEach { image ->
                        var success = false
                        if (image.file.exists()) {
                            saveImageFromFile(
                                context = context,
                                sourceFile = image.file,
                                onSuccess = { success = true },
                                onError = { },
                                displayName = image.name,
                            )
                        }
                        withContext(Dispatchers.Main) {
                            batchSaveCurrent += 1
                            if (!success) batchSaveFailed += 1
                        }
                    }
                    withContext(Dispatchers.Main) {
                        val failed = batchSaveFailed
                        val saved = batchSaveTotal - failed
                        val message = if (failed == 0) {
                            resources.getQuantityString(
                                R.plurals.saved_count,
                                saved,
                                saved,
                            )
                        } else {
                            msgSavedCountWithFailed.format(saved, failed)
                        }
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        isBatchSaving = false
                        exitSelection()
                    }
                }
            },
            onDismiss = { showBatchSaveDialog = false },
        )
    }

    if (isBatchSaving) {
        BatchSaveProgressDialog(current = batchSaveCurrent, total = batchSaveTotal)
    }

    if (showBatchDeleteDialog && selectedIds.isNotEmpty()) {
        ModelRunConfirmDialog(
            title = stringResource(R.string.batch_delete),
            text = pluralStringResource(
                R.plurals.batch_delete_confirm,
                selectedIds.size,
                selectedIds.size,
            ),
            confirmText = stringResource(R.string.delete),
            destructiveConfirm = true,
            onConfirm = {
                val ids = selectedIds.toList()
                showBatchDeleteDialog = false
                scope.launch(Dispatchers.IO) {
                    val successCount = inputLibrary(context).delete(ids)
                    dropInputThumbnails(context, ids)
                    withContext(Dispatchers.Main) {
                        val failCount = ids.size - successCount
                        exitSelection()
                        val message = if (failCount == 0) {
                            resources.getQuantityString(
                                R.plurals.deleted_count,
                                successCount,
                                successCount,
                            )
                        } else {
                            msgDeletedCountWithFailed.format(successCount, failCount)
                        }
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                    reload()
                }
            },
            onDismiss = { showBatchDeleteDialog = false },
        )
    }
}
