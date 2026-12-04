package com.cotixgo.app

import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cotixgo.app.core.ClientInput
import com.cotixgo.app.core.ClientType
import com.cotixgo.app.core.Ids
import com.cotixgo.app.core.JobStatus
import com.cotixgo.app.core.nowEpochMillis
import com.cotixgo.app.data.AppDatabase
import com.cotixgo.app.data.AppRepository
import com.cotixgo.app.data.EntityTypes
import com.cotixgo.app.data.JobInput
import com.cotixgo.app.data.PhotoStore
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
 * Canal binario de fotos de trabajo (evidencia F4): metadatos por el sync
 * ordinario y el archivo por /photos/upload|download una vez aceptado el
 * metadato. Cobertura que el repo no preservaba:
 *
 * - subida solo tras metadato aceptado (pendingSync=0) y marca fileSynced;
 * - pull del metadato + descarga del binario (simulación de segundo
 *   dispositivo de la misma cuenta);
 * - 404 del servidor → "no disponible" sin reintentos infinitos, y
 *   recuperación solo por reintento explícito;
 * - fallo de transporte → banderas intactas para el próximo ciclo;
 * - tombstone local → borrado propagado al servidor y su binario;
 * - tombstone remoto → archivo local eliminado, fila conservada.
 *
 * `FakeSyncApi` permite romper el push/pull por entidad e interceptar los
 * binarios; cuando no está scripted delega al backend local real
 * (php -S + MariaDB), igual que PausedOpResolutionTest. Datos sintéticos
 * y mismo aislamiento D2: BD/prefs con prefijo e2e-, fotos bajo
 * filesDir/photos/<jobId sintético> borradas en tearDown.
 */
@RunWith(AndroidJUnit4::class)
class PhotoSyncTest {

    private lateinit var db: AppDatabase
    private lateinit var session: Session
    private lateinit var sync: SyncRepository
    private lateinit var repo: AppRepository
    private lateinit var fake: FakeSyncApi
    private lateinit var real: ApiClient
    private lateinit var dbPath: String
    private lateinit var prefsName: String
    private lateinit var prodBefore: Map<String, String?>
    private val createdJobDirs = mutableListOf<File>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** push/pull por separado: scripted → determinista; si no, backend real. */
    private class FakeSyncApi(private val real: SyncApi) : SyncApi {
        var scriptedPush = false
        var scriptedPull = false
        val pushedOps = mutableListOf<JsonObject>()
        var respond: (JsonObject) -> JsonObject = { applied(it) }
        var pullChanges = mutableListOf<JsonObject>()
        var photoUploadHook: (suspend (String, ByteArray) -> JsonObject)? = null
        var photoDownloadHook: (suspend (String) -> ByteArray?)? = null
        var photoUploads = 0
        var photoDownloads = 0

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
            return photoUploadHook?.invoke(photoId, bytes) ?: real.uploadPhoto(photoId, bytes)
        }

        override suspend fun downloadPhoto(photoId: String): ByteArray? {
            photoDownloads++
            return photoDownloadHook?.invoke(photoId) ?: real.downloadPhoto(photoId)
        }

        override suspend fun uploadLogo(ref: String, bytes: ByteArray): JsonObject =
            real.uploadLogo(ref, bytes)

        override suspend fun downloadLogo(ref: String): ByteArray? =
            real.downloadLogo(ref)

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
        dbPath = TestIsolation.name("e2e-photos-${Ids.new()}.db")
        prefsName = TestIsolation.name("e2e-photos-session-${Ids.new().take(8)}")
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
        repo.completeOnboarding("Fotos Bot", "Perfil Fotos")
        val email = "e2e-${Ids.new().take(8)}@synthetic.local"
        val res = real.register("Fotos Bot", email, "synthetic-pass-123",
            localUserId = db.userDao().get()!!.id)
        assertNull(sync.bindAccount(res.str("user_id")!!, email, res.str("token")!!))
    }

    @After
    fun tearDown() {
        db.close()
        createdJobDirs.forEach { it.deleteRecursively() }
        TestIsolation.deleteDb(ctx, dbPath)
        TestIsolation.deletePrefs(ctx, prefsName)
        TestIsolation.assertProdUntouched(ctx, prodBefore)
    }

    /** JPEG sintético real (válido para BitmapFactory y getimagesize). */
    private fun syntheticJpeg(name: String): File {
        val bmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.rgb(20, 120, 200))
        val f = File(ctx.cacheDir, name)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return f
    }

    /** Trabajo propio EN_PROCESO (requisito de saveJobPhoto) + registro del dir. */
    private suspend fun seedJobEnProceso(): String {
        repo.saveClient(ClientInput(type = ClientType.PERSONA, name = "Cliente Fotos"))
        val client = db.clientDao().observeForUser(session.accountUserId!!).first().first()
        val profile = db.profileDao().observeForUser(session.accountUserId!!).first().first()
        val jobId = repo.saveJob(JobInput(clientId = client.id, profileId = profile.id))!!
        assertNull(repo.setJobStatus(jobId, JobStatus.EN_PROCESO))
        createdJobDirs += PhotoStore.dir(ctx, jobId)
        return jobId
    }

    /** Entidad job_photo sembrada en el servidor (metadato real, binario opcional). */
    private suspend fun seedRemotePhoto(jobId: String, bytes: ByteArray?): Pair<String, JsonObject> {
        val photoId = Ids.new()
        val now = nowEpochMillis()
        val payload = buildJsonObject {
            put("id", photoId); put("jobId", jobId); put("fileName", "$photoId.jpg")
            put("deleted", false); put("createdAt", now); put("updatedAt", now)
        }
        val op = buildJsonObject {
            put("operation_id", Ids.new()); put("entity_type", EntityTypes.JOB_PHOTO)
            put("entity_id", photoId); put("type", "upsert")
            put("base_server_version", 0); put("payload", payload)
        }
        val res = real.push(session.deviceId, listOf(op))
        val r0 = res["results"]?.jsonArray?.get(0)?.jsonObject
        assertEquals("APPLIED", r0?.str("status"))
        if (bytes != null) real.uploadPhoto(photoId, bytes)
        return photoId to payload
    }

    private fun pullChange(entityType: String, entityId: String, sv: Int, payload: JsonObject) =
        buildJsonObject {
            put("entity_type", entityType); put("entity_id", entityId)
            put("server_version", sv); put("server_seq", sv)
            put("payload", payload)
        }

    // ---------- Subida ----------

    @Test
    fun upload_afterMetadataAccepted_marksSyncedAndRoundTrips() = runBlocking {
        val jobId = seedJobEnProceso()
        val photoId = repo.saveJobPhoto(ctx, jobId, syntheticJpeg("cap1.jpg"))!!
        val localBytes = PhotoStore.fileBytes(ctx, db.jobPhotoDao().get(photoId)!!)!!

        sync.syncNow() // push real → binario real

        val photo = db.jobPhotoDao().get(photoId)!!
        assertFalse("metadato ya sincronizado", photo.pendingSync)
        assertTrue("binario subido", photo.fileSynced)
        assertTrue(photo.fileReady)
        assertTrue(fake.photoUploads >= 1)
        // Round-trip contra el backend real: el servidor devuelve lo subido.
        assertEquals(localBytes.toList(), real.downloadPhoto(photoId)!!.toList())

        val uploads = fake.photoUploads
        sync.syncNow() // ya sincronizado: no vuelve a subir
        assertEquals(uploads, fake.photoUploads)
    }

    @Test
    fun upload_neverRuns_beforeMetadataAccepted() = runBlocking {
        val jobId = seedJobEnProceso()
        val photoId = repo.saveJobPhoto(ctx, jobId, syntheticJpeg("cap2.jpg"))!!

        fake.scriptedPush = true
        fake.respond = { op ->
            if (op.str("entity_type") == EntityTypes.JOB_PHOTO) {
                FakeSyncApi.rejected(op, "INTERNAL_ERROR")
            } else {
                FakeSyncApi.applied(op)
            }
        }
        sync.syncNow()

        val photo = db.jobPhotoDao().get(photoId)!!
        assertTrue("metadato sigue pendiente", photo.pendingSync)
        assertEquals("binario no se intentó sin metadato aceptado", 0, fake.photoUploads)
        assertTrue(photo.fileReady) // el archivo local se conserva para el reintento
        assertTrue(PhotoStore.file(ctx, photo).exists())
    }

    @Test
    fun upload_transportFailure_keepsFlagsAndLocalFile_retrySucceeds() = runBlocking {
        val jobId = seedJobEnProceso()
        val photoId = repo.saveJobPhoto(ctx, jobId, syntheticJpeg("cap3.jpg"))!!
        val localBytes = PhotoStore.fileBytes(ctx, db.jobPhotoDao().get(photoId)!!)!!

        var fail = true
        fake.photoUploadHook = { id, bytes ->
            if (fail) { fail = false; throw IOException("red caída simulada") }
            real.uploadPhoto(id, bytes)
        }
        sync.syncNow() // metadato aplica; binario falla

        var photo = db.jobPhotoDao().get(photoId)!!
        assertFalse(photo.pendingSync)
        assertFalse("fallo dejó fileSynced=0 para reintento", photo.fileSynced)
        assertTrue(photo.fileReady)
        assertTrue(PhotoStore.file(ctx, photo).exists())

        fake.photoUploadHook = null
        sync.syncNow() // reintento automático del próximo ciclo

        photo = db.jobPhotoDao().get(photoId)!!
        assertTrue(photo.fileSynced)
        assertEquals(localBytes.toList(), real.downloadPhoto(photoId)!!.toList())
    }

    // ---------- Descarga (segundo dispositivo de la misma cuenta) ----------

    @Test
    fun pull_newPhotoMetadata_downloadsBinary() = runBlocking {
        val jobId = seedJobEnProceso()
        sync.syncNow() // el Trabajo existe en el servidor (dependencia)

        // "Otro dispositivo" de la cuenta: entidad + binario sembrados en el backend.
        val remoteBytes = syntheticJpeg("remote.jpg").let { val b = it.readBytes(); it.delete(); b }
        val (remoteId, payload) = seedRemotePhoto(jobId, remoteBytes)

        fake.scriptedPull = true
        fake.pullChanges += pullChange(EntityTypes.JOB_PHOTO, remoteId, 1, payload)
        sync.syncNow()

        val photo = db.jobPhotoDao().get(remoteId)!!
        assertFalse(photo.pendingSync)
        assertTrue("binario descargado", photo.fileReady)
        assertFalse(photo.fileUnavailable)
        assertEquals(remoteBytes.toList(), PhotoStore.fileBytes(ctx, photo)!!.toList())
        assertTrue(PhotoStore.file(ctx, photo).exists())
    }

    @Test
    fun pull_404_marksUnavailable_explicitRetryRecovers() = runBlocking {
        val jobId = seedJobEnProceso()
        sync.syncNow()

        // Entidad remota SIN binario (el otro dispositivo aún no lo subió).
        val (remoteId, payload) = seedRemotePhoto(jobId, bytes = null)

        fake.scriptedPull = true
        fake.pullChanges += pullChange(EntityTypes.JOB_PHOTO, remoteId, 1, payload)
        sync.syncNow()

        var photo = db.jobPhotoDao().get(remoteId)!!
        assertFalse(photo.fileReady)
        assertTrue("404 definitivo → no disponible", photo.fileUnavailable)
        val downloads = fake.photoDownloads
        sync.syncNow() // sin reintentos automáticos infinitos
        assertEquals(downloads, fake.photoDownloads)

        // El otro dispositivo termina de subir; el usuario reintenta explícito.
        repo.retryJobPhotoDownload(remoteId)
        real.uploadPhoto(remoteId,
            syntheticJpeg("late.jpg").let { val b = it.readBytes(); it.delete(); b })
        fake.photoDownloads = 0
        sync.syncNow()

        photo = db.jobPhotoDao().get(remoteId)!!
        assertTrue(photo.fileReady)
        assertFalse(photo.fileUnavailable)
        assertTrue(PhotoStore.file(ctx, photo).exists())
        assertTrue(fake.photoDownloads >= 1)
    }

    // ---------- Tombstones ----------

    @Test
    fun delete_pushesTombstone_andRemovesServerBinary() = runBlocking {
        val jobId = seedJobEnProceso()
        val photoId = repo.saveJobPhoto(ctx, jobId, syntheticJpeg("cap4.jpg"))!!
        sync.syncNow()
        assertNotNull(real.downloadPhoto(photoId))

        repo.deleteJobPhoto(ctx, photoId)
        var photo = db.jobPhotoDao().get(photoId)!!
        assertTrue(photo.deleted)
        assertFalse("archivo local borrado ya", PhotoStore.file(ctx, photo).exists())

        sync.syncNow() // el tombstone viaja y el servidor borra el binario

        photo = db.jobPhotoDao().get(photoId)!!
        assertTrue("la fila se conserva como tombstone", photo.deleted)
        assertFalse(photo.pendingSync)
        assertNull("el servidor ya no sirve el binario", real.downloadPhoto(photoId))
    }

    @Test
    fun pull_remoteTombstone_deletesLocalFileKeepsRow() = runBlocking {
        val jobId = seedJobEnProceso()
        val photoId = repo.saveJobPhoto(ctx, jobId, syntheticJpeg("cap5.jpg"))!!
        sync.syncNow()
        var photo = db.jobPhotoDao().get(photoId)!!
        assertTrue(PhotoStore.file(ctx, photo).exists())

        // El borrado llega de otro dispositivo por el pull.
        val prevSv = photo.serverVersion
        val tombstone = buildJsonObject {
            put("id", photoId); put("jobId", jobId); put("fileName", photo.fileName)
            put("deleted", true); put("createdAt", photo.createdAt)
            put("updatedAt", nowEpochMillis())
        }
        fake.scriptedPull = true
        fake.pullChanges += pullChange(EntityTypes.JOB_PHOTO, photoId, prevSv + 1, tombstone)
        sync.syncNow()

        photo = db.jobPhotoDao().get(photoId)!!
        assertTrue("la fila se conserva como tombstone", photo.deleted)
        assertEquals("versión remota aplicada", prevSv + 1, photo.serverVersion)
        assertFalse(photo.fileReady)
        assertFalse("el archivo local se eliminó", PhotoStore.file(ctx, photo).exists())
    }
}
