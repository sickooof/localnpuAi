package com.orailnoor.privatelm.npu

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Ported from Nightmare Mobile (`DeviceProbe.kt`): resolves Snapdragon Hexagon HTP
 * architecture & VTCM capabilities via static chip tables and hardware probing
 * (`libstable_diffusion_core.so --device_info`).
 */
object DeviceProbe {

    private const val TAG = "DeviceProbe"
    private const val PREFS_NAME = "nightmare_device_probe"
    private const val MEASURED_KEY = "measured_caps"
    private const val PROBE_TIMEOUT_S = 20L

    const val FLOOR_ARCH = 68
    const val FLOOR_VTCM_MB = 2

    val STAGED_ARCHES = listOf(68, 69, 73, 75, 79, 81)
    val PACK_ARCHES: Set<Int> get() = QnnPack.ARCHES
    private val ARCH_TOKEN = Regex("V\\d{2}")

    internal val SOC_TO_ARCH = mapOf(
        "SM8350" to 68,                     // 888 / 888+
        "SM8450" to 69, "SM8475" to 69,     // 8 Gen 1 / 8+ Gen 1
        "SM8550" to 73, "SM8550P" to 73,    // 8 Gen 2
        "QCS8550" to 73, "QCM8550" to 73,
        "SM8650" to 75, "SM8650P" to 75,    // 8 Gen 3
        "SM8750" to 79, "SM8750P" to 79,    // 8 Elite
        "SM8850" to 81, "SM8850P" to 81,    // 8 Elite Gen 5
        "SM8845" to 81,                     // 8 Gen 5
        "SM8975" to 85,                     // 8 Elite Gen 6
        "SM8735" to 73,                     // 8s Gen 4
        "SM8635" to 73,                     // 8s Gen 3
        "SM7675" to 73,                     // 7+ Gen 3
    )

    private val SOC_HAS_8MB_VTCM = setOf(
        "SM8450", "SM8475",
        "SM8550", "SM8550P", "QCS8550", "QCM8550",
        "SM8650", "SM8650P",
        "SM8750", "SM8750P",
        "SM8850", "SM8850P",
        "SM8735", "SM8845",
    )

    private val SOC_HAS_4MB_VTCM = setOf("SM8635")

    val DIT_NO_HMX_SOCS = mapOf(
        "SM8735" to "8s Gen 4",
        "SM8635" to "8s Gen 3",
        "SM8450" to "8 Gen 1",
        "SM8475" to "8+ Gen 1",
        "SM7475" to "7+ Gen 2",
    )

    val NO_FP16_SOCS = mapOf(
        "SM8735" to "8s Gen 4",
        "SM8635" to "8s Gen 3",
    )

    data class Caps(
        val arch: Int,
        val vtcmMb: Int,
        val measured: Boolean,
        val soc: String,
        val ramBytes: Long = 0L,
        val qualcomm: Boolean = true,
    ) {
        val noNpuFp16: Boolean get() = soc.uppercase() in NO_FP16_SOCS
        val staged: Boolean get() = arch in STAGED_ARCHES || arch in PACK_ARCHES
        val ditNoHmx: Boolean
            get() = soc.uppercase() in DIT_NO_HMX_SOCS ||
                (qualcomm && arch in 69 until 73 && (measured || soc.uppercase() in SOC_TO_ARCH))
        val known: Boolean
            get() = measured || arch != FLOOR_ARCH || !qualcomm || soc.uppercase() in SOC_TO_ARCH

        fun supportsArch(min: Int): Boolean = qualcomm && staged && arch >= min

        fun toMap(): Map<String, Any?> = mapOf(
            "soc" to soc,
            "arch" to arch,
            "vtcmMb" to vtcmMb,
            "measured" to measured,
            "qualcomm" to qualcomm,
            "ramBytes" to ramBytes,
            "staged" to staged,
            "ditNoHmx" to ditNoHmx,
            "noNpuFp16" to noNpuFp16,
            "known" to known,
        )
    }

    @Volatile
    private var measured: Caps? = null

    fun soc(): String = (Build.SOC_MODEL ?: "").uppercase()

    fun totalRamBytes(): Long = runCatching {
        File("/proc/meminfo").useLines { lines ->
            val kb = lines.firstOrNull { it.startsWith("MemTotal:") }
                ?.replace(Regex("[^0-9]"), "")
                ?.toLongOrNull() ?: 0L
            kb * 1024L
        }
    }.getOrDefault(0L)

    fun qualcommVendor(manufacturer: String = Build.SOC_MANUFACTURER ?: "", soc: String = soc()): Boolean {
        val m = manufacturer.uppercase()
        if (m.contains("QTI") || m.contains("QUALCOMM")) return true
        if (m.contains("MEDIATEK") || m.contains("MTK") || m.contains("SAMSUNG") || m.contains("GOOGLE")) return false
        val s = soc.uppercase()
        if (s.startsWith("SM") || s.startsWith("QCS") || s.startsWith("QCM") || s.startsWith("SDM")) return true
        if (s.startsWith("MT") || s.startsWith("EXYNOS") || s.startsWith("GS") || s.contains("TENSOR")) return false
        return true
    }

    internal fun archFromPartNumber(soc: String): Int? {
        val num = Regex("""(?:SM|QCS|QCM)(\d{4})""").find(soc.uppercase())
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return when {
            num >= 8950 -> 85
            num >= 8850 -> 81
            num >= 8750 -> 79
            num >= 8650 -> 75
            num >= 8550 -> 73
            num >= 8450 -> 69
            else -> 68
        }
    }

    fun loadSaved(context: Context) {
        if (measured != null) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(MEASURED_KEY, null) ?: return
        val parts = raw.split("|")
        if (parts.size == 3 && parts[0] == soc()) {
            val arch = parts[1].toIntOrNull() ?: return
            val vtcm = parts[2].toIntOrNull() ?: return
            measured = Caps(
                arch = arch,
                vtcmMb = vtcm,
                measured = true,
                soc = soc(),
                ramBytes = totalRamBytes(),
                qualcomm = qualcommVendor(),
            )
        }
    }

    fun caps(context: Context? = null): Caps {
        context?.let { loadSaved(it) }
        measured?.let { return it }
        val s = soc()
        val qc = qualcommVendor(soc = s)
        val ram = totalRamBytes()
        if (!qc) return Caps(FLOOR_ARCH, FLOOR_VTCM_MB, false, s, ram, qualcomm = false)
        val arch = SOC_TO_ARCH[s] ?: archFromPartNumber(s) ?: FLOOR_ARCH
        val vtcm = when {
            s in SOC_HAS_8MB_VTCM -> 8
            s in SOC_HAS_4MB_VTCM -> 4
            arch >= 75 -> 8
            else -> FLOOR_VTCM_MB
        }
        return Caps(arch = arch, vtcmMb = vtcm, measured = false, soc = s, ramBytes = ram, qualcomm = true)
    }

    fun runtimeLibs(all: List<String>, context: Context? = null): List<String> {
        val c = caps(context)
        val arch = SOC_TO_ARCH[c.soc] ?: measured?.arch ?: archFromPartNumber(c.soc)?.takeIf { it in PACK_ARCHES }
            ?: return all
        val token = "V$arch"
        return all.filter { n -> !ARCH_TOKEN.containsMatchIn(n) || n.contains(token) }
    }

    suspend fun measure(context: Context): Caps? = withContext(Dispatchers.IO) {
        try {
            val exe = File(context.applicationInfo.nativeLibraryDir, BackendProcess.EXECUTABLE)
            if (!exe.exists()) {
                Log.w(TAG, "Cannot probe NPU: missing ${exe.absolutePath}")
                return@withContext null
            }
            val runtime = BackendProcess.prepareRuntime(context)
            val p = ProcessBuilder(
                exe.absolutePath, "--device_info", "--lib_dir", runtime.absolutePath,
            ).apply {
                redirectErrorStream(true)
                environment()["LD_LIBRARY_PATH"] = listOf(
                    runtime.absolutePath, "/system/lib64", "/vendor/lib64",
                ).joinToString(":")
                environment()["DSP_LIBRARY_PATH"] = runtime.absolutePath
            }.start()

            val watchdog = Thread {
                try {
                    if (!p.waitFor(PROBE_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)) {
                        Log.w(TAG, "device_info timed out; killing process")
                        p.destroyForcibly()
                    }
                } catch (_: InterruptedException) {
                }
            }.apply { isDaemon = true; name = "privatelm-device-probe-watchdog"; start() }

            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            watchdog.interrupt()

            val line = out.lineSequence().firstOrNull { it.trimStart().startsWith("{") && "devices" in it }
                ?: run {
                    Log.w(TAG, "No device_info json in probe output: ${out.take(300)}")
                    return@withContext null
                }
            val d = JSONObject(line).optJSONArray("devices")?.optJSONObject(0) ?: return@withContext null
            val probed = Caps(
                arch = d.optInt("arch", FLOOR_ARCH),
                vtcmMb = d.optInt("vtcm_mb", FLOOR_VTCM_MB),
                measured = true,
                soc = soc(),
                ramBytes = totalRamBytes(),
                qualcomm = true,
            )
            measured = probed
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(MEASURED_KEY, "${probed.soc}|${probed.arch}|${probed.vtcmMb}")
                .apply()
            Log.i(TAG, "Probed NPU caps: $probed")
            probed
        } catch (e: Throwable) {
            Log.w(TAG, "Device probe failed", e)
            null
        }
    }
}
