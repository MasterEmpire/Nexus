package com.conduit.nexus

import androidx.compose.animation.* 
import androidx.compose.animation.core.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import android.content.Intent
import android.content.Context
import androidx.compose.foundation.combinedClickable
import androidx.core.content.FileProvider
import androidx.activity.compose.BackHandler

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExplorerScreen(viewModel: ConduitViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()

    val scrollKey = viewModel.getExplorerScrollKey()
    var isScrollRestored by remember(scrollKey) { mutableStateOf(false) }

    // Restore saved scroll position (index + pixel offset) before allowing scroll saver to record
    LaunchedEffect(scrollKey, viewModel.explorerFiles, viewModel.isScanningExplorer) {
        if (!viewModel.isScanningExplorer && viewModel.highlightedPath == null && !isScrollRestored) {
            if (viewModel.explorerFiles.isNotEmpty()) {
                val saved = viewModel.scrollPositions[scrollKey]
                if (saved != null && saved.first < viewModel.explorerFiles.size) {
                    listState.scrollToItem(saved.first, saved.second)
                } else {
                    listState.scrollToItem(0, 0)
                }
            }
            isScrollRestored = true
        }
    }

    // Record scroll position only after restoration completes so remounting never overwrites with (0, 0)
    LaunchedEffect(listState, scrollKey) {
        androidx.compose.runtime.snapshotFlow {
            listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }.collect { pos ->
            if (isScrollRestored && !viewModel.isScanningExplorer && viewModel.explorerFiles.isNotEmpty()) {
                viewModel.scrollPositions[scrollKey] = pos
            }
        }
    }
    
    val currentCategory = viewModel.explorerCategory
    val isScanning = viewModel.isScanningExplorer

    LaunchedEffect(Unit) {
        viewModel.refreshDashboard(context)
    }

    // Robust Auto-Scroll for AI Navigation
    LaunchedEffect(viewModel.explorerFiles, viewModel.highlightedPath) {
        val target = viewModel.highlightedPath
        if (target != null && !viewModel.isScanningExplorer) {
            val index = viewModel.explorerFiles.indexOfFirst { 
                java.io.File(it.path).canonicalPath == java.io.File(target).canonicalPath 
            }
            if (index != -1) {
                // Give the UI a frame to settle before scrolling
                scope.launch {
                    kotlinx.coroutines.delay(200)
                    listState.animateScrollToItem(index)
                    // Keep highlighted for a bit so user sees it, then clear
                    kotlinx.coroutines.delay(3000)
                    viewModel.highlightedPath = null
                }
            }
        }
    }
    
    val showCreateDialog = viewModel.showExplorerCreateDialog
    var createType by remember { mutableStateOf("File") }
    var newItemName by remember { mutableStateOf("") }

    // Ops State
    val selectedFiles = viewModel.selectedFiles
    var showRenameDialog by remember { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    var showPropertyDialog by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }

    val bottomBarPadding by animateDpAsState(
        targetValue = if (selectedFiles.isNotEmpty() || viewModel.isExtractionMode || viewModel.isTransferMode || viewModel.isShareSaveMode || viewModel.hasUnsavedZipChanges) 96.dp else 16.dp,
        label = "bottomBarPadding"
    )
    val loadFolder = { path: String -> viewModel.loadExplorerFolder(path, context) }
    val openCategory = { cat: String -> viewModel.openExplorerCategory(context, cat) }

    val dashboardPullState = rememberPullToRefreshState()
    if (dashboardPullState.isRefreshing) {
        LaunchedEffect(true) {
            viewModel.refreshDashboard(context)
            dashboardPullState.endRefresh()
        }
    }

    val folderPullState = rememberPullToRefreshState()
    if (folderPullState.isRefreshing) {
        LaunchedEffect(true) {
            if (currentCategory == "Internal Storage") {
                loadFolder(viewModel.explorerPath)
            } else if (currentCategory == "Search Results" && viewModel.searchQuery.isNotBlank()) {
                val target = if (viewModel.explorerPath != "/storage/emulated/0") viewModel.explorerPath else null
                val results = withContext(Dispatchers.IO) {
                    FileScanner.searchFilesNative(context, viewModel.searchQuery, target, viewModel.showHiddenFiles)
                }
                viewModel.explorerFiles = results.sortedByDescending { it.path in viewModel.pinnedPaths }
            } else if (currentCategory != null) {
                openCategory(currentCategory)
            }
            folderPullState.endRefresh()
        }
    }

    val handleBackNavigation = {
        viewModel.isSearching = false
        val retCat = viewModel.explorerReturnCategory
        val entryPath = viewModel.explorerEntryPath

        if (currentCategory == "Search Results") {
            viewModel.explorerReturnCategory = null
            viewModel.explorerEntryPath = null
            when (retCat) {
                null -> viewModel.explorerCategory = null
                "Internal Storage" -> loadFolder(viewModel.explorerPath)
                else -> openCategory(retCat)
            }
        } else if (currentCategory == "Internal Storage" && retCat != null && viewModel.explorerPath == entryPath) {
            viewModel.explorerReturnCategory = null
            viewModel.explorerEntryPath = null
            openCategory(retCat)
        } else if (currentCategory == "Internal Storage" && viewModel.explorerPath != "/storage/emulated/0") {
            val current = viewModel.explorerPath
            val parent = if (current.contains("!/")) {
                val lastSep = current.lastIndexOf("!/")
                val archivePrefix = current.substring(0, lastSep)
                val intPart = current.substring(lastSep + 2).removeSuffix("/")
                if (intPart.isEmpty()) {
                    if (archivePrefix.contains("!/")) {
                        val outerSep = archivePrefix.lastIndexOf("!/")
                        val outerPrefix = archivePrefix.substring(0, outerSep)
                        val relArchive = archivePrefix.substring(outerSep + 2)
                        val relParent = relArchive.substringBeforeLast('/', "")
                        if (relParent.isEmpty()) "$outerPrefix!/" else "$outerPrefix!/$relParent/"
                    } else {
                        java.io.File(archivePrefix).parent ?: "/storage/emulated/0"
                    }
                } else {
                    val p = intPart.substringBeforeLast('/', "")
                    if (p.isEmpty()) "$archivePrefix!/" else "$archivePrefix!/$p/"
                }
            } else {
                java.io.File(current).parent ?: "/storage/emulated/0"
            }
            loadFolder(parent)
        } else {
            viewModel.explorerReturnCategory = null
            viewModel.explorerEntryPath = null
            viewModel.explorerCategory = null
        }
    }

    BackHandler(enabled = selectedFiles.isNotEmpty() || currentCategory != null) {
        if (selectedFiles.isNotEmpty()) {
            viewModel.clearSelection()
        } else {
            handleBackNavigation()
        }
    }

    Box(modifier = Modifier
        .fillMaxSize()
        .pointerInput(Unit) {
            detectTapGestures(onTap = {
                if (viewModel.searchQuery.isEmpty()) {
                    viewModel.isSearching = false
                }
                focusManager.clearFocus()
            })
        }
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            if (viewModel.isPickerMode) {
                PickerModeBanner(viewModel = viewModel, context = context)
            }


            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(dashboardPullState.nestedScrollConnection)
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = bottomBarPadding)
                ) {
                    item { Spacer(modifier = Modifier.height(8.dp)) }
                    
                    // Storage Card
                    item {
                        StorageUsageCard(
                            label = viewModel.storageLabel, 
                            percent = viewModel.storagePercent,
                            onClick = { openCategory("Internal Storage") }
                        )
                    }

                    item { Spacer(modifier = Modifier.height(16.dp)) }

                    // Category Grid
                    item {
                        CategoryGrid(onCatClick = { openCategory(it) })
                    }

                    item { Spacer(modifier = Modifier.height(16.dp)) }

                    // Dashboard Section Switcher (Recent Files vs Favorites)
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                FilterChip(
                                    selected = viewModel.dashboardListMode == "Recent",
                                    onClick = { viewModel.dashboardListMode = "Recent" },
                                    label = { Text("Recent Files", fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = Color(0xFF00E5FF).copy(alpha = 0.15f),
                                        selectedLabelColor = Color(0xFF00E5FF)
                                    )
                                )
                                FilterChip(
                                    selected = viewModel.dashboardListMode == "Favorites",
                                    onClick = { viewModel.dashboardListMode = "Favorites" },
                                    label = { 
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Default.Star, null, tint = Color(0xFFFFD740), modifier = Modifier.size(13.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Favorites (${viewModel.favoritePaths.size})", fontSize = 12.sp)
                                        }
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = Color(0xFFFFD740).copy(alpha = 0.15f),
                                        selectedLabelColor = Color(0xFFFFD740)
                                    )
                                )
                            }

                            val isRecent = viewModel.dashboardListMode == "Recent"
                            TextButton(onClick = { openCategory(if (isRecent) "Recent Files" else "Favorites") }) {
                                Text("View All", color = Color(0xFF00E5FF), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    val activeDashboardFiles = if (viewModel.dashboardListMode == "Recent") {
                        viewModel.dashboardRecentFiles
                    } else {
                        viewModel.dashboardFavoriteFiles
                    }

                    if (activeDashboardFiles.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (viewModel.dashboardListMode == "Recent") "No recent files" else "No favorite files yet. Tap 'Favourite' in the more menu to star files.",
                                    color = Color.Gray,
                                    fontSize = 12.sp,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 24.dp)
                                )
                            }
                        }
                    } else {
                        items(activeDashboardFiles, key = { it.path }) { file ->
                            FileRow(
                                file = file, 
                                isHighlighted = selectedFiles.contains(file),
                                isPinned = viewModel.pinnedPaths.contains(file.path),
                                isFavorite = viewModel.favoritePaths.contains(file.path),
                                onClick = {
                                    if (viewModel.isPickerMode) {
                                        if (viewModel.pickerAllowMultiple) {
                                            viewModel.toggleSelection(file)
                                        } else {
                                            viewModel.finishPicking(context, listOf(file))
                                        }
                                    } else if (selectedFiles.isNotEmpty()) {
                                        viewModel.toggleSelection(file) 
                                    } else {
                                        viewModel.onFileClicked(file, context, loadFolder)
                                    }
                                },
                                onLongClick = { viewModel.toggleSelection(file) }
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                    }
                }

                if (dashboardPullState.verticalOffset > 15f || dashboardPullState.isRefreshing) {
                    PullToRefreshContainer(
                        state = dashboardPullState,
                        modifier = Modifier.align(Alignment.TopCenter),
                        containerColor = Color(0xFF161B22),
                        contentColor = Color(0xFF00E5FF)
                    )
                }
            }
        }

        // Dynamic Category Overlay
        AnimatedVisibility(
            visible = currentCategory != null,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it })
        ) {
            Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0D1117)) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (viewModel.isPickerMode) {
                        PickerModeBanner(viewModel = viewModel, context = context)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().background(Color(0xFF161B22)).padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = {
                            viewModel.clearSelection()
                            handleBackNavigation()
                        }) {
                            Icon(Icons.Default.ArrowBack, null, tint = Color.White)
                        }
                        val isInternalRoot = currentCategory == "Internal Storage" && viewModel.explorerPath == "/storage/emulated/0"
                        
                        IconButton(onClick = { viewModel.explorerCategory = null }) {
                            Icon(Icons.Default.Home, null, tint = Color.Gray, modifier = Modifier.size(20.dp))
                        }

                        val breadcrumbScrollState = androidx.compose.foundation.rememberScrollState()
                        
                        LaunchedEffect(breadcrumbScrollState.maxValue) {
                            breadcrumbScrollState.animateScrollTo(breadcrumbScrollState.maxValue)
                        }

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(breadcrumbScrollState),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (currentCategory == "Internal Storage") {
                                val rootPath = "/storage/emulated/0"
                                val currentPath = viewModel.explorerPath
                                
                                // Root Link
                                Text(
                                    text = "Root",
                                    color = if (currentPath == rootPath) Color(0xFF00E5FF) else Color.Gray,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        viewModel.explorerReturnCategory = null
                                        viewModel.explorerEntryPath = null
                                        loadFolder(rootPath)
                                    }
                                )

                                if (currentPath != rootPath) {
                                    val subPath = currentPath.removePrefix(rootPath).removePrefix("/")
                                    val segments = subPath.split("/")
                                    var accumulatedPath = rootPath

                                    segments.forEach { segment ->
                                        if (segment.isNotEmpty()) {
                                            accumulatedPath = when {
                                                segment.endsWith("!") -> {
                                                    if (accumulatedPath.endsWith("/")) "$accumulatedPath$segment/"
                                                    else "$accumulatedPath/$segment/"
                                                }
                                                accumulatedPath.contains("!/") -> {
                                                    if (accumulatedPath.endsWith("/")) "$accumulatedPath$segment/"
                                                    else "$accumulatedPath/$segment/"
                                                }
                                                else -> "$accumulatedPath/$segment"
                                            }

                                            val targetPath = accumulatedPath.replace("!//", "!/")

                                            Icon(Icons.Default.ChevronRight, null, modifier = Modifier.size(14.dp), tint = Color.Gray)
                                            Text(
                                                text = segment.removeSuffix("!"),
                                                color = if (currentPath == targetPath) Color(0xFF00E5FF) else Color.Gray,
                                                fontWeight = if (currentPath == targetPath) FontWeight.Bold else FontWeight.Normal,
                                                fontSize = 14.sp,
                                                modifier = Modifier.clickable { loadFolder(targetPath) }
                                            )
                                        }
                                    }
                                }
                            } else {
                                // Fallback for other categories (Images, Search, etc.)
                                Text(
                                    text = currentCategory ?: "",
                                    color = Color(0xFF00E5FF),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                    
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(folderPullState.nestedScrollConnection)
                    ) {
                        if (isScanning && !folderPullState.isRefreshing) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = Color(0xFF00E5FF))
                            }
                        } else if (viewModel.explorerFiles.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState()), 
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        Icons.Default.FolderOpen, 
                                        null, 
                                        modifier = Modifier.size(64.dp), 
                                        tint = Color.Gray.copy(alpha = 0.5f)
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        "No one is home.", 
                                        style = MaterialTheme.typography.titleMedium, 
                                        color = Color.Gray
                                    )
                                    Text(
                                        "This folder is empty or no files match.", 
                                        style = MaterialTheme.typography.bodySmall, 
                                        color = Color.Gray.copy(alpha = 0.7f)
                                    )
                                }
                            }
                        } else {
                            Box(modifier = Modifier.fillMaxSize()) {
                                var isDraggingScroll by remember { mutableStateOf(false) }
                                
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp), 
                                    state = listState,
                                    contentPadding = PaddingValues(bottom = bottomBarPadding)
                                ) {
                                    items(viewModel.explorerFiles, key = { it.path }) { file ->
                                        FileRow(
                                            file = file, 
                                            isHighlighted = selectedFiles.contains(file) || file.path == viewModel.highlightedPath,
                                            isPinned = viewModel.pinnedPaths.contains(file.path),
                                            isFavorite = viewModel.favoritePaths.contains(file.path),
                                            onClick = {
                                                if (viewModel.isPickerMode) {
                                                    val isDir = java.io.File(file.path).isDirectory || file.path.contains("!/")
                                                    if (isDir) {
                                                        viewModel.onFileClicked(file, context, loadFolder)
                                                    } else if (viewModel.pickerAllowMultiple) {
                                                        viewModel.toggleSelection(file)
                                                    } else {
                                                        viewModel.finishPicking(context, listOf(file))
                                                    }
                                                } else if (selectedFiles.isNotEmpty()) {
                                                    viewModel.toggleSelection(file) 
                                                } else {
                                                    viewModel.onFileClicked(file, context, loadFolder)
                                                }
                                            },
                                            onLongClick = { viewModel.toggleSelection(file) }
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                    }
                                }

                                // Explorer Fast-Scroll Handle
                                if (viewModel.explorerFiles.size > 20) {
                                    BoxWithConstraints(modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(40.dp)) {
                                        var showScrollbar by remember { mutableStateOf(false) }
                                        var dragScrollPercent by remember { mutableFloatStateOf(0f) }
                                        
                                        LaunchedEffect(listState.isScrollInProgress, isDraggingScroll) {
                                            if (listState.isScrollInProgress || isDraggingScroll) {
                                                showScrollbar = true
                                            } else {
                                                kotlinx.coroutines.delay(1500)
                                                showScrollbar = false
                                            }
                                        }
                                        val scrollAlpha by animateFloatAsState(if (showScrollbar) 1f else 0f, label = "")
                                        val totalItems = viewModel.explorerFiles.size
                                        val maxScrollIndex = (totalItems - listState.layoutInfo.visibleItemsInfo.size).coerceAtLeast(1)
                                        val listScrollPercent = (listState.firstVisibleItemIndex.toFloat() / maxScrollIndex.toFloat()).coerceIn(0f, 1f)
                                        val currentScrollPercent = if (isDraggingScroll) dragScrollPercent else listScrollPercent

                                        Box(
                                            modifier = Modifier
                                                .offset(y = (maxHeight - 60.dp) * currentScrollPercent)
                                                .width(32.dp)
                                                .height(60.dp)
                                                .pointerInput(maxHeight, totalItems) {
                                                    detectDragGestures(
                                                        onDragStart = { 
                                                            isDraggingScroll = true 
                                                            val currentMax = (viewModel.explorerFiles.size - listState.layoutInfo.visibleItemsInfo.size).coerceAtLeast(1)
                                                            dragScrollPercent = (listState.firstVisibleItemIndex.toFloat() / currentMax.toFloat()).coerceIn(0f, 1f)
                                                        },
                                                        onDragEnd = { isDraggingScroll = false },
                                                        onDrag = { change, dragAmount ->
                                                            change.consume()
                                                            val delta = dragAmount.y / (maxHeight.toPx() - 60.dp.toPx())
                                                            dragScrollPercent = (dragScrollPercent + delta).coerceIn(0f, 1f)
                                                            val currentMax = (viewModel.explorerFiles.size - listState.layoutInfo.visibleItemsInfo.size).coerceAtLeast(1)
                                                            val targetIndex = (dragScrollPercent * currentMax).toInt().coerceIn(0, viewModel.explorerFiles.size - 1)
                                                            scope.launch { listState.scrollToItem(targetIndex) }
                                                        }
                                                    )
                                                },
                                            contentAlignment = Alignment.CenterEnd
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .width(8.dp)
                                                    .fillMaxHeight()
                                                    .padding(end = 2.dp)
                                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = scrollAlpha), RoundedCornerShape(4.dp))
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (folderPullState.verticalOffset > 15f || folderPullState.isRefreshing) {
                            PullToRefreshContainer(
                                state = folderPullState,
                                modifier = Modifier.align(Alignment.TopCenter),
                                containerColor = Color(0xFF161B22),
                                contentColor = Color(0xFF00E5FF)
                            )
                        }
                    }
                }
            }
        }

        if (showCreateDialog) {
            val createFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(100)
                try { createFocus.requestFocus() } catch (_: Exception) {}
            }
            val submitCreate = {
                if (newItemName.isNotBlank()) {
                    viewModel.createFileOrFolder(
                        context = context,
                        name = newItemName.trim(),
                        isFolder = createType == "Folder",
                        onComplete = { viewModel.refreshCurrentExplorerView(context) }
                    )
                    newItemName = ""
                    viewModel.showExplorerCreateDialog = false
                }
            }
            AlertDialog(
                onDismissRequest = { viewModel.showExplorerCreateDialog = false; newItemName = "" },
                title = { Text("Create New $createType") },
                text = {
                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            FilterChip(
                                selected = createType == "File",
                                onClick = { createType = "File" },
                                label = { Text("File") }
                            )
                            FilterChip(
                                selected = createType == "Folder",
                                onClick = { createType = "Folder" },
                                label = { Text("Folder") }
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        TextField(
                            value = newItemName,
                            onValueChange = { newItemName = it },
                            placeholder = { Text("Name") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { submitCreate() }),
                            modifier = Modifier.fillMaxWidth().focusRequester(createFocus)
                        )
                        if (createType == "File") {
                            Spacer(modifier = Modifier.height(8.dp))
                            val exts = listOf(".txt", ".json", ".js", ".html", ".py")
                            Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                exts.forEach { ext ->
                                    AssistChip(
                                        onClick = {
                                            if (!newItemName.endsWith(ext)) newItemName += ext
                                        },
                                        label = { Text(ext) },
                                        modifier = Modifier.padding(end = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { submitCreate() }) {
                        Text("Create")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.showExplorerCreateDialog = false; newItemName = "" }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Floating Options Bar
        androidx.compose.animation.AnimatedVisibility(
            visible = selectedFiles.isNotEmpty(),
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
        ) {
            Surface(
                color = Color(0xFF161B22),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 8.dp,
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.1f))
            ) {
                Row(
                    modifier = Modifier.padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${selectedFiles.size}",
                        color = Color(0xFF00E5FF),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                    if (viewModel.isPickerMode) {
                        Button(
                            onClick = { viewModel.finishPicking(context, selectedFiles.toList()) },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.AttachFile, null, tint = Color.Black, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Attach (${selectedFiles.size})", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }

                    val hasZip = selectedFiles.any { it.path.lowercase().endsWith(".zip") || it.path.contains("!/") }
                    if (hasZip && !viewModel.isPickerMode) {
                        IconButton(onClick = { viewModel.prepareExtraction() }) {
                            Icon(Icons.Default.Unarchive, "Extract", tint = Color(0xFF69F0AE))
                        }
                    }
                    val allPinned = selectedFiles.isNotEmpty() && selectedFiles.all { it.path in viewModel.pinnedPaths }
                    IconButton(onClick = { viewModel.togglePinForSelected(context) }) {
                        Icon(Icons.Default.PushPin, "Pin", tint = if (allPinned) Color(0xFFFFD740) else Color.White)
                    }
                    IconButton(onClick = { 
                        viewModel.askAiAboutSelectedItems(context, selectedFiles.toList())
                        viewModel.clearSelection()
                    }) {
                        Icon(Icons.Default.AutoAwesome, "Consult AI", tint = Color(0xFF00E5FF))
                    }
                    IconButton(onClick = { showPropertyDialog = true }) {
                        Icon(Icons.Default.Info, "Properties", tint = Color.Gray)
                    }
                    var showNukeConfirm by remember { mutableStateOf(false) }
                    if (showNukeConfirm) {
                        val firstFile = selectedFiles.firstOrNull()
                        AlertDialog(
                            onDismissRequest = { showNukeConfirm = false },
                            title = { Text("Nuke this?") },
                            text = { Text("This will delete ${if (selectedFiles.size > 1) "${selectedFiles.size} items" else firstFile?.name} forever. There is no trash bin here.") },
                            confirmButton = {
                                TextButton(onClick = {
                                    viewModel.deleteSelectedFiles(context) { viewModel.refreshCurrentExplorerView(context) }
                                    showNukeConfirm = false
                                }) { Text("Nuke ${selectedFiles.size} items", color = Color.Red) }
                            },
                            dismissButton = {
                                TextButton(onClick = { showNukeConfirm = false }) { Text("Save it") }
                            }
                        )
                    }
                    IconButton(onClick = { showNukeConfirm = true }) {
                        Icon(Icons.Default.Delete, "Delete", tint = Color.Red.copy(alpha = 0.7f))
                    }
                    if (selectedFiles.size == 1) {
                        IconButton(onClick = { showRenameDialog = true }) {
                            Icon(Icons.Default.Edit, "Rename", tint = Color.Gray)
                        }
                    }
                    Box {
                        IconButton(onClick = { showMoreMenu = true }) {
                            Icon(Icons.Default.MoreVert, "More", tint = Color.White)
                        }
                        val hasVirtualSelection = selectedFiles.any { it.path.contains("!/") }
                        DropdownMenu(expanded = showMoreMenu, onDismissRequest = { showMoreMenu = false }) {
                            val onlyFoldersSelected = selectedFiles.isNotEmpty() && !hasVirtualSelection && selectedFiles.all { java.io.File(it.path).isDirectory }
                            if (onlyFoldersSelected) {
                                DropdownMenuItem(
                                    text = { Text("Copy Skeleton") },
                                    leadingIcon = { Icon(Icons.Default.AccountTree, null, modifier = Modifier.size(18.dp)) },
                                    onClick = {
                                        showMoreMenu = false
                                        viewModel.copySelectedFolderSkeleton(context)
                                    }
                                )
                                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                            }
                            if (selectedFiles.size == 1 && !hasVirtualSelection) {
                                val singleTarget = java.io.File(selectedFiles.first().path)
                                if (!singleTarget.isDirectory) {
                                    DropdownMenuItem(
                                        text = { Text("Open with") },
                                        leadingIcon = { Icon(Icons.Default.OpenInNew, null, modifier = Modifier.size(18.dp)) },
                                        onClick = {
                                            showMoreMenu = false
                                            viewModel.clearSelection()
                                            viewModel.openFileWithChooser(context, singleTarget, forceChooser = true)
                                        }
                                    )
                                    HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                                }
                            }
                            DropdownMenuItem(
                                text = { Text("Copy") },
                                leadingIcon = { Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(18.dp)) },
                                onClick = {
                                    viewModel.prepareTransfer(isMove = false)
                                    showMoreMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Move") },
                                leadingIcon = { Icon(Icons.Default.DriveFileMove, null, modifier = Modifier.size(18.dp)) },
                                onClick = {
                                    viewModel.prepareTransfer(isMove = true)
                                    showMoreMenu = false
                                }
                            )
                            if (!hasVirtualSelection) {
                                DropdownMenuItem(
                                    text = { Text("Compress") },
                                    leadingIcon = { Icon(Icons.Default.FolderZip, null, modifier = Modifier.size(18.dp)) },
                                    onClick = {
                                        showMoreMenu = false
                                        showCompressDialog = true
                                    }
                                )
                            }
                            HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                            DropdownMenuItem(
                                text = { Text("Select All") },
                                leadingIcon = { Icon(Icons.Default.SelectAll, null, modifier = Modifier.size(18.dp)) },
                                onClick = {
                                    viewModel.selectAll()
                                    showMoreMenu = false
                                }
                            )
                            if (!hasVirtualSelection) {
                                DropdownMenuItem(
                                    text = { Text("Share") }, 
                                    leadingIcon = { Icon(Icons.Default.Share, null, modifier = Modifier.size(18.dp)) },
                                    onClick = {
                                        showMoreMenu = false
                                        selectedFiles.firstOrNull()?.let {
                                            val f = java.io.File(it.path)
                                            val intent = Intent(Intent.ACTION_SEND)
                                            intent.type = "*/*"
                                            intent.putExtra(Intent.EXTRA_STREAM, androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", f))
                                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            context.startActivity(Intent.createChooser(intent, "Share File"))
                                        }
                                    }
                                )
                            }
                            val allFavorited = selectedFiles.isNotEmpty() && selectedFiles.all { it.path in viewModel.favoritePaths }
                            DropdownMenuItem(
                                text = { Text(if (allFavorited) "Unfavourite" else "Favourite") }, 
                                leadingIcon = { 
                                    Icon(
                                        if (allFavorited) Icons.Default.Star else Icons.Default.StarBorder, 
                                        null, 
                                        tint = if (allFavorited) Color(0xFFFFD740) else Color.White,
                                        modifier = Modifier.size(18.dp)
                                    ) 
                                },
                                onClick = {
                                    viewModel.toggleFavoriteForSelected(context)
                                    showMoreMenu = false
                                }
                            )
                        }
                    }
                    IconButton(onClick = { viewModel.clearSelection() }) {
                        Icon(Icons.Default.Close, "Close", tint = Color.White)
                    }
                }
            }
        }

        if (showRenameDialog && selectedFiles.size == 1) {
            val fileToRename = selectedFiles.first()
            val renameFocus = remember { FocusRequester() }
            val isDir = java.io.File(fileToRename.path).isDirectory
            val dotIdx = if (!isDir) fileToRename.name.lastIndexOf('.') else -1
            val initialSel = if (dotIdx > 0) TextRange(0, dotIdx) else TextRange(0, fileToRename.name.length)
            var nameState by remember(fileToRename.path) {
                mutableStateOf(TextFieldValue(fileToRename.name, initialSel))
            }
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(100)
                try { renameFocus.requestFocus() } catch (_: Exception) {}
            }
            val submitRename = {
                val trimmed = nameState.text.trim()
                if (trimmed.isNotEmpty() && trimmed != fileToRename.name) {
                    viewModel.renameFile(context, fileToRename.path, trimmed) {
                        viewModel.refreshCurrentExplorerView(context)
                    }
                }
                showRenameDialog = false
                viewModel.clearSelection()
            }
            AlertDialog(
                onDismissRequest = { showRenameDialog = false },
                title = { Text("Rename") },
                text = {
                    TextField(
                        value = nameState,
                        onValueChange = { nameState = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitRename() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(renameFocus)
                    )
                },
                confirmButton = {
                    TextButton(onClick = { submitRename() }) { Text("Rename") }
                },
                dismissButton = {
                    TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
                }
            )
        }

        if (showCompressDialog && selectedFiles.isNotEmpty()) {
            val itemsToCompress = selectedFiles.toList()
            val compressFocus = remember { FocusRequester() }
            val suggestedName = remember(itemsToCompress) { viewModel.suggestZipName(itemsToCompress) }
            val dotIdx = suggestedName.lastIndexOf('.')
            val initialSel = if (dotIdx > 0) TextRange(0, dotIdx) else TextRange(0, suggestedName.length)
            var zipNameState by remember(suggestedName) {
                mutableStateOf(TextFieldValue(suggestedName, initialSel))
            }
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(100)
                try { compressFocus.requestFocus() } catch (_: Exception) {}
            }
            val submitCompress = {
                val entered = zipNameState.text.trim()
                if (entered.isNotEmpty()) {
                    showCompressDialog = false
                    viewModel.compressSelectedFiles(context, entered)
                }
            }
            AlertDialog(
                onDismissRequest = { showCompressDialog = false },
                title = {
                    Column {
                        Text("Compress to ZIP")
                        Text(
                            text = "${itemsToCompress.size} ${if (itemsToCompress.size == 1) "item" else "items"} selected",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.Gray
                        )
                    }
                },
                text = {
                    TextField(
                        value = zipNameState,
                        onValueChange = { zipNameState = it },
                        label = { Text("Archive name") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitCompress() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(compressFocus)
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { submitCompress() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                    ) {
                        Text("Compress", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showCompressDialog = false }) { Text("Cancel") }
                }
            )
        }
        val inFolderDest = viewModel.explorerCategory == "Internal Storage" || viewModel.explorerCategory == "Downloads"
        val destFolderName = if (viewModel.explorerPath.contains("!/")) {
            java.io.File(ZipArchiveManager.getRootArchivePath(viewModel.explorerPath)).parentFile?.name?.ifEmpty { "Storage" } ?: "Storage"
        } else {
            java.io.File(viewModel.explorerPath).name.ifEmpty { "Storage" }
        }
        val transferDestFolderName = if (viewModel.explorerPath.contains("!/")) {
            val (layer, rawInt) = ZipArchiveManager.splitVirtualPath(viewModel.explorerPath)
            val normInt = ZipArchiveManager.normalizeEntryPath(rawInt)
            if (normInt.isNotEmpty()) normInt.substringAfterLast('/')
            else layer.substringAfterLast('/')
        } else {
            destFolderName
        }

        // Sticky Unarchive Bar
        androidx.compose.animation.AnimatedVisibility(
            visible = viewModel.isExtractionMode,
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
        ) {
            val extractCount = viewModel.extractionQueue.size
            val extractWord = if (extractCount == 1) "item" else "items"
            val singleZipFolder = if (extractCount == 1) {
                val first = viewModel.extractionQueue.first()
                val src = if (first.path.contains("!/")) ZipArchiveManager.getRootArchivePath(first.path) else first.path
                java.io.File(src).name.removeSuffix(".zip").removeSuffix(".ZIP").ifBlank { "Extracted" }
            } else {
                "<archive>/"
            }
            val extractTitle = when {
                !inFolderDest -> "Open a folder to extract ($extractCount)"
                viewModel.extractIntoSubfolder -> "Extract into $destFolderName/$singleZipFolder/"
                else -> "Extract $extractCount $extractWord into $destFolderName?"
            }
            Surface(
                color = Color(0xFF1F2937),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF69F0AE).copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = extractTitle,
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        FilterChip(
                            selected = viewModel.extractIntoSubfolder,
                            onClick = { viewModel.extractIntoSubfolder = !viewModel.extractIntoSubfolder },
                            label = { Text("Subfolder", fontSize = 11.sp) },
                            leadingIcon = if (viewModel.extractIntoSubfolder) {
                                { Icon(Icons.Default.Check, null, modifier = Modifier.size(14.dp)) }
                            } else {
                                { Icon(Icons.Default.CreateNewFolder, null, modifier = Modifier.size(14.dp)) }
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFF69F0AE).copy(alpha = 0.2f),
                                selectedLabelColor = Color(0xFF69F0AE),
                                selectedLeadingIconColor = Color(0xFF69F0AE)
                            )
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = { viewModel.cancelExtraction() },
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Text("Cancel", color = Color.Gray)
                        }
                        Button(
                            onClick = {
                                if (inFolderDest) viewModel.startExtraction(context)
                                else openCategory("Internal Storage")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF69F0AE))
                        ) {
                            Text(if (inFolderDest) "Extract" else "Browse", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Sticky Transfer Bar (Copy / Move)
        androidx.compose.animation.AnimatedVisibility(
            visible = viewModel.isTransferMode,
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
        ) {
            val isMove = viewModel.isMoveOperation
            val transferCount = viewModel.transferQueue.size
            val itemWord = if (transferCount == 1) "item" else "items"
            val actionTitle = when {
                !inFolderDest -> "Open a folder to paste ($transferCount)"
                isMove -> "Move $transferCount $itemWord into $transferDestFolderName?"
                else -> "Copy $transferCount $itemWord into $transferDestFolderName?"
            }
            val buttonColor = if (isMove) Color(0xFFFFD740) else Color(0xFF00E5FF)

            Surface(
                color = Color(0xFF1F2937),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(1.dp, buttonColor.copy(alpha = 0.5f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = actionTitle,
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { viewModel.cancelTransfer() },
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Text("Cancel", color = Color.Gray)
                    }
                    Button(
                        onClick = {
                            if (inFolderDest) viewModel.startTransfer(context)
                            else openCategory("Internal Storage")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = buttonColor)
                    ) {
                        Text(
                            text = if (!inFolderDest) "Browse" else if (isMove) "Move" else "Copy",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Sticky Share-Save Bar
        androidx.compose.animation.AnimatedVisibility(
            visible = viewModel.isShareSaveMode,
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
        ) {
            val shareCount = viewModel.shareSaveQueue.size
            val firstName = viewModel.shareSaveQueue.firstOrNull()?.name ?: "file"
            val saveTitle = when {
                !inFolderDest -> "Open a folder to save ($shareCount)"
                shareCount == 1 -> "Save '$firstName' into $destFolderName?"
                else -> "Save $shareCount shared files into $destFolderName?"
            }

            Surface(
                color = Color(0xFF1F2937),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF00E5FF).copy(alpha = 0.55f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = saveTitle,
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { viewModel.cancelShareSave() },
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Text("Cancel", color = Color.Gray)
                    }
                    Button(
                        onClick = {
                            if (inFolderDest) viewModel.startShareSave(context)
                            else openCategory("Internal Storage")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                    ) {
                        Text(
                            text = if (inFolderDest) "Save" else "Browse",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
        // Sticky Repack Archive Bar
        var showDiscardZipConfirm by remember { mutableStateOf(false) }
        val showRepackBar = viewModel.hasUnsavedZipChanges &&
            selectedFiles.isEmpty() &&
            !viewModel.isExtractionMode &&
            !viewModel.isTransferMode &&
            !viewModel.isShareSaveMode

        androidx.compose.animation.AnimatedVisibility(
            visible = showRepackBar,
            enter = slideInVertically(initialOffsetY = { it }),
            exit = slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
        ) {
            val modRootName = viewModel.modifiedZipRootPath?.let { java.io.File(it).name } ?: "archive.zip"
            val editCount = viewModel.modifiedZipChangeCount
            Surface(
                color = Color(0xFF1F2937),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFFD740).copy(alpha = 0.6f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = modRootName,
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "$editCount unsaved ${if (editCount == 1) "edit" else "edits"}",
                            color = Color(0xFFFFD740),
                            fontSize = 11.sp
                        )
                    }
                    TextButton(
                        onClick = { showDiscardZipConfirm = true },
                        modifier = Modifier.padding(end = 4.dp)
                    ) {
                        Text("Discard", color = Color(0xFFFF5252))
                    }
                    Button(
                        onClick = { viewModel.showSaveZipDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFD740))
                    ) {
                        Text("Save Zip", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (showDiscardZipConfirm) {
            AlertDialog(
                onDismissRequest = { showDiscardZipConfirm = false },
                title = { Text("Discard archive edits?") },
                text = { Text("All staged edits, renames, moves, and deletions for this archive will be dropped.") },
                confirmButton = {
                    TextButton(onClick = {
                        showDiscardZipConfirm = false
                        viewModel.discardZipChanges(context)
                    }) {
                        Text("Discard", color = Color.Red)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDiscardZipConfirm = false }) {
                        Text("Keep Editing")
                    }
                }
            )
        }

        if (viewModel.showSaveZipDialog && viewModel.modifiedZipRootPath != null) {
            val rootZipPath = viewModel.modifiedZipRootPath!!
            val suggested = remember(rootZipPath) { viewModel.suggestRepackedZipName(rootZipPath) }
            val dotIdx = suggested.lastIndexOf('.')
            val initialSel = if (dotIdx > 0) TextRange(0, dotIdx) else TextRange(0, suggested.length)
            var outNameState by remember(suggested) {
                mutableStateOf(TextFieldValue(suggested, initialSel))
            }
            val saveFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(100)
                try { saveFocus.requestFocus() } catch (_: Exception) {}
            }
            val submitSaveZip = {
                val entered = outNameState.text.trim()
                if (entered.isNotEmpty()) {
                    viewModel.saveRepackedZip(context, entered)
                }
            }
            AlertDialog(
                onDismissRequest = { viewModel.showSaveZipDialog = false },
                title = {
                    Column {
                        Text("Save Repacked ZIP")
                        Text(
                            text = "Original '${java.io.File(rootZipPath).name}' stays untouched as backup",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF69F0AE)
                        )
                    }
                },
                text = {
                    TextField(
                        value = outNameState,
                        onValueChange = { outNameState = it },
                        label = { Text("New archive filename") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitSaveZip() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(saveFocus)
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { submitSaveZip() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFD740))
                    ) {
                        Text("Save New Zip", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.showSaveZipDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
        if (viewModel.showAppChooserDialog && viewModel.pendingOpenFile != null) {
            val file = viewModel.pendingOpenFile!!
            val options = viewModel.pendingAppOptions
            var selectedPackage by remember { mutableStateOf(options.firstOrNull()?.packageName ?: "") }

            AlertDialog(
                onDismissRequest = {
                    viewModel.showAppChooserDialog = false
                    viewModel.pendingOpenFile = null
                    viewModel.pendingOpenIntent = null
                },
                title = {
                    Column {
                        Text("Open with", style = MaterialTheme.typography.titleMedium, color = Color.White)
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.Gray,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                },
                text = {
                    androidx.compose.foundation.lazy.LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp)
                    ) {
                        items(options) { app ->
                            val isSelected = selectedPackage == app.packageName
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (isSelected) Color(0xFF00E5FF).copy(alpha = 0.15f)
                                        else Color.Transparent
                                    )
                                    .clickable { selectedPackage = app.packageName }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val bitmap = remember(app.packageName) {
                                    val d = app.icon
                                    if (d is android.graphics.drawable.BitmapDrawable && d.bitmap != null) {
                                        d.bitmap
                                    } else {
                                        val bmp = android.graphics.Bitmap.createBitmap(72, 72, android.graphics.Bitmap.Config.ARGB_8888)
                                        val c = android.graphics.Canvas(bmp)
                                        d.setBounds(0, 0, 72, 72)
                                        d.draw(c)
                                        bmp
                                    }
                                }
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = app.label,
                                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(6.dp))
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isSelected) Color(0xFF00E5FF) else Color.White,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                )
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { selectedPackage = app.packageName },
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = Color(0xFF00E5FF),
                                        unselectedColor = Color.Gray
                                    )
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            viewModel.launchPendingApp(context, selectedPackage, saveAsDefault = false)
                        }) {
                            Text("Just Once", color = Color(0xFF00E5FF))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Button(
                            onClick = {
                                viewModel.launchPendingApp(context, selectedPackage, saveAsDefault = true)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                        ) {
                            Text("Always", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        viewModel.showAppChooserDialog = false
                        viewModel.pendingOpenFile = null
                        viewModel.pendingOpenIntent = null
                    }) {
                        Text("Cancel", color = Color.Gray)
                    }
                }
            )
        }

        val showCollision = viewModel.showExtractionConflictDialog || viewModel.showTransferConflictDialog || viewModel.showShareConflictDialog
        if (showCollision) {
            val isTransfer = viewModel.showTransferConflictDialog
            val isShare = viewModel.showShareConflictDialog
            val conflicts = when {
                isShare -> viewModel.shareConflicts
                isTransfer -> viewModel.transferConflicts
                else -> viewModel.extractionConflicts
            }
            val conflictName = conflicts.firstOrNull() ?: "File"
            val count = conflicts.size
            val message = if (count == 1) {
                "\"$conflictName\" already exists in this folder. What would you like to do?"
            } else {
                "$count files already exist in this folder ($conflictName and ${count - 1} others). What would you like to do?"
            }

            AlertDialog(
                onDismissRequest = {
                    when {
                        isShare -> viewModel.showShareConflictDialog = false
                        isTransfer -> viewModel.showTransferConflictDialog = false
                        else -> viewModel.showExtractionConflictDialog = false
                    }
                },
                title = { Text("File Collision", color = Color.White) },
                text = { Text(message, color = Color.Gray) },
                confirmButton = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            when {
                                isShare -> viewModel.executeShareSave(context, ConflictResolution.SKIP)
                                isTransfer -> viewModel.executeTransfer(context, ConflictResolution.SKIP)
                                else -> viewModel.executeExtraction(context, ConflictResolution.SKIP)
                            }
                        }) {
                            Text("Skip", color = Color.Gray)
                        }
                        TextButton(onClick = {
                            when {
                                isShare -> viewModel.executeShareSave(context, ConflictResolution.REPLACE)
                                isTransfer -> viewModel.executeTransfer(context, ConflictResolution.REPLACE)
                                else -> viewModel.executeExtraction(context, ConflictResolution.REPLACE)
                            }
                        }) {
                            Text("Replace", color = Color(0xFFFF5252))
                        }
                        Button(
                            onClick = {
                                when {
                                    isShare -> viewModel.executeShareSave(context, ConflictResolution.KEEP_BOTH)
                                    isTransfer -> viewModel.executeTransfer(context, ConflictResolution.KEEP_BOTH)
                                    else -> viewModel.executeExtraction(context, ConflictResolution.KEEP_BOTH)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF69F0AE))
                        ) {
                            Text("Keep Both", color = Color.Black)
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        when {
                            isShare -> viewModel.showShareConflictDialog = false
                            isTransfer -> viewModel.showTransferConflictDialog = false
                            else -> viewModel.showExtractionConflictDialog = false
                        }
                    }) {
                        Text("Cancel")
                    }
                }
            )
        }

        if (showPropertyDialog && selectedFiles.isNotEmpty()) {
            val isSingle = selectedFiles.size == 1
            val firstItem = selectedFiles.first()
            val firstIsVirtual = firstItem.path.contains("!/")
            val firstFile = java.io.File(firstItem.path)

            var computedBytes by remember(selectedFiles) { mutableStateOf<Long?>(null) }
            var computedFileCount by remember(selectedFiles) { mutableIntStateOf(0) }
            var computedFolderCount by remember(selectedFiles) { mutableIntStateOf(0) }

            LaunchedEffect(selectedFiles) {
                val stats = withContext(Dispatchers.IO) {
                    var bytes = 0L
                    var files = 0
                    var folders = 0
                    val visited = HashSet<String>()

                    fun walkRealDir(dir: java.io.File) {
                        val canon = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
                        if (!visited.add(canon)) return
                        val children = dir.listFiles() ?: return
                        for (child in children) {
                            if (child.isDirectory) {
                                folders++
                                walkRealDir(child)
                            } else {
                                files++
                                bytes += child.length()
                            }
                        }
                    }

                    selectedFiles.forEach { item ->
                        if (item.path.contains("!/")) {
                            val (layer, rawInt) = ZipArchiveManager.splitVirtualPath(item.path)
                            val norm = ZipArchiveManager.normalizeEntryPath(rawInt)
                            val entries = ZipArchiveManager.resolveEntries(context, layer)
                            val target = entries[norm]
                            if (target != null) {
                                if (!target.isDir) {
                                    files++
                                    bytes += target.size
                                } else {
                                    folders++
                                    entries.values.filter { it.path.startsWith("$norm/") }.forEach { sub ->
                                        if (sub.isDir) folders++ else {
                                            files++
                                            bytes += sub.size
                                        }
                                    }
                                }
                            }
                        } else {
                            val f = java.io.File(item.path)
                            if (f.isDirectory) {
                                folders++
                                walkRealDir(f)
                            } else if (f.exists()) {
                                files++
                                bytes += f.length()
                            }
                        }
                    }
                    Triple(bytes, files, folders)
                }
                computedBytes = stats.first
                computedFileCount = stats.second
                computedFolderCount = stats.third
            }

            val formattedTotalSize = computedBytes?.let { b ->
                val base = FileScanner.formatSize(b)
                if (computedFolderCount > 0 || !isSingle) {
                    "$base ($computedFileCount ${if (computedFileCount == 1) "file" else "files"}, $computedFolderCount ${if (computedFolderCount == 1) "folder" else "folders"})"
                } else base
            } ?: "Calculating..."

            val parentDirs = selectedFiles.map { item ->
                val path = item.path
                if (path.contains("!/")) {
                    ZipArchiveManager.getRootArchivePath(path).let { java.io.File(it).parent ?: "/storage/emulated/0" }
                } else {
                    java.io.File(path).parent ?: "/storage/emulated/0"
                }
            }.distinct()
            val isSameFolder = parentDirs.size == 1
            val commonParent = parentDirs.firstOrNull() ?: "/storage/emulated/0"

            AlertDialog(
                onDismissRequest = { showPropertyDialog = false },
                title = { 
                    Text(
                        if (isSingle) "Properties" else "Properties (${selectedFiles.size} items)",
                        color = Color.White
                    ) 
                },
                text = {
                    Column {
                        if (isSingle) {
                            Text("Name: ${firstItem.name}", style = MaterialTheme.typography.bodyMedium, color = Color.White)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("Path: ${firstItem.path}", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("Size: $formattedTotalSize", style = MaterialTheme.typography.bodySmall, color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(2.dp))
                            val modTime = if (firstIsVirtual) firstItem.lastModified else firstFile.lastModified()
                            if (modTime > 0L) {
                                Text("Modified: ${java.util.Date(modTime)}", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                            }
                        } else {
                            Text("Count: ${selectedFiles.size} items selected", style = MaterialTheme.typography.bodyMedium, color = Color.White)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("Total Size: $formattedTotalSize", style = MaterialTheme.typography.bodySmall, color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(4.dp))
                            val locationText = if (isSameFolder) "Location: $commonParent" else "Locations: Multiple folders"
                            Text(locationText, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    val textToCopy = selectedFiles.joinToString("\n") { it.path }
                                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Paths", textToCopy))
                                    val msg = if (isSingle) "Path copied to clipboard" else "${selectedFiles.size} paths copied to clipboard"
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) { 
                                Text(if (isSingle) "Copy Path" else "Copy Paths", fontSize = 12.sp) 
                            }
                            
                            Button(
                                onClick = {
                                    if (isSameFolder) {
                                        viewModel.highlightedPath = selectedFiles.first().path
                                        viewModel.explorerCategory = "Internal Storage"
                                        loadFolder(commonParent)
                                        showPropertyDialog = false
                                        viewModel.clearSelection()
                                    }
                                },
                                enabled = isSameFolder,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF00E5FF),
                                    disabledContainerColor = Color.White.copy(alpha = 0.1f),
                                    disabledContentColor = Color.Gray
                                )
                            ) { 
                                Text("Open Location", color = if (isSameFolder) Color.Black else Color.Gray, fontSize = 12.sp) 
                            }
                        }
                    }
                },
                confirmButton = { 
                    TextButton(onClick = { 
                        showPropertyDialog = false
                        viewModel.clearSelection()
                    }) { 
                        Text("OK") 
                    } 
                }
            )
        }
    }
}

@Composable
fun StorageUsageCard(label: String, percent: Float, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(24.dp),
        color = Color.Transparent,
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.1f))
    ) {
        Box(modifier = Modifier.background(Brush.linearGradient(listOf(Color(0xFF1F2937), Color(0xFF111827)))).padding(24.dp)) {
            Column {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("Used Space", color = Color.Gray, fontSize = 12.sp)
                        Text(label, color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    }
                    Icon(Icons.Default.Memory, null, tint = Color(0xFF00E5FF))
                }
                Spacer(modifier = Modifier.height(15.dp))
                Box(modifier = Modifier.fillMaxWidth().height(8.dp).background(Color(0xFF0D1117), CircleShape)) {
                    Box(modifier = Modifier.fillMaxWidth(percent.coerceIn(0f, 1f)).fillMaxHeight().background(Color(0xFF00E5FF), CircleShape))
                }
            }
        }
    }
}

@Composable
fun CategoryGrid(onCatClick: (String) -> Unit) {
    val cats = listOf(
        Cat("Images", Icons.Default.Image, Color(0xFFFF5252)),
        Cat("Videos", Icons.Default.Videocam, Color(0xFF7C4DFF)),
        Cat("Audio", Icons.Default.MusicNote, Color(0xFF00E5FF)),
        Cat("Docs", Icons.Default.Description, Color(0xFFFFD740)),
        Cat("Downloads", Icons.Default.Download, Color(0xFF69F0AE)),
        Cat("Zips", Icons.Default.Archive, Color(0xFFFF4081))
    )
    
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            cats.take(3).forEach { CategoryItem(it, onCatClick) }
        }
        Spacer(modifier = Modifier.height(20.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            cats.takeLast(3).forEach { CategoryItem(it, onCatClick) }
        }
    }
}

@Composable
fun CategoryItem(cat: Cat, onClick: (String) -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { onClick(cat.name) }) {
        Box(
            modifier = Modifier.size(48.dp).border(1.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.05f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(cat.icon, null, tint = cat.color, modifier = Modifier.size(20.dp))
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(cat.name, color = Color.Gray, fontSize = 11.sp)
    }
}

@Composable
fun ExpandingSearch(isExpanded: Boolean, query: String, onQueryChange: (String) -> Unit, onToggle: () -> Unit, onSearch: () -> Unit) {
    val width by animateDpAsState(targetValue = if (isExpanded) 240.dp else 45.dp, animationSpec = spring(stiffness = Spring.StiffnessLow))
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(isExpanded) {
        if (isExpanded) {
            kotlinx.coroutines.delay(120)
            try { focusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    Surface(
        modifier = Modifier.width(width).height(45.dp),
        shape = RoundedCornerShape(22.dp),
        color = if (isExpanded) Color(0xFF00E5FF).copy(alpha = 0.1f) else Color.White.copy(alpha = 0.05f),
        border = androidx.compose.foundation.BorderStroke(1.dp, if (isExpanded) Color(0xFF00E5FF) else Color.Transparent)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp)) {
            Icon(
                Icons.Default.Search,
                null,
                tint = Color(0xFF00E5FF),
                modifier = Modifier.size(20.dp).clickable {
                    if (isExpanded && query.isNotBlank()) onSearch() else onToggle()
                }
            )
            if (isExpanded) {
                Box(
                    modifier = Modifier.padding(start = 8.dp).weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (query.isEmpty()) {
                        Text(
                            text = "Search files...",
                            color = Color.Gray,
                            fontSize = 14.sp,
                            maxLines = 1
                        )
                    }
                    androidx.compose.foundation.text.BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        cursorBrush = SolidColor(Color(0xFF00E5FF)),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onSearch() })
                    )
                }
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Clear search",
                    tint = Color.Gray,
                    modifier = Modifier.size(18.dp).clickable { onToggle() }
                )
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun FileRow(file: FileItem, isHighlighted: Boolean = false, isPinned: Boolean = false, isFavorite: Boolean = false, onClick: () -> Unit = {}, onLongClick: () -> Unit = {}) {
    val context = LocalContext.current
    val ext = remember(file.name) { file.name.substringAfterLast('.', "").lowercase() }
    val isVid = remember(ext) { listOf("mp4", "mkv", "avi", "mov", "webm").contains(ext) }
    val isMedia = remember(file.path, ext) {
        !file.path.contains("!/") && (ext == "apk" || isVid || listOf("jpg", "jpeg", "png", "webp", "gif", "bmp").contains(ext))
    }
    val cacheKey = remember(file.path, file.lastModified, file.size) { ThumbnailLoader.getCacheKey(file) }
    var mediaThumbnail by remember(cacheKey) { mutableStateOf(ThumbnailLoader.getFromCache(cacheKey)) }

    if (isMedia && mediaThumbnail == null) {
        LaunchedEffect(cacheKey) {
            val bitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                ThumbnailLoader.loadThumbnail(context, file, targetSize = 144)
            }
            if (bitmap != null) {
                mediaThumbnail = bitmap
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth()
            .then(
                if (isHighlighted) Modifier.border(1.dp, Color(0xFF00E5FF), RoundedCornerShape(10.dp))
                else Modifier
            )
            .background(
                if (isHighlighted) Color(0xFF00E5FF).copy(alpha = 0.1f) 
                else Color.White.copy(alpha = 0.03f), 
                RoundedCornerShape(10.dp)
            )
            .combinedClickable(
                onClick = { onClick() },
                onLongClick = { onLongClick() }
            )
            .padding(vertical = 8.dp, horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (mediaThumbnail != null) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.4f))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = mediaThumbnail!!,
                    contentDescription = "Thumbnail",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
                if (isVid) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .background(Color.Black.copy(alpha = 0.6f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(file.color.copy(alpha = 0.12f))
                    .border(1.dp, file.color.copy(alpha = 0.25f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(file.icon, null, tint = file.color, modifier = Modifier.size(24.dp))
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.name, 
                color = Color.White, 
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            Text(
                text = file.meta, 
                color = Color.Gray, 
                fontSize = 11.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
        if (isPinned) {
            Icon(Icons.Default.PushPin, "Pinned", tint = Color(0xFFFFD740), modifier = Modifier.size(16.dp))
        }
        if (isFavorite) {
            if (isPinned) Spacer(modifier = Modifier.width(4.dp))
            Icon(Icons.Default.Star, "Favorite", tint = Color(0xFFFFD740), modifier = Modifier.size(16.dp))
        }
    }
}

// Helper Models relocated to Models.kt
@Composable
private fun PickerModeBanner(viewModel: ConduitViewModel, context: Context) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        color = Color(0xFF00E5FF).copy(alpha = 0.12f),
        shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF00E5FF).copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.AttachFile, null, tint = Color(0xFF00E5FF), modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (viewModel.pickerAllowMultiple) "Select files & tap Attach" else "Tap a file to attach",
                    color = Color(0xFF00E5FF),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(
                onClick = { viewModel.cancelPicking(context) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text("Cancel", color = Color(0xFFFF5252), fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}