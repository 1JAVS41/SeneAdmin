package com.sene.admin

import android.content.Context
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Exportación EXPLÍCITA de un resumen agregado para SENE GUARDIÁN.
 *
 * No programa tareas por sí mismo, no guarda credenciales y no modifica los almacenes locales.
 * GuardianAutoSyncWorker lo invoca cada 2 horas, solo cuando el propietario guardó
 * el consentimiento en GuardianConfigStore. Debe invocarse desde un hilo de fondo y
 * suministrar el token de ingestión de esta instalación desde almacenamiento seguro.
 *
 * Ahorro de solicitudes: el resumen que se envía es siempre el mismo formato de
 * antes; lo único nuevo es [fingerprint], una huella SHA-256 del contenido del
 * resumen SIN las fechas de captura (para que la huella no cambie solo por la
 * hora). El Worker compara esa huella con la del último envío aceptado y, si
 * nada cambió, no envía nada. Cuando un envío es aceptado, el exportador guarda
 * esa huella en el teléfono (GuardianSyncState), así el envío manual
 * ("ENVIAR CAPTURA AHORA") también actualiza el último envío conocido.
 */
object GuardianSnapshotExporter {
    // URL del Worker de PRODUCCIÓN (sene-guardian-api). Las capturas de esta
    // instalación van solo a producción; el Worker de pruebas
    // (sene-guardian-test) ya no recibe capturas de esta app.
    private const val SNAPSHOT_URL = "https://sene-guardian-api.nagavs28.workers.dev/v1/snapshot"
    private val ALLOWED_CATEGORIES = setOf("INVENTARIO_MAESTRO", "INVENTARIO_SENE")

    data class ExportResult(val accepted: Boolean, val httpStatus: Int, val message: String)

    /**
     * Huella del resumen actual, sin fechas. Dos resúmenes con los mismos datos
     * (inventario, movimientos, nómina, trabajadores, ventas, productos dañados)
     * dan la misma huella aunque se calculen en horas distintas, porque
     * [snapshotContent] no incluye `capturedAt` ni `updatedAt`.
     * La huella nunca sale del teléfono: solo se guarda localmente para decidir
     * si vale la pena volver a enviar; no se envía al servidor ni se registra.
     */
    fun fingerprint(context: Context, installationId: String): String {
        val content = snapshotContent(context.applicationContext, installationId).toString()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Envía una captura agregada. Nunca llamar desde el hilo principal.
     * ingestToken no se persiste, registra ni devuelve.
     */
    fun export(
        context: Context,
        installationId: String,
        ingestToken: String
    ): ExportResult {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "La exportación GUARDIÁN debe ejecutarse fuera del hilo principal."
        }
        require(installationId.matches(Regex("^[a-fA-F0-9-]{16,64}$"))) { "Instalación no válida." }
        require(ingestToken.length >= 40) { "Credencial de ingestión no válida." }

        val app = context.applicationContext
        val capturedAt = utcNow()
        // La huella se calcula sobre el contenido sin fechas, antes de enviar,
        // para que el envío aceptado pueda guardarse como "último enviado".
        val content = snapshotContent(app, installationId)
        val contentFingerprint = MessageDigest.getInstance("SHA-256")
            .digest(content.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        // El formato enviado es el mismo de antes: se añade la fecha de captura
        // al contenido y la fecha de actualización a cada categoría y a dañados.
        val payload = content
            .put("capturedAt", capturedAt)
        val categories = payload.optJSONObject("inventory")?.optJSONArray("categories")
        if (categories != null) {
            for (i in 0 until categories.length()) {
                categories.optJSONObject(i)?.put("updatedAt", capturedAt)
            }
        }
        payload.optJSONObject("damagedProducts")?.put("updatedAt", capturedAt)

        val connection = (URL(SNAPSHOT_URL).openConnection() as HttpURLConnection)
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $ingestToken")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_OK) {
                // Solo un envío aceptado actualiza el "último enviado": un
                // rechazo o un fallo de red no debe hacer creer que ya se envió.
                GuardianSyncState.recordAccepted(app, contentFingerprint)
                ExportResult(true, status, "Captura agregada aceptada por SENE GUARDIÁN.")
            } else {
                // No incluir URL, encabezados ni credenciales en mensajes de error.
                ExportResult(false, status, "El servidor rechazó la captura (HTTP $status).")
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Contenido del resumen SIN fechas de captura: lo que se compara con la
     * huella. Las fechas (`capturedAt` / `updatedAt`) se añaden solo en [export],
     * porque cambian en cada envío aunque los datos sean los mismos.
     */
    private fun snapshotContent(context: Context, installationId: String): JSONObject {
        val categories = JSONArray()
        for (category in listOf("INVENTARIO_MAESTRO", "INVENTARIO_SENE")) {
            val local = InventoryLocalStore.snapshot(context.applicationContext, category) ?: continue
            if (local.category !in ALLOWED_CATEGORIES) continue

            // Solo se conservan conteos. Se descartan código, nombre, precio,
            // pasillo y estante de cada artículo antes de construir el payload.
            val itemCount = local.items.size
            val unitsInStock = local.items.sumOf { it.stock.coerceAtLeast(0).toLong() }
            val outOfStockCount = local.items.count { it.stock <= 0 }

            categories.put(JSONObject()
                .put("category", category)
                .put("itemCount", itemCount)
                .put("unitsInStock", unitsInStock)
                // No existe todavía una regla de bajo stock verificada.
                // null significa desconocido; no inventamos un umbral.
                .put("lowStockCount", JSONObject.NULL)
                .put("outOfStockCount", outOfStockCount))
        }

        val damagedProductCount = damagedProductCount(context.applicationContext)
        return JSONObject()
            .put("schema", 1)
            .put("installationId", installationId)
            .put("business", JSONObject().put("status", "unknown"))
            .put("inventory", JSONObject().put("categories", categories))
            .put("damagedProducts", JSONObject()
                .put("itemCount", damagedProductCount))
            .put("approvedMovements", approvedMovementSummary(context.applicationContext))
            .put("payroll", payrollSummary(context.applicationContext))
            .put("workers", workersSummary(context.applicationContext))
            .put("sales", salesSummary(context.applicationContext))
    }

    /**
     * Solo exporta conteos y unidades por mes; nunca exporta perfiles, descripciones,
     * códigos de producto, importes ni identificadores de movimientos.
     * Se conservan solo los últimos 10 periodos, como la regla de retención
     * aprobada (últimos 10 por negocio).
     */
    private fun approvedMovementSummary(context: Context): JSONObject {
        val grouped = OwnerPayrollStore.approvedMovements(context).mapNotNull { movement ->
            val month = Regex("^(\\d{4}-\\d{2})-\\d{2}").find(movement.date.trim())?.groupValues?.get(1)
                ?: return@mapNotNull null
            val type = movement.type.uppercase(Locale.ROOT)
            if (type != "CASH_DISBURSEMENT" && type != "INVENTORY_CONSUMPTION") return@mapNotNull null
            Triple(month, type, movement.quantity.coerceAtLeast(0))
        }.groupBy { it.first }.toSortedMap().toList().takeLast(10)
        val periods = JSONArray()
        grouped.forEach { (month, rows) ->
            periods.put(JSONObject()
                .put("period", month)
                .put("cashDisbursementCount", rows.count { it.second == "CASH_DISBURSEMENT" })
                .put("inventoryConsumptionCount", rows.count { it.second == "INVENTORY_CONSUMPTION" })
                .put("inventoryConsumptionUnits", rows.filter { it.second == "INVENTORY_CONSUMPTION" }.sumOf { it.third.toLong() }))
        }
        return JSONObject().put("periods", periods)
    }

    /**
     * Totales de nómina por periodo. Se incluyen todos los periodos, también
     * los de menos de tres trabajadores, para coincidir con el servidor, que
     * acepta periodos con un solo trabajador (employeeCount mínimo 1).
     * Se conservan solo los últimos 10 periodos, como la regla de retención
     * aprobada (últimos 10 por negocio).
     */
    private fun payrollSummary(context: Context): JSONObject {
        val rows = OwnerPayrollStore.profiles(context).flatMap { profile ->
            OwnerPayrollStore.payrolls(context, profile.id).map { profile.id to it }
        }.filter { it.second.period.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$")) }
            .groupBy { it.second.period }.toSortedMap().toList().takeLast(10)
        val periods = JSONArray()
        rows.forEach { (period, records) ->
            val employeeCount = records.map { it.first }.distinct().size
            periods.put(JSONObject()
                .put("period", period)
                .put("employeeCount", employeeCount)
                .put("payrollCount", records.size)
                .put("grossCents", records.sumOf { it.second.grossCents.coerceAtLeast(0L) })
                .put("absenceCents", records.sumOf { it.second.absenceCents.coerceAtLeast(0L) })
                .put("earlyExitCents", records.sumOf { it.second.earlyExitCents.coerceAtLeast(0L) })
                .put("loanCents", records.sumOf { it.second.loanCents.coerceAtLeast(0L) })
                .put("consumptionCents", records.sumOf { it.second.consumptionCents.coerceAtLeast(0L) })
                .put("netCents", records.sumOf { it.second.netCents.coerceAtLeast(0L) })
                .put("deliveredCents", records.sumOf { it.second.deliveredCents.coerceAtLeast(0L) }))
        }
        return JSONObject().put("periods", periods)
    }

    /**
     * Trabajadores de esta instalación: nombre y sueldo individual.
     * El sueldo en el perfil es SEMANAL: profile.weeklySalaryCents se lee del
     * JSON "salary" y se envía como salaryCents, en centavos por semana
     * (no es un sueldo mensual). Solo para el MUSE de esta instalación;
     * nunca se comparte con otra instalación ni con el MUSE propietario.
     * No se envían teléfono, PIN, credenciales ni identificadores.
     */
    private fun workersSummary(context: Context): JSONObject {
        val employees = JSONArray()
        OwnerPayrollStore.profiles(context)
            .sortedBy { it.name.trim().lowercase(Locale.ROOT) }
            .forEach { profile ->
                employees.put(JSONObject()
                    .put("name", profile.name.trim())
                    .put("salaryCents", profile.weeklySalaryCents.toLong().coerceAtLeast(0L)))
            }
        return JSONObject().put("employees", employees)
    }


    /**
     * Totales mensuales de ventas y salidas de caja desde reportes SENE VENTAS.
     * Usa el último reporte recibido por trabajador y fecha para no sumar varias
     * capturas acumulativas del mismo turno. Nunca exporta trabajador, producto ni detalle.
     * Se conservan solo los últimos 10 periodos, como la regla de retención
     * aprobada (últimos 10 por negocio).
     */
    private fun salesSummary(context: Context): JSONObject {
        val latestByShift = linkedMapOf<String, SeneReport>()
        SeneAdminStore.reports(context).forEach { report ->
            if (report.type != SeneWireProtocol.SYNC ||
                !report.body.startsWith("SENE VENTAS  •  REPORTE DE MOVIMIENTOS") ||
                report.workerId.isBlank() ||
                !report.date.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$"))) return@forEach
            val key = report.workerId + "|" + report.date
            val prior = latestByShift[key]
            if (prior == null || report.number > prior.number ||
                (report.number == prior.number && report.time > prior.time)) latestByShift[key] = report
        }
        val periods = latestByShift.values.mapNotNull { report ->
            val month = report.date.take(7)
            val values = linkedMapOf<String, Long>()
            var inCashSummary = false
            report.body.replace("\r", "").lines().forEach { raw ->
                val line = raw.trim()
                if (line.startsWith("ETIQUETA:", true)) {
                    inCashSummary = line.substringAfter(":").trim().equals("RESUMEN DE CAJA", true)
                } else if (inCashSummary) {
                    val separator = line.indexOf(':')
                    if (separator > 0) {
                        val label = line.substring(0, separator).trim().uppercase(Locale.ROOT)
                        val rawValue = line.substring(separator + 1).trim()
                        val cents = rawValue.replace(",", "").replace("$", "").replace(" ", "").toDoubleOrNull()
                            ?.let { Math.round(it * 100.0) }
                        if (cents != null) when {
                            label.startsWith("VENTAS NETAS") -> values["salesNetCents"] = cents
                            label == "PAGOS A PROVEEDORES" -> values["providerPaymentsCents"] = cents
                            label == "PRÉSTAMOS ENTREGADOS" || label == "PRESTAMOS ENTREGADOS" ->
                                values["loansDisbursedCents"] = cents
                        }
                    }
                }
            }
            if (!values.containsKey("salesNetCents")) null else Triple(month, report.workerId, values)
        }.groupBy { it.first }.toSortedMap().toList().takeLast(10)
        val out = JSONArray()
        periods.forEach { (month, rows) ->
            out.put(JSONObject()
                .put("period", month)
                .put("workerCount", rows.map { it.second }.distinct().size)
                .put("reportCount", rows.size)
                .put("salesNetCents", rows.sumOf { it.third["salesNetCents"] ?: 0L })
                .put("providerPaymentsCents", rows.sumOf { (it.third["providerPaymentsCents"] ?: 0L).coerceAtLeast(0L) })
                .put("loansDisbursedCents", rows.sumOf { (it.third["loansDisbursedCents"] ?: 0L).coerceAtLeast(0L) }))
        }
        return JSONObject().put("periods", out)
    }

    /** Cuenta registros únicos de productos dañados sin exportar códigos, nombres ni motivos. */
    private fun damagedProductCount(context: Context): Int {
        val identities = linkedSetOf<String>()
        SeneAdminStore.reports(context).forEach { report ->
            val lines = report.body.replace("\r", "").lines()
            val marker = lines.indexOfLast { it.trim().equals("PRODUCTOS_DANADOS_SENE_V1", true) }
            if (marker < 0) return@forEach
            for (raw in lines.drop(marker + 1)) {
                val line = raw.trim()
                if (line.isBlank() || line.startsWith("ETIQUETA:", true) ||
                    line.startsWith("Guarde este reporte", true)) break
                if (line.startsWith("CODIGO", true) || line.startsWith("CÓDIGO", true)) continue
                val parts = line.split("|").map { it.trim() }
                if (parts.size < 6) continue
                identities.add(listOf(parts[0], parts[3], parts[4], parts[5]).joinToString("|"))
            }
        }
        return identities.size
    }

    private fun utcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}
