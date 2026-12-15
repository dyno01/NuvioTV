package com.nuvio.tv.core.sync.androidtv

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.tvprovider.media.tv.TvContractCompat
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.LibraryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest

/** Share only small rendered images, never provider URLs or authentication data. */
internal object SavedLauncherArtwork {
    private const val MAX_FILES = 180
    private fun folder(context: Context) = File(context.cacheDir, "saved_launcher_art").apply { mkdirs() }
    private fun fallback(context: Context): Uri = Uri.parse(
        ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + context.packageName + "/" + R.mipmap.ic_launcher
    )
    private fun uri(context: Context, file: File) =
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)

    private fun grant(context: Context, uri: Uri): Boolean {
        val pm = context.packageManager
        val home = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        val tv = TvContractCompat.Channels.CONTENT_URI.authority?.let {
            pm.resolveContentProvider(it, 0)?.packageName
        }
        var homeGranted = false
        for (pkg in listOfNotNull(home, tv).distinct()) {
            try {
                context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (pkg == home) homeGranted = true
            } catch (_: Exception) { /* use resource fallback if no home grant */ }
        }
        return homeGranted
    }

    suspend fun artwork(context: Context, key: String, item: LibraryEntry, channels: Boolean): Uri {
        val sources = if (channels || item.type.equals("tv", true)) listOf(item.logo, item.poster, item.background)
            else listOf(item.poster, item.logo, item.background)
        for (source in sources.filterNotNull().filter { it.isNotBlank() }.distinct()) {
            // No arbitrary file or content reads: only use the existing image loader for HTTP(S).
            val scheme = Uri.parse(source).scheme
            if (scheme != "https" && scheme != "http") continue
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            val file = File(folder(context), "$key-$digest.jpg")
            try {
                if (!file.isFile || file.length() <= 0) {
                    val result = withTimeoutOrNull(3000L) {
                        SingletonImageLoader.get(context).execute(ImageRequest.Builder(context)
                            .data(source).size(360, 480)
                            .allowHardware(false).memoryCachePolicy(CachePolicy.DISABLED).build())
                    } as? SuccessResult ?: continue
                    val bitmap = result.image.toBitmap()
                    val temp = File(file.parentFile, file.name + ".tmp")
                    try {
                        val written = temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                        if (!written || !temp.renameTo(file)) continue
                    } finally { temp.delete() }
                }
                file.setLastModified(System.currentTimeMillis())
                val image = uri(context, file)
                if (grant(context, image)) return image
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* try next artwork */ }
        }
        return fallback(context)
    }

    private fun discard(context: Context, file: File) {
        runCatching { context.revokeUriPermission(uri(context, file), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        file.delete()
    }

    fun prune(context: Context) {
        folder(context).listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_FILES)?.forEach { discard(context, it) }
    }

    fun clear(context: Context) {
        folder(context).listFiles()?.forEach { discard(context, it) }
    }
}
