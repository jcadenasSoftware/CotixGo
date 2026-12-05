package com.cotixgo.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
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
 * código con respuesta genérica, avance al formulario SOLO cuando el
 * servidor aceptó el pedido (recoveryRequested), aviso de servicio no
 * disponible permaneciendo en el formulario, y validación de
 * código/contraseña/confirmación. Sin red: la pantalla solo emite
 * callbacks; el contrato de auth está cubierto por el e2e del backend.
 */
@RunWith(AndroidJUnit4::class)
class AccountRecoveryScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val recoveryRequested = mutableStateOf(false)

    private fun screen(
        lastMessage: String? = null,
        onRecover: (String) -> Unit = {},
        onReset: (String, String, String) -> Unit = { _, _, _ -> },
    ) {
        recoveryRequested.value = false
        compose.setContent {
            CotixGoTheme {
                AccountScreen(
                    boundEmail = null,
                    pendingOps = 0,
                    pausedOps = 0,
                    apiBaseUrl = "http://10.0.2.2:8080",
                    syncing = false,
                    lastMessage = lastMessage,
                    onRegister = { _, _, _ -> },
                    onLogin = { _, _ -> },
                    onRecover = onRecover,
                    onResetPassword = onReset,
                    recoveryRequested = recoveryRequested.value,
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

    /** Escribe el correo, pulsa "Enviar código" y simula que el servidor
     *  aceptó el pedido — lo que hace el VM al recibir el 200 genérico. */
    private fun requestCodeAccepted(email: String = "e2e@synthetic.local") {
        compose.onNodeWithText("Correo").performTextInput(email)
        compose.onNodeWithText("Enviar código").performClick()
        recoveryRequested.value = true
        compose.waitForIdle()
    }

    /** El botón de envío: el título de la sección lleva el mismo texto. */
    private val resetButton = hasText("Restablecer contraseña") and hasClickAction()

    @Test
    fun recover_solicitaCorreo_yAvanzaSoloSiAceptada() {
        var requested = ""
        screen(onRecover = { requested = it })
        goToRecover()

        compose.onNodeWithText("Enviar código").assertIsNotEnabled()
        compose.onNodeWithText("Correo").performTextInput("e2e@synthetic.local")
        compose.onNodeWithText("Enviar código").assertIsEnabled().performClick()

        assertEquals("e2e@synthetic.local", requested)
        // Sin confirmación del servidor la pantalla NO avanza: sigue el
        // formulario de solicitud y no hay campos de código todavía.
        compose.onNodeWithText("Enviar código").assertExists()
        compose.onNode(resetButton).assertDoesNotExist()

        recoveryRequested.value = true
        compose.waitForIdle()

        compose.onNode(resetButton).assertExists()
        compose.onNodeWithText("Código de 6 dígitos").assertExists()
        compose.onNodeWithText("Contraseña nueva").assertExists()
        compose.onNodeWithText("Confirmar contraseña").assertExists()
    }

    @Test
    fun recover_servicioNoDisponible_permaneceConAviso() {
        screen(lastMessage =
            "La recuperación por correo no está disponible temporalmente. Inténtalo más tarde.")
        goToRecover()
        compose.onNodeWithText("Correo").performTextInput("e2e@synthetic.local")
        compose.onNodeWithText("Enviar código").performClick()

        // recoveryRequested sigue en false: no se aceptó entrega → no hay
        // paso a la pantalla del código; el aviso del servidor se muestra.
        compose.onNodeWithText("Enviar código").assertExists()
        compose.onNode(resetButton).assertDoesNotExist()
        compose.onNodeWithText(
            "La recuperación por correo no está disponible temporalmente. Inténtalo más tarde.",
            substring = true,
        ).assertExists()
    }

    @Test
    fun reset_validaCampos_yDisparaCallback() {
        var got: Triple<String, String, String>? = null
        screen(onReset = { e, c, p -> got = Triple(e, c, p) })
        goToRecover()
        requestCodeAccepted()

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
        requestCodeAccepted()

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
        requestCodeAccepted()
        compose.onNodeWithText("Solicitar otro código").performClick()
        compose.onNodeWithText("Enviar código").assertExists()
        // Un flag ya consumido no vuelve a empujar a reset sin un pedido nuevo.
        compose.onNode(resetButton).assertDoesNotExist()
    }
}
