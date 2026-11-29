/**
 * TridePlayerKMP on Android: the shared [App] screen, with "Open .trd…" answered by the system file picker.
 */
package com.example.tride.kmp.android

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.example.tride.kmp.App
import com.example.tride.kmp.OpenedScene

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var scene by remember { mutableStateOf<OpenedScene?>(null) }
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                    if (bytes != null) scene = OpenedScene(bytes, displayName(uri))
                }
            }
            App(scene) { open.launch(arrayOf("*/*")) }
        }
    }

    /** The file's name as the picker shows it (the Uri itself carries only a document id). */
    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "scene.trd"
}
