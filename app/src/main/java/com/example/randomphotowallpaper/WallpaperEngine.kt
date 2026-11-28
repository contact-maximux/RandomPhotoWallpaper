package com.example.randomphotowallpaper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.view.WindowManager
import android.util.DisplayMetrics
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.random.Random

object WallpaperEngine {

    private const val PREFS = "wallpaper_state"
    private const val KEY_FOLDERS = "selected_folder_uris"
    private const val KEY_LEGACY_FOLDER = "selected_tree_uri"
    private const val KEY_CURRENT_IMAGE = "current_wallpaper_image_uri"
    private const val KEY_OVERLAY_PERCENTAGE = "overlay_percentage"
    private const val HISTORY_FILE = "used_images.json"

    private const val CHANNEL_ID = "wallpaper_changes"
    private const val NOTIFICATION_ID = 701

    private const val ACTION_DELETE =
        "com.example.randomphotowallpaper.DELETE_AND_NEXT"

    private const val ACTION_ADD_FOLDER =
        "com.example.randomphotowallpaper.ADD_FOLDER"

    private const val ACTION_CHANGE_SETTINGS =
        "com.example.randomphotowallpaper.CHANGE_SETTINGS"

    @Synchronized
    fun changeWallpaper(context: Context): String {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val folders = readFolders(prefs)

        require(folders.isNotEmpty()) { "No folders selected." }

        val images = mutableListOf<Uri>()
        val directoriesByImage = mutableMapOf<String, String>()
        folders.forEach { folder ->
            try {
                val tree = Uri.parse(folder)
                val folderImages = mutableListOf<Uri>()
                collectDirectImages(app, tree, folderImages)
                val directoryName = directoryDisplayName(app, tree) ?: "Directory"
                folderImages.forEach { image ->
                    images.add(image)
                    directoriesByImage[image.toString()] = directoryName
                }
            } catch (_: Exception) {
            }
        }

        val uniqueImages = images.distinctBy { it.toString() }
        require(uniqueImages.isNotEmpty()) { "No supported photos found." }

        val historyFile = File(app.filesDir, HISTORY_FILE)
        val currentIds = uniqueImages.map { it.toString() }.toSet()
        val used = readHistory(historyFile).intersect(currentIds).toMutableSet()
        if ((currentIds - used).isEmpty()) used.clear()

        val chosen = Uri.parse((currentIds - used).random())
        val resolution = targetResolution(app)
        val bitmap = decodeAndCrop(
            app, chosen, resolution.first, resolution.second, prefs
        )

        try {
            WallpaperManager.getInstance(app).setBitmap(
                bitmap,
                null,
                true,
                WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
            )
        } finally {
            bitmap.recycle()
        }

        used.add(chosen.toString())
        writeHistory(app, historyFile, used)
        prefs.edit().putString(KEY_CURRENT_IMAGE, chosen.toString()).apply()

        val photoName = displayName(app, chosen) ?: "Photo"
        val directoryName = directoriesByImage[chosen.toString()] ?: "Directory"
        val successMessage = "Homescreen from $directoryName"
        showNotification(app, successMessage, photoName, chosen)
        return "$successMessage\n$photoName"
    }

    @Synchronized
    fun deleteCurrentAndChange(context: Context): String {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = prefs.getString(KEY_CURRENT_IMAGE, null)
        var message = "No previous photo was recorded."

        if (!current.isNullOrBlank()) {
            try {
                val deleted = DocumentsContract.deleteDocument(
                    app.contentResolver,
                    Uri.parse(current)
                )
                if (deleted) {
                    removeFromHistory(app, current)
                    message = "Previous photo deleted."
                    prefs.edit().remove(KEY_CURRENT_IMAGE).apply()
                } else {
                    message = "Could not delete previous photo."
                }
            } catch (_: Exception) {
                message = "Could not delete photo. Check folder write access."
            }
        }

        return try {
            val successMessage = changeWallpaper(app)
            "$message $successMessage"
        } catch (e: Exception) {
            "$message Wallpaper change failed: ${e.message}"
        }
    }

    private fun readFolders(prefs: android.content.SharedPreferences): Set<String> {
        val raw = prefs.getString(KEY_FOLDERS, null)
        if (!raw.isNullOrBlank()) {
            return try {
                val array = JSONArray(raw)
                (0 until array.length()).map { array.getString(it) }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }
        val legacy = prefs.getString(KEY_LEGACY_FOLDER, null)
        return if (legacy.isNullOrBlank()) emptySet() else setOf(legacy)
    }

    private fun collectDirectImages(context: Context, tree: Uri, output: MutableList<Uri>) {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idCol)
                val mime = cursor.getString(mimeCol) ?: ""
                val name = cursor.getString(nameCol) ?: ""
                if (!name.startsWith(".") && mime.startsWith("image/")) {
                    output.add(DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }
            }
        }
    }

    private fun directoryDisplayName(context: Context, tree: Uri): String? {
        return try {
            val root = DocumentsContract.buildDocumentUriUsingTree(
                tree,
                DocumentsContract.getTreeDocumentId(tree)
            )
            context.contentResolver.query(
                root,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readHistory(file: File): Set<String> {
        if (!file.exists()) return emptySet()
        return try {
            val array = JSONArray(file.readText(Charsets.UTF_8))
            buildSet {
                for (i in 0 until array.length()) {
                    array.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun writeHistory(context: Context, file: File, used: Set<String>) {
        val array = JSONArray()
        used.forEach { array.put(it) }
        val temp = File(context.filesDir, "$HISTORY_FILE.tmp")
        FileOutputStream(temp).use { stream ->
            stream.write(array.toString().toByteArray(Charsets.UTF_8))
            stream.flush()
            stream.fd.sync()
        }
        try {
            Files.move(
                temp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            if (!temp.renameTo(file)) {
                temp.delete()
                error("Could not save wallpaper history.")
            }
        }
    }

    private fun removeFromHistory(context: Context, id: String) {
        val file = File(context.filesDir, HISTORY_FILE)
        writeHistory(context, file, readHistory(file) - id)
    }

    private fun targetResolution(context: Context): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
        return Pair(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
    }

    private fun decodeAndCrop(
        context: Context,
        uri: Uri,
        targetWidth: Int,
        targetHeight: Int,
        prefs: android.content.SharedPreferences
    ): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri).use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unreadable image." }

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth &&
            bounds.outHeight / (sample * 2) >= targetHeight) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri).use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("Image decode failed.")
        val oriented = applyExif(context, uri, decoded)
        if (oriented !== decoded) decoded.recycle()

        val targetRatio = targetWidth.toFloat() / targetHeight
        val sourceRatio = oriented.width.toFloat() / oriented.height
        val cropW: Int
        val cropH: Int
        if (sourceRatio > targetRatio) {
            cropH = oriented.height
            cropW = (oriented.height * targetRatio).toInt().coerceIn(1, oriented.width)
        } else {
            cropW = oriented.width
            cropH = (oriented.width / targetRatio).toInt().coerceIn(1, oriented.height)
        }
        val left = if (oriented.width > cropW) Random.nextInt(oriented.width - cropW + 1) else 0
        val top = if (oriented.height > cropH) Random.nextInt(oriented.height - cropH + 1) else 0
        val cropped = Bitmap.createBitmap(oriented, left, top, cropW, cropH)
        if (cropped !== oriented) oriented.recycle()
        val scaled = Bitmap.createScaledBitmap(cropped, targetWidth, targetHeight, true)
        if (scaled !== cropped) cropped.recycle()

        val percentage = prefs.getInt(KEY_OVERLAY_PERCENTAGE, 0).coerceIn(0, 100)
        if (percentage == 0) return scaled
        val overlaid = scaled.copy(Bitmap.Config.ARGB_8888, true) ?: error("Overlay failed.")
        scaled.recycle()
        val alpha = (percentage * 255 / 100).coerceIn(0, 255)
        Canvas(overlaid).drawRect(
            0f, 0f, overlaid.width.toFloat(), overlaid.height.toFloat(),
            Paint().apply { color = Color.BLACK; this.alpha = alpha }
        )
        return overlaid
    }

    private fun applyExif(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        return try {
            val orientation = context.contentResolver.openInputStream(uri).use {
                ExifInterface(it!!).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                else -> return bitmap
            }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Throwable) {
            bitmap
        }
    }

    private fun displayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeNotificationPreview(context: Context, uri: Uri): Bitmap? {
        return try {
            context.contentResolver.openInputStream(uri).use { input ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(input, null, bounds)

                val maxDimension = 1024
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxDimension ||
                    bounds.outHeight / (sample * 2) >= maxDimension
                ) {
                    sample *= 2
                }

                context.contentResolver.openInputStream(uri).use { previewInput ->
                    val preview = BitmapFactory.decodeStream(
                        previewInput,
                        null,
                        BitmapFactory.Options().apply { inSampleSize = sample }
                    ) ?: return null
                    val oriented = applyExif(context, uri, preview)
                    if (oriented !== preview) preview.recycle()
                    oriented
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showNotification(
        context: Context,
        title: String,
        imageName: String,
        imageUri: Uri
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wallpaper changes", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }

        val deleteIntent = Intent(context, MainActivity::class.java).setAction(ACTION_DELETE)
        val addIntent = Intent(context, MainActivity::class.java).setAction(ACTION_ADD_FOLDER)
        val settingsIntent = Intent(context, MainActivity::class.java).setAction(ACTION_CHANGE_SETTINGS)
        val deletePending = PendingIntent.getActivity(
            context, 101, deleteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val addPending = PendingIntent.getActivity(
            context, 102, addIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val settingsPending = PendingIntent.getActivity(
            context, 103, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            Notification.Builder(context)
        }

        val preview = decodeNotificationPreview(context, imageUri)
        try {
            builder
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setContentTitle(title)
                .setContentText(imageName)
            if (preview != null) {
                builder.setLargeIcon(preview)
                builder.style = Notification.BigPictureStyle().bigPicture(preview)
            }
            manager.notify(
                NOTIFICATION_ID,
                builder
                    .setAutoCancel(true)
                    .addAction(android.R.drawable.ic_menu_delete, "Delete", deletePending)
                    .addAction(android.R.drawable.ic_menu_add, "Add Dir", addPending)
                    .addAction(android.R.drawable.ic_menu_preferences, "Settings", settingsPending)
                    .build()
            )
        } finally {
            preview?.recycle()
        }
    }
}
