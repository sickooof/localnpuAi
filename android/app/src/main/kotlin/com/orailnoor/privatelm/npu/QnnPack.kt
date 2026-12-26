package com.orailnoor.privatelm.npu

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Ported from Nightmare Mobile (`QnnPack.kt`) with nativeLibraryDir deduplication:
 * Reuses `libQnnHtp.so` / `libQnnSystem.so` and companion QAIRT 2.51 libs already
 * packaged in `geniex-android-aar` (`applicationInfo.nativeLibraryDir`) when SHA-256
 * matches, and fetches only the missing per-arch trio (e.g. V73 Skel/Stub for SM8635).
 */
object QnnPack {

    private const val TAG = "QnnPack"
    val ARCHES = setOf(85)
    const val LABEL = "The NPU runtime for this phone (QAIRT 2.51)"
    private const val BASE = "https://huggingface.co/AbrahamPJ/nightmare-qnn-251/resolve/main/"

    val FILES: Map<String, Pair<Long, String>> = mapOf(
        "libQnnHtp.so" to (4_158_224L to "06bd420b3e8f19a6ab0e8181d1aac37d7fccd55b5958a102458b4125bbd7373f"),
        "libQnnSystem.so" to (4_125_232L to "199371bf2d3e61188bdfd19fbc6c34273d53ba11794444d85ef60e482807ce54"),
        "libQnnHtpV68.so" to (13_440_964L to "205e017b69fa23f2cd9d645cffd3f5dffa9f7a32e618a97794126074b0a7768a"),
        "libQnnHtpV68Skel.so" to (12_984_164L to "3f71eb57ce13a23d9dd92c6732782203ebb50245d2411812b06000008a2e1c21"),
        "libQnnHtpV68Stub.so" to (795_168L to "42f836611337e4de12122724e4243b5dae7ad1227d89f68bf0ee350d5158d5c0"),
        "libQnnHtpV69.so" to (13_480_132L to "cda3ef7c14f74ff043225a50ff7586b8d453660ac566e5fd5b399b4b5f925e0d"),
        "libQnnHtpV69Skel.so" to (13_027_556L to "b2f2fff2e6950d7ce71849c7c99e8b9ba6c16efdb84e63fa1fbd0c1a8efe9e91"),
        "libQnnHtpV69Stub.so" to (795_168L to "81192853575e692455c7639b47060aee6414ab7ef9fdbb5f8ae86bbdb357d9da"),
        "libQnnHtpV73.so" to (13_448_444L to "f81c233cb0e4fca6d5fac4da33c802c4f9741c794fdb036eef60eac2de99b1be"),
        "libQnnHtpV73Skel.so" to (13_018_320L to "4b53a5499d70459814079722dc4b57ba0bd23b915d50b89cdee99266a0624a28"),
        "libQnnHtpV73Stub.so" to (802_632L to "0f0a5cb8410d3dd699ff3b0155b213d6012e354a437b39f43c37c80d17a4bde2"),
        "libQnnHtpV75.so" to (13_432_060L to "2bc4353d10e0e856525dffb31e3dffb451fc81fe26b2d15523620276709b90ab"),
        "libQnnHtpV75Skel.so" to (12_997_844L to "58ff15eafba5963adb8ace60f79c17be8ff8a75011b3c613419d1d9e07fcc188"),
        "libQnnHtpV75Stub.so" to (802_632L to "b001da8f6aae9fa65066eda6ec4433616d59a2079428c6678e07315b4e4b4a33"),
        "libQnnHtpV79.so" to (13_652_088L to "d0780ea697d27ac716fe2d3332ec80fa89f79d299b26d3c4fb7b3ee78eedc7a4"),
        "libQnnHtpV79Skel.so" to (13_215_784L to "a90f3493f6f5c38672eca8d1bf61d645e7c5b2838db3fc89e62638187110f3d1"),
        "libQnnHtpV79Stub.so" to (802_632L to "bb7deaf56f7a507bffd2b125e1064cdcb8d82dfefeb03678f2f140c6992fa05f"),
        "libQnnHtpV81.so" to (14_630_488L to "5f521f597f749d230c09bd4e3599520eeabea0078964557cd06fffb5ffc226e7"),
        "libQnnHtpV81Skel.so" to (14_198_532L to "e1eeb53f7fe1699fbe842ea2bb495a310ae7ac638c33e1ae42077d48a1ff0764"),
        "libQnnHtpV81Stub.so" to (827_056L to "d26d6ba50964d0fcaead5a518b34360feb728e09bb0742dfc54c65eeb56f20c8"),
        "libQnnHtpV85.so" to (14_454_868L to "3e76ca9bbbe5b33adce4939c75b74c5308af034fa152dca06becbbe611f96291"),
        "libQnnHtpV85Skel.so" to (14_049_836L to "dcc6be053edf17763fbfa0200214212edf5bae96550d2c5c1667d551d0e2da6b"),
        "libQnnHtpV85Stub.so" to (875_568L to "96d3a1a72233271d0a822aca81bb51e68a7dc2ec6ff69d7e3911a117ac29c40e"),
    )

    fun missingBytes(context: Context, dir: File, names: Collection<String>): Long {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        return names.sumOf { n ->
            val v = FILES[n] ?: return@sumOf 0L
            val dst = File(dir, n)
            val packaged = File(nativeDir, n)
            if (dst.length() == v.first || packaged.length() == v.first) 0L else v.first
        }
    }

    /**
     * Symlinks (or copies) companion QNN libraries shipped in `nativeLibraryDir` (from GenieX AAR)
     * into `qnnruntime` so a single `setQairtRuntimePath(runtimeDir)` exposes both the
     * bundled QAIRT libraries (`libQnnHtpPrepare.so`, etc.) and any V73 Skel/Stub trio.
     */
    fun seedQnnFromNativeDir(context: Context, dir: File) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        if (!nativeDir.isDirectory) return
        val companion = nativeDir.listFiles().orEmpty().filter { f ->
            f.isFile && (
                f.name.startsWith("libQnn") ||
                    f.name == "libPlatformValidatorShared.so" ||
                    f.name == "libcalculator.so" ||
                    f.name == "libCalculator_skel.so" ||
                    f.name.startsWith("libhta_hexagon_runtime")
                )
        }
        val archToken = Regex("""V\d{2}""")
        val neededNames = DeviceProbe.runtimeLibs(FILES.keys.toList(), context).toSet()
        for (src in companion) {
            if (archToken.containsMatchIn(src.name) && src.name !in neededNames) continue
            val dst = File(dir, src.name)
            if (dst.exists() && dst.length() == src.length()) continue
            runCatching {
                if (dst.exists()) dst.delete()
                Os.symlink(src.absolutePath, dst.absolutePath)
                Log.d(TAG, "Linked ${src.name} from nativeLibraryDir into runtime dir")
            }.onFailure {
                runCatching {
                    val tmp = File(dir, "${src.name}.part")
                    src.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    tmp.setReadable(true, false)
                    tmp.setExecutable(true, false)
                    tmp.renameTo(dst)
                }
            }
        }
    }

    fun ensure(
        context: Context,
        dir: File,
        names: Collection<String>,
        onProgress: (done: Long, total: Long, label: String) -> Unit = { _, _, _ -> },
    ) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val total = missingBytes(context, dir, names)
        var before = 0L

        for (name in names) {
            val v = FILES[name] ?: continue
            val dst = File(dir, name)
            if (dst.length() == v.first) continue

            // Reuse exact QAIRT 2.51 library already bundled in nativeLibraryDir (from GenieX AAR)
            val packaged = File(nativeDir, name)
            if (packaged.isFile && packaged.length() == v.first && sha256(packaged) == v.second) {
                runCatching {
                    if (dst.exists()) dst.delete()
                    Os.symlink(packaged.absolutePath, dst.absolutePath)
                }.onFailure {
                    val tmp = File(dir, "$name.part")
                    packaged.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    tmp.setReadable(true, false)
                    tmp.setExecutable(true, false)
                    tmp.renameTo(dst)
                }
                Log.i(TAG, "Reused packaged $name (${v.first} bytes) from nativeLibraryDir")
                continue
            }

            val part = File(dir, "$name.part")
            try {
                downloadFile("$BASE$name", part, v.first) { doneBytes ->
                    onProgress(before + doneBytes, total, "Downloading $name")
                }
            } catch (e: IOException) {
                part.delete()
                throw IOException(
                    "$LABEL could not be downloaded: ${e.message ?: e.javaClass.simpleName}",
                    e,
                )
            }
            val got = sha256(part)
            if (got != v.second) {
                part.delete()
                throw IOException("$LABEL: $name sha256 mismatch ($got != ${v.second})")
            }
            part.setReadable(true, false)
            part.setExecutable(true, false)
            if (!part.renameTo(dst)) throw IOException("$LABEL: cannot rename $dst")
            before += v.first
            Log.i(TAG, "Fetched $name (${v.first} bytes)")
        }
        seedQnnFromNativeDir(context, dir)
    }

    private fun downloadFile(
        urlStr: String,
        dest: File,
        expectedBytes: Long,
        onProgress: (Long) -> Unit,
    ) {
        var currentUrl = urlStr
        var conn: HttpURLConnection? = null
        try {
            for (redirect in 0 until 5) {
                val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 60_000
                }
                val code = c.responseCode
                if (code in 301..308) {
                    val next = c.getHeaderField("Location") ?: break
                    c.disconnect()
                    currentUrl = next
                    continue
                }
                conn = c
                break
            }
            val active = conn ?: throw IOException("Too many redirects for $urlStr")
            val code = active.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code downloading $urlStr")
            }
            active.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                        onProgress(copied)
                    }
                    if (expectedBytes > 0 && copied != expectedBytes) {
                        throw IOException("Incomplete download: $copied / $expectedBytes bytes")
                    }
                }
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
