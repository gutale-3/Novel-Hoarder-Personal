package com.example.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.example.ui.components.SyncAccountForm
import com.example.ui.components.SyncLogin
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class SyncAccountFormTest {
    @get:Rule val ui = createComposeRule()
    private var sent: SyncLogin? = null

    private fun show() = ui.setContent { SyncAccountForm(working = false, allowOldPassword = true) { sent = it } }

    @Test fun signIn_needsBothFields() {
        show()
        ui.onNodeWithText("Username").performTextInput("admin")
        ui.onNodeWithText("Sign in").assertIsNotEnabled()
        ui.onNodeWithText("Password").performTextInput("my secret 1")
        ui.onNodeWithText("Sign in").assertIsEnabled().performClick()
        assertEquals(SyncLogin.SignIn("admin", "my secret 1"), sent)
    }

    @Test fun createAccount_checksThatThePasswordsMatch() {
        show()
        ui.onNodeWithText("New here? Create an account").performClick()
        ui.onNodeWithText("Username").performTextInput("admin")
        ui.onNodeWithText("Password").performTextInput("my secret 1")
        ui.onNodeWithText("Password again").performTextInput("my secret")
        ui.onNodeWithText("The passwords don't match").assertExists()
        ui.onNodeWithText("Create account").assertIsNotEnabled()
        ui.onNodeWithText("Password again").performTextReplacement("my secret 1")
        ui.onNodeWithText("Create account").assertIsEnabled().performClick()
        assertEquals(SyncLogin.Create("admin", "my secret 1"), sent)
    }

    @Test fun oldPasswordStillWorks() {
        show()
        ui.onNodeWithText("I only have an old sync password").performClick()
        ui.onNodeWithText("Old sync password").performTextInput("correct horse")
        ui.onNodeWithText("Sign in").performClick()
        assertEquals(SyncLogin.OldPassword("correct horse"), sent)
    }
}
