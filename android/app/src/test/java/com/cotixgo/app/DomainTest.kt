package com.cotixgo.app

import com.cotixgo.app.core.ClientInput
import com.cotixgo.app.core.ClientType
import com.cotixgo.app.core.CollectionAccountStatus
import com.cotixgo.app.core.CollectionAccountTransitions
import com.cotixgo.app.core.Ids
import com.cotixgo.app.core.JobStatus
import com.cotixgo.app.core.JobTransitions
import com.cotixgo.app.core.ConsolidatedTransitions
import com.cotixgo.app.core.PaymentAssignmentStatus
import com.cotixgo.app.core.PaymentTargetKind
import com.cotixgo.app.core.PurchaseStatus
import com.cotixgo.app.core.PurchaseTransitions
import com.cotixgo.app.core.MovementType
import com.cotixgo.app.core.ReportStatus
import com.cotixgo.app.core.ReportTransitions
import com.cotixgo.app.core.availableForRefundOrAssign
import com.cotixgo.app.core.deriveAssignmentStatus
import com.cotixgo.app.core.deriveCollectionStatus
import com.cotixgo.app.core.isPositiveQuantity
import com.cotixgo.app.core.movementIsInbound
import com.cotixgo.app.core.normDecimal
import com.cotixgo.app.core.resolveDocumentCurrency
import com.cotixgo.app.core.paymentIsLive
import com.cotixgo.app.core.validateClient
import com.cotixgo.app.core.validateCollectionMethod
import com.cotixgo.app.core.validateMaterial
import com.cotixgo.app.core.validateOnboarding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class DomainTest {

    @Test
    fun `new ids are unique UUIDv4`() {
        val ids = (1..200).map { Ids.new() }.toSet()
        assertEquals(200, ids.size)
        ids.forEach {
            val uuid = UUID.fromString(it)
            assertEquals(it, uuid.toString())
            assertEquals(4, uuid.version())
            assertEquals(2, uuid.variant())
        }
    }

    @Test
    fun `client name is required`() {
        val input = ClientInput(type = ClientType.PERSONA, name = "  ")
        assertEquals("El nombre es obligatorio.", validateClient(input))
    }

    @Test
    fun `client requires document type and number`() {
        val base = ClientInput(type = ClientType.EMPRESA, name = "Constructora Norte")
        assertNotEquals(null, validateClient(base))
        assertNotEquals(null, validateClient(base.copy(docType = "NIT")))
        assertNotEquals(null, validateClient(base.copy(docNumber = "900.123.456")))
        assertNull(validateClient(base.copy(docType = "NIT", docNumber = "900.123.456")))
    }

    @Test
    fun `optional email must look like an address when present`() {
        fun client(email: String) = ClientInput(
            type = ClientType.PERSONA, name = "Ana",
            docType = "CC", docNumber = "1.234.567", email = email,
        )
        assertNotEquals(null, validateClient(client("sin-arroba")))
        assertNull(validateClient(client("ana@example.com")))
        assertNull(validateClient(client("")))
    }

    @Test
    fun `onboarding requires user and profile names`() {
        assertTrue(validateOnboarding("", "Perfil") != null)
        assertTrue(validateOnboarding("Joel", "  ") != null)
        assertNull(validateOnboarding("Joel", "Electricista Joel"))
    }

    // ---------- Moneda de documentos (cotizaciones y cuentas de cobro) ----------

    @Test
    fun `document currency uses main currency for new documents`() {
        assertEquals("USD", resolveDocumentCurrency(stored = null, mainCurrency = "USD"))
        assertEquals("COP", resolveDocumentCurrency(stored = null, mainCurrency = "COP"))
        assertEquals("EUR", resolveDocumentCurrency(stored = null, mainCurrency = "EUR"))
    }

    @Test
    fun `document currency falls back to COP when main is missing or invalid`() {
        assertEquals("COP", resolveDocumentCurrency(stored = null, mainCurrency = null))
        assertEquals("COP", resolveDocumentCurrency(stored = null, mainCurrency = ""))
        assertEquals("COP", resolveDocumentCurrency(stored = null, mainCurrency = "   "))
        assertEquals("COP", resolveDocumentCurrency(stored = null, mainCurrency = "ZZZ"))
        assertEquals("COP", resolveDocumentCurrency(stored = null, mainCurrency = "PESO"))
    }

    @Test
    fun `document currency preserves stored currency when editing`() {
        // Aunque la moneda principal cambió después de guardar el documento.
        assertEquals("USD", resolveDocumentCurrency(stored = "USD", mainCurrency = "COP"))
        assertEquals("EUR", resolveDocumentCurrency(stored = "EUR", mainCurrency = null))
        assertEquals("COP", resolveDocumentCurrency(stored = "COP", mainCurrency = "USD"))
        assertEquals("COP", resolveDocumentCurrency(stored = "COP", mainCurrency = "ZZZ"))
    }

    // ---------- Matriz de Trabajo aprobada (F4, docs/03 §6) ----------

    @Test
    fun `job transition matrix matches the approved F4 decision`() {
        // BORRADOR → PROGRAMADO | EN_PROCESO | CANCELADO
        assertTrue(JobTransitions.canTransition(JobStatus.BORRADOR, JobStatus.PROGRAMADO))
        assertTrue(JobTransitions.canTransition(JobStatus.BORRADOR, JobStatus.EN_PROCESO))
        assertTrue(JobTransitions.canTransition(JobStatus.BORRADOR, JobStatus.CANCELADO))
        assertFalse(JobTransitions.canTransition(JobStatus.BORRADOR, JobStatus.ENTREGADO))
        // PROGRAMADO → BORRADOR | EN_PROCESO | CANCELADO
        assertTrue(JobTransitions.canTransition(JobStatus.PROGRAMADO, JobStatus.BORRADOR))
        assertTrue(JobTransitions.canTransition(JobStatus.PROGRAMADO, JobStatus.EN_PROCESO))
        assertTrue(JobTransitions.canTransition(JobStatus.PROGRAMADO, JobStatus.CANCELADO))
        assertFalse(JobTransitions.canTransition(JobStatus.PROGRAMADO, JobStatus.ENTREGADO))
        // EN_PROCESO → ENTREGADO | CANCELADO
        assertTrue(JobTransitions.canTransition(JobStatus.EN_PROCESO, JobStatus.ENTREGADO))
        assertTrue(JobTransitions.canTransition(JobStatus.EN_PROCESO, JobStatus.CANCELADO))
        assertFalse(JobTransitions.canTransition(JobStatus.EN_PROCESO, JobStatus.PROGRAMADO))
        assertFalse(JobTransitions.canTransition(JobStatus.EN_PROCESO, JobStatus.BORRADOR))
        // Terminales: sin salida
        JobStatus.entries.forEach { to ->
            assertFalse(JobTransitions.canTransition(JobStatus.ENTREGADO, to))
            assertFalse(JobTransitions.canTransition(JobStatus.CANCELADO, to))
        }
    }

    @Test
    fun `job terminals are not editable`() {
        assertTrue(JobTransitions.isEditable(JobStatus.BORRADOR))
        assertTrue(JobTransitions.isEditable(JobStatus.PROGRAMADO))
        assertTrue(JobTransitions.isEditable(JobStatus.EN_PROCESO))
        assertFalse(JobTransitions.isEditable(JobStatus.ENTREGADO))
        assertFalse(JobTransitions.isEditable(JobStatus.CANCELADO))
    }

    @Test
    fun `programado requires execution address`() {
        assertNotNull(
            JobTransitions.canTransitionWith(JobStatus.BORRADOR, JobStatus.PROGRAMADO, ""),
        )
        assertNull(
            JobTransitions.canTransitionWith(JobStatus.BORRADOR, JobStatus.PROGRAMADO, "Calle 1"),
        )
        // EN_PROCESO directo no la exige (la regla es solo al PROGRAMADO)
        assertNull(
            JobTransitions.canTransitionWith(JobStatus.BORRADOR, JobStatus.EN_PROCESO, ""),
        )
    }

    // ---------- Matriz de Informe aprobada (F5, docs/03 §6) ----------

    @Test
    fun `report transition matrix matches the approved F5 decision`() {
        // BORRADOR → EMITIDO (emisión)
        assertTrue(ReportTransitions.canTransition(ReportStatus.BORRADOR, ReportStatus.EMITIDO))
        // EMITIDO → BORRADOR (corrección: reabre el borrador; la re-emisión
        // crea una versión nueva enlazada)
        assertTrue(ReportTransitions.canTransition(ReportStatus.EMITIDO, ReportStatus.BORRADOR))
        // Mismo estado permitido (archivar/actualizar sin transición)
        assertTrue(ReportTransitions.canTransition(ReportStatus.BORRADOR, ReportStatus.BORRADOR))
        assertTrue(ReportTransitions.canTransition(ReportStatus.EMITIDO, ReportStatus.EMITIDO))
    }

    @Test
    fun `report is editable only in BORRADOR`() {
        assertTrue(ReportTransitions.isEditable(ReportStatus.BORRADOR))
        assertFalse(ReportTransitions.isEditable(ReportStatus.EMITIDO))
    }

    // ---------- Reglas de Cuenta de Cobro y Pago (F6, docs/03 §6) ----------

    @Test
    fun `collection account editable only when PENDIENTE without applied payments`() {
        val zero = "0.00".toBigDecimal()
        val some = "50.00".toBigDecimal()
        assertTrue(CollectionAccountTransitions.isEditable(CollectionAccountStatus.PENDIENTE, zero))
        assertFalse(CollectionAccountTransitions.isEditable(CollectionAccountStatus.PENDIENTE, some))
        assertFalse(CollectionAccountTransitions.isEditable(CollectionAccountStatus.PARCIAL, zero))
        assertFalse(CollectionAccountTransitions.isEditable(CollectionAccountStatus.PAGADA, zero))
        assertFalse(CollectionAccountTransitions.isEditable(CollectionAccountStatus.CANCELADA, zero))
    }

    @Test
    fun `collection account cancellable only without applied payments`() {
        val zero = "0.00".toBigDecimal()
        val some = "10.00".toBigDecimal()
        assertTrue(CollectionAccountTransitions.canCancel(CollectionAccountStatus.PENDIENTE, zero))
        assertFalse(CollectionAccountTransitions.canCancel(CollectionAccountStatus.PENDIENTE, some))
        assertFalse(CollectionAccountTransitions.canCancel(CollectionAccountStatus.PARCIAL, zero))
        assertFalse(CollectionAccountTransitions.canCancel(CollectionAccountStatus.CANCELADA, zero))
    }

    @Test
    fun `collection account receives payments only while alive`() {
        assertTrue(CollectionAccountTransitions.canReceivePayments(CollectionAccountStatus.PENDIENTE))
        assertTrue(CollectionAccountTransitions.canReceivePayments(CollectionAccountStatus.PARCIAL))
        assertFalse(CollectionAccountTransitions.canReceivePayments(CollectionAccountStatus.PAGADA))
        assertFalse(CollectionAccountTransitions.canReceivePayments(CollectionAccountStatus.CANCELADA))
    }

    @Test
    fun `collection status derives from applied vs net`() {
        val net = "100.00".toBigDecimal()
        assertEquals(
            CollectionAccountStatus.PENDIENTE,
            deriveCollectionStatus(false, "0.00".toBigDecimal(), net),
        )
        assertEquals(
            CollectionAccountStatus.PARCIAL,
            deriveCollectionStatus(false, "40.00".toBigDecimal(), net),
        )
        assertEquals(
            CollectionAccountStatus.PAGADA,
            deriveCollectionStatus(false, "100.00".toBigDecimal(), net),
        )
        // Cancelada es terminal: nunca deriva de importes.
        assertEquals(
            CollectionAccountStatus.CANCELADA,
            deriveCollectionStatus(true, "0.00".toBigDecimal(), net),
        )
        assertEquals(
            CollectionAccountStatus.CANCELADA,
            deriveCollectionStatus(true, "50.00".toBigDecimal(), net),
        )
    }

    @Test
    fun `payment assignment status derives from applied and unassigned`() {
        assertEquals(
            PaymentAssignmentStatus.UNASSIGNED,
            deriveAssignmentStatus("0.00".toBigDecimal(), "100.00".toBigDecimal()),
        )
        assertEquals(
            PaymentAssignmentStatus.PARTIAL_ASSIGNED,
            deriveAssignmentStatus("40.00".toBigDecimal(), "60.00".toBigDecimal()),
        )
        assertEquals(
            PaymentAssignmentStatus.ASSIGNED,
            deriveAssignmentStatus("100.00".toBigDecimal(), "0.00".toBigDecimal()),
        )
    }

    @Test
    fun `collection method requires name`() {
        assertNotNull(validateCollectionMethod("  "))
        assertNull(validateCollectionMethod("Transferencia"))
    }

    // ---------- Reglas del Consolidado y fondos de Pago (F7, docs/03 §6) ----------

    @Test
    fun `consolidated editable and cancellable only PENDIENTE without applied payments`() {
        val zero = "0.00".toBigDecimal()
        val some = "10.00".toBigDecimal()
        for (fn in listOf(
            ConsolidatedTransitions::isEditable,
            ConsolidatedTransitions::canCancel,
        )) {
            assertTrue(fn(CollectionAccountStatus.PENDIENTE, zero))
            assertFalse(fn(CollectionAccountStatus.PENDIENTE, some))
            assertFalse(fn(CollectionAccountStatus.PARCIAL, zero))
            assertFalse(fn(CollectionAccountStatus.PAGADA, zero))
            assertFalse(fn(CollectionAccountStatus.CANCELADA, zero))
        }
    }

    @Test
    fun `consolidated receives payments only while open`() {
        assertTrue(ConsolidatedTransitions.canReceivePayments(CollectionAccountStatus.PENDIENTE))
        assertTrue(ConsolidatedTransitions.canReceivePayments(CollectionAccountStatus.PARCIAL))
        assertFalse(ConsolidatedTransitions.canReceivePayments(CollectionAccountStatus.PAGADA))
        assertFalse(ConsolidatedTransitions.canReceivePayments(CollectionAccountStatus.CANCELADA))
    }

    @Test
    fun `shared reserve equals effective minus applied minus refunded`() {
        // disponible = efectivo − aplicadoVigente − reembolsadoAcumulado
        assertEquals(
            "60.00".toBigDecimal(),
            availableForRefundOrAssign("100.00".toBigDecimal(), "40.00".toBigDecimal(), "0.00".toBigDecimal()),
        )
        assertEquals(
            "30.00".toBigDecimal(),
            availableForRefundOrAssign("100.00".toBigDecimal(), "40.00".toBigDecimal(), "30.00".toBigDecimal()),
        )
        // La reserva nunca es negativa (el invariante ya lo impide).
        assertEquals(
            0,
            availableForRefundOrAssign(
                "50.00".toBigDecimal(), "40.00".toBigDecimal(), "20.00".toBigDecimal(),
            ).compareTo("0.00".toBigDecimal()),
        )
    }

    @Test
    fun `annulled payment is not live`() {
        assertTrue(paymentIsLive(false))
        assertFalse(paymentIsLive(true))
    }

    @Test
    fun `payment target kinds cover account and consolidated`() {
        assertEquals(2, PaymentTargetKind.entries.size)
        assertNotNull(PaymentTargetKind.ACCOUNT)
        assertNotNull(PaymentTargetKind.CONSOLIDATED)
    }

    // ---------- Matriz de Compra aprobada (F8, docs/03 §6) ----------

    @Test
    fun `purchase transition matrix matches the approved F8 decision`() {
        // BORRADOR → CONFIRMADA | ANULADA
        assertTrue(PurchaseTransitions.canTransition(PurchaseStatus.BORRADOR, PurchaseStatus.CONFIRMADA))
        assertTrue(PurchaseTransitions.canTransition(PurchaseStatus.BORRADOR, PurchaseStatus.ANULADA))
        // CONFIRMADA → ANULADA (con movimientos inversos del lado servidor)
        assertTrue(PurchaseTransitions.canTransition(PurchaseStatus.CONFIRMADA, PurchaseStatus.ANULADA))
        assertFalse(PurchaseTransitions.canTransition(PurchaseStatus.CONFIRMADA, PurchaseStatus.BORRADOR))
        // ANULADA es terminal e irreversible
        PurchaseStatus.entries.forEach { to ->
            assertFalse(
                "ANULADA no debe transicionar a $to",
                PurchaseTransitions.canTransition(PurchaseStatus.ANULADA, to) && to != PurchaseStatus.ANULADA,
            )
        }
        // Mismo estado permitido (edición / archivado sin transición)
        assertTrue(PurchaseTransitions.canTransition(PurchaseStatus.BORRADOR, PurchaseStatus.BORRADOR))
        assertTrue(PurchaseTransitions.canTransition(PurchaseStatus.CONFIRMADA, PurchaseStatus.CONFIRMADA))
        assertTrue(PurchaseTransitions.canTransition(PurchaseStatus.ANULADA, PurchaseStatus.ANULADA))
    }

    @Test
    fun `purchase editable except ANULADA`() {
        assertTrue(PurchaseTransitions.isEditable(PurchaseStatus.BORRADOR))
        assertTrue(PurchaseTransitions.isEditable(PurchaseStatus.CONFIRMADA)) // edición diferencial
        assertFalse(PurchaseTransitions.isEditable(PurchaseStatus.ANULADA))
    }

    @Test
    fun `purchase confirm requires at least one line`() {
        assertFalse(PurchaseTransitions.canConfirm(PurchaseStatus.BORRADOR, 0))
        assertTrue(PurchaseTransitions.canConfirm(PurchaseStatus.BORRADOR, 1))
        assertFalse(PurchaseTransitions.canConfirm(PurchaseStatus.CONFIRMADA, 3))
    }

    @Test
    fun `material requires name and unit`() {
        assertNotNull(validateMaterial("", "kg"))
        assertNotNull(validateMaterial("Cemento", ""))
        assertNotNull(validateMaterial("  ", "kg"))
        assertNull(validateMaterial("Cemento", "kg"))
    }

    @Test
    fun `movement inbound only for IN types`() {
        assertTrue(movementIsInbound(MovementType.PURCHASE_IN))
        assertTrue(movementIsInbound(MovementType.ADJUSTMENT_IN))
        assertFalse(movementIsInbound(MovementType.JOB_CONSUMPTION))
        assertFalse(movementIsInbound(MovementType.ADJUSTMENT_OUT))
    }

    @Test
    fun `positive quantity accepts decimals and rejects zero or text`() {
        assertTrue(isPositiveQuantity("1"))
        assertTrue(isPositiveQuantity("2.5"))
        assertTrue(isPositiveQuantity("0.000001"))
        assertFalse(isPositiveQuantity("0"))
        assertFalse(isPositiveQuantity("-3"))
        assertFalse(isPositiveQuantity("abc"))
        assertFalse(isPositiveQuantity(""))
        assertFalse(isPositiveQuantity("1.0000001")) // más de 6 cifras fraccionarias
    }

    @Test
    fun `normDecimal canonicalizes trailing zeros`() {
        assertEquals("1.5", normDecimal("1.500000"))
        assertEquals("2", normDecimal("2.00"))
        assertEquals("0", normDecimal("0.000"))
        assertEquals("0", normDecimal("-0"))
        assertEquals("0.25", normDecimal("0.250000"))
    }
}
