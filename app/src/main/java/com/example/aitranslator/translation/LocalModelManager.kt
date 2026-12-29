package com.example.aitranslator.translation

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.util.Log
import com.example.aitranslator.settings.SubtitleSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

sealed class LocalModelDownloadState {
    data object Idle : LocalModelDownloadState()
    data class Downloading(
        val modelId: String,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : LocalModelDownloadState() {
        val progressFraction: Float
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            }
    }
    data class Importing(val fileName: String) : LocalModelDownloadState()
    data class Error(val modelId: String, val message: String) : LocalModelDownloadState()
}

class LocalModelManager internal constructor(context: Context) {
    companion object {
        private const val TAG = "AITranslator"
        private const val MODELS_DIR_NAME = "local_models"
        private const val SAFETY_FREE_SPACE_BYTES = 512L * 1024L * 1024L
        private const val MIN_VALID_MODEL_BYTES = 10L * 1024L * 1024L
        private const val PROGRESS_EMIT_INTERVAL_MS = 150L
        private val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]")
        private val CONTENT_RANGE_REGEX = Regex("""bytes\s+(?:(\d+)-(\d+)|\*)/(\d+)""", RegexOption.IGNORE_CASE)

        @Volatile
        private var instance: LocalModelManager? = null

        fun getInstance(context: Context): LocalModelManager =
            instance ?: synchronized(this) {
                instance ?: LocalModelManager(context.applicationContext).also { instance = it }
            }

        internal fun parseContentRangeTotalBytes(contentRange: String?): Long? {
            val trimmed = contentRange?.trim().orEmpty()
            val match = CONTENT_RANGE_REGEX.matchEntire(trimmed) ?: return null
            return match.groupValues[3].toLongOrNull()
        }

        internal data class DownloadRange(val endExclusive: Long, val totalBytes: Long) {
            fun isComplete(fileLength: Long): Boolean = endExclusive == totalBytes && fileLength == totalBytes
        }

        // Dung lượng catalog chỉ là ước tính. Dùng cùng ngưỡng cho cả file cũ và file mới
        // để một phần nhỏ đã bị đổi tên nhầm trước đây không chặn việc tải lại.
        internal fun plausiblePresetSize(length: Long, expectedSizeBytes: Long): Boolean =
            length >= MIN_VALID_MODEL_BYTES && length >= expectedSizeBytes * 9L / 10L

        internal fun parseDownloadRange(contentRange: String?, expectedStart: Long, contentLength: Long): DownloadRange? {
            val match = CONTENT_RANGE_REGEX.matchEntire(contentRange?.trim().orEmpty()) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            val total = match.groupValues[3].toLongOrNull() ?: return null
            if (start != expectedStart || end < start || end >= total) return null
            if (contentLength >= 0 && contentLength != end - start + 1) return null
            return DownloadRange(end + 1, total)
        }

        internal fun sanitizeImportedFileName(rawName: String?): String? {
            val base = rawName?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
            if (base.isEmpty() || !base.lowercase(Locale.ROOT).endsWith(".litertlm")) {
                return null
            }
            val sanitized = base.replace(UNSAFE_NAME_CHARS, "_")
            return if (sanitized.lowercase(Locale.ROOT).endsWith(".litertlm")) {
                "custom_$sanitized"
            } else {
                null
            }
        }
    }

    private val appContext = context.applicationContext
    private val modelsDir = File(appContext.noBackupFilesDir, MODELS_DIR_NAME)
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transferMutex = Mutex()

    private val downloadClient = SharedHttpClient.base.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val activeCallRef = AtomicReference<Call?>(null)
    private val activeTransferJobRef = AtomicReference<Job?>(null)
    private val transferStartLock = Any()

    private val _downloadState = MutableStateFlow<LocalModelDownloadState>(LocalModelDownloadState.Idle)
    val downloadState: StateFlow<LocalModelDownloadState> = _downloadState.asStateFlow()

    private val _inventoryVersion = MutableStateFlow(0)
    val inventoryVersion: StateFlow<Int> = _inventoryVersion.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    fun presetFile(preset: LocalLlmModelPreset): File = File(modelsDir, preset.fileName)

    fun isPresetDownloaded(preset: LocalLlmModelPreset): Boolean {
        val file = presetFile(preset)
        return file.isFile && plausiblePresetSize(file.length(), preset.expectedSizeBytes)
    }

    fun installedSizeBytes(preset: LocalLlmModelPreset): Long {
        val file = presetFile(preset)
        return if (file.isFile) file.length() else 0L
    }

    fun listCustomModelFiles(): List<File> {
        if (!modelsDir.isDirectory) return emptyList()
        val presetNames = LocalLlmModelCatalog.presets.map { it.fileName }.toSet()
        return modelsDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.name.lowercase(Locale.ROOT).endsWith(".litertlm") &&
                    file.name !in presetNames &&
                    file.length() >= MIN_VALID_MODEL_BYTES
            }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            ?: emptyList()
    }

    fun resolveActiveModelFile(settings: SubtitleSettings): File? {
        if (settings.localLlmModelId == LocalLlmModelCatalog.CUSTOM_MODEL_ID) {
            val path = settings.localLlmCustomModelPath.trim()
            if (path.isEmpty()) return null
            val customFile = File(path)
            return if (customFile.isFile && customFile.length() >= MIN_VALID_MODEL_BYTES) customFile else null
        }
        val preset = LocalLlmModelCatalog.findById(settings.localLlmModelId) ?: return null
        return if (isPresetDownloaded(preset)) presetFile(preset) else null
    }

    fun resolveActiveModelLabel(settings: SubtitleSettings): String {
        if (settings.localLlmModelId == LocalLlmModelCatalog.CUSTOM_MODEL_ID) {
            val name = File(settings.localLlmCustomModelPath).name.ifBlank { "Model tùy chọn" }
            return name
        }
        return LocalLlmModelCatalog.findById(settings.localLlmModelId)?.displayName
            ?: settings.localLlmModelId
    }

    fun startDownloadPreset(preset: LocalLlmModelPreset) {
        synchronized(transferStartLock) {
            if (activeTransferJobRef.get()?.isActive == true) return
            _lastNotice.value = null
            val job = managerScope.launch(start = CoroutineStart.LAZY) {
                val res = downloadPreset(preset)
                _inventoryVersion.value += 1
                res.onSuccess {
                    _lastNotice.value = "✓ Đã tải xong ${preset.displayName}."
                }
            }
            activeTransferJobRef.set(job)
            job.invokeOnCompletion { activeTransferJobRef.compareAndSet(job, null) }
            job.start()
        }
    }

    fun startImportCustomModel(uri: Uri, onImported: (File) -> Unit = {}) {
        synchronized(transferStartLock) {
            if (activeTransferJobRef.get()?.isActive == true) return
            _lastNotice.value = null
            val job = managerScope.launch(start = CoroutineStart.LAZY) {
                val res = importCustomModel(uri)
                _inventoryVersion.value += 1
                res.onSuccess { file ->
                    onImported(file)
                    _lastNotice.value = "✓ Đã nhập ${file.name}."
                }
            }
            activeTransferJobRef.set(job)
            job.invokeOnCompletion { activeTransferJobRef.compareAndSet(job, null) }
            job.start()
        }
    }

    fun cancelActiveDownload() {
        activeCallRef.getAndSet(null)?.cancel()
        activeTransferJobRef.getAndSet(null)?.cancel()
    }

    suspend fun downloadPreset(preset: LocalLlmModelPreset): Result<File> = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            if (!modelsDir.exists() && !modelsDir.mkdirs()) {
                val msg = "Không tạo được thư mục lưu model local."
                _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val targetFile = presetFile(preset)
            if (isPresetDownloaded(preset)) {
                _downloadState.value = LocalModelDownloadState.Idle
                return@withLock Result.success(targetFile)
            }

            val partFile = File(modelsDir, "${preset.fileName}.part")
            val metaFile = File(modelsDir, "${preset.fileName}.part.meta")

            var restarted = false
            var result: Result<File>? = null
            while (result == null) {
                currentCoroutineContext().ensureActive()
                val existingBytes = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L

                val availableBytes = availableStorageBytes()
                val remainingEstimate = (preset.expectedSizeBytes - existingBytes).coerceAtLeast(0L)
                if (availableBytes < remainingEstimate + SAFETY_FREE_SPACE_BYTES) {
                    val neededMb = (remainingEstimate + SAFETY_FREE_SPACE_BYTES) / (1024L * 1024L)
                    val availMb = availableBytes / (1024L * 1024L)
                    val msg = "Không đủ bộ nhớ trống (cần ~${neededMb} MB, hiện còn ${availMb} MB)."
                    _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                    return@withLock Result.failure(IllegalStateException(msg))
                }

                val reqBuilder = Request.Builder().url(preset.downloadUrl)
                if (existingBytes > 0L) {
                    reqBuilder.addHeader("Range", "bytes=$existingBytes-")
                    val savedValidator = readMetaValidator(metaFile)
                    if (!savedValidator.isNullOrBlank()) {
                        reqBuilder.addHeader("If-Range", savedValidator)
                    }
                }
                val call = downloadClient.newCall(reqBuilder.build())
                activeCallRef.set(call)
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                _downloadState.value = LocalModelDownloadState.Downloading(
                    modelId = preset.id,
                    downloadedBytes = existingBytes,
                    totalBytes = preset.expectedSizeBytes
                )

                try {
                    result = call.execute().use { response ->
                        if (response.code == 416) {
                            val serverTotal = parseContentRangeTotalBytes(response.header("Content-Range"))
                            if (serverTotal == existingBytes && plausiblePresetSize(existingBytes, preset.expectedSizeBytes)) {
                                promotePartToTarget(partFile, targetFile)
                                metaFile.delete()
                                _downloadState.value = LocalModelDownloadState.Idle
                                return@use Result.success(targetFile)
                            }
                            partFile.delete()
                            metaFile.delete()
                            val msg = "File tải dở không khớp, hãy bấm Tải lại."
                            _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                            return@use Result.failure(IllegalStateException(msg))
                        }
                        if (!response.isSuccessful && response.code != 206) {
                            val msg = "Lỗi tải model (HTTP ${response.code})."
                            _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                            return@use Result.failure(IllegalStateException(msg))
                        }

                        val contentLength = response.body.contentLength()
                        val range = if (response.code == 206) {
                            parseDownloadRange(response.header("Content-Range"), existingBytes, contentLength)
                        } else null
                        if (response.code == 206 && range == null) {
                            Log.w(TAG, "Range resume mismatch for ${preset.id}: ${response.header("Content-Range")}")
                            partFile.delete()
                            metaFile.delete()
                            if (!restarted && existingBytes > 0L) {
                                restarted = true
                                return@use null
                            }
                            val msg = "Máy chủ trả về vùng dữ liệu không khớp, hãy thử tải lại."
                            _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                            return@use Result.failure(IllegalStateException(msg))
                        }

                        writeMetaValidator(metaFile, response.header("ETag") ?: response.header("Last-Modified"))

                        val isResuming = range != null && existingBytes > 0L
                        val startOffset = if (isResuming) existingBytes else 0L
                        val totalBytes = range?.totalBytes ?: contentLength.takeIf { it > 0L } ?: preset.expectedSizeBytes

                        val buffer = ByteArray(64 * 1024)
                        var downloaded = startOffset
                        var lastEmitAt = 0L

                        response.body.byteStream().use { input ->
                            FileOutputStream(partFile, isResuming).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    if (range != null && read > range.endExclusive - downloaded) {
                                        throw IllegalStateException("Dữ liệu vượt quá vùng tải của model.")
                                    }
                                    output.write(buffer, 0, read)
                                    downloaded += read
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmitAt >= PROGRESS_EMIT_INTERVAL_MS || downloaded >= totalBytes) {
                                        lastEmitAt = now
                                        _downloadState.value = LocalModelDownloadState.Downloading(
                                            modelId = preset.id,
                                            downloadedBytes = downloaded,
                                            totalBytes = totalBytes
                                        )
                                    }
                                }
                                output.flush()
                            }
                        }

                        val length = partFile.length()
                        // HTTP 206 có thể chỉ trả một đoạn giữa file. Tiếp tục từ byte kế tiếp.
                        if (range != null && length == range.endExclusive && length < range.totalBytes) {
                            return@use null
                        }
                        val complete = when {
                            range != null -> range.isComplete(length)
                            contentLength >= 0L -> length == contentLength
                            else -> true
                        }
                        if (!complete || !plausiblePresetSize(length, preset.expectedSizeBytes)) {
                            val msg = "File tải về chưa đủ dung lượng (${partFile.length() / (1024 * 1024)} MB). Hãy thử tải tiếp."
                            _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                            return@use Result.failure(IllegalStateException(msg))
                        }

                        promotePartToTarget(partFile, targetFile)
                        metaFile.delete()
                        _downloadState.value = LocalModelDownloadState.Idle
                        Result.success(targetFile)
                    }
                } catch (e: CancellationException) {
                    _downloadState.value = LocalModelDownloadState.Idle
                    throw e
                } catch (e: Exception) {
                    if (call.isCanceled()) {
                        _downloadState.value = LocalModelDownloadState.Idle
                        return@withLock Result.failure(CancellationException("Đã hủy tải model"))
                    }
                    val msg = "Lỗi tải model: ${e.message ?: "Không xác định"}"
                    Log.w(TAG, "Download preset ${preset.id} failed: $msg")
                    _downloadState.value = LocalModelDownloadState.Error(preset.id, msg)
                    return@withLock Result.failure(e)
                } finally {
                    cancelHandle?.dispose()
                    activeCallRef.compareAndSet(call, null)
                }
            }
            result
        }
    }

    suspend fun importCustomModel(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            if (!modelsDir.exists() && !modelsDir.mkdirs()) {
                val msg = "Không tạo được thư mục lưu model local."
                _downloadState.value = LocalModelDownloadState.Error(LocalLlmModelCatalog.CUSTOM_MODEL_ID, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val (displayName, reportedSize) = queryNameAndSize(uri)
            val safeName = sanitizeImportedFileName(displayName)
            if (safeName == null) {
                val msg = "Chỉ hỗ trợ file định dạng .litertlm (file chọn: ${displayName ?: "không rõ"})."
                _downloadState.value = LocalModelDownloadState.Error(LocalLlmModelCatalog.CUSTOM_MODEL_ID, msg)
                return@withLock Result.failure(IllegalArgumentException(msg))
            }

            if (reportedSize > 0L) {
                val availableBytes = availableStorageBytes()
                if (availableBytes < reportedSize + SAFETY_FREE_SPACE_BYTES) {
                    val neededMb = (reportedSize + SAFETY_FREE_SPACE_BYTES) / (1024L * 1024L)
                    val availMb = availableBytes / (1024L * 1024L)
                    val msg = "Không đủ bộ nhớ trống để nhập file (cần ~${neededMb} MB, còn ${availMb} MB)."
                    _downloadState.value = LocalModelDownloadState.Error(LocalLlmModelCatalog.CUSTOM_MODEL_ID, msg)
                    return@withLock Result.failure(IllegalStateException(msg))
                }
            }

            val targetFile = File(modelsDir, safeName)
            val partFile = File(modelsDir, "$safeName.part")
            _downloadState.value = LocalModelDownloadState.Importing(displayName ?: safeName)

            try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Không đọc được file đã chọn.")
                input.use { stream ->
                    FileOutputStream(partFile, false).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = stream.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
                if (partFile.length() < MIN_VALID_MODEL_BYTES) {
                    partFile.delete()
                    val msg = "File .litertlm quá nhỏ hoặc bị hỏng."
                    _downloadState.value = LocalModelDownloadState.Error(LocalLlmModelCatalog.CUSTOM_MODEL_ID, msg)
                    return@withLock Result.failure(IllegalArgumentException(msg))
                }
                promotePartToTarget(partFile, targetFile)
                _downloadState.value = LocalModelDownloadState.Idle
                Result.success(targetFile)
            } catch (e: CancellationException) {
                partFile.delete()
                _downloadState.value = LocalModelDownloadState.Idle
                throw e
            } catch (e: Exception) {
                partFile.delete()
                val msg = "Lỗi nhập file model: ${e.message ?: "Không xác định"}"
                Log.w(TAG, msg, e)
                _downloadState.value = LocalModelDownloadState.Error(LocalLlmModelCatalog.CUSTOM_MODEL_ID, msg)
                Result.failure(e)
            }
        }
    }

    fun deletePreset(preset: LocalLlmModelPreset): Boolean {
        val partFile = File(modelsDir, "${preset.fileName}.part")
        val metaFile = File(modelsDir, "${preset.fileName}.part.meta")
        val target = presetFile(preset)
        val activeJob = activeTransferJobRef.get()
        val downloadingThisPreset = activeJob?.isActive == true &&
            (_downloadState.value as? LocalModelDownloadState.Downloading)?.modelId == preset.id
        if (downloadingThisPreset) {
            cancelActiveDownload()
            if (transferMutex.tryLock()) {
                return try {
                    deletePresetFilesLocked(partFile, metaFile, target)
                } finally {
                    transferMutex.unlock()
                }
            }
            managerScope.launch {
                activeJob.join()
                transferMutex.withLock {
                    deletePresetFilesLocked(partFile, metaFile, target)
                }
            }
            return false
        }
        return deletePresetFilesLocked(partFile, metaFile, target)
    }

    private fun deletePresetFilesLocked(partFile: File, metaFile: File, target: File): Boolean {
        if (partFile.exists()) partFile.delete()
        if (metaFile.exists()) metaFile.delete()
        val ok = !target.exists() || target.delete()
        _inventoryVersion.value += 1
        return ok
    }

    fun deleteCustomModel(path: String): Boolean {
        val file = File(path)
        if (!file.exists()) return true
        val canonicalDir = runCatching { modelsDir.canonicalPath }.getOrNull() ?: return false
        val canonicalFile = runCatching { file.canonicalPath }.getOrNull() ?: return false
        if (!canonicalFile.startsWith(canonicalDir + File.separator)) return false
        val activeJob = activeTransferJobRef.get()
        if (activeJob?.isActive == true && _downloadState.value is LocalModelDownloadState.Importing) {
            cancelActiveDownload()
            if (transferMutex.tryLock()) {
                return try {
                    val ok = !file.exists() || file.delete()
                    _inventoryVersion.value += 1
                    ok
                } finally {
                    transferMutex.unlock()
                }
            }
            managerScope.launch {
                activeJob.join()
                transferMutex.withLock {
                    if (file.exists()) file.delete()
                    _inventoryVersion.value += 1
                }
            }
            return false
        }
        val ok = file.delete()
        _inventoryVersion.value += 1
        return ok
    }

    private fun promotePartToTarget(partFile: File, targetFile: File) {
        if (targetFile.exists()) targetFile.delete()
        if (!partFile.renameTo(targetFile)) {
            try {
                partFile.copyTo(targetFile, overwrite = true)
            } catch (e: Throwable) {
                targetFile.delete()
                throw e
            }
            partFile.delete()
        }
    }

    private fun readMetaValidator(metaFile: File): String? {
        if (!metaFile.isFile) return null
        return runCatching { metaFile.readText().trim().takeIf { it.isNotEmpty() } }.getOrNull()
    }

    private fun writeMetaValidator(metaFile: File, validator: String?) {
        runCatching {
            val clean = validator?.trim().orEmpty()
            if (clean.isNotEmpty()) {
                metaFile.writeText(clean)
            } else if (metaFile.exists()) {
                metaFile.delete()
            }
        }
    }

    fun clearError() {
        if (_downloadState.value is LocalModelDownloadState.Error) {
            _downloadState.value = LocalModelDownloadState.Idle
        }
    }

    fun clearNotice() {
        _lastNotice.value = null
    }

    private fun queryNameAndSize(uri: Uri): Pair<String?, Long> {
        return try {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                    name to size
                } else {
                    null to -1L
                }
            } ?: (uri.lastPathSegment to -1L)
        } catch (_: Exception) {
            uri.lastPathSegment to -1L
        }
    }

    private fun availableStorageBytes(): Long {
        return try {
            val baseDir = if (modelsDir.exists()) modelsDir else appContext.noBackupFilesDir
            StatFs(baseDir.absolutePath).availableBytes
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }
}
