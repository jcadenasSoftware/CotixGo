package com.cotixgo.app.data

import com.cotixgo.app.net.ApiClient
import com.cotixgo.app.net.ApiException
import com.cotixgo.app.net.str
import kotlinx.coroutines.flow.first

/**
 * Autenticación F3: registro e inicio de sesión por email/contraseña contra la
 * API local de desarrollo, recuperación por correo (mecanismo de prueba sin
 * envío real) y cambio de cuenta bajo la regla aprobada (reautenticación +
 * cola vacía + cero pendientes → limpiar y descargar; en caso contrario,
 * bloquear conservando los datos).
 *
 * Solo datos sintéticos: ninguna cuenta ni credencial real debe usarse hasta
 * que la protección local en reposo esté definida, implementada y verificada.
 */
class AuthRepository(
    private val db: AppDatabase,
    private val session: Session,
    private val sync: SyncRepository,
) {
    private val api get() = ApiClient(session.apiBaseUrl) { null }

    suspend fun register(name: String, email: String, password: String): String? {
        if (session.isBound) return "Ya hay una cuenta vinculada. Usa Cambiar de cuenta."
        return try {
            val res = api.register(
                name.trim(), email.trim(), password,
                localUserId = db.userDao().get()?.id,
            )
            sync.bindAccount(
                res.str("user_id") ?: return "Respuesta inválida del servidor.",
                email.trim(),
                res.str("token") ?: return "Respuesta inválida del servidor.",
            )
        } catch (e: ApiException) {
            e.message
        } catch (e: Exception) {
            connError()
        }
    }

    suspend fun login(email: String, password: String): String? {
        if (session.isBound) return "Ya hay una cuenta vinculada. Usa Cambiar de cuenta."
        return try {
            val res = api.login(email.trim(), password)
            val userId = res.str("user_id") ?: return "Respuesta inválida del servidor."
            val token = res.str("token") ?: return "Respuesta inválida del servidor."
            sync.bindAccount(userId, email.trim(), token)
        } catch (e: ApiException) {
            e.message
        } catch (e: Exception) {
            connError()
        }
    }

    /** Resultado de solicitar el código de recuperación: `accepted` indica
     *  que el servidor aceptó el pedido (respuesta 200 genérica) y la UI
     *  puede pasar a pedir el código; `message` es el texto a mostrar en
     *  cualquier caso. */
    data class RecoverOutcome(val accepted: Boolean, val message: String)

    /** Solicita el código de recuperación: la respuesta exitosa es siempre
     *  genérica (nunca revela si el correo está registrado). Si el servidor
     *  no tiene envío de correo configurado responde RECOVERY_UNAVAILABLE —
     *  mismo error para cualquier correo válido — y la UI no debe pasar a
     *  la pantalla del código: no se aceptó ninguna entrega. */
    suspend fun recover(email: String): RecoverOutcome = try {
        api.recover(email.trim())
        RecoverOutcome(true,
            "Si el correo está registrado, recibirás un código de un solo uso. Revisa tu bandeja e ingrésalo con tu nueva contraseña.")
    } catch (e: ApiException) {
        when (e.errorCode) {
            "RECOVERY_UNAVAILABLE" -> RecoverOutcome(false,
                "La recuperación por correo no está disponible temporalmente. Inténtalo más tarde.")
            else -> RecoverOutcome(false, e.message ?: "No se pudo procesar la recuperación.")
        }
    } catch (e: Exception) {
        RecoverOutcome(false, connError())
    }

    /** Restablece la contraseña con el código recibido por correo.
     *  null = éxito; texto = error legible sin revelar existencia de cuenta. */
    suspend fun resetPassword(email: String, code: String, password: String): String? = try {
        api.resetPassword(email.trim(), code.trim(), password)
        null
    } catch (e: ApiException) {
        when (e.errorCode) {
            "RESET_TOO_MANY_ATTEMPTS" -> "Demasiados intentos; solicita un código nuevo."
            "RESET_EXPIRED" -> "El código expiró; solicita uno nuevo."
            else -> e.message ?: "El código es inválido o ya no está vigente."
        }
    } catch (e: Exception) {
        connError()
    }

    /** Error de red honesto: si la compilación no tiene endpoint (release sin
     *  API_BASE_URL), lo dice; si hay URL configurada, es fallo de conexión. */
    private fun connError(): String =
        if (session.apiBaseUrl.isEmpty()) {
            "El servidor de producción no está configurado en esta compilación."
        } else {
            "Sin conexión con el servidor local."
        }

    /**
     * Cambio de cuenta (regla aprobada): reautenticación de la cuenta actual,
     * verificación de cola vacía y cero entidades pendientes; solo entonces
     * limpiar la copia local y entrar con la cuenta nueva. Cualquier fallo
     * bloquea el cambio y conserva los datos locales.
     */
    suspend fun switchAccount(
        currentPassword: String,
        newEmail: String,
        newPassword: String,
        confirmed: Boolean,
    ): String? {
        val currentEmail = session.accountEmail ?: return "No hay cuenta vinculada."
        if (!confirmed) return "Se requiere confirmación explícita."
        // 1. Reautenticación de la cuenta actual.
        try {
            api.login(currentEmail, currentPassword)
        } catch (e: ApiException) {
            return "Reautenticación fallida: ${e.message}"
        } catch (e: Exception) {
            return connError() + " El cambio queda bloqueado."
        }
        // 2. Verificación de estado limpio.
        val blockers = sync.switchBlockers()
        val openConflicts = db.syncDao().observeConflicts().first().size
        if (openConflicts > 0) return "Cambio bloqueado: $openConflicts conflictos sin resolver."
        if (blockers.isNotEmpty()) return "Cambio bloqueado: ${blockers.joinToString("; ")}."
        // 3. Validar credenciales de la cuenta nueva antes de limpiar nada.
        val res = try {
            api.login(newEmail.trim(), newPassword)
        } catch (e: ApiException) {
            return "No se pudo entrar con la cuenta nueva: ${e.message}. Datos locales conservados."
        } catch (e: Exception) {
            return connError() + " El cambio queda bloqueado."
        }
        val userId = res.str("user_id") ?: return "Respuesta inválida del servidor."
        val token = res.str("token") ?: return "Respuesta inválida del servidor."
        if (userId == session.accountUserId) return "La cuenta nueva es la misma que la actual."
        // 4. Cerrar sesión antes de limpiar (una sincronización concurrente
        // no debe volver a persistir la sesión vieja sobre la copia limpia).
        session.clearSession()
        sync.wipeLocalData()
        // Tras el wipe la copia está vacía: bindAccount solo puede fallar por
        // un estado inconsistente; el error se propaga igualmente a la UI.
        return sync.bindAccount(userId, newEmail.trim(), token)
    }
}
