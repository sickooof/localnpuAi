package com.orailnoor.privatelm.npu

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Resolves public model storage paths under `/storage/emulated/0/Download/PrivateLM`
 * (`llm`, `npu_llm`, `sd_models`), falling back gracefully to app-private directories
 * if All Files Access (`MANAGE_EXTERNAL_STORAGE`) is denied.
 *
 * Note: Executable NPU binaries & QNN DSP/HTP runtime `.so` libraries intentionally
 * remain in `nativeLibraryDir` / `context.filesDir` so Android permits execution.
 */
object StoragePaths {
    private const val TAG = "StoragePaths"

    fun publicRoot(): File {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return if (downloads != null) {
            File(downloads, "PrivateLM")
        } else {
            File("/storage/emulated/0/Download/PrivateLM")
        }
    }

    fun hasExternalStorageAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureWritableDir(primary: File, fallback: File): File {
        try {
            if (!primary.exists()) primary.mkdirs()
            if (primary.isDirectory) {
                val probe = File(primary, ".privatelm_write_test")
                val ok = runCatching {
                    probe.writeText("ok")
                    probe.delete()
                    true
                }.getOrDefault(false)
                if (ok) return primary
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Public dir unavailable (${primary.absolutePath}): ${e.message}")
        }
        return fallback.apply { mkdirs() }
    }

    fun llmModelsDir(context: Context): File {
        val fallback = File(context.filesDir.parentFile, "app_flutter/models")
        return ensureWritableDir(File(publicRoot(), "llm"), fallback)
    }

    fun npuLlmModelsDir(context: Context): File {
        val fallback = File(context.filesDir.parentFile, "app_flutter/npu_llm")
        return ensureWritableDir(File(publicRoot(), "npu_llm"), fallback)
    }

    fun qnnModelsDir(context: Context): File = npuLlmModelsDir(context)

    fun sdModelsDir(context: Context): File {
        val fallback = File(context.filesDir, "sd_models")
        return ensureWritableDir(File(publicRoot(), "sd_models"), fallback)
    }
}
