package com.qorvhex.qobearvpn.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qorvhex.qobearvpn.platform.LocalPlatformContext
import com.qorvhex.qobearvpn.platform.currentTimeMillis
import com.qorvhex.qobearvpn.ui.theme.LocalNothingPalette
import com.qorvhex.qobearvpn.ui.theme.QobearStrings

@Composable
fun ProtonAuthDialog(
    initialUsername: String = "",
    strings: QobearStrings,
    showSaveToggle: Boolean = true,
    onDismiss: () -> Unit,
    onSubmit: (username: String, password: String, saveCredentials: Boolean) -> Unit,
) {
    val palette = LocalNothingPalette.current
    val platformContext = LocalPlatformContext.current
    var username by remember { mutableStateOf(initialUsername) }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var saveCredentials by remember { mutableStateOf(true) }
    var validationError by remember { mutableStateOf<String?>(null) }
    var lastSubmitMs by remember { mutableLongStateOf(0L) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = palette.nothingRed,
        unfocusedBorderColor = palette.borderHairline,
        focusedTextColor = palette.textPrimary,
        unfocusedTextColor = palette.textPrimary,
        focusedLabelColor = palette.nothingRed,
        unfocusedLabelColor = palette.textSecondary,
        cursorColor = palette.nothingRed,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surfaceCard,
        shape = RoundedCornerShape(22.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = strings.protonCredsTitle,
                    color = palette.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = strings.protonCredsSub,
                    color = palette.textSecondary,
                    fontSize = 12.sp,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    onClick = {
                        platformContext.openExternalUrl("https://account.protonvpn.com/account-password")
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = strings.protonOpenAccountPage,
                        color = palette.nothingRed,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                OutlinedTextField(
                    value = username,
                    onValueChange = {
                        username = it
                        validationError = null
                    },
                    label = { Text(strings.protonUsernameLabel) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Next,
                    ),
                    colors = fieldColors,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        validationError = null
                    },
                    label = { Text(strings.passwordLabel) },
                    singleLine = true,
                    visualTransformation = if (passwordVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                imageVector = if (passwordVisible) {
                                    Icons.Rounded.VisibilityOff
                                } else {
                                    Icons.Rounded.Visibility
                                },
                                contentDescription = null,
                                tint = palette.textSecondary,
                            )
                        }
                    },
                    colors = fieldColors,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (showSaveToggle) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { saveCredentials = !saveCredentials }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = saveCredentials,
                            onCheckedChange = { saveCredentials = it },
                            colors = CheckboxDefaults.colors(
                                checkedColor = palette.nothingRed,
                                uncheckedColor = palette.textSecondary,
                                checkmarkColor = palette.onAccent,
                            ),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = strings.protonSavePasswordLabel,
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                        )
                    }
                }

                if (!validationError.isNullOrBlank()) {
                    Text(
                        text = validationError!!,
                        color = palette.nothingRed,
                        fontSize = 12.sp,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(strings.cancel, color = palette.textSecondary)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val now = currentTimeMillis()
                    if (now - lastSubmitMs < 800L) return@Button
                    val cleanUser = username.trim()
                    val valid = cleanUser.isNotBlank() &&
                        cleanUser.length <= 320 &&
                        '\u0000' !in cleanUser &&
                        '\n' !in cleanUser &&
                        '\r' !in cleanUser &&
                        password.isNotEmpty() &&
                        password.length <= 4096 &&
                        '\u0000' !in password
                    if (!valid) {
                        validationError = strings.credentialValidationError
                        return@Button
                    }
                    lastSubmitMs = now
                    onSubmit(cleanUser, password, if (showSaveToggle) saveCredentials else true)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.nothingRed,
                    contentColor = palette.onAccent,
                ),
                shape = RoundedCornerShape(999.dp),
            ) {
                Text(strings.protonConnectAction)
            }
        },
    )
}
