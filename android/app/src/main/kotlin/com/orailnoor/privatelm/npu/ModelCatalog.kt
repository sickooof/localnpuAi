package com.orailnoor.privatelm.npu

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Ported from Nightmare Mobile (`ModelCatalog.kt`): backend types, DiT/SD resolution
 * rules, and on-device model directory discovery for NPU/MNN SD & DiT models.
 */
object ModelCatalog {

    const val SD15_NPU = "sd15npu"
    const val SD15_NPU_INPAINT = "sd15npu_inpaint"
    const val SDXL_NPU = "sdxl"
    const val SDXL_MNN = "sdxlmnn"
    const val ANIMA_NPU = "anima"
    const val KLEIN = "klein"
    const val ZIMAGE = "zimage"
    const val QWEN21 = "qwen21"
    const val KREA2 = "krea2"
    const val IRIS = "iris"

    const val DIT_MIN = 512
    const val DIT_MAX = 2048
    const val DIT_STEP = 64
    const val DIT_MIN_ARCH = 79
    const val DIT_V73_MIN_ARCH = 73

    data class Res(val width: Int, val height: Int) {
        override fun toString(): String = "${width}x${height}"
    }

    data class ModelEntry(
        val id: String,
        val label: String,
        val path: String,
        val backendType: String,
        val isDit: Boolean,
        val isLowRamDefault: Boolean,
        val defaultWidth: Int,
        val defaultHeight: Int,
        val defaultSteps: Int,
        val defaultCfg: Double,
        val hasVPrecMarker: Boolean,
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "id" to id,
            "label" to label,
            "path" to path,
            "backendType" to backendType,
            "isDit" to isDit,
            "isLowRamDefault" to isLowRamDefault,
            "defaultWidth" to defaultWidth,
            "defaultHeight" to defaultHeight,
            "defaultSteps" to defaultSteps,
            "defaultCfg" to defaultCfg,
            "hasVPrecMarker" to hasVPrecMarker,
        )
    }

    fun isDitType(backendType: String): Boolean =
        backendType in setOf(ANIMA_NPU, KLEIN, ZIMAGE, QWEN21, KREA2, IRIS)

    fun ditSnap(v: Int, max: Int = DIT_MAX): Int =
        (((v - DIT_MIN) + DIT_STEP / 2) / DIT_STEP * DIT_STEP + DIT_MIN)
            .coerceIn(DIT_MIN, max)

    private const val TAG = "ModelCatalog"
    private const val PREFS_CUSTOM = "nightmare_sd_custom"
    private const val KEY_CUSTOM_DIRS = "custom_model_dirs"

    fun sdModelsDir(context: Context): File = StoragePaths.sdModelsDir(context)

    fun modelSearchRoots(context: Context): List<File> {
        val candidates = mutableListOf(
            StoragePaths.sdModelsDir(context),
            File(StoragePaths.publicRoot(), "sd_models"),
            File(context.filesDir, "sd_models"),
            File(context.filesDir, "nightmare_models"),
            File(context.filesDir, "models"),
        )
        context.getExternalFilesDir(null)?.let { ext ->
            candidates.add(File(ext, "models"))
            candidates.add(File(ext, "nightmare_models"))
            candidates.add(File(ext, "sd_models"))
        }
        val sdcard = Environment.getExternalStorageDirectory()
        candidates.add(File("/storage/emulated/0/Download/NightmareModels"))
        candidates.add(File(sdcard, "Download/NightmareModels"))
        candidates.add(File(sdcard, "Download/Nightmare/models"))
        candidates.add(File(sdcard, "Download/LocalDream/models"))
        return candidates.distinctBy { it.absolutePath }
    }

    fun getCustomModelDirs(context: Context): List<File> {
        val prefs = context.getSharedPreferences(PREFS_CUSTOM, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_CUSTOM_DIRS, emptySet()).orEmpty()
            .map { File(it) }
            .filter { it.isDirectory }
    }

    private fun saveCustomModelDir(context: Context, dir: File) {
        val prefs = context.getSharedPreferences(PREFS_CUSTOM, Context.MODE_PRIVATE)
        val cur = prefs.getStringSet(KEY_CUSTOM_DIRS, emptySet()).orEmpty().toMutableSet()
        cur.add(dir.absolutePath)
        prefs.edit().putStringSet(KEY_CUSTOM_DIRS, cur).apply()
    }

    fun registerFolder(context: Context, picked: File): Result<ModelEntry> {
        if (!picked.isDirectory) {
            return Result.failure(IllegalArgumentException("Not a directory: ${picked.absolutePath}"))
        }
        var target = picked
        var type = inferBackendType(target)
        if (type == null) {
            // Check 1 level deeper if the user selected a parent directory
            val children = target.listFiles().orEmpty().filter { it.isDirectory }
            val matchedChild = children.firstOrNull { inferBackendType(it) != null }
            if (matchedChild != null) {
                target = matchedChild
                type = inferBackendType(target)
            }
        }
        val files = target.list().orEmpty().map { it.lowercase() }
        val looksLikeDiffusion = type != null || files.any {
            it.endsWith(".bin") || it.endsWith(".mnn") || it.endsWith(".gguf") || it.endsWith(".safetensors")
        }
        if (!looksLikeDiffusion) {
            return Result.failure(
                IllegalArgumentException(
                    "Folder ${target.name} does not contain QNN/MNN/DiT model files (unet.bin, *.mnn, *.gguf)."
                )
            )
        }
        val finalType = type ?: SD15_NPU
        saveCustomModelDir(context, target)
        return Result.success(buildEntry(target, finalType))
    }

    /**
     * Derives a clean model directory name from a `.zip` filename or hint by
     * stripping `.zip` and Qualcomm archive suffixes such as `_qnn2.28_min`,
     * `_qnn2.51_8sgen3`, `_qnn2.xx`, `_8sgen3`, and `_min`.
     */
    fun deriveCleanZipBaseName(rawName: String): String {
        var name = rawName.trim()
        if (name.lowercase().endsWith(".zip")) {
            name = name.substring(0, name.length - 4)
        }
        val suffixPattern = Regex("(?i)(?:[-_]qnn\\d+(?:\\.\\d+)*(?:[-_](?:min|8sgen\\d+|v\\d+))?|[-_]8sgen\\d+|[-_]min)+$")
        var cleaned = suffixPattern.replace(name, "")
        while (cleaned != name) {
            name = cleaned
            cleaned = suffixPattern.replace(name, "")
        }
        return cleaned
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_', '.')
            .ifEmpty { "sd_model_${System.currentTimeMillis()}" }
    }

    private fun hasDirectDiffusionFiles(dir: File): Boolean {
        val names = dir.list().orEmpty().map { it.lowercase() }
        return names.any {
            it == "unet.bin" ||
                it == "unet_part1.bin" ||
                it == "clip.bin" ||
                it == "vae_decoder.bin" ||
                it.endsWith(".mnn") ||
                it.endsWith(".gguf")
        }
    }

    private fun unwrapPayloadDir(extractRoot: File): File {
        var current = extractRoot
        repeat(4) {
            if (hasDirectDiffusionFiles(current)) return current
            val children = current.listFiles().orEmpty().filter {
                val lower = it.name.lowercase()
                lower != "__macosx" && lower != ".ds_store" && lower != "thumbs.db"
            }
            if (children.size == 1 && children[0].isDirectory) {
                current = children[0]
            } else {
                val qnnMinChild = children.firstOrNull {
                    it.isDirectory &&
                        (it.name.equals("qnn_models_min", ignoreCase = true) ||
                            it.name.equals("qnn_models", ignoreCase = true))
                }
                if (qnnMinChild != null) {
                    current = qnnMinChild
                } else {
                    return current
                }
            }
        }
        return current
    }

    fun importZipArchive(
        context: Context,
        zipFile: File,
        desiredName: String? = null,
        onProgress: (extractedBytes: Long, entryName: String) -> Unit = { _, _ -> },
    ): Result<ModelEntry> {
        if (!zipFile.isFile) {
            return Result.failure(IllegalArgumentException("Zip file not found: ${zipFile.absolutePath}"))
        }
        val sourceName = desiredName?.trim()?.takeIf { it.isNotEmpty() } ?: zipFile.nameWithoutExtension
        val stem = deriveCleanZipBaseName(sourceName)
        val baseDir = sdModelsDir(context).apply { mkdirs() }
        val tempExtractDir = File(baseDir, ".tmp_${stem}_${System.currentTimeMillis()}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            var totalBytes = 0L
            val canonicalRoot = tempExtractDir.canonicalFile
            ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val outFile = File(tempExtractDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(canonicalRoot.path + File.separator)) {
                        throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                totalBytes += n
                            }
                        }
                        onProgress(totalBytes, entry.name)
                    }
                    zis.closeEntry()
                }
            }

            // Flatten any single wrapper or `qnn_models_min/` directory so model files
            // live directly inside `sd_models/<ZipBaseName>/`.
            val payloadDir = unwrapPayloadDir(tempExtractDir)

            val destDir = File(baseDir, stem)
            if (destDir.exists()) destDir.deleteRecursively()
            if (payloadDir == tempExtractDir) {
                File(tempExtractDir, "__MACOSX").deleteRecursively()
                if (!tempExtractDir.renameTo(destDir)) {
                    tempExtractDir.copyRecursively(destDir, overwrite = true)
                    tempExtractDir.deleteRecursively()
                }
            } else {
                if (!payloadDir.renameTo(destDir)) {
                    payloadDir.copyRecursively(destDir, overwrite = true)
                }
                tempExtractDir.deleteRecursively()
            }
            return registerFolder(context, destDir)
        } catch (e: Throwable) {
            tempExtractDir.deleteRecursively()
            return Result.failure(e)
        }
    }

    private fun buildEntry(dir: File, type: String): ModelEntry {
        val isDit = isDitType(type)
        val isSdxl = type == SDXL_NPU || type == SDXL_MNN
        val defaultSize = if (isSdxl || isDit) 1024 else 512
        val defaultSteps = when (type) {
            KLEIN, ZIMAGE, QWEN21 -> 8
            ANIMA_NPU -> 10
            else -> 20
        }
        val defaultCfg = when {
            isDit -> 1.0
            isSdxl -> 5.0
            else -> 7.0
        }
        return ModelEntry(
            id = dir.name,
            label = dir.name,
            path = dir.absolutePath,
            backendType = type,
            isDit = isDit,
            isLowRamDefault = isSdxl || isDit,
            defaultWidth = defaultSize,
            defaultHeight = defaultSize,
            defaultSteps = defaultSteps,
            defaultCfg = defaultCfg,
            hasVPrecMarker = File(dir, "v_prediction").isFile,
        )
    }

    fun inferBackendType(dir: File): String? {
        val name = dir.name.lowercase()
        val files = dir.list().orEmpty().map { it.lowercase() }.toSet()
        if (files.isEmpty()) return null

        val hasUnetBin = "unet.bin" in files || files.any { it.startsWith("unet") && it.endsWith(".bin") }
        val hasMnn = files.any { it.endsWith(".mnn") }
        val hasLlmGguf = "llm.gguf" in files
        val hasGguf = files.any { it.endsWith(".gguf") && it != "llm.gguf" }

        return when {
            name.contains("klein") -> KLEIN
            name.contains("zimage") || name.contains("z-image") -> ZIMAGE
            name.contains("qwen21") || name.contains("qwen-image") -> QWEN21
            name.contains("krea2") -> KREA2
            name.contains("iris") -> IRIS
            name.contains("anima") || (hasLlmGguf && hasGguf && name.contains("dit")) -> ANIMA_NPU
            hasMnn && ("sdxl" in name || files.any { it.contains("unet") && it.endsWith(".mnn") }) -> SDXL_MNN
            hasUnetBin && ("sdxl" in name || "unet_part1.bin" in files || "clip2.bin" in files) -> SDXL_NPU
            hasUnetBin && "inpaint" in name -> SD15_NPU_INPAINT
            hasUnetBin -> SD15_NPU
            hasLlmGguf && hasGguf -> ANIMA_NPU
            else -> null
        }
    }

    fun discoverInstalledModels(context: Context): List<ModelEntry> {
        val roots = modelSearchRoots(context)
        Log.i(TAG, "Nightmare SD scan roots: ${roots.joinToString { it.absolutePath }}")
        val seen = linkedSetOf<String>()
        val result = mutableListOf<ModelEntry>()
        for (customDir in getCustomModelDirs(context)) {
            val type = inferBackendType(customDir) ?: SD15_NPU
            if (seen.add(customDir.absolutePath)) {
                result.add(buildEntry(customDir, type))
            }
        }
        for (root in roots) {
            if (!root.isDirectory) continue
            for (sub in root.listFiles().orEmpty().sortedBy { it.name.lowercase() }) {
                if (!sub.isDirectory) continue
                val type = inferBackendType(sub) ?: continue
                if (!seen.add(sub.absolutePath)) continue
                result.add(buildEntry(sub, type))
            }
        }
        return result
    }

    fun findPatchFile(modelDir: File, width: Int, height: Int): File? {
        val patchesDir = File(modelDir, "patches")
        val candidates = listOf(
            File(patchesDir, "${width}x${height}"),
            File(patchesDir, "${width}x${height}.bin"),
            File(patchesDir, "patch_${width}x${height}.bin"),
            File(modelDir, "patch_${width}x${height}.bin"),
            File(modelDir, "${width}x${height}.patch"),
        )
        return candidates.firstOrNull { it.isFile || it.isDirectory }
    }
}
