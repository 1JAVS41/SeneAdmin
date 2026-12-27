package com.sene.admin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Motor local cifrado para inventario recibido del servidor y consumos autorizados. */
object InventorySyncEngine {
    private fun latestReportInventory(c: Context): SharedInventoryManager.Snapshot? =
        SeneAdminStore.reports(c)
            .sortedWith(compareByDescending<SeneReport> { it.date }.thenByDescending { it.time }.thenByDescending { it.number })
            .firstNotNullOfOrNull { SharedInventoryManager.inventoryFromReport(it) }

    @Synchronized fun applyEvent(c: Context, event: JSONObject): Boolean {
        val id = event.optString("e")
        val scope = event.optString("g")
        val stamp = event.optLong("i", 0L)
        val rows = event.optJSONArray("p") ?: JSONArray()
        if (id.isBlank() || event.optString("t") != SeneWireProtocol.INVENTORY_SYNC ||
            scope !in setOf("M", "S") || stamp <= 0L) return false
        val prefs = c.getSharedPreferences("sene_admin_shared_inventory", Context.MODE_PRIVATE)
        val done = prefs.getStringSet("wire_inventory_events", emptySet()).orEmpty().toMutableSet()
        if (id in done) return true
        val last = prefs.getLong("wire_inventory_stamp_$scope", 0L)
        // El orden autoritativo es la secuencia del servidor, no el reloj del teléfono.
        // No descartar un delta válido porque el reloj del dispositivo retrocedió.
        val category = if (scope == "M") "INVENTARIO_MAESTRO" else "INVENTARIO_SENE"
        // Los deltas solo se aplican sobre una base local ya recibida.
        // No se solicita ni se lee una clave manual o una carpeta compartida.
        val fullSnapshot = event.optBoolean("f", false)
        val base = if (fullSnapshot) null else InventoryLocalStore.snapshot(c, category)
            ?: (if (scope == "S") latestReportInventory(c) else null)
        // El primer evento de cada categoría lleva una fotografía completa; los siguientes son deltas compactos.
        if (!fullSnapshot && base == null) return false
        val items = if (fullSnapshot) mutableListOf() else base!!.items.toMutableList()
        // Foto de producto (2026-12-27): una foto completa del servidor
        // no debe borrar las fotos ya guardadas si sus renglones no las
        // traen; se conservan por codigo. Si un renglon trae FOTO/foto
        // se aplica (valida reemplaza, "-" quita, invalida se ignora).
        val previousPhotos = (InventoryLocalStore.snapshot(c, category)?.items ?: emptyList())
            .associate { it.code.lowercase(Locale.ROOT) to it.photoBase64 }
        var acceptedRows = 0
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val code = row.optString("c")
            val stock = row.optInt("s", -1)
            if (code.isBlank() || stock < 0) continue
            acceptedRows++
            val index = items.indexOfFirst { it.code.equals(code, true) }
            val rawFoto = when {
                row.has("FOTO") -> row.optString("FOTO")
                row.has("foto") -> row.optString("foto")
                else -> null
            }
            if (index >= 0) {
                val old = items[index]
                items[index] = old.copy(stock = stock,
                    name = if (row.has("n")) row.optString("n") else old.name,
                    price = if (row.has("a")) row.optLong("a", 0L).toDouble() / 100.0 else old.price,
                    aisle = if (row.has("l")) row.optString("l") else old.aisle,
                    shelf = if (row.has("h")) row.optString("h") else old.shelf,
                    photoBase64 = ProductPhoto.resolve(rawFoto, old.photoBase64))
            } else items.add(SharedInventoryManager.Item(code, row.optString("n"),
                row.optLong("a", 0L).toDouble() / 100.0, stock, row.optString("l"), row.optString("h"),
                ProductPhoto.resolve(rawFoto,
                    previousPhotos[code.lowercase(Locale.ROOT)].orEmpty())))
        }
        // Un snapshot completo vacío también es una fotografía válida del inventario.
        // Los deltas sin filas válidas nunca se confirman.
        if ((!fullSnapshot && acceptedRows == 0) || (items.isEmpty() && !fullSnapshot)) return false
        val updated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(stamp))
        val snapshot = SharedInventoryManager.Snapshot(category, "SERVER-SENE-" + id, updated, items, false)
        if (!InventoryLocalStore.save(c, snapshot)) return false
        done.add(id)
        return prefs.edit().putStringSet("wire_inventory_events", done.toList().takeLast(500).toSet())
            .putLong("wire_inventory_stamp_$scope", maxOf(last, stamp)).commit()
    }

    @Synchronized fun applyConsumption(c: Context, request: OwnerPayrollStore.Request): Boolean {
        if (request.type != "CONSUMO") return true
        val prefs = c.getSharedPreferences("sene_admin_approved_inventory_moves", Context.MODE_PRIVATE)
        if (prefs.getBoolean(request.id, false)) return true
        // M23 (auditoría 2026-12-06): la autorización de un consumo
        // NO se bloquea porque la copia local del inventario esté
        // desactualizada o sin el producto: el producto ya salió del
        // inventario de VENTAS cuando se pidió el consumo, así que la
        // copia de SeneAdmin va por detrás por definición. Si no hay
        // foto local, si no se conoce el producto o si el stock local
        // no alcanza, se marca el movimiento como hecho SIN bajar nada
        // (marca ":sin_bajar": el sync traerá el stock real) y la
        // autorización sigue. Solo un error al guardar la copia local
        // bloquea.
        if (request.productCode.isBlank() || request.quantity <= 0) {
            return prefs.edit().putBoolean(request.id, true)
                .putBoolean(request.id + ":sin_bajar", true).commit()
        }
        val current = InventoryLocalStore.snapshot(c, "INVENTARIO_MAESTRO")
            ?: InventoryLocalStore.snapshot(c, "INVENTARIO_SENE")
            ?: latestReportInventory(c)
        if (current == null) {
            return prefs.edit().putBoolean(request.id, true)
                .putBoolean(request.id + ":sin_bajar", true).commit()
        }
        val index = current.items.indexOfFirst { it.code.equals(request.productCode, true) }
        if (index < 0) {
            return prefs.edit().putBoolean(request.id, true)
                .putBoolean(request.id + ":sin_bajar", true).commit()
        }
        val product = current.items[index]
        if (product.stock < request.quantity) {
            return prefs.edit().putBoolean(request.id, true)
                .putBoolean(request.id + ":sin_bajar", true).commit()
        }
        val items = current.items.toMutableList()
        items[index] = product.copy(stock = product.stock - request.quantity)
        // L12 (auditoría 2026-12-07): la copia decrementada se guarda en
        // la misma categoría de la foto de origen, no siempre como
        // INVENTARIO_MAESTRO (una foto SENE no debe pisar la MAESTRO).
        val next = current.copy(fileName = "CONSUMO-" + request.id,
            updated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()), items = items)
        if (!InventoryLocalStore.save(c, next)) return false
        return prefs.edit().putBoolean(request.id, true).commit()
    }

    /**
     * Devuelve al inventario local un consumo aprobado que se deshizo
     * (A7: la decisión no se pudo avisar a VENTAS y la solicitud
     * vuelve a PENDIENTE). Solo se devuelve lo que de verdad se bajó:
     * si el movimiento se marcó ":sin_bajar" (M23: sin foto o sin
     * stock local), no hay nada que devolver y solo se quitan las
     * marcas. Idempotente.
     */
    @Synchronized fun undoConsumption(c: Context, request: OwnerPayrollStore.Request): Boolean {
        if (request.type != "CONSUMO") return true
        if (request.productCode.isBlank() || request.quantity <= 0) return true
        val prefs = c.getSharedPreferences("sene_admin_approved_inventory_moves", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(request.id, false)) return true
        if (prefs.getBoolean(request.id + ":sin_bajar", false)) {
            return prefs.edit().remove(request.id).remove(request.id + ":sin_bajar").commit()
        }
        val current = InventoryLocalStore.snapshot(c, "INVENTARIO_MAESTRO")
            ?: InventoryLocalStore.snapshot(c, "INVENTARIO_SENE")
            ?: latestReportInventory(c) ?: return false
        val index = current.items.indexOfFirst { it.code.equals(request.productCode, true) }
        if (index < 0) {
            // El producto ya no está en la copia local: no se puede
            // devolver, pero la marca se quita para no dejar el
            // movimiento como hecho.
            return prefs.edit().remove(request.id).remove(request.id + ":sin_bajar").commit()
        }
        val items = current.items.toMutableList()
        val product = items[index]
        items[index] = product.copy(stock = product.stock + request.quantity)
        // L12 (auditoría 2026-12-07): igual que al autorizar, la
        // devolución se guarda en la categoría de la foto de origen.
        val next = current.copy(fileName = "DEVOLVER-CONSUMO-" + request.id,
            updated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()), items = items)
        if (!InventoryLocalStore.save(c, next)) return false
        return prefs.edit().remove(request.id).remove(request.id + ":sin_bajar").commit()
    }
}
