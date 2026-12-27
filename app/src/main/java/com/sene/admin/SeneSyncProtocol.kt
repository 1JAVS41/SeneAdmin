package com.sene.admin

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Receptor [SYNC] — protocolo de códigos compactos v1.
 *
 * Contrato: DICCIONARIO-SYNC-v1.md (versión 1). SENE VENTAS agrupa sus
 * operaciones en un paquete [SYNC] con eventos [EC]; SeneAdmin los
 * interpreta, valida, guarda en local y responde ACK.
 *
 * Este archivo es Kotlin puro (sin Android ni org.json) para que el parser,
 * la validación y el ACK se puedan probar en JVM sin teléfono.
 *
 * Reglas de formato (diccionario §3):
 * - Dentro de un [EC], los campos se separan con `|` y cada campo es
 *   `CLAVE=valor`. El valor nunca contiene `|` ni saltos de línea.
 * - El valor se lee hasta el siguiente `|`; un `=` dentro del valor está
 *   permitido (se corta solo por el primer `=`).
 * - Dinero: pesos con 2 decimales, sin comas ni símbolo (`350.00`).
 * - `TS`: milisegundos epoch. Todos los eventos lo llevan.
 * - `ID`: identificador único del evento. Dos eventos nunca comparten ID.
 * - Campos vacíos se omiten (no se escribe `CLAVE=` sin valor).
 */
object SeneSyncProtocol {

    const val DICTIONARY_VERSION = 1
    const val SYNC_OPEN = "[SYNC]"
    const val SYNC_CLOSE = "[/SYNC]"
    const val EVENT_PREFIX = "[EC]"

    /** Los 15 tipos del diccionario v1 (§5). TR llegó después: perfil de
     * trabajador (registro o actualización) para que el trabajador exista
     * en SeneAdmin sin depender del reporte de turno. PE (2026-12-02):
     * producto eliminado en VENTAS (SOY PATRÓN): SeneAdmin lo quita de
     * su inventario local. */
    val KNOWN_TYPES = setOf(
        "V", "IE", "IS", "SI", "MC", "PD", "CA", "CC",
        "AE", "AS", "PR", "CO", "NP", "TR", "PE"
    )

    data class SyncEvent(
        val id: String,
        val type: String,
        val tsMillis: Long,
        val fields: Map<String, String>
    ) {
        /** Valor crudo de un campo, o null si no viene. */
        fun field(key: String): String? = fields[key]

        /** Dinero en centavos (`350.00` -> 35000), o null si no es válido. */
        fun money(key: String): Long? = fields[key]?.let { moneyToCents(it) }

        /** Entero (`Q`, `STOCK`), o null si no es válido. */
        fun intField(key: String): Int? = fields[key]?.toIntOrNull()

        /** Lista `P` de una venta: `12:2,18:1` -> [(12, 2), (18, 1)]. */
        fun products(): List<Pair<String, Int>>? = fields["P"]?.let { parseProductList(it) }

        /** A1: ¿este código es la línea sintética de venta libre (sin stock)?
         * Formato vigente de VENTAS: SENELIBRE:<n> en P y LIB1..LIBn
         * (nombre~centavos). LIBRE/VENTA-LIBRE/VENTALIBRE son legado. */
        fun isFreeSaleCode(code: String): Boolean =
            code.trim().uppercase(Locale.US) in
                setOf("SENELIBRE", "LIBRE", "VENTA-LIBRE", "VENTALIBRE")

        /** A1: renglones de venta libre LIB1..LIBn (nombre, centavos),
         * en orden. Vacío si no viajan (legado LIB/LIBNOM o sin libre).
         * Un LIBn mal formado se omite aquí; validate() lo rechaza. */
        fun freeSaleItems(): List<Pair<String, Long>> =
            SeneSyncProtocol.parseFreeSaleItems(fields)
    }

    data class SyncPackage(
        val batch: String,
        val installationId: String?,
        val events: List<SyncEvent>,
        /** Líneas [EC] que no se pudieron interpretar (sin ID usable). */
        val unparseableLines: List<String> = emptyList()
    )

    data class ParseResult(
        val pkg: SyncPackage?,
        val error: String?,
        val warnings: List<String> = emptyList()
    )

    private val MONEY_REGEX = Regex("^-?\\d+(\\.\\d{1,2})?$")
    private val HOUR_REGEX = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
    private val BATCH_REGEX = Regex("^\\d{6}$")
    // LIB1, LIB2... (venta libre de VENTAS) llevan dígito en la clave.
    private val KEY_REGEX = Regex("^[A-Z][A-Z0-9]*$")

    /**
     * Dinero en texto a centavos, sin usar coma flotante (sin errores de
     * redondeo). Acepta `350.00` y `350`; rechaza `$350`, `350,00` y texto.
     */
    fun moneyToCents(value: String): Long? {
        val clean = value.trim()
        if (!MONEY_REGEX.matches(clean)) return null
        val negative = clean.startsWith("-")
        val digits = clean.removePrefix("-")
        val parts = digits.split(".")
        val whole = parts[0].toLongOrNull() ?: return null
        val frac = when (parts.size) {
            1 -> 0L
            2 -> (parts[1] + "00").substring(0, 2).toLongOrNull() ?: return null
            else -> return null
        }
        val cents = whole * 100L + frac
        return if (negative) -cents else cents
    }

    /** `12:2,18:1` -> [(12, 2), (18, 1)]. Null si algún par está mal formado. */
    fun parseProductList(value: String): List<Pair<String, Int>>? {
        if (value.isBlank()) return null
        val out = mutableListOf<Pair<String, Int>>()
        for (part in value.split(",")) {
            val kv = part.split(":")
            if (kv.size != 2) return null
            val code = kv[0].trim()
            val qty = kv[1].trim().toIntOrNull() ?: return null
            // F-06: la cantidad puede ser negativa (corrección de venta:
            // devuelve unidades). El 0 sigue sin valer.
            if (code.isBlank() || qty == 0) return null
            out.add(code to qty)
        }
        return out.ifEmpty { null }
    }

    /**
     * A2: datos de catálogo que pueden viajar con una venta para un
     * producto que SeneAdmin aún no conoce. Formato esperado de VENTAS
     * en el campo DET: `codigo~nombre~precio~categoria;codigo2~...`
     * (precio en pesos con 2 decimales; nombre/categoría pueden ir
     * vacíos). Sin DET, el producto se crea como ficha provisional.
     * Devuelve codigo -> (nombre, precioCentavos, categoría).
     */
    fun parseCatalogDetail(value: String?): Map<String, Triple<String, Long, String>> {
        if (value.isNullOrBlank()) return emptyMap()
        val out = mutableMapOf<String, Triple<String, Long, String>>()
        for (part in value.split(";")) {
            val f = part.split("~")
            if (f.size < 2) continue
            val code = f[0].trim()
            if (code.isBlank()) continue
            val name = f.getOrNull(1)?.trim().orEmpty()
            val price = f.getOrNull(2)?.trim()?.let { moneyToCents(it) } ?: 0L
            val category = f.getOrNull(3)?.trim().orEmpty()
            out[code] = Triple(name, price.coerceAtLeast(0L), category)
        }
        return out
    }

    /**
     * A1: renglones LIBn de una venta de VENTAS: LIB1=nombre~centavos,
     * LIB2=... (centavos enteros >= 0, nombre sin ~). En orden numérico.
     * Los mal formados se omiten; validate() rechaza el evento si
     * alguno viene mal, para que no se pierda detalle en silencio.
     */
    fun parseFreeSaleItems(fields: Map<String, String>): List<Pair<String, Long>> =
        fields.entries
            .mapNotNull { (key, value) ->
                val n = Regex("^LIB(\\d+)$").matchEntire(key)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                val sep = value.lastIndexOf('~')
                if (sep <= 0) return@mapNotNull null
                val name = value.substring(0, sep).trim()
                val cents = value.substring(sep + 1).trim().toLongOrNull()
                if (name.isBlank() || cents == null || cents < 0L) null
                else Triple(n, name, cents)
            }
            .sortedBy { it.first }
            .map { it.second to it.third }

    /** B2: el paquete es de esta instalación (INST ausente = legado, se acepta). */
    fun installationMatches(packageInstallationId: String?, expectedInstallationId: String): Boolean {
        val pkg = packageInstallationId?.trim().orEmpty()
        return pkg.isBlank() || pkg == expectedInstallationId.trim()
    }

    /** M1: cuántos eventos [EC] trae un paquete (para no borrarlo incompleto). */
    fun packageEventCount(packageText: String): Int =
        packageText.lines().count { it.trim().startsWith(EVENT_PREFIX) }

    /**
     * M1: un paquete inverso solo se puede borrar de la bandeja si el
     * servidor guardó (o ya tenía) TODOS sus eventos y no reportó
     * conflictos ni inválidos. Si el servidor excluye los inválidos de
     * `received`, stored+duplicates < expected y tampoco se borra.
     */
    fun uploadFullyStored(
        expectedEvents: Int, stored: Int, duplicates: Int,
        conflicts: List<String>, invalid: List<String>
    ): Boolean = expectedEvents > 0 && conflicts.isEmpty() && invalid.isEmpty() &&
        stored + duplicates == expectedEvents

    /** Hora local `HH:mm` (00:00–23:59). */
    fun validHour(value: String): Boolean = HOUR_REGEX.matches(value.trim())

    /** Día `yyyy-MM-dd` (zona horaria local) a partir de milisegundos epoch. */
    fun dayOf(tsMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(tsMillis))

    /** `yyyy-MM-dd HH:mm:ss` para el campo `updated` de los snapshots locales. */
    fun dateTimeOf(tsMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(tsMillis))

    /**
     * Interpreta una línea `[EC]`. Devuelve null si no se puede interpretar
     * (sin ID, sin tipo o sin TS válido): esa línea queda en
     * [SyncPackage.unparseableLines] y nunca se confirma en el ACK, porque
     * sin ID no hay nada que confirmar.
     */
    fun parseEventLine(line: String): SyncEvent? {
        val body = line.trim()
        if (!body.startsWith(EVENT_PREFIX)) return null
        val raw = body.removePrefix(EVENT_PREFIX).trim()
        if (raw.isBlank()) return null
        val fields = linkedMapOf<String, String>()
        for (part in raw.split("|")) {
            val sep = part.indexOf('=')
            if (sep <= 0) return null
            val key = part.substring(0, sep).trim()
            val value = part.substring(sep + 1)
            if (!KEY_REGEX.matches(key) || value.isBlank()) return null
            fields[key] = value
        }
        val id = fields["ID"] ?: return null
        val type = fields["T"] ?: return null
        val ts = fields["TS"]?.toLongOrNull() ?: return null
        if (ts <= 0L) return null
        return SyncEvent(id, type, ts, fields)
    }

    /**
     * Interpreta un paquete [SYNC] completo. Valida la versión del
     * diccionario y el BATCH; un `N` distinto de la cantidad real de eventos
     * no rechaza el paquete (se procesan los eventos presentes) pero queda
     * como advertencia.
     */
    fun parsePackage(text: String): ParseResult {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ParseResult(null, "Paquete vacío.")
        if (lines.first() != SYNC_OPEN) return ParseResult(null, "El paquete no empieza con [SYNC].")
        if (lines.last() != SYNC_CLOSE) return ParseResult(null, "El paquete no termina con [/SYNC].")
        val warnings = mutableListOf<String>()
        val header = mutableMapOf<String, String>()
        val events = mutableListOf<SyncEvent>()
        val unparseable = mutableListOf<String>()
        var sawEvent = false
        for (line in lines.drop(1).dropLast(1)) {
            if (line.startsWith(EVENT_PREFIX)) {
                sawEvent = true
                val event = parseEventLine(line)
                if (event == null) unparseable.add(line) else events.add(event)
                continue
            }
            if (sawEvent) {
                warnings.add("Línea fuera de lugar dentro del paquete: $line")
                continue
            }
            val sep = line.indexOf('=')
            if (sep <= 0) return ParseResult(null, "Encabezado inválido: $line")
            header[line.substring(0, sep).trim()] = line.substring(sep + 1).trim()
        }
        val version = header["V"]?.toIntOrNull()
        if (version != DICTIONARY_VERSION) {
            return ParseResult(null, "Versión del diccionario no soportada: ${header["V"]}.")
        }
        val batch = header["BATCH"].orEmpty()
        if (!BATCH_REGEX.matches(batch)) {
            return ParseResult(null, "BATCH inválido o ausente: ${header["BATCH"]}.")
        }
        val from = header["FROM"]
        if (from != null && from != "VENTAS") {
            return ParseResult(null, "Remitente inesperado: $from.")
        }
        val to = header["TO"]
        if (to != null && to != "SENEADMIN") {
            return ParseResult(null, "Destinatario inesperado: $to.")
        }
        val expected = header["N"]?.toIntOrNull()
        if (expected != null && expected != events.size) {
            warnings.add("N=$expected pero el paquete trae ${events.size} eventos.")
        }
        if (unparseable.isNotEmpty()) {
            warnings.add("${unparseable.size} línea(s) [EC] no se pudieron interpretar y no se confirmarán.")
        }
        return ParseResult(
            SyncPackage(batch, header["INST"], events, unparseable),
            error = null,
            warnings = warnings
        )
    }

    /**
     * Valida un evento ya interpretado según el diccionario §5–§6.
     * Devuelve el motivo del rechazo, o null si el evento es válido.
     * Un evento inválido va a ERROR en el ACK y permanece pendiente en el
     * servidor: nunca se guarda a medias ni se confirma.
     */
    fun validate(event: SyncEvent): String? {
        if (event.id.isBlank()) return "Sin ID."
        if (event.type !in KNOWN_TYPES) return "Tipo desconocido: ${event.type}."
        if (event.tsMillis <= 0L) return "TS inválido."
        val f = event.fields
        fun need(key: String): String? =
            if (f[key].isNullOrBlank()) "Falta $key." else null
        fun needMoney(key: String, minCents: Long = 0L): String? {
            val cents = event.money(key) ?: return "$key no es dinero válido."
            if (cents < minCents) return "$key no puede ser menor que ${minCents / 100.0}."
            return null
        }
        fun needQty(key: String): String? {
            val qty = event.intField(key) ?: return "$key no es cantidad válida."
            if (qty <= 0) return "$key debe ser mayor que 0."
            return null
        }
        fun needIntMin(key: String, min: Int): String? {
            val value = event.intField(key) ?: return "$key no es cantidad válida."
            if (value < min) return "$key no puede ser menor que $min."
            return null
        }
        fun needSingleProduct(): String? {
            val code = f["P"].orEmpty()
            if (code.isBlank()) return "Falta P."
            if (':' in code || ',' in code) return "P debe ser un solo producto."
            return null
        }
        return when (event.type) {
            // F-06: TOT puede ser negativo (corrección de venta: devolución
            // o cambio). Como el ESP del CC tras la F-05: el total es
            // aritmética, no un importe que deba ser >= 0.
            // A1: venta libre. Formato EXACTO de VENTAS: en P viaja
            // SENELIBRE:<n> y cada renglón en LIB1..LIBn como
            // nombre~centavos (su monto ya va en TOT). Legado que
            // también se acepta: LIB=<monto en TOT> con LIBNOM/LIBQ
            // opcionales, línea sintética LIBRE:1 en P, P ausente si
            // el ticket es solo libre, y sin P ni LIB (el TOT se
            // registra como venta libre para que el dinero no se
            // pierda). Un LIBn mal formado o un SENELIBRE:<n> sin sus
            // LIB1..LIBn rechaza el evento: mejor reintentar que
            // guardar la venta sin su detalle.
            "V" -> need("D") ?: needMoney("TOT", Long.MIN_VALUE)
                ?: (f["LIB"]?.let { needMoney("LIB", Long.MIN_VALUE) })
                ?: (f["LIBQ"]?.let { needQty("LIBQ") })
                ?: if (f["P"] != null && event.products() == null) "P no es lista de productos válida."
                else {
                    val libKeys = f.keys.filter { Regex("^LIB\\d+$").matches(it) }
                    val items = event.freeSaleItems()
                    val declared = event.products().orEmpty()
                        .firstOrNull { it.first.trim().uppercase(Locale.US) == "SENELIBRE" }
                        ?.second
                    when {
                        libKeys.size != items.size -> "LIBn no es nombre~centavos válido."
                        declared != null && (declared < 1 || items.size < declared) ->
                            "SENELIBRE sin sus renglones LIB1..LIBn."
                        else -> null
                    }
                }
            // F-29: PAG es opcional (solo el ingreso con pago lo trae); si
            // viene debe ser dinero válido >= 0. Sin PAG no se inventa pago.
            "IE" -> needSingleProduct() ?: needQty("Q")
                ?: (f["PAG"]?.let { needMoney("PAG") })
            "IS" -> needSingleProduct() ?: needQty("Q")
            "SI" -> needSingleProduct() ?: needIntMin("STOCK", 0)
                ?: (f["PRC"]?.let { needMoney("PRC") })
            // Foto de producto (2026-12-27): un MC puede traer solo FOTO
            // (cambiar/quitar la foto sin tocar precio ni categoría).
            // FOTO no se valida aquí a propósito: si viene inválida se
            // ignora al aplicar (ProductPhoto) y el evento no se atora.
            "MC" -> needSingleProduct()
                ?: if (f["PRC"] == null && f["CAT"].isNullOrBlank() && f["FOTO"].isNullOrBlank()) "MC sin PRC, CAT ni FOTO."
                else f["PRC"]?.let { needMoney("PRC") }
            "PD" -> needSingleProduct() ?: needQty("Q")
            // PE: solo el código del producto borrado en VENTAS.
            "PE" -> needSingleProduct()
            "CA" -> need("TUR") ?: needMoney("INI")
            // F-05: ESP puede ser negativa. La caja esperada es aritmética
            // (apertura + ventas − préstamos − pagos) y un desembolso mayor
            // que la apertura la deja en negativo legítimamente. CON
            // (contado) sí debe ser >= 0.
            "CC" -> need("TUR") ?: needMoney("ESP", Long.MIN_VALUE)
                ?: (f["CON"]?.let { needMoney("CON") })
            "AE", "AS" -> need("EMP") ?: when {
                f["H"].isNullOrBlank() -> "Falta H."
                !validHour(f["H"]!!) -> "H no es hora válida."
                else -> null
            }
            // M18: confirmación de entrega de VENTAS: PR/CO con ENT=1 y
            // D=<id en VENTAS> (sin IMP/P/Q: ya se conocen por D). Es la
            // señal de que el dinero/producto ya se entregó; hasta que
            // llega, la nómina de esa semana sigue bloqueada.
            "PR" -> if (f["ENT"]?.trim() == "1") need("EMP") ?: need("D")
                else need("EMP") ?: needMoney("IMP", 1L)
            "CO" -> if (f["ENT"]?.trim() == "1") need("EMP") ?: need("D")
                else need("EMP") ?: needSingleProduct() ?: needQty("Q") ?: needMoney("IMP")
            "NP" -> need("EMP") ?: need("PER") ?: needMoney("NET")
            // TR: perfil de trabajador. TEL y PUE son opcionales (el
            // formulario de VENTAS los deja opcionales); el resto es
            // obligatorio. SUE es el sueldo semanal en pesos.
            "TR" -> need("EMP") ?: need("NOM") ?: needMoney("SUE")
                ?: need("DIA") ?: run {
                    val hor = event.intField("HOR")
                        ?: return "HOR no es cantidad válida."
                    if (hor !in 1..24) "HOR debe estar entre 1 y 24." else null
                } ?: need("DLAB") ?: need("FCH")
            else -> "Tipo desconocido: ${event.type}."
        }
    }

    /**
     * Texto ACK del protocolo (§7): solo los eventos realmente guardados van
     * en OK; los fallidos van en ERROR y permanecen pendientes.
     */
    fun buildAckText(batch: String, okIds: List<String>, errorIds: List<String>): String =
        "ACK\nBATCH=$batch\nOK=${okIds.joinToString(",")}\nERROR=${errorIds.joinToString(",")}"
}
