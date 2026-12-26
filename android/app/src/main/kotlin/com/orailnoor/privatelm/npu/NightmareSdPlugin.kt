package com.orailnoor.privatelm.npu

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlin.random.Random

/**
 * Flutter MethodChannel (`com.privatelm/nightmare_sd`) and EventChannel
 * (`com.privatelm/nightmare_sd/progress`) exposing Nightmare Mobile's Hexagon NPU
 * Stable Diffusion / DiT backend to PrivateLM.
 */
class NightmareSdPlugin(
    private val context: Context,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {

    companion object {
        const val CHANNEL_NAME = "com.privatelm/nightmare_sd"
        const val PROGRESS_CHANNEL_NAME = "com.privatelm/nightmare_sd/progress"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var progressSink: EventChannel.EventSink? = null

    init {
        MethodChannel(messenger, CHANNEL_NAME).setMethodCallHandler(this)
        EventChannel(messenger, PROGRESS_CHANNEL_NAME).setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    progressSink = events
                }

                override fun onCancel(arguments: Any?) {
                    progressSink = null
                }
            }
        )
    }

    private fun emitProgress(payload: Map<String, Any?>) {
        mainHandler.post {
            progressSink?.success(payload)
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "probeDevice" -> {
                val measureHardware = call.argument<Boolean>("measure") ?: false
                scope.launch {
                    val caps = if (measureHardware) {
                        DeviceProbe.measure(context) ?: DeviceProbe.caps(context)
                    } else {
                        DeviceProbe.caps(context)
                    }
                    val runtimeDir = BackendProcess.runtimeDir(context)
                    val needed = DeviceProbe.runtimeLibs(QnnPack.FILES.keys.toList(), context)
                    val missingBytes = QnnPack.missingBytes(context, runtimeDir, needed)
                    val exeExists = File(
                        context.applicationInfo.nativeLibraryDir,
                        BackendProcess.EXECUTABLE,
                    ).exists()

                    val payload = caps.toMap().toMutableMap().apply {
                        put("executablePresent", exeExists)
                        put("runtimeDir", runtimeDir.absolutePath)
                        put("missingQnnBytes", missingBytes)
                        put("supportsDitNpu", caps.supportsArch(ModelCatalog.DIT_V73_MIN_ARCH))
                        put("modelSearchRoots", ModelCatalog.modelSearchRoots(context).map { it.absolutePath })
                    }
                    mainHandler.post { result.success(payload) }
                }
            }

            "prepareQnnRuntime" -> {
                scope.launch {
                    runCatching {
                        BackendProcess.prepareRuntime(context) { done, total, label ->
                            emitProgress(
                                mapOf(
                                    "phase" to "runtime",
                                    "doneBytes" to done,
                                    "totalBytes" to total,
                                    "status" to label,
                                )
                            )
                        }
                    }.onSuccess { dir ->
                        val files = dir.listFiles().orEmpty().map { it.name }.sorted()
                        mainHandler.post {
                            result.success(
                                mapOf(
                                    "runtimeDir" to dir.absolutePath,
                                    "files" to files,
                                )
                            )
                        }
                    }.onFailure { err ->
                        mainHandler.post {
                            result.error("QNN_RUNTIME_ERROR", err.message ?: err.toString(), null)
                        }
                    }
                }
            }

            "listModels" -> {
                scope.launch {
                    val models = ModelCatalog.discoverInstalledModels(context).map { it.toMap() }
                    mainHandler.post {
                        result.success(
                            mapOf(
                                "models" to models,
                                "searchRoots" to ModelCatalog.modelSearchRoots(context).map { it.absolutePath },
                            )
                        )
                    }
                }
            }

            "registerModelFolder" -> {
                val dirPath = call.argument<String>("dirPath")?.trim().orEmpty()
                if (dirPath.isEmpty()) {
                    result.error("INVALID_DIR", "dirPath is required.", null)
                    return
                }
                scope.launch {
                    ModelCatalog.registerFolder(context, File(dirPath))
                        .onSuccess { entry ->
                            val models = ModelCatalog.discoverInstalledModels(context).map { it.toMap() }
                            mainHandler.post {
                                result.success(
                                    mapOf(
                                        "model" to entry.toMap(),
                                        "models" to models,
                                    )
                                )
                            }
                        }
                        .onFailure { err ->
                            mainHandler.post {
                                result.error("REGISTER_FAILED", err.message ?: err.toString(), null)
                            }
                        }
                }
            }

            "importModelZip" -> {
                val zipPath = call.argument<String>("zipPath")?.trim().orEmpty()
                val modelName = call.argument<String>("modelName")?.trim()?.ifEmpty { null }
                if (zipPath.isEmpty()) {
                    result.error("INVALID_ZIP", "zipPath is required.", null)
                    return
                }
                scope.launch {
                    ModelCatalog.importZipArchive(context, File(zipPath), desiredName = modelName) { bytes, entryName ->
                        val mb = bytes / (1024 * 1024)
                        emitProgress(
                            mapOf(
                                "phase" to "import",
                                "extractedBytes" to bytes,
                                "status" to "Extracting $entryName (${mb} MB)",
                            )
                        )
                    }.onSuccess { entry ->
                        val models = ModelCatalog.discoverInstalledModels(context).map { it.toMap() }
                        mainHandler.post {
                            result.success(
                                mapOf(
                                    "model" to entry.toMap(),
                                    "models" to models,
                                )
                            )
                        }
                    }.onFailure { err ->
                        mainHandler.post {
                            result.error("IMPORT_ZIP_FAILED", err.message ?: err.toString(), null)
                        }
                    }
                }
            }

            "generateImage" -> {
                val prompt = call.argument<String>("prompt")?.trim().orEmpty()
                if (prompt.isEmpty()) {
                    result.error("INVALID_PROMPT", "Prompt cannot be empty.", null)
                    return
                }
                val negative = call.argument<String>("negativePrompt") ?: ""
                val requestedModelPath = call.argument<String>("modelDir")?.trim()
                val requestedModelId = call.argument<String>("modelId")?.trim()
                val stepsArg = call.argument<Int>("steps")
                val cfgArg = call.argument<Double>("cfg")
                val seedArg = call.argument<Int>("seed") ?: Random.nextInt(1, Int.MAX_VALUE)
                val widthArg = call.argument<Int>("width")
                val heightArg = call.argument<Int>("height")
                val scheduler = call.argument<String>("scheduler")

                scope.launch {
                    val discovered = ModelCatalog.discoverInstalledModels(context)
                    val entry = when {
                        !requestedModelPath.isNullOrBlank() -> {
                            val dir = File(requestedModelPath)
                            val matched = discovered.firstOrNull { it.path == dir.absolutePath }
                            matched ?: run {
                                val type = ModelCatalog.inferBackendType(dir)
                                    ?: ModelCatalog.SD15_NPU
                                val isDit = ModelCatalog.isDitType(type)
                                val isSdxl = type == ModelCatalog.SDXL_NPU || type == ModelCatalog.SDXL_MNN
                                ModelCatalog.ModelEntry(
                                    id = dir.name,
                                    label = dir.name,
                                    path = dir.absolutePath,
                                    backendType = type,
                                    isDit = isDit,
                                    isLowRamDefault = isSdxl || isDit,
                                    defaultWidth = if (isSdxl || isDit) 1024 else 512,
                                    defaultHeight = if (isSdxl || isDit) 1024 else 512,
                                    defaultSteps = if (isDit) 8 else 20,
                                    defaultCfg = if (isDit) 1.0 else 7.0,
                                    hasVPrecMarker = File(dir, "v_prediction").isFile,
                                )
                            }
                        }
                        !requestedModelId.isNullOrBlank() ->
                            discovered.firstOrNull { it.id == requestedModelId }
                        else -> discovered.firstOrNull()
                    }

                    if (entry == null) {
                        val roots = ModelCatalog.modelSearchRoots(context).joinToString(", ") { it.absolutePath }
                        mainHandler.post {
                            result.error(
                                "NO_SD_MODEL",
                                "No Nightmare NPU Stable Diffusion model directory found. Checked: $roots",
                                null,
                            )
                        }
                        return@launch
                    }

                    val width = widthArg ?: entry.defaultWidth
                    val height = heightArg ?: entry.defaultHeight
                    val steps = stepsArg ?: entry.defaultSteps
                    val cfg = cfgArg ?: entry.defaultCfg

                    val res = BackendProcess.generateImage(
                        context = context,
                        entry = entry,
                        prompt = prompt,
                        negativePrompt = negative,
                        steps = steps,
                        cfg = cfg,
                        seed = seedArg,
                        width = width,
                        height = height,
                        scheduler = scheduler,
                    ) { step, total, status ->
                        emitProgress(
                            mapOf(
                                "phase" to "generate",
                                "step" to step,
                                "totalSteps" to total,
                                "status" to status,
                            )
                        )
                    }

                    res.onSuccess { out ->
                        val b64 = Base64.encodeToString(out.pngBytes, Base64.NO_WRAP)
                        mainHandler.post {
                            result.success(
                                mapOf(
                                    "imagePath" to out.imagePath,
                                    "imageBase64" to b64,
                                    "width" to out.width,
                                    "height" to out.height,
                                    "durationMs" to out.durationMs,
                                    "backendType" to out.backendType,
                                    "modelId" to entry.id,
                                )
                            )
                        }
                    }.onFailure { err ->
                        mainHandler.post {
                            result.error("GENERATION_FAILED", err.message ?: err.toString(), null)
                        }
                    }
                }
            }

            "stopGeneration" -> {
                result.success(BackendProcess.abortGeneration())
            }

            "stopBackend" -> {
                scope.launch {
                    BackendProcess.stop()
                    mainHandler.post { result.success(true) }
                }
            }

            else -> result.notImplemented()
        }
    }
}
