package com.sene.admin

/**
 * Caja por fecha (orden del dueño 2026-12-03): resumen de un día de caja.
 *
 * Lógica pura, sin teléfono: las pruebas (CashDaySummaryTest) la cubren
 * sin Android. Solo datos recibidos de SENE VENTAS; nunca se inventa nada.
 *
 * Reglas (aprobadas por el dueño):
 * - Un turno pertenece al DÍA EN QUE SE ABRIÓ (fecha de su CA); su cierre
 *   cuelga de ese día aunque haya caído pasada la medianoche.
 * - "Actual" del día = el CAJ del evento con mayor TS de ese día. Las
 *   muestras se ordenan por TS del evento, no por orden de llegada; a
 *   igual TS gana la última que llegó.
 * - Día sin turno: no se arrastra el saldo del día anterior.
 * - Turno abierto (sin cierre todavía): el fin dice que sigue abierto.
 * - Dos turnos el mismo día: la tarjeta muestra Inicio = primer CA del
 *   día, Fin = último CC del día, Actual = último CAJ del día; debajo,
 *   un renglón por turno.
 * - Diferencia = contada − esperada (mismo signo que hoy en SeneAdmin):
 *   "+" cuando se contó MÁS de lo esperado (sobrante).
 * - Un turno abierto de un día anterior que sigue moviendo caja hoy
 *   también se muestra hoy (marcado como que abrió antes), para que la
 *   caja de hoy no diga "Sin turno" mientras el turno sigue abierto.
 */
data class CashRecord(
    val eventId: String,
    val kind: String, // "CA", "CC" o "PAG"
    val shift: String,
    val ts: Long,
    val initialCents: Long = 0L,
    val expectedCents: Long = 0L,
    val countedCents: Long? = null,
    val differenceCents: Long? = null,
    val code: String = "",
    val qty: Int = 0,
    val amountCents: Long = 0L,
    val employeeId: String = ""
)

/** Una muestra de saldo de caja (CAJ) con el TS del evento que la trajo. */
data class CashSample(val ts: Long, val cents: Long)

/** Un turno del día, con su apertura y su cierre si los tiene. */
data class CashShiftDay(
    val shift: String,
    val open: CashRecord?,
    val close: CashRecord?,
    /** true si el turno se abrió un día anterior y sigue abierto hoy. */
    val continuing: Boolean,
    /** Último CAJ del turno hasta el día que se mira (null si no hay). */
    val currentCents: Long?
)

/** Resumen de un día de caja para la pantalla. */
data class CashDaySummary(
    val day: String, // yyyy-MM-dd
    /** true si el día tiene al menos un turno (abierto o cerrado). */
    val hasShift: Boolean,
    /** true si el día tiene turnos o pagos a proveedor. */
    val hasActivity: Boolean,
    /** Primer CA del día (por TS), o null si no hay apertura. */
    val firstOpen: CashRecord?,
    /** Último CC del día (por TS), o null si no hay cierre. */
    val lastClose: CashRecord?,
    /** true si algún turno del día sigue abierto. */
    val openShift: Boolean,
    /** Último CAJ del día (por TS), o null si no llegó ninguno. */
    val currentCents: Long?,
    /** Un renglón por turno del día, en orden de apertura. */
    val shifts: List<CashShiftDay>,
    /** Movimientos del día (CA/CC/PAG) en orden de hora. */
    val movements: List<CashRecord>
)

object CashDay {

    /** Agrupa los registros CA/CC por turno (id TUR del evento). */
    private data class ShiftGroup(val shift: String, val open: CashRecord?, val close: CashRecord?)

    private fun groupShifts(records: List<CashRecord>): List<ShiftGroup> {
        val byShift = linkedMapOf<String, MutableList<CashRecord>>()
        for (record in records) {
            if (record.kind != "CA" && record.kind != "CC") continue
            if (record.shift.isBlank()) continue
            byShift.getOrPut(record.shift) { mutableListOf() }.add(record)
        }
        return byShift.map { (shift, rows) ->
            ShiftGroup(
                shift,
                rows.filter { it.kind == "CA" }.minByOrNull { it.ts },
                rows.filter { it.kind == "CC" }.maxByOrNull { it.ts }
            )
        }
    }

    /** Última muestra por TS (a igual TS gana la última que llegó). */
    private fun lastSample(samples: List<CashSample>): CashSample? {
        var best: CashSample? = null
        for (sample in samples) {
            if (best == null || sample.ts >= best.ts) best = sample
        }
        return best
    }

    /** Resumen de caja de un día (yyyy-MM-dd). */
    fun summarize(day: String, records: List<CashRecord>, samples: List<CashSample>): CashDaySummary {
        val groups = groupShifts(records)
        val daySamples = samples.filter { SeneSyncProtocol.dayOf(it.ts) == day }
        // Turnos del día: los que se abrieron hoy, más el turno abierto de
        // un día anterior que sigue moviendo caja hoy (tiene muestras hoy).
        val shiftsOfDay = groups.mapNotNull { group ->
            val open = group.open
            val close = group.close
            val openDay = open?.let { SeneSyncProtocol.dayOf(it.ts) }
                ?: close?.let { SeneSyncProtocol.dayOf(it.ts) }
                ?: return@mapNotNull null
            val continuing = open != null && close == null && openDay < day &&
                daySamples.any { it.ts > open.ts }
            if (openDay == day || continuing) {
                group to (openDay != day)
            } else null
        }.sortedBy { it.first.open?.ts ?: it.first.close?.ts ?: Long.MAX_VALUE }

        val pagsOfDay = records.filter { it.kind == "PAG" && SeneSyncProtocol.dayOf(it.ts) == day }
        val firstOpen = shiftsOfDay.mapNotNull { it.first.open }.minByOrNull { it.ts }
        val lastClose = shiftsOfDay.mapNotNull { it.first.close }.maxByOrNull { it.ts }
        val openShift = shiftsOfDay.any { it.first.open != null && it.first.close == null }
        val hasShift = shiftsOfDay.isNotEmpty()
        // El Actual solo existe si el día tiene turno: sin turno no se
        // arrastra el saldo de otro día, aunque haya muestras sueltas.
        val currentCents = if (hasShift) lastSample(daySamples)?.cents else null

        val shiftDays = shiftsOfDay.map { (group, continuing) ->
            val fromTs = group.open?.ts ?: Long.MIN_VALUE
            val current = if (group.close == null) {
                // Turno abierto: último CAJ hasta el día que se mira.
                lastSample(samples.filter { it.ts >= fromTs && SeneSyncProtocol.dayOf(it.ts) <= day })?.cents
            } else null
            CashShiftDay(group.shift, group.open, group.close, continuing, current)
        }

        val movements = (shiftsOfDay.flatMap { (group, _) ->
            listOfNotNull(group.open, group.close)
        } + pagsOfDay).sortedBy { it.ts }

        return CashDaySummary(
            day = day,
            hasShift = hasShift,
            hasActivity = hasShift || pagsOfDay.isNotEmpty(),
            firstOpen = firstOpen,
            lastClose = lastClose,
            openShift = openShift,
            currentCents = currentCents,
            shifts = shiftDays,
            movements = movements
        )
    }
}
