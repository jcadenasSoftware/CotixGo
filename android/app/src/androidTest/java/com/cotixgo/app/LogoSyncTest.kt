package com.cotixgo.app

import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cotixgo.app.core.Ids
import com.cotixgo.app.core.nowEpochMillis
import com.cotixgo.app.data.AppDatabase
import com.cotixgo.app.data.AppRepository
import com.cotixgo.app.data.EntityTypes
import com.cotixgo.app.data.LogoStore
import com.cotixgo.app.data.ProfileEntity
import com.cotixgo.app.data.Session
import com.cotixgo.app.data.SyncRepository
import com.cotixgo.app.net.ApiClient
import com.cotixgo.app.net.SyncApi
import com.cotixgo.app.net.intOr
import com.cotixgo.app.net.str
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/**
 * Canal binario del logo del perfil: la referencia (`logo_<uuid>.<ext>`)
 * viaja en el payload JSON del perfil y el archivo por /logos/upload|download.
 * Cobertura análoga a PhotoSyncTest para los casos documentados del ciclo:
 *
 * - subida solo tras metadato del perfil aceptado (última op resuelta DONE)
 *   y marca logoUploadDone por ref, sin resubidas en el siguiente ciclo;
 * - pull de un perfil con logoRef nuevo + descarga del binario;
 * - 404 del servidor → sin marca ni archivo, se reintenta en el próximo
 *   ciclo (los logos no tienen bandera "no disponible": el reintento es
 *   del siguiente sync; fetchLogoBinary es bajo demanda y sin ciclo);
 * - fallo de transporte → marca pendiente intacta para el próximo ciclo;
 * - cambio de logo → el archivo anterior permanece local (los snapshots
 *   históricos siguen resolviendo su referencia original);
 * - aislamiento: otra cuenta no descarga el logo ajeno.
 *
 * `FakeSyncApi` permite romper el push/pull por entidad e interceptar los
 * binarios; cuando no está scripted delega al backend local real
 * (php -S + MariaDB), igual que PhotoSyncTest/PausedOpResolutionTest.
 * Datos sintéticos y mismo aislamiento D2: BD/prefs con prefijo e2e-,
 * logos bajo filesDir/logos/<ref único> borrados en tearDown.
 */
@RunWith(AndroidJUnit4::class)
class LogoSyncTest {

    private lateinit var db: AppDatabase
    private lateinit var session: Session
    private lateinit var sync: SyncRepository
    private lateinit var repo: AppRepository
    private lateinit var fake: FakeSyncApi
    private lateinit var real: ApiClient
    private lateinit var dbPath: String
    private lateinit var prefsName: String
    private lateinit var prodBefore: Map<String, String?>
    private val createdLogoFiles = mutableListOf<File>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** push/pull por separado: scripted → determinista; si no, backend real. */
    private class FakeSyncApi(private val real: SyncApi) : SyncApi {
        var scriptedPush = false
        var scriptedPull = false
        val pushedOps = mutableListOf<JsonObject>()
        var respond: (JsonObject) -> JsonObject = { applied(it) }
        var pullChanges = mutableListOf<JsonObject>()
        var photoUploads = 0
        var photoDownloads = 0
        var logoUploadHook: (suspend (String, ByteArray) -> JsonObject)? = null
        var logoDownloadHook: (suspend (String) -> ByteArray?)? = null
        var logoUploads = 0
        var logoDownloads = 0

        override suspend fun push(deviceId: String, operations: List<JsonObject>): JsonObject {
            if (!scriptedPush) return real.push(deviceId, operations)
            pushedOps += operations
            return buildJsonObject {
                put("results", JsonArray(operations.map { respond(it) }))
            }
        }

        override suspend fun pull(cursor: Long): JsonObject {
            if (!scriptedPull) return real.pull(cursor)
            val out = pullChanges.toList()
            pullChanges.clear()
            return buildJsonObject {
                put("changes", JsonArray(out))
                put("next_cursor", cursor + out.size + 1)
            }
        }

        override suspend fun uploadPhoto(photoId: String, bytes: ByteArray): JsonObject {
            photoUploads++
            return real.uploadPhoto(photoId, bytes)
        }

        override suspend fun downloadPhoto(photoId: String): ByteArray? {
            photoDownloads++
            return real.downloadPhoto(photoId)
        }

        override suspend fun uploadLogo(ref: String, bytes: ByteArray): JsonObject {
            logoUploads++
            return logoUploadHook?.invoke(ref, bytes) ?: real.uploadLogo(ref, bytes)
        }

        override suspend fun downloadLogo(ref: String): ByteArray? {
            logoDownloads++
            return logoDownloadHook?.invoke(ref) ?: real.downloadLogo(ref)
        }

        fun sentFor(entityType: String, entityId: String): List<JsonObject> =
            pushedOps.filter {
                it.str("entity_type") == entityType && it.str("entity_id") == entityId
            }

        companion object {
            fun applied(op: JsonObject, serverState: JsonObject? = null): JsonObject =
                buildJsonObject {
                    put("operation_id", op.str("operation_id"))
                    put("status", "APPLIED")
                    put("entity_id", op.str("entity_id"))
                    put("server_version", op.intOr("base_server_version") + 1)
                    serverState?.let { put("server_state", it) }
                }

            fun rejected(op: JsonObject, code: String): JsonObject = buildJsonObject {
                put("operation_id", op.str("operation_id"))
                put("status", "REJECTED")
                put("code", code)
                put("entity_id", op.str("entity_id"))
            }
        }
    }

    private fun newDb(name: String) = Room.databaseBuilder(ctx, AppDatabase::class.java, name).build()

    @Before
    fun setUp() = runBlocking {
        prodBefore = TestIsolation.snapshotProd(ctx)
        dbPath = TestIsolation.name("e2e-logos-${Ids.new()}.db")
        prefsName = TestIsolation.name("e2e-logos-session-${Ids.new().take(8)}")
        db = newDb(dbPath)
        // Backend local (php -S): emulador → 10.0.2.2; dispositivo físico →
        // pasar -e backend_url http://127.0.0.1:8080 con `adb reverse`.
        val baseUrl = InstrumentationRegistry.getArguments()
            .getString("backend_url") ?: "http://10.0.2.2:8080"
        session = Session(ctx, db, prefsName).apply {
            apiBaseUrl = baseUrl
            clearSession()
        }
        real = ApiClient(session.apiBaseUrl) { session.token }
        fake = FakeSyncApi(real)
        sync = SyncRepository(db, session, apiOverride = fake)
        repo = AppRepository(db, sync)
        repo.completeOnboarding("Logos Bot", "Perfil Logos")
        val email = "e2e-${Ids.new().take(8)}@synthetic.local"
        val res = real.register("Logos Bot", email, "synthetic-pass-123",
            localUserId = db.userDao().get()!!.id)
        assertNull(sync.bindAccount(res.str("user_id")!!, email, res.str("token")!!))
    }

    @After
    fun tearDown() {
        db.close()
        createdLogoFiles.forEach { it.delete() }
        TestIsolation.deleteDb(ctx, dbPath)
        TestIsolation.deletePrefs(ctx, prefsName)
        TestIsolation.assertProdUntouched(ctx, prodBefore)
    }

    /** PNG sintético real (válido para BitmapFactory y getimagesize). */
    private fun syntheticPng(seed: Int): ByteArray {
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.rgb(seed, 120, 200))
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    /** Logo local como lo deja LogoStore.import: archivo nuevo bajo filesDir/logos. */
    private fun seedLocalLogo(bytes: ByteArray): String {
        val ref = "logo_${Ids.new()}.png"
        val f = File(LogoStore.dir(ctx), ref)
        f.writeBytes(bytes)
        createdLogoFiles += f
        return ref
    }

    /** Registra para limpieza un ref cuyo archivo llegará por descarga remota. */
    private fun trackRemoteLogo(ref: String) {
        LogoStore.file(ctx, ref)?.let { createdLogoFiles += it }
    }

    private suspend fun profile(): ProfileEntity =
        db.profileDao().observeForUser(session.accountUserId!!).first().first()

    /** Payload de perfil como lo emite SyncPayloads.profile (visto por pull). */
    private fun profilePayload(p: ProfileEntity, logoRef: String?) = buildJsonObject {
        put("id", p.id); put("userId", p.userId); put("businessName", p.businessName)
        put("description", p.description); put("commercialInfo", p.commercialInfo)
        put("logoRef", logoRef); put("vigenciaDias", p.vigenciaDias)
        put("createdAt", p.createdAt); put("updatedAt", nowEpochMillis())
    }

    private fun pullChange(entityType: String, entityId: String, sv: Int, payload: JsonObject) =
        buildJsonObject {
            put("entity_type", entityType); put("entity_id", entityId)
            put("server_version", sv); put("server_seq", sv)
            put("payload", payload)
        }

    // ---------- Subida ----------

    @Test
    fun upload_afterProfileAccepted_marksDoneAndRoundTrips() = runBlocking {
        val bytes = syntheticPng(20)
        val ref = seedLocalLogo(bytes)
        repo.setProfileLogo(profile().id, ref)

        sync.syncNow() // metadato perfil real → binario real

        assertTrue("binario marcado como subido", session.logoUploadDone(ref))
        assertTrue(fake.logoUploads >= 1)
        // Round-trip contra el backend real: el servidor devuelve lo subido.
        assertEquals(bytes.toList(), real.downloadLogo(ref)!!.toList())
        // El ciclo exitoso deja marca de "última sincronización" visible en UI.
        assertTrue("lastSyncAt marcado tras ciclo exitoso", session.lastSyncAt > 0)

        val uploads = fake.logoUploads
        sync.syncNow() // ya sincronizado: no vuelve a subir
        assertEquals(uploads, fake.logoUploads)
    }

    @Test
    fun lastSyncAt_isScopedToBoundAccount_survivesRebind() = runBlocking {
        // Un ciclo exitoso marca la fecha para la cuenta vinculada.
        val ref = seedLocalLogo(syntheticPng(41))
        repo.setProfileLogo(profile().id, ref)
        sync.syncNow()
        val marked = session.lastSyncAt
        assertTrue("ciclo exitoso marca lastSyncAt", marked > 0)
        val uid = session.accountUserId!!
        val tok = session.token

        // Otra identidad vinculada: la fecha de la cuenta anterior no se
        // muestra (la marca vive bajo la clave de su cuenta).
        session.accountUserId = "e2e-other-user"
        assertEquals("fecha ajena nunca visible", 0L, session.lastSyncAt)

        // Cerrar sesión y re-entrar a la MISMA cuenta: fecha conservada.
        session.clearSession()
        assertEquals("sin cuenta vinculada: sin fecha", 0L, session.lastSyncAt)
        session.accountUserId = uid
        session.token = tok
        assertEquals(marked, session.lastSyncAt)
    }

    @Test
    fun upload_neverRuns_whileProfileOpUnresolved() = runBlocking {
        val bytes = syntheticPng(30)
        val ref = seedLocalLogo(bytes)
        repo.setProfileLogo(profile().id, ref)

        fake.scriptedPush = true
        fake.respond = { op ->
            if (op.str("entity_type") == EntityTypes.PROFILE) {
                FakeSyncApi.rejected(op, "REJECTED")
            } else {
                FakeSyncApi.applied(op)
            }
        }
        sync.syncNow()

        assertEquals("binario no se intentó sin metadato aceptado", 0, fake.logoUploads)
        assertFalse(session.logoUploadDone(ref))
        assertTrue("archivo local conservado", LogoStore.exists(ctx, ref))

        // Recuperación real: «Reintentar» sobre la pausada la reemite como
        // op nueva (los rechazos ordinarios están memorizados); las ops
        // posteriores de la entidad esperaban en cola (entity_queue).
        fake.scriptedPush = false
        val pausedOp = db.syncDao().allOpsForEntity(EntityTypes.PROFILE, profile().id)
            .first { it.state == "PAUSED" }
        assertNull(sync.retryPaused(pausedOp.opId))
        sync.syncNow()

        assertTrue(session.logoUploadDone(ref))
        assertEquals(bytes.toList(), real.downloadLogo(ref)!!.toList())
    }

    @Test
    fun upload_transportFailure_keepsPendingAndFile_retrySucceeds() = runBlocking {
        val bytes = syntheticPng(40)
        val ref = seedLocalLogo(bytes)
        repo.setProfileLogo(profile().id, ref)

        var fail = true
        fake.logoUploadHook = { r, b ->
            if (fail) { fail = false; throw IOException("red caída simulada") }
            real.uploadLogo(r, b)
        }
        sync.syncNow() // metadato aplica; binario falla

        assertFalse("fallo dejó la marca pendiente para reintento", session.logoUploadDone(ref))
        assertTrue(LogoStore.exists(ctx, ref))

        fake.logoUploadHook = null
        sync.syncNow() // reintento automático del próximo ciclo

        assertTrue(session.logoUploadDone(ref))
        assertEquals(bytes.toList(), real.downloadLogo(ref)!!.toList())
    }

    // ---------- Descarga (segundo dispositivo de la misma cuenta) ----------

    @Test
    fun pull_newProfileWithLogo_downloadsBinary() = runBlocking {
        sync.syncNow() // perfil + cuenta en el servidor

        // "Otro dispositivo" de la cuenta: perfil NUEVO con logoRef — llega
        // por pull sin ninguna operación local → se considera aceptado.
        val remoteBytes = syntheticPng(50)
        val refB = "logo_${Ids.new()}.png"
        real.uploadLogo(refB, remoteBytes)
        trackRemoteLogo(refB)

        val newProfileId = Ids.new()
        val now = nowEpochMillis()
        val payload = buildJsonObject {
            put("id", newProfileId); put("userId", session.accountUserId)
            put("businessName", "Perfil Remoto"); put("description", "")
            put("commercialInfo", ""); put("logoRef", refB)
            put("createdAt", now); put("updatedAt", now)
        }
        fake.scriptedPull = true
        fake.pullChanges += pullChange(EntityTypes.PROFILE, newProfileId, 1, payload)
        sync.syncNow()

        val pulled = db.profileDao().get(newProfileId)!!
        assertEquals(refB, pulled.logoRef)
        assertFalse(pulled.pendingSync)
        assertTrue("binario descargado", LogoStore.exists(ctx, refB))
        assertEquals(remoteBytes.toList(), LogoStore.bytes(ctx, refB)!!.toList())
        assertTrue(session.logoUploadDone(refB))
    }

    @Test
    fun pull_missingBinary_notMarkedThen_succeedsAfterUpload() = runBlocking {
        sync.syncNow()

        // El pull trae un logoRef cuyo binario aún no está en el servidor.
        val refB = "logo_${Ids.new()}.png"
        trackRemoteLogo(refB)
        val p = profile()
        fake.scriptedPull = true
        fake.pullChanges += pullChange(
            EntityTypes.PROFILE, p.id, p.serverVersion + 1, profilePayload(p, refB))
        sync.syncNow()

        assertEquals(refB, profile().logoRef)
        assertFalse("404 del ciclo no marca ni deja archivo", session.logoUploadDone(refB))
        assertFalse(LogoStore.exists(ctx, refB))
        assertTrue(fake.logoDownloads >= 1)

        // El otro dispositivo termina de subir; el próximo ciclo reintenta
        // (los logos no tienen estado "no disponible": se reintenta siempre).
        val remoteBytes = syntheticPng(60)
        real.uploadLogo(refB, remoteBytes)
        fake.scriptedPull = false
        sync.syncNow()

        assertTrue(session.logoUploadDone(refB))
        assertTrue(LogoStore.exists(ctx, refB))
        assertEquals(remoteBytes.toList(), LogoStore.bytes(ctx, refB)!!.toList())
    }

    // ---------- Descarga bajo demanda (snapshots históricos) ----------

    @Test
    fun fetchLogoBinary_unknownRef_returnsFalse_thenRecovers() = runBlocking {
        sync.syncNow()
        val ref = "logo_${Ids.new()}.png"
        trackRemoteLogo(ref)

        // 404: no disponible, determinista, sin ciclo de reintentos propio.
        assertFalse(repo.fetchLogo(ref))
        assertFalse(repo.fetchLogo(ref))
        assertFalse(LogoStore.exists(ctx, ref))
        val downloads = fake.logoDownloads
        sync.syncNow() // refs que no están en el perfil no las busca el ciclo
        assertEquals(downloads, fake.logoDownloads)

        // El otro dispositivo sube el binario; el reintento explícito funciona.
        val bytes = syntheticPng(70)
        real.uploadLogo(ref, bytes)
        assertTrue(repo.fetchLogo(ref))
        assertTrue(LogoStore.exists(ctx, ref))
        assertEquals(bytes.toList(), LogoStore.bytes(ctx, ref)!!.toList())
    }

    // ---------- Cambio de logo ----------

    @Test
    fun logoChange_oldFileKept_newOneDownloads() = runBlocking {
        val refA = seedLocalLogo(syntheticPng(80))
        repo.setProfileLogo(profile().id, refA)
        sync.syncNow()
        assertTrue(session.logoUploadDone(refA))

        // "Otro dispositivo" cambia el logo → pull con refB + binario sembrado.
        val refB = "logo_${Ids.new()}.png"
        val bytesB = syntheticPng(90)
        real.uploadLogo(refB, bytesB)
        trackRemoteLogo(refB)
        val p = profile()
        fake.scriptedPull = true
        fake.pullChanges += pullChange(
            EntityTypes.PROFILE, p.id, p.serverVersion + 1, profilePayload(p, refB))
        sync.syncNow()

        assertEquals(refB, profile().logoRef)
        assertTrue(LogoStore.exists(ctx, refB))
        assertEquals(bytesB.toList(), LogoStore.bytes(ctx, refB)!!.toList())
        // El anterior permanece: snapshots antiguos resuelven su referencia.
        assertTrue("logo anterior conservado", LogoStore.exists(ctx, refA))
    }

    // ---------- Aislamiento entre cuentas ----------

    @Test
    fun crossAccount_cannotDownload_otherAccountLogo() = runBlocking {
        val bytes = syntheticPng(100)
        val ref = seedLocalLogo(bytes)
        repo.setProfileLogo(profile().id, ref)
        sync.syncNow()
        assertNotNull("la cuenta propia sí descarga su logo", real.downloadLogo(ref))

        // Segunda cuenta sintética en el mismo backend desechable.
        val res2 = real.register("Otro Bot", "e2e-${Ids.new().take(8)}@synthetic.local",
            "synthetic-pass-123", localUserId = Ids.new())
        val other = ApiClient(session.apiBaseUrl) { res2.str("token") }

        assertNull("otra cuenta no puede descargar el logo ajeno",
            other.downloadLogo(ref))
        // El archivo de la cuenta original sigue sirviendo correctamente.
        assertEquals(bytes.toList(), real.downloadLogo(ref)!!.toList())
    }
}
