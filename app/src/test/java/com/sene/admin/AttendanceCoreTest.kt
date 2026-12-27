package com.sene.admin

import com.sene.admin.AttendanceCore.CorrectionResult
import com.sene.admin.AttendanceCore.DayRecord
import com.sene.admin.AttendanceCore.InResult
import com.sene.admin.AttendanceCore.OutResult
import com.sene.admin.AttendanceCore.Schedule
import com.sene.admin.SeneSyncProtocol.SyncEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del módulo de asistencias (especificación del dueño, §15).
 * Cada prueba lleva el número del caso obligatorio que comprueba.
 *
 * La lógica es pura: el tiempo entra como parámetro, así que las pruebas
 * son deterministas en cualquier zona horaria.
 */
class AttendanceCoreTest {

    private val worker = "15"
    private val schedule = Schedule(worker, "08:00", "17:00", 5)
    private val workDays = setOf("lunes", "martes", "miercoles", "jueves", "viernes")

    private fun ts(day: String, hour: String) = AttendanceCore.tsOf(day, hour)

    private fun inAt(day: DayRecord?, date: String, hour: String, eventId: String = "E1"): InResult.Created {
        val result = AttendanceCore.registerIn(day, worker, date, ts(date, hour), "", AttendanceCore.SOURCE_PIN_LOCAL, eventId, schedule)
        assertTrue(result is InResult.Created)
        return result as InResult.Created
    }

    private fun outAt(day: DayRecord?, date: String, hour: String, eventId: String = "E2"): OutResult.Closed {
        val result = AttendanceCore.registerOut(day, worker, date, ts(date, hour), "", AttendanceCore.SOURCE_PIN_LOCAL, eventId, null, schedule)
        assertTrue(result is OutResult.Closed)
        return result as OutResult.Closed
    }

    // 1. Registrar una entrada y verificar que se guarde con hora real.
    @Test
    fun test01_entrySavedWithRealTime() {
        val at = ts("2026-11-30", "08:02")
        val created = inAt(null, "2026-11-30", "08:02")
        val shift = created.shift
        assertEquals(at, shift.inTs)
        assertEquals("2026-11-30", shift.date)
        assertEquals(worker, shift.employeeId)
        assertEquals(AttendanceCore.SHIFT_EN_CURSO, shift.status)
        assertEquals(0L, shift.outTs)
        assertEquals(1, created.day.shifts.size)
    }

    // 2. Registrar una salida y verificar que complete la entrada correspondiente.
    @Test
    fun test02_exitClosesSameRecord() {
        val day = inAt(null, "2026-11-30", "08:02").day
        val closed = outAt(day, "2026-11-30", "17:05")
        assertEquals(1, closed.day.shifts.size)
        assertEquals(closed.shift.id, day.shifts[0].id)
        assertEquals(ts("2026-11-30", "17:05"), closed.shift.outTs)
        assertEquals(AttendanceCore.SHIFT_COMPLETADA, closed.shift.status)
        assertEquals(9L * 60L * 60L * 1000L + 3L * 60L * 1000L, AttendanceCore.workedMillis(closed.day))
    }

    // 3. Dejar una jornada abierta y comprobar que aparezca EN CURSO.
    @Test
    fun test03_openShiftShowsEnCurso() {
        val day = inAt(null, "2026-11-30", "08:02").day
        val shift = day.shifts[0]
        assertEquals("EN CURSO", AttendanceCore.displayOutHour(shift))
        assertEquals(0L, shift.outTs)
        assertEquals("JORNADA EN CURSO", AttendanceCore.statusLabel(shift.status))
        assertEquals(AttendanceCore.DAY_EN_CURSO,
            AttendanceCore.dayStatus(day, "2026-11-30", "2026-11-30", true))
        assertEquals(0L, AttendanceCore.workedMillis(day))
    }

    // 4. Registrar posteriormente la salida y comprobar que se actualice el mismo registro.
    @Test
    fun test04_laterExitUpdatesSameRecord() {
        val day = inAt(null, "2026-11-30", "08:02").day
        val shiftId = day.shifts[0].id
        val closed = outAt(day, "2026-11-30", "17:05")
        assertEquals(1, closed.day.shifts.size)
        assertEquals(shiftId, closed.day.shifts[0].id)
        assertEquals("17:05", AttendanceCore.displayOutHour(closed.day.shifts[0]))
        assertEquals(AttendanceCore.DAY_TRABAJADO,
            AttendanceCore.dayStatus(closed.day, "2026-11-30", "2026-11-30", true))
    }

    // 5. Registrar dos turnos en un día y comprobar que se conserven por separado.
    @Test
    fun test05_doubleShiftKeptSeparate() {
        var day = inAt(null, "2026-11-30", "08:00").day
        day = outAt(day, "2026-11-30", "13:00").day
        day = inAt(day, "2026-11-30", "16:00", "E3").day
        day = outAt(day, "2026-11-30", "21:00", "E4").day
        assertEquals(2, day.shifts.size)
        assertNotEquals(day.shifts[0].id, day.shifts[1].id)
        assertEquals(ts("2026-11-30", "08:00"), day.shifts[0].inTs)
        assertEquals(ts("2026-11-30", "13:00"), day.shifts[0].outTs)
        assertEquals(ts("2026-11-30", "16:00"), day.shifts[1].inTs)
        assertEquals(ts("2026-11-30", "21:00"), day.shifts[1].outTs)
        assertEquals(10L * 60L * 60L * 1000L, AttendanceCore.workedMillis(day))
    }

    // 6. Verificar que el doble turno no duplique los días trabajados.
    @Test
    fun test06_doubleShiftNoDuplicateDay() {
        var day = inAt(null, "2026-11-30", "08:00").day
        day = outAt(day, "2026-11-30", "13:00").day
        day = inAt(day, "2026-11-30", "16:00", "E3").day
        day = outAt(day, "2026-11-30", "21:00", "E4").day
        val summary = AttendanceCore.periodSummary(
            mapOf("2026-11-30" to day), "2026-11-30", "2026-11-30", workDays, "2026-11-30"
        )
        assertEquals(1, summary.workedDays)
        assertEquals(2, summary.shifts)
        assertEquals(10L * 60L * 60L * 1000L, summary.hoursMillis)
    }

    // 7. Comprobar el cálculo de retardos según la tolerancia configurada.
    @Test
    fun test07_lateByTolerance() {
        // Programada 08:00, tolerancia 5: 08:12 = 7 min de retardo.
        assertEquals(7, AttendanceCore.lateMinutes(ts("2026-11-30", "08:12"), schedule))
        // 08:04 está dentro de la tolerancia: sin retardo.
        assertEquals(0, AttendanceCore.lateMinutes(ts("2026-11-30", "08:04"), schedule))
        // 08:05 es justo la tolerancia: sin retardo.
        assertEquals(0, AttendanceCore.lateMinutes(ts("2026-11-30", "08:05"), schedule))
        // 08:06 pasa la tolerancia por 1 minuto.
        assertEquals(1, AttendanceCore.lateMinutes(ts("2026-11-30", "08:06"), schedule))
        // Sin horario no hay retardo que calcular.
        assertEquals(0, AttendanceCore.lateMinutes(ts("2026-11-30", "09:30"), null))
        // La entrada guarda el retardo en el turno.
        val day = inAt(null, "2026-11-30", "08:12").day
        assertTrue(day.shifts[0].late)
        assertEquals(7, day.shifts[0].lateMinutes)
    }

    // 8. Comprobar faltas, descansos y permisos.
    @Test
    fun test08_absencesRestAndPermissions() {
        val days = mapOf<String, DayRecord>(
            // Viernes 27/11 sin registro y día pasado: FALTA (el perfil
            // existe desde el 23/11, así que el 27 sí puede ser falta).
            // Sábado 28/11 es descanso: nunca falta.
            // Jueves 26/11 con permiso: PERMISO, no falta.
            "2026-11-26" to DayRecord(worker, "2026-11-26", emptyList(),
                AttendanceCore.EXCEPTION_PERMISO, "Cita médica", "PATRÓN", ts("2026-11-26", "07:00"))
        )
        val today = "2026-11-30"
        val created = "2026-11-23"
        assertEquals(AttendanceCore.DAY_FALTA,
            AttendanceCore.dayStatus(days["2026-11-27"], "2026-11-27", today, true, 0L, created))
        assertEquals(AttendanceCore.DAY_DESCANSO,
            AttendanceCore.dayStatus(days["2026-11-28"], "2026-11-28", today, false, 0L, created))
        assertEquals(AttendanceCore.DAY_PERMISO,
            AttendanceCore.dayStatus(days["2026-11-26"], "2026-11-26", today, true, 0L, created))
        // Hoy sin registro todavía no es falta: el día no ha terminado.
        assertEquals(AttendanceCore.DAY_SIN_REGISTRO,
            AttendanceCore.dayStatus(null, "2026-11-30", today, true, 0L, created))
        val found = AttendanceCore.absences(days, "2026-11-23", "2026-11-30", workDays, today, created)
        assertEquals(listOf("2026-11-23", "2026-11-24", "2026-11-25", "2026-11-27"), found)
    }

    // 9. Comprobar que las asistencias alimenten correctamente la nómina.
    @Test
    fun test09_attendanceFeedsPayroll() {
        val days = mutableMapOf<String, DayRecord>()
        // Lun 23, mar 24, mié 25: jornada normal 08:00–17:00 (mié con retardo).
        for ((date, entry) in listOf("2026-11-23" to "08:00", "2026-11-24" to "08:00", "2026-11-25" to "08:12")) {
            var day = inAt(null, date, entry).day
            day = outAt(day, date, "17:00").day
            days[date] = day
        }
        // Jue 26: doble turno 08:00–13:00 y 16:00–21:00 (10 h, sin retardo).
        var thu = inAt(null, "2026-11-26", "08:00").day
        thu = outAt(thu, "2026-11-26", "13:00").day
        thu = inAt(thu, "2026-11-26", "16:00", "E3").day
        thu = outAt(thu, "2026-11-26", "21:00", "E4").day
        days["2026-11-26"] = thu
        // Vie 27: sin registro -> falta (el perfil existe desde el 23/11).
        // Hoy es sábado 28: la semana ya cerró.
        val summary = AttendanceCore.periodSummary(days, "2026-11-23", "2026-11-27", workDays, "2026-11-28", 0L, "2026-11-23")
        assertEquals(4, summary.workedDays)
        assertEquals(5, summary.shifts)
        // 9 h + 9 h + 8 h 48 min (miércoles entró 08:12) + 10 h = 36 h 48 min.
        assertEquals(132480000L, summary.hoursMillis)
        assertEquals(1, summary.lateCount)
        assertEquals(1, summary.absenceCount)
    }

    // Falta por primer inicio de turno (decisión del dueño 2026-12-02):
    // un día sin registro anterior al primer inicio NO es falta; desde
    // el primer inicio sí puede serlo. Caso del dueño (Mónica, perfil
    // creado 01/12/2026, primer turno 01/12): el lunes 30/11 no es
    // falta aunque sea día laboral pasado sin registro.
    @Test
    fun testFaltaAntesDePrimerTurnoNoEsFalta() {
        val today = "2026-12-01"
        val start = "2026-12-01"
        // Lun 30/11, anterior al primer inicio: sin registro, no falta.
        assertEquals(AttendanceCore.DAY_SIN_REGISTRO,
            AttendanceCore.dayStatus(null, "2026-11-30", today, true, 0L, start))
        // El primer inicio con hora ("2026-12-01 10:23:45", como lo trae
        // el evento TR) vale igual que la fecha sola.
        assertEquals(AttendanceCore.DAY_SIN_REGISTRO,
            AttendanceCore.dayStatus(null, "2026-11-30", today, true, 0L, "2026-12-01 10:23:45"))
        // El mismo día del primer inicio, sin registro y ya pasado, sí es falta.
        assertEquals(AttendanceCore.DAY_FALTA,
            AttendanceCore.dayStatus(null, "2026-12-01", "2026-12-02", true, 0L, start))
        val found = AttendanceCore.absences(emptyMap(), "2026-11-30", "2026-12-01", workDays, today, start)
        assertEquals(emptyList<String>(), found)
    }

    // Decisión del dueño 2026-12-02: la falta se cuenta solo a partir
    // del primer inicio de turno; la creación es solo la referencia.
    // Mónica: perfil creado mar 01/12, primer turno lun 30/11 (el lunes
    // se trabajó antes de que el perfil tuviera fecha). Evaluado sábado
    // 05/12: el lunes es trabajado y las faltas son mar–vie (4); el
    // sábado es hoy y todavía no es falta. Los días antes del primer
    // turno son "sin registro", nunca falta.
    @Test
    fun testFaltaDesdePrimerTurno() {
        val weekDays = setOf("lunes", "martes", "miercoles", "jueves", "viernes", "sabado")
        val days = mutableMapOf<String, DayRecord>()
        var monday = inAt(null, "2026-11-30", "08:00").day
        monday = outAt(monday, "2026-11-30", "16:00").day
        days["2026-11-30"] = monday
        val today = "2026-12-05"
        val start = "2026-11-30"
        assertEquals(AttendanceCore.DAY_TRABAJADO,
            AttendanceCore.dayStatus(days["2026-11-30"], "2026-11-30", today, true, 0L, start))
        // El sábado (hoy) sin registro todavía no es falta.
        assertEquals(AttendanceCore.DAY_SIN_REGISTRO,
            AttendanceCore.dayStatus(null, "2026-12-05", today, true, 0L, start))
        val found = AttendanceCore.absences(days, "2026-11-30", "2026-12-05", weekDays, today, start)
        assertEquals(listOf("2026-12-01", "2026-12-02", "2026-12-03", "2026-12-04"), found)
        // Antes del primer turno no hay falta aunque no haya registro:
        // perfil creado 01/12, primer turno 02/12 → el 01/12 es sin
        // registro, no falta.
        assertEquals(AttendanceCore.DAY_SIN_REGISTRO,
            AttendanceCore.dayStatus(null, "2026-12-01", today, true, 0L, "2026-12-02"))
    }

    // Sin fecha de creación conocida ni evidencia: el día sin registro no
    // es falta, es sin registro. Nunca se inventa una fecha de creación.
    @Test
    fun testFaltaSinFechaConocidaNoEsFalta() {
        val today = "2026-11-30"
        assertEquals(AttendanceCore.DAY_SIN_REGISTRO,
            AttendanceCore.dayStatus(null, "2026-11-27", today, true))
        val found = AttendanceCore.absences(emptyMap(), "2026-11-23", "2026-11-30", workDays, today)
        assertEquals(emptyList<String>(), found)
        val summary = AttendanceCore.periodSummary(emptyMap(), "2026-11-23", "2026-11-27", workDays, "2026-11-28")
        assertEquals(0, summary.absenceCount)
    }

    // La fecha de inicio efectiva (decisión del dueño 2026-12-02): el
    // primer inicio de turno manda; la creación es la referencia cuando
    // no se guardó el primer turno; si tampoco, el primer día guardado.
    // "" cuando no hay nada: nunca se inventa.
    @Test
    fun testEffectiveStartDate() {
        assertEquals("2026-11-26",
            AttendanceCore.effectiveStartDate("2026-11-25 09:00:00", "2026-11-26", "2026-11-24"))
        assertEquals("2026-11-26",
            AttendanceCore.effectiveStartDate("", "2026-11-26 08:00:00", "2026-11-24"))
        assertEquals("2026-11-24",
            AttendanceCore.effectiveStartDate("", "", "2026-11-24"))
        assertEquals("", AttendanceCore.effectiveStartDate("", "", ""))
        assertEquals("", AttendanceCore.effectiveStartDate("No disponible", "", ""))
        // Primer turno antes de la creación (Mónica: turno lun 30/11,
        // perfil creado mar 01/12): manda lo más tarde entre creación
        // y primer turno (decisión del dueño 2026-12-02: nunca falta
        // antes de la creación del perfil).
        assertEquals("2026-12-01",
            AttendanceCore.effectiveStartDate("2026-12-01 18:00:00", "2026-11-30 08:00:00", "2026-11-29"))
        // Sin primer turno guardado, la creación es la referencia.
        assertEquals("2026-12-01",
            AttendanceCore.effectiveStartDate("2026-12-01 18:00:00", "", "2026-11-29"))
    }

    // El resumen del periodo no cuenta como faltas los días previos al primer inicio de turno.
    @Test
    fun testPeriodSummaryExcludesDaysBeforeFirstShift() {
        val days = mutableMapOf<String, DayRecord>()
        var day = inAt(null, "2026-11-27", "08:00").day
        day = outAt(day, "2026-11-27", "17:00").day
        days["2026-11-27"] = day
        // Primer turno el 26/11: el 23, 24 y 25 no son falta; el 26 sin registro sí.
        val summary = AttendanceCore.periodSummary(days, "2026-11-23", "2026-11-27", workDays, "2026-11-28", 0L, "2026-11-26")
        assertEquals(1, summary.absenceCount)
        // Primer turno el 27/11 (día trabajado): ninguna falta en el periodo.
        val summary2 = AttendanceCore.periodSummary(days, "2026-11-23", "2026-11-27", workDays, "2026-11-28", 0L, "2026-11-27")
        assertEquals(0, summary2.absenceCount)
    }

    // El panel no cuenta como falta al trabajador cuyo primer turno es después del día.
    @Test
    fun testPanelTotalsExcludesDaysBeforeFirstShift() {
        val date = "2026-11-27"
        val today = "2026-11-30"
        val daysByWorker = mapOf<String, DayRecord?>("15" to null, "16" to null)
        val workDaysByWorker = mapOf("15" to workDays, "16" to workDays)
        // 15 con primer turno el 25/11: el 27 sin registro es falta.
        // 16 con primer turno el 28/11: el 27 no es falta.
        val created = mapOf("15" to "2026-11-25", "16" to "2026-11-28")
        val totals = AttendanceCore.panelTotals(daysByWorker, date, today, workDaysByWorker, created)
        assertEquals(1, totals.absences)
        assertEquals(2, totals.totalWorkers)
    }

    // 10. Recibir dos veces el mismo evento y comprobar que no se duplique.
    @Test
    fun test10_sameEventTwiceNoDuplicate() {
        val date = "2026-11-30"
        var day: DayRecord? = null
        day = AttendanceCore.applySyncIn(day, worker, date, ts(date, "08:02"), "", "EVT-AE-1", schedule)
        assertEquals(1, day!!.shifts.size)
        assertTrue(AttendanceCore.hasEventId(day, "EVT-AE-1"))
        // El mismo AE otra vez: el día queda igual, sin duplicar.
        val again = AttendanceCore.applySyncIn(day, worker, date, ts(date, "08:02"), "", "EVT-AE-1", schedule)
        assertEquals(1, again.shifts.size)
        assertEquals(day, again)
        day = AttendanceCore.applySyncOut(day, worker, date, ts(date, "17:05"), "", "EVT-AS-1", null, schedule)
        assertEquals(1, day.shifts.size)
        val againOut = AttendanceCore.applySyncOut(day, worker, date, ts(date, "17:05"), "", "EVT-AS-1", null, schedule)
        assertEquals(1, againOut.shifts.size)
        assertEquals(day, againOut)
    }

    // 11. Registrar asistencias sin internet y comprobar que se conserven
    // (la tienda persiste exactamente estos mapas; ida y vuelta sin pérdidas).
    @Test
    fun test11_offlineRecordsPersistRoundTrip() {
        var day = inAt(null, "2026-11-30", "08:12").day
        day = outAt(day, "2026-11-30", "17:05").day
        val map = AttendanceCore.dayToMap(day)
        val restored = AttendanceCore.dayFromMap(worker, "2026-11-30", map)
        assertEquals(day.employeeId, restored.employeeId)
        assertEquals(day.date, restored.date)
        assertEquals(day.shifts.size, restored.shifts.size)
        val original = day.shifts[0]
        val back = restored.shifts[0]
        assertEquals(original.inTs, back.inTs)
        assertEquals(original.outTs, back.outTs)
        assertEquals(original.status, back.status)
        assertEquals(original.lateMinutes, back.lateMinutes)
        assertTrue(back.late)
        assertEquals(original.inEventId, back.inEventId)
        // Horario y corrección también sobreviven a la vuelta.
        val schedMap = AttendanceCore.scheduleToMap(schedule)
        assertEquals(schedule, AttendanceCore.scheduleFromMap(schedMap))
    }

    // 12. Recuperar internet y comprobar que se sincronicen los pendientes
    // (el paquete AE/AS se aplica al recibirlo; el ACK solo confirma lo guardado).
    @Test
    fun test12_syncOnReconnectAppliesOnce() {
        val days = mutableMapOf<String, DayRecord?>()
        val backend = object : SeneSyncBackend {
            override fun productExists(code: String) = true
            override fun adjustStock(code: String, delta: Int, eventId: String) = true
            override fun setStock(code: String, name: String, priceCents: Long, category: String, stock: Int, eventId: String) = true
            override fun updateCatalog(code: String, priceCents: Long?, category: String?, eventId: String) = true
            override fun recordSale(event: SyncEvent, items: List<Pair<String, Int>>, totalCents: Long) = true
            override fun recordDamaged(event: SyncEvent, code: String, qty: Int, motive: String?, doc: String?) = true
            override fun recordCashOpen(event: SyncEvent, shift: String, initialCents: Long) = true
            override fun recordCashClose(event: SyncEvent, shift: String, expectedCents: Long, countedCents: Long?) = true
            override fun recordAttendanceIn(event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, lateMinutes: Int): Boolean {
                days[employeeId + "|" + date] = AttendanceCore.applySyncIn(
                    days[employeeId + "|" + date], employeeId, date,
                    AttendanceCore.tsOf(date, hour), shift ?: "", event.id, schedule)
                return true
            }
            override fun recordAttendanceOut(event: SyncEvent, employeeId: String, date: String, hour: String, shift: String?, motive: String?): Boolean {
                days[employeeId + "|" + date] = AttendanceCore.applySyncOut(
                    days[employeeId + "|" + date], employeeId, date,
                    AttendanceCore.tsOf(date, hour), shift ?: "", event.id, motive, schedule)
                return true
            }
            override fun recordLoan(event: SyncEvent, employeeId: String, doc: String?, amountCents: Long, motive: String?) = true
            override fun recordConsumption(event: SyncEvent, employeeId: String, doc: String?, code: String, qty: Int, amountCents: Long) = true
            override fun recordPayrollPayment(event: SyncEvent, employeeId: String, period: String, netCents: Long) = true
            // El backend falso no usaba TR; sin este método el archivo no compila
            // (ya estaba roto antes, sin CI nadie lo notó; se agrega al añadir pruebas).
            override fun recordWorkerProfile(event: SyncEvent, employeeId: String, name: String, phone: String?, salaryCents: Long, payDay: String, workDays: String, hours: Int, createdAt: String, position: String?, active: Boolean?) = true
        }
        val applied = object : SeneSyncAppliedIds {
            private val ids = mutableSetOf<String>()
            override fun hasApplied(eventId: String) = eventId in ids
            override fun markApplied(eventId: String) = ids.add(eventId)
        }
        val text = "[SYNC]\nV=1\nFROM=VENTAS\nTO=SENEADMIN\nBATCH=000001\nINST=inst-1\nN=2\n" +
            "[EC] ID=EVT-AE-9|T=AE|TS=${ts("2026-11-30", "08:02")}|EMP=15|H=08:02\n" +
            "[EC] ID=EVT-AS-9|T=AS|TS=${ts("2026-11-30", "17:05")}|EMP=15|H=17:05\n" +
            "[/SYNC]"
        val parsed = SeneSyncProtocol.parsePackage(text)
        assertTrue(parsed.pkg != null)
        val first = SeneSyncApplier.apply(parsed.pkg!!, backend, applied)
        assertEquals(listOf("EVT-AE-9", "EVT-AS-9"), first.ok)
        assertTrue(first.errors.isEmpty())
        val stored = days["15|2026-11-30"]!!
        assertEquals(1, stored.shifts.size)
        assertEquals(AttendanceCore.SHIFT_COMPLETADA, stored.shifts[0].status)
        // El mismo paquete otra vez (reintento tras reconectar): se salta sin duplicar.
        val second = SeneSyncApplier.apply(parsed.pkg!!, backend, applied)
        assertEquals(2, second.skipped.size)
        assertEquals(1, days["15|2026-11-30"]!!.shifts.size)
        // El ACK confirma solo lo guardado.
        val ack = SeneSyncProtocol.buildAckText("000001", second.ok, second.errors)
        assertTrue(ack.contains("EVT-AE-9") && ack.contains("EVT-AS-9"))
    }

    // 13. Comprobar que los trabajadores solo consulten su propia información.
    @Test
    fun test13_workerSeesOnlyOwn() {
        assertTrue(AttendanceCore.canView(true, null, "15"))
        assertTrue(AttendanceCore.canView(true, "16", "15"))
        assertTrue(AttendanceCore.canView(false, "15", "15"))
        assertFalse(AttendanceCore.canView(false, "15", "16"))
        assertFalse(AttendanceCore.canView(false, null, "15"))
        assertFalse(AttendanceCore.canView(false, "", "15"))
    }

    // 14. Comprobar que las correcciones conserven el historial.
    @Test
    fun test14_correctionsKeepHistory() {
        var day = inAt(null, "2026-11-30", "08:02").day
        day = outAt(day, "2026-11-30", "17:05").day
        val shiftId = day.shifts[0].id
        val result = AttendanceCore.applyCorrection(
            day, shiftId, ts("2026-11-30", "08:00"), ts("2026-11-30", "17:00"),
            "La entrada real fue a las 08:00", "PATRÓN", ts("2026-11-30", "18:00"),
            payrollPaid = false, schedule = schedule
        )
        assertTrue(result is CorrectionResult.Applied)
        val applied = result as CorrectionResult.Applied
        val correction = applied.correction
        // El original queda guardado en la corrección.
        assertEquals(ts("2026-11-30", "08:02"), correction.originalInTs)
        assertEquals(ts("2026-11-30", "17:05"), correction.originalOutTs)
        assertEquals("La entrada real fue a las 08:00", correction.motive)
        assertEquals("PATRÓN", correction.by)
        assertTrue(correction.applied)
        // El registro vivo toma los valores corregidos.
        val fixed = applied.day.shifts[0]
        assertEquals(ts("2026-11-30", "08:00"), fixed.inTs)
        assertEquals(ts("2026-11-30", "17:00"), fixed.outTs)
        assertTrue(fixed.corrected)
        // La corrección sobrevive a la vuelta por mapa.
        val restored = AttendanceCore.correctionFromMap(AttendanceCore.correctionToMap(correction))
        assertEquals(correction, restored)
    }

    // 15. Comprobar que las nóminas pagadas no se alteren silenciosamente.
    @Test
    fun test15_paidPayrollNotSilentlyChanged() {
        var day = inAt(null, "2026-11-30", "08:02").day
        day = outAt(day, "2026-11-30", "17:05").day
        val shiftId = day.shifts[0].id
        val result = AttendanceCore.applyCorrection(
            day, shiftId, ts("2026-11-30", "08:00"), ts("2026-11-30", "17:00"),
            "Corrección tardía", "PATRÓN", ts("2026-12-05", "10:00"),
            payrollPaid = true, schedule = schedule
        )
        assertTrue(result is CorrectionResult.BlockedByPaidPayroll)
        val blocked = result as CorrectionResult.BlockedByPaidPayroll
        // El registro vivo NO cambió.
        assertEquals(ts("2026-11-30", "08:02"), blocked.day.shifts[0].inTs)
        assertEquals(ts("2026-11-30", "17:05"), blocked.day.shifts[0].outTs)
        assertFalse(blocked.day.shifts[0].corrected)
        // La corrección queda registrada, marcada sin aplicar y con la nómina pagada.
        assertFalse(blocked.correction.applied)
        assertTrue(blocked.correction.payrollPaid)
        assertEquals("Corrección tardía", blocked.correction.motive)
    }

    // Extra: salida sin entrada previa no inventa una entrada.
    @Test
    fun testOrphanExitNeverInventsEntry() {
        val result = AttendanceCore.registerOut(
            null, worker, "2026-11-30", ts("2026-11-30", "17:05"), "",
            AttendanceCore.SOURCE_SYNC, "EVT-AS-ORPHAN", null, schedule
        )
        assertTrue(result is OutResult.Orphan)
        val orphan = result as OutResult.Orphan
        assertEquals(0L, orphan.shift.inTs)
        assertEquals(AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA, orphan.shift.status)
        assertTrue(orphan.shift.inconsistent)
        assertEquals(AttendanceCore.DAY_INCOMPLETO,
            AttendanceCore.dayStatus(orphan.day, "2026-11-30", "2026-11-30", true))
    }

    // Extra: segundo turno con el anterior abierto es inconsistencia a resolver primero.
    @Test
    fun testSecondShiftWhileOpenIsInconsistency() {
        val day = inAt(null, "2026-11-30", "08:00").day
        val attempt = AttendanceCore.registerIn(
            day, worker, "2026-11-30", ts("2026-11-30", "16:00"), "",
            AttendanceCore.SOURCE_PIN_LOCAL, "E3", schedule
        )
        assertTrue(attempt is InResult.AlreadyOpen)
        val blocked = attempt as InResult.AlreadyOpen
        assertEquals(1, blocked.day.shifts.size)
        // Por sincronización se guarda marcando ambos como inconsistentes.
        val forced = AttendanceCore.registerInForce(
            day, worker, "2026-11-30", ts("2026-11-30", "16:00"), "",
            AttendanceCore.SOURCE_SYNC, "E3", schedule
        )
        assertEquals(2, forced.day.shifts.size)
        assertTrue(forced.day.shifts[0].inconsistent)
        assertTrue(forced.day.shifts[1].inconsistent)
        // Resolver: el patrón cierra el turno anterior con su hora.
        val resolved = AttendanceCore.closeOpenShift(
            forced.day, forced.day.shifts[0].id, ts("2026-11-30", "13:00"), "Cierre por inconsistencia"
        )
        assertTrue(resolved != null)
        assertEquals(AttendanceCore.SHIFT_CERRADA_POR_PATRON, resolved!!.shifts[0].status)
        assertFalse(resolved.shifts[0].inconsistent)
        assertEquals(AttendanceCore.SHIFT_EN_CURSO, resolved.shifts[1].status)
    }

    // Extra: el primer turno de un doble turno NO es salida anticipada; el día corto sí.
    @Test
    fun testFinalizeDayEarlyExit() {
        // Doble turno que suma 10 h: ningún turno es salida anticipada.
        var day = inAt(null, "2026-11-30", "08:00").day
        day = outAt(day, "2026-11-30", "13:00").day
        day = inAt(day, "2026-11-30", "16:00", "E3").day
        day = outAt(day, "2026-11-30", "21:00", "E4").day
        val finalized = AttendanceCore.finalizeDay(day, schedule)!!
        assertTrue(finalized.shifts.all { it.status == AttendanceCore.SHIFT_COMPLETADA })
        assertEquals(AttendanceCore.DAY_TRABAJADO,
            AttendanceCore.dayStatus(finalized, "2026-11-30", "2026-11-30", true))
        // Un solo turno que termina a las 15:00 (jornada hasta 17:00): salida anticipada.
        var short = inAt(null, "2026-11-30", "08:00").day
        short = outAt(short, "2026-11-30", "15:00").day
        val finalizedShort = AttendanceCore.finalizeDay(short, schedule)!!
        assertEquals(AttendanceCore.SHIFT_SALIDA_ANTICIPADA, finalizedShort.shifts[0].status)
        assertEquals(AttendanceCore.DAY_SALIDA_ANTICIPADA,
            AttendanceCore.dayStatus(finalizedShort, "2026-11-30", "2026-11-30", true))
        assertEquals(AttendanceCore.LEGACY_EARLY_EXIT,
            AttendanceCore.legacyDayStatus(finalizedShort.shifts))
    }

    // Resumen mensual (referencia del dueño): días, horas, adicionales, faltas, cierres.
    @Test
    fun testMonthSummaryCountsDaysHoursOvertimeAbsencesAndEarlyExits() {
        val expectedPerDay = 9L * 3600000L
        // Lunes 2026-11-30: 08:00–18:00 = 10 h (1 h adicional).
        var monday = inAt(null, "2026-11-30", "08:00").day
        monday = outAt(monday, "2026-11-30", "18:00").day
        monday = AttendanceCore.finalizeDay(monday, schedule)!!
        // Martes 2026-12-01: 08:00–15:00 = 7 h, cierre anticipado.
        var tuesday = inAt(null, "2026-12-01", "08:00", "E3").day
        tuesday = outAt(tuesday, "2026-12-01", "15:00", "E4").day
        tuesday = AttendanceCore.finalizeDay(tuesday, schedule)!!
        // Miércoles 2026-12-02: sin registro (falta, día laboral pasado).
        val days = mapOf("2026-11-30" to monday, "2026-12-01" to tuesday)
        // faltaStartDate = primer turno/creación, como lo pasa
        // AttendanceStore.monthSummary con effectiveStartDate. Sin esa
        // fecha el día sin registro es "sin registro", no falta (no se
        // inventa desde cuándo puede tener faltas).
        val summary = AttendanceCore.monthSummary(
            days, "2026-11-30", "2026-12-02", workDays, "2026-12-03", expectedPerDay,
            faltaStartDate = "2026-11-30"
        )
        assertEquals(2, summary.workedDays)
        assertEquals(2, summary.shifts)
        assertEquals(17L * 3600000L, summary.hoursMillis)
        assertEquals(1L * 3600000L, summary.overtimeMillis)
        assertEquals(1, summary.absenceCount)
        assertEquals(1, summary.earlyExitDays)
        assertEquals(0, summary.incompleteDays)
    }

    @Test
    fun testShiftDisplayLabel() {
        assertEquals("ÚNICO TURNO", AttendanceCore.shiftDisplayLabel(0, 1))
        assertEquals("PRIMER TURNO", AttendanceCore.shiftDisplayLabel(0, 2))
        assertEquals("SEGUNDO TURNO", AttendanceCore.shiftDisplayLabel(1, 2))
        assertEquals("TURNO 3", AttendanceCore.shiftDisplayLabel(2, 3))
    }

    // 20. La misma entrada reenviada con otro ID de evento no crea otro
    // turno (auditoría 2026-11-30, hallazgo 3: el TURNO 3 duplicado de Mónica).
    @Test
    fun test20_sameTimeDifferentIdNoDuplicate() {
        val date = "2026-11-30"
        var day: DayRecord? = null
        day = AttendanceCore.applySyncIn(day, worker, date, ts(date, "16:21"), "", "EVT-AE-1", schedule)
        assertEquals(1, day!!.shifts.size)
        // Misma hora, otro ID: el día queda igual, sin duplicar.
        val again = AttendanceCore.applySyncIn(day, worker, date, ts(date, "16:21"), "", "EVT-AE-2", schedule)
        assertEquals(1, again.shifts.size)
        assertEquals(day, again)
        day = AttendanceCore.applySyncOut(day, worker, date, ts(date, "17:22"), "", "EVT-AS-1", null, schedule)
        assertEquals(1, day.shifts.size)
        // Misma salida, otro ID: tampoco se duplica ni se reabre.
        val againOut = AttendanceCore.applySyncOut(day, worker, date, ts(date, "17:22"), "", "EVT-AS-2", null, schedule)
        assertEquals(1, againOut.shifts.size)
        assertEquals(day, againOut)
    }

    // Vacaciones por ley (cambio 7, 2026-12-01): días por años de servicio.
    @Test
    fun testVacationDaysForYears() {
        assertEquals(0, AttendanceCore.vacationDaysForYears(0))
        assertEquals(12, AttendanceCore.vacationDaysForYears(1))
        assertEquals(14, AttendanceCore.vacationDaysForYears(2))
        assertEquals(16, AttendanceCore.vacationDaysForYears(3))
        assertEquals(18, AttendanceCore.vacationDaysForYears(4))
        assertEquals(20, AttendanceCore.vacationDaysForYears(5))
        assertEquals(22, AttendanceCore.vacationDaysForYears(6))
        assertEquals(22, AttendanceCore.vacationDaysForYears(10))
        assertEquals(24, AttendanceCore.vacationDaysForYears(11))
        assertEquals(24, AttendanceCore.vacationDaysForYears(15))
        assertEquals(26, AttendanceCore.vacationDaysForYears(16))
        assertEquals(26, AttendanceCore.vacationDaysForYears(20))
        assertEquals(28, AttendanceCore.vacationDaysForYears(21))
        assertEquals(28, AttendanceCore.vacationDaysForYears(25))
        assertEquals(30, AttendanceCore.vacationDaysForYears(26))
        assertEquals(30, AttendanceCore.vacationDaysForYears(30))
        assertEquals(32, AttendanceCore.vacationDaysForYears(31))
        assertEquals(32, AttendanceCore.vacationDaysForYears(40))
    }

    // Antigüedad: años completos desde la creación del perfil hasta hoy.
    @Test
    fun testYearsOfService() {
        assertEquals(1, AttendanceCore.yearsOfService("2025-12-01", "2026-12-01"))
        assertEquals(0, AttendanceCore.yearsOfService("2025-12-02", "2026-12-01"))
        assertEquals(5, AttendanceCore.yearsOfService("2020-06-15", "2026-06-14"))
        assertEquals(6, AttendanceCore.yearsOfService("2020-06-15", "2026-06-15"))
        assertEquals(0, AttendanceCore.yearsOfService("", "2026-12-01"))
        assertEquals(0, AttendanceCore.yearsOfService("No disponible", "2026-12-01"))
        assertEquals(0, AttendanceCore.yearsOfService("2026-12-02", "2026-12-01"))
        // La creación con hora vale igual que la fecha sola.
        assertEquals(1, AttendanceCore.yearsOfService("2025-12-01 10:23:45", "2026-12-01"))
        // Antigüedad y días por ley juntos.
        assertEquals(12, AttendanceCore.vacationEntitlement("2025-12-01", "2026-12-01"))
        assertEquals(0, AttendanceCore.vacationEntitlement("2026-06-01", "2026-12-01"))
    }

    // Días de vacaciones ya tomados en un año: solo cuentan las vacaciones.
    @Test
    fun testVacationDaysTaken() {
        val days = mapOf<String, DayRecord>(
            "2026-03-02" to DayRecord(worker, "2026-03-02", emptyList(), AttendanceCore.EXCEPTION_VACACIONES, "", "PATRÓN", 0L),
            "2026-03-03" to DayRecord(worker, "2026-03-03", emptyList(), AttendanceCore.EXCEPTION_VACACIONES, "", "PATRÓN", 0L),
            "2026-03-04" to DayRecord(worker, "2026-03-04", emptyList(), AttendanceCore.EXCEPTION_PERMISO, "", "PATRÓN", 0L),
            "2025-12-20" to DayRecord(worker, "2025-12-20", emptyList(), AttendanceCore.EXCEPTION_VACACIONES, "", "PATRÓN", 0L)
        )
        assertEquals(2, AttendanceCore.vacationDaysTaken(days, "2026"))
        assertEquals(1, AttendanceCore.vacationDaysTaken(days, "2025"))
        assertEquals(0, AttendanceCore.vacationDaysTaken(days, "2024"))
    }

    // Extra: la traducción de estados al JSON antiguo y de vuelta no pierde información.
    @Test
    fun testLegacyStatusRoundTrip() {
        for (coreStatus in listOf(
            AttendanceCore.SHIFT_EN_CURSO, AttendanceCore.SHIFT_COMPLETADA,
            AttendanceCore.SHIFT_SALIDA_ANTICIPADA, AttendanceCore.SHIFT_CERRADA_POR_PATRON
        )) {
            val legacy = AttendanceCore.legacyShiftStatus(coreStatus, ts("2026-11-30", "08:00"))
            assertEquals(coreStatus, AttendanceCore.coreShiftStatus(legacy, ts("2026-11-30", "08:00")))
        }
        // La salida sin entrada se distingue porque su entrada es 0.
        val legacyOrphan = AttendanceCore.legacyShiftStatus(AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA, 0L)
        assertEquals(AttendanceCore.SHIFT_SALIDA_SIN_ENTRADA, AttendanceCore.coreShiftStatus(legacyOrphan, 0L))
    }
    // Bloqueo de turno por vacaciones/permisos (orden del dueño 2026-12-01):
    // con permiso aprobado ese día no se puede iniciar turno.
    @Test
    fun test21_permisoBloqueaInicioDeTurno() {
        val day = DayRecord(worker, "2026-12-03", emptyList(),
            AttendanceCore.EXCEPTION_PERMISO, "Cita médica", "PATRÓN", ts("2026-12-03", "07:00"))
        val result = AttendanceCore.registerIn(day, worker, "2026-12-03", ts("2026-12-03", "08:00"), "", AttendanceCore.SOURCE_PIN_LOCAL, "E1", schedule)
        assertTrue(result is InResult.Blocked)
        val blocked = result as InResult.Blocked
        assertEquals(AttendanceCore.EXCEPTION_PERMISO, blocked.exception)
        assertEquals(0, blocked.day.shifts.size)
    }

    // Con vacaciones aprobadas ese día tampoco se puede iniciar turno.
    @Test
    fun test22_vacacionesBloqueanInicioDeTurno() {
        val day = DayRecord(worker, "2026-12-03", emptyList(),
            AttendanceCore.EXCEPTION_VACACIONES, "", "PATRÓN", ts("2026-12-03", "07:00"))
        val result = AttendanceCore.registerIn(day, worker, "2026-12-03", ts("2026-12-03", "08:00"), "", AttendanceCore.SOURCE_PIN_LOCAL, "E1", schedule)
        assertTrue(result is InResult.Blocked)
        assertEquals(AttendanceCore.EXCEPTION_VACACIONES, (result as InResult.Blocked).exception)
        assertEquals(0, result.day.shifts.size)
    }

    // La excepción aprobada DESPUÉS de entrar no esconde el turno abierto:
    // si ya hay turno en curso, manda el caso de turno sin cerrar.
    @Test
    fun test23_excepcionDespuesDeEntrarNoEscondeTurnoAbierto() {
        val day = inAt(null, "2026-12-03", "08:00").day
        val withException = day.copy(exception = AttendanceCore.EXCEPTION_PERMISO,
            exceptionMotive = "Cita médica", exceptionBy = "PATRÓN",
            exceptionAtMillis = ts("2026-12-03", "09:00"))
        val result = AttendanceCore.registerIn(withException, worker, "2026-12-03", ts("2026-12-03", "10:00"), "", AttendanceCore.SOURCE_PIN_LOCAL, "E2", schedule)
        assertTrue(result is InResult.AlreadyOpen)
    }

    // Sin excepción ese día, la entrada se registra normal (quitar la
    // excepción vuelve a permitir el turno).
    @Test
    fun test24_sinExcepcionLaEntradaSeRegistra() {
        val day = DayRecord(worker, "2026-12-03", emptyList())
        val result = AttendanceCore.registerIn(day, worker, "2026-12-03", ts("2026-12-03", "08:00"), "", AttendanceCore.SOURCE_PIN_LOCAL, "E1", schedule)
        assertTrue(result is InResult.Created)
        assertEquals(1, (result as InResult.Created).day.shifts.size)
    }

    // Un evento AE de SENE VENTAS en un día con permiso no crea turno:
    // se consume sin guardar nada y no se reintenta después.
    @Test
    fun test25_eventoSyncNoCreaTurnoEnDiaConPermiso() {
        val day = DayRecord(worker, "2026-12-03", emptyList(),
            AttendanceCore.EXCEPTION_PERMISO, "Cita médica", "PATRÓN", ts("2026-12-03", "07:00"))
        val applied = AttendanceCore.applySyncIn(day, worker, "2026-12-03", ts("2026-12-03", "08:02"), "", "E9", schedule)
        assertEquals(0, applied.shifts.size)
        assertEquals(AttendanceCore.EXCEPTION_PERMISO, applied.exception)
    }

}
