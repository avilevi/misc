package com.warden.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.ui.components.ErrorText
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.VSpace
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenBg
import com.warden.ui.theme.WardenSurface
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.viewmodel.LoginViewModel

@Composable
fun LoginScreen(
    onSignedIn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: LoginViewModel = viewModel()
    val state by vm.state.collectAsState()

    LaunchedEffect(state.done) {
        if (state.done) onSignedIn()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(Dimens.screenPadding),
    ) {
        VSpace(48)

        Text(
            if (state.isRegister) {
                hebrew("יצירת חשבון", "Create account")
            } else {
                hebrew("התחברות", "Sign in")
            },
            color = WardenTextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(6)
        Text(
            hebrew("החשבון שלכם כהורים. הילדים לא נרשמים.", "Your parent account. Children do not sign up."),
            color = WardenTextSecondary,
            fontSize = 13.sp,
        )

        VSpace(28)

        if (state.isRegister) {
            WardenField(
                value = state.displayName,
                onValueChange = vm::setDisplayName,
                label = hebrew("שם", "Name"),
            )
            VSpace(12)
        }

        WardenField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = hebrew("אימייל", "Email"),
            keyboardType = KeyboardType.Email,
        )
        VSpace(12)

        WardenField(
            value = state.password,
            onValueChange = vm::setPassword,
            label = hebrew("סיסמה", "Password"),
            keyboardType = KeyboardType.Password,
            isPassword = true,
        )

        VSpace(16)
        ErrorText(state.error)

        VSpace(20)
        PrimaryButton(
            text = if (state.isRegister) {
                hebrew("יצירה", "Create account")
            } else {
                hebrew("התחברות", "Sign in")
            },
            onClick = vm::submit,
            loading = state.isLoading,
        )

        VSpace(8)
        TextButton(onClick = vm::toggleMode) {
            Text(
                if (state.isRegister) {
                    hebrew("יש לי כבר חשבון", "I already have an account")
                } else {
                    hebrew("אין לי חשבון — יצירת אחד", "No account — create one")
                },
                color = WardenAccent,
                fontSize = 14.sp,
            )
        }
    }
}

@Composable
fun WardenField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    isPassword: Boolean = false,
    singleLine: Boolean = true,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 14.sp) },
        singleLine = singleLine,
        visualTransformation = if (isPassword) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = keyboardType,
            imeAction = ImeAction.Next,
        ),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp)),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = WardenSurface,
            unfocusedContainerColor = WardenSurface,
            focusedTextColor = WardenTextPrimary,
            unfocusedTextColor = WardenTextPrimary,
            focusedLabelColor = WardenAccent,
            unfocusedLabelColor = WardenTextSecondary,
            cursorColor = WardenAccent,
            focusedIndicatorColor = WardenAccent,
            unfocusedIndicatorColor = WardenBg,
        ),
    )
}
