package com.friday.assistant.core

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

class ModelManager(private val context: Context) {
    companion object {
        private const val TAG = "ModelManager"
        const val NLU_MODEL_NAME = "joint_nlu_model.onnx"
        const val NLU_VOCAB_NAME = "vocab.txt"
        const val PREFS_NAME = "friday_model_prefs"
        const val KEY_LLM_PATH = "llm_model_path"
        const val KEY_WHISPER_PATH = "whisper_model_path"
        const val DEFAULT_LLM_NAME = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
        const val DEFAULT_LLM_URL = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"

        const val KEY_WHISPER_TIER = "selected_whisper_tier"
        const val WHISPER_TIER_BASE_EN = "base.en"
        const val WHISPER_TIER_SMALL_EN = "small.en"
        const val BASE_WHISPER_NAME = "ggml-base.en-q5_1.bin"
        const val SMALL_WHISPER_NAME = "ggml-small.en-q5_1.bin"
        const val SMALL_WHISPER_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.en-q5_1.bin"
        const val MIN_BASE_WHISPER_BYTES = 25_000_000L
        const val MIN_SMALL_WHISPER_BYTES = 100_000_000L
    }

    private val sharedPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getLlmModelPath(): String {
        val savedPath = sharedPrefs.getString(KEY_LLM_PATH, null)
        if (!savedPath.isNullOrEmpty() && File(savedPath).exists()) {
            return savedPath
        }
        // Fallback default path
        val defaultDir = context.getExternalFilesDir("models")
        val defaultFile = File(defaultDir, DEFAULT_LLM_NAME)
        return defaultFile.absolutePath
    }

    fun setLlmModelPath(path: String) {
        sharedPrefs.edit().putString(KEY_LLM_PATH, path).apply()
    }

    fun downloadLlmModel(
        onProgress: (Float) -> Unit,
        onFinished: (Boolean, String?) -> Unit
    ) {
        val defaultDir = context.getExternalFilesDir("models") ?: context.filesDir
        if (!defaultDir.exists()) {
            defaultDir.mkdirs()
        }
        val targetFile = File(defaultDir, DEFAULT_LLM_NAME)
        val tempFile = File(defaultDir, "$DEFAULT_LLM_NAME.tmp")
        
        try {
            val url = java.net.URL(DEFAULT_LLM_URL)
            val connection = url.openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.connect()
            
            if (connection.responseCode != java.net.HttpURLConnection.HTTP_OK) {
                onFinished(false, "HTTP error: ${connection.responseCode} ${connection.responseMessage}")
                return
            }
            
            val totalLength = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                connection.contentLengthLong
            } else {
                connection.contentLength.toLong()
            }
            
            connection.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytesRead: Int
                    var bytesCopied = 0L
                    
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        bytesCopied += bytesRead
                        if (totalLength > 0) {
                            onProgress(bytesCopied.toFloat() / totalLength)
                        }
                    }
                }
            }
            
            if (tempFile.exists()) {
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (tempFile.renameTo(targetFile)) {
                    setLlmModelPath(targetFile.absolutePath)
                    onFinished(true, targetFile.absolutePath)
                } else {
                    onFinished(false, "Failed to rename temporary download file.")
                }
            } else {
                onFinished(false, "Temp file was not created.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error downloading LLM model", e)
            if (tempFile.exists()) {
                tempFile.delete()
            }
            onFinished(false, e.localizedMessage)
        }
    }

    private fun getAssetSize(assetName: String): Long {
        return try {
            context.assets.openFd(assetName).use { it.length }
        } catch (e: Exception) {
            try {
                context.assets.open(assetName).use { it.available().toLong() }
            } catch (ex: Exception) {
                Log.e(TAG, "Error checking asset size for $assetName", ex)
                0L
            }
        }
    }

    fun getSelectedWhisperTier(): String {
        return sharedPrefs.getString(KEY_WHISPER_TIER, WHISPER_TIER_BASE_EN) ?: WHISPER_TIER_BASE_EN
    }

    fun setSelectedWhisperTier(tier: String) {
        val normalized = if (tier == WHISPER_TIER_SMALL_EN) WHISPER_TIER_SMALL_EN else WHISPER_TIER_BASE_EN
        sharedPrefs.edit().putString(KEY_WHISPER_TIER, normalized).apply()
    }

    fun getSmallWhisperFile(): File {
        val defaultDir = context.getExternalFilesDir("models") ?: context.filesDir
        return File(defaultDir, SMALL_WHISPER_NAME)
    }

    fun isSmallWhisperDownloaded(): Boolean {
        val file = getSmallWhisperFile()
        return file.exists() && file.length() > MIN_SMALL_WHISPER_BYTES
    }

    fun downloadSmallWhisperModel(
        onProgress: (Float) -> Unit,
        onFinished: (Boolean, String?) -> Unit
    ) {
        downloadFileFromUrl(
            urlString = SMALL_WHISPER_URL,
            targetFile = getSmallWhisperFile(),
            onProgress = onProgress,
            onSuccess = { file ->
                setSelectedWhisperTier(WHISPER_TIER_SMALL_EN)
                onFinished(true, file.absolutePath)
            },
            onFailure = { err -> onFinished(false, err) }
        )
    }

    private fun downloadFileFromUrl(
        urlString: String,
        targetFile: File,
        onProgress: (Float) -> Unit,
        onSuccess: (File) -> Unit,
        onFailure: (String?) -> Unit
    ) {
        targetFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        try {
            val url = java.net.URL(urlString)
            val connection = url.openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.connect()

            if (connection.responseCode != java.net.HttpURLConnection.HTTP_OK) {
                onFailure("HTTP error: ${connection.responseCode} ${connection.responseMessage}")
                return
            }

            val totalLength = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                connection.contentLengthLong
            } else {
                connection.contentLength.toLong()
            }

            connection.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytesRead: Int
                    var bytesCopied = 0L
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        bytesCopied += bytesRead
                        if (totalLength > 0) {
                            onProgress(bytesCopied.toFloat() / totalLength)
                        }
                    }
                }
            }

            if (tempFile.exists()) {
                if (targetFile.exists()) targetFile.delete()
                if (tempFile.renameTo(targetFile)) {
                    onSuccess(targetFile)
                } else {
                    onFailure("Failed to rename temporary download file.")
                }
            } else {
                onFailure("Temp file was not created.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error downloading model from $urlString", e)
            if (tempFile.exists()) tempFile.delete()
            onFailure(e.localizedMessage)
        }
    }

    fun getWhisperModelPath(): String {
        if (getSelectedWhisperTier() == WHISPER_TIER_SMALL_EN) {
            val smallFile = getSmallWhisperFile()
            if (smallFile.exists() && smallFile.length() > MIN_SMALL_WHISPER_BYTES) {
                return smallFile.absolutePath
            }
        }
        val file = File(context.filesDir, BASE_WHISPER_NAME)
        if (!file.exists() || file.length() < MIN_BASE_WHISPER_BYTES) {
            Log.i(TAG, "Whisper base.en model missing or incomplete (local size: ${file.length()}). Copying from assets.")
            file.delete()
            copyModelFromAssets(BASE_WHISPER_NAME, file)
        }
        return file.absolutePath
    }

    fun isLlmLoaded(): Boolean {
        val path = getLlmModelPath()
        val file = File(path)
        return file.exists() && file.length() > 1024 * 1024 * 100 // GGUF should be >100MB
    }

    fun isWhisperLoaded(): Boolean {
        if (getSelectedWhisperTier() == WHISPER_TIER_SMALL_EN && isSmallWhisperDownloaded()) {
            return true
        }
        val file = File(context.filesDir, BASE_WHISPER_NAME)
        return file.exists() && file.length() > MIN_BASE_WHISPER_BYTES
    }

    fun isNluLoaded(): Boolean {
        try {
            val destDir = context.getExternalFilesDir("models") ?: context.filesDir
            val modelFile = File(destDir, NLU_MODEL_NAME)
            val vocabFile = File(destDir, NLU_VOCAB_NAME)
            if (modelFile.exists() && vocabFile.exists()) {
                return true
            }
            val assetsList = context.assets.list("") ?: emptyArray()
            return assetsList.contains(NLU_MODEL_NAME) && assetsList.contains(NLU_VOCAB_NAME)
        } catch (e: Exception) {
            return false
        }
    }

    private fun copyModelFromAssets(assetName: String, destFile: File) {
        val tempFile = File(destFile.parent, "${destFile.name}.tmp")
        try {
            Log.i(TAG, "Copying model $assetName from assets to temp file: ${tempFile.absolutePath}")
            context.assets.open(assetName).use { inputStream ->
                FileOutputStream(tempFile).use { outputStream ->
                    inputStream.copyTo(outputStream)
                }
            }
            if (tempFile.exists()) {
                if (destFile.exists()) {
                    destFile.delete()
                }
                if (tempFile.renameTo(destFile)) {
                    Log.d(TAG, "$assetName copied successfully and renamed to ${destFile.name}")
                } else {
                    Log.e(TAG, "Failed to rename temp file to ${destFile.name}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error copying $assetName from assets", e)
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }
}
