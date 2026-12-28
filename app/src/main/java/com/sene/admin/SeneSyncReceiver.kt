package com.sene.admin

import org.json.JSONObject

import android.content.Context

/**
 * Receptor [SYNC] — orquesta pedir pendientes, interpretar, guardar local
 * idempotente y responder ACK.
 *
 * Flujo (protocolo §2 y §6):
 * 1. Pide pendientes a SERVER-SENE (POST /sync/pending).
 * 2. Interpreta el paquete [SYNC] con SeneSyncProtocol.
 * 3. Aplica cada evento [EC] con SeneSyncApplier sobre los almacenes
 *    locales (idempotente por ID de evento).
 * 4. Responde ACK (POST /sync/ack) solo con lo realmente guardado.
 * 5. Guarda la fecha/hora del último sync con éxito en la misma fuente que
 *    lee el tablero ("Última sincronización").
 *
 * Cuándo se comunica con el servidor (protocolo §6): solo cuando hay
 * pendientes que recibir: al llegar un aviso push, en el ciclo de
 * respaldo de 15 min, la primera vez tras vincular, o para el ACK. Las
 * pantallas normales (inventario, ventas, reportes, búsquedas) siguen
 * leyendo solo los almacenes locales y no llaman aquí.
 *
 * Disparo automático: al llegar un aviso push FCM (type="sync"),
 * SeneFcmService ejecuta [syncBlocking] al instante, sin que el dueño
 * apriete nada (orden del dueño 2026-11-30). SeneSyncAutoWorker
 * (WorkManager, cada 15 min, solo con red) queda SOLO de respaldo por si
 * algún aviso push no llega. El botón "SINCRONIZAR AHORA" y la revisión
 * al abrir el tablero siguen quitados.
 * Las pantallas normales (inventario, ventas, reportes, búsquedas) siguen
 * leyendo solo los almacenes locales y no llaman aquí.
 */
object SeneSyncReceiver {

    const val SYNC_LIMIT = 100

    data class SyncResult(
        val success: Boolean,
        val batch: String?,
        val okIds: List<String>,
        val errorIds: List<String>,
        val applied: Int,
        val skipped: Int,
        val ackSent: Boolean,
        val message: String
    )

    /** InstallationId del negocio (el que llegó por QR desde SENE VENTAS). */
    fun installationId(context: Context): String? {
        return try {
            GuardianConfigStore.read(context.applicationContext)
                ?.installationId?.trim()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** Última sincronización con éxito (misma fuente que el tablero). */
    fun lastSuccessMillis(context: Context): Long =
        SeneSyncStore.lastSuccess(context.applicationContext)

    /**
     * Un ciclo en hilo de fondo. Siempre intenta pedir pendientes.
     * [onResult] se invoca en ese hilo (el llamador lo pasa a la interfaz
     * con runOnUiThread). El Worker periódico usa [syncBlocking] directo.
     */
    fun syncNow(context: Context, onResult: ((SyncResult) -> Unit)? = null) {
        val app = context.applicationContext
        Thread {
            val result = try {
                syncBlocking(app)
            } catch (e: Exception) {
                SyncResult(
                    success = false, batch = null,
                    okIds = emptyList(), errorIds = emptyList(),
                    applied = 0, skipped = 0, ackSent = false,
                    message = "No se pudo sincronizar: " + (e.message ?: "error")
                )
            }
            try {
                onResult?.invoke(result)
            } catch (_: Exception) {
            }
        }.start()
    }

    /** Un ciclo completo: pedir, interpretar, guardar y confirmar ACK. */
    fun syncBlocking(context: Context): SyncResult {
        val app = context.applicationContext
        val installation = installationId(app)
            ?: return SyncResult(
                success = false, batch = null,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = false,
                message = "SeneAdmin aún no está vinculado con SENE VENTAS. " +
                    "Escanea el QR en SENE VENTAS. Los datos pasan solos a SeneAdmin."
            )
        // Camino inverso (cambio 6): si hay cambios de perfil pendientes
        // de mandar a SENE VENTAS, se intentan ahora (con freno de 2 h).
        // Nunca interrumpe la bajada: si algo falla, el paquete queda en
        // la bandeja y se reintenta en el próximo ciclo.
        // A7: antes de vaciar, se re-encolan las decisiones aprobadas o
        // rechazadas que no tienen paquete en la bandeja.
        try { retryUnqueuedDecisions(app) } catch (_: Exception) { }
        // 2026-12-27: correcciones, permisos y NP que no se pudieron
        // encolar se reintentan en cada ciclo; no se pierden.
        try { retryPendingReverseEvents(app) } catch (_: Exception) { }
        try { flushAdminOutbox(app) } catch (_: Exception) { }
        // M15 (auditoría 2026-12-07, M26 del lado SeneAdmin): el
        // receptor pedía una sola tanda de 100 y no paginaba: con más
        // de 100 eventos pendientes, cada ciclo (push o worker 15 min)
        // bajaba solo 100. Mismo bucle con cursor after_seq que el
        // lado VENTAS (M26): se repite mientras el servidor diga
        // has_more, hasta 20 páginas por ciclo, y cada página se
        // aplica y se confirma con su propio batch. Sin avance del
        // cursor, se para para no repetir lo mismo para siempre.
        val allOk = mutableListOf<String>()
        val allErrors = mutableListOf<String>()
        val allSkipped = mutableListOf<String>()
        var totalApplied = 0
        var ackSent = true
        var lastBatch: String? = null
        var firstError: String? = null
        var pages = 0
        var afterSeq: Long? = null
        var fetchFailed: String? = null
        var parseFailed: String? = null
        var anyPackage = false
        // M1: líneas [EC] inválidas/sin interpretar: se cuentan y se
        // reportan; nunca se confirman ni se borran en silencio.
        var invalidLines = 0
        for (page in 0 until 20) {
            val pending = SeneSyncApi.fetchPending(app, installation, SYNC_LIMIT, afterSeq)
            if (!pending.ok) {
                fetchFailed = pending.error ?: "No se pudo contactar al servidor."
                break
            }
            val packageText = pending.packageText
            if (packageText.isNullOrBlank()) break
            anyPackage = true
            pages++
            val parsed = SeneSyncProtocol.parsePackage(packageText.toString())
            val pkg = parsed.pkg
            if (pkg == null) {
                parseFailed = "El paquete recibido no se pudo interpretar: " +
                    (parsed.error ?: "formato inválido") +
                    ". Queda pendiente en el servidor."
                break
            }
            // B2: el paquete debe ser de ESTA instalación. Si trae
            // otro INST, no se aplica ni se confirma nada: queda
            // pendiente en el servidor y se reporta.
            if (!SeneSyncProtocol.installationMatches(pkg.installationId, installation)) {
                parseFailed = "Llegó un paquete de otra instalación y no se aplicó. " +
                    "Queda pendiente en el servidor."
                break
            }
            lastBatch = pkg.batch
            invalidLines += pkg.unparseableLines.size
            val outcome = SeneSyncApplier.apply(
                pkg, SeneSyncAndroidBackend(app), SeneSyncStore.appliedIds(app),
                // Avisos al dueño (orden del dueño 2026-12-03): solo por
                // eventos NUEVOS (el aplicador solo llama aquí después de
                // guardar y marcar por primera vez). Un aviso que falla no
                // rompe el sync: SeneNotifier nunca lanza excepciones.
                onNewEvent = { event ->
                    try { SeneNotifier.notifyForEvent(app, event) } catch (_: Exception) { }
                }
            )
            // Texto ACK del protocolo (se envía como JSON al servidor y queda en
            // el registro local del sync para depuración).
            @Suppress("UNUSED_VARIABLE")
            val ackText = SeneSyncProtocol.buildAckText(pkg.batch, outcome.ok, outcome.errors)
            val ack = SeneSyncApi.sendAck(app, installation, pkg.batch, outcome.ok, outcome.errors)
            // F-19: el servidor confirmó el ACK: esos eventos quedan 'acked' y
            // nunca se reenvían, así que sus ids y marcas de stock se pueden
            // olvidar. Si el ACK no llegó, no se olvida nada: el servidor puede
            // reenviarlos y las marcas siguen protegiendo contra el doble
            // aplicado. Las marcas de nómina no se tocan (cruce exacto F-18).
            if (ack.ok) {
                SeneSyncStore.forgetAckedEvents(app, outcome.ok)
            } else {
                ackSent = false
            }
            allOk.addAll(outcome.ok)
            allErrors.addAll(outcome.errors)
            allSkipped.addAll(outcome.skipped)
            totalApplied += outcome.ok.size - outcome.skipped.size
            if (firstError == null) firstError = outcome.firstError
            // Sin más páginas, se acabó el barrido de este ciclo.
            if (!pending.hasMore) break
            val next = pending.nextAfterSeq ?: break
            // Sin avance del cursor: no repetir lo mismo para siempre.
            if (next == afterSeq) break
            afterSeq = next
        }
        if (fetchFailed != null && !anyPackage) {
            return SyncResult(
                success = false, batch = null,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = false,
                message = fetchFailed
            )
        }
        if (!anyPackage) {
            // Sin pendientes: el ciclo fue exitoso, pero NO llegó nada nuevo,
            // así que la hora de "Última sincronización" NO se mueve (el
            // tablero no debe parecer actualizado cuando no llegó nada).
            return SyncResult(
                success = true, batch = lastBatch,
                okIds = emptyList(), errorIds = emptyList(),
                applied = 0, skipped = 0, ackSent = true,
                message = "Sin pendientes."
            )
        }
        if (parseFailed != null) {
            return SyncResult(
                success = allOk.isNotEmpty(), batch = lastBatch,
                okIds = allOk, errorIds = allErrors,
                applied = totalApplied, skipped = allSkipped.size, ackSent = ackSent,
                message = parseFailed
            )
        }
        // La hora se actualiza solo si llegó al menos un evento NUEVO: si
        // todos los eventos fallaron o ya estaban guardados, nada nuevo
        // llegó y la línea del tablero no debe decir que se sincronizó.
        val somethingSaved = allOk.isNotEmpty()
        val somethingNew = totalApplied > 0
        if (somethingNew) {
            SeneSyncStore.recordSuccess(
                app, System.currentTimeMillis(), lastBatch ?: "",
                allOk.size, allErrors.size + invalidLines,
                firstError ?: if (invalidLines > 0)
                    "$invalidLines evento(s) inválido(s) no se pudieron leer." else null
            )
        } else if (allErrors.isNotEmpty() || invalidLines > 0) {
            // Nada nuevo se guardó, pero algo llegó con error: el tablero
            // debe avisar (auditoría, hallazgo 6). La hora de "Última
            // sincronización" no se mueve: nada nuevo llegó.
            SeneSyncStore.recordLastResult(
                app, lastBatch ?: "", allOk.size, allErrors.size + invalidLines,
                firstError ?: if (invalidLines > 0)
                    "$invalidLines evento(s) inválido(s) no se pudieron leer." else null
            )
        }
        val invalidNote = if (invalidLines > 0)
            " $invalidLines evento(s) inválido(s) no se pudieron leer y quedan pendientes." else ""
        val message = when {
            allErrors.isEmpty() && invalidLines == 0 ->
                "Sincronizado: ${allOk.size} evento(s) guardado(s)" +
                    (if (allSkipped.isNotEmpty()) " (${allSkipped.size} ya estaban guardados)" else "") +
                    (if (pages > 1) " en $pages páginas" else "") +
                    (if (!ackSent) " · el ACK no llegó al servidor, se reintentará" else "") + "."
            allOk.isEmpty() ->
                "No se pudo guardar ningún evento del paquete (${allErrors.size} con error). " +
                    "Quedan pendientes en el servidor." + invalidNote
            else ->
                "Sincronizado parcialmente: ${allOk.size} guardado(s), " +
                    "${allErrors.size} con error (quedan pendientes)." + invalidNote
        }
        return SyncResult(
            success = somethingSaved,
            batch = lastBatch,
            okIds = allOk,
            errorIds = allErrors,
            applied = totalApplied,
            skipped = allSkipped.size,
            ackSent = ackSent,
            message = message
        )
    }

    // ---- Camino inverso SeneAdmin -> SENE VENTAS (cambio 6, 2026-12-01) ----

    /**
     * Guarda el perfil actualizado en la bandeja de salida para mandarlo a
     * SENE VENTAS (paquete [SYNC] con un evento TR). Si se pasó un PIN nuevo
     * ([newPin], en claro solo dentro del teléfono), viaja como par
     * sal+hash de VENTAS (PSL/PPH); si es null o vacío, no se mandan esos
     * campos y VENTAS conserva su PIN. False si no hay vínculo (no hay a
     * dónde mandarlo) o no se pudo guardar el paquete. No llama al
     * servidor: el envío lo hace [flushAdminOutbox].
     */
    fun queueProfileUpdate(
        context: Context,
        profile: OwnerPayrollStore.Profile,
        schedule: AttendanceCore.Schedule?,
        newPin: String? = null
    ): Boolean {
        val app = context.applicationContext
        val installation = installationId(app) ?: return false
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val pinPair = if (!newPin.isNullOrBlank()) AdminProfileSync.ventasPinSaltAndHash(newPin) else null
            val timeOff = currentTimeOffFields(app, profile.id)
            val version = SeneSyncStore.nextProfileVersion(app, profile.id)
            val line = AdminProfileSync.profileEventLine(
                eventId = eventId, tsMillis = now,
                employeeId = profile.id, name = profile.name, phone = profile.phone,
                salaryCents = profile.weeklySalaryCents, payDayName = profile.payDay,
                dailyHours = profile.hours, workDaysRaw = profile.workDays,
                createdAtRaw = profile.createdAt, position = profile.puesto,
                entryHour = schedule?.entryHour, exitHour = schedule?.exitHour,
                toleranceMin = schedule?.toleranceMin,
                pinSalt = pinPair?.first, pinHash = pinPair?.second,
                vacationPeriods = timeOff.vac, permissionPeriods = timeOff.per,
                vacationPaidPeriods = timeOff.vacPaid, permissionPaidPeriods = timeOff.perPaid,
                active = profile.active, version = version
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            ) ?: return false
            SeneSyncStore.enqueueAdminPackage(app, pkg)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Listas VAC/PER y VAG/PEG actuales de un trabajador (para el
     * TR): se leen sus días guardados con excepción PERMISO o
     * VACACIONES. VAC/PER llevan todo lo aprobado; VAG/PEG solo lo
     * que va con goce de sueldo. Solo periodos vigentes o futuros;
     * "-" si no hay de ese tipo.
     */
    fun currentTimeOffFields(context: Context, employeeId: String, includeDate: String? = null): AdminProfileSync.TimeOffLists {
        val app = context.applicationContext
        return try {
            val days = AttendanceStore.loadDays(app, employeeId)
                .filter { it.value.exception == AttendanceCore.EXCEPTION_PERMISO ||
                    it.value.exception == AttendanceCore.EXCEPTION_VACACIONES }
            val typeMap = days.mapValues { it.value.exception }
            val all = AdminProfileSync.timeOffFields(typeMap, AttendanceStore.today(), includeDate)
            val paid = AdminProfileSync.timeOffPaidFields(days, AttendanceStore.today(), includeDate)
            AdminProfileSync.TimeOffLists(all.first, all.second, paid.first, paid.second)
        } catch (_: Exception) {
            AdminProfileSync.TimeOffLists("-", "-", "-", "-")
        }
    }

    /**
     * Guarda un cambio de vacaciones/permisos en la bandeja de salida
     * para mandarlo a SENE VENTAS (paquete [SYNC] con un evento TR que
     * solo lleva EMP + VAC/PER: la lista completa aprobada). Se llama
     * al aprobar y al quitar una excepción. VENTAS conserva todo lo
     * demás del perfil. False si no hay vínculo o no se pudo guardar
     * el paquete. No llama al servidor: el envío lo hace
     * [flushAdminOutbox].
     */
    fun queueTimeOffUpdate(context: Context, employeeId: String, includeDate: String? = null): Boolean {
        val app = context.applicationContext
        if (employeeId.isBlank()) return false
        val pendingJson = JSONObject().put("employeeId", employeeId)
            .put("includeDate", includeDate.orEmpty()).toString()
        val installation = installationId(app)
        if (installation == null) {
            // 2026-12-27: queda pendiente visible y se reintenta.
            SeneSyncStore.addPendingTimeOffUpdate(app, pendingJson)
            return false
        }
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            // includeDate: permiso/goce de día pasado viaja igual.
            val timeOff = currentTimeOffFields(app, employeeId, includeDate)
            val version = SeneSyncStore.nextProfileVersion(app, employeeId)
            val line = AdminProfileSync.timeOffEventLine(
                eventId = eventId, tsMillis = now,
                employeeId = employeeId,
                vacationPeriods = timeOff.vac, permissionPeriods = timeOff.per,
                vacationPaidPeriods = timeOff.vacPaid, permissionPaidPeriods = timeOff.perPaid,
                version = version
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            )
            val queued = pkg != null && SeneSyncStore.enqueueAdminPackage(app, pkg)
            if (queued) SeneSyncStore.removePendingTimeOffUpdate(app, pendingJson)
            else SeneSyncStore.addPendingTimeOffUpdate(app, pendingJson)
            queued
        } catch (_: Exception) {
            SeneSyncStore.addPendingTimeOffUpdate(app, pendingJson)
            false
        }
    }

    /**
     * M23: guarda la corrección de un turno para mandarla a VENTAS
     * (AE con COR=1, ver AdminProfileSync.shiftCorrectionEventLine).
     * Sin esto, el descuento por salida anticipada de VENTAS quedaba
     * viejo y los netos diferían. False si no hay vínculo.
     */
    fun queueShiftCorrection(
        context: Context,
        employeeId: String,
        date: String,
        shiftId: String,
        inTs: Long,
        outTs: Long,
        motive: String
    ): Boolean {
        val app = context.applicationContext
        if (employeeId.isBlank() || date.isBlank()) return false
        val pendingJson = JSONObject().put("employeeId", employeeId).put("date", date)
            .put("shiftId", shiftId).put("inTs", inTs).put("outTs", outTs)
            .put("motive", motive).toString()
        val installation = installationId(app)
        if (installation == null) {
            // 2026-12-27: la corrección queda pendiente visible.
            SeneSyncStore.addPendingShiftCorrection(app, pendingJson)
            return false
        }
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val line = AdminProfileSync.shiftCorrectionEventLine(
                eventId = eventId, tsMillis = now, employeeId = employeeId,
                date = date, shiftId = shiftId, inTs = inTs, outTs = outTs,
                motive = motive
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            )
            val queued = pkg != null && SeneSyncStore.enqueueAdminPackage(app, pkg)
            if (queued) SeneSyncStore.removePendingShiftCorrection(app, pendingJson)
            else SeneSyncStore.addPendingShiftCorrection(app, pendingJson)
            queued
        } catch (_: Exception) {
            SeneSyncStore.addPendingShiftCorrection(app, pendingJson)
            false
        }
    }

    /**
     * B11: guarda el aviso de que se quitó un permiso/vacación de un
     * día concreto (TR con QPER/QVAC), también si ese día ya pasó:
     * la lista VAC/PER ya no lo incluye y sin este aviso VENTAS lo
     * conservaba y los netos diferían.
     */
    fun queueTimeOffRemoval(
        context: Context,
        employeeId: String,
        date: String,
        isVacation: Boolean
    ): Boolean {
        val app = context.applicationContext
        val installation = installationId(app) ?: return false
        if (employeeId.isBlank() || date.isBlank()) return false
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val version = SeneSyncStore.nextProfileVersion(app, employeeId)
            val line = AdminProfileSync.timeOffRemovalEventLine(
                eventId = eventId, tsMillis = now, employeeId = employeeId,
                date = date, isVacation = isVacation, version = version
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            ) ?: return false
            SeneSyncStore.enqueueAdminPackage(app, pkg)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Guarda la decisión de un préstamo en la bandeja de salida para
     * avisar a SENE VENTAS (orden del dueño 2026-12-02 00:37 CST).
     * Viaja como un PR con R=S/R=N (ver AdminProfileSync
     * .loanDecisionEventLine): el mismo canal inverso del cambio 6,
     * sin tipo de evento nuevo. False si no hay vínculo, si la
     * solicitud no trae D (sin D, VENTAS rechaza la decisión) o si no
     * se pudo guardar el paquete. No llama al servidor: el envío lo
     * hace [flushAdminOutbox] (al decidir se fuerza el envío; si no,
     * sale en el próximo ciclo de sync).
     */
    fun queueLoanDecision(
        context: Context,
        request: OwnerPayrollStore.Request,
        approved: Boolean,
        reason: String? = null
    ): Boolean {
        val app = context.applicationContext
        val installation = installationId(app) ?: return false
        if (request.id.isBlank() || request.profileId.isBlank()) return false
        // D es obligatorio para VENTAS (busca el préstamo por D): sin él
        // la decisión cae en ERROR y se pierde. No se manda nada incompleto.
        if (request.docId.isBlank()) return false
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val line = AdminProfileSync.loanDecisionEventLine(
                eventId = eventId, tsMillis = now,
                employeeId = request.profileId, docId = request.docId,
                approved = approved, reason = reason
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            ) ?: return false
            if (!SeneSyncStore.enqueueAdminPackage(app, pkg)) return false
            // A7/M22: se anota que esta decisión está encolada pero sin
            // subir: mientras siga así, VENTAS no la recibió.
            SeneSyncStore.noteAdminPackageRequests(app, pkg, listOf(request.id))
            SeneSyncStore.markDecisionsAwaitingUpload(app, listOf(request.id))
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Guarda la decisión de un consumo en la bandeja de salida para
     * avisar a SENE VENTAS (orden del dueño 2026-12-02 11:09 CST,
     * igual que el préstamo). Viaja como un CO con R=S/R=N (ver
     * AdminProfileSync.consumptionDecisionEventLine): el mismo canal
     * inverso del cambio 6, sin tipo de evento nuevo. CO ya está en
     * SYNC_EVENT_TYPES del servidor, así que no hace falta tocarlo.
     * False si no hay vínculo, si la solicitud no trae D (sin D,
     * VENTAS rechaza la decisión) o si no se pudo guardar el paquete.
     * No llama al servidor: el envío lo hace [flushAdminOutbox] (al
     * decidir se fuerza el envío; si no, sale en el próximo ciclo).
     */
    fun queueConsumptionDecision(
        context: Context,
        request: OwnerPayrollStore.Request,
        approved: Boolean,
        reason: String? = null
    ): Boolean {
        val app = context.applicationContext
        val installation = installationId(app) ?: return false
        if (request.id.isBlank() || request.profileId.isBlank()) return false
        // D es obligatorio para VENTAS (busca el consumo por D): sin él
        // la decisión cae en ERROR y se pierde. No se manda nada incompleto.
        if (request.docId.isBlank()) return false
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val line = AdminProfileSync.consumptionDecisionEventLine(
                eventId = eventId, tsMillis = now,
                employeeId = request.profileId, docId = request.docId,
                approved = approved, reason = reason
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            ) ?: return false
            if (!SeneSyncStore.enqueueAdminPackage(app, pkg)) return false
            // A7/M22: se anota que esta decisión está encolada pero sin
            // subir: mientras siga así, VENTAS no la recibió.
            SeneSyncStore.noteAdminPackageRequests(app, pkg, listOf(request.id))
            SeneSyncStore.markDecisionsAwaitingUpload(app, listOf(request.id))
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Guarda el pago de una nómina en la bandeja de salida para avisar
     * a SENE VENTAS (M14, auditoría 2026-12-06): el aviso de pago solo
     * viajaba VENTAS → SeneAdmin, así que si el dueño pagaba en
     * SeneAdmin, VENTAS seguía mostrando "NÓMINA PENDIENTE DE PAGO"
     * para esa semana. Viaja como un NP con EMP, PER y NET, la misma
     * forma que usa VENTAS cuando paga (SeneSync.emitPayroll). El lado
     * VENTAS aplica el NP inverso y limpia su pendiente. False si no
     * hay vínculo o no se pudo guardar el paquete. No llama al
     * servidor: el envío lo hace [flushAdminOutbox].
     */
    fun queuePayrollPayment(
        context: Context,
        employeeId: String,
        period: String,
        netCents: Long
    ): Boolean {
        val app = context.applicationContext
        val installation = installationId(app) ?: return false
        if (employeeId.isBlank() || period.isBlank() || netCents < 0L) return false
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val line = AdminProfileSync.payrollPaymentEventLine(
                eventId = eventId, tsMillis = now,
                employeeId = employeeId, period = period, netCents = netCents
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            ) ?: return false
            val queued = SeneSyncStore.enqueueAdminPackage(app, pkg)
            // NP lleva el NET conciliado; se marca para no re-encolarlo
            // en cada sync y para reintentarlo si no se pudo encolar.
            if (queued) SeneSyncStore.markPayrollNpQueued(app, employeeId, period)
            queued
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 2026-12-27: reintenta lo inverso que no se pudo encolar:
     * correcciones de turno, avisos de permiso/vacación y NP de
     * nóminas ya pagadas aquí. Cada uno sale de su lista pendiente
     * solo cuando el paquete quedó en la bandeja.
     */
    fun retryPendingReverseEvents(context: Context) {
        val app = context.applicationContext
        if (installationId(app) == null) return
        for (raw in SeneSyncStore.pendingShiftCorrections(app)) {
            try {
                val o = JSONObject(raw)
                queueShiftCorrection(app, o.optString("employeeId"), o.optString("date"),
                    o.optString("shiftId"), o.optLong("inTs"), o.optLong("outTs"),
                    o.optString("motive"))
            } catch (_: Exception) { }
        }
        for (raw in SeneSyncStore.pendingTimeOffUpdates(app)) {
            try {
                val o = JSONObject(raw)
                queueTimeOffUpdate(app, o.optString("employeeId"),
                    o.optString("includeDate").takeIf { it.isNotBlank() })
            } catch (_: Exception) { }
        }
        try {
            for (profile in OwnerPayrollStore.profiles(app)) {
                for (payroll in OwnerPayrollStore.payrolls(app, profile.id)) {
                    if (payroll.status == "PAGADA" &&
                        !SeneSyncStore.payrollNpQueued(app, profile.id, payroll.period)) {
                        queuePayrollPayment(app, profile.id, payroll.period,
                            if (payroll.deliveredCents > 0L) payroll.deliveredCents else payroll.netCents)
                    }
                }
            }
        } catch (_: Exception) { }
    }

    /** Cuántos avisos inversos siguen pendientes de encolar. */
    fun pendingReverseCount(context: Context): Int {
        val app = context.applicationContext
        return try {
            SeneSyncStore.pendingShiftCorrections(app).size +
                SeneSyncStore.pendingTimeOffUpdates(app).size
        } catch (_: Exception) { 0 }
    }

    /**
     * A7: reintento real del encolado de decisiones. Una decisión
     * APROBADA o RECHAZADA sin paquete en la bandeja de salida (por
     * ejemplo, aprobada antes de este cambio, o con la cola perdida)
     * se vuelve a encolar: VENTAS aplica la misma decisión sin
     * duplicarla (idempotente por D). Las decisiones ya entregadas al
     * servidor no se re-encolan. Se llama en cada ciclo de sync,
     * antes de vaciar la bandeja.
     */
    fun retryUnqueuedDecisions(context: Context) {
        val app = context.applicationContext
        if (installationId(app) == null) return
        val outbox = try { SeneSyncStore.readAdminOutbox(app) } catch (_: Exception) { return }
        val awaiting = try { SeneSyncStore.decisionsAwaitingUpload(app) } catch (_: Exception) { emptySet() }
        val delivered = try { SeneSyncStore.decisionsDelivered(app) } catch (_: Exception) { emptySet() }
        val requests = try { OwnerPayrollStore.requests(app) } catch (_: Exception) { return }
        for (request in requests) {
            if (request.status != "APPROVED" && request.status != "REJECTED") continue
            if (request.docId.isBlank()) continue
            if (request.id in delivered) continue
            // Ya hay un paquete con esta decisión en la bandeja: solo
            // se repara la marca de "sin subir".
            if (outbox.any { pkg -> pkg.contains("D=" + request.docId) }) {
                try { SeneSyncStore.markDecisionsAwaitingUpload(app, listOf(request.id)) } catch (_: Exception) { }
                continue
            }
            // L13 (auditoría 2026-12-07): una marca "awaiting" huérfana
            // (la decisión está "sin subir" pero ya no hay paquete con
            // ella en la bandeja: el apunte del paquete se perdió al
            // subir) no debe saltarse para siempre: se quita la marca y
            // la decisión se vuelve a encolar abajo. VENTAS la aplica
            // sin duplicarla (idempotente por D). Si el paquete sí
            // sigue en la bandeja, el chequeo de arriba ya hizo
            // "continue" y no se llega aquí.
            if (request.id in awaiting) {
                try { SeneSyncStore.clearDecisionsAwaitingUpload(app, listOf(request.id)) } catch (_: Exception) { }
            }
            try {
                if (request.type == "PRESTAMO") queueLoanDecision(app, request, request.status == "APPROVED", request.rejectionReason)
                else if (request.type == "CONSUMO") queueConsumptionDecision(app, request, request.status == "APPROVED", request.rejectionReason)
            } catch (_: Exception) {
            }
            // Si no se pudo encolar, queda para el próximo ciclo.
        }
    }

    /**
     * Guarda la baja de un trabajador en la bandeja de salida para
     * mandarla a SENE VENTAS (paquete [SYNC] con un evento BT que solo
     * lleva EMP, el id del trabajador). Se llama después de borrar el
     * perfil en local, desde MODIFICAR PERFIL y desde ADMINISTRAR
     * TRABAJADORES. VENTAS desactiva el perfil al recibirlo. False si
     * no hay vínculo o no se pudo guardar el paquete. No llama al
     * servidor: el envío lo hace [flushAdminOutbox].
     */
    fun queueWorkerDelete(context: Context, employeeId: String): Boolean {
        val app = context.applicationContext
        val installation = installationId(app) ?: return false
        if (employeeId.isBlank()) return false
        return try {
            val now = System.currentTimeMillis()
            val eventId = AdminProfileSync.newEventId(now, SeneSyncStore.nextAdminEventSeq(app))
            val line = AdminProfileSync.workerDeleteEventLine(
                eventId = eventId, tsMillis = now, employeeId = employeeId
            )
            val pkg = AdminProfileSync.buildPackage(
                listOf(line), SeneSyncStore.nextAdminBatch(app), installation
            ) ?: return false
            SeneSyncStore.enqueueAdminPackage(app, pkg)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Intenta mandar los paquetes de la bandeja de salida a SENE VENTAS.
     * Solo si hay paquetes pendientes y con freno de 2 h entre intentos
     * (ahorro: no se le insiste al servidor a cada rato). Con force=true
     * (al guardar el perfil) se intenta aunque no hayan pasado las 2 h.
     * Nunca lanza excepciones.
     */
    fun flushAdminOutbox(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        val installation = installationId(app) ?: return
        val packages = try { SeneSyncStore.readAdminOutbox(app) } catch (_: Exception) { return }
        if (packages.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!force && now - SeneSyncStore.lastAdminUploadAttempt(app) < 2L * 60L * 60L * 1000L) return
        SeneSyncStore.recordAdminUploadAttempt(app, now)
        for (pkg in packages) {
            val result = try { SeneSyncApi.uploadAdminPackage(app, installation, pkg) } catch (_: Exception) { SeneSyncApi.UploadResult(false) }
            // M22 (auditoría 2026-12-07, B21): el servidor responde
            // ok:true aunque algún evento fuera conflicto y no se
            // guardara. Borrar el paquete solo porque "sent" era
            // true perdía esa decisión/perfil en silencio. Solo se
            // borra y se marca entregado si TODO el paquete quedó
            // guardado o ya lo estaba (stored + duplicates ==
            // received) y sin conflictos; si no, el paquete queda en
            // la bandeja para reintentarlo y la decisión sigue "sin
            // subir". Los duplicados con el mismo contenido cuentan
            // como guardados: un reenvío no deja el paquete atorado.
            // M1: solo se borra si TODOS los eventos del paquete
            // quedaron guardados (o ya estaban) y el servidor no
            // reportó conflictos ni inválidos. Si un evento fue
            // inválido, el paquete queda en la bandeja y se reporta
            // en el tablero: una decisión no se pierde en silencio.
            val expected = SeneSyncProtocol.packageEventCount(pkg)
            if (result.sent && SeneSyncProtocol.uploadFullyStored(
                    expected, result.stored, result.duplicates,
                    result.conflicts, result.invalid
                )
            ) {
                // El paquete subió: sus decisiones quedan marcadas como
                // subidas (para no re-encolarlas). M18: el bloqueo de
                // nómina/reserva NO se levanta aquí; solo cuando VENTAS
                // confirme la entrega (PR/CO con ENT=1).
                try {
                    val reqs = SeneSyncStore.takeAdminPackageRequests(app, pkg)
                    SeneSyncStore.markDecisionsDelivered(app, reqs)
                    // Un rechazo no entrega dinero: al subir, su marca
                    // se limpia (no espera ENT). La autorización sí
                    // espera la confirmación de entrega (M18).
                    val rejected = OwnerPayrollStore.requests(app)
                        .filter { it.id in reqs && it.status == "REJECTED" }
                        .map { it.id }
                    SeneSyncStore.clearDecisionsAwaitingUpload(app, rejected)
                } catch (_: Exception) { }
                try { SeneSyncStore.removeAdminPackage(app, pkg) } catch (_: Exception) { }
            } else if (result.sent && (result.invalid.isNotEmpty() || result.conflicts.isNotEmpty())) {
                try {
                    SeneSyncStore.recordLastResult(
                        app, "", result.stored,
                        result.invalid.size + result.conflicts.size,
                        "Un aviso a SENE VENTAS no se pudo guardar completo " +
                            "(${result.invalid.size} inválido(s), ${result.conflicts.size} conflicto(s)). " +
                            "Queda pendiente y se reintentará."
                    )
                } catch (_: Exception) { }
            }
        }
    }
}
