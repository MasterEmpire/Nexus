package com.conduit.nexus

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.ui.graphics.Color
import java.io.BufferedOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

sealed class ZipEntrySource {
    data class Original(val zipFile: File, val originalEntryName: String) : ZipEntrySource()
    data class StagedFile(val file: File) : ZipEntrySource()
    object EmptyDir : ZipEntrySource()
}

data class ResolvedZipEntry(
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
    val source: ZipEntrySource
)

sealed class ZipPatchOp {
    data class PutFile(
        val targetPath: String,
        val stagedFile: File,
        val size: Long,
        val lastModified: Long
    ) : ZipPatchOp()

    data class CreateDir(val targetPath: String, val lastModified: Long) : ZipPatchOp()
    data class Delete(val targetPath: String) : ZipPatchOp()
    data class MoveOrCopy(val srcPath: String, val dstPath: String, val isMove: Boolean) : ZipPatchOp()
}

object ZipArchiveManager {
    private val opsByArchiveLayer = mutableMapOf<String, MutableList<ZipPatchOp>>()

    fun isVirtualPath(path: String): Boolean = path.contains("!/")

    fun getRootArchivePath(virtualPath: String): String =
        if (virtualPath.contains("!/")) virtualPath.substringBefore("!/") else virtualPath

    fun splitVirtualPath(virtualPath: String): Pair<String, String> {
        val idx = virtualPath.lastIndexOf("!/")
        if (idx == -1) return virtualPath to ""
        return virtualPath.substring(0, idx) to virtualPath.substring(idx + 2)
    }

    fun normalizeEntryPath(raw: String): String {
        var name = raw.replace("\\", "/")
        while (name.contains("//")) name = name.replace("//", "/")
        while (name.startsWith("/")) name = name.substring(1)
        while (name.startsWith("./")) name = name.substring(2)
        return name.trimEnd('/')
    }

    fun isSafeEntryPath(path: String): Boolean {
        if (path.isEmpty()) return false
        return !path.split("/").any { it == ".." }
    }

    private fun getNestedCacheDir(context: Context): File =
        File(context.cacheDir, "zip_nested_cache").apply { if (!exists()) mkdirs() }

    private fun getStagingDir(context: Context): File =
        File(context.cacheDir, "zip_staging").apply { if (!exists()) mkdirs() }

    fun createStagedFile(context: Context, displayName: String): File {
        val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file" }
        return File(getStagingDir(context), "${UUID.randomUUID()}_$safeName")
    }

    fun getModifiedRootArchives(): List<String> =
        opsByArchiveLayer.filterValues { it.isNotEmpty() }.keys
            .map { getRootArchivePath(it) }
            .distinct()

    fun getChangeCount(rootArchivePath: String): Int =
        opsByArchiveLayer.entries
            .filter { (layer, _) -> layer == rootArchivePath || layer.startsWith("$rootArchivePath!/") }
            .sumOf { it.value.size }

    fun discardRootChanges(context: Context, rootArchivePath: String) {
        val keys = opsByArchiveLayer.keys.filter {
            it == rootArchivePath || it.startsWith("$rootArchivePath!/")
        }
        keys.forEach { key ->
            opsByArchiveLayer.remove(key)?.forEach { op ->
                if (op is ZipPatchOp.PutFile) {
                    try { op.stagedFile.delete() } catch (_: Exception) {}
                }
            }
        }
        clearNestedCache()
    }

    private fun clearNestedCache() {
        // Keep lazy cache bounded by clearing entries inside zip_nested_cache when discarding/saving
    }

    fun clearAllCaches(context: Context) {
        try { getNestedCacheDir(context).deleteRecursively() } catch (_: Exception) {}
    }

    @Synchronized
    fun resolveArchiveLayerFile(context: Context, archiveLayerPath: String): File? {
        if (!archiveLayerPath.contains("!/")) {
            val f = File(archiveLayerPath)
            return if (f.exists() && f.isFile) f else null
        }

        val (parentLayer, rawEntryPath) = splitVirtualPath(archiveLayerPath)
        val entryPath = normalizeEntryPath(rawEntryPath)
        if (!isSafeEntryPath(entryPath)) return null

        val parentEntries = resolveEntries(context, parentLayer)
        val entry = parentEntries[entryPath] ?: return null
        if (entry.isDir) return null

        return when (val src = entry.source) {
            is ZipEntrySource.StagedFile -> if (src.file.exists()) src.file else null
            is ZipEntrySource.Original -> {
                val hashInput = "${src.zipFile.absolutePath}|${src.zipFile.lastModified()}|${src.originalEntryName}"
                val keyHash = hashInput.hashCode().toUInt().toString(16)
                val leafName = entryPath.substringAfterLast('/').replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val cached = File(getNestedCacheDir(context), "${keyHash}_$leafName")
                if (cached.exists() && cached.length() > 0L) {
                    return cached
                }
                try {
                    ZipFile(src.zipFile).use { zf ->
                        val ze = zf.getEntry(src.originalEntryName) ?: return null
                        zf.getInputStream(ze).use { input ->
                            cached.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                    cached
                } catch (_: Exception) {
                    try { cached.delete() } catch (_: Exception) {}
                    null
                }
            }
            ZipEntrySource.EmptyDir -> null
        }
    }

    private fun ensureParentDirs(
        map: LinkedHashMap<String, ResolvedZipEntry>,
        entryPath: String,
        time: Long
    ) {
        var idx = entryPath.indexOf('/')
        while (idx != -1) {
            val dirPath = entryPath.substring(0, idx)
            if (dirPath.isNotEmpty() && !map.containsKey(dirPath)) {
                map[dirPath] = ResolvedZipEntry(
                    path = dirPath,
                    isDir = true,
                    size = 0L,
                    lastModified = time,
                    source = ZipEntrySource.EmptyDir
                )
            }
            idx = entryPath.indexOf('/', idx + 1)
        }
    }

    @Synchronized
    fun resolveEntries(context: Context, archiveLayerPath: String): LinkedHashMap<String, ResolvedZipEntry> {
        val map = LinkedHashMap<String, ResolvedZipEntry>()
        val realZipFile = resolveArchiveLayerFile(context, archiveLayerPath)
        if (realZipFile != null && realZipFile.exists()) {
            try {
                ZipFile(realZipFile).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val normalized = normalizeEntryPath(entry.name)
                        if (!isSafeEntryPath(normalized)) continue
                        val isDir = entry.isDirectory || entry.name.replace("\\", "/").endsWith("/")
                        val entryTime = if (entry.time > 0) entry.time else realZipFile.lastModified()
                        ensureParentDirs(map, normalized, entryTime)
                        if (isDir) {
                            if (!map.containsKey(normalized)) {
                                map[normalized] = ResolvedZipEntry(
                                    path = normalized,
                                    isDir = true,
                                    size = 0L,
                                    lastModified = entryTime,
                                    source = ZipEntrySource.EmptyDir
                                )
                            }
                        } else {
                            map[normalized] = ResolvedZipEntry(
                                path = normalized,
                                isDir = false,
                                size = entry.size.coerceAtLeast(0L),
                                lastModified = entryTime,
                                source = ZipEntrySource.Original(realZipFile, entry.name)
                            )
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val ops = opsByArchiveLayer[archiveLayerPath] ?: return map
        for (op in ops) {
            when (op) {
                is ZipPatchOp.PutFile -> {
                    val norm = normalizeEntryPath(op.targetPath)
                    if (!isSafeEntryPath(norm)) continue
                    ensureParentDirs(map, norm, op.lastModified)
                    map[norm] = ResolvedZipEntry(
                        path = norm,
                        isDir = false,
                        size = op.size,
                        lastModified = op.lastModified,
                        source = ZipEntrySource.StagedFile(op.stagedFile)
                    )
                }
                is ZipPatchOp.CreateDir -> {
                    val norm = normalizeEntryPath(op.targetPath)
                    if (!isSafeEntryPath(norm)) continue
                    ensureParentDirs(map, norm, op.lastModified)
                    if (!map.containsKey(norm)) {
                        map[norm] = ResolvedZipEntry(
                            path = norm,
                            isDir = true,
                            size = 0L,
                            lastModified = op.lastModified,
                            source = ZipEntrySource.EmptyDir
                        )
                    }
                }
                is ZipPatchOp.Delete -> {
                    val norm = normalizeEntryPath(op.targetPath)
                    if (!isSafeEntryPath(norm)) continue
                    val toRemove = map.keys.filter { it == norm || it.startsWith("$norm/") }
                    toRemove.forEach { map.remove(it) }
                }
                is ZipPatchOp.MoveOrCopy -> {
                    val src = normalizeEntryPath(op.srcPath)
                    val dst = normalizeEntryPath(op.dstPath)
                    if (!isSafeEntryPath(src) || !isSafeEntryPath(dst) || src == dst) continue
                    if (dst.startsWith("$src/")) continue

                    val matched = map.entries
                        .filter { it.key == src || it.key.startsWith("$src/") }
                        .map { (k, v) ->
                            val newKey = if (k == src) dst else "$dst/${k.removePrefix("$src/")}"
                            k to v.copy(path = newKey)
                        }
                    if (matched.isEmpty()) continue

                    ensureParentDirs(map, dst, System.currentTimeMillis())
                    if (op.isMove) {
                        matched.forEach { (oldKey, _) -> map.remove(oldKey) }
                    }
                    matched.forEach { (_, newEntry) ->
                        map[newEntry.path] = newEntry
                    }
                }
            }
        }
        return map
    }

    fun listDirectory(
        context: Context,
        virtualDirPath: String,
        sortOrder: SortOrder = SortOrder.NAME_ASC
    ): List<FileItem> {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(virtualDirPath)
        val currentDir = normalizeEntryPath(rawInternal)
        val entries = resolveEntries(context, archiveLayerPath)

        val directChildren = entries.values.filter { entry ->
            if (currentDir.isEmpty()) {
                !entry.path.contains('/')
            } else {
                entry.path.startsWith("$currentDir/") &&
                    !entry.path.removePrefix("$currentDir/").contains('/')
            }
        }

        val items = directChildren.map { entry ->
            val name = entry.path.substringAfterLast('/')
            val itemPath = "$archiveLayerPath!/${entry.path}${if (entry.isDir) "/" else ""}"
            if (entry.isDir) {
                val prefix = "${entry.path}/"
                val childCount = entries.keys.count {
                    it.startsWith(prefix) && !it.removePrefix(prefix).contains('/')
                }
                val countLabel = "$childCount ${if (childCount == 1) "item" else "items"}"
                FileItem(
                    name = name,
                    meta = "$countLabel • Virtual Folder",
                    icon = Icons.Default.FolderZip,
                    color = Color(0xFF7C4DFF),
                    path = itemPath,
                    lastModified = entry.lastModified,
                    size = 0L
                )
            } else {
                val sizeStr = FileScanner.formatSize(entry.size)
                val timeStr = FileScanner.formatTimestamp(entry.lastModified)
                val zipMeta = if (timeStr.isNotBlank()) "$sizeStr • $timeStr" else sizeStr
                val (fileIcon, fileColor) = FileScanner.resolveIconAndColor(name, isDirectory = false)
                FileItem(
                    name = name,
                    meta = zipMeta,
                    icon = fileIcon,
                    color = fileColor,
                    path = itemPath,
                    lastModified = entry.lastModified,
                    size = entry.size
                )
            }
        }

        val comparator = Comparator<FileItem> { a, b ->
            val aIsDir = a.icon == Icons.Default.FolderZip
            val bIsDir = b.icon == Icons.Default.FolderZip
            if (aIsDir != bIsDir) return@Comparator if (aIsDir) -1 else 1
            when (sortOrder) {
                SortOrder.NAME_ASC -> a.name.lowercase().compareTo(b.name.lowercase())
                SortOrder.NAME_DESC -> b.name.lowercase().compareTo(a.name.lowercase())
                SortOrder.DATE_NEW -> b.lastModified.compareTo(a.lastModified)
                SortOrder.DATE_OLD -> a.lastModified.compareTo(b.lastModified)
                SortOrder.SIZE_LARGE -> b.size.compareTo(a.size)
                SortOrder.SIZE_SMALL -> a.size.compareTo(b.size)
            }
        }
        return items.sortedWith(comparator)
    }

    fun entryExists(context: Context, virtualPath: String): Boolean {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(virtualPath)
        val norm = normalizeEntryPath(rawInternal)
        if (!isSafeEntryPath(norm)) return false
        return resolveEntries(context, archiveLayerPath).containsKey(norm)
    }

    fun copyVirtualFileTo(context: Context, virtualFilePath: String, destFile: File): Boolean {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(virtualFilePath)
        val norm = normalizeEntryPath(rawInternal)
        val entry = resolveEntries(context, archiveLayerPath)[norm] ?: return false
        if (entry.isDir) return false

        destFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        return when (val src = entry.source) {
            is ZipEntrySource.StagedFile -> {
                src.file.inputStream().use { input ->
                    destFile.outputStream().use { output -> input.copyTo(output) }
                }
                true
            }
            is ZipEntrySource.Original -> {
                ZipFile(src.zipFile).use { zf ->
                    val ze = zf.getEntry(src.originalEntryName) ?: return false
                    zf.getInputStream(ze).use { input ->
                        destFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                true
            }
            ZipEntrySource.EmptyDir -> false
        }
    }

    fun materializeFileForEdit(context: Context, virtualFilePath: String): File? {
        val fileName = virtualFilePath.substringAfterLast('/')
        val staged = createStagedFile(context, fileName)
        return if (copyVirtualFileTo(context, virtualFilePath, staged)) staged else {
            try { staged.delete() } catch (_: Exception) {}
            null
        }
    }

    fun copyVirtualEntryTreeToRealDir(
        context: Context,
        virtualPath: String,
        destDir: File,
        resolveOut: (relativePath: String) -> File?
    ): Pair<List<String>, Int> {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(virtualPath)
        val norm = normalizeEntryPath(rawInternal)
        val entries = resolveEntries(context, archiveLayerPath)
        val targetEntry = entries[norm] ?: return emptyList<String>() to 0

        val written = mutableListOf<String>()
        var skipped = 0

        if (!targetEntry.isDir) {
            val fileName = norm.substringAfterLast('/')
            val outFile = resolveOut(fileName)
            if (outFile == null) {
                skipped++
            } else if (copyVirtualFileTo(context, "$archiveLayerPath!/$norm", outFile)) {
                written.add(outFile.absolutePath)
            }
            return written to skipped
        }

        val folderBase = norm.substringAfterLast('/')
        val subEntries = entries.values.filter { it.path == norm || it.path.startsWith("$norm/") }
        for (entry in subEntries) {
            val suffix = if (entry.path == norm) "" else entry.path.removePrefix("$norm/")
            val relPath = if (suffix.isEmpty()) folderBase else "$folderBase/$suffix"
            if (entry.isDir) {
                File(destDir, relPath).mkdirs()
            } else {
                val outFile = resolveOut(relPath)
                if (outFile == null) {
                    skipped++
                } else if (copyVirtualFileTo(context, "$archiveLayerPath!/${entry.path}", outFile)) {
                    written.add(outFile.absolutePath)
                }
            }
        }
        return written to skipped
    }

    @Synchronized
    fun stagePutFile(virtualFilePath: String, stagedFile: File) {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(virtualFilePath)
        val norm = normalizeEntryPath(rawInternal)
        if (!isSafeEntryPath(norm)) return
        val ops = opsByArchiveLayer.getOrPut(archiveLayerPath) { mutableListOf() }
        ops.add(ZipPatchOp.PutFile(norm, stagedFile, stagedFile.length(), System.currentTimeMillis()))
    }

    @Synchronized
    fun stageCreateFolder(parentVirtualDir: String, folderName: String) {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(parentVirtualDir)
        val base = normalizeEntryPath(rawInternal)
        val target = if (base.isEmpty()) normalizeEntryPath(folderName) else "$base/${normalizeEntryPath(folderName)}"
        if (!isSafeEntryPath(target)) return
        val ops = opsByArchiveLayer.getOrPut(archiveLayerPath) { mutableListOf() }
        ops.add(ZipPatchOp.CreateDir(target, System.currentTimeMillis()))
    }

    @Synchronized
    fun stageDelete(virtualPath: String) {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(virtualPath)
        val norm = normalizeEntryPath(rawInternal)
        if (!isSafeEntryPath(norm)) return
        val ops = opsByArchiveLayer.getOrPut(archiveLayerPath) { mutableListOf() }
        ops.add(ZipPatchOp.Delete(norm))
        remapNestedLayerOps(archiveLayerPath, norm, null, isMove = true)
    }

    @Synchronized
    fun stageRename(oldVirtualPath: String, newName: String) {
        val (archiveLayerPath, rawInternal) = splitVirtualPath(oldVirtualPath)
        val oldNorm = normalizeEntryPath(rawInternal)
        val cleanNewName = normalizeEntryPath(newName)
        if (!isSafeEntryPath(oldNorm) || !isSafeEntryPath(cleanNewName) || cleanNewName.contains('/')) return
        val parent = oldNorm.substringBeforeLast('/', "")
        val newNorm = if (parent.isEmpty()) cleanNewName else "$parent/$cleanNewName"
        if (oldNorm == newNorm) return
        val ops = opsByArchiveLayer.getOrPut(archiveLayerPath) { mutableListOf() }
        ops.add(ZipPatchOp.MoveOrCopy(oldNorm, newNorm, isMove = true))
        remapNestedLayerOps(archiveLayerPath, oldNorm, newNorm, isMove = true)
    }

    @Synchronized
    fun stageMoveOrCopyWithinSameLayer(
        srcVirtualPath: String,
        destVirtualDir: String,
        destLeafName: String,
        isMove: Boolean
    ) {
        val (srcLayer, rawSrc) = splitVirtualPath(srcVirtualPath)
        val (dstLayer, rawDstDir) = splitVirtualPath(destVirtualDir)
        if (srcLayer != dstLayer) return
        val srcNorm = normalizeEntryPath(rawSrc)
        val dstDirNorm = normalizeEntryPath(rawDstDir)
        val dstNorm = if (dstDirNorm.isEmpty()) destLeafName else "$dstDirNorm/$destLeafName"
        if (!isSafeEntryPath(srcNorm) || !isSafeEntryPath(dstNorm) || srcNorm == dstNorm) return
        if (dstNorm.startsWith("$srcNorm/")) return
        val ops = opsByArchiveLayer.getOrPut(srcLayer) { mutableListOf() }
        ops.add(ZipPatchOp.MoveOrCopy(srcNorm, dstNorm, isMove))
        remapNestedLayerOps(srcLayer, srcNorm, dstNorm, isMove)
    }

    @Synchronized
    fun stageAddRealFileOrDir(
        context: Context,
        srcFile: File,
        destVirtualDir: String,
        targetName: String
    ) {
        val (dstLayer, rawDstDir) = splitVirtualPath(destVirtualDir)
        val dstDirNorm = normalizeEntryPath(rawDstDir)
        val baseTarget = if (dstDirNorm.isEmpty()) targetName else "$dstDirNorm/$targetName"
        if (!isSafeEntryPath(baseTarget)) return

        fun walkAndStage(file: File, relTarget: String) {
            if (file.isDirectory) {
                val ops = opsByArchiveLayer.getOrPut(dstLayer) { mutableListOf() }
                ops.add(ZipPatchOp.CreateDir(relTarget, file.lastModified()))
                val children = file.listFiles() ?: emptyArray()
                for (child in children) {
                    walkAndStage(child, "$relTarget/${child.name}")
                }
            } else {
                val staged = createStagedFile(context, file.name)
                file.inputStream().use { input ->
                    staged.outputStream().use { output -> input.copyTo(output) }
                }
                val ops = opsByArchiveLayer.getOrPut(dstLayer) { mutableListOf() }
                ops.add(ZipPatchOp.PutFile(relTarget, staged, staged.length(), file.lastModified()))
            }
        }
        walkAndStage(srcFile, baseTarget)
    }

    @Synchronized
    fun stageCopyVirtualToVirtualLayer(
        context: Context,
        srcVirtualPath: String,
        destVirtualDir: String,
        targetName: String,
        isMove: Boolean
    ) {
        val (srcLayer, rawSrc) = splitVirtualPath(srcVirtualPath)
        val (dstLayer, rawDstDir) = splitVirtualPath(destVirtualDir)
        if (srcLayer == dstLayer) {
            stageMoveOrCopyWithinSameLayer(srcVirtualPath, destVirtualDir, targetName, isMove)
            return
        }

        val srcNorm = normalizeEntryPath(rawSrc)
        val dstDirNorm = normalizeEntryPath(rawDstDir)
        val baseTarget = if (dstDirNorm.isEmpty()) targetName else "$dstDirNorm/$targetName"
        if (!isSafeEntryPath(srcNorm) || !isSafeEntryPath(baseTarget)) return

        val srcEntries = resolveEntries(context, srcLayer)
        val targetEntry = srcEntries[srcNorm] ?: return
        val dstOps = opsByArchiveLayer.getOrPut(dstLayer) { mutableListOf() }

        if (!targetEntry.isDir) {
            val staged = createStagedFile(context, targetName)
            if (copyVirtualFileTo(context, "$srcLayer!/$srcNorm", staged)) {
                dstOps.add(ZipPatchOp.PutFile(baseTarget, staged, staged.length(), targetEntry.lastModified))
            }
        } else {
            val subEntries = srcEntries.values.filter { it.path == srcNorm || it.path.startsWith("$srcNorm/") }
            for (entry in subEntries) {
                val suffix = if (entry.path == srcNorm) "" else entry.path.removePrefix("$srcNorm/")
                val destRel = if (suffix.isEmpty()) baseTarget else "$baseTarget/$suffix"
                if (entry.isDir) {
                    dstOps.add(ZipPatchOp.CreateDir(destRel, entry.lastModified))
                } else {
                    val staged = createStagedFile(context, entry.path.substringAfterLast('/'))
                    if (copyVirtualFileTo(context, "$srcLayer!/${entry.path}", staged)) {
                        dstOps.add(ZipPatchOp.PutFile(destRel, staged, staged.length(), entry.lastModified))
                    }
                }
            }
        }

        if (isMove) {
            stageDelete(srcVirtualPath)
        }
    }

    private fun remapNestedLayerOps(
        parentLayer: String,
        srcPath: String,
        dstPath: String?,
        isMove: Boolean
    ) {
        val oldPrefix = "$parentLayer!/$srcPath"
        val matchingKeys = opsByArchiveLayer.keys.filter { key ->
            key == oldPrefix || key.startsWith("$oldPrefix/") || key.startsWith("$oldPrefix!/")
        }
        for (key in matchingKeys) {
            val existingOps = opsByArchiveLayer[key] ?: continue
            if (dstPath == null) {
                opsByArchiveLayer.remove(key)
            } else {
                val newKey = "$parentLayer!/$dstPath" + key.removePrefix(oldPrefix)
                val cloned = existingOps.toMutableList()
                if (isMove) opsByArchiveLayer.remove(key)
                opsByArchiveLayer[newKey] = cloned
            }
        }
    }

    fun repackArchive(context: Context, rootArchivePath: String, outputZipFile: File): Int {
        val modifiedLayers = opsByArchiveLayer.keys.filter {
            (it == rootArchivePath || it.startsWith("$rootArchivePath!/")) &&
                (opsByArchiveLayer[it]?.isNotEmpty() == true)
        }
        if (modifiedLayers.isEmpty()) {
            throw Exception("No pending changes to save")
        }

        val allLayers = mutableSetOf<String>()
        for (layer in modifiedLayers) {
            var cur = layer
            while (true) {
                allLayers.add(cur)
                val idx = cur.lastIndexOf("!/")
                if (idx == -1) break
                cur = cur.substring(0, idx)
            }
        }

        val sortedLayers = allLayers.sortedByDescending { layer ->
            layer.split("!/").size
        }

        val repackedNested = mutableMapOf<String, File>()
        val tempFilesToClean = mutableListOf<File>()
        var totalEntriesWritten = 0

        try {
            for (layer in sortedLayers) {
                val entries = resolveEntries(context, layer)

                val directChildren = repackedNested.keys.filter { childLayer ->
                    childLayer.startsWith("$layer!/") && !childLayer.removePrefix("$layer!/").contains("!/")
                }
                for (childLayer in directChildren) {
                    val childRel = normalizeEntryPath(childLayer.removePrefix("$layer!/"))
                    val repackedFile = repackedNested[childLayer] ?: continue
                    entries[childRel] = ResolvedZipEntry(
                        path = childRel,
                        isDir = false,
                        size = repackedFile.length(),
                        lastModified = System.currentTimeMillis(),
                        source = ZipEntrySource.StagedFile(repackedFile)
                    )
                }

                val isRoot = layer == rootArchivePath
                val targetTemp = if (isRoot) {
                    val parent = outputZipFile.parentFile ?: File("/storage/emulated/0")
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw Exception("Cannot write to destination folder ${parent.name}")
                    }
                    File(parent, ".tmp_repack_${System.currentTimeMillis()}.zip")
                } else {
                    createStagedFile(context, "nested_${System.currentTimeMillis()}.zip")
                }
                tempFilesToClean.add(targetTemp)

                val count = writeResolvedZip(entries, targetTemp)
                if (isRoot) {
                    totalEntriesWritten = count
                    if (outputZipFile.exists() && !outputZipFile.delete()) {
                        throw Exception("Cannot overwrite ${outputZipFile.name}")
                    }
                    if (!targetTemp.renameTo(outputZipFile)) {
                        targetTemp.inputStream().use { input ->
                            outputZipFile.outputStream().use { output -> input.copyTo(output) }
                        }
                        targetTemp.delete()
                    }
                } else {
                    repackedNested[layer] = targetTemp
                }
            }

            discardRootChanges(context, rootArchivePath)
            clearAllCaches(context)
            return totalEntriesWritten
        } finally {
            tempFilesToClean.forEach { f ->
                if (f.exists() && f.absolutePath != outputZipFile.absolutePath) {
                    try { f.delete() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun writeResolvedZip(
        entries: LinkedHashMap<String, ResolvedZipEntry>,
        outFile: File
    ): Int {
        val openZipFiles = mutableMapOf<String, ZipFile>()
        val written = HashSet<String>()
        val buffer = ByteArray(8192)
        var count = 0

        try {
            ZipOutputStream(BufferedOutputStream(outFile.outputStream())).use { zos ->
                for (entry in entries.values) {
                    if (entry.isDir) {
                        val dirName = if (entry.path.endsWith("/")) entry.path else "${entry.path}/"
                        if (written.add(dirName)) {
                            zos.putNextEntry(ZipEntry(dirName).apply { time = entry.lastModified })
                            zos.closeEntry()
                        }
                    } else {
                        if (!written.add(entry.path)) continue
                        zos.putNextEntry(ZipEntry(entry.path).apply { time = entry.lastModified })
                        when (val src = entry.source) {
                            is ZipEntrySource.Original -> {
                                val zf = openZipFiles.getOrPut(src.zipFile.absolutePath) {
                                    ZipFile(src.zipFile)
                                }
                                val ze = zf.getEntry(src.originalEntryName)
                                if (ze != null) {
                                    zf.getInputStream(ze).use { input ->
                                        while (true) {
                                            val r = input.read(buffer)
                                            if (r <= 0) break
                                            zos.write(buffer, 0, r)
                                        }
                                    }
                                }
                            }
                            is ZipEntrySource.StagedFile -> {
                                src.file.inputStream().use { input ->
                                    while (true) {
                                        val r = input.read(buffer)
                                        if (r <= 0) break
                                        zos.write(buffer, 0, r)
                                    }
                                }
                            }
                            ZipEntrySource.EmptyDir -> {}
                        }
                        zos.closeEntry()
                        count++
                    }
                }
            }
            return count
        } finally {
            openZipFiles.values.forEach { zf ->
                try { zf.close() } catch (_: Exception) {}
            }
        }
    }
}