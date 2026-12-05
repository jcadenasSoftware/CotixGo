package com.cotixgo.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cotixgo.app.ui.AccountScreen
import com.cotixgo.app.ui.CotixGoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * UI instrumentada del flujo de recuperación de contraseña: solicitud de
 * código con respuesta genérica, formulario de restablecimiento con
 * validación de código/contraseña/confirmación y callback a la capa de datos.
 * Sin red: la pantalla solo emite callbacks; el contrato de auth está
 * cubierto por el e2e del backend.
 */
@RunWith(AndroidJUnit4::class)
class AccountRecoveryScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun screen(
        onRecover: (String) -> Unit = {},
        onReset: (String, String, String) -> Unit = { _, _, _ -> },
    ) {
        compose.setContent {
            CotixGoTheme {
                AccountScreen(
                    boundEmail = null,
                    pendingOps = 0,
                    pausedOps = 0,
                    apiBaseUrl = "http://10.0.2.2:8080",
                    syncing = false,
                    lastMessage = null,
                    onRegister = { _, _, _ -> },
                    onLogin = { _, _ -> },
                    onRecover = onRecover,
                    onResetPassword = onReset,
                    onSyncNow = {},
                    onSwitchAccount = { _, _, _, _ -> },
                    onSetBaseUrl = {},
                    onConflicts = {},
                    onBack = {},
                )
            }
        }
    }

    private fun goToRecover() {
        compose.onNodeWithText("Iniciar sesión").performClick()
        compose.onNodeWithText("Recuperar acceso").performClick()
    }

    /** El botón de envío: el título de la sección lleva el mismo texto. */
    private val resetButton = hasText("Restablecer contraseña") and hasClickAction()

    @Test
    fun recover_solicitaCorreo_yAvanzaAReset() {
        var requested = ""
        screen(onRecover = { requested = it })
        goToRecover()

        compose.onNodeWithText("Enviar código").assertIsNotEnabled()
        compose.onNodeWithText("Correo").performTextInput("e2e@synthetic.local")
        compose.onNodeWithText("Enviar código").assertIsEnabled().performClick()

        assertEquals("e2e@synthetic.local", requested)
        // La pantalla avanza al formulario de restablecimiento.
        compose.onNode(resetButton).assertExists()
        compose.onNodeWithText("Código de 6 dígitos").assertExists()
        compose.onNodeWithText("Contraseña nueva").assertExists()
        compose.onNodeWithText("Confirmar contraseña").assertExists()
    }

    @Test
    fun reset_validaCampos_yDisparaCallback() {
        var got: Triple<String, String, String>? = null
        screen(onReset = { e, c, p -> got = Triple(e, c, p) })
        goToRecover()
        compose.onNodeWithText("Correo").performTextInput("e2e@synthetic.local")
        compose.onNodeWithText("Enviar código").performClick()

        // Botón bloqueado hasta que todo sea válido.
        compose.onNode(resetButton).assertIsNotEnabled()

        // El campo código solo admite dígitos y a lo sumo 6.
        compose.onNodeWithText("Código de 6 dígitos").performTextInput("ab1234cdef")
        compose.onNode(resetButton).assertIsNotEnabled()

        // Contraseña corta → sigue bloqueado.
        compose.onNodeWithText("Contraseña nueva").performTextInput("12345")
        compose.onNodeWithText("Confirmar contraseña").performTextInput("12345")
        compose.onNode(resetButton).assertIsNotEnabled()

        // Confirmación distinta → error visible y botón bloqueado.
        compose.onNodeWithText("Confirmar contraseña").performTextInput("X")
        compose.onNodeWithText("Las contraseñas no coinciden").assertExists()
        compose.onNode(resetButton).assertIsNotEnabled()
    }

    @Test
    fun reset_camposValidos_llamaConValores() {
        var got: Triple<String, String, String>? = null
        screen(onReset = { e, c, p -> got = Triple(e, c, p) })
        goToRecover()
        compose.onNodeWithText("Correo").performTextInput("e2e@synthetic.local")
        compose.onNodeWithText("Enviar código").performClick()

        compose.onNodeWithText("Código de 6 dígitos").performTextInput("123456")
        compose.onNodeWithText("Contraseña nueva").performTextInput("nueva-pass-9")
        compose.onNodeWithText("Confirmar contraseña").performTextInput("nueva-pass-9")
        compose.onNode(resetButton).assertIsEnabled().performClick()

        assertEquals(Triple("e2e@synthetic.local", "123456", "nueva-pass-9"), got)
    }

    @Test
    fun reset_solicitarOtroCodigo_vuelveARecover() {
        screen()
        goToRecover()
        compose.onNodeWithText("Correo").performTextInput("e2e@synthetic.local")
        compose.onNodeWithText("Enviar código").performClick()
        compose.onNodeWithText("Solicitar otro código").performClick()
        compose.onNodeWithText("Enviar código").assertExists()
    }
}
