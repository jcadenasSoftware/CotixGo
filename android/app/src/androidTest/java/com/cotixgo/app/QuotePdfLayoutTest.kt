package com.cotixgo.app

import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cotixgo.app.data.AppliedRetentionSnapshot
import com.cotixgo.app.data.ClientSnapshot
import com.cotixgo.app.data.ProfileSnapshot
import com.cotixgo.app.data.QuoteLineSnapshot
import com.cotixgo.app.data.QuoteSnapshot
import com.cotixgo.app.ui.QuotePdfAdapter
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Render del PDF de cotización emitida: el adaptador produce al menos una
 * página, pagina sin perder líneas y tolera el bloque de emisor en cabecera
 * (descripción + información comercial) con cualquier combinación de datos.
 */
@RunWith(AndroidJUnit4::class)
class QuotePdfLayoutTest {

    private fun snapshot(
        lines: List<QuoteLineSnapshot>,
        profile: ProfileSnapshot = ProfileSnapshot(
            id = "p1",
            businessName = "Servicios Técnicos JC",
            description = "",
            commercialInfo = "",
            logoRef = null,
        ),
        client: ClientSnapshot = ClientSnapshot(
            id = "c1", name = "Cliente Demo", type = "EMPRESA",
            phone = "+57 300 111 2233", email = "c@d.test",
            address = "", notes = "", docType = "NIT", docNumber = "900.123.456-7",
        ),
        notes: String = "",
        retentions: List<AppliedRetentionSnapshot> = emptyList(),
    ) = QuoteSnapshot(
        version = 1,
        provisionalNumber = "CT-202612-001",
        title = "Mantenimiento preventivo anual",
        client = client,
        profile = profile,
        issueDate = "11 dic 2026",
        validityDays = 30,
        expiryDate = "10 ene 2027",
        currency = "COP",
        notes = notes,
        lines = lines,
        retentions = retentions,
        gross = "$ 100.000",
        totalRetained = "$ 0",
        net = "$ 100.000",
        savedAtEpochMs = 0L,
    )

    private fun line(desc: String) = QuoteLineSnapshot(
        conceptType = "SERVICIO", description = desc,
        quantity = "1", unit = "und", unitPrice = "$ 100.000",
        lineTotal = "$ 100.000",
    )

    /** Renderiza a un PdfDocument real y cuenta páginas por su marcador interno. */
    private fun renderPages(s: QuoteSnapshot): Int {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val adapter = QuotePdfAdapter(s, ctx)
        val doc = PdfDocument()
        val bytes = ByteArrayOutputStream().use { out ->
            adapter.renderTo(doc)
            doc.writeTo(out)
            doc.close()
            out.toByteArray()
        }
        val text = String(bytes)
        assertTrue("no es un PDF", text.startsWith("%PDF"))
        // Cada página emite un objeto "/Type /Page"; el índice "/Type /Pages"
        // no casa porque '\b' exige frontera de palabra tras "Page".
        return Regex("/Type /Page\\b").findAll(text).count()
    }

    @Test
    fun minimalQuote_rendersOnePage() {
        assertEquals(1, renderPages(snapshot(lines = listOf(line("Instalación")))))
    }

    @Test
    fun emptyQuote_rendersOnePage() {
        assertEquals(1, renderPages(snapshot(lines = emptyList())))
    }

    @Test
    fun issuerBlock_fitsInHeader() {
        val s = snapshot(
            lines = listOf(line("Visita técnica")),
            profile = ProfileSnapshot(
                id = "p1",
                businessName = "Joel Cadenas Soluciones Técnicas",
                description = "Servicios eléctricos y de climatización",
                commercialInfo = "NIT 900.123.456-7\nTel +57 300 111 2233\nhttps://ejemplo.test",
                logoRef = null,
            ),
        )
        assertEquals(1, renderPages(s))
    }

    @Test
    fun manyLines_paginateWithoutLoss() {
        val s = snapshot(
            lines = (1..80).map {
                line("Concepto $it — descripción larga que ocupa más de una línea envuelta en el documento emitido")
            },
            notes = "Condiciones comerciales de prueba.",
        )
        assertTrue(renderPages(s) >= 2)
    }

    @Test
    fun clientWithoutDocument_rendersInHeader() {
        val s = snapshot(
            lines = listOf(line("Instalación")),
            client = ClientSnapshot(
                id = "c2", name = "Cliente Sin Doc", type = "PERSONA",
                phone = "", email = "", address = "", notes = "",
            ),
        )
        assertEquals(1, renderPages(s))
    }

    @Test
    fun retentionsAndNotes_renderInFooter() {
        val s = snapshot(
            lines = listOf(line("Obra civil")),
            notes = "Pago contra entrega. Garantía de 12 meses.",
            retentions = listOf(
                AppliedRetentionSnapshot(
                    name = "ReteFuente", ratePercent = "4",
                    appliesTo = listOf("SERVICIO"),
                    base = "$ 100.000", amount = "$ 4.000",
                ),
            ),
        )
        assertEquals(1, renderPages(s))
    }
}
