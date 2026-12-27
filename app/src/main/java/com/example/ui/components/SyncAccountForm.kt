package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.data.sync.SyncCrypto

/** How the person wants to connect this phone. */
sealed interface SyncLogin {
    data class SignIn(val username: String, val password: String) : SyncLogin
    data class Create(val username: String, val password: String) : SyncLogin
    /** Phones set up before usernames had only a password. */
    data class OldPassword(val password: String) : SyncLogin
}

private enum class FormMode { SIGN_IN, CREATE, OLD_PASSWORD }

@Composable
fun SyncAccountForm(working: Boolean, allowOldPassword: Boolean, onSubmit: (SyncLogin) -> Unit) {
    var mode by rememberSaveable { mutableStateOf(FormMode.SIGN_IN) }
    var username by rememberSaveable { mutableStateOf("") }
    // Passwords are not kept in saved state, which Android can write to disk.
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }

    val problem = when (mode) {
        FormMode.OLD_PASSWORD -> null
        else -> username.takeIf { it.isNotBlank() }?.let(SyncCrypto::usernameProblem)
            ?: password.takeIf { mode == FormMode.CREATE && it.isNotEmpty() }?.let(SyncCrypto::passwordProblem)
            ?: "The passwords don't match".takeIf { mode == FormMode.CREATE && repeated.isNotEmpty() && repeated != password }
    }
    val ready = problem == null && password.isNotBlank() && when (mode) {
        FormMode.SIGN_IN -> username.isNotBlank()
        FormMode.CREATE -> username.isNotBlank() && repeated == password
        FormMode.OLD_PASSWORD -> password.trim().length >= 8
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (mode != FormMode.OLD_PASSWORD) {
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth()
            )
        }
        PasswordField(if (mode == FormMode.OLD_PASSWORD) "Old sync password" else "Password", password, show, { show = !show }) { password = it }
        if (mode == FormMode.CREATE) {
            PasswordField("Password again", repeated, show, { show = !show }) { repeated = it }
            Text(
                "Keep the password safe: it can't be recovered. Use the same username and password on your other devices.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !working && ready,
            onClick = {
                onSubmit(
                    when (mode) {
                        FormMode.SIGN_IN -> SyncLogin.SignIn(username, password)
                        FormMode.CREATE -> SyncLogin.Create(username, password)
                        FormMode.OLD_PASSWORD -> SyncLogin.OldPassword(password)
                    }
                )
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (working) "Connecting…" else if (mode == FormMode.CREATE) "Create account" else "Sign in")
        }
        TextButton(
            enabled = !working,
            onClick = { mode = if (mode == FormMode.SIGN_IN) FormMode.CREATE else FormMode.SIGN_IN; repeated = "" },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (mode == FormMode.SIGN_IN) "New here? Create an account" else "I already have an account")
        }
        if (allowOldPassword && mode == FormMode.SIGN_IN) {
            TextButton(enabled = !working, onClick = { mode = FormMode.OLD_PASSWORD; password = "" }, modifier = Modifier.fillMaxWidth()) {
                Text("I only have an old sync password")
            }
        }
    }
}

@Composable
private fun PasswordField(label: String, value: String, show: Boolean, onToggle: () -> Unit, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = onToggle) {
                Icon(if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (show) "Hide password" else "Show password")
            }
        },
        modifier = Modifier.fillMaxWidth()
    )
}
