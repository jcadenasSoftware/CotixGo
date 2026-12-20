package com.cotixgo.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.cotixgo.app.data.ClientSnapshot
import com.cotixgo.app.data.CollectionAccountItemEntity
import com.cotixgo.app.data.ProfileSnapshot
import com.cotixgo.app.data.QuoteLineSnapshot
import com.cotixgo.app.data.QuoteSnapshot
import com.cotixgo.app.data.ReportSnapshot
import com.cotixgo.app.ui.CollectionPdfAdapter
import com.cotixgo.app.ui.CollectionPdfDoc
import com.cotixgo.app.ui.QuotePdfAdapter
import com.cotixgo.app.ui.ReportPdfAdapter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ClientPdfHeaderTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val profile = ProfileSnapshot("p", "Emisor Demo", "", "", null)
    private val short = ClientSnapshot(
        "c", "Cliente Demo", "EMPRESA", "+570000000", "info@example.test",
        "Calle Demo", "", "NIT", "900.000.111-2",
    )
    private val long = short.copy(
        name = "Compania de Mantenimiento Industrial y Servicios Especializados del Norte de Colombia S.A.S.",
        email = "correo" + "m".repeat(120) + "@example.test",
        address = "Sector Industrial ".repeat(10).trim(),
    )

    @Test fun shortClient() = verify(short, 1)
    @Test fun longClient() = verify(long, 1)
    @Test fun longWithoutDocument() = verify(long.copy(docType = "", docNumber = ""), 1)
    @Test fun legacyClient() = verify(short.copy(docType = "", docNumber = "", phone = "", email = "", address = ""), 1)
    @Test fun pageBreaksKeepAllRows() = verify(long, 80)
    @Test fun oversizedHeaderContinues() = verify(long.copy(name = "W".repeat(3400) + "FinNombre"), 3)

    private fun verify(client: ClientSnapshot, count: Int) {
        val labels = (1..count).map { "ROW${it.toString().padStart(3, '0')}X" }
        val quote = QuoteSnapshot(
            1, "COT-DEMO", "Prueba", client, profile, "2026-12-01", 30, "2026-12-31", "COP", "",
            labels.map { QuoteLineSnapshot("SERVICIO", it, "1", "u", "100", "100") },
            emptyList(), "100", "0", "100", 0L,
        )
        val report = ReportSnapshot(
            1, "INF-DEMO", null, client, profile, "Demo", "CLIENTE", labels.joinToString("\n"), emptyList(), 0L,
        )
        val items = labels.mapIndexed { i, label ->
            CollectionAccountItemEntity("i$i", "cc", i, "SERVICIO", label, "1", "u", "100", "100", 0L)
        }
        val collection = CollectionPdfDoc(
            "CC-DEMO", "PENDIENTE", "COP", "2026-12-01", null, client, profile,
            items, emptyList(), "100", "0", "100", "0", "100", "",
        )
        val renders: List<(PdfDocument) -> Unit> = listOf(
            QuotePdfAdapter(quote, ctx)::renderTo,
            CollectionPdfAdapter(collection, ctx)::renderTo,
            ReportPdfAdapter(report, ctx)::renderTo,
        )
        renders.forEachIndexed { index, render ->
            val file = File.createTempFile("header", ".pdf", ctx.cacheDir)
            try {
                val doc = PdfDocument()
                try {
                    render(doc)
                    file.outputStream().use { doc.writeTo(it) }
                } finally {
                    doc.close()
                }
                PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                    if (count == 1) assertEquals(1, renderer.pageCount) else assertTrue(renderer.pageCount > 1)
                    val text = buildString {
                        repeat(renderer.pageCount) { pageIndex ->
                            renderer.openPage(pageIndex).use { page ->
                                assertEquals(if (index == 2) 595 else 612, page.width)
                                assertEquals(if (index == 2) 842 else 792, page.height)
                                val bmp = Bitmap.createBitmap(page.width * 2, page.height * 2, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val strip = IntArray(90 * bmp.height)
                                bmp.getPixels(strip, 0, 90, bmp.width - 90, 0, 90, bmp.height)
                                assertTrue("right margin $index/$pageIndex", strip.all { it == Color.WHITE })
                                if (count == 1 && InstrumentationRegistry.getArguments().getString("exportHeaders") == "true") {
                                    val case = when (client) {
                                        short -> "short"
                                        long -> "long"
                                        else -> if (client.name == long.name) "long-legacy" else "legacy"
                                    }
                                    File(ctx.cacheDir, "header-$case-$index.png").outputStream().use {
                                        bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                                    }
                                }
                                bmp.recycle()
                                page.textContents.forEach { append(it.text) }
                            }
                        }
                    }.filterNot { it.isWhitespace() }
                        .replace("CLIENTE", "")
                        .replace("Cliente:", "")
                    val header = text.substringBefore(if (index == 2) "Emitido:" else "Conceptos")
                    assertTrue("name $index", header.contains(client.name.filterNot { it.isWhitespace() }))
                    if (client.docNumber.isEmpty()) {
                        assertFalse("unexpected document $index", header.contains("NIT"))
                        assertFalse(header.contains(short.docNumber))
                    } else {
                        assertTrue(header.contains("NIT" + client.docNumber))
                    }
                    assertFalse(header.contains("··"))
                    assertFalse(header.endsWith("·"))
                    if (index == 0) assertTrue(text.contains("Empresa"))
                    if (index == 1 && client.docNumber.isEmpty()) {
                        assertFalse(text.contains(client.name.filterNot { it.isWhitespace() } + "·"))
                        if (client.phone.isEmpty() && client.email.isEmpty() && client.address.isEmpty()) {
                            assertTrue(text.contains("ClienteDemoConceptos"))
                        }
                    }
                    if (index != 2) {
                        listOf(client.phone, client.email, client.address).filter { it.isNotBlank() }.forEach {
                            assertTrue(text.contains(it.filterNot { c -> c.isWhitespace() }))
                        }
                    } else {
                        assertTrue(text.contains("Paraelcliente"))
                    }
                    assertEquals(labels, Regex("ROW[0-9]{3}X").findAll(text).map { it.value }.toList())
                }
            } finally {
                file.delete()
            }
        }
    }
}
