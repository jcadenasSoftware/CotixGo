package com.cotixgo.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cotixgo.app.core.dashboardItems
import com.cotixgo.app.data.RetentionConfigEntity
import com.cotixgo.app.data.ServiceEntity
import com.cotixgo.app.ui.CotixGoTopBar
import com.cotixgo.app.ui.DashboardScreen
import com.cotixgo.app.ui.RetentionsScreen
import com.cotixgo.app.ui.ServicesScreen
import com.cotixgo.app.ui.SettingsScreen
import com.cotixgo.app.ui.VersionOriginChip
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verificación del pulido visual: barra superior canónica, filas de
 * catálogo/retenciones con jerarquía, Switch de bloqueo en Ajustes y
 * alternativa de marca en la cabecera del Dashboard.
 */
@RunWith(AndroidJUnit4::class)
class VisualPolishTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun topBar_conVolver_muestraFlechaYResponde() {
        var back = false
        compose.setContent { CotixGoTopBar("Cobros", onBack = { back = true }) }
        compose.onNodeWithText("Cobros").assertIsDisplayed()
        compose.onNodeWithContentDescription("Volver").assertIsDisplayed().performClick()
        assertTrue(back)
    }

    @Test
    fun topBar_sinVolver_noMuestraFlecha() {
        compose.setContent { CotixGoTopBar("Inventario") }
        compose.onNodeWithText("Inventario").assertIsDisplayed()
        compose.onNodeWithContentDescription("Volver").assertDoesNotExist()
    }

    @Test
    fun ajustes_bloqueoUsaSwitch() {
        var toggled = false
        compose.setContent {
            SettingsScreen(
                user = null,
                appLockEnabled = false,
                onToggleAppLock = { toggled = it },
                onCurrency = {},
                onServices = {},
                onRetentions = {},
                onProfile = {},
                onAccount = {},
                onBack = {},
            )
        }
        compose.onNodeWithText("Bloqueo de interfaz").assertIsDisplayed()
        compose.onNode(isToggleable()).assertIsDisplayed().performClick()
        assertTrue(toggled)
    }

    @Test
    fun servicios_filaConNombreYPrecioYVolver() {
        var back = false
        compose.setContent {
            ServicesScreen(
                services = listOf(
                    ServiceEntity(
                        id = "s1", userId = "u1", profileId = "p1",
                        name = "Instalación eléctrica", suggestedPrice = "150000",
                        createdAt = 1, updatedAt = 1,
                    ),
                ),
                currency = "COP",
                onSave = { _, _ -> },
                onArchive = { _, _ -> },
                onBack = { back = true },
            )
        }
        compose.onNodeWithText("Instalación eléctrica").assertIsDisplayed()
        compose.onNodeWithText("Precio sugerido: 150000").assertIsDisplayed()
        compose.onNodeWithContentDescription("Volver").assertIsDisplayed().performClick()
        assertTrue(back)
    }

    @Test
    fun retenciones_filaConNombreYTasaYVolver() {
        compose.setContent {
            RetentionsScreen(
                retentions = listOf(
                    RetentionConfigEntity(
                        id = "r1", userId = "u1", name = "ICA",
                        ratePercent = "4.0", appliesTo = "SERVICIO",
                        createdAt = 1, updatedAt = 1,
                    ),
                ),
                onSave = { _, _ -> },
                onArchive = { _, _ -> },
                onBack = {},
            )
        }
        compose.onNodeWithText("ICA").assertIsDisplayed()
        compose.onNodeWithText("4.0% sobre SERVICIO").assertIsDisplayed()
        compose.onNodeWithContentDescription("Volver").assertIsDisplayed()
    }

    @Test
    fun versionOriginChip_etiquetaOrigen() {
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                VersionOriginChip(onServer = true)
                VersionOriginChip(onServer = false)
            }
        }
        compose.onNodeWithText("En servidor").assertIsDisplayed()
        compose.onNodeWithText("Solo en este dispositivo").assertIsDisplayed()
    }

    @Test
    fun dashboard_sinLogo_usaMarcaCotixGo() {
        compose.setContent {
            DashboardScreen(
                userName = "Tester",
                loading = false,
                items = dashboardItems(emptyList(), emptyList(), emptyList(), emptyList(), 20742L),
                todayEpochDay = 20742L,
                syncPending = 0,
                syncPaused = 0,
                boundEmail = "e2e@synthetic.local",
                onNewClient = {},
                onNewQuote = {},
                onNewJob = {},
                onNewAccount = {},
                onOpenQuote = {},
                onOpenJob = {},
                onOpenReport = {},
                onOpenAccount = {},
                onSyncAttention = {},
                onSettings = {},
                profileLogoRef = null,
            )
        }
        compose.onNodeWithContentDescription("CotixGo").assertIsDisplayed()
    }
}
