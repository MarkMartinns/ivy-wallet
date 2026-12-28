package com.ivy.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/**
 * Diálogo para escolher o ficheiro de sincronização no Google Drive
 * (via Storage Access Framework): criar um ficheiro novo ou abrir um
 * existente. O URI escolhido é entregue em [onFileSelected].
 */
@Composable
fun DriveSyncFileDialog(
    onDismiss: () -> Unit,
    onFileSelected: (Uri) -> Unit,
) {
    val createLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) onFileSelected(uri) else onDismiss()
    }
    val openLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onFileSelected(uri) else onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Google Drive") },
        text = {
            Text(
                "Os teus dados ficam guardados num ficheiro JSON no teu " +
                    "Google Drive e sincronizam ao abrir e ao sair do app."
            )
        },
        confirmButton = {
            TextButton(
                onClick = { createLauncher.launch("ivy-wallet-sync.json") }
            ) {
                Text("Criar ficheiro de sincronização")
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    openLauncher.launch(arrayOf("application/json", "*/*"))
                }
            ) {
                Text("Abrir ficheiro existente")
            }
        }
    )
}
