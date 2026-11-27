
package com.example.randomphotowallpaper

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import org.json.JSONArray
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val prefs by lazy {
        getSharedPreferences("wallpaper_state", MODE_PRIVATE)
    }

    private val worker = Executors.newSingleThreadExecutor()

    private val pickFolderRequest = 4102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WallpaperScheduler.schedule(this)

        if (!prefs.contains(KEY_OVERLAY_PERCENTAGE)) {
            askOverlayPercentage(isFirstRun = true)
        } else {
            handleLaunchIntent()
        }
    }

    private fun askOverlayPercentage(isFirstRun: Boolean) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0–100"
            setText(prefs.getInt(KEY_OVERLAY_PERCENTAGE, 20).toString())
            selectAll()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Wallpaper darkness")
            .setMessage("Choose the black overlay percentage (0–100).")
            .setView(input)
            .setCancelable(!isFirstRun)
            .setPositiveButton("Save", null)
            .apply {
                if (!isFirstRun) setNegativeButton("Cancel") { _, _ -> finish() }
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val percentage = input.text.toString().toIntOrNull()
                if (percentage == null || percentage !in 0..100) {
                    input.error = "Enter a whole number from 0 to 100"
                } else {
                    prefs.edit()
                        .putInt(KEY_OVERLAY_PERCENTAGE, percentage)
                        .apply()
                    dialog.dismiss()

                    if (isFirstRun) {
                        handleLaunchIntent()
                    } else {
                        changeWallpaper()
                    }
                }
            }
        }

        dialog.show()
    }

    private fun handleLaunchIntent() {
        when (intent?.action) {
            ACTION_DELETE_AND_NEXT -> {
                worker.execute {
                    val message = try {
                        WallpaperEngine.deleteCurrentAndChange(this)
                    } catch (e: Exception) {
                        "Wallpaper operation failed: ${e.message}"
                    }

                    runOnUiThread {
                        Toast.makeText(
                            this,
                            message,
                            Toast.LENGTH_LONG
                        ).show()
                        finish()
                    }
                }
            }

            ACTION_ADD_FOLDER -> {
                showFolderManager()
            }

            ACTION_CHANGE_OVERLAY -> {
                askOverlayPercentage(isFirstRun = false)
            }

            else -> {
                if (getFolderUris().isEmpty()) {
                    openFolderPicker()
                } else {
                    changeWallpaper()
                }
            }
        }
    }

    private fun showFolderManager() {
        val folders = getFolderUris().toList()
        val folderList = if (folders.isEmpty()) {
            "No folders selected."
        } else {
            folders.joinToString("\n") { "• ${folderDisplayName(it)}" }
        }

        AlertDialog.Builder(this)
            .setTitle("Selected folders")
            .setMessage(folderList)
            .setNegativeButton("Close") { _, _ -> finish() }
            .setNeutralButton("Clear folders") { _, _ ->
                clearFolders(folders)
                Toast.makeText(this, "Selected folders cleared.", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setPositiveButton("Add new folder") { _, _ -> openFolderPicker() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun folderDisplayName(folder: String): String {
        return try {
            val tree = Uri.parse(folder)
            val document = DocumentsContract.buildDocumentUriUsingTree(
                tree,
                DocumentsContract.getTreeDocumentId(tree)
            )

            contentResolver.query(
                document,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } ?: tree.lastPathSegment ?: folder
        } catch (_: Exception) {
            folder
        }
    }

    private fun clearFolders(folders: List<String>) {
        folders.forEach { folder ->
            try {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(folder),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
        }

        saveFolderUris(emptySet())
    }

    private fun changeWallpaper() {
        worker.execute {
            val message = try {
                WallpaperEngine.changeWallpaper(this)
                "Wallpaper updated."
            } catch (e: Exception) {
                "Could not change wallpaper: ${e.message}"
            }

            runOnUiThread {
                Toast.makeText(
                    this,
                    message,
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun openFolderPicker() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }

        startActivityForResult(picker, pickFolderRequest)
    }

    @Deprecated("Uses Android system folder picker")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode != pickFolderRequest) {
            finish()
            return
        }

        val tree = data?.data

        if (resultCode == RESULT_OK && tree != null) {

            val flags = data.flags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )

            try {
                contentResolver.takePersistableUriPermission(
                    tree,
                    flags
                )
            } catch (_: SecurityException) {
            }

            val folders = getFolderUris().toMutableSet()
            folders.add(tree.toString())

            saveFolderUris(folders)

            changeWallpaper()

        } else {
            finish()
        }
    }

    private fun getFolderUris(): Set<String> {
        val raw = prefs.getString(KEY_FOLDERS, null)

        if (!raw.isNullOrBlank()) {
            return try {
                val array = JSONArray(raw)

                (0 until array.length())
                    .map { array.getString(it) }
                    .toSet()

            } catch (_: Exception) {
                emptySet()
            }
        }

        val legacy = prefs.getString(KEY_TREE, null)

        return if (legacy.isNullOrBlank()) {
            emptySet()
        } else {
            setOf(legacy)
        }
    }

    private fun saveFolderUris(folders: Set<String>) {
        val array = JSONArray()

        folders.forEach {
            array.put(it)
        }

        prefs.edit()
            .putString(KEY_FOLDERS, array.toString())
            .remove(KEY_TREE)
            .apply()
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val KEY_TREE = "selected_tree_uri"
        private const val KEY_FOLDERS = "selected_folder_uris"
        private const val KEY_OVERLAY_PERCENTAGE = "overlay_percentage"

        private const val ACTION_DELETE_AND_NEXT =
            "com.example.randomphotowallpaper.DELETE_AND_NEXT"

        private const val ACTION_ADD_FOLDER =
            "com.example.randomphotowallpaper.ADD_FOLDER"

        private const val ACTION_CHANGE_OVERLAY =
            "com.example.randomphotowallpaper.CHANGE_OVERLAY"
    }
}
