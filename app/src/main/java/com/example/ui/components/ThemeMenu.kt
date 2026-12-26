package com.example.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import com.example.ui.theme.AppTheme
import com.example.viewmodel.MainViewModel

/** The app's colour themes, with the current one ticked. */
@Composable
fun ThemeMenu(viewModel: MainViewModel, expanded: Boolean, onDismiss: () -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        AppTheme.values().forEach { theme ->
            DropdownMenuItem(
                text = { Text(theme.displayName) },
                leadingIcon = {
                    if (viewModel.currentTheme == theme) {
                        Icon(Icons.Default.Check, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
                    }
                },
                onClick = {
                    viewModel.settings.updateTheme(theme)
                    onDismiss()
                }
            )
        }
    }
}
