package com.orailnoor.privatelm.npu

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Flutter MethodChannel (`com.privatelm/npu_llm`) and EventChannel
 * (`com.privatelm/npu_llm/stream`) wrapping ExecuTorch QNN (`qnn_llama_runner`,
 * commit `a1430ab` / 1.8.0) with matched QAIRT `v2.44.0.260225` Hexagon V73
 * runtime libraries.
 *
 * - Executable `libqnn_llama_runner.so` & `libqnn_executorch_backend.so` live in
 *   `nativeLibraryDir` (`apk_data_file` SELinux context for Android W^X).
 * - Matched multi-arch (V68/V69/V73/V75/V79/V81) QNN runtime `.so` libs
 *   (`assets/npu_llm_qnn.zip`) unpack into `filesDir/npu_llm_runtime`
 *   (completely isolated from Nightmare's `qnnruntime`), wiping any stale libs
 *   whenever [RUNTIME_VERSION] changes.
 * - Model `.pte` + `tokenizer.json` bundles live in
 *   `/storage/emulated/0/Download/PrivateLM/npu_llm`.
 */
class NpuLlmPlugin(
    private val context: Context,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {

    companion object {
        private const val TAG = "NpuLlmPlugin"
        const val CHANNEL_NAME = "com.privatelm/npu_llm"
        const val STREAM_CHANNEL_NAME = "com.privatelm/npu_llm/stream"
        private const val RUNNER_SO = "libqnn_llama_runner.so"
        private const val BACKEND_SO = "libqnn_executorch_backend.so"
        private const val QNN_ASSET_ZIP = "npu_llm_qnn.zip"
        private const val RUNTIME_DIR = "npu_llm_runtime"
        private const val RUNTIME_MARKER = ".runtime_version"
        private const val RUNTIME_VERSION = "qairt-2.44.0.260225-et-a1430ab-v68-v81-1"
        private const val WORK_DIR = "npu_llm_work"
        private val SUPPORTED_ARCHES = listOf(68, 69, 73, 75, 79, 81)
        private val REQUIRED_RUNTIME_FILES = buildList {
            add("libQnnHtp.so")
            add("libQnnHtpPrepare.so")
            add("libQnnSystem.so")
            add("libqnn_executorch_backend.so")
            for (arch in SUPPORTED_ARCHES) {
                add("libQnnHtpV${arch}CalculatorStub.so")
                add("libQnnHtpV${arch}Skel.so")
                add("libQnnHtpV${arch}Stub.so")
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var loadedTokenizerPath: String? = null

    @Volatile
    private var loadedDecoderVersion: String = "qwen3"

    @Volatile
    private var loadedSeqLen: Int = 512

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var userStopped = false

    private var streamSink: EventChannel.EventSink? = null

    init {
        MethodChannel(messenger, CHANNEL_NAME).setMethodCallHandler(this)
        EventChannel(messenger, STREAM_CHANNEL_NAME).setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    streamSink = events
                }

                override fun onCancel(arguments: Any?) {
                    streamSink = null
                }
            }
        )
    }

    private fun emitEvent(payload: Map<String, Any?>) {
        mainHandler.post {
            streamSink?.success(payload)
        }
    }

    private fun runnerExecutable(): File =
        File(context.applicationInfo.nativeLibraryDir, RUNNER_SO)

    private fun runtimeDir(): File = File(context.filesDir, RUNTIME_DIR)

    private fun chmod755(file: File) {
        file.setReadable(true, false)
        file.setExecutable(true, false)
        runCatching { Os.chmod(file.absolutePath, 493) } // 0755
    }

    private fun isRuntimeCurrent(dir: File): Boolean {
        val marker = File(dir, RUNTIME_MARKER)
        val versionMatches = marker.isFile && runCatching { marker.readText().trim() }.getOrNull() == RUNTIME_VERSION
        if (!versionMatches) return false
        return REQUIRED_RUNTIME_FILES.all { name ->
            val f = File(dir, name)
            f.isFile && f.length() > 0L
        }
    }

    private fun ensureRuntimeReady(): File {
        chmod755(context.filesDir)
        val dir = runtimeDir().apply { mkdirs() }
        chmod755(dir)

        if (!isRuntimeCurrent(dir)) {
            Log.i(TAG, "Replacing stale files in ${dir.absolutePath} with $QNN_ASSET_ZIP ($RUNTIME_VERSION)")
            dir.listFiles().orEmpty().forEach { entry ->
                if (!entry.deleteRecursively()) {
                    Log.w(TAG, "Could not delete stale runtime entry: ${entry.absolutePath}")
                }
            }
            context.assets.open(QNN_ASSET_ZIP).use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zis ->
                    val buf = ByteArray(1 shl 16)
                    val canonicalRoot = dir.canonicalFile
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val name = File(entry.name).name
                        if (name.isEmpty() || entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }
                        val out = File(dir, name)
                        if (!out.canonicalPath.startsWith(canonicalRoot.path + File.separator)) {
                            throw SecurityException("Blocked unsafe asset entry: ${entry.name}")
                        }
                        val tmp = File(dir, "$name.tmp")
                        tmp.outputStream().use { dst ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                dst.write(buf, 0, n)
                            }
                        }
                        chmod755(tmp)
                        if (out.exists()) out.delete()
                        check(tmp.renameTo(out)) { "Failed to stage ${out.absolutePath}" }
                        chmod755(out)
                        zis.closeEntry()
                    }
                }
            }
            File(dir, RUNTIME_MARKER).writeText(RUNTIME_VERSION)
            val summary = dir.listFiles().orEmpty()
                .filter { it.isFile }
                .sortedBy { it.name }
                .joinToString(", ") { "${it.name}=${it.length()}B" }
            Log.i(TAG, "Extracted $RUNTIME_VERSION: [$summary]")
        } else {
            dir.listFiles().orEmpty().forEach { chmod755(it) }
        }
        return dir
    }

    private fun searchRoots(): List<File> {
        val publicRoot = StoragePaths.publicRoot()
        return listOf(
            StoragePaths.npuLlmModelsDir(context),
            File(publicRoot, "npu_llm"),
            File(publicRoot, "qnn_models"),
            StoragePaths.llmModelsDir(context),
            File(context.filesDir.parentFile, "app_flutter/npu_llm"),
            File(context.filesDir, "npu_llm"),
        ).distinctBy { it.absolutePath }
    }

    private fun findTokenizerForPte(pteFile: File): File? {
        val dir = pteFile.parentFile ?: return null
        val preferred = listOf(
            "tokenizer.json",
            "tokenizer.model",
            "tokenizer.bin",
            "${pteFile.nameWithoutExtension}_tokenizer.json",
            "${pteFile.nameWithoutExtension}_tokenizer.model",
        )
        for (name in preferred) {
            val f = File(dir, name)
            if (f.isFile) return f
        }
        return dir.listFiles().orEmpty().firstOrNull {
            it.isFile && (it.name.equals("tokenizer.json", ignoreCase = true) ||
                it.name.lowercase().endsWith(".model"))
        }
    }

    private fun inferDecoderVersion(pteFile: File): String {
        val combined = "${pteFile.parentFile?.name.orEmpty()} ${pteFile.name}".lowercase()
        return when {
            combined.contains("qwen3") -> "qwen3"
            combined.contains("qwen2.5") || combined.contains("qwen2_5") -> "qwen2_5"
            combined.contains("llama3") || combined.contains("llama-3") || combined.contains("llama_3") -> "llama3"
            else -> "qwen3"
        }
    }

    private fun discoverPteModels(): List<Map<String, Any?>> {
        val result = mutableListOf<Map<String, Any?>>()
        val seen = linkedSetOf<String>()

        fun addPte(pteFile: File, displayName: String) {
            if (!pteFile.isFile || !pteFile.name.lowercase().endsWith(".pte")) return
            if (!seen.add(pteFile.absolutePath)) return
            val tok = findTokenizerForPte(pteFile)
            val bytes = pteFile.length() + (tok?.length() ?: 0L)
            result.add(
                mapOf(
                    "name" to displayName,
                    "path" to pteFile.absolutePath,
                    "tokenizerPath" to (tok?.absolutePath ?: ""),
                    "decoderVersion" to inferDecoderVersion(pteFile),
                    "sizeBytes" to bytes,
                    "runtime" to "npu_llm",
                )
            )
        }

        for (root in searchRoots()) {
            if (!root.isDirectory) continue
            for (child in root.listFiles().orEmpty().sortedBy { it.name.lowercase() }) {
                if (child.isFile && child.name.lowercase().endsWith(".pte")) {
                    addPte(child, child.nameWithoutExtension)
                } else if (child.isDirectory) {
                    val nestedPtes = child.listFiles().orEmpty()
                        .filter { it.isFile && it.name.lowercase().endsWith(".pte") }
                        .sortedBy { it.name.lowercase() }
                    for (pte in nestedPtes) {
                        val label = if (nestedPtes.size == 1) {
                            child.name
                        } else {
                            "${child.name}/${pte.nameWithoutExtension}"
                        }
                        addPte(pte, label)
                    }
                }
            }
        }
        return result
    }

    private fun maxVtcmMb(soc: String, caps: DeviceProbe.Caps): Int {
        val upper = soc.uppercase()
        return when {
            upper.startsWith("SM8635") ||
                upper.startsWith("SM7675") -> 4
            upper.startsWith("SM8450") ||
                upper.startsWith("SM8475") ||
                upper.startsWith("SM8550") ||
                upper.startsWith("SM8650") ||
                upper.startsWith("SM8750") ||
                upper.startsWith("SM8850") -> 8
            else -> caps.vtcmMb
        }
    }

    private fun recommendedRepoForSoc(soc: String, arch: Int, maxVtcm: Int): String {
        val upper = soc.uppercase()
        if (maxVtcm < 8) {
            return ""
        }
        if (upper.startsWith("SM8450") || upper.startsWith("SM8475") || arch == 69) {
            return "K9FxNa/Qwen3-0.6B-SM8450-Hybrid"
        }
        if (arch in listOf(73, 75, 79)) {
            return "K9FxNa/Qwen3-0.6B-SM8550-Hybrid"
        }
        return ""
    }

    private fun vtcmMismatchMessage(soc: String, maxVtcm: Int): String {
        val chip = soc.ifBlank { "SM8635" }
        return "This .pte bundle requires 8 MB VTCM, but this device ($chip) only has $maxVtcm MB VTCM. Use a 4 MB VTCM / SM8635 .pte or a GGUF model on CPU/Vulkan."
    }

    private fun archMismatchMessage(
        pteFile: File,
        caps: DeviceProbe.Caps,
        combinedLog: String = "",
    ): String? {
        val chip = caps.soc.ifBlank { "SM8635" }
        val maxVtcm = maxVtcmMb(caps.soc, caps)
        val combined = "${pteFile.parentFile?.name.orEmpty()} ${pteFile.name}".lowercase()
        val hasError5005 = combinedLog.contains("Error 5005", ignoreCase = true) ||
            combinedLog.contains("err 0x138d", ignoreCase = true) ||
            combinedLog.contains("CreateFromBinary", ignoreCase = true)

        val targetDesc = when {
            combined.contains("sm8450") || combined.contains("sm8475") || combined.contains("v69") ->
                if (caps.arch != 69) "Hexagon V69 (SM8450)" else null
            combined.contains("sm8550") || combined.contains("v73") ->
                if (caps.arch != 73) "Hexagon V73 (SM8550)" else null
            combined.contains("sm8650") || combined.contains("v75") ->
                if (caps.arch != 75) "Hexagon V75 (SM8650)" else null
            combined.contains("sm8750") || combined.contains("v79") ->
                if (caps.arch != 79) "Hexagon V79 (SM8750)" else null
            combined.contains("sm8850") || combined.contains("v81") ->
                if (caps.arch != 81) "Hexagon V81 (SM8850)" else null
            else -> null
        }

        if (targetDesc != null) {
            return "Hexagon architecture mismatch: this .pte bundle targets $targetDesc, but this device ($chip) uses Hexagon V${caps.arch}. QNN context binaries must be compiled for Hexagon V${caps.arch} with $maxVtcm MB VTCM (or use a GGUF model on CPU/Vulkan)."
        }
        if (hasError5005) {
            return "QNN context binary mismatch (Error 5005): this .pte cannot be deserialized on $chip (Hexagon V${caps.arch}, $maxVtcm MB VTCM). Check the QnnDsp error below — the binary likely targets a different Hexagon architecture or SDK version."
        }
        return null
    }

    private fun checkVtcmCompatibility(pteFile: File, caps: DeviceProbe.Caps): String? {
        val maxVtcm = maxVtcmMb(caps.soc, caps)
        if (maxVtcm >= 8) return null
        val combined = "${pteFile.parentFile?.name.orEmpty()} ${pteFile.name}".lowercase()
        // Never block SM8450/V69 bundles as 8 MB VTCM; let runner execute and surface any arch mismatch + QnnDsp <E>.
        if (combined.contains("sm8450") || combined.contains("sm8475") || combined.contains("v69")) {
            return null
        }
        val targets8MbBundle = (combined.contains("sm8550") ||
            combined.contains("sm8650") ||
            combined.contains("sm8750") ||
            combined.contains("8mb")) &&
            !combined.contains("sm8635") &&
            !combined.contains("4mb")
        return if (targets8MbBundle) vtcmMismatchMessage(caps.soc, maxVtcm) else null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "probeChipset" -> {
                scope.launch {
                    val caps = DeviceProbe.caps(context)
                    val maxVtcm = maxVtcmMb(caps.soc, caps)
                    val runnerOk = runnerExecutable().let { it.isFile && it.canExecute() || it.isFile }
                    val backendOk = File(context.applicationInfo.nativeLibraryDir, BACKEND_SO).isFile
                    val dir = runtimeDir()
                    val qnnReady = isRuntimeCurrent(dir)
                    mainHandler.post {
                        result.success(
                            mapOf(
                                "soc" to caps.soc,
                                "arch" to caps.arch,
                                "vtcmMb" to caps.vtcmMb,
                                "maxVtcmMb" to maxVtcm,
                                "runnerPresent" to (runnerOk && backendOk),
                                "runtimeReady" to qnnReady,
                                "runtimeVersion" to RUNTIME_VERSION,
                                "supportedArches" to SUPPORTED_ARCHES,
                                "recommendedRepo" to recommendedRepoForSoc(caps.soc, caps.arch, maxVtcm),
                                "searchRoots" to searchRoots().map { it.absolutePath },
                            )
                        )
                    }
                }
            }

            "prepareRuntime" -> {
                scope.launch {
                    runCatching { ensureRuntimeReady() }
                        .onSuccess { dir ->
                            mainHandler.post {
                                result.success(mapOf("ready" to true, "runtimeDir" to dir.absolutePath))
                            }
                        }
                        .onFailure { err ->
                            mainHandler.post {
                                result.error("RUNTIME_INIT_FAILED", err.message ?: err.toString(), null)
                            }
                        }
                }
            }

            "listModels" -> {
                scope.launch {
                    val models = discoverPteModels()
                    mainHandler.post {
                        result.success(
                            mapOf(
                                "models" to models,
                                "searchRoots" to searchRoots().map { it.absolutePath },
                            )
                        )
                    }
                }
            }

            "loadModel" -> {
                val modelPath = call.argument<String>("modelPath")?.trim().orEmpty()
                if (modelPath.isEmpty()) {
                    result.error("INVALID_MODEL_PATH", "modelPath is required", null)
                    return
                }
                val tokenizerArg = call.argument<String>("tokenizerPath")?.trim()?.ifEmpty { null }
                val decoderArg = call.argument<String>("decoderVersion")?.trim()?.ifEmpty { null }
                val nCtx = (call.argument<Int>("nCtx") ?: 512).coerceIn(128, 1024)

                scope.launch {
                    try {
                        val pteFile = File(modelPath)
                        if (!pteFile.isFile) {
                            mainHandler.post {
                                result.error("MODEL_NOT_FOUND", "Model .pte not found: $modelPath", null)
                            }
                            return@launch
                        }
                        val tokenizerFile = tokenizerArg?.let { File(it) }?.takeIf { it.isFile }
                            ?: findTokenizerForPte(pteFile)
                        if (tokenizerFile == null || !tokenizerFile.isFile) {
                            mainHandler.post {
                                result.error(
                                    "TOKENIZER_NOT_FOUND",
                                    "Missing tokenizer.json / tokenizer.model next to ${pteFile.name}.",
                                    null,
                                )
                            }
                            return@launch
                        }

                        val caps = DeviceProbe.caps(context)
                        checkVtcmCompatibility(pteFile, caps)?.let { vtcmErr ->
                            mainHandler.post {
                                result.error("VTCM_UNSUPPORTED", vtcmErr, null)
                            }
                            return@launch
                        }

                        val runner = runnerExecutable()
                        if (!runner.isFile) {
                            mainHandler.post {
                                result.error("RUNNER_MISSING", "Missing $RUNNER_SO in nativeLibraryDir.", null)
                            }
                            return@launch
                        }
                        ensureRuntimeReady()

                        loadedModelPath = pteFile.absolutePath
                        loadedTokenizerPath = tokenizerFile.absolutePath
                        loadedDecoderVersion = decoderArg ?: inferDecoderVersion(pteFile)
                        loadedSeqLen = nCtx

                        mainHandler.post {
                            result.success(
                                mapOf(
                                    "loaded" to true,
                                    "modelPath" to pteFile.absolutePath,
                                    "tokenizerPath" to tokenizerFile.absolutePath,
                                    "decoderVersion" to loadedDecoderVersion,
                                )
                            )
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, "NPU LLM loadModel failed", e)
                        mainHandler.post {
                            result.error("LOAD_FAILED", e.message ?: e.toString(), null)
                        }
                    }
                }
            }

            "generateStream" -> {
                val prompt = call.argument<String>("prompt") ?: ""
                val systemPrompt = call.argument<String>("systemPrompt")?.trim().orEmpty()
                val seqLen = (call.argument<Int>("seqLen") ?: loadedSeqLen).coerceIn(128, 1024)
                val temperature = call.argument<Double>("temperature") ?: 0.7

                val ptePath = loadedModelPath
                val tokPath = loadedTokenizerPath
                if (ptePath.isNullOrBlank() || tokPath.isNullOrBlank()) {
                    result.error("MODEL_NOT_LOADED", "Load an NPU LLM .pte bundle first.", null)
                    return
                }
                if (prompt.isBlank()) {
                    result.error("INVALID_PROMPT", "Prompt cannot be empty.", null)
                    return
                }

                userStopped = false
                activeProcess?.destroyForcibly()
                activeJob?.cancel()

                activeJob = scope.launch {
                    val workDir = File(context.cacheDir, WORK_DIR).apply { mkdirs() }
                    val outputFile = File(workDir, "outputs.txt").apply {
                        if (exists()) delete()
                    }
                    try {
                        val caps = DeviceProbe.caps(context)
                        val maxVtcm = maxVtcmMb(caps.soc, caps)
                        checkVtcmCompatibility(File(ptePath), caps)?.let { vtcmErr ->
                            mainHandler.post { result.success(mapOf("started" to true)) }
                            emitEvent(mapOf("type" to "error", "message" to vtcmErr))
                            return@launch
                        }

                        val rtDir = ensureRuntimeReady()
                        val rtPath = rtDir.absolutePath
                        val nativeDir = context.applicationInfo.nativeLibraryDir

                        val runner = runnerExecutable()
                        runner.setExecutable(true)

                        val ldLibraryPath = listOf(
                            rtPath,
                            nativeDir,
                            "/vendor/lib64",
                            "/system/lib64",
                        ).filterNot { it.contains("qnnruntime") }.joinToString(":")

                        val adspLibraryPath = listOf(
                            rtPath,
                            nativeDir,
                            "/vendor/lib/rfsa/adsp",
                            "/system/lib/rfsa/adsp",
                            "/dsp",
                        ).filterNot { it.contains("qnnruntime") }.joinToString(";")

                        val cmd = mutableListOf(
                            runner.absolutePath,
                            "--decoder_model_version", loadedDecoderVersion,
                            "--tokenizer_path", tokPath,
                            "--model_path", ptePath,
                            "--prompt", prompt,
                            "--seq_len", seqLen.toString(),
                            "--eval_mode", "1",
                            "--temperature", String.format(java.util.Locale.US, "%.2f", temperature),
                            "--output_path", outputFile.absolutePath,
                        )
                        if (systemPrompt.isNotEmpty()) {
                            cmd.add("--system_prompt")
                            cmd.add(systemPrompt)
                        }
                        Log.i(TAG, "Launching $RUNTIME_VERSION: ${cmd.joinToString(" ")}")

                        val pb = ProcessBuilder(cmd).apply {
                            directory(rtDir)
                            redirectErrorStream(true)
                            environment().remove("DSP_LIBRARY_PATH")
                            environment()["LD_LIBRARY_PATH"] = ldLibraryPath
                            environment()["ADSP_LIBRARY_PATH"] = adspLibraryPath
                            environment()["DSP_LIBRARY_PATH"] = rtPath
                        }

                        mainHandler.post { result.success(mapOf("started" to true)) }

                        val proc = pb.start()
                        activeProcess = proc

                        val logTail = ArrayDeque<String>(64)
                        val qnnDspErrorLines = mutableListOf<String>()
                        val importantErrorLines = mutableListOf<String>()
                        var decodeRate = 0.0
                        val rateRegex = Regex("""Rate:\s*([0-9]+(?:\.[0-9]+)?)\s*\(tokens/second\)""")
                        val observerDecodeRegex = Regex(""""decode_token_per_sec"\s*:\s*([0-9]+(?:\.[0-9]+)?)""")

                        proc.inputStream.bufferedReader().useLines { lines ->
                            for (line in lines) {
                                Log.d(TAG, "[qnn_llama_runner] $line")
                                if (logTail.size >= 64) logTail.removeFirst()
                                logTail.addLast(line)
                                val trimmed = line.trim()
                                if (trimmed.isNotEmpty() &&
                                    trimmed.contains("QnnDsp", ignoreCase = true) &&
                                    (trimmed.contains("<E>") || trimmed.contains("[E]") || trimmed.contains("error", ignoreCase = true))
                                ) {
                                    if (qnnDspErrorLines.size < 12 && trimmed !in qnnDspErrorLines) {
                                        qnnDspErrorLines.add(trimmed)
                                    }
                                }
                                if (trimmed.isNotEmpty() && (
                                        trimmed.contains("vtcm", ignoreCase = true) ||
                                            trimmed.contains("8388608") ||
                                            trimmed.contains("<E>") ||
                                            trimmed.contains("[ERROR]", ignoreCase = true) ||
                                            trimmed.contains("Error ", ignoreCase = true)
                                        )
                                ) {
                                    if (importantErrorLines.size < 32 && trimmed !in importantErrorLines) {
                                        importantErrorLines.add(trimmed)
                                    }
                                }
                                if (line.contains("Generated") || line.contains("Total inference")) {
                                    rateRegex.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                                        decodeRate = it
                                    }
                                } else if (decodeRate <= 0.0 && line.contains("decode_token_per_sec")) {
                                    observerDecodeRegex.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                                        decodeRate = it
                                    }
                                }
                            }
                        }

                        val finished = proc.waitFor(300, TimeUnit.SECONDS)
                        val exitCode = if (finished) proc.exitValue() else {
                            proc.destroyForcibly()
                            -1
                        }
                        if (activeProcess === proc) activeProcess = null

                        if (userStopped) {
                            emitEvent(mapOf("type" to "done"))
                            return@launch
                        }

                        if (exitCode != 0) {
                            val tail = logTail.takeLast(8).joinToString(" | ")
                            val rtFiles = rtDir.listFiles().orEmpty()
                                .sortedBy { it.name }
                                .joinToString(", ") { f ->
                                    "${f.name}(${f.length()}B,r=${f.canRead()},x=${f.canExecute()})"
                                }
                            val diag = "runtimeDir=$rtPath [$rtFiles] | LD_LIBRARY_PATH=$ldLibraryPath | ADSP_LIBRARY_PATH=$adspLibraryPath"
                            Log.e(TAG, "qnn_llama_runner failed (exit=$exitCode): $tail | $diag")
                            val combinedLog = (importantErrorLines + logTail).distinct().joinToString("\n")
                            // Only report VTCM mismatch when stderr explicitly mentions vtcm or 8388608;
                            // Error 5005 / err 0x138d also fires for Hexagon architecture mismatches (e.g. V69 vs V73).
                            val isVtcmError = combinedLog.contains("vtcm", ignoreCase = true) ||
                                combinedLog.contains("8388608")
                            val qnnDspBlock = if (qnnDspErrorLines.isNotEmpty()) {
                                "QnnDsp <E>:\n${qnnDspErrorLines.joinToString("\n")}"
                            } else {
                                ""
                            }
                            val isPromptTooLong = combinedLog.contains("prompt_processor.cpp", ignoreCase = true) ||
                                combinedLog.contains("sequence length exceeds", ignoreCase = true)
                            val userMsg = if (isPromptTooLong) {
                                "Prompt exceeds the model's NPU prefill limit (for a 512-context AR-64 .pte, max prompt is 448 tokens including system prompt and history). Start a new chat or shorten your prompt."
                            } else if (isVtcmError) {
                                buildString {
                                    append(vtcmMismatchMessage(caps.soc, maxVtcm))
                                    if (qnnDspBlock.isNotEmpty()) {
                                        append("\n\n")
                                        append(qnnDspBlock)
                                    }
                                }
                            } else {
                                val archMsg = archMismatchMessage(File(ptePath), caps, combinedLog)
                                buildString {
                                    if (archMsg != null) {
                                        append(archMsg)
                                    } else {
                                        append("qnn_llama_runner exited with $exitCode")
                                    }
                                    if (qnnDspBlock.isNotEmpty()) {
                                        append("\n\n")
                                        append(qnnDspBlock)
                                    }
                                    append("\n\nLog tail: ")
                                    append(tail)
                                    append("\n\n[")
                                    append(diag)
                                    append("]")
                                }
                            }
                            emitEvent(
                                mapOf(
                                    "type" to "error",
                                    "message" to userMsg,
                                )
                            )
                            return@launch
                        }

                        val rawOut = if (outputFile.isFile) {
                            outputFile.readText()
                        } else {
                            ""
                        }
                        val assistantMarker = Regex("""<\|im_start\|>assistant\s*:?\s*""")
                        val assistantMatch = assistantMarker.findAll(rawOut).lastOrNull()
                        val body = if (assistantMatch != null) {
                            rawOut.substring(assistantMatch.range.last + 1)
                        } else {
                            rawOut
                        }
                        val cleaned = body
                            .replace("<|im_end|>", "")
                            .replace("<|endoftext|>", "")
                            .replace("<|eot_id|>", "")
                            .trim()
                        if (cleaned.isNotEmpty()) {
                            emitEvent(
                                mapOf(
                                    "type" to "token",
                                    "text" to cleaned,
                                    "tokensPerSecond" to decodeRate,
                                )
                            )
                        }
                        emitEvent(
                            mapOf(
                                "type" to "done",
                                "tokensPerSecond" to decodeRate,
                            )
                        )
                    } catch (e: Throwable) {
                        Log.e(TAG, "qnn_llama_runner execution failed", e)
                        emitEvent(mapOf("type" to "error", "message" to (e.message ?: e.toString())))
                    }
                }
            }

            "stopStream" -> {
                userStopped = true
                activeProcess?.destroyForcibly()
                activeProcess = null
                activeJob?.cancel()
                result.success(true)
            }

            "reset" -> {
                result.success(true)
            }

            "unloadModel" -> {
                userStopped = true
                activeProcess?.destroyForcibly()
                activeProcess = null
                activeJob?.cancel()
                loadedModelPath = null
                loadedTokenizerPath = null
                result.success(true)
            }

            else -> result.notImplemented()
        }
    }
}
