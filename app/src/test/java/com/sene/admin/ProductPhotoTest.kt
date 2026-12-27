package com.sene.admin

import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Foto de producto (2026-12-27): validación pura del campo FOTO y su
 * paso por el aplicador. Sin teléfono ni servidor: una foto inválida se
 * ignora y nunca deja el evento en ERROR.
 */
class ProductPhotoTest {

    private fun jpegBase64(size: Int = 64): String {
        val bytes = ByteArray(size)
        bytes[0] = 0xFF.toByte(); bytes[1] = 0xD8.toByte(); bytes[2] = 0xFF.toByte()
        bytes[size - 2] = 0xFF.toByte(); bytes[size - 1] = 0xD9.toByte()
        return Base64.getEncoder().encodeToString(bytes)
    }

    @Test fun fotoValidaSeAcepta() {
        val foto = jpegBase64()
        assertTrue(foto.startsWith("/9j/"))
        assertEquals(foto, ProductPhoto.normalize(foto))
        assertEquals(foto, ProductPhoto.normalize("data:image/jpeg;base64,$foto"))
        assertEquals(foto, ProductPhoto.resolve(foto, ""))
    }

    @Test fun fotoInvalidaSeIgnoraYQuedaLaAnterior() {
        val anterior = jpegBase64()
        assertNull(ProductPhoto.normalize(null))
        assertNull(ProductPhoto.normalize(""))
        assertNull(ProductPhoto.normalize("no-es-base64!!"))
        // Base64 válido pero no JPEG (PNG): no sirve como FOTO.
        val png = Base64.getEncoder().encodeToString(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(60))
        assertNull(ProductPhoto.normalize(png))
        assertEquals(anterior, ProductPhoto.resolve("basura!!", anterior))
        assertEquals(anterior, ProductPhoto.resolve(null, anterior))
    }

    @Test fun fotoEnormeSeIgnora() {
        val enorme = jpegBase64(ProductPhoto.MAX_BYTES + 3000)
        assertNull(ProductPhoto.normalize(enorme))
        assertEquals("", ProductPhoto.resolve(enorme, ""))
        // Justo en el tope sí entra.
        assertEquals(jpegBase64(ProductPhoto.MAX_BYTES),
            ProductPhoto.normalize(jpegBase64(ProductPhoto.MAX_BYTES)))
    }

    @Test fun quitarFotoConGuionOCero() {
        assertEquals("", ProductPhoto.resolve("-", jpegBase64()))
        assertEquals("", ProductPhoto.resolve("0", jpegBase64()))
    }

    private class FakeBackend : SeneSyncBackend {
        val fotos = mutableListOf<Pair<String, String>>()
        var fotoFalla = false
        override fun productExists(code: String) = true
        override fun applyProductPhoto(code: String, rawFoto: String, eventId: String): Boolean {
            if (fotoFalla) throw RuntimeException("foto rota")
            fotos.add(code to rawFoto)
            return true
        }
        override fun adjustStock(code: String, delta: Int, eventId: String) = true
        override fun setStock(code: String, name: String, priceCents: Long,
            category: String, stock: Int, eventId: String) = true
        override fun updateCatalog(code: String, priceCents: Long?,
            category: String?, eventId: String) = true
        override fun recordSale(event: SyncEvent, items: List<Pair<String, Int>>,
            totalCents: Long) = true
        override fun recordDamaged(event: SyncEvent, code: String, qty: Int,
            motive: String?, doc: String?) = true
        override fun recordCashOpen(event: SyncEvent, shift: String,
            initialCents: Long) = true
        override fun recordCashClose(event: SyncEvent, shift: String,
            expectedCents: Long, countedCents: Long?) = true
        override fun recordAttendanceIn(event: SyncEvent, employeeId: String,
            date: String, hour: String, shift: String?, lateMinutes: Int) = true
        override fun recordAttendanceOut(event: SyncEvent, employeeId: String,
            date: String, hour: String, shift: String?, motive: String?) = true
        override fun recordLoan(event: SyncEvent, employeeId: String, doc: String?,
            amountCents: Long, motive: String?) = true
        override fun recordConsumption(event: SyncEvent, employeeId: String,
            doc: String?, code: String, qty: Int, amountCents: Long) = true
        override fun recordPayrollPayment(event: SyncEvent, employeeId: String,
            period: String, netCents: Long) = true
        override fun recordWorkerProfile(event: SyncEvent, employeeId: String,
            name: String, phone: String?, salaryCents: Long, payDay: String,
            workDays: String, hours: Int, createdAt: String, position: String?,
            active: Boolean?) = true
    }

    private fun mc(fields: Map<String, String>) = SyncEvent(
        "ev1", "MC", 1_700_000_000_000L,
        mapOf("ID" to "ev1", "T" to "MC", "TS" to "1700000000000", "P" to "12") + fields)

    @Test fun mcSoloFotoEsValidoYAplicaLaFoto() {
        val backend = FakeBackend()
        val foto = jpegBase64()
        val event = mc(mapOf("FOTO" to foto))
        assertNull(SeneSyncProtocol.validate(event))
        assertTrue(SeneSyncApplier.applyOne(event, backend))
        assertEquals(listOf("12" to foto), backend.fotos)
    }

    @Test fun mcConFotoInvalidaNoSeAtora() {
        val backend = FakeBackend()
        val event = mc(mapOf("PRC" to "25.00", "FOTO" to "basura!!"))
        assertNull(SeneSyncProtocol.validate(event))
        assertTrue(SeneSyncApplier.applyOne(event, backend))
    }

    @Test fun falloDeFotoNoTumbaElEvento() {
        val backend = FakeBackend().apply { fotoFalla = true }
        val event = mc(mapOf("PRC" to "25.00", "FOTO" to jpegBase64()))
        assertTrue(SeneSyncApplier.applyOne(event, backend))
    }

    @Test fun mcSinNadaSigueInvalido() {
        assertTrue(SeneSyncProtocol.validate(mc(emptyMap())) != null)
    }
}
