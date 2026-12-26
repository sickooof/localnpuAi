package com.orailnoor.privatelm.npu

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Ported from Nightmare Mobile (`BackendProcess.kt` + `Backend.kt`):
 * Manages lifecycle of `libstable_diffusion_core.so` (Hexagon NPU SD / DiT server),
 * QAIRT 2.51 runtime extraction (`qnnruntime` + `ditlibs`), and SSE `/generate?stream=1`
 * requests over abstract Unix socket `nightmare-backend`.
 */
object BackendProcess {

    private const val TAG = "NightmareBackend"
    const val EXECUTABLE = "libstable_diffusion_core.so"
    private const val DIT_ASSETS = "ditlibs"
    private const val RUNTIME_DIR = "qnnruntime"
    private const val SOCKET_NAME = "nightmare-backend"
    const val PORT = 8189
    private const val TOKEN_ENV = "NM_BACKEND_TOKEN"
    private const val TOKEN_HEADER = "X-Nightmare-Token"
    private const val BASE = "http://127.0.0.1:$PORT"

    data class ContextKey(
        val type: String,
        val modelPath: String,
        val width: Int,
        val height: Int,
    )

    data class GeneratedResult(
        val pngBytes: ByteArray,
        val imagePath: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val backendType: String,
    )

    private val launchLock = ReentrantLock()
    private val output = ArrayDeque<String>(400)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var launchedKey: ContextKey? = null

    @Volatile
    private var token: String? = null

    @Volatile
    private var inFlight: HttpURLConnection? = null

    @Volatile
    private var runtimeUnpacked: File? = null

    @Volatile
    private var runtimeArch: Int? = null

    val isRunning: Boolean
        get() = process?.let { runCatching { it.exitValue(); false }.getOrDefault(true) } == true

    fun runtimeDir(context: Context): File = File(context.filesDir, RUNTIME_DIR)

    @Synchronized
    fun prepareRuntime(
        context: Context,
        onProgress: (done: Long, total: Long, label: String) -> Unit = { _, _, _ -> },
    ): File {
        val arch = DeviceProbe.caps(context).arch
        if (runtimeArch == arch) runtimeUnpacked?.let { if (it.isDirectory) return it }

        val dir = runtimeDir(context).apply { mkdirs() }
        val names = DeviceProbe.runtimeLibs(QnnPack.FILES.keys.toList(), context)
        val archRegex = Regex("""libQnnHtpV\d{2}(Skel|Stub)?\.so""")
        dir.listFiles().orEmpty()
            .filter { f -> archRegex.matches(f.name) && f.name !in names }
            .forEach { it.delete() }

        QnnPack.ensure(context, dir, names, onProgress)

        // Extract Hexagon DiT skels from assets/ditlibs/
        for (name in context.assets.list(DIT_ASSETS).orEmpty()) {
            val dst = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            context.assets.open("$DIT_ASSETS/$name").use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            tmp.setReadable(true, false)
            tmp.setExecutable(true, false)
            check(tmp.renameTo(dst)) { "Cannot replace ${dst.absolutePath}" }
        }

        runtimeUnpacked = dir
        runtimeArch = arch
        Log.i(TAG, "Prepared QNN runtime (${names.size} libs) at ${dir.absolutePath}")
        return dir
    }

    private fun newToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun say(line: String) {
        synchronized(output) {
            if (output.size >= 400) output.removeLast()
            output.addFirst(line)
        }
        Log.d(TAG, line)
    }

    fun recentLogs(maxLines: Int = 40): List<String> = synchronized(output) {
        output.take(maxLines)
    }

    private fun openConnection(path: String): HttpURLConnection =
        UnixHttpConnection(URL("$BASE$path"), SOCKET_NAME).apply {
            token?.let { setRequestProperty(TOKEN_HEADER, it) }
        }

    suspend fun ensureStarted(
        context: Context,
        entry: ModelCatalog.ModelEntry,
        width: Int,
        height: Int,
        onRuntimeProgress: (done: Long, total: Long, label: String) -> Unit = { _, _, _ -> },
    ): Result<ContextKey> = withContext(Dispatchers.IO) {
        val want = ContextKey(entry.backendType, entry.path, width, height)
        if (isRunning && launchedKey == want) {
            if (probeHealth()) return@withContext Result.success(want)
        }

        stop()

        val startErr = launchLock.withLock {
            try {
                val nativeDir = context.applicationInfo.nativeLibraryDir
                val exe = File(nativeDir, EXECUTABLE)
                if (!exe.exists()) {
                    return@withLock "Nightmare SD native binary missing from $nativeDir"
                }
                val modelDir = File(entry.path)
                if (!modelDir.isDirectory) {
                    return@withLock "Model directory not found: ${entry.path}"
                }

                val runtime = prepareRuntime(context, onRuntimeProgress)
                val caps = DeviceProbe.caps(context)
                val isDit = entry.isDit
                val patch = ModelCatalog.findPatchFile(modelDir, width, height)

                val cmd = buildList {
                    add(exe.absolutePath)
                    add("--type"); add(entry.backendType)
                    add("--model_dir"); add(modelDir.absolutePath)
                    if (entry.hasVPrecMarker) add("--use_v_pred")
                    add("--lib_dir"); add(runtime.absolutePath)
                    add("--port"); add(PORT.toString())
                    add("--unix_socket"); add(SOCKET_NAME)
                    if (entry.isLowRamDefault) add("--lowram")
                    if (isDit && caps.known && caps.arch < ModelCatalog.DIT_MIN_ARCH) {
                        add("--dit_params_backend"); add("all=disk")
                    }
                    if (patch != null) {
                        add("--patch"); add(patch.absolutePath)
                    }
                }

                val env = buildMap {
                    put(
                        "LD_LIBRARY_PATH",
                        listOf(
                            runtime.absolutePath,
                            "/system/lib64",
                            "/vendor/lib64",
                            "/vendor/lib64/egl",
                        ).joinToString(":"),
                    )
                    put("DSP_LIBRARY_PATH", runtime.absolutePath)
                    put(
                        "ADSP_LIBRARY_PATH",
                        "${runtime.absolutePath};/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp",
                    )
                    if (isDit) {
                        if (caps.ditNoHmx) {
                            put("GGML_HEXAGON_NHMX", "0")
                            put("NM_DIT_BACKEND", "cpu_vae")
                        }
                        if (caps.known && caps.arch < ModelCatalog.DIT_V73_MIN_ARCH) {
                            put("NM_DIT_BACKEND", "cpu_all")
                        } else if (caps.known && caps.arch == 73 && entry.backendType == ModelCatalog.QWEN21) {
                            put("NM_DIT_BACKEND", "cpu_vae")
                        }
                        if (caps.known && caps.arch < ModelCatalog.DIT_MIN_ARCH) {
                            put("DIT_MAX_VRAM", "3.0")
                        }
                    }
                }

                val launchToken = newToken()
                token = launchToken
                synchronized(output) { output.clear() }
                say("exec: ${cmd.joinToString(" ")}")

                val p = ProcessBuilder(cmd).apply {
                    directory(File(nativeDir))
                    redirectErrorStream(true)
                    environment().putAll(env)
                    environment()[TOKEN_ENV] = launchToken
                }.start()

                process = p
                launchedKey = want
                monitorProcess(p)
                null
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to launch backend", e)
                "${e.javaClass.simpleName}: ${e.message}"
            }
        }

        if (startErr != null) {
            return@withContext Result.failure(IllegalStateException(startErr))
        }

        // Poll /health for up to 45 seconds until backend is ready
        val deadline = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < deadline) {
            if (!isRunning) {
                val reason = recentLogs(8).asReversed().joinToString(" | ")
                return@withContext Result.failure(
                    IllegalStateException("Backend exited early: $reason")
                )
            }
            if (probeHealth()) {
                return@withContext Result.success(want)
            }
            delay(250)
        }
        stop()
        Result.failure(IllegalStateException("Nightmare backend /health timed out after 45s"))
    }

    private fun probeHealth(): Boolean = runCatching {
        val conn = openConnection("/health").apply {
            requestMethod = "GET"
            connectTimeout = 4_000
            readTimeout = 4_000
        }
        try {
            conn.responseCode == 200
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun monitorProcess(p: Process) {
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { say(it) }
            } catch (_: Exception) {
            }
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            say("[exited $code]")
            synchronized(this@BackendProcess) {
                if (process === p) {
                    process = null
                    launchedKey = null
                }
            }
        }.apply {
            isDaemon = true
            name = "nightmare-backend-monitor"
        }.start()
    }

    suspend fun generateImage(
        context: Context,
        entry: ModelCatalog.ModelEntry,
        prompt: String,
        negativePrompt: String,
        steps: Int,
        cfg: Double,
        seed: Int,
        width: Int,
        height: Int,
        scheduler: String? = null,
        onProgress: (step: Int, totalSteps: Int, status: String) -> Unit = { _, _, _ -> },
    ): Result<GeneratedResult> = withContext(Dispatchers.IO) {
        val started = ensureStarted(context, entry, width, height) { done, total, label ->
            val pct = if (total > 0) ((done * 100) / total).toInt() else 0
            onProgress(0, steps, "$label ($pct%)")
        }
        if (started.isFailure) {
            return@withContext Result.failure(started.exceptionOrNull()!!)
        }

        val body = JSONObject().apply {
            put("prompt", prompt)
            put("negative_prompt", negativePrompt)
            put("steps", steps)
            put("cfg", cfg)
            put("seed", seed)
            put("width", width)
            put("height", height)
            put("output_format", "png")
            if (!scheduler.isNullOrBlank()) put("scheduler", scheduler)
        }.toString()

        val conn = openConnection("/generate?stream=1").apply {
            requestMethod = "POST"
            connectTimeout = 6_000
            readTimeout = 600_000
            doOutput = true
            doInput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Accept-Encoding", "identity")
        }
        inFlight = conn

        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code >= 400) {
                val err = conn.errorStream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                return@withContext Result.failure(IllegalStateException("HTTP $code: $err"))
            }

            var completeJson: JSONObject? = null
            var streamErr: String? = null
            val data = StringBuilder()

            fun handleFrame(payload: String) {
                val j = runCatching { JSONObject(payload) }.getOrNull() ?: return
                when (j.optString("type")) {
                    "progress" -> {
                        val s = j.optInt("step", 0)
                        val t = j.optInt("total_steps", steps)
                        onProgress(s, t, if (s >= t && t > 0) "VAE decoding..." else "Step $s/$t")
                    }
                    "complete" -> completeJson = j
                    "error" -> streamErr = j.optString("message", "Unknown backend error")
                }
            }

            conn.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) {
                                handleFrame(data.toString())
                                data.setLength(0)
                            }
                        }
                        line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                    }
                }
                if (data.isNotEmpty()) {
                    handleFrame(data.toString())
                }
            }

            streamErr?.let {
                return@withContext Result.failure(IllegalStateException(it))
            }
            val complete = completeJson
                ?: return@withContext Result.failure(IllegalStateException("Stream ended without complete event"))

            val b64 = complete.optString("image", "")
            if (b64.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Complete event contained no image"))
            }
            val png = Base64.decode(b64, Base64.DEFAULT)
            val outDir = File(context.filesDir, "generated_images").apply { mkdirs() }
            val outFile = File(outDir, "nm_${System.currentTimeMillis()}.png")
            outFile.writeBytes(png)

            val durationMs = complete.optLong("generation_time_ms", 0L)
            Result.success(
                GeneratedResult(
                    pngBytes = png,
                    imagePath = outFile.absolutePath,
                    durationMs = durationMs,
                    width = width,
                    height = height,
                    backendType = entry.backendType,
                )
            )
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            if (inFlight === conn) inFlight = null
            conn.disconnect()
        }
    }

    fun abortGeneration(): Boolean {
        val c = inFlight ?: return false
        runCatching { c.disconnect() }
        inFlight = null
        return true
    }

    fun stop() = launchLock.withLock {
        abortGeneration()
        val p = synchronized(this) {
            val prev = process
            process = null
            launchedKey = null
            prev
        }
        p?.let {
            it.destroy()
            if (!it.waitFor(3, TimeUnit.SECONDS)) {
                it.destroyForcibly()
                it.waitFor(2, TimeUnit.SECONDS)
            }
        }
    }
}
