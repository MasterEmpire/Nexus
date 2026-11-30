package com.conduit.nexus

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.chaquo.python.Python
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.Color

import androidx.lifecycle.SavedStateHandle

class ConduitViewModel(private val savedStateHandle: SavedStateHandle) : ViewModel() {
    // Persist basic UI state across process death
    var currentView by mutableStateOf(savedStateHandle.get<String>("currentView") ?: "explorer")
    var explorerPath by mutableStateOf(savedStateHandle.get<String>("explorerPath") ?: "/storage/emulated/0")
    var currentSessionId by mutableStateOf(savedStateHandle.get<String>("currentSessionId"))

    var chatMessages by mutableStateOf<List<Message>>(listOf(Message(0, "AI", "Hello! I am your AI File Manager.", true)))
    var sessions by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var aiStatus by mutableStateOf<String?>(null)
    var scriptProgress by mutableFloatStateOf(0f)
    var scriptStatusText by mutableStateOf("")
    var isDataLoading by mutableStateOf(false)
    var currentCwd by mutableStateOf("/storage/emulated/0")
    var explorerCategory by mutableStateOf<String?>(null)
    var explorerFiles by mutableStateOf<List<FileItem>>(emptyList())
    var isScanningExplorer by mutableStateOf(false)
    var showExplorerCreateDialog by mutableStateOf(false)
    var showExplorerSortMenu by mutableStateOf(false)
    var explorerReturnCategory by mutableStateOf<String?>(null)
    var explorerEntryPath by mutableStateOf<String?>(null)
    var searchQuery by mutableStateOf("")
    var isSearching by mutableStateOf(false)
    var selectedFiles by mutableStateOf<Set<FileItem>>(emptySet())
    val scrollPositions = mutableMapOf<String, Pair<Int, Int>>()

    fun getExplorerScrollKey(): String {
        return if (explorerCategory == "Internal Storage") "Internal Storage:$explorerPath"
        else explorerCategory ?: "Dashboard"
    }

    var pinnedPaths by mutableStateOf<Set<String>>(emptySet())
        private set

    var favoritePaths by mutableStateOf<Set<String>>(emptySet())
        private set
    var dashboardListMode by mutableStateOf("Recent")
    var dashboardFavoriteFiles by mutableStateOf<List<FileItem>>(emptyList())

    // Cache stores: Path -> Pair(LastModifiedTimestamp, ItemCount)
    var folderCountCache = mutableMapOf<String, Pair<Long, Int>>()

    fun loadFolderCache(context: android.content.Context) {
        val file = File(context.filesDir, "folder_counts.json")
        if (file.exists()) {
            try {
                val json = org.json.JSONObject(file.readText())
                json.keys().forEach { path ->
                    val data = json.getJSONArray(path)
                    folderCountCache[path] = data.getLong(0) to data.getInt(1)
                }
            } catch(e: Exception) {}
        }
    }

    fun saveFolderCache(context: android.content.Context) {
        val file = File(context.filesDir, "folder_counts.json")
        val json = org.json.JSONObject()
        folderCountCache.forEach { (path, pair) ->
            val arr = org.json.JSONArray().apply { put(pair.first); put(pair.second) }
            json.put(path, arr)
        }
        viewModelScope.launch(Dispatchers.IO) { file.writeText(json.toString()) }
    }

    fun loadPinnedPaths(context: android.content.Context) {
        val file = File(context.filesDir, "pinned_paths.json")
        if (file.exists()) {
            try {
                val json = org.json.JSONArray(file.readText())
                val set = mutableSetOf<String>()
                for (i in 0 until json.length()) set.add(json.getString(i))
                pinnedPaths = set
            } catch(e: Exception) {}
        }
    }

    private fun savePinnedPaths(context: android.content.Context) {
        val file = File(context.filesDir, "pinned_paths.json")
        val json = org.json.JSONArray()
        pinnedPaths.forEach { json.put(it) }
        file.writeText(json.toString())
    }

    fun togglePinForSelected(context: android.content.Context) {
        val selected = selectedFiles.map { it.path }
        val allPinned = selected.all { it in pinnedPaths }
        pinnedPaths = if (allPinned) pinnedPaths - selected.toSet() else pinnedPaths + selected.toSet()
        savePinnedPaths(context)
        clearSelection()
        refreshCurrentExplorerView(context)
    }

    fun loadFavoritePaths(context: android.content.Context) {
        val file = File(context.filesDir, "favorites.json")
        if (file.exists()) {
            try {
                val json = org.json.JSONArray(file.readText())
                val set = mutableSetOf<String>()
                for (i in 0 until json.length()) set.add(json.getString(i))
                favoritePaths = set
            } catch (_: Exception) {}
        }
        refreshFavorites(context)
    }

    fun saveFavoritePaths(context: android.content.Context) {
        val file = File(context.filesDir, "favorites.json")
        val json = org.json.JSONArray()
        favoritePaths.forEach { json.put(it) }
        viewModelScope.launch(Dispatchers.IO) {
            try { file.writeText(json.toString()) } catch (_: Exception) {}
        }
    }

    fun toggleFavoriteForSelected(context: android.content.Context) {
        val selected = selectedFiles.map { it.path }
        val allFavorited = selected.isNotEmpty() && selected.all { it in favoritePaths }
        favoritePaths = if (allFavorited) favoritePaths - selected.toSet() else favoritePaths + selected.toSet()
        saveFavoritePaths(context)
        val msg = if (allFavorited) "Removed from Favorites" else "Added to Favorites"
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
        clearSelection()
        refreshFavorites(context)
    }

    fun refreshFavorites(context: android.content.Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val validPaths = favoritePaths.filter { File(it).exists() }.toSet()
            if (validPaths.size != favoritePaths.size) {
                favoritePaths = validPaths
                saveFavoritePaths(context)
            }
            val items = validPaths.mapNotNull { path ->
                try {
                    val f = File(path)
                    if (!f.exists()) return@mapNotNull null
                    val sizeStr = if (f.isDirectory) "--" else FileScanner.formatSize(f.length())
                    val timeStr = FileScanner.formatTimestamp(f.lastModified())
                    val parentFolder = path.split("/").dropLast(1).lastOrNull() ?: ""
                    val metaParts = listOf(sizeStr, timeStr, parentFolder).filter { it.isNotBlank() }
                    val (fileIcon, fileColor) = FileScanner.resolveIconAndColor(f.name, isDirectory = f.isDirectory)

                    FileItem(
                        name = f.name,
                        meta = metaParts.joinToString(" • "),
                        icon = fileIcon,
                        color = fileColor,
                        path = f.absolutePath,
                        lastModified = f.lastModified(),
                        size = f.length()
                    )
                } catch (_: Exception) { null }
            }.sortedByDescending { it.lastModified }

            withContext(Dispatchers.Main) {
                dashboardFavoriteFiles = items
            }
        }
    }
    
    var stagedFiles by mutableStateOf<List<File>>(emptyList())
        private set
    fun addStagedFile(file: File) {
        if (!stagedFiles.contains(file)) {
            stagedFiles = stagedFiles + file
            savedStateHandle["stagedFilesPaths"] = stagedFiles.map { it.absolutePath }
        }
    }
    fun removeStagedFile(file: File) {
        stagedFiles = stagedFiles.filter { it != file }
        savedStateHandle["stagedFilesPaths"] = stagedFiles.map { it.absolutePath }
    }

    var extractionQueue by mutableStateOf<List<FileItem>>(emptyList())
        private set
    fun updateExtractionQueue(list: List<FileItem>) {
        extractionQueue = list
        savedStateHandle["extractionQueuePaths"] = list.map { it.path }
    }

    var isExtractionMode by mutableStateOf(savedStateHandle.get<Boolean>("isExtractionMode") ?: false)
        private set

    var extractIntoSubfolder by mutableStateOf(false)
    var showExtractionConflictDialog by mutableStateOf(false)
    var extractionConflicts by mutableStateOf<List<String>>(emptyList())

    var extensionDefaults by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var pendingOpenFile by mutableStateOf<File?>(null)
    var pendingOpenIntent by mutableStateOf<android.content.Intent?>(null)
    var pendingAppOptions by mutableStateOf<List<AppOption>>(emptyList())
    var showAppChooserDialog by mutableStateOf(false)

    var transferQueue by mutableStateOf<List<FileItem>>(emptyList())
        private set
    var isMoveOperation by mutableStateOf(false)
        private set
    var isTransferMode by mutableStateOf(false)
        private set
    var showTransferConflictDialog by mutableStateOf(false)
    var transferConflicts by mutableStateOf<List<String>>(emptyList())
    var shareSaveQueue by mutableStateOf<List<File>>(emptyList())
        private set
    var isShareSaveMode by mutableStateOf(false)
        private set
    var showShareConflictDialog by mutableStateOf(false)
    var shareConflicts by mutableStateOf<List<String>>(emptyList())

    var isPickerMode by mutableStateOf(savedStateHandle.get<Boolean>("isPickerMode") ?: false)
    var pickerAllowMultiple by mutableStateOf(savedStateHandle.get<Boolean>("pickerAllowMultiple") ?: false)
    var pickerMimeFilter by mutableStateOf(savedStateHandle.get<String>("pickerMimeFilter") ?: "*/*")

    fun finishPicking(context: android.content.Context, files: List<FileItem>) {
        val act = context as? android.app.Activity ?: return
        if (files.isEmpty()) {
            cancelPicking(context)
            return
        }

        val uris = files.mapNotNull { item ->
            try {
                val f = File(item.path)
                if (f.exists() && f.isFile) {
                    androidx.core.content.FileProvider.getUriForFile(context, "com.conduit.nexus.provider", f)
                } else null
            } catch (_: Exception) { null }
        }

        if (uris.isEmpty()) {
            cancelPicking(context)
            return
        }

        val parentPath = try {
            val f = File(files.first().path)
            if (f.isDirectory) f.absolutePath else f.parent ?: "/storage/emulated/0"
        } catch (_: Exception) { "/storage/emulated/0" }

        val resultIntent = Intent().apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            data = uris.first()
            val clipData = android.content.ClipData.newUri(context.contentResolver, "Selected Files", uris.first())
            for (i in 1 until uris.size) {
                clipData.addItem(android.content.ClipData.Item(uris[i]))
            }
            setClipData(clipData)
            putExtra("extra_parent_path", parentPath)
        }
        act.setResult(android.app.Activity.RESULT_OK, resultIntent)
        act.finish()
    }

    fun cancelPicking(context: android.content.Context) {
        val act = context as? android.app.Activity ?: return
        act.setResult(android.app.Activity.RESULT_CANCELED)
        act.finish()
    }

    var executionProfile by mutableStateOf("Standard")
        private set

    var defaultBootSection by mutableStateOf("File Manager")
        private set

    var showHiddenFiles by mutableStateOf(false)
        private set

    fun loadSettings(context: android.content.Context) {
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences("conduit_settings", android.content.Context.MODE_PRIVATE)
        executionProfile = prefs.getString("exec_profile", "Standard") ?: "Standard"
        defaultBootSection = prefs.getString("default_boot_section", "File Manager") ?: "File Manager"
        showHiddenFiles = prefs.getBoolean("show_hidden_files", false)
        val savedSort = prefs.getString("explorer_sort_order", SortOrder.DATE_NEW.name)
        currentSortOrder = try {
            SortOrder.valueOf(savedSort ?: SortOrder.DATE_NEW.name)
        } catch (_: Exception) {
            SortOrder.DATE_NEW
        }

        if (savedStateHandle.get<String>("currentView") == null && !isPickerMode && !isShareSaveMode && editingFile == null) {
            when (defaultBootSection) {
                "AI Chat" -> { currentView = "chat"; selectedTab = 0 }
                "Manual Lab" -> { currentView = "manual" }
                else -> { currentView = "explorer"; selectedTab = 1 }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                executor.callAttr("set_profile", executionProfile)
            } catch(e: Exception) {}
        }
        loadExtensionDefaults(context)
    }

    fun loadExtensionDefaults(context: android.content.Context) {
        val file = File(context.filesDir, "extension_defaults.json")
        if (file.exists()) {
            try {
                val json = org.json.JSONObject(file.readText())
                val map = mutableMapOf<String, String>()
                json.keys().forEach { ext ->
                    map[ext] = json.getString(ext)
                }
                extensionDefaults = map
            } catch (_: Exception) {}
        }
    }

    private fun saveExtensionDefaults(context: android.content.Context) {
        val file = File(context.filesDir, "extension_defaults.json")
        val json = org.json.JSONObject()
        extensionDefaults.forEach { (ext, pkg) -> json.put(ext, pkg) }
        viewModelScope.launch(Dispatchers.IO) {
            try { file.writeText(json.toString()) } catch (_: Exception) {}
        }
    }

    fun setExtensionDefault(context: android.content.Context, ext: String, packageName: String) {
        extensionDefaults = extensionDefaults + (ext.lowercase() to packageName)
        saveExtensionDefaults(context)
    }

    fun clearExtensionDefault(context: android.content.Context, ext: String) {
        extensionDefaults = extensionDefaults - ext.lowercase()
        saveExtensionDefaults(context)
    }

    fun clearAllExtensionDefaults(context: android.content.Context) {
        extensionDefaults = emptyMap()
        saveExtensionDefaults(context)
    }

    fun launchPendingApp(context: android.content.Context, packageName: String, saveAsDefault: Boolean) {
        val file = pendingOpenFile ?: return
        val intent = pendingOpenIntent ?: return
        val ext = file.extension.lowercase()

        if (packageName == "__nexus_editor__") {
            if (saveAsDefault && ext.isNotBlank()) {
                clearExtensionDefault(context, ext)
            }
            showAppChooserDialog = false
            pendingOpenFile = null
            pendingOpenIntent = null
            pendingAppOptions = emptyList()
            openFileForEditing(file)
            return
        }

        if (saveAsDefault && ext.isNotBlank()) {
            setExtensionDefault(context, ext, packageName)
        }

        intent.setPackage(packageName)
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "Failed to launch app: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        } finally {
            showAppChooserDialog = false
            pendingOpenFile = null
            pendingOpenIntent = null
            pendingAppOptions = emptyList()
        }
    }

    fun updateSortOrder(context: android.content.Context, order: SortOrder) {
        currentSortOrder = order
        context.getSharedPreferences("conduit_settings", android.content.Context.MODE_PRIVATE)
            .edit().putString("explorer_sort_order", order.name).apply()
        refreshCurrentExplorerView(context)
    }

    fun updateDefaultBootSection(context: android.content.Context, section: String) {
        defaultBootSection = section
        context.getSharedPreferences("conduit_settings", android.content.Context.MODE_PRIVATE)
            .edit().putString("default_boot_section", section).apply()
    }
    fun updateShowHiddenFiles(context: android.content.Context, show: Boolean) {
        showHiddenFiles = show
        folderCountCache.clear()
        context.getSharedPreferences("conduit_settings", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("show_hidden_files", show).apply()
        refreshCurrentExplorerView(context)
    }

    fun updateExecutionProfile(context: android.content.Context, profile: String) {
        executionProfile = profile
        context.getSharedPreferences("conduit_settings", android.content.Context.MODE_PRIVATE)
            .edit().putString("exec_profile", profile).apply()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                executor.callAttr("set_profile", profile)
            } catch(e: Exception) {}
        }
    }
    fun updateExtractionMode(enabled: Boolean) {
        isExtractionMode = enabled
        savedStateHandle["isExtractionMode"] = enabled
    }

    // Editor & Archive Edit State
    private var appContext: android.content.Context? = null
    var editingFile by mutableStateOf<File?>(null)
    var editingVirtualPath by mutableStateOf<String?>(null)
    var hasUnsavedZipChanges by mutableStateOf(false)
    var modifiedZipRootPath by mutableStateOf<String?>(null)
    var modifiedZipChangeCount by mutableIntStateOf(0)
    var showSaveZipDialog by mutableStateOf(false)
    var editorText = ""
    var editorLines by mutableStateOf<List<String>>(emptyList())
    var hasUnsavedChanges by mutableStateOf(false)
    private var recoveryFile: File? = null
    var isEditLocked by mutableStateOf(true)
    var isLargeFileReadOnly by mutableStateOf(false)
    var largeFileTotalSizeLabel by mutableStateOf("")
    var isChunkedEditMode by mutableStateOf(false)
    var fullEditableLines: MutableList<String> = mutableListOf()
        private set
    var editChunkStartLine by mutableIntStateOf(0)
    var editChunkEndLine by mutableIntStateOf(0)
    val editChunkSize = 400

    fun loadEditChunk(aroundLine: Int): String {
        if (fullEditableLines.isEmpty()) {
            editChunkStartLine = 0
            editChunkEndLine = 0
            return ""
        }
        val safeLine = aroundLine.coerceIn(0, fullEditableLines.lastIndex)
        val start = (safeLine / editChunkSize) * editChunkSize
        val end = minOf(fullEditableLines.size, start + editChunkSize)
        editChunkStartLine = start
        editChunkEndLine = end
        return fullEditableLines.subList(start, end).joinToString("\n")
    }

    fun commitEditChunk(chunkText: String) {
        if (!isChunkedEditMode || fullEditableLines.isEmpty()) return
        val start = editChunkStartLine.coerceIn(0, fullEditableLines.size)
        val end = editChunkEndLine.coerceIn(start, fullEditableLines.size)
        val newLines = chunkText.split('\n')
        fullEditableLines.subList(start, end).clear()
        fullEditableLines.addAll(start, newLines)
        editChunkEndLine = start + newLines.size
    }

    fun switchEditChunk(currentChunkText: String, deltaPages: Int, dirty: Boolean): String {
        if (dirty) {
            commitEditChunk(currentChunkText)
            hasUnsavedChanges = true
        }
        if (fullEditableLines.isEmpty()) return ""
        val targetStart = (editChunkStartLine + deltaPages * editChunkSize)
            .coerceIn(0, fullEditableLines.lastIndex)
        return loadEditChunk(targetStart)
    }

    fun getPreviewHtmlContent(currentEditorText: String): String {
        if (isEditLocked) return editorText
        if (!isChunkedEditMode) return currentEditorText
        commitEditChunk(currentEditorText)
        return fullEditableLines.joinToString("\n")
    }
    private var activeAiJob: kotlinx.coroutines.Job? = null

    fun cancelAiRequest() {
        activeAiJob?.cancel()
        activeAiJob = null
        aiStatus = null
        scriptProgress = 0f
        viewModelScope.launch(Dispatchers.IO) {
            try { executor.callAttr("request_stop") } catch (_: Exception) {}
        }
    }

    fun persistRecoveryDraft(text: String) {
        val rec = recoveryFile ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try { rec.writeText(text) } catch (_: Exception) {}
        }
    }

    fun clearAppCache(context: android.content.Context): Long {
        var freed = 0L
        val stagingName = "zip_staging"
        fun deleteSafe(f: File) {
            if (f.isDirectory) {
                f.listFiles()?.forEach { deleteSafe(it) }
                f.delete()
            } else {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        context.cacheDir.listFiles()?.forEach { child ->
            if (hasUnsavedZipChanges && child.name == stagingName) return@forEach
            if (editingFile != null && child.name == "editor_recovery.tmp") return@forEach
            deleteSafe(child)
        }
        return freed
    }

    fun syncZipEditState() {
        val roots = ZipArchiveManager.getModifiedRootArchives()
        hasUnsavedZipChanges = roots.isNotEmpty()
        val activeRoot = if (explorerPath.contains("!/")) {
            val currentRoot = ZipArchiveManager.getRootArchivePath(explorerPath)
            if (currentRoot in roots) currentRoot else roots.firstOrNull()
        } else {
            roots.firstOrNull()
        }
        modifiedZipRootPath = activeRoot
        modifiedZipChangeCount = activeRoot?.let { ZipArchiveManager.getChangeCount(it) } ?: 0
    }
    var executionResult by mutableStateOf<String?>(null)
    var highlightedPath by mutableStateOf<String?>(null)
    var chatInput by mutableStateOf("")
    var editingMessageTimestamp by mutableStateOf<String?>(null)

    // Manual Script State
    var manualCode by mutableStateOf("import os\nprint('Hello Nexus')")
    var manualConsoleOutput by mutableStateOf("")
    var isManualRunning by mutableStateOf(false)
    var isManualAwaitingInput by mutableStateOf(false)
    var manualInputPrompt by mutableStateOf("")
    var manualInputText by mutableStateOf("")
    var savedScripts by mutableStateOf<List<SavedScript>>(emptyList())
    var activeScriptId by mutableStateOf<String?>(savedStateHandle.get<String>("activeScriptId"))
    var selectedTab by mutableIntStateOf(if (savedStateHandle.get<String>("currentView") == "chat") 0 else 1)
    var quickPills by mutableStateOf<List<QuickPill>>(listOf(
        QuickPill(title = "List Files", content = "List all files in current directory"),
        QuickPill(title = "Storage Info", content = "Show me storage statistics")
    ))

    fun loadQuickPills(context: android.content.Context) {
        val file = File(context.filesDir, "quick_pills.json")
        if (file.exists()) {
            try {
                val json = org.json.JSONArray(file.readText())
                val list = mutableListOf<QuickPill>()
                for (i in 0 until json.length()) {
                    val obj = json.getJSONObject(i)
                    list.add(QuickPill(obj.getString("id"), obj.getString("title"), obj.getString("content")))
                }
                quickPills = list
            } catch (e: Exception) { }
        }
    }

    private fun persistPills(context: android.content.Context) {
        val file = File(context.filesDir, "quick_pills.json")
        val json = org.json.JSONArray()
        quickPills.forEach {
            json.put(org.json.JSONObject().apply {
                put("id", it.id)
                put("title", it.title)
                put("content", it.content)
            })
        }
        file.writeText(json.toString())
    }

    fun savePill(context: android.content.Context, title: String, content: String, id: String? = null) {
        if (id != null) {
            quickPills = quickPills.map { if (it.id == id) it.copy(title = title, content = content) else it }
        } else {
            quickPills = quickPills + QuickPill(title = title, content = content)
        }
        persistPills(context)
    }

    fun deletePill(context: android.content.Context, id: String) {
        quickPills = quickPills.filter { it.id != id }
        persistPills(context)
    }

    fun loadSavedScripts(context: android.content.Context) {
        val file = File(context.filesDir, "scripts_history.json")
        if (file.exists()) {
            try {
                val json = org.json.JSONArray(file.readText())
                val list = mutableListOf<SavedScript>()
                for (i in 0 until json.length()) {
                    val obj = json.getJSONObject(i)
                    list.add(SavedScript(obj.getString("id"), obj.getString("title"), obj.getString("code"), obj.getLong("timestamp")))
                }
                savedScripts = list.sortedByDescending { it.timestamp }
            } catch (e: Exception) { }
        }
    }

    private fun persistScripts(context: android.content.Context) {
        val file = File(context.filesDir, "scripts_history.json")
        val json = org.json.JSONArray()
        savedScripts.forEach {
            json.put(org.json.JSONObject().apply {
                put("id", it.id)
                put("title", it.title)
                put("code", it.code)
                put("timestamp", it.timestamp)
            })
        }
        file.writeText(json.toString())
    }

    private fun generateSmartTitle(code: String): String {
        val lines = code.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val first = lines.firstOrNull() ?: "Untitled Script"
        val base = when {
            first.startsWith("#") -> first.removePrefix("#").trim().take(34)
            else -> {
                val defMatch = Regex("""^(?:async\s+)?def\s+([a-zA-Z_]\w*)\s*\(""").find(
                    lines.take(10).firstOrNull { it.startsWith("def ") || it.startsWith("async def ") } ?: ""
                )
                val classMatch = Regex("""^class\s+([a-zA-Z_]\w*)""").find(
                    lines.take(10).firstOrNull { it.startsWith("class ") } ?: ""
                )
                when {
                    defMatch != null -> "fn: ${defMatch.groupValues[1]}"
                    classMatch != null -> "class: ${classMatch.groupValues[1]}"
                    else -> first.take(30)
                }
            }
        }.ifBlank { "Untitled Script" }

        val timeSuffix = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
        val collision = savedScripts.any { it.id != activeScriptId && it.title.equals(base, ignoreCase = true) }
        return if (collision) "$base • $timeSuffix" else base
    }

    fun selectScript(script: SavedScript) {
        activeScriptId = script.id
        savedStateHandle["activeScriptId"] = script.id
        manualCode = script.code
    }

    fun createNewScript() {
        activeScriptId = null
        savedStateHandle.remove<String>("activeScriptId")
        manualCode = ""
        manualConsoleOutput = ""
    }

    fun saveScript(context: android.content.Context, code: String, customTitle: String? = null, isPaste: Boolean = false) {
        if (code.isBlank()) return
        val currentId = activeScriptId
        val activeExisting = if (currentId != null) savedScripts.find { it.id == currentId } else null

        if (activeExisting != null) {
            val updatedTitle = customTitle ?: if (isPaste && activeExisting.title.startsWith("Script ")) {
                generateSmartTitle(code)
            } else {
                activeExisting.title
            }
            val updated = activeExisting.copy(
                title = updatedTitle,
                code = code,
                timestamp = System.currentTimeMillis()
            )
            savedScripts = listOf(updated) + savedScripts.filter { it.id != currentId }
            persistScripts(context)
            return
        }

        val duplicate = savedScripts.find { it.code.trim() == code.trim() }
        if (duplicate != null) {
            activeScriptId = duplicate.id
            savedStateHandle["activeScriptId"] = duplicate.id
            return
        }

        val newScript = SavedScript(
            title = customTitle ?: generateSmartTitle(code),
            code = code
        )
        activeScriptId = newScript.id
        savedStateHandle["activeScriptId"] = newScript.id
        savedScripts = (listOf(newScript) + savedScripts).take(50)
        persistScripts(context)
    }

    fun deleteScript(context: android.content.Context, id: String) {
        savedScripts = savedScripts.filter { it.id != id }
        if (activeScriptId == id) {
            activeScriptId = null
            savedStateHandle.remove<String>("activeScriptId")
        }
        persistScripts(context)
    }

    fun renameScript(context: android.content.Context, id: String, newTitle: String) {
        savedScripts = savedScripts.map { if (it.id == id) it.copy(title = newTitle) else it }
        persistScripts(context)
    }

    fun clearManualConsole() {
        manualConsoleOutput = ""
    }

    fun stopManualCode() {
        ConduitExecutionService.stopExecution()
        isManualAwaitingInput = false
        manualInputPrompt = ""
        manualInputText = ""
    }

    fun runManualCode(context: android.content.Context) {
        if (ConduitExecutionService.isRunning) return
        saveScript(context, manualCode)
        manualConsoleOutput = ""
        isManualRunning = true
        isManualAwaitingInput = false
        manualInputPrompt = ""
        manualInputText = ""
        
        // Setup the bridge listeners
        ConduitExecutionService.outputListener = { text ->
            viewModelScope.launch(Dispatchers.Main) {
                manualConsoleOutput += text
            }
        }

        ConduitExecutionService.inputRequestListener = { prompt ->
            viewModelScope.launch(Dispatchers.Main) {
                isManualAwaitingInput = true
                manualInputPrompt = prompt
            }
        }
        
        ConduitExecutionService.onFinished = {
            viewModelScope.launch(Dispatchers.Main) {
                isManualRunning = false
                isManualAwaitingInput = false
                manualInputPrompt = ""
            }
        }

        val intent = android.content.Intent(context, ConduitExecutionService::class.java).apply {
            putExtra("code", manualCode)
        }
        
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun sendManualInput(text: String) {
        if (!isManualAwaitingInput) return
        manualConsoleOutput += "$text\n"
        ConduitExecutionService.provideInput(text)
        isManualAwaitingInput = false
        manualInputPrompt = ""
        manualInputText = ""
    }

    // Storage Stats
    var storageLabel by mutableStateOf("Calculating...")
    var storagePercent by mutableFloatStateOf(0f)
    var dashboardRecentFiles by mutableStateOf<List<FileItem>>(emptyList())
    var currentSortOrder by mutableStateOf(SortOrder.DATE_NEW)

    private val python = Python.getInstance()
    private val executor = python.getModule("executor")

    init {
        refreshSessions()
        syncCwd()
        updateStorageStats()
        
        // Restore session history if we were in a chat
        currentSessionId?.let { loadSession(it) }

        // Restore Staged Files & Extraction Queue
        savedStateHandle.get<List<String>>("stagedFilesPaths")?.let { paths ->
            stagedFiles = paths.map { File(it) }
        }
        savedStateHandle.get<List<String>>("extractionQueuePaths")?.let { paths ->
            extractionQueue = paths.map { path -> 
                FileItem(path.split("/").last(), "Pending...", androidx.compose.material.icons.Icons.Default.Refresh, androidx.compose.ui.graphics.Color.Gray, path)
            }
        }

        // Re-hook to service if it's already running from a previous process
        if (ConduitExecutionService.isRunning) {
            isManualRunning = true
            isManualAwaitingInput = ConduitExecutionService.isWaitingForInput
            ConduitExecutionService.outputListener = { text ->
                viewModelScope.launch(Dispatchers.Main) {
                    manualConsoleOutput += text
                }
            }
            ConduitExecutionService.inputRequestListener = { prompt ->
                viewModelScope.launch(Dispatchers.Main) {
                    isManualAwaitingInput = true
                    manualInputPrompt = prompt
                }
            }
            ConduitExecutionService.onFinished = {
                viewModelScope.launch(Dispatchers.Main) {
                    isManualRunning = false
                    isManualAwaitingInput = false
                    manualInputPrompt = ""
                }
            }
        }
    }

    fun initRecovery(cacheDir: File) {
        recoveryFile = File(cacheDir, "editor_recovery.tmp")
        val editingPath = savedStateHandle.get<String>("editingFilePath")
        if (editingPath != null) {
            val file = File(editingPath)
            if (file.exists()) {
                editingFile = file
                if (recoveryFile?.exists() == true) {
                    val text = recoveryFile?.readText() ?: ""
                    editorText = text
                    editorLines = text.lines()
                    hasUnsavedChanges = true
                } else {
                    openFileForEditing(file)
                }
            }
        }
    }

    fun refreshDashboard(context: android.content.Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val recent = FileScanner.getRecentFiles(context, showHiddenFiles).take(5)
            withContext(Dispatchers.Main) {
                dashboardRecentFiles = recent
                updateStorageStats()
            }
        }
        refreshFavorites(context)
    }

    fun sortWithPins(items: List<FileItem>): List<FileItem> {
        val comparator = Comparator<FileItem> { a, b ->
            val aIsDir = a.icon == Icons.Default.Folder || a.icon == Icons.Default.FolderZip
            val bIsDir = b.icon == Icons.Default.Folder || b.icon == Icons.Default.FolderZip
            if (aIsDir != bIsDir) return@Comparator if (aIsDir) -1 else 1
            when (currentSortOrder) {
                SortOrder.NAME_ASC -> a.name.lowercase().compareTo(b.name.lowercase())
                SortOrder.NAME_DESC -> b.name.lowercase().compareTo(a.name.lowercase())
                SortOrder.DATE_NEW -> b.lastModified.compareTo(a.lastModified)
                SortOrder.DATE_OLD -> a.lastModified.compareTo(b.lastModified)
                SortOrder.SIZE_LARGE -> b.size.compareTo(a.size)
                SortOrder.SIZE_SMALL -> a.size.compareTo(b.size)
            }
        }
        return items.sortedWith(comparator).sortedByDescending { it.path in pinnedPaths }
    }

    fun refreshCurrentExplorerView(context: android.content.Context) {
        when (val cat = explorerCategory) {
            null -> refreshDashboard(context)
            "Internal Storage" -> loadExplorerFolder(explorerPath, context)
            "Search Results" -> {
                if (searchQuery.isNotBlank()) {
                    isScanningExplorer = true
                    viewModelScope.launch(Dispatchers.IO) {
                        val target = if (explorerPath != "/storage/emulated/0") explorerPath else null
                        val results = FileScanner.searchFilesNative(context, searchQuery, target, showHiddenFiles)
                        val sorted = sortWithPins(results)
                        withContext(Dispatchers.Main) {
                            explorerFiles = sorted
                            isScanningExplorer = false
                        }
                    }
                } else {
                    explorerFiles = sortWithPins(explorerFiles)
                }
            }
            else -> openExplorerCategory(context, cat)
        }
    }

    fun loadExplorerFolder(path: String, context: android.content.Context? = null) {
        if (context != null) appContext = context.applicationContext
        if (explorerCategory != "Internal Storage" && explorerCategory != null) {
            explorerReturnCategory = explorerCategory
            explorerEntryPath = path
        }
        explorerCategory = "Internal Storage"
        explorerPath = path
        isScanningExplorer = true
        syncZipEditState()
        val ctx = context ?: appContext
        viewModelScope.launch(Dispatchers.IO) {
            val rawResults = if (path.contains("!/")) {
                if (ctx != null) {
                    ZipArchiveManager.listDirectory(ctx, path, currentSortOrder)
                } else {
                    val zipPath = path.substringBefore("!/")
                    val internal = path.substringAfter("!/")
                    FileScanner.getZipContents(zipPath, internal)
                }
            } else {
                val results = FileScanner.getDirectoryContents(path, currentSortOrder, folderCountCache, showHiddenFiles)
                if (context != null) {
                    saveFolderCache(context)
                }
                results
            }
            val sortedResults = rawResults.sortedByDescending { it.path in pinnedPaths }
            withContext(Dispatchers.Main) {
                explorerFiles = sortedResults
                isScanningExplorer = false
            }
        }
    }

    fun openExplorerCategory(context: android.content.Context, cat: String) {
        explorerCategory = cat
        isScanningExplorer = true
        viewModelScope.launch(Dispatchers.IO) {
            val results = when (cat) {
                "Recent Files" -> FileScanner.getRecentFiles(context, showHiddenFiles)
                "Favorites" -> {
                    val validPaths = favoritePaths.filter { File(it).exists() }.toSet()
                    validPaths.mapNotNull { path ->
                        try {
                            val f = File(path)
                            if (!f.exists()) return@mapNotNull null
                            val sizeStr = if (f.isDirectory) "--" else FileScanner.formatSize(f.length())
                            val timeStr = FileScanner.formatTimestamp(f.lastModified())
                            val parentFolder = path.split("/").dropLast(1).lastOrNull() ?: ""
                            val metaParts = listOf(sizeStr, timeStr, parentFolder).filter { it.isNotBlank() }
                            val (fileIcon, fileColor) = FileScanner.resolveIconAndColor(f.name, isDirectory = f.isDirectory)

                            FileItem(
                                name = f.name,
                                meta = metaParts.joinToString(" • "),
                                icon = fileIcon,
                                color = fileColor,
                                path = f.absolutePath,
                                lastModified = f.lastModified(),
                                size = f.length()
                            )
                        } catch (_: Exception) { null }
                    }
                }
                "Images", "Videos", "Audio" -> FileScanner.getMediaFiles(context, cat)
                "Internal Storage" -> {
                    explorerPath = "/storage/emulated/0"
                    FileScanner.getDirectoryContents(explorerPath, currentSortOrder, folderCountCache, showHiddenFiles)
                }
                "Downloads" -> {
                    explorerPath = "/storage/emulated/0/Download"
                    FileScanner.getDirectoryContents(explorerPath, currentSortOrder, folderCountCache, showHiddenFiles)
                }
                else -> {
                    val python = com.chaquo.python.Python.getInstance()
                    val executor = python.getModule("executor")
                    val list = executor.callAttr("find_files_by_type", cat.lowercase()).asList()
                    list.mapNotNull {
                        val p = it.toString()
                        val f = File(p)
                        if (!f.exists() || f.isDirectory) return@mapNotNull null

                        val sizeStr = FileScanner.formatSize(f.length())
                        val lastMod = f.lastModified()
                        val timeStr = FileScanner.formatTimestamp(lastMod)
                        val parentFolder = p.split("/").dropLast(1).lastOrNull() ?: ""
                        val metaParts = listOf(sizeStr, timeStr, parentFolder).filter { it.isNotBlank() }
                        val (fileIcon, fileColor) = FileScanner.resolveIconAndColor(f.name, isDirectory = false)

                        FileItem(
                            name = f.name,
                            meta = metaParts.joinToString(" • "),
                            icon = fileIcon,
                            color = fileColor,
                            path = p,
                            lastModified = lastMod,
                            size = f.length()
                        )
                    }
                }
            }
            val sortedResults = if (cat == "Internal Storage" || cat == "Downloads") {
                results.sortedByDescending { it.path in pinnedPaths }
            } else {
                sortWithPins(results)
            }
            withContext(Dispatchers.Main) {
                explorerFiles = sortedResults
                isScanningExplorer = false
            }
        }
    }

    fun updateStorageStats() {
        try {
            val stat = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path)
            val bytesTotal = stat.totalBytes
            val bytesAvailable = stat.availableBytes
            val bytesUsed = bytesTotal - bytesAvailable

            val totalGB = bytesTotal / (1024 * 1024 * 1024.0)
            val usedGB = bytesUsed / (1024 * 1024 * 1024.0)

            storageLabel = "${String.format("%.1f", usedGB)} GB / ${String.format("%.1f", totalGB)} GB"
            storagePercent = (usedGB.toFloat() / totalGB.toFloat())
        } catch (e: Exception) {
            storageLabel = "Error reading storage"
        }
    }

    fun refreshSessions() {
        viewModelScope.launch {
            isDataLoading = true
            sessions = SupabaseClient.fetchSessionsFromSupabase()
            isDataLoading = false
        }
    }

    fun loadSession(id: String) {
        viewModelScope.launch {
            isDataLoading = true
            currentSessionId = id
            chatMessages = SupabaseClient.fetchHistoryForSession(id)
            isDataLoading = false
        }
    }

    fun createNewChat() {
        // Lazy creation: Just clear the UI state. 
        // The actual DB session will be created in sendMessage() on the first prompt.
        currentSessionId = null
        chatMessages = listOf(Message(0, "AI", "Hello! I am your AI File Manager.", true))
        chatInput = ""
        editingMessageTimestamp = null
    }

    fun deleteSession(id: String) {
        viewModelScope.launch {
            if (SupabaseClient.deleteSessionFromSupabase(id)) {
                if (currentSessionId == id) {
                    currentSessionId = null
                    chatMessages = listOf(Message(0, "AI", "Session deleted.", true))
                }
                refreshSessions()
            }
        }
    }

    fun sendMessage(context: android.content.Context, displayAsSystem: Boolean = false) {
        if (aiStatus != null) return // Prevent concurrent calls
        val text = chatInput
        if (text.isBlank() && stagedFiles.isEmpty()) return

        val selectionContext = if (selectedFiles.isNotEmpty()) {
            "[User has selected: ${selectedFiles.joinToString { it.path }}]\n"
        } else ""
        
        val finalPrompt = if (stagedFiles.isNotEmpty()) {
            "$selectionContext[Attached Files: ${stagedFiles.joinToString { it.absolutePath }}]\n\n$text"
        } else "$selectionContext$text"

        chatInput = ""
        stagedFiles = emptyList()

        activeAiJob = viewModelScope.launch {
            try {
            aiStatus = "Thinking..."
            
            val localTimestamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(java.util.Date())

            val userMsg = Message(
                id = System.currentTimeMillis(), 
                sender = "User", 
                text = if (displayAsSystem) "[System Action]" else finalPrompt, 
                isAi = false, 
                isSystemAction = displayAsSystem, 
                timestamp = localTimestamp
            )

            if (editingMessageTimestamp != null && currentSessionId != null) {
                val msgIndex = chatMessages.indexOfFirst { it.timestamp == editingMessageTimestamp }
                if (msgIndex != -1) {
                    val tsToMatch = editingMessageTimestamp!!
                    
                    // Sequential sync: Try to kill the backend branch before updating local UI
                    val success = withContext(Dispatchers.IO) {
                        SupabaseClient.truncateHistory(currentSessionId!!, tsToMatch)
                    }
                    
                    if (success) {
                        chatMessages = chatMessages.take(msgIndex) + userMsg
                    } else {
                        withContext(Dispatchers.Main) {
                            android.widget.Toast.makeText(context, "Failed to sync edit with server. History intact.", android.widget.Toast.LENGTH_LONG).show()
                        }
                        // Still send the message so the user isn't blocked, but we don't truncate locally to match the server desync
                        chatMessages = chatMessages + userMsg 
                    }
                } else {
                    chatMessages = chatMessages + userMsg
                }
                editingMessageTimestamp = null
            } else {
                chatMessages = chatMessages + userMsg
            }

            if (currentSessionId == null) {
                val cleanText = text.trim()
                val fallbackTitle = if (cleanText.isNotBlank()) {
                    if (cleanText.length > 30) cleanText.take(30) + "..." else cleanText
                } else if (finalPrompt.contains("[Attached Files:")) {
                    "File Analysis"
                } else {
                    "New Conversation"
                }
                val newId = SupabaseClient.createNewSessionInSupabase(fallbackTitle)
                currentSessionId = newId
                refreshSessions()
            }
            
            val aiResponse = SupabaseClient.callGeminiEdgeFunction(context, finalPrompt, currentSessionId) { status ->
                viewModelScope.launch(Dispatchers.Main) {
                    if (status.contains("[PROGRESS:")) {
                        val regex = "\\[PROGRESS:(\\d+):(.*)\\]".toRegex()
                        regex.find(status)?.let { match ->
                            val (p, s) = match.destructured
                            scriptProgress = p.toFloat() / 100f
                            aiStatus = "Executing: $s"
                        }
                    } else {
                        aiStatus = status
                    }
                }
            }
            
            // Check for UI Navigation commands in the response
            try {
                if (aiResponse.startsWith("[")) {
                    val blocks = org.json.JSONArray(aiResponse)
                    for (i in 0 until blocks.length()) {
                        val block = blocks.getJSONObject(i)
                        if (block.optString("type") == "batch_op") {
                            val op = block.getString("operation")
                            val paths = block.getJSONArray("paths")
                            val dest = block.optString("destination")
                            
                            viewModelScope.launch(Dispatchers.IO) {
                                for (i in 0 until paths.length()) {
                                    val f = File(paths.getString(i))
                                    if (op == "delete") {
                                        if (f.isDirectory) f.deleteRecursively() else f.delete()
                                    } else if (op == "move" && dest.isNotEmpty()) {
                                        val target = File(dest, f.name)
                                        f.renameTo(target)
                                    }
                                }
                                withContext(Dispatchers.Main) {
                                    loadExplorerFolder(explorerPath)
                                    android.widget.Toast.makeText(context, "Batch $op complete", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        if (block.optString("type") == "ui_nav") {
                            val rawPath = block.getString("path")
                            val mode = block.getString("mode")
                            val file = java.io.File(rawPath).canonicalFile // Normalize the path
                            
                            if (file.exists()) {
                                if (mode == "direct" && file.isFile) {
                                    openFileForEditing(file)
                                    currentView = "explorer"
                                    selectedTab = 1
                                } else {
                                    // Mode 'location' - AI wants us to find the item in its folder
                                    val targetPath = file.absolutePath
                                    val parent = file.parent ?: "/storage/emulated/0"
                                    
                                    highlightedPath = targetPath
                                    explorerCategory = "Internal Storage"
                                    loadExplorerFolder(parent)
                                    currentView = "explorer"
                                    selectedTab = 1
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) { }

            chatMessages = chatMessages + Message(System.currentTimeMillis() + 1, "AI", aiResponse, true)
            
            val userMsgCount = chatMessages.count { !it.isAi && !it.isSystemAction }
            if (userMsgCount == 3 || userMsgCount == 5) {
                viewModelScope.launch {
                    SupabaseClient.generateTitleForSession(currentSessionId!!)
                    refreshSessions()
                }
            }

            syncCwd()
            aiStatus = null
            } catch (_: kotlinx.coroutines.CancellationException) {
                aiStatus = null
                scriptProgress = 0f
            } finally {
                activeAiJob = null
            }
        }
    }

    fun syncCwd() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val path = python.getModule("os").callAttr("getcwd").toString()
                withContext(Dispatchers.Main) { currentCwd = path }
            } catch (e: Exception) { }
        }
    }

    fun resetPython() {
        viewModelScope.launch(Dispatchers.IO) {
            executor.callAttr("reset_state")
            syncCwd()
        }
    }

    fun renameFile(context: android.content.Context, oldPath: String, newName: String, onComplete: () -> Unit) {
        if (oldPath.contains("!/")) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val (layer, rawInt) = ZipArchiveManager.splitVirtualPath(oldPath)
                    val norm = ZipArchiveManager.normalizeEntryPath(rawInt)
                    val parent = norm.substringBeforeLast('/', "")
                    val cleanName = ZipArchiveManager.normalizeEntryPath(newName)
                    if (cleanName.isEmpty() || cleanName.contains('/')) throw Exception("Invalid name")
                    val targetVirtual = if (parent.isEmpty()) "$layer!/$cleanName" else "$layer!/$parent/$cleanName"
                    if (ZipArchiveManager.entryExists(context, targetVirtual)) {
                        throw Exception("File already exists")
                    }
                    ZipArchiveManager.stageRename(oldPath, cleanName)
                    withContext(Dispatchers.Main) {
                        syncZipEditState()
                        android.widget.Toast.makeText(context, "Staged rename to $cleanName", android.widget.Toast.LENGTH_SHORT).show()
                        onComplete()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Error: ${e.localizedMessage}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val oldFile = File(oldPath)
                val newFile = File(oldFile.parent, newName)
                if (newFile.exists()) throw Exception("File already exists")

                val success = oldFile.renameTo(newFile)
                withContext(Dispatchers.Main) {
                    if (success) {
                        if (oldPath in favoritePaths) {
                            favoritePaths = (favoritePaths - oldPath) + newFile.absolutePath
                            saveFavoritePaths(context)
                            refreshFavorites(context)
                        }
                        if (oldPath in pinnedPaths) {
                            pinnedPaths = (pinnedPaths - oldPath) + newFile.absolutePath
                            savePinnedPaths(context)
                        }
                        android.widget.Toast.makeText(context, "Renamed to $newName", android.widget.Toast.LENGTH_SHORT).show()
                        android.media.MediaScannerConnection.scanFile(context, arrayOf(oldPath, newFile.absolutePath), null, null)
                        onComplete()
                    } else {
                        android.widget.Toast.makeText(context, "Rename failed", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Error: ${e.localizedMessage}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun toggleSelection(item: FileItem) {
        selectedFiles = if (selectedFiles.contains(item)) {
            selectedFiles - item
        } else {
            selectedFiles + item
        }
    }

    fun clearSelection() {
        selectedFiles = emptySet()
    }

    fun selectAll() {
        selectedFiles = explorerFiles.toSet()
    }

    fun deleteSelectedFiles(context: android.content.Context, onComplete: () -> Unit) {
        val filesToDelete = selectedFiles.toList()
        viewModelScope.launch(Dispatchers.IO) {
            var successCount = 0
            var virtualCount = 0
            val deletedPaths = mutableSetOf<String>()
            filesToDelete.forEach { item ->
                if (item.path.contains("!/")) {
                    ZipArchiveManager.stageDelete(item.path)
                    virtualCount++
                } else {
                    val file = File(item.path)
                    if (if (file.isDirectory) file.deleteRecursively() else file.delete()) {
                        successCount++
                        deletedPaths.add(item.path)
                    }
                    android.media.MediaScannerConnection.scanFile(context, arrayOf(item.path), null, null)
                }
            }
            withContext(Dispatchers.Main) {
                if (deletedPaths.any { it in favoritePaths }) {
                    favoritePaths = favoritePaths - deletedPaths
                    saveFavoritePaths(context)
                    refreshFavorites(context)
                }
                if (deletedPaths.any { it in pinnedPaths }) {
                    pinnedPaths = pinnedPaths - deletedPaths
                    savePinnedPaths(context)
                }
                if (virtualCount > 0) {
                    syncZipEditState()
                }
                val msg = if (virtualCount > 0 && successCount == 0) {
                    "Staged deletion of $virtualCount archive item(s)"
                } else {
                    "Deleted ${successCount + virtualCount} item(s)"
                }
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                clearSelection()
                onComplete()
            }
        }
    }

    fun deleteFile(context: android.content.Context, path: String, onComplete: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = File(path)
                val name = file.name
                val success = if (file.isDirectory) file.deleteRecursively() else file.delete()
                
                withContext(Dispatchers.Main) {
                    if (success) {
                        android.widget.Toast.makeText(context, "Deleted $name", android.widget.Toast.LENGTH_SHORT).show()
                        android.media.MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
                        onComplete()
                    } else {
                        android.widget.Toast.makeText(context, "Delete failed", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Error: ${e.localizedMessage}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun createFileOrFolder(context: android.content.Context, name: String, isFolder: Boolean, onComplete: () -> Unit) {
        if (explorerPath.contains("!/")) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val cleanName = ZipArchiveManager.normalizeEntryPath(name)
                    if (cleanName.isEmpty() || cleanName.contains('/')) {
                        throw Exception("Invalid name")
                    }
                    val basePrefix = if (explorerPath.endsWith("/")) explorerPath else "$explorerPath/"
                    val targetVirtual = "$basePrefix$cleanName"
                    if (ZipArchiveManager.entryExists(context, targetVirtual)) {
                        throw Exception("$cleanName already exists in archive")
                    }
                    if (isFolder) {
                        ZipArchiveManager.stageCreateFolder(explorerPath, cleanName)
                    } else {
                        val staged = ZipArchiveManager.createStagedFile(context, cleanName)
                        staged.writeText("")
                        ZipArchiveManager.stagePutFile(targetVirtual, staged)
                    }
                    withContext(Dispatchers.Main) {
                        syncZipEditState()
                        android.widget.Toast.makeText(context, "Staged in archive: $cleanName", android.widget.Toast.LENGTH_SHORT).show()
                        onComplete()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Error: ${e.localizedMessage}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = File(explorerPath, name)
                val success = if (isFolder) file.mkdirs() else file.createNewFile()
                
                withContext(Dispatchers.Main) {
                    if (success) {
                        android.widget.Toast.makeText(context, "Created: $name", android.widget.Toast.LENGTH_SHORT).show()
                        // Force a MediaStore scan so the system sees it
                        android.media.MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
                        onComplete()
                    } else {
                        android.widget.Toast.makeText(context, "Failed to create $name", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Error: ${e.localizedMessage}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    var viewingImageTitle by mutableStateOf<String?>(null)
    var viewingImageFile by mutableStateOf<File?>(null)
    var viewingImageGallery by mutableStateOf<List<FileItem>>(emptyList())
    var viewingImageIndex by mutableIntStateOf(0)

    private fun isImageFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")
    }

    fun openImageViewer(context: android.content.Context, item: FileItem) {
        val imagesInFolder = explorerFiles.filter { !it.path.endsWith("/") && isImageFile(it.name) }
        val gallery = if (imagesInFolder.any { it.path == item.path }) imagesInFolder else listOf(item)
        viewingImageGallery = gallery
        viewingImageIndex = gallery.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
        loadImageForViewer(context, item)
    }

    fun stepImageViewer(context: android.content.Context, delta: Int) {
        val nextIdx = viewingImageIndex + delta
        if (nextIdx in viewingImageGallery.indices) {
            viewingImageIndex = nextIdx
            loadImageForViewer(context, viewingImageGallery[nextIdx])
        }
    }

    private fun loadImageForViewer(context: android.content.Context, item: FileItem) {
        viewingImageTitle = item.name
        if (!item.path.contains("!/")) {
            viewingImageFile = File(item.path)
            return
        }
        viewingImageFile = null
        viewModelScope.launch(Dispatchers.IO) {
            val cached = ZipArchiveManager.materializeFileForEdit(context, item.path)
            withContext(Dispatchers.Main) {
                if (viewingImageTitle == item.name) {
                    if (cached != null) {
                        viewingImageFile = cached
                    } else {
                        android.widget.Toast.makeText(context, "Cannot load image from archive", android.widget.Toast.LENGTH_SHORT).show()
                        closeImageViewer()
                    }
                }
            }
        }
    }

    fun closeImageViewer() {
        viewingImageTitle = null
        viewingImageFile = null
        viewingImageGallery = emptyList()
        viewingImageIndex = 0
    }

    private fun isEditableTextFile(fileName: String): Boolean {
        val lower = fileName.lowercase()
        val ext = lower.substringAfterLast('.', "")
        val textExts = setOf(
            "txt", "py", "pyw", "js", "mjs", "cjs", "json", "kt", "kts", "java", "html", "htm",
            "css", "scss", "md", "markdown", "yml", "yaml", "c", "cpp", "cc", "h", "hpp", "ts",
            "tsx", "jsx", "xml", "svg", "sql", "log", "env", "ini", "cfg", "conf", "sh", "bash",
            "zsh", "bat", "cmd", "ps1", "gradle", "properties", "toml", "csv", "tsv", "rst",
            "tex", "srt", "vtt", "sub", "ass", "rs", "go", "rb", "php", "dart", "swift", "lua",
            "gitignore", "gitattributes", "editorconfig", "lock", "manifest", "reg", "inf"
        )
        val knownNames = setOf(
            "readme", "license", "makefile", "dockerfile", "procfile",
            "gemfile", "rakefile", "changelog", "authors", "notice", "hosts"
        )
        return (ext.isNotEmpty() && ext in textExts) || lower in knownNames
    }

    fun onFileClicked(fileItem: FileItem, context: android.content.Context, loadFolder: (String) -> Unit) {
        // Handle Virtual & Nested Archive Paths Safely
        if (fileItem.path.contains("!/")) {
            if (fileItem.path.endsWith("/")) {
                loadFolder(fileItem.path)
            } else {
                val entryFileName = fileItem.path.substringAfterLast('/')
                if (entryFileName.lowercase().endsWith(".zip")) {
                    loadFolder("${fileItem.path}!/")
                } else if (isImageFile(entryFileName)) {
                    openImageViewer(context, fileItem)
                } else if (isEditableTextFile(entryFileName)) {
                    isDataLoading = true
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            val stagedFile = ZipArchiveManager.materializeFileForEdit(context, fileItem.path)
                                ?: throw Exception("Entry not found in archive")
                            withContext(Dispatchers.Main) {
                                isDataLoading = false
                                openFileForEditing(stagedFile, virtualZipPath = fileItem.path)
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                isDataLoading = false
                                android.widget.Toast.makeText(context, "Cannot read file: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else if (entryFileName.lowercase().endsWith(".apk")) {
                    isDataLoading = true
                    android.widget.Toast.makeText(context, "Preparing APK installer...", android.widget.Toast.LENGTH_SHORT).show()
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            val apkCacheDir = File(context.cacheDir, "apk_installs").apply {
                                if (exists()) listFiles()?.forEach { it.delete() }
                                mkdirs()
                            }
                            val outApk = File(apkCacheDir, entryFileName)
                            val copied = ZipArchiveManager.copyVirtualFileTo(context, fileItem.path, outApk)
                            withContext(Dispatchers.Main) {
                                isDataLoading = false
                                if (copied && outApk.exists()) {
                                    installApkFile(context, outApk)
                                } else {
                                    android.widget.Toast.makeText(context, "APK not found in archive", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                isDataLoading = false
                                android.widget.Toast.makeText(context, "Cannot prepare APK: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    android.widget.Toast.makeText(context, "Please extract the archive to open this file.", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        val file = File(fileItem.path)
        if (file.isDirectory) {
            loadFolder(file.absolutePath)
        } else {
            val ext = file.extension.lowercase()
            if (ext == "zip") {
                loadFolder("${file.absolutePath}!/")
                return
            }

            val defaultPackage = if (ext.isNotBlank()) extensionDefaults[ext] else null
            if (defaultPackage != null) {
                val isInstalled = try {
                    context.packageManager.getPackageInfo(defaultPackage, 0)
                    true
                } catch (_: Exception) { false }

                if (isInstalled) {
                    try {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                        val explicitMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                        val mimeType = explicitMime ?: if (isEditableTextFile(file.name)) "text/plain" else (context.contentResolver.getType(uri) ?: "*/*")
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, mimeType)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            setPackage(defaultPackage)
                        }
                        context.startActivity(intent)
                        return
                    } catch (_: Exception) {}
                } else {
                    clearExtensionDefault(context, ext)
                }
            }

            if (ext == "apk") {
                installApkFile(context, file)
            } else if (isImageFile(file.name)) {
                openImageViewer(context, fileItem)
            } else if (isEditableTextFile(file.name)) {
                openFileForEditing(file)
            } else {
                openFileWithChooser(context, file, forceChooser = false)
            }
        }
    }

    fun installApkFile(context: android.content.Context, apkFile: File) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                android.widget.Toast.makeText(
                    context,
                    "Enable 'Install unknown apps' for Nexus to install APKs",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                val settingsIntent = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(settingsIntent)
                return
            }
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "Error launching installer: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun openFileWithChooser(context: android.content.Context, file: File, forceChooser: Boolean = true) {
        try {
            val ext = file.extension.lowercase()
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
            val explicitMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            val mimeType = when {
                ext == "apk" -> "application/vnd.android.package-archive"
                explicitMime != null -> explicitMime
                isEditableTextFile(file.name) -> "text/plain"
                else -> context.contentResolver.getType(uri) ?: "*/*"
            }

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val resolveInfos = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    intent,
                    android.content.pm.PackageManager.ResolveInfoFlags.of(0)
                )
            } else {
                context.packageManager.queryIntentActivities(intent, 0)
            }

            val externalOptions = resolveInfos
                .filter { it.activityInfo.packageName != context.packageName }
                .map { ri ->
                    AppOption(
                        packageName = ri.activityInfo.packageName,
                        label = ri.loadLabel(context.packageManager).toString(),
                        icon = ri.loadIcon(context.packageManager)
                    )
                }.distinctBy { it.packageName }

            val options = if (isEditableTextFile(file.name)) {
                val nexusOption = AppOption(
                    packageName = "__nexus_editor__",
                    label = "Nexus Editor (Built-in)",
                    icon = context.applicationInfo.loadIcon(context.packageManager)
                )
                listOf(nexusOption) + externalOptions
            } else {
                externalOptions
            }

            if (options.isEmpty()) {
                android.widget.Toast.makeText(context, "No app found to open this file", android.widget.Toast.LENGTH_SHORT).show()
                return
            }

            if (!forceChooser && options.size == 1) {
                launchPendingAppForSingle(context, intent, options.first().packageName)
                return
            }

            pendingOpenFile = file
            pendingOpenIntent = intent
            pendingAppOptions = options
            showAppChooserDialog = true
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "Error opening file: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchPendingAppForSingle(context: android.content.Context, intent: Intent, packageName: String) {
        intent.setPackage(packageName)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "Error opening file: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    fun askAiAboutFile(file: File) {
        addStagedFile(file)
        currentView = "chat"
        selectedTab = 0
    }

    fun askAiAboutSelectedItems(context: android.content.Context, items: List<FileItem>) {
        if (items.isEmpty()) return
        val hasVirtual = items.any { it.path.contains("!/") }
        if (!hasVirtual) {
            items.forEach { addStagedFile(File(it.path)) }
            currentView = "chat"
            selectedTab = 0
            return
        }
        isDataLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            val resolvedFiles = items.mapNotNull { item ->
                if (item.path.contains("!/")) {
                    if (item.path.endsWith("/")) null
                    else ZipArchiveManager.materializeFileForEdit(context, item.path)
                } else {
                    File(item.path)
                }
            }
            withContext(Dispatchers.Main) {
                isDataLoading = false
                resolvedFiles.forEach { addStagedFile(it) }
                currentView = "chat"
                selectedTab = 0
            }
        }
    }

    fun prepareExtraction() {
        updateExtractionQueue(selectedFiles.toList())
        updateExtractionMode(true)
        clearSelection()
    }

    fun cancelExtraction() {
        updateExtractionQueue(emptyList())
        updateExtractionMode(false)
        extractIntoSubfolder = false
    }

    fun prepareTransfer(isMove: Boolean) {
        transferQueue = selectedFiles.toList()
        isMoveOperation = isMove
        isTransferMode = true
        clearSelection()
    }

    fun cancelTransfer() {
        transferQueue = emptyList()
        isTransferMode = false
        isMoveOperation = false
        showTransferConflictDialog = false
        transferConflicts = emptyList()
    }

    private fun resolveDestinationFile(
        destDir: File,
        desiredRelativePath: String,
        resolution: ConflictResolution
    ): File? {
        val target = File(destDir, desiredRelativePath)
        if (!target.exists()) return target

        return when (resolution) {
            ConflictResolution.REPLACE -> target
            ConflictResolution.SKIP -> null
            ConflictResolution.KEEP_BOTH -> {
                val parentDir = target.parentFile ?: destDir
                val fileName = target.name
                val nameWithoutExt = if (fileName.contains(".")) fileName.substringBeforeLast(".") else fileName
                val ext = if (fileName.contains(".")) "." + fileName.substringAfterLast(".") else ""
                var counter = 1
                var candidate = File(parentDir, "$nameWithoutExt($counter)$ext")
                while (candidate.exists()) {
                    counter++
                    candidate = File(parentDir, "$nameWithoutExt($counter)$ext")
                }
                candidate
            }
        }
    }
    private fun resolveDestinationDirectory(): File {
        val destPath = if (explorerPath.contains("!/")) {
            ZipArchiveManager.getRootArchivePath(explorerPath).let { File(it).parent ?: "/storage/emulated/0" }
        } else {
            explorerPath
        }
        return File(destPath)
    }

    private fun normalizeZipEntryName(raw: String): String {
        var name = raw.replace("\\", "/")
        while (name.contains("//")) name = name.replace("//", "/")
        while (name.startsWith("/")) name = name.substring(1)
        while (name.startsWith("./")) name = name.substring(2)
        return name
    }

    private fun copyFileOrDir(src: File, dst: File, overwrite: Boolean) {
        if (src.isDirectory) {
            if (dst.exists() && !dst.isDirectory) {
                if (overwrite) {
                    if (!dst.delete()) throw Exception("Cannot overwrite file ${dst.name}")
                } else {
                    throw Exception("${dst.name} already exists")
                }
            }
            if (!dst.exists() && !dst.mkdirs()) {
                throw Exception("Cannot create folder ${dst.name}")
            }
            val children = src.listFiles() ?: emptyArray()
            for (child in children) {
                copyFileOrDir(child, File(dst, child.name), overwrite)
            }
        } else {
            dst.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw Exception("Cannot create folder ${parent.name}")
                }
            }
            if (dst.exists()) {
                if (!overwrite) return
                if (dst.isDirectory) {
                    if (!dst.deleteRecursively()) throw Exception("Cannot overwrite folder ${dst.name}")
                } else if (!dst.delete()) {
                    throw Exception("Cannot overwrite ${dst.name}")
                }
            }
            src.inputStream().use { input ->
                dst.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private fun resolveItemExtractDestDir(baseDestDir: File, item: FileItem, useSubfolder: Boolean): File {
        if (!useSubfolder) return baseDestDir
        val sourceArchive = if (item.path.contains("!/")) {
            ZipArchiveManager.getRootArchivePath(item.path)
        } else {
            item.path
        }
        val folderName = File(sourceArchive).name
            .removeSuffix(".zip")
            .removeSuffix(".ZIP")
            .ifBlank { "Extracted" }
        return File(baseDestDir, folderName)
    }

    private fun detectExtractionConflicts(context: android.content.Context): List<String> {
        val baseDestDir = resolveDestinationDirectory()
        val useSubfolder = extractIntoSubfolder
        val conflicts = mutableSetOf<String>()

        extractionQueue.forEach { item ->
            val destDir = resolveItemExtractDestDir(baseDestDir, item, useSubfolder)
            val isVirtual = item.path.contains("!/")
            if (isVirtual) {
                val (archiveLayer, rawInternal) = ZipArchiveManager.splitVirtualPath(item.path)
                val norm = ZipArchiveManager.normalizeEntryPath(rawInternal)
                val entries = ZipArchiveManager.resolveEntries(context, archiveLayer)
                val target = entries[norm] ?: return@forEach
                if (!target.isDir) {
                    val fileName = norm.substringAfterLast('/')
                    if (File(destDir, fileName).exists()) conflicts.add(fileName)
                } else {
                    val folderBase = norm.substringAfterLast('/')
                    entries.values.filter { !it.isDir && it.path.startsWith("$norm/") }.forEach { entry ->
                        val relPath = "$folderBase/${entry.path.removePrefix("$norm/")}"
                        if (File(destDir, relPath).exists()) conflicts.add(File(relPath).name)
                    }
                }
            } else {
                val entries = ZipArchiveManager.resolveEntries(context, item.path)
                entries.values.filter { !it.isDir }.forEach { entry ->
                    if (File(destDir, entry.path).exists()) {
                        conflicts.add(entry.path.substringAfterLast('/'))
                    }
                }
            }
        }
        return conflicts.toList()
    }

    fun startExtraction(context: android.content.Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val conflicts = detectExtractionConflicts(context)
            withContext(Dispatchers.Main) {
                if (conflicts.isNotEmpty()) {
                    extractionConflicts = conflicts
                    showExtractionConflictDialog = true
                } else {
                    executeExtraction(context, ConflictResolution.REPLACE)
                }
            }
        }
    }

    fun performExtraction(context: android.content.Context) {
        startExtraction(context)
    }

    private fun resolveVirtualTargetName(
        context: android.content.Context,
        destVirtualDir: String,
        desiredName: String,
        resolution: ConflictResolution
    ): String? {
        val basePrefix = if (destVirtualDir.endsWith("/")) destVirtualDir else "$destVirtualDir/"
        if (!ZipArchiveManager.entryExists(context, "$basePrefix$desiredName")) {
            return desiredName
        }
        return when (resolution) {
            ConflictResolution.REPLACE -> desiredName
            ConflictResolution.SKIP -> null
            ConflictResolution.KEEP_BOTH -> {
                val nameNoExt = if (desiredName.contains(".")) desiredName.substringBeforeLast(".") else desiredName
                val ext = if (desiredName.contains(".")) "." + desiredName.substringAfterLast(".") else ""
                var counter = 1
                var candidate = "$nameNoExt($counter)$ext"
                while (ZipArchiveManager.entryExists(context, "$basePrefix$candidate")) {
                    counter++
                    candidate = "$nameNoExt($counter)$ext"
                }
                candidate
            }
        }
    }

    private fun detectTransferConflicts(context: android.content.Context): List<String> {
        val isDestVirtual = explorerPath.contains("!/")
        if (isDestVirtual) {
            val conflicts = mutableListOf<String>()
            val basePrefix = if (explorerPath.endsWith("/")) explorerPath else "$explorerPath/"
            val (destLayer, rawDestDir) = ZipArchiveManager.splitVirtualPath(explorerPath)
            val destDirNorm = ZipArchiveManager.normalizeEntryPath(rawDestDir)

            transferQueue.forEach { item ->
                val itemName = if (item.path.contains("!/")) {
                    ZipArchiveManager.normalizeEntryPath(ZipArchiveManager.splitVirtualPath(item.path).second)
                        .substringAfterLast('/')
                } else {
                    File(item.path).name
                }
                if (itemName.isBlank()) return@forEach

                if (item.path.contains("!/")) {
                    val (srcLayer, rawSrc) = ZipArchiveManager.splitVirtualPath(item.path)
                    val srcNorm = ZipArchiveManager.normalizeEntryPath(rawSrc)
                    val targetNorm = if (destDirNorm.isEmpty()) itemName else "$destDirNorm/$itemName"
                    if (isMoveOperation && srcLayer == destLayer && srcNorm == targetNorm) {
                        return@forEach
                    }
                }

                if (ZipArchiveManager.entryExists(context, "$basePrefix$itemName")) {
                    conflicts.add(itemName)
                }
            }
            return conflicts
        }

        val destDir = resolveDestinationDirectory()
        val conflicts = mutableListOf<String>()

        transferQueue.forEach { item ->
            if (item.path.contains("!/")) {
                val (_, rawSrc) = ZipArchiveManager.splitVirtualPath(item.path)
                val itemName = ZipArchiveManager.normalizeEntryPath(rawSrc).substringAfterLast('/')
                if (itemName.isNotBlank() && File(destDir, itemName).exists()) {
                    conflicts.add(itemName)
                }
            } else {
                val src = File(item.path)
                if (!src.exists()) return@forEach
                val candidate = File(destDir, src.name)
                if (candidate.exists()) {
                    val isSameMove = isMoveOperation && (src.canonicalPath == candidate.canonicalPath)
                    if (!isSameMove) {
                        conflicts.add(src.name)
                    }
                }
            }
        }
        return conflicts
    }

    fun startTransfer(context: android.content.Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val conflicts = detectTransferConflicts(context)
            withContext(Dispatchers.Main) {
                if (conflicts.isNotEmpty()) {
                    transferConflicts = conflicts
                    showTransferConflictDialog = true
                } else {
                    executeTransfer(context, ConflictResolution.REPLACE)
                }
            }
        }
    }

    fun executeTransfer(
        context: android.content.Context,
        resolution: ConflictResolution = ConflictResolution.REPLACE
    ) {
        val isDestVirtual = explorerPath.contains("!/")
        val destVirtualDir = explorerPath
        val destDir = resolveDestinationDirectory()
        val items = transferQueue
        val isMove = isMoveOperation

        transferQueue = emptyList()
        isTransferMode = false
        isMoveOperation = false
        showTransferConflictDialog = false
        transferConflicts = emptyList()

        if (items.isEmpty()) return

        val actionName = if (isMove) "Moving" else "Copying"
        isDataLoading = true
        android.widget.Toast.makeText(context, "$actionName ${items.size} item(s)...", android.widget.Toast.LENGTH_SHORT).show()

        viewModelScope.launch(Dispatchers.IO) {
            val affectedPaths = mutableListOf<String>()
            val movedPairs = mutableListOf<Pair<String, String>>()
            var successCount = 0
            var skippedCount = 0
            var virtualEdited = false
            var realToZipMoveDowngraded = false
            val errorMessages = mutableListOf<String>()

            try {
                if (isDestVirtual) {
                    val (destLayer, rawDestDir) = ZipArchiveManager.splitVirtualPath(destVirtualDir)
                    val destDirNorm = ZipArchiveManager.normalizeEntryPath(rawDestDir)

                    items.forEach { item ->
                        try {
                            if (item.path.contains("!/")) {
                                val (srcLayer, rawSrc) = ZipArchiveManager.splitVirtualPath(item.path)
                                val srcNorm = ZipArchiveManager.normalizeEntryPath(rawSrc)
                                val itemName = srcNorm.substringAfterLast('/')
                                val targetNorm = if (destDirNorm.isEmpty()) itemName else "$destDirNorm/$itemName"

                                if (srcLayer == destLayer) {
                                    if (targetNorm == srcNorm && (isMove || resolution == ConflictResolution.REPLACE || resolution == ConflictResolution.SKIP)) {
                                        skippedCount++
                                        return@forEach
                                    }
                                    if (targetNorm.startsWith("$srcNorm/")) {
                                        errorMessages.add("Cannot ${if (isMove) "move" else "copy"} '$itemName' into itself")
                                        return@forEach
                                    }
                                }

                                val finalName = resolveVirtualTargetName(context, destVirtualDir, itemName, resolution)
                                if (finalName == null) {
                                    skippedCount++
                                    return@forEach
                                }
                                if (resolution == ConflictResolution.REPLACE) {
                                    val prefix = if (destVirtualDir.endsWith("/")) destVirtualDir else "$destVirtualDir/"
                                    if (ZipArchiveManager.entryExists(context, "$prefix$finalName")) {
                                        ZipArchiveManager.stageDelete("$prefix$finalName")
                                    }
                                }
                                ZipArchiveManager.stageCopyVirtualToVirtualLayer(
                                    context = context,
                                    srcVirtualPath = item.path,
                                    destVirtualDir = destVirtualDir,
                                    targetName = finalName,
                                    isMove = isMove
                                )
                                successCount++
                                virtualEdited = true
                            } else {
                                val src = File(item.path)
                                if (!src.exists()) {
                                    errorMessages.add("Source not found: ${item.name}")
                                    return@forEach
                                }
                                val finalName = resolveVirtualTargetName(context, destVirtualDir, src.name, resolution)
                                if (finalName == null) {
                                    skippedCount++
                                    return@forEach
                                }
                                if (resolution == ConflictResolution.REPLACE) {
                                    val prefix = if (destVirtualDir.endsWith("/")) destVirtualDir else "$destVirtualDir/"
                                    if (ZipArchiveManager.entryExists(context, "$prefix$finalName")) {
                                        ZipArchiveManager.stageDelete("$prefix$finalName")
                                    }
                                }
                                ZipArchiveManager.stageAddRealFileOrDir(context, src, destVirtualDir, finalName)
                                if (isMove) realToZipMoveDowngraded = true
                                successCount++
                                virtualEdited = true
                            }
                        } catch (e: Exception) {
                            errorMessages.add("${item.name}: ${e.message ?: "Failed"}")
                        }
                    }

                    withContext(Dispatchers.Main) {
                        isDataLoading = false
                        if (virtualEdited) syncZipEditState()
                        val msg = when {
                            errorMessages.isNotEmpty() && successCount == 0 -> errorMessages.first()
                            realToZipMoveDowngraded -> "Staged $successCount item(s) in archive (originals kept on storage until saved)"
                            successCount == 0 && skippedCount > 0 -> "Skipped $skippedCount item(s)"
                            else -> "Staged $successCount item(s) in archive"
                        }
                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                        refreshCurrentExplorerView(context)
                    }
                    return@launch
                }

                if (!destDir.exists() && !destDir.mkdirs()) {
                    throw Exception("Cannot access destination folder ${destDir.name}")
                }

                items.forEach { item ->
                    if (item.path.contains("!/")) {
                        try {
                            val (written, skipped) = ZipArchiveManager.copyVirtualEntryTreeToRealDir(
                                context = context,
                                virtualPath = item.path,
                                destDir = destDir
                            ) { relPath ->
                                resolveDestinationFile(destDir, relPath, resolution)
                            }
                            if (written.isNotEmpty()) {
                                affectedPaths.addAll(written)
                                successCount += written.size
                                if (isMove) {
                                    ZipArchiveManager.stageDelete(item.path)
                                    virtualEdited = true
                                }
                            }
                            skippedCount += skipped
                        } catch (e: Exception) {
                            errorMessages.add("${item.name}: ${e.message ?: "Failed"}")
                        }
                        return@forEach
                    }

                    val src = File(item.path)
                    if (!src.exists()) {
                        errorMessages.add("Source not found: ${item.name}")
                        return@forEach
                    }

                    val srcCanon = src.canonicalPath
                    val destCanon = destDir.canonicalPath
                    if (src.isDirectory && (destCanon == srcCanon || destCanon.startsWith("$srcCanon${File.separator}"))) {
                        errorMessages.add("Cannot ${if (isMove) "move" else "copy"} '${src.name}' into itself")
                        return@forEach
                    }

                    val directTarget = File(destDir, src.name)
                    if (srcCanon == directTarget.canonicalPath) {
                        if (isMove || resolution == ConflictResolution.REPLACE || resolution == ConflictResolution.SKIP) {
                            skippedCount++
                            return@forEach
                        }
                    }

                    val outFile = resolveDestinationFile(destDir, src.name, resolution)
                    if (outFile == null) {
                        skippedCount++
                        return@forEach
                    }

                    try {
                        if (isMove) {
                            val fastRenamed = !outFile.exists() && src.renameTo(outFile)
                            if (!fastRenamed) {
                                copyFileOrDir(src, outFile, overwrite = (resolution == ConflictResolution.REPLACE))
                                if (!outFile.exists()) {
                                    throw Exception("Failed to write ${outFile.name}")
                                }
                                val deletedSrc = if (src.isDirectory) src.deleteRecursively() else src.delete()
                                if (!deletedSrc) {
                                    throw Exception("Copied ${outFile.name}, but could not remove original")
                                }
                            }
                            successCount++
                            affectedPaths.add(src.absolutePath)
                            affectedPaths.add(outFile.absolutePath)
                            movedPairs.add(src.absolutePath to outFile.absolutePath)
                        } else {
                            copyFileOrDir(src, outFile, overwrite = (resolution == ConflictResolution.REPLACE))
                            successCount++
                            affectedPaths.add(outFile.absolutePath)
                        }
                    } catch (e: Exception) {
                        errorMessages.add("${src.name}: ${e.message ?: "Failed"}")
                    }
                }

                if (affectedPaths.isNotEmpty()) {
                    android.media.MediaScannerConnection.scanFile(
                        context,
                        affectedPaths.toTypedArray(),
                        null,
                        null
                    )
                }

                withContext(Dispatchers.Main) {
                    if (virtualEdited) syncZipEditState()
                    if (movedPairs.isNotEmpty()) {
                        var favChanged = false
                        var pinChanged = false
                        movedPairs.forEach { (oldP, newP) ->
                            if (oldP in favoritePaths) {
                                favoritePaths = (favoritePaths - oldP) + newP
                                favChanged = true
                            }
                            if (oldP in pinnedPaths) {
                                pinnedPaths = (pinnedPaths - oldP) + newP
                                pinChanged = true
                            }
                        }
                        if (favChanged) {
                            saveFavoritePaths(context)
                            refreshFavorites(context)
                        }
                        if (pinChanged) {
                            savePinnedPaths(context)
                        }
                    }

                    isDataLoading = false
                    val pastTense = if (isMove) "Moved" else "Copied"
                    val summary = when {
                        errorMessages.isNotEmpty() && successCount == 0 -> errorMessages.first()
                        errorMessages.isNotEmpty() -> "$pastTense $successCount, ${errorMessages.size} failed (${errorMessages.first()})"
                        successCount == 0 && skippedCount > 0 -> "Skipped $skippedCount item(s)"
                        skippedCount > 0 -> "$pastTense $successCount item(s) ($skippedCount skipped)"
                        else -> "$pastTense $successCount item(s)"
                    }
                    android.widget.Toast.makeText(
                        context,
                        summary,
                        if (errorMessages.isNotEmpty()) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshCurrentExplorerView(context)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(context, "Error: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun executeExtraction(context: android.content.Context, resolution: ConflictResolution = ConflictResolution.REPLACE) {
        val baseDestDir = resolveDestinationDirectory()
        val useSubfolder = extractIntoSubfolder
        val items = extractionQueue
        updateExtractionMode(false)
        updateExtractionQueue(emptyList())
        extractIntoSubfolder = false
        showExtractionConflictDialog = false
        extractionConflicts = emptyList()

        if (items.isEmpty()) return

        isDataLoading = true
        android.widget.Toast.makeText(context, "Extracting...", android.widget.Toast.LENGTH_SHORT).show()

        viewModelScope.launch(Dispatchers.IO) {
            val extractedPaths = mutableListOf<String>()
            var createdDirs = 0
            var skippedCount = 0
            val errorMessages = mutableListOf<String>()

            try {
                items.forEach { item ->
                    val destDir = resolveItemExtractDestDir(baseDestDir, item, useSubfolder)
                    if (!destDir.exists() && !destDir.mkdirs()) {
                        errorMessages.add("Cannot create folder ${destDir.name}")
                        return@forEach
                    }
                    val destCanon = destDir.canonicalPath

                    val isVirtual = item.path.contains("!/")
                    if (isVirtual) {
                        try {
                            val (written, skipped) = ZipArchiveManager.copyVirtualEntryTreeToRealDir(
                                context = context,
                                virtualPath = item.path,
                                destDir = destDir
                            ) { relPath ->
                                val candidate = resolveDestinationFile(destDir, relPath, resolution)
                                if (candidate != null && !candidate.canonicalPath.startsWith("$destCanon${File.separator}")) null
                                else candidate
                            }
                            extractedPaths.addAll(written)
                            skippedCount += skipped
                        } catch (e: Exception) {
                            errorMessages.add("${item.name}: ${e.message ?: "Extract failed"}")
                        }
                    } else {
                        val zipFile = File(item.path)
                        if (!zipFile.exists()) {
                            errorMessages.add("Archive not found: ${zipFile.name}")
                            return@forEach
                        }
                        try {
                            val entries = ZipArchiveManager.resolveEntries(context, zipFile.absolutePath)
                            entries.values.forEach { entry ->
                                if (entry.isDir) {
                                    if (File(destDir, entry.path).mkdirs()) createdDirs++
                                } else {
                                    val outFile = resolveDestinationFile(destDir, entry.path, resolution)
                                    if (outFile == null) {
                                        skippedCount++
                                    } else if (outFile.canonicalPath.startsWith("$destCanon${File.separator}")) {
                                        if (ZipArchiveManager.copyVirtualFileTo(context, "${zipFile.absolutePath}!/${entry.path}", outFile)) {
                                            extractedPaths.add(outFile.absolutePath)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            errorMessages.add("${zipFile.name}: ${e.message ?: "Invalid archive"}")
                        }
                    }
                }

                if (extractedPaths.isNotEmpty()) {
                    android.media.MediaScannerConnection.scanFile(
                        context,
                        extractedPaths.toTypedArray(),
                        null,
                        null
                    )
                }

                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    val summary = when {
                        errorMessages.isNotEmpty() && extractedPaths.isEmpty() -> "Extract failed: ${errorMessages.first()}"
                        errorMessages.isNotEmpty() -> "Extracted ${extractedPaths.size} files (${errorMessages.first()})"
                        extractedPaths.isEmpty() && skippedCount > 0 -> "Skipped $skippedCount existing file(s)"
                        extractedPaths.isEmpty() && createdDirs > 0 -> "Extracted $createdDirs folder(s)"
                        extractedPaths.isEmpty() -> "Archive had no extractable files"
                        skippedCount > 0 -> "Extracted ${extractedPaths.size} file(s) ($skippedCount skipped)"
                        else -> "Extracted ${extractedPaths.size} file(s)"
                    }
                    android.widget.Toast.makeText(
                        context,
                        summary,
                        if (errorMessages.isNotEmpty()) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshCurrentExplorerView(context)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(context, "Error: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun suggestRepackedZipName(rootArchivePath: String): String {
        val original = File(rootArchivePath)
        val parentDir = original.parentFile ?: File("/storage/emulated/0")
        val baseNoExt = original.name.removeSuffix(".zip").removeSuffix(".ZIP").ifBlank { "Archive" }
        var candidate = "${baseNoExt}_edited.zip"
        var counter = 1
        while (File(parentDir, candidate).exists()) {
            candidate = "${baseNoExt}_edited($counter).zip"
            counter++
        }
        return candidate
    }

    fun discardZipChanges(context: android.content.Context) {
        val rootPath = modifiedZipRootPath ?: return
        ZipArchiveManager.discardRootChanges(context, rootPath)
        ZipArchiveManager.clearAllCaches(context)
        syncZipEditState()
        android.widget.Toast.makeText(context, "Discarded archive edits", android.widget.Toast.LENGTH_SHORT).show()
        refreshCurrentExplorerView(context)
    }

    fun saveRepackedZip(context: android.content.Context, rawFileName: String) {
        val rootPath = modifiedZipRootPath ?: return
        showSaveZipDialog = false
        val origFile = File(rootPath)
        val parentDir = origFile.parentFile ?: File("/storage/emulated/0")
        val trimmed = rawFileName.trim().ifBlank { suggestRepackedZipName(rootPath) }
        val finalName = if (trimmed.lowercase().endsWith(".zip")) trimmed else "$trimmed.zip"
        val outZip = File(parentDir, finalName)

        isDataLoading = true
        android.widget.Toast.makeText(context, "Repacking ${finalName}...", android.widget.Toast.LENGTH_SHORT).show()

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val count = ZipArchiveManager.repackArchive(context, rootPath, outZip)
                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(outZip.absolutePath),
                    null,
                    null
                )
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    syncZipEditState()
                    highlightedPath = outZip.absolutePath
                    if (explorerPath.startsWith("$rootPath!/")) {
                        explorerPath = "${outZip.absolutePath}!/"
                        loadExplorerFolder(explorerPath, context)
                    } else {
                        refreshCurrentExplorerView(context)
                    }
                    android.widget.Toast.makeText(
                        context,
                        "Saved ${outZip.name} ($count file(s))",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(context, "Repack failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    fun getCompressDestinationDir(items: List<FileItem>): File {
        if ((explorerCategory == "Internal Storage" || explorerCategory == "Downloads") && !explorerPath.contains("!/")) {
            return File(explorerPath)
        }
        val firstParent = items.firstOrNull()?.let { File(it.path).parentFile }
        return firstParent ?: File("/storage/emulated/0")
    }

    fun suggestZipName(items: List<FileItem>): String {
        val destDir = getCompressDestinationDir(items)
        val baseName = destDir.name.ifBlank { "Archive" }
        var candidate = "$baseName.zip"
        var counter = 1
        while (File(destDir, candidate).exists()) {
            candidate = "$baseName($counter).zip"
            counter++
        }
        return candidate
    }

    fun compressSelectedFiles(context: android.content.Context, rawArchiveName: String) {
        val items = selectedFiles.toList()
        if (items.isEmpty()) return

        clearSelection()
        val trimmed = rawArchiveName.trim().ifBlank { "Archive.zip" }
        val finalName = if (trimmed.lowercase().endsWith(".zip")) trimmed else "$trimmed.zip"
        val destDir = getCompressDestinationDir(items)
        val outZip = File(destDir, finalName)
        val tempZip = File(destDir, ".tmp_nexus_${System.currentTimeMillis()}.zip")

        isDataLoading = true
        android.widget.Toast.makeText(context, "Compressing ${items.size} item(s)...", android.widget.Toast.LENGTH_SHORT).show()

        viewModelScope.launch(Dispatchers.IO) {
            var fileCount = 0
            val buffer = ByteArray(8192)
            try {
                if (!destDir.exists() && !destDir.mkdirs()) {
                    throw Exception("Cannot access destination folder ${destDir.name}")
                }
                val tempCanon = tempZip.canonicalPath
                val outCanon = outZip.canonicalPath

                java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(tempZip.outputStream())).use { zos ->
                    fun addEntry(file: File, entryPath: String) {
                        if (!file.exists()) return
                        val canon = file.canonicalPath
                        if (canon == tempCanon || canon == outCanon) return

                        if (file.isDirectory) {
                            val dirEntryName = if (entryPath.endsWith("/")) entryPath else "$entryPath/"
                            val dirEntry = java.util.zip.ZipEntry(dirEntryName).apply {
                                time = file.lastModified()
                            }
                            zos.putNextEntry(dirEntry)
                            zos.closeEntry()
                            val children = file.listFiles() ?: emptyArray()
                            for (child in children) {
                                addEntry(child, "$entryPath/${child.name}")
                            }
                        } else {
                            val fileEntry = java.util.zip.ZipEntry(entryPath).apply {
                                time = file.lastModified()
                            }
                            zos.putNextEntry(fileEntry)
                            file.inputStream().use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    zos.write(buffer, 0, read)
                                }
                            }
                            zos.closeEntry()
                            fileCount++
                        }
                    }

                    items.forEach { item ->
                        val src = File(item.path)
                        if (src.exists()) {
                            addEntry(src, src.name)
                        }
                    }
                }

                if (outZip.exists() && !outZip.delete()) {
                    throw Exception("Cannot overwrite existing ${outZip.name}")
                }
                if (!tempZip.renameTo(outZip)) {
                    throw Exception("Failed saving ${outZip.name}")
                }

                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(outZip.absolutePath),
                    null,
                    null
                )

                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(
                        context,
                        "Created ${outZip.name} ($fileCount file(s))",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshCurrentExplorerView(context)
                }
            } catch (e: Exception) {
                try { if (tempZip.exists()) tempZip.delete() } catch (_: Exception) {}
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(context, "Compress failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    fun copySelectedFolderSkeleton(context: android.content.Context) {
        val folders = selectedFiles
            .map { File(it.path) }
            .filter { it.exists() && it.isDirectory }
        if (folders.isEmpty()) return

        clearSelection()
        isDataLoading = true

        viewModelScope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            val visited = HashSet<String>()
            var entryCount = 0
            var truncated = false
            val maxLines = 8000
            var lineCount = 0

            fun appendTree(dir: File, prefix: String) {
                if (truncated) return
                val canon = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
                if (!visited.add(canon)) {
                    sb.append(prefix).append("└── [Symlink Loop]\n")
                    lineCount++
                    return
                }

                val rawChildren = try {
                    dir.listFiles()
                } catch (_: SecurityException) {
                    null
                }

                if (rawChildren == null) {
                    sb.append(prefix).append("└── [Permission Denied]\n")
                    lineCount++
                    return
                }

                val children = rawChildren.sortedWith(
                    compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }
                )

                for (i in children.indices) {
                    if (lineCount >= maxLines || sb.length >= 450_000) {
                        truncated = true
                        return
                    }
                    val child = children[i]
                    val isLast = i == children.lastIndex
                    val connector = if (isLast) "└── " else "├── "
                    val childPrefix = prefix + if (isLast) "    " else "│   "

                    sb.append(prefix)
                        .append(connector)
                        .append(child.name)
                        .append(if (child.isDirectory) "/" else "")
                        .append('\n')
                    lineCount++
                    entryCount++

                    if (child.isDirectory) {
                        appendTree(child, childPrefix)
                    }
                }
            }

            folders.sortedBy { it.name.lowercase() }.forEachIndexed { idx, folder ->
                if (idx > 0 && !truncated) {
                    sb.append('\n')
                    lineCount++
                }
                if (!truncated) {
                    sb.append(folder.name).append("/\n")
                    lineCount++
                    entryCount++
                    appendTree(folder, "")
                }
            }

            if (truncated) {
                sb.append("\n... (truncated: hierarchy exceeded clipboard safety limit)\n")
            }

            val finalTree = sb.toString().trimEnd()
            withContext(Dispatchers.Main) {
                isDataLoading = false
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Folder Skeleton", finalTree))
                android.widget.Toast.makeText(
                    context,
                    "Copied skeleton ($entryCount entries)",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
    private fun resolveUriDisplayName(
        context: android.content.Context,
        uri: android.net.Uri,
        fallbackMime: String?
    ): String {
        var resolved: String? = null
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx != -1) resolved = cursor.getString(idx)
                    }
                }
            } catch (_: Exception) {}
        }
        if (resolved.isNullOrBlank()) {
            resolved = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        }
        val clean = resolved?.replace(Regex("[\\\\/:*?\"<>|]"), "_")?.trim().orEmpty()
        if (clean.isNotBlank()) return clean

        val ext = fallbackMime?.let {
            android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
        }
        return if (!ext.isNullOrBlank()) "shared_${System.currentTimeMillis()}.$ext"
        else "shared_${System.currentTimeMillis()}"
    }

    fun handleExternalViewIntent(
        context: android.content.Context,
        uri: android.net.Uri,
        mimeType: String?
    ) {
        currentView = "explorer"
        selectedTab = 1
        isDataLoading = true

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val directFile = if (uri.scheme == "file") uri.path?.let { File(it) } else null
                if (directFile != null && directFile.exists()) {
                    withContext(Dispatchers.Main) {
                        isDataLoading = false
                        if (directFile.extension.lowercase() == "zip") {
                            loadExplorerFolder("${directFile.absolutePath}!/", context)
                        } else {
                            openFileForEditing(directFile)
                        }
                    }
                    return@launch
                }

                val displayName = resolveUriDisplayName(context, uri, mimeType)
                val openDir = File(context.cacheDir, "external_opens").apply {
                    if (exists()) listFiles()?.forEach { it.delete() }
                    mkdirs()
                }
                val cachedFile = File(openDir, displayName)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    cachedFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                } ?: throw Exception("Cannot read shared file stream")

                val isZip = displayName.lowercase().endsWith(".zip") ||
                    (mimeType?.lowercase()?.contains("zip") == true)

                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    if (isZip) {
                        loadExplorerFolder("${cachedFile.absolutePath}!/", context)
                    } else {
                        openFileForEditing(cachedFile)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(
                        context,
                        "Cannot open file: ${e.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun handleIncomingShareIntent(
        context: android.content.Context,
        uris: List<android.net.Uri>,
        sharedText: String?
    ) {
        currentView = "explorer"
        selectedTab = 1
        isDataLoading = true

        viewModelScope.launch(Dispatchers.IO) {
            val staged = mutableListOf<File>()
            try {
                val stagingDir = File(context.cacheDir, "share_staging").apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }

                uris.forEach { uri ->
                    val mime = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
                    val baseName = resolveUriDisplayName(context, uri, mime)
                    var target = File(stagingDir, baseName)
                    var counter = 1
                    val nameNoExt = if (baseName.contains(".")) baseName.substringBeforeLast(".") else baseName
                    val ext = if (baseName.contains(".")) "." + baseName.substringAfterLast(".") else ""
                    while (target.exists()) {
                        target = File(stagingDir, "$nameNoExt($counter)$ext")
                        counter++
                    }

                    context.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    if (target.exists()) staged.add(target)
                }

                if (staged.isEmpty() && !sharedText.isNullOrBlank()) {
                    val noteFile = File(stagingDir, "shared_text_${System.currentTimeMillis() % 100000}.txt")
                    noteFile.writeText(sharedText)
                    staged.add(noteFile)
                }

                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    if (staged.isNotEmpty()) {
                        shareSaveQueue = staged
                        isShareSaveMode = true
                        clearSelection()
                    } else {
                        android.widget.Toast.makeText(context, "Nothing readable was shared", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(context, "Failed reading shared file: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun cancelShareSave() {
        shareSaveQueue.forEach { try { it.delete() } catch (_: Exception) {} }
        shareSaveQueue = emptyList()
        isShareSaveMode = false
        showShareConflictDialog = false
        shareConflicts = emptyList()
    }

    fun startShareSave(context: android.content.Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val destDir = resolveDestinationDirectory()
            val conflicts = shareSaveQueue.mapNotNull { staged ->
                if (File(destDir, staged.name).exists()) staged.name else null
            }
            withContext(Dispatchers.Main) {
                if (conflicts.isNotEmpty()) {
                    shareConflicts = conflicts
                    showShareConflictDialog = true
                } else {
                    executeShareSave(context, ConflictResolution.REPLACE)
                }
            }
        }
    }

    fun executeShareSave(
        context: android.content.Context,
        resolution: ConflictResolution = ConflictResolution.REPLACE
    ) {
        val destDir = resolveDestinationDirectory()
        val items = shareSaveQueue

        shareSaveQueue = emptyList()
        isShareSaveMode = false
        showShareConflictDialog = false
        shareConflicts = emptyList()

        if (items.isEmpty()) return

        isDataLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            val savedPaths = mutableListOf<String>()
            var skippedCount = 0
            val errors = mutableListOf<String>()

            try {
                if (!destDir.exists() && !destDir.mkdirs()) {
                    throw Exception("Cannot access folder ${destDir.name}")
                }

                items.forEach { src ->
                    if (!src.exists()) return@forEach
                    val outFile = resolveDestinationFile(destDir, src.name, resolution)
                    if (outFile == null) {
                        skippedCount++
                    } else {
                        try {
                            copyFileOrDir(src, outFile, overwrite = (resolution == ConflictResolution.REPLACE))
                            savedPaths.add(outFile.absolutePath)
                        } catch (e: Exception) {
                            errors.add("${src.name}: ${e.message ?: "Failed"}")
                        }
                    }
                    try { src.delete() } catch (_: Exception) {}
                }

                if (savedPaths.isNotEmpty()) {
                    android.media.MediaScannerConnection.scanFile(
                        context,
                        savedPaths.toTypedArray(),
                        null,
                        null
                    )
                }

                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    if (savedPaths.isNotEmpty()) {
                        highlightedPath = savedPaths.first()
                    }
                    val msg = when {
                        errors.isNotEmpty() && savedPaths.isEmpty() -> "Save failed: ${errors.first()}"
                        savedPaths.isEmpty() && skippedCount > 0 -> "Skipped $skippedCount item(s)"
                        skippedCount > 0 -> "Saved ${savedPaths.size} item(s) ($skippedCount skipped)"
                        else -> "Saved ${savedPaths.size} item(s) to ${destDir.name}"
                    }
                    android.widget.Toast.makeText(
                        context,
                        msg,
                        if (errors.isNotEmpty()) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshCurrentExplorerView(context)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDataLoading = false
                    android.widget.Toast.makeText(context, "Save error: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    fun openFileForEditing(file: File, virtualZipPath: String? = null) {
        isDataLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val maxFullReadBytes = 20 * 1024 * 1024L
                val chunkThresholdBytes = 120 * 1024L
                val previewBytesLimit = 1024 * 1024
                val fileLength = file.length()
                val overHardLimit = fileLength > maxFullReadBytes
                val content = if (overHardLimit) {
                    val buf = ByteArray(previewBytesLimit)
                    val readCount = file.inputStream().use { it.read(buf) }.coerceAtLeast(0)
                    String(buf, 0, readCount, Charsets.UTF_8) +
                        "\n\n... [Preview truncated: showing first 1 MB of ${FileScanner.formatSize(fileLength)}] ..."
                } else {
                    file.readText()
                }
                val rawLines = content.lines()
                val isMinifiedGiantLine = !overHardLimit && rawLines.size <= 5 && fileLength > 250 * 1024L
                val tooLargeToEdit = overHardLimit || isMinifiedGiantLine
                val chunked = !tooLargeToEdit && (fileLength > chunkThresholdBytes || rawLines.size > 2000)

                val safeLines = if (rawLines.any { it.length > 2000 }) {
                    rawLines.flatMap { line ->
                        if (line.length > 2000) line.chunked(2000) else listOf(line)
                    }
                } else rawLines

                withContext(Dispatchers.Main) {
                    editingFile = file
                    editingVirtualPath = virtualZipPath
                    isLargeFileReadOnly = tooLargeToEdit
                    isChunkedEditMode = chunked
                    fullEditableLines = if (chunked) rawLines.toMutableList() else mutableListOf()
                    editChunkStartLine = 0
                    editChunkEndLine = 0
                    largeFileTotalSizeLabel = if (tooLargeToEdit) FileScanner.formatSize(fileLength) else ""
                    if (virtualZipPath == null && !tooLargeToEdit && !chunked) {
                        savedStateHandle["editingFilePath"] = file.absolutePath
                    } else {
                        savedStateHandle.remove<String>("editingFilePath")
                    }
                    editorText = content
                    editorLines = safeLines
                    hasUnsavedChanges = false
                    isEditLocked = true
                    recoveryFile?.delete()
                    isDataLoading = false
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isLargeFileReadOnly = false
                    isChunkedEditMode = false
                    fullEditableLines.clear()
                    editorText = "Error reading file: ${e.message}"
                    editorLines = listOf("Error reading file: ${e.message}")
                    isDataLoading = false
                }
            }
        }
    }

    fun closeEditor() {
        editingFile = null
        editingVirtualPath = null
        isLargeFileReadOnly = false
        isChunkedEditMode = false
        fullEditableLines.clear()
        editChunkStartLine = 0
        editChunkEndLine = 0
        largeFileTotalSizeLabel = ""
        savedStateHandle.remove<String>("editingFilePath")
        recoveryFile?.delete()
        editorText = ""
        editorLines = emptyList()
        hasUnsavedChanges = false
    }

    fun saveActiveEditorContent(currentEditorText: String, closeAfter: Boolean = false) {
        if (!isChunkedEditMode) {
            saveCurrentFile(currentEditorText, closeAfter = closeAfter)
            return
        }
        commitEditChunk(currentEditorText)
        val linesSnapshot = fullEditableLines.toList()
        val virtualTarget = editingVirtualPath
        val rec = recoveryFile
        val file = editingFile ?: return
        isDataLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val fullText = linesSnapshot.joinToString("\n")
                file.writeText(fullText)
                rec?.delete()
                if (virtualTarget != null) {
                    ZipArchiveManager.stagePutFile(virtualTarget, file)
                }
                val safeLines = if (linesSnapshot.any { it.length > 2000 }) {
                    linesSnapshot.flatMap { line ->
                        if (line.length > 2000) line.chunked(2000) else listOf(line)
                    }
                } else linesSnapshot

                withContext(Dispatchers.Main) {
                    editorText = fullText
                    editorLines = safeLines
                    hasUnsavedChanges = false
                    isEditLocked = true
                    isDataLoading = false
                    if (virtualTarget != null) {
                        syncZipEditState()
                        appContext?.let { ctx ->
                            android.widget.Toast.makeText(
                                ctx,
                                "Staged in archive — tap 'Save Zip' to repack",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                            refreshCurrentExplorerView(ctx)
                        }
                    }
                    if (closeAfter) closeEditor()
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { isDataLoading = false }
            }
        }
    }

    fun saveCurrentFile(textToSave: String, closeAfter: Boolean = false) {
        val virtualTarget = editingVirtualPath
        val rec = recoveryFile
        editingFile?.let { file ->
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    file.writeText(textToSave)
                    rec?.delete()
                    if (virtualTarget != null) {
                        ZipArchiveManager.stagePutFile(virtualTarget, file)
                    }
                    val rawLines = textToSave.lines()
                    val safeLines = if (rawLines.any { it.length > 2000 }) {
                        rawLines.flatMap { line ->
                            if (line.length > 2000) line.chunked(2000) else listOf(line)
                        }
                    } else rawLines

                    withContext(Dispatchers.Main) {
                        editorText = textToSave
                        editorLines = safeLines
                        hasUnsavedChanges = false
                        isEditLocked = true
                        if (virtualTarget != null) {
                            syncZipEditState()
                            appContext?.let { ctx ->
                                android.widget.Toast.makeText(
                                    ctx,
                                    "Staged in archive — tap 'Save Zip' to repack",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                                refreshCurrentExplorerView(ctx)
                            }
                        }
                        if (closeAfter) {
                            closeEditor()
                        }
                    }
                } catch (e: Exception) { }
            }
        }
    }

    fun onRetryMessage(context: android.content.Context, message: Message) {
        if (!message.isAi) {
            editingMessageTimestamp = message.timestamp
            chatInput = message.text
            sendMessage(context)
        } else {
            val msgIndex = chatMessages.indexOf(message)
            if (msgIndex > 0) {
                val previousMsg = chatMessages[msgIndex - 1]
                if (!previousMsg.isAi && !previousMsg.isSystemAction) {
                    editingMessageTimestamp = previousMsg.timestamp
                    chatInput = previousMsg.text
                    sendMessage(context)
                }
            }
        }
    }

    fun injectStructure() {
        viewModelScope.launch(Dispatchers.IO) {
            val structure = try {
                executor.callAttr("get_structure").toString()
            } catch (e: Exception) { "Error: ${e.message}" }
            withContext(Dispatchers.Main) {
                chatInput = "Context Update - Structure:\n$structure"
                // Note: User still needs to trigger send or we call it here
            }
        }
    }
}
