package com.cotixgo.app

import com.cotixgo.app.data.ClientSnapshot
import com.cotixgo.app.data.SnapshotJson
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ClientSnapshot ganó docType/docNumber para conservar el documento de
 * identidad del cliente en los documentos emitidos. Los snapshots ya
 * persistidos no los traen: deben decodificar con valores por defecto.
 */
class SnapshotJsonTest {

    @Test
    fun legacyClientSnapshot_decodesWithEmptyDocument() {
        val legacy = """
            {"id":"c1","name":"Industrias Andinas","type":"EMPRESA",
             "phone":"","email":"","address":"","notes":""}
        """.trimIndent()
        val decoded = SnapshotJson.json.decodeFromString(
            ClientSnapshot.serializer(), legacy,
        )
        assertEquals("", decoded.docType)
        assertEquals("", decoded.docNumber)
        assertEquals("Industrias Andinas", decoded.name)
    }

    @Test
    fun clientSnapshot_roundTripPreservesDocument() {
        val snapshot = ClientSnapshot(
            id = "c1", name = "Persona Demo", type = "PERSONA",
            phone = "", email = "", address = "", notes = "",
            docType = "CC", docNumber = "1.234.567.890",
        )
        val decoded = SnapshotJson.json.decodeFromString(
            ClientSnapshot.serializer(), SnapshotJson.encodeClient(snapshot),
        )
        assertEquals(snapshot, decoded)
        assertEquals("CC", decoded.docType)
        assertEquals("1.234.567.890", decoded.docNumber)
    }
}
