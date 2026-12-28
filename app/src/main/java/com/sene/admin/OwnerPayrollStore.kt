package com.sene.admin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

object OwnerPayrollStore {
    data class Profile(val id:String,val name:String,val phone:String,val weeklySalaryCents:Long,val payDay:String,val workDays:String,val hours:Int,val createdAt:String="",val firstShiftAt:String="",val puesto:String="",val active:Boolean=true)
    data class Entry(val id:String,val profileId:String,val type:String,val date:String,val description:String,val amountCents:Long,val payrollId:String)
    data class Payroll(val id:String,val profileId:String,val period:String,val grossCents:Long,val absenceCents:Long,val earlyExitCents:Long,val loanCents:Long,val consumptionCents:Long,val netCents:Long,val status:String,val createdAt:String,val paidAt:String,val deliveredCents:Long,
        // A7: foto de la configuración con la que se calculó la semana
        // (sueldo/días/horas/día de pago). Al cerrar la semana queda
        // fija: cambiar el sueldo hoy ya no cambia una semana cerrada
        // sin pagar. 0/"" en nóminas viejas sin foto.
        val snapshotSalaryCents:Long=0L,val snapshotWorkDays:String="",val snapshotHours:Int=0,
        val snapshotPayDay:String="",val snapshotAt:String="")
    /**
     * Milisegundos trabajados de un turno. Solo un turno cerrado CON entrada
     * suma horas: una salida sin entrada (startedAt=0, la salida de un turno
     * que cruzó la medianoche quedó como turno huérfano) aporta 0. Antes su
     * closedAt — una marca de tiempo, no horas — se contaba como trabajado
     * y el neto salía en cientos de millones (2026-12-01: $179,610,012.00).
     * No se usa en importEarlyExit: ahí se calcula un faltante y el
     * huérfano se excluye de la suma y del conteo de turnos reales — si se
     * sumara, taparía la salida anticipada real del mismo día (F-25); si
     * él solo marcara el faltante, se descontaría la jornada completa por
     * horas que se trabajaron el día anterior (su status guardado es
     * EARLY_EXIT).
     */
    fun workedMillisOfShift(startedAt: Long, closedAt: Long): Long =
        if (startedAt > 0L && closedAt > startedAt) closedAt - startedAt else 0L
    private const val PREFS="sene_admin_payroll_v1"
    private const val PROFILES="profiles"
    private const val ENTRIES="entries"
    private const val PAYROLLS="payrolls"
    private fun prefs(c:Context)=c.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    private fun array(c:Context,key:String)=try{JSONArray(prefs(c).getString(key,"[]")?:"[]")}catch(_:Exception){JSONArray()}
    private fun saveArray(c:Context,key:String,a:JSONArray)=prefs(c).edit().putString(key,a.toString()).commit()

    fun profiles(c:Context):List<Profile>{
        val a=array(c,PROFILES);return (0 until a.length()).mapNotNull{i->try{val o=a.getJSONObject(i);Profile(o.getString("id"),o.getString("name"),o.optString("phone"),o.optLong("salary"),o.optString("payDay"),o.optString("workDays"),o.optInt("hours",0),o.optString("createdAt"),o.optString("firstShiftAt"),o.optString("puesto"),o.optBoolean("active",true))}catch(_:Exception){null}}
    }
    fun profile(c:Context,id:String)=profiles(c).firstOrNull{it.id==id}

    private const val DELETED_PROFILES="deleted_profile_ids"
    fun isDeletedProfile(c:Context,id:String):Boolean =
        id.isNotBlank() && prefs(c).getStringSet(DELETED_PROFILES, emptySet()).orEmpty().contains(id)

    private fun rememberDeletedProfile(c:Context,id:String):Boolean {
        val ids=prefs(c).getStringSet(DELETED_PROFILES, emptySet()).orEmpty().toMutableSet()
        ids.add(id)
        return prefs(c).edit().putStringSet(DELETED_PROFILES,ids).commit()
    }

    /** Elimina el perfil y sus datos locales de nómina y asistencia, sin tocar reportes importados. */
    fun deleteProfile(c:Context,id:String):Boolean {
        if(profile(c,id)==null)return false
        // Registrar la baja antes de borrar datos: los reportes históricos no podrán
        // volver a crear accidentalmente este perfil durante una importación posterior.
        if(!rememberDeletedProfile(c,id))return false
        val profileArray=JSONArray()
        profiles(c).filterNot{it.id==id}.forEach{profileArray.put(profileJson(it))}
        if(!saveArray(c,PROFILES,profileArray))return false
        val entryArray=JSONArray()
        val oldEntries=array(c,ENTRIES)
        (0 until oldEntries.length()).forEach{i->
            val item=oldEntries.optJSONObject(i)?:return@forEach
            if(item.optString("profileId")!=id)entryArray.put(item)
        }
        if(!saveArray(c,ENTRIES,entryArray))return false
        val payrollArray=JSONArray()
        val oldPayrolls=array(c,PAYROLLS)
        for(i in 0 until oldPayrolls.length()){
            val item=oldPayrolls.optJSONObject(i)?:continue
            if(item.optString("profileId")!=id)payrollArray.put(item)
        }
        if(!saveArray(c,PAYROLLS,payrollArray))return false
        val p=prefs(c)
        val attendance=try{JSONObject(p.getString("attendance_days","{}")?:"{}")}catch(_:Exception){JSONObject()}
        attendance.remove(id)
        val summaries=try{JSONObject(p.getString("attendance_summary","{}")?:"{}")}catch(_:Exception){JSONObject()}
        summaries.remove(id)
        return p.edit().putString("attendance_days",attendance.toString())
            .putString("attendance_summary",summaries.toString())
            .remove("profile_import_"+id).remove("attendance_import_"+id).commit()
    }
    /**
     * Día en número (1 domingo … 7 sábado, como lo manda SENE VENTAS) a
     * nombre; los nombres se dejan igual. La nómina solo entiende nombres:
     * con números, el día de pago nunca coincide y los días laborales no
     * cuentan (auditoría 2026-11-30, hallazgo 1).
     */
    fun normalizeDayName(raw: String): String = when (raw.trim().lowercase(Locale("es", "MX"))) {
        "1" -> "domingo"
        "2" -> "lunes"
        "3" -> "martes"
        "4" -> "miércoles"
        "5" -> "jueves"
        "6" -> "viernes"
        "7" -> "sábado"
        else -> raw.trim()
    }

    /** Días laborales en números a nombres, separados por coma. */
    fun normalizeWorkDays(raw: String): String =
        raw.split(Regex("[,;|]")).map { normalizeDayName(it) }
            .filter { it.isNotBlank() }.joinToString(",")

    fun upsertProfile(c:Context,p:Profile):Boolean{
        // Los días se guardan siempre por nombre, aunque lleguen en números
        // desde SENE VENTAS. Los perfiles que ya llegaron se corrigen solos
        // cuando SENE VENTAS los vuelve a mandar al abrir un turno.
        val normalized = p.copy(
            payDay = normalizeDayName(p.payDay),
            workDays = normalizeWorkDays(p.workDays)
        )
        val a=JSONArray();var replaced=false
        profiles(c).forEach{old->if(old.id==normalized.id){a.put(profileJson(normalized));replaced=true}else a.put(profileJson(old))}
        if(!replaced)a.put(profileJson(normalized))
        return saveArray(c,PROFILES,a)
    }
    private fun profileJson(p:Profile)=JSONObject().put("id",p.id).put("name",p.name).put("phone",p.phone).put("salary",p.weeklySalaryCents).put("payDay",p.payDay).put("workDays",p.workDays).put("hours",p.hours).put("createdAt",p.createdAt).put("firstShiftAt",p.firstShiftAt).put("puesto",p.puesto).put("active",p.active)

    private fun reportValue(lines:List<String>,vararg labels:String):String {
        val line=lines.firstOrNull { raw ->
            val value=raw.trim()
            labels.any { label -> value.startsWith("$label:",true) }
        } ?: return ""
        return line.substringAfter(":").trim()
    }

    private fun parseMoneyCents(raw:String):Long? {
        var value=raw.trim().replace("$","").replace(" ","").replace("\u00A0","")
        if(value.isBlank())return null
        val comma=value.lastIndexOf(',')
        val dot=value.lastIndexOf('.')
        value=when {
            comma>=0 && dot>=0 && comma>dot -> value.replace(".","").replace(',','.')
            comma>=0 && dot>=0 -> value.replace(",","")
            // Coma sin punto después y con más de 2 cifras detrás: se rechaza,
            // igual que moneyToCents y que VENTAS. "100,500" no es $100,500.
            comma>=0 -> if(value.length-comma-1 in 1..2)value.replace(',','.') else return null
            else -> value
        }
        // Más de 2 decimales o un monto negativo se rechazan: no se recortan
        // en silencio ni se guarda un valor inválido (F-16).
        val amount=value.toBigDecimalOrNull()?:return null
        if(amount.signum()<0||amount.scale()>2)return null
        return amount.movePointRight(2).toLong()
    }

    private fun isoDate(raw:String):String {
        val value=raw.trim()
        val patterns=listOf("yyyy-MM-dd","yyyy-MM-dd HH:mm:ss","dd/MM/yyyy","dd/MM/yyyy HH:mm","dd/MM/yyyy HH:mm:ss")
        for(pattern in patterns)try{
            val parsed=SimpleDateFormat(pattern,Locale("es","MX")).apply{isLenient=false}.parse(value)?:continue
            return SimpleDateFormat("yyyy-MM-dd",Locale.US).format(parsed)
        }catch(_:Exception){}
        // No convertir textos como "No disponible" en fechas aparentes.
        return ""
    }

    private fun payDayNumber(value:String):Int=when(value.trim().lowercase(Locale("es","MX"))){
        "domingo"->Calendar.SUNDAY
        "lunes"->Calendar.MONDAY
        "martes"->Calendar.TUESDAY
        "miércoles","miercoles"->Calendar.WEDNESDAY
        "jueves"->Calendar.THURSDAY
        "viernes"->Calendar.FRIDAY
        "sábado","sabado"->Calendar.SATURDAY
        else->Calendar.MONDAY
    }

    /** Importa el perfil y, en los reportes de cierre, la asistencia y las solicitudes de nómina. */
    fun importProfile(c:Context,r:SeneReport):Boolean {
        // El reporte se conserva en el historial general, pero jamás reactiva un
        // trabajador que el dueño dio de baja explícitamente.
        if(isDeletedProfile(c,r.workerId))return true
        val lines=r.body.replace("\r","").lines()
        val stamp=r.date+" "+r.time
        val stampKey="profile_import_"+r.workerId
        val last=prefs(c).getString(stampKey,null)
        if(last==null||stamp>last){
            val old=profile(c,r.workerId)
            val name=reportValue(lines,"TRABAJADOR","Trabajador").ifBlank{old?.name?:r.workerId}
            val phone=reportValue(lines,"TELÉFONO","TELEFONO","Número del trabajador").ifBlank{old?.phone.orEmpty()}
            val salary=parseMoneyCents(reportValue(lines,"SUELDO SEMANAL"))?:old?.weeklySalaryCents?:0L
            val payDay=reportValue(lines,"DÍA DE PAGO","DIA DE PAGO").ifBlank{old?.payDay.orEmpty()}
            val workDays=reportValue(lines,"DÍAS LABORALES","DIAS LABORALES").ifBlank{old?.workDays.orEmpty()}
            val hours=Regex("\\d+").find(reportValue(lines,"HORAS DE JORNADA"))?.value?.toIntOrNull()?.takeIf{it in 1..24}?:old?.hours?:0
            val createdAt=reportValue(lines,"FECHA Y HORA DE CREACIÓN DEL PERFIL","FECHA Y HORA DE CREACION DEL PERFIL").ifBlank{old?.createdAt.orEmpty()}
            val firstShiftAt=reportValue(lines,"FECHA Y HORA DEL PRIMER INICIO DE TURNO").ifBlank{old?.firstShiftAt.orEmpty()}
            if(!upsertProfile(c,Profile(r.workerId,name,phone,salary,payDay,workDays,hours,createdAt,firstShiftAt,old?.puesto.orEmpty())))return false
            if(!prefs(c).edit().putString(stampKey,stamp).commit())return false
        }
        return importDailyAttendance(c,r,lines) && importAttendance(c,r,lines,stamp) && importPayrollRequests(c,r,lines) && importEarlyExit(c,r,lines)
    }

    data class ShiftAttendance(val number:Int,val started:String,val closed:String,val status:String,val startedAt:Long,val closedAt:Long)
    private fun shiftArray(record:JSONObject):JSONArray {
        val stored=record.optJSONArray("shifts")
        if(stored!=null&&stored.length()>0)return JSONArray(stored.toString())
        val start=record.optLong("startedAt",0L).takeIf{it>0L}?:parseReportTimestamp(record.optString("started"))
        if(start<=0L)return JSONArray()
        val close=record.optLong("closedAt",0L).takeIf{it>0L}?:parseReportTimestamp(record.optString("closed"))
        return JSONArray().put(JSONObject().put("startedAt",start).put("closedAt",close)
            .put("started",record.optString("started")).put("closed",record.optString("closed"))
            .put("status",record.optString("status").ifBlank{if(close>0L)"WORKED" else "WORKING"})
            .put("reason",record.optString("closureReason")).put("source",record.optString("closureSource")))
    }
    private fun mergeShift(record:JSONObject,startedAt:Long,closedAt:Long,status:String,reason:String,source:String,expectedHours:Int=8):JSONObject {
        if(startedAt<=0L)return record
        // Los reportes imprimen segundos y el evento compacto puede traer milisegundos.
        // Normalizar evita guardar dos veces el mismo turno al recibir ambos canales.
        val stableStart=(startedAt/1000L)*1000L
        val stableClose=if(closedAt>0L)(closedAt/1000L)*1000L else 0L
        val shifts=shiftArray(record)
        var shift:JSONObject?=null
        for(i in 0 until shifts.length()){
            val item=shifts.optJSONObject(i)?:continue
            if(item.optLong("startedAt",0L)==stableStart){shift=item;break}
        }
        val target=shift?:JSONObject().put("startedAt",stableStart).also{shifts.put(it)}
        val close=maxOf(target.optLong("closedAt",0L),stableClose)
        target.put("startedAt",stableStart).put("started",SimpleDateFormat("HH:mm",Locale("es","MX")).format(Date(stableStart)))
        if(close>0L){
            target.put("closedAt",close).put("closed",SimpleDateFormat("HH:mm",Locale("es","MX")).format(Date(close)))
            if(reason.isNotBlank())target.put("reason",reason)
            if(source.isNotBlank())target.put("source",source)
            if(status.isNotBlank()&&status!="WORKING")target.put("status",status)
        }else target.put("closedAt",0L).put("closed","").put("status","WORKING")
        val ordered=(0 until shifts.length()).mapNotNull{shifts.optJSONObject(it)}.sortedBy{it.optLong("startedAt",0L)}
        val normalized=JSONArray()
        ordered.forEachIndexed{index,item->item.put("number",index+1);normalized.put(item)}
        record.put("shifts",normalized)
        val open=ordered.any{it.optLong("closedAt",0L)<=0L}
        val total=ordered.sumOf{workedMillisOfShift(it.optLong("startedAt",0L),it.optLong("closedAt",0L))}
        val latest=ordered.lastOrNull()
        val aggregate=when{
            open->"WORKING"
            total>=expectedHours.coerceAtLeast(1)*3600000L->"WORKED"
            ordered.any{it.optString("status")=="EARLY_EXIT"}->"EARLY_EXIT"
            latest?.optString("status")=="ADMIN_CLOSED"->"ADMIN_CLOSED"
            else->latest?.optString("status")?.ifBlank{"WORKED"}?:"WORKED"
        }
        record.put("status",aggregate).put("started",ordered.firstOrNull()?.optString("started").orEmpty())
            .put("closed",latest?.optString("closed").orEmpty())
            .put("startedAt",ordered.firstOrNull()?.optLong("startedAt",0L)?:0L)
            .put("closedAt",latest?.optLong("closedAt",0L)?:0L)
        return record
    }
    private fun importDailyAttendance(c:Context,r:SeneReport,lines:List<String>):Boolean {
        val type=r.type.uppercase(Locale.ROOT)
        val isClosing=type=="EARLY_EXIT"||type.contains("CIERRE")||type.contains("FIN_TURNO")||type.contains("CLOSE")
        val isStarting=type.contains("INICIO")||type.contains("PERIOD")||type.contains("START")
        if(!isClosing&&!isStarting)return true
        val entry=reportValue(lines,"HORA DE ENTRADA")
        val exit=reportValue(lines,"HORA DE SALIDA").ifBlank{if(isClosing)r.date+" "+r.time else ""}
        val startedAt=parseReportTimestamp(entry)
        val closedAt=parseReportTimestamp(exit)
        val day=isoDate(entry).takeIf{entry.isNotBlank()}?.takeIf{it.length==10}?:isoDate(r.date)
        if(day.isBlank()||startedAt<=0L)return true
        val closingType=reportValue(lines,"TIPO DE CIERRE").trim().uppercase(Locale.ROOT)
        val status=when{
            closingType=="EARLY_EXIT"||closingType=="EARLY EXIT"||type=="EARLY_EXIT"->"EARLY_EXIT"
            closingType=="ADMIN_FORCED"||closingType=="ADMINISTRATIVE"->"ADMIN_CLOSED"
            else->"WORKED"
        }
        val all=try{JSONObject(prefs(c).getString("attendance_days","{}")?:"{}")}catch(_:Exception){JSONObject()}
        val worker=all.optJSONObject(r.workerId)?:JSONObject()
        val record=worker.optJSONObject(day)?:JSONObject()
        mergeShift(record,startedAt,if(isClosing)closedAt else 0L,if(isClosing)status else "WORKING",
            reportValue(lines,"MOTIVO DE CIERRE"),"REPORT",profile(c,r.workerId)?.hours?:8)
        record.put("stamp",r.date+" "+r.time)
        worker.put(day,record);all.put(r.workerId,worker)
        return prefs(c).edit().putString("attendance_days",all.toString()).commit()
    }

    data class DayAttendance(val day:String,val date:String,val status:String,val started:String="",val closed:String="",val shifts:List<ShiftAttendance> = emptyList())
    fun weekAttendance(c:Context,p:Profile):List<DayAttendance> {
        val all=try{JSONObject(prefs(c).getString("attendance_days","{}")?:"{}")}catch(_:Exception){JSONObject()}
        val worker=all.optJSONObject(p.id)?:JSONObject()
        val createdDate=faltaStartDate(c,p);val today=Calendar.getInstance();val payDay=payDayNumber(p.payDay)
        val weekEnd=Calendar.getInstance().apply{val delta=(payDay-get(Calendar.DAY_OF_WEEK)+7)%7;add(Calendar.DAY_OF_YEAR,delta)}
        val weekStart=Calendar.getInstance().apply{timeInMillis=weekEnd.timeInMillis;add(Calendar.DAY_OF_YEAR,-6)}
        val scheduled=p.workDays.split(Regex("[,;|]")).map{it.trim().lowercase(Locale("es","MX"))
            .replace("á","a").replace("é","e").replace("í","i").replace("ó","o").replace("ú","u")}.filter{it.isNotBlank()}.toSet()
        return (0..6).map{index->
            val date=Calendar.getInstance().apply{timeInMillis=weekStart.timeInMillis;add(Calendar.DAY_OF_YEAR,index)}
            val dayName=when(date.get(Calendar.DAY_OF_WEEK)){Calendar.SUNDAY->"domingo";Calendar.MONDAY->"lunes";Calendar.TUESDAY->"martes"
                Calendar.WEDNESDAY->"miercoles";Calendar.THURSDAY->"jueves";Calendar.FRIDAY->"viernes";else->"sabado"}
            val key=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(date.time)
            val record=worker.optJSONObject(key)?:JSONObject();val raw=shiftArray(record)
            val shifts=(0 until raw.length()).mapNotNull{i->raw.optJSONObject(i)?.let{item->
                ShiftAttendance(item.optInt("number",i+1),item.optString("started"),item.optString("closed"),
                    item.optString("status"),item.optLong("startedAt"),item.optLong("closedAt"))}}
            val stored=record.optString("status");val isScheduled=scheduled.isEmpty()||dayName in scheduled
            val todayKey=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(today.time)
            val status=when{
                shifts.any{it.closedAt<=0L}->"WORKING"
                shifts.isNotEmpty()&&shifts.sumOf{workedMillisOfShift(it.startedAt,it.closedAt)}>=p.hours*3600000L->"WORKED"
                shifts.any{it.status=="EARLY_EXIT"}||stored=="EARLY_EXIT"->"EARLY_EXIT"
                stored=="WORKED"->"WORKED";stored=="ADMIN_CLOSED"->"ADMIN_CLOSED";stored=="WORKING"->"WORKING"
                // A1 (auditoría 2026-12-06): un día de permiso o
                // vacaciones aprobado se muestra como tal, no como
                // "No asistió" (rojo) en la vista de Nómina.
                record.optString("exception")=="PERMISO"->"PERMISO"
                record.optString("exception")=="VACACIONES"->"VACACIONES"
                !isScheduled->"FUTURE"
                key>=todayKey->"NO_RECORD"
                // F-27: sin días laborales configurados no hay día que faltar;
                // los días pasados sin registro quedan como "Aún no tenía registro",
                // no como "No asistió" (antes scheduled.isEmpty() los marcaba a
                // todos como laborables y caían en NOT_WORKED).
                // Falta por primer inicio de turno (decisión del dueño
                // 2026-12-02): un día sin registro anterior al primer
                // inicio de turno no es falta; y si no se conoce la
                // fecha ni hay evidencia (createdDate en blanco), tampoco es
                // falta: nunca se inventa una fecha.
                else->if(scheduled.isEmpty()||createdDate.isBlank()||key<createdDate)"NO_RECORD" else "NOT_WORKED"
            }
            DayAttendance(dayName.uppercase(Locale("es","MX")),SimpleDateFormat("dd/MM",Locale("es","MX")).format(date.time),
                status,record.optString("started"),record.optString("closed"),shifts)
        }
    }

    private fun importAttendance(c:Context,r:SeneReport,lines:List<String>,stamp:String):Boolean {
        val worked=reportValue(lines,"DÍAS TRABAJADOS REGISTRADOS","DIAS TRABAJADOS REGISTRADOS").toIntOrNull()
        val absences=reportValue(lines,"FALTAS REGISTRADAS HASTA EL CIERRE").toIntOrNull()
        val period=isoDate(reportValue(lines,"PERÍODO DESDE","PERIODO DESDE"))
        if((worked==null&&absences==null)||period.isBlank())return true
        val stampKey="attendance_import_"+r.workerId
        val last=prefs(c).getString(stampKey,null)
        if(last!=null&&stamp<=last)return true
        val summary=try{JSONObject(prefs(c).getString("attendance_summary","{}")?:"{}")}catch(_:Exception){JSONObject()}
        summary.put(r.workerId,JSONObject().put("period",period).put("workedDays",worked?:0).put("absences",absences?:0)
            .put("closingType",reportValue(lines,"TIPO DE CIERRE")).put("closingReason",reportValue(lines,"MOTIVO DE CIERRE"))
            .put("started",reportValue(lines,"HORA DE ENTRADA")).put("closed",reportValue(lines,"HORA DE SALIDA").ifBlank { if(r.type.equals("EARLY_EXIT",true) || r.type.contains("CIERRE",true) || r.type.contains("FIN_TURNO",true) || r.type.contains("CLOSE",true)) r.date+" "+r.time else "" }))
        if(!prefs(c).edit().putString("attendance_summary",summary.toString()).commit())return false

        val reportedCount=absences?:return prefs(c).edit().putString(stampKey,stamp).commit()
        val p=profile(c,r.workerId)?:return prefs(c).edit().putString(stampKey,stamp).commit()
        val daysPerWeek=reportValue(lines,"DÍAS LABORABLES POR SEMANA","DIAS LABORABLES POR SEMANA").toIntOrNull()
            ?:p.workDays.split(Regex("[,;|]")).map{it.trim()}.filter{it.isNotBlank()}.distinct().size
        if(daysPerWeek<=0||p.weeklySalaryCents<=0L)return prefs(c).edit().putString(stampKey,stamp).commit()
        val payDay=payDayNumber(p.payDay)
        val payrollPeriod=periodForDate(period,payDay)
        val periodStart=try{val d=SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(payrollPeriod)!!;Calendar.getInstance().apply{time=d;add(Calendar.DAY_OF_YEAR,-6)}.let{SimpleDateFormat("yyyy-MM-dd",Locale.US).format(it.time)}}catch(_:Exception){payrollPeriod}
        val effectiveStart=faltaStartDate(c,p)
        val eligibleStart=if(effectiveStart.isBlank()||effectiveStart<periodStart)periodStart else effectiveStart
        val eligibleDays=scheduledDayCount(eligibleStart,payrollPeriod,p.workDays)
        val count=reportedCount.coerceAtMost(eligibleDays)
        if(payrolls(c,r.workerId).any{it.period==payrollPeriod&&it.status=="PAGADA"})
            return prefs(c).edit().putString(stampKey,stamp).commit()
        val amount=0L // 2026-12-27: la falta ya vale $0 en el bruto; sin descuento extra
        val id="attendance-absence-"+r.workerId+"-"+payrollPeriod
        val a=array(c,ENTRIES)
        val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}
        val oldEntry=index?.let{a.optJSONObject(it)}
        val entry=JSONObject().put("id",id).put("profileId",r.workerId).put("type","FALTA")
            .put("date",payrollPeriod).put("description","Faltas reportadas por SENE VENTAS: $count")
            .put("amount",amount).put("payrollId",oldEntry?.optString("payrollId").orEmpty())
        if(index==null)a.put(entry)else a.put(index,entry)
        if(!saveArray(c,ENTRIES,a))return false
        return prefs(c).edit().putString(stampKey,stamp).commit()
    }

    private fun parseReportTimestamp(raw:String):Long {
        val value=raw.trim()
        val patterns=listOf("dd/MM/yyyy HH:mm:ss","dd/MM/yyyy HH:mm","yyyy-MM-dd HH:mm:ss","yyyy-MM-dd'T'HH:mm:ss")
        for(pattern in patterns)try{
            return SimpleDateFormat(pattern,Locale("es","MX")).apply{isLenient=false}.parse(value)?.time ?: continue
        }catch(_:Exception){}
        return 0L
    }

    /**
     * Descuento por cierre anticipado, regla canónica (2026-12-01, igual
     * que VENTAS): se calcula POR DÍA — se suman todos los turnos del
     * día; solo los días con todos los turnos cerrados pueden descontar;
     * un día con un turno todavía abierto NO descuenta (sus minutos ya
     * cuentan como parcial del día en el devengado). Ya no hace falta que
     * el turno venga marcado EARLY_EXIT: cualquier día cerrado corto
     * descuenta, y un turno partido 4 h + 4 h da $0 porque el día suma
     * 8 h. El faltante se trunca a minutos enteros (menos de 1 minuto no
     * descuenta) y el monto se redondea por día, en centavos enteros.
     * Recalcula un único descuento por día.
     */
    private fun importEarlyExit(c:Context,r:SeneReport,lines:List<String>):Boolean {
        val reportType=r.type.uppercase(Locale.ROOT)
        val isAttendanceReport=reportType=="EARLY_EXIT"||reportType.contains("CIERRE")||reportType.contains("FIN_TURNO")||
            reportType.contains("CLOSE")||reportType.contains("INICIO")||reportType.contains("START")||reportValue(lines,"HORA DE ENTRADA").isNotBlank()
        if(!isAttendanceReport)return true
        val p=profile(c,r.workerId)?:return true
        if(p.weeklySalaryCents<=0L||p.hours<=0)return true
        val start=parseReportTimestamp(reportValue(lines,"HORA DE ENTRADA"))
        val day=if(start>0L)SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date(start)) else isoDate(r.date)
        if(day.isBlank())return true
        val effectiveStart=faltaStartDate(c,p)
        if(effectiveStart.isNotBlank()&&day<effectiveStart)return true
        val period=periodForDate(day,payDayNumber(p.payDay))
        if(period.isBlank()||payrolls(c,r.workerId).any{it.period==period&&it.status=="PAGADA"})return true
        val all=try{JSONObject(prefs(c).getString("attendance_days","{}")?:"{}")}catch(_:Exception){JSONObject()}
        val record=all.optJSONObject(r.workerId)?.optJSONObject(day)?:return true
        val shifts=shiftArray(record)
        val hasOpen=(0 until shifts.length()).any{shifts.optJSONObject(it)?.optLong("closedAt",0L)?.let{it<=0L}?:false}
        // Solo turnos CON entrada: un huérfano (startedAt=0, salida sin
        // entrada) guarda su closedAt como marca de tiempo (~1.7 billones
        // de ms) y al sumarlo crudo tapaba la salida anticipada real del
        // mismo día (F-25). Un día con solo un huérfano tampoco descuenta:
        // esas horas se trabajaron el día anterior. Por eso el faltante
        // del día ([earlyExitMissingMinutes]) solo mira turnos reales.
        val dayShifts=(0 until shifts.length()).mapNotNull{i->shifts.optJSONObject(i)?.let{
            WorkedShift(r.workerId,day,it.optLong("startedAt",0L),it.optLong("closedAt",0L))}}
        val missingMinutes=earlyExitMissingMinutes(p.hours,dayShifts)
        val days=p.workDays.split(Regex("[,;|]")).map{it.trim()}.filter{it.isNotBlank()}.distinct().size
        if(days<=0)return true
        val amount=0L // 2026-12-27: el día corto ya vale menos en el bruto; sin descuento extra
        val id="early-exit-"+r.workerId+"-"+day
        val entries=array(c,ENTRIES)
        for(i in entries.length()-1 downTo 0){
            val item=entries.optJSONObject(i)?:continue
            if(item.optString("profileId")==r.workerId&&item.optString("type")=="SALIDA_ANTICIPADA"&&
                isoDate(item.optString("date"))==day&&item.optString("id")!=id)entries.remove(i)
        }
        val index=(0 until entries.length()).firstOrNull{entries.optJSONObject(it)?.optString("id")==id}
        val old=index?.let{entries.optJSONObject(it)}
        val entry=JSONObject().put("id",id).put("profileId",r.workerId).put("type","SALIDA_ANTICIPADA").put("date",day)
            .put("description",if(hasOpen)"Descuento pendiente: hay un turno en curso" else "Tiempo no trabajado en el día: "+missingMinutes+" minutos")
            .put("amount",amount).put("payrollId",old?.optString("payrollId").orEmpty())
        if(index==null)entries.put(entry)else entries.put(index,entry)
        return saveArray(c,ENTRIES,entries)
    }

    private fun importPayrollRequests(c:Context,r:SeneReport,lines:List<String>):Boolean {
        val marker=lines.indexOfFirst{it.trim().equals("ETIQUETA: SOLICITUDES DE NÓMINA PENDIENTES",true)}
        if(marker<0)return true
        val profileId=r.workerId
        val existing=entries(c,profileId)
        val imported=mutableListOf<Entry>()
        var kind=""
        var amount=0L
        var date=""
        var reason=""
        var description=""
        var status=""
        var requestId=""
        fun flush(){
            // Los reportes solo pueden respaldar movimientos ya autorizados.
            // Una solicitud pendiente o sin estado nunca se convierte en descuento.
            if(kind.isBlank()||amount<=0L||status.uppercase(Locale.ROOT) !in setOf("AUTORIZADO","APPROVED","LIQUIDADO"))return
            val type=if(kind.contains("PRÉSTAMO",true)||kind.contains("PRESTAMO",true))"PRESTAMO" else "CONSUMO"
            val day=isoDate(date)
            if(day.isBlank())return
            val details=listOf(reason.takeIf{it.isNotBlank()}?.let{"Motivo: $it"},description.takeIf{it.isNotBlank()}?.let{"Descripción: $it"}).filterNotNull().joinToString(" · ")
            val id=requestId.ifBlank{
                val identity=listOf(profileId,type,date,amount.toString(),reason,description).joinToString("|")
                "report-request-"+UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8)).toString()
            }
            if(existing.any{it.id==id}||imported.any{it.id==id})return
            val duplicate=existing.any{old->
                old.type==type&&old.amountCents==amount&&isoDate(old.date)==day&&(
                    old.description==details||old.description==description||
                    (description.isNotBlank()&&old.description.contains(description,true))||
                    (reason.isNotBlank()&&(old.description.equals(reason,true)||old.description.contains(reason,true)||reason.contains(old.description,true)))
                )
            }||imported.any{old->old.type==type&&old.amountCents==amount&&old.date==day&&old.description==details}
            if(!duplicate){
                val payrollPeriod=periodForDate(day,payDayNumber(profile(c,profileId)?.payDay.orEmpty()))
                if(!payrolls(c,profileId).any{it.period==payrollPeriod&&it.status=="PAGADA"})
                    imported.add(Entry(id,profileId,type,day,details,amount,""))
            }
        }
        for(line in lines.drop(marker+1)){
            val value=line.trim()
            if(value.startsWith("ETIQUETA:",true))break
            val upper=value.uppercase(Locale("es","MX"))
            if(upper.startsWith("PRÉSTAMO |")||upper.startsWith("PRESTAMO |")||upper.startsWith("CONSUMO |")){
                flush()
                kind=value.substringBefore("|").trim()
                amount=parseMoneyCents(value.substringAfter("|"))?:0L
                date="";reason="";description="";status="";requestId=""
            }else if(value.startsWith("FECHA:",true))date=value.substringAfter(":").trim()
            else if(value.startsWith("ID DE SOLICITUD:",true))requestId=value.substringAfter(":").trim()
            else if(value.startsWith("MOTIVO:",true))reason=value.substringAfter(":").trim()
            else if(value.startsWith("DESCRIPCIÓN:",true)||value.startsWith("DESCRIPCION:",true))description=value.substringAfter(":").trim()
            else if(value.startsWith("ESTADO:",true))status=value.substringAfter(":").trim()
        }
        flush()
        if(imported.isEmpty())return true
        val a=array(c,ENTRIES)
        imported.forEach{entry->a.put(JSONObject().put("id",entry.id).put("profileId",entry.profileId).put("type",entry.type)
            .put("date",entry.date).put("description",entry.description).put("amount",entry.amountCents).put("payrollId",entry.payrollId))}
        return saveArray(c,ENTRIES,a)
    }

    data class Request(
        val id:String,val profileId:String,val type:String,val date:String,val description:String,
        val amountCents:Long,val productCode:String="",val quantity:Int=0,val status:String="PENDING",
        val decidedBy:String="",val decidedAt:Long=0L,val rejectionReason:String="",
        val ownerDecision:String="",val ownerDecisionReason:String="",
        // Id del préstamo en VENTAS (campo D del evento PR). Lo necesita la
        // decisión de vuelta: VENTAS busca el préstamo por D (sin D la
        // rechaza). Vacío en solicitudes viejas o del servidor.
        val docId:String=""
    )
    private const val REQUESTS="server_payroll_requests"

    /** Las solicitudes y movimientos siguen visibles durante todo el ciclo, incluso
     * después del cierre de turno. Se limpian al día siguiente del día de pago.
     * Las nóminas pagadas permanecen como historial protegido.
     */
    /** Conserva solicitudes y movimientos aprobados como historial permanente.
     * La pantalla puede mostrar el estado histórico; nunca se eliminan al cerrar el ciclo.
     */
    @Synchronized private fun cleanupExpiredPayrollCycles(c:Context) {
        // Intencionalmente no se borran REQUESTS, ENTRIES ni APPROVED_MOVEMENTS.
    }

    data class ApprovedMovement(
        val id:String,val profileId:String,val type:String,val date:String,val description:String,
        val amountCents:Long,val productCode:String="",val quantity:Int=0
    )
    private const val APPROVED_MOVEMENTS="approved_request_movements"
    fun approvedMovements(c:Context,profileId:String?=null):List<ApprovedMovement> {
        cleanupExpiredPayrollCycles(c)
        val a=array(c,APPROVED_MOVEMENTS)
        return (0 until a.length()).mapNotNull{i->
            val o=a.optJSONObject(i)?:return@mapNotNull null
            val id=o.optString("id");val worker=o.optString("profileId")
            if(id.isBlank()||worker.isBlank()||(!profileId.isNullOrBlank()&&worker!=profileId))return@mapNotNull null
            ApprovedMovement(id,worker,o.optString("type"),o.optString("date"),o.optString("description"),
                o.optLong("amountCents"),o.optString("productCode"),o.optInt("quantity"))
        }
    }
    @Synchronized private fun recordApprovedMovement(c:Context,r:Request):Boolean {
        val a=array(c,APPROVED_MOVEMENTS)
        if((0 until a.length()).any{a.optJSONObject(it)?.optString("id")==r.id})return true
        val type=if(r.type=="PRESTAMO")"CASH_DISBURSEMENT" else "INVENTORY_CONSUMPTION"
        a.put(JSONObject().put("id",r.id).put("profileId",r.profileId).put("type",type).put("date",r.date)
            .put("description",r.description).put("amountCents",r.amountCents)
            .put("productCode",r.productCode).put("quantity",r.quantity))
        return saveArray(c,APPROVED_MOVEMENTS,a)
    }


    private fun decodeRequest(o:JSONObject):Request? {
        val id=o.optString("id");val profileId=o.optString("profileId")
        if(id.isBlank()||profileId.isBlank())return null
        return Request(id,profileId,o.optString("type"),o.optString("date"),o.optString("description"),
            o.optLong("amountCents").coerceAtLeast(0L),o.optString("productCode"),o.optInt("quantity").coerceAtLeast(0),
            o.optString("status","PENDING"),o.optString("decidedBy"),o.optLong("decidedAt"),
            o.optString("rejectionReason"),o.optString("ownerDecision"),o.optString("ownerDecisionReason"),
            o.optString("docId"))
    }
    private fun requestJson(r:Request)=JSONObject().put("id",r.id).put("profileId",r.profileId)
        .put("type",r.type).put("date",r.date).put("description",r.description).put("amountCents",r.amountCents)
        .put("productCode",r.productCode).put("quantity",r.quantity).put("status",r.status)
        .put("decidedBy",r.decidedBy).put("decidedAt",r.decidedAt).put("rejectionReason",r.rejectionReason)
        .put("ownerDecision",r.ownerDecision).put("ownerDecisionReason",r.ownerDecisionReason)
        .put("docId",r.docId)

    fun requests(c:Context,profileId:String?=null):List<Request> {
        cleanupExpiredPayrollCycles(c)
        val a=array(c,REQUESTS)
        return (0 until a.length()).mapNotNull{i->decodeRequest(a.optJSONObject(i)?:return@mapNotNull null)}
            .filter{profileId.isNullOrBlank()||it.profileId==profileId}
            .sortedWith(compareBy<Request>{it.status!="PENDING"}.thenByDescending{it.date})
    }
    @Synchronized fun upsertServerRequest(c:Context,r:Request):Boolean {
        if(r.id.isBlank()||r.profileId.isBlank()||r.amountCents<=0L||
            r.type !in setOf("PRESTAMO","CONSUMO")||isDeletedProfile(c,r.profileId))return false
        val a=array(c,REQUESTS);val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==r.id}
        if(index==null)a.put(requestJson(r))
        else {
            val old=decodeRequest(a.optJSONObject(index)!!)?:return false
            // Una respuesta atrasada del servidor no revierte una decisión ya recibida.
            if(old.status=="APPROVED"||old.status=="REJECTED")return true
            a.put(index,requestJson(r.copy(ownerDecision=old.ownerDecision,ownerDecisionReason=old.ownerDecisionReason)))
        }
        return saveArray(c,REQUESTS,a)
    }
    @Synchronized fun queueRequestDecision(c:Context,id:String,approve:Boolean,reason:String=""):Boolean {
        val a=array(c,REQUESTS);val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}?:return false
        val old=decodeRequest(a.optJSONObject(index)!!)?:return false
        if(old.status!="PENDING")return false
        a.put(index,requestJson(old.copy(ownerDecision=if(approve)"APPROVE" else "REJECT",ownerDecisionReason=reason.trim())))
        return saveArray(c,REQUESTS,a)
    }
    fun decisionsPendingSync(c:Context):List<Request> = requests(c).filter{it.status in setOf("PENDING","APPROVED","REJECTED")&&it.ownerDecision.isNotBlank()}

    // ---- Préstamos por sync ([EC] PR) con autorización del patrón ----
    // Orden del dueño 2026-12-02 00:37 CST: el préstamo que llega por
    // sync ya NO se descuenta directo. Queda como solicitud PENDING y
    // solo se descuenta cuando el patrón lo autoriza; al rechazarlo no
    // se descuenta nada. La decisión es local (el patrón decide en este
    // teléfono, con su PIN): no espera confirmación del servidor. El
    // servidor solo recibe el aviso para SENE VENTAS por el camino
    // inverso (PR con R=S/R=N, SeneSyncReceiver.queueLoanDecision).
    // El canal viejo del servidor (AdminPayrollRequestSync, ruta
    // /admin/payroll/requests/sync, muerta) NO se toca: queda para las
    // solicitudes que algún día lleguen del servidor, si llegan.

    /** Resultado de decidir una solicitud en este teléfono (préstamo o consumo). */
    enum class LocalRequestDecision {
        /** Se autorizó: el descuento ya quedó en la nómina. */
        APPROVED,
        /** Se rechazó: no se descuenta nada. */
        REJECTED,
        /** No cabe en la mitad de lo ganado hasta ahora: sigue pendiente. */
        CAP_EXCEEDED,
        /**
         * La caja no alcanza para el préstamo (decisión del dueño
         * 2026-12-02 00:56 CST): sigue pendiente, no se autoriza.
         */
        CASH_SHORT,
        /**
         * Todavía no llegó ningún dato de caja de SENE VENTAS: no se
         * puede autorizar todavía, sigue pendiente.
         */
        CASH_UNKNOWN,
        /**
         * La semana de esta solicitud ya se pagó y todavía estamos en
         * esa misma semana (decisión del dueño 2026-12-02 01:49 CST:
         * "No permite hasta el siguiente ciclo"): no se autoriza y
         * sigue pendiente. En el ciclo siguiente sí se puede autorizar
         * (ver [RequestWeekPaidStatus]).
         */
        WEEK_PAID,
        /** Ya no estaba pendiente (ya se decidió antes). */
        NOT_PENDING,
        /** No existe esa solicitud. */
        NOT_FOUND,
        /** No se pudo guardar el descuento: sigue pendiente. */
        FAILED,
        /**
         * A7: no se puede avisar la decisión a SENE VENTAS (falta el
         * dato D de la solicitud o SeneAdmin no está vinculado): no
         * se marca nada ni se crea ningún descuento, la solicitud
         * sigue pendiente.
         */
        CANNOT_NOTIFY,
        /**
         * M23: no se pudo actualizar el inventario local al autorizar
         * un consumo: no se crea el descuento y la solicitud sigue
         * pendiente.
         */
        INVENTORY_FAILED,
        /** M8: licencia no vigente confirmada: solo lectura, sigue pendiente. */
        LICENSE_READ_ONLY
    }

    /**
     * Último saldo de caja que mandó SENE VENTAS (campo CAJ de los
     * eventos [EC], decisión del dueño 2026-12-02 00:56 CST), o null
     * si todavía no llegó ninguno. SeneAdmin no tiene almacén de caja:
     * esto solo recuerda el último dato que llegó, con la fecha/hora
     * del evento que lo trajo. Lo usa la pantalla al autorizar y al
     * avisar por qué no se puede autorizar.
     */
    fun lastCashBalance(c:Context):SeneSyncStore.CashBalance? {
        return try {
            SeneSyncStore.lastCashBalance(c)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Guarda un préstamo que llegó por sync ([EC] PR) como solicitud
     * pendiente de autorizar. El id de la solicitud es el id del evento:
     * si el servidor lo vuelve a mandar, no se duplica. False si el
     * trabajador no existe o se dio de baja, si el monto no es válido,
     * si la fecha no es válida o si no se pudo guardar: el evento queda
     * en ERROR y se reintenta. Una solicitud ya autorizada o rechazada
     * no se toca (upsertServerRequest la conserva).
     */
    @Synchronized fun createLoanRequestFromSync(c:Context,eventId:String,profileId:String,date:String,amountCents:Long,description:String,docId:String=""):Boolean {
        if(eventId.isBlank()||profileId.isBlank()||amountCents<=0L)return false
        if(profile(c,profileId)==null||isDeletedProfile(c,profileId))return false
        if(isoDate(date).length!=10)return false
        // D es el id del préstamo en VENTAS (campo D del evento PR). Sin él
        // no se puede avisar la decisión a VENTAS (la rechaza por falta de
        // D), así que se guarda desde el primer momento.
        return upsertServerRequest(c,Request(eventId,profileId,"PRESTAMO",isoDate(date),description,amountCents,docId=docId))
    }

    /**
     * Guarda un consumo que llegó por sync ([EC] CO) como solicitud
     * pendiente de autorizar (orden del dueño 2026-12-02 11:09 CST,
     * igual que el préstamo). El id de la solicitud es el id del
     * evento: si el servidor lo vuelve a mandar, no se duplica. El
     * código del producto y la cantidad se guardan en la solicitud:
     * al autorizar, con ellos se baja la existencia. False si el
     * trabajador no existe o se dio de baja, si el monto no es válido,
     * si la fecha no es válida, si no trae producto o cantidad, o si
     * no se pudo guardar: el evento queda en ERROR y se reintenta.
     * Una solicitud ya autorizada o rechazada no se toca
     * (upsertServerRequest la conserva).
     */
    @Synchronized fun createConsumptionRequestFromSync(c:Context,eventId:String,profileId:String,date:String,amountCents:Long,description:String,docId:String="",productCode:String="",quantity:Int=0):Boolean {
        if(eventId.isBlank()||profileId.isBlank()||amountCents<=0L)return false
        if(profile(c,profileId)==null||isDeletedProfile(c,profileId))return false
        if(isoDate(date).length!=10)return false
        if(productCode.isBlank()||quantity<=0)return false
        // D es el id del consumo en VENTAS (campo D del evento CO). Sin él
        // no se puede avisar la decisión a VENTAS (la rechaza por falta de
        // D), así que se guarda desde el primer momento.
        return upsertServerRequest(c,Request(eventId,profileId,"CONSUMO",isoDate(date),description,amountCents,productCode=productCode,quantity=quantity,docId=docId))
    }

    /**
     * Crea el descuento de una solicitud autorizada en local (préstamo
     * o consumo). No usa finishApprovedRequest: ese busca por contenido
     * un descuento que ya exista por sync (cruce F-18 entre dos vías),
     * y aquí la solicitud solo llegó por una vía; buscar por contenido
     * podría enlazar el descuento viejo de otra solicitud igual (mismo
     * trabajador, monto, fecha y motivo) y la nueva quedaría sin
     * descontar. El descuento se crea con el id de la solicitud, así
     * que un reintento o la otra vía lo encuentran por id exacto y no
     * lo duplican. En un consumo, primero se baja la existencia del
     * producto (applyApprovedConsumption, idempotente por id de la
     * solicitud); en un préstamo no hace nada.
     */
    private fun finishLocalApproval(c:Context,r:Request):LocalRequestDecision? {
        // Devuelve null si el descuento quedó guardado; si no, la
        // causa, para que la pantalla diga el motivo real (M23) y el
        // reintento no se bloquee (M21: el descuento huérfano ya
        // existe y no se cuenta dos veces en el tope). El descuento
        // se crea con el id de la solicitud, así que un reintento lo
        // encuentra por id exacto y no lo duplica.
        if(!SharedInventoryManager.applyApprovedConsumption(c,r))return LocalRequestDecision.INVENTORY_FAILED
        val movementType=if(r.type=="PRESTAMO")"PRESTAMO" else "CONSUMO"
        if(!entries(c,r.profileId).any{it.id==r.id}) {
            if(!addEntryWithId(c,r.id,r.profileId,movementType,r.amountCents,r.description,r.date))return LocalRequestDecision.FAILED
        }
        if(!recordApprovedMovement(c,r))return LocalRequestDecision.FAILED
        return null
    }

    /**
     * Deshace una decisión local que no se pudo avisar a SENE VENTAS
     * (A7): la solicitud vuelve a PENDIENTE para que el patrón la
     * pueda decidir de nuevo, se quita el descuento que se había
     * creado y, en un consumo, el producto vuelve al inventario
     * local. True si quedó pendiente y sin descuento.
     */
    @Synchronized fun revertLocalDecision(c:Context,id:String):Boolean {
        if(id.isBlank())return false
        val a=array(c,REQUESTS)
        val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}?:return false
        val old=decodeRequest(a.optJSONObject(index)!!)?:return false
        if(old.status!="APPROVED"&&old.status!="REJECTED")return false
        // En un consumo aprobado, devolver el producto antes de
        // quitar el descuento: si la devolución falla, no se quita
        // nada y la decisión sigue vigente.
        if(old.status=="APPROVED"&&old.type=="CONSUMO"){
            if(!InventorySyncEngine.undoConsumption(c,old))return false
        }
        if(old.status=="APPROVED"){
            val entryArray=array(c,ENTRIES)
            var entryChanged=false
            for(i in entryArray.length()-1 downTo 0){
                val item=entryArray.optJSONObject(i)?:continue
                if(item.optString("profileId")==old.profileId&&item.optString("id")==old.id){entryArray.remove(i);entryChanged=true}
            }
            if(entryChanged&&!saveArray(c,ENTRIES,entryArray))return false
            val moveArray=array(c,APPROVED_MOVEMENTS)
            var moveChanged=false
            for(i in moveArray.length()-1 downTo 0){
                val item=moveArray.optJSONObject(i)?:continue
                if(item.optString("id")==old.id){moveArray.remove(i);moveChanged=true}
            }
            if(moveChanged&&!saveArray(c,APPROVED_MOVEMENTS,moveArray))return false
            SeneSyncStore.unmarkPayrollMove(c,old.id)
        }
        val updated=old.copy(status="PENDING",decidedBy="",decidedAt=0L,rejectionReason="")
        a.put(index,requestJson(updated))
        if(!saveArray(c,REQUESTS,a))return false
        // Ya no hay autorización vigente: sin bloqueo ni reserva.
        SeneSyncStore.clearDecisionsAwaitingUpload(c,listOf(old.id))
        return true
    }

    /**
     * M18 (auditoría 2026-12-27): ¿hay una decisión APROBADA de este
     * trabajador y periodo cuya ENTREGA VENTAS todavía no confirma
     * (PR/CO con ENT=1)? Subir el paquete al servidor ya no levanta
     * el bloqueo: solo la confirmación de entrega de VENTAS. Pagar
     * antes sería descontarle al trabajador un préstamo que quizá
     * nunca recibió. Solo cubre decisiones tomadas desde que se anota
     * la entrega (antes no se anotaba).
     */
    fun hasUnconfirmedApprovedDecisions(c:Context,profileId:String,period:String):Boolean {
        val awaiting=SeneSyncStore.decisionsAwaitingUpload(c)
        if(awaiting.isEmpty())return false
        val reqs=requests(c,profileId).filter{it.status=="APPROVED"&&it.id in awaiting}
        if(reqs.isEmpty())return false
        val p=profile(c,profileId)?:return false
        val payDay=payDayNumber(p.payDay)
        return reqs.any{ r->
            val entryDate=entries(c,profileId).firstOrNull{it.id==r.id}?.date ?: r.date
            periodForDate(entryDate,payDay)==period
        }
    }

    /**
     * M18: VENTAS confirmó la entrega de una autorización (PR/CO con
     * ENT=1 y D=<docId>): se levanta el bloqueo de pago de nómina y
     * la reserva de caja de esa solicitud. Idempotente: confirmar dos
     * veces o una solicitud desconocida no rompe nada (true).
     */
    @Synchronized fun confirmDecisionDelivered(c:Context,profileId:String,docId:String):Boolean {
        if(docId.isBlank())return false
        val ids=requests(c).filter{it.docId==docId&&(profileId.isBlank()||it.profileId==profileId)}
            .map{it.id}
        if(ids.isEmpty())return true
        return SeneSyncStore.clearDecisionsAwaitingUpload(c,ids)
    }

    /**
     * M21: efectivo ya comprometido por préstamos autorizados cuya
     * entrega VENTAS aún no confirma. Ese dinero va a salir de la caja
     * aunque el último saldo CAJ todavía no lo refleje, así que se
     * reserva: dos préstamos seguidos ya no pasan contra el mismo
     * saldo. Lógica pura para poder probarla.
     */
    fun reservedCashCents(approvedLoanAmountsCents: List<Long>): Long =
        approvedLoanAmountsCents.filter{it>0L}.sum()

    /** Reserva de caja vigente (todas las autorizaciones sin entregar). */
    fun cashReservedForApprovedLoans(c:Context,excludeRequestId:String?=null,cashTsMillis:Long=0L):Long {
        // 2026-12-27: reserva firme entre autorizaciones seguidas.
        // Cuenta todo préstamo autorizado cuya salida todavía no se
        // refleja en el saldo CAJ que se está usando: sin ENT
        // confirmado (awaiting) o autorizado DESPUÉS de ese saldo
        // (aunque el ENT ya haya llegado, el CAJ viejo no lo resta).
        val awaiting=SeneSyncStore.decisionsAwaitingUpload(c)
        return reservedCashCents(requests(c)
            .filter{it.status=="APPROVED"&&it.type=="PRESTAMO"&&it.id!=excludeRequestId&&
                (it.id in awaiting||(cashTsMillis>0L&&it.decidedAt>cashTsMillis))}
            .map{it.amountCents})
    }

    /**
     * En qué quedó la semana de una solicitud: si ya se pagó o no.
     * Lógica pura (sin teléfono), para poder probarla sin Context.
     */
    enum class RequestWeekPaidStatus {
        /** La semana de la solicitud no se ha pagado todavía. */
        NOT_PAID,
        /**
         * La semana ya se pagó y hoy todavía es esa misma semana: no
         * se puede autorizar hasta el siguiente ciclo.
         */
        PAID_CURRENT_WEEK,
        /**
         * La semana ya se pagó pero hoy ya es el ciclo siguiente: sí
         * se puede autorizar, en el ciclo de hoy.
         */
        PAID_EARLIER_WEEK
    }

    /**
     * ¿Ya se pagó la semana de una solicitud? Lógica pura (sin teléfono).
     *
     * Cómo se sabe que la semana ya se pagó (sin inventar nada): la
     * nómina de cada semana queda guardada con `period` = fecha del
     * día de pago de esa semana y `status` = "PAGADA" (solo lo pone
     * [markPaid] al pagar, y solo en día de pago). La fecha de la
     * solicitud dice a qué semana pertenece ([periodForDate] busca el
     * siguiente día de pago). Si hay una nómina PAGADA con ese
     * `period`, la semana ya se pagó. Es la misma comprobación que ya
     * usan [importAttendance], [importEarlyExit] e
     * [importPayrollRequests] para no meter descuentos en una semana
     * pagada; aquí solo se reutiliza al autorizar.
     *
     * Por qué se distingue la semana de hoy: la fecha de la solicitud no
     * cambia nunca. Si se bloqueara siempre que su semana esté
     * pagada, la solicitud quedaría bloqueada para siempre y nunca se
     * podría autorizar en el siguiente ciclo, como ordenó el dueño.
     * Por eso solo se bloquea mientras hoy siga siendo esa misma
     * semana; en el ciclo siguiente el resultado es PAID_EARLIER_WEEK
     * y autorizar sí vale, en el ciclo de hoy.
     *
     * @param paidPeriods los `period` de las nóminas PAGADA de este
     * trabajador (solo sus nóminas, nunca las de otro).
     * @param requestDate fecha de la solicitud ("yyyy-MM-dd").
     * @param payDay día de pago como número de Calendar (7 = sábado).
     * @param today fecha de hoy ("yyyy-MM-dd").
     */
    fun requestWeekPaidStatus(paidPeriods: List<String>, requestDate: String, payDay: Int, today: String): RequestWeekPaidStatus {
        val requestWeek = periodForDate(requestDate, payDay)
        if (requestWeek.isBlank() || requestWeek !in paidPeriods) return RequestWeekPaidStatus.NOT_PAID
        val currentWeek = periodForDate(today, payDay)
        // Hoy en la misma semana que la solicitud (o fecha de hoy
        // inválida, o solicitud con fecha futura): no se autoriza. Solo
        // cuando hoy ya es una semana posterior vale autorizar.
        return if (currentWeek.isBlank() || currentWeek <= requestWeek) RequestWeekPaidStatus.PAID_CURRENT_WEEK
            else RequestWeekPaidStatus.PAID_EARLIER_WEEK
    }

    /**
     * Decide una solicitud pendiente en este teléfono (el patrón ya puso
     * su PIN en la pantalla): un préstamo o un consumo. Al autorizar:
     * PRIMERO se revisa si la semana de la solicitud ya se pagó
     * (decisión del dueño 2026-12-02 01:49 CST: "No permite hasta el
     * siguiente ciclo"): si ya se pagó y todavía estamos en esa semana,
     * NO se autoriza y queda PENDING; si ya estamos en el ciclo
     * siguiente, sí se puede autorizar, con el descuento en la nómina
     * de este ciclo (fecha de hoy) y el tope del 50% de este ciclo.
     * Después, SOLO EN UN PRÉSTAMO, se revisa la CAJA con el último
     * saldo que mandó SENE VENTAS (decisión del dueño 2026-12-02
     * 00:56 CST): si no hay dato de caja todavía, o el saldo no
     * alcanza para el préstamo, NO se autoriza y queda PENDING (no se
     * crea descuento y no se manda nada a VENTAS). Un consumo es
     * producto, no dinero de caja: al autorizarlo NO se revisa la caja
     * (orden del dueño 2026-12-02 11:09 CST). Después se revisa el
     * tope del 50% con lo ganado hasta AHORA (no con lo ganado cuando
     * llegó la solicitud); si cabe, se crea el descuento en la nómina
     * (y en un consumo se baja la existencia del producto) y la
     * solicitud queda APPROVED. Si no cabe, queda PENDING y el patrón
     * puede autorizarla después, cuando el trabajador haya ganado más
     * o cuando haya caja. Al rechazar: no se crea ningún descuento (ni
     * se baja nada) y queda REJECTED con el motivo. El aviso a SENE
     * VENTAS (PR o CO con R=S/R=N) lo manda aparte quien llama, por
     * la bandeja de salida; esta función solo decide en local.
     * Vale para PRESTAMO y CONSUMO. Una solicitud de otro tipo, o que
     * llegue por el canal viejo del servidor, sigue por ese canal
     * (queueRequestDecision).
     */
    @Synchronized fun decideLocalRequest(c:Context,id:String,approve:Boolean,reason:String=""):LocalRequestDecision {
        // M8: licencia no vigente confirmada = solo lectura.
        if(LicenseGate.isReadOnly(c))return LocalRequestDecision.LICENSE_READ_ONLY
        if(id.isBlank())return LocalRequestDecision.NOT_FOUND
        val a=array(c,REQUESTS)
        val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}?:return LocalRequestDecision.NOT_FOUND
        val old=decodeRequest(a.optJSONObject(index)!!)?:return LocalRequestDecision.NOT_FOUND
        if(old.status!="PENDING"||old.type !in setOf("PRESTAMO","CONSUMO"))return LocalRequestDecision.NOT_PENDING
        val now=System.currentTimeMillis()
        if(approve) {
            // A7 (auditoría 2026-12-06): antes de decidir, el aviso a
            // VENTAS tiene que poder salir: sin D (docId) VENTAS
            // rechaza la decisión, y sin vínculo no hay a dónde
            // mandarla. Si no se puede avisar, no se marca APROBADO
            // ni se crea el descuento: la solicitud sigue pendiente.
            if(old.docId.isBlank()||GuardianConfigStore.read(c)?.installationId.isNullOrBlank())return LocalRequestDecision.CANNOT_NOTIFY
            // Semana ya pagada, antes que nada (decisión del dueño
            // 2026-12-02 01:49 CST: "No permite hasta el siguiente
            // ciclo"): si la semana de la solicitud ya se pagó y todavía
            // estamos en esa misma semana, NO se autoriza y queda
            // PENDING. Si ya estamos en el ciclo siguiente, sí se puede
            // autorizar: el descuento se crea con la fecha de hoy y el
            // tope se revisa con el ciclo de hoy (sin arrastre de la
            // semana cerrada). La fecha de la solicitud no se toca: sigue
            // en la solicitud tal cual.
            val today=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
            val weekProfile=profile(c,old.profileId)
            val paidPeriods=payrolls(c,old.profileId).filter{it.status=="PAGADA"}.map{it.period}
            val weekStatus=if(weekProfile==null)RequestWeekPaidStatus.NOT_PAID
                else requestWeekPaidStatus(paidPeriods,old.date,payDayNumber(weekProfile.payDay),today)
            if(weekStatus==RequestWeekPaidStatus.PAID_CURRENT_WEEK)return LocalRequestDecision.WEEK_PAID
            // Fecha efectiva del descuento: hoy cuando la semana de la
            // solicitud ya se pagó y estamos en el ciclo siguiente, para
            // que el descuento caiga en la nómina de este ciclo (con la
            // fecha vieja no caería en ninguna nómina: la nómina solo
            // toma movimientos de su propia semana). Si no, la fecha
            // de la solicitud, como antes.
            val effectiveDate=if(weekStatus==RequestWeekPaidStatus.PAID_EARLIER_WEEK)today else old.date
            // Caja SOLO en préstamos (decisión del dueño 2026-12-02
            // 00:56 CST, corrige la de las 00:54 CST de
            // aprobado-sin-entregar): el dinero sale de caja al
            // autorizar, así que si la caja no alcanza no se autoriza y
            // el préstamo queda PENDIENTE. El saldo es el último que
            // mandó VENTAS (campo CAJ); si nunca llegó ninguno, tampoco
            // se autoriza. Un consumo NO revisa la caja: es producto,
            // no dinero (orden del dueño 2026-12-02 11:09 CST).
            if(old.type=="PRESTAMO") {
                val cash=lastCashBalance(c)
                if(cash==null)return LocalRequestDecision.CASH_UNKNOWN
                // M21: se resta lo ya comprometido por préstamos
                // autorizados sin entrega confirmada (reserva de caja).
                val reserved=cashReservedForApprovedLoans(c,old.id,cash.tsMillis)
                if(cash.cents-reserved<old.amountCents)return LocalRequestDecision.CASH_SHORT
            }
            // Tope del 50% al autorizar (2026-12-01, movido aquí el
            // 2026-12-02): lo ya tomado son descuentos reales y las
            // solicitudes pendientes del mismo trabajador y semana,
            // que reservan tope (M13). La propia solicitud no se
            // cuenta dos veces (M21).
            if(!canTakeLoanOrConsumptionNow(c,old.profileId,old.amountCents,effectiveDate,old.id))return LocalRequestDecision.CAP_EXCEEDED
            val approvalError=finishLocalApproval(c,old.copy(date=effectiveDate))
            if(approvalError!=null)return approvalError
            // El descuento ya existe: la marca del cruce F-18 evita que
            // otra vía (servidor o reintento) lo vuelva a crear.
            SeneSyncStore.markPayrollMove(c,old.id)
            val updated=old.copy(status="APPROVED",decidedBy="Patrón",decidedAt=now)
            a.put(index,requestJson(updated))
            if(!saveArray(c,REQUESTS,a))return LocalRequestDecision.FAILED
            // 2026-12-27: la reserva de caja y el bloqueo de pago
            // nacen al autorizar, no al encolar el aviso: dos
            // autorizaciones seguidas ya no pasan contra el mismo
            // saldo aunque el aviso aún no se encole. Solo el ENT de
            // VENTAS (confirmDecisionDelivered) los levanta.
            SeneSyncStore.markDecisionsAwaitingUpload(c,listOf(old.id))
            return LocalRequestDecision.APPROVED
        }
        // A7: igual que al autorizar, un rechazo que no se puede
        // avisar a VENTAS no se marca: el trabajador seguiría en
        // PENDIENTE en VENTAS sin que el patrón pueda hacer nada.
        if(old.docId.isBlank()||GuardianConfigStore.read(c)?.installationId.isNullOrBlank())return LocalRequestDecision.CANNOT_NOTIFY
        val updated=old.copy(status="REJECTED",decidedBy="Patrón",decidedAt=now,rejectionReason=reason.trim())
        a.put(index,requestJson(updated))
        if(!saveArray(c,REQUESTS,a))return LocalRequestDecision.FAILED
        return LocalRequestDecision.REJECTED
    }


    // F-18: cruce entre las dos vías de préstamos/consumos. El mismo préstamo
    // puede llegar por sync ([EC] PR/CO, descuento directo) y como solicitud
    // del servidor (PENDING → AUTORIZAR → descuento). Sin cruce se descuenta
    // dos veces. La vía del servidor no existe hoy en el servidor desplegado
    // (server-sene-api no tiene la ruta /admin/payroll/requests/sync), pero si
    // algún día llegan solicitudes, el cruce ya está del lado de SeneAdmin.
    private const val REQUEST_SYNC_LINKS="request_sync_entry_links"
    /** Enlaces solicitud → movimiento ya descontado por sync. Sin ellos, dos
     * solicitudes con los mismos datos gastarían el mismo movimiento dos
     * veces, o una solicitud gastaría un movimiento que ya es de otra. */
    private fun syncLinks(c:Context):MutableList<Pair<String,String>> {
        val a=array(c,REQUEST_SYNC_LINKS)
        return (0 until a.length()).mapNotNull{ i->
            val o=a.optJSONObject(i)?:return@mapNotNull null
            val requestId=o.optString("requestId");val entryId=o.optString("entryId")
            if(requestId.isBlank()||entryId.isBlank())null else requestId to entryId
        }.toMutableList()
    }
    private fun recordSyncLink(c:Context,requestId:String,entryId:String):Boolean {
        val links=syncLinks(c)
        if(links.any{it.first==requestId})return true
        val a=array(c,REQUEST_SYNC_LINKS)
        a.put(JSONObject().put("requestId",requestId).put("entryId",entryId))
        return saveArray(c,REQUEST_SYNC_LINKS,a)
    }
    /** ¿La descripción del movimiento de sync es la misma solicitud? Se
     * compara como en importPayrollRequests: basta con que una contenga a
     * la otra. El consumo de sync guarda "Consumo · <código> x<cant> · $X",
     * así que el código del producto también tiene que coincidir. */
    private fun descriptionMatches(old:Entry,r:Request):Boolean {
        if(r.type=="CONSUMO"&&r.productCode.isNotBlank()) {
            // El consumo de sync guarda "Consumo · <código> x<cant> · $X":
            // el código del producto es la huella. La descripción del
            // servidor puede ser el nombre del producto, que ahí no aparece,
            // así que el texto libre no se compara en este caso.
            return old.description.contains(r.productCode,true)
        }
        if(r.description.isBlank())return true
        val a=old.description.trim();val b=r.description.trim()
        return a.equals(b,true)||a.contains(b,true)||b.contains(a,true)
    }
    /** Busca el movimiento que ya descontó por sync esta misma solicitud:
     * mismo trabajador, tipo, monto y fecha, con descripción compatible,
     * que no sea de otra solicitud y que no esté ya enlazado a otra. */
    private fun findUnclaimedSyncEntry(c:Context,r:Request):Entry? {
        val movementType=if(r.type=="PRESTAMO")"PRESTAMO" else "CONSUMO"
        val requestIds=requests(c).map{it.id}.toSet()
        val linkedEntryIds=syncLinks(c).map{it.second}.toSet()
        return entries(c,r.profileId).firstOrNull{ old->
            old.type==movementType&&old.amountCents==r.amountCents&&
            isoDate(old.date)==isoDate(r.date)&&old.id !in requestIds&&
            old.id !in linkedEntryIds&&descriptionMatches(old,r)
        }
    }

    /** Solo la confirmación final del servidor materializa el descuento de nómina. */
    private fun finishApprovedRequest(c:Context,r:Request):Boolean {
        // Primero se aplica el inventario con ID idempotente; solo después se registra el descuento.
        // Si falla una parte, el estado local permanece pendiente y la próxima sincronización reintenta.
        if(!SharedInventoryManager.applyApprovedConsumption(c,r))return false
        val movementType=if(r.type=="PRESTAMO")"PRESTAMO" else "CONSUMO"
        if(!entries(c,r.profileId).any{it.id==r.id}) {
            // F-18: este préstamo pudo llegar antes por sync ([EC] PR/CO).
            // 1) Enlace exacto: el servidor deriva la solicitud del evento
            // sync, así que el id de la solicitud es el id del evento.
            val alreadyBySync=SeneSyncStore.hasPayrollMove(c,r.id)
            // Esta solicitud ya se enlazó a un movimiento de sync en un
            // intento anterior: no se vuelve a buscar ni a crear nada.
            val alreadyLinked=syncLinks(c).any{it.first==r.id}
            // 2) Por contenido: mismo trabajador, tipo, monto, fecha y
            // descripción (como en importPayrollRequests).
            val syncEntry=if(alreadyBySync||alreadyLinked)null else findUnclaimedSyncEntry(c,r)
            if(!alreadyBySync&&!alreadyLinked&&syncEntry==null) {
                if(!addEntryWithId(c,r.id,r.profileId,movementType,r.amountCents,r.description,r.date))return false
            } else if(syncEntry!=null) {
                if(!recordSyncLink(c,r.id,syncEntry.id))return false
            }
        }
        return recordApprovedMovement(c,r)
    }

    @Synchronized fun applyServerDecision(c:Context,id:String,status:String,decidedBy:String,decidedAt:Long,rejectionReason:String=""):Boolean {
        val normalized=status.uppercase(Locale.ROOT)
        if(normalized !in setOf("APPROVED","REJECTED"))return false
        val a=array(c,REQUESTS)
        val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}?:return false
        val old=decodeRequest(a.optJSONObject(index)!!)?:return false
        if(old.status==normalized) {
            if(normalized=="APPROVED" && !finishApprovedRequest(c,old))return false
            // Mantener la decisión local hasta que el servidor confirme que recibió
            // el ACK de esta aplicación; así un fallo de almacenamiento no la pierde.
            val confirmed=old.copy(
                decidedBy=decidedBy.ifBlank{old.decidedBy},
                decidedAt=if(decidedAt>0L)decidedAt else old.decidedAt,
                rejectionReason=rejectionReason.ifBlank{old.rejectionReason}
            )
            a.put(index,requestJson(confirmed))
            return saveArray(c,REQUESTS,a)
        }
        if(old.status!="PENDING")return false
        if(normalized=="APPROVED" && !finishApprovedRequest(c,old))return false
        val updated=old.copy(status=normalized,decidedBy=decidedBy,decidedAt=decidedAt,
            rejectionReason=rejectionReason)
        a.put(index,requestJson(updated))
        return saveArray(c,REQUESTS,a)
    }

    @Synchronized fun confirmAdminDecisionReceipt(c:Context,ids:JSONArray):Boolean {
        if(ids.length()==0)return true
        val a=array(c,REQUESTS)
        var changed=false
        for(i in 0 until ids.length()) {
            val id=ids.optString(i)
            if(id.isBlank())continue
            val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}?:continue
            val old=decodeRequest(a.optJSONObject(index)!!)?:continue
            if(old.ownerDecision.isBlank()&&old.ownerDecisionReason.isBlank())continue
            a.put(index,requestJson(old.copy(ownerDecision="",ownerDecisionReason="")))
            changed=true
        }
        return !changed||saveArray(c,REQUESTS,a)
    }
    private fun addEntryWithId(c:Context,id:String,profileId:String,type:String,amountCents:Long,description:String,date:String):Boolean {
        val a=array(c,ENTRIES)
        if((0 until a.length()).any{a.optJSONObject(it)?.optString("id")==id})return true
        a.put(JSONObject().put("id",id).put("profileId",profileId).put("type",type)
            .put("date",date).put("description",description).put("amount",amountCents).put("payrollId",""))
        return saveArray(c,ENTRIES,a)
    }

    data class AttendanceSummary(val period:String,val workedDays:Int,val absences:Int,val closingType:String,val closingReason:String,val started:String,val closed:String)
    /** Aplica un evento remoto de jornada sin modificar las reglas de cálculo de nómina. */
    @Synchronized fun applySyncedAttendance(c:Context,event:JSONObject):Boolean {
        val eventId=event.optString("e");val workerId=event.optString("w");val day=event.optString("d");val state=event.optString("x")
        if(eventId.isBlank()||workerId.isBlank()||day.length!=10||event.optString("t")!=SeneWireProtocol.ATTENDANCE_SYNC)return false
        if(isDeletedProfile(c,workerId))return true
        if(state !in setOf(SeneWireProtocol.IN_PROGRESS,SeneWireProtocol.FULL_SHIFT,SeneWireProtocol.EARLY_CLOSE,SeneWireProtocol.ADMIN_CLOSE))return false
        val startedAt=event.optLong("s",0L);val closedAt=event.optLong("f",0L)
        if(startedAt<=0L||maxOf(startedAt,closedAt)<=0L)return false
        val all=try{JSONObject(prefs(c).getString("attendance_days","{}")?:"{}")}catch(_:Exception){JSONObject()}
        val worker=all.optJSONObject(workerId)?:JSONObject();val record=worker.optJSONObject(day)?:JSONObject()
        val status=when(state){SeneWireProtocol.ADMIN_CLOSE->"ADMIN_CLOSED";SeneWireProtocol.FULL_SHIFT->"WORKED";SeneWireProtocol.EARLY_CLOSE->"EARLY_EXIT";else->"WORKING"}
        mergeShift(record,startedAt,closedAt,status,event.optString("m"),event.optString("o"),profile(c,workerId)?.hours?:8)
        record.put("wireStamp",maxOf(record.optLong("wireStamp",0L),maxOf(startedAt,closedAt))).put("wireEventId",eventId)
        worker.put(day,record);all.put(workerId,worker)
        return prefs(c).edit().putString("attendance_days",all.toString()).commit()
    }

    fun attendanceSummary(c:Context,profileId:String):AttendanceSummary? {
        return try{
            val all=JSONObject(prefs(c).getString("attendance_summary","{}")?:"{}")
            val o=all.optJSONObject(profileId) ?: return null
            AttendanceSummary(o.optString("period"),o.optInt("workedDays"),o.optInt("absences"),
                o.optString("closingType"),o.optString("closingReason"),o.optString("started"),o.optString("closed"))
        }catch(_:Exception){null}
    }

    fun addEntry(c:Context,profileId:String,type:String,amountCents:Long,description:String,date:String=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())):Boolean{
        require(type in setOf("FALTA","PRESTAMO","CONSUMO") && amountCents>=0)
        val a=array(c,ENTRIES)
        a.put(JSONObject().put("id",UUID.randomUUID().toString()).put("profileId",profileId).put("type",type)
            .put("date",date).put("description",description).put("amount",amountCents).put("payrollId",""))
        return saveArray(c,ENTRIES,a)
    }
    fun entries(c:Context,profileId:String):List<Entry>{
        cleanupExpiredPayrollCycles(c)
        val a=array(c,ENTRIES);return (0 until a.length()).mapNotNull{i->try{val o=a.getJSONObject(i);if(o.getString("profileId")!=profileId)null else Entry(o.getString("id"),profileId,o.getString("type"),o.getString("date"),o.optString("description"),o.optLong("amount"),o.optString("payrollId"))}catch(_:Exception){null}}
    }
    fun payrolls(c:Context,profileId:String):List<Payroll>{
        val a=array(c,PAYROLLS);return (0 until a.length()).mapNotNull{i->try{val o=a.getJSONObject(i);if(o.getString("profileId")!=profileId)null else Payroll(o.getString("id"),profileId,o.getString("period"),o.optLong("gross"),o.optLong("absence"),o.optLong("earlyExit"),o.optLong("loan"),o.optLong("consumption"),o.optLong("net"),o.optString("status"),o.optString("createdAt"),o.optString("paidAt"),o.optLong("delivered"),o.optLong("snapSalary"),o.optString("snapWorkDays"),o.optInt("snapHours"),o.optString("snapPayDay"),o.optString("snapAt"))}catch(_:Exception){null}}
    }
    /**
     * La nómina pendiente más vieja de un trabajador: la que se le debe.
     * Una nómina queda PENDIENTE hasta que el patrón confirma el pago
     * ([markPaid]); el cierre del ciclo el sábado a medianoche NO la
     * paga ni la pone en ceros: sigue pendiente y se puede pagar en la
     * semana nueva (decisión del dueño 2026-12-06). Si no hay ninguna
     * pendiente, null y la semana en curso se arma con
     * [createOrGetPayroll]. Se paga primero la más vieja.
     */
    fun oldestPendingPayroll(c:Context,profileId:String):Payroll?{
        return payrolls(c,profileId).filter{it.status!="PAGADA"}.minByOrNull{it.period}
    }
    private fun payrollStartDate(p:Profile):String {
        val created=isoDate(p.createdAt)
        val firstShift=isoDate(p.firstShiftAt)
        return when {
            created.isBlank() -> firstShift
            firstShift.isBlank() -> created
            firstShift>created -> firstShift
            else -> created
        }
    }

    /**
     * Fecha desde la que un trabajador puede tener faltas en nómina: su
     * primer inicio de turno. La fecha de creación del perfil es la
     * referencia de ese primer inicio: si no se guardó el primer turno,
     * se usa la creación; si tampoco se guardó, la evidencia más antigua
     * DE ESTE PERFIL: su primer día guardado en attendance_days (solo su
     * id, nunca los días de otro trabajador). "" cuando no hay nada:
     * esos días no son falta, son sin registro. Nunca se inventa una
     * fecha. Solo se usa para la regla de faltas (semana, faltas
     * reportadas, salida anticipada y faltas sin registro); el devengado
     * del sueldo sigue usando [payrollStartDate] sin cambios (decisión
     * del dueño 2026-12-02).
     */
    fun faltaStartDate(p:Profile,earliestAttendanceDay:String):String {
        // M11 (auditoría 2026-12-06): lo más tarde entre creación del
        // perfil y primer inicio de turno, igual que VENTAS
        // (absenceStartMillis). Antes se devolvía el primer turno
        // siempre que existiera, aunque fuera anterior a la creación,
        // y los días entre ambos contaban como falta en SeneAdmin y
        // como "no tenía registro" en VENTAS. Solo si no se conoce
        // ninguna de las dos fechas se usa el primer día guardado de
        // este perfil como evidencia; si tampoco hay, "" (sin registro).
        val firstShift=isoDate(p.firstShiftAt)
        val created=isoDate(p.createdAt)
        if(firstShift.isNotBlank()&&created.isNotBlank())return maxOf(firstShift,created)
        if(firstShift.isNotBlank())return firstShift
        if(created.isNotBlank())return created
        return isoDate(earliestAttendanceDay)
    }

    /** Lo mismo, leyendo el primer día guardado de este perfil. */
    private fun faltaStartDate(c:Context,p:Profile):String {
        return faltaStartDate(p,earliestAttendanceDay(c,p.id))
    }

    /** Primer día guardado de un trabajador en attendance_days ("" si no hay). Solo su id. */
    private fun earliestAttendanceDay(c:Context,profileId:String):String {
        val worker=try{JSONObject(prefs(c).getString("attendance_days","{}")?:"{}").optJSONObject(profileId)}catch(_:Exception){null}?:return ""
        var earliest=""
        val keys=worker.keys()
        while(keys.hasNext()){
            val key=keys.next()
            if(key.length==10&&(earliest.isBlank()||key<earliest))earliest=key
        }
        return earliest
    }

    private fun scheduledDayCount(start:String,end:String,workDays:String):Int {
        if(start.isBlank()||end.isBlank()||start>end)return 0
        val names=workDays.split(Regex("[,;|]")).map{it.trim().lowercase(Locale("es","MX"))
            .replace("á","a").replace("é","e").replace("í","i").replace("ó","o").replace("ú","u")}
            .filter{it.isNotBlank()}.toSet()
        if(names.isEmpty())return 0
        val calendar=try{Calendar.getInstance().apply{time=SimpleDateFormat("yyyy-MM-dd",Locale.US).apply{isLenient=false}.parse(start)?:return 0}}catch(_:Exception){return 0}
        val last=try{SimpleDateFormat("yyyy-MM-dd",Locale.US).apply{isLenient=false}.parse(end)?:return 0}catch(_:Exception){return 0}
        var count=0
        while(!calendar.time.after(last)){
            val day=when(calendar.get(Calendar.DAY_OF_WEEK)){
                Calendar.MONDAY->"lunes";Calendar.TUESDAY->"martes";Calendar.WEDNESDAY->"miercoles"
                Calendar.THURSDAY->"jueves";Calendar.FRIDAY->"viernes";Calendar.SATURDAY->"sabado";else->"domingo"
            }
            if(day in names)count++
            calendar.add(Calendar.DAY_OF_YEAR,1)
        }
        return count
    }

    private fun syncUnrecordedAbsences(c:Context,p:Profile,periodEnd:String,periodStart:String) {
        if(payrolls(c,p.id).any{it.period==periodEnd&&it.status=="PAGADA"})return
        val effective=faltaStartDate(c,p)
        // Sin fecha conocida ni evidencia, no se cuenta ninguna falta:
        // esos días no son falta, son sin registro.
        val start=if(effective.isBlank())"" else if(effective>periodStart)effective else periodStart
        val today=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
        val yesterday=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Calendar.getInstance().apply{add(Calendar.DAY_OF_YEAR,-1)}.time)
        val end=if(today<=periodEnd) minOf(periodEnd,yesterday) else periodEnd
        val scheduled=p.workDays.split(Regex("[,;|]")).map{it.trim().lowercase(Locale("es","MX"))
            .replace("á","a").replace("é","e").replace("í","i").replace("ó","o").replace("ú","u")}
            .filter{it.isNotBlank()}.toSet()
        val worker=try{JSONObject(prefs(c).getString("attendance_days","{}")?: "{}").optJSONObject(p.id)?:JSONObject()}catch(_:Exception){JSONObject()}
        var missing=0
        if(start.isNotBlank()&&start<=end&&scheduled.isNotEmpty()){
            val cal=Calendar.getInstance().apply{time=SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(start)?:return}
            val last=SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(end)?:return
            while(!cal.time.after(last)){
                val day=when(cal.get(Calendar.DAY_OF_WEEK)){
                    Calendar.MONDAY->"lunes";Calendar.TUESDAY->"martes";Calendar.WEDNESDAY->"miercoles"
                    Calendar.THURSDAY->"jueves";Calendar.FRIDAY->"viernes";Calendar.SATURDAY->"sabado";else->"domingo"
                }
                if(day in scheduled){
                    val key=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(cal.time)
                    val record=worker.optJSONObject(key)
                    // A1 (auditoría 2026-12-06): un día de permiso o
                    // vacaciones aprobado NO es falta: no descuenta ni
                    // se cuenta como día sin registro, aunque su status
                    // esté vacío. Sin leer exception, cada día aprobado
                    // descontaba $416.67 y además sobrescribía el
                    // conteo correcto que trae VENTAS.
                    val exception=record?.optString("exception").orEmpty()
                    if(exception=="PERMISO"||exception=="VACACIONES"){
                        // Día aprobado: no es falta.
                    }else{
                        // 2026-12-27: atendido si hay turno real o una
                        // salida huérfana (AS sin AE todavía): la huérfana
                        // no crea turno ni falta falsa; al llegar el AE
                        // se reconcilia. El status agregado solo ya no
                        // manda (un WORKED sin turnos no atendió).
                        val shifts=record?.let{shiftArray(it)}
                        val attended=shifts!=null&&(0 until shifts.length()).any{i->
                            val sh=shifts.optJSONObject(i)
                            sh!=null&&(sh.optLong("startedAt",0L)>0L||sh.optLong("closedAt",0L)>0L)
                        }
                        val status=record?.optString("status").orEmpty()
                        if(!attended&&status !in setOf("WORKING","ADMIN_CLOSED"))missing++
                    }
                }
                cal.add(Calendar.DAY_OF_YEAR,1)
            }
        }
        val daysPerWeek=scheduled.size
        val amount=0L // 2026-12-27: conteo informativo; la falta no se resta otra vez ni ocupa el 50%
        val id="attendance-absence-"+p.id+"-"+periodEnd
        val a=array(c,ENTRIES)
        val index=(0 until a.length()).firstOrNull{a.optJSONObject(it)?.optString("id")==id}
        val old=index?.let{a.optJSONObject(it)}
        val entry=JSONObject().put("id",id).put("profileId",p.id).put("type","FALTA")
            .put("date",periodEnd).put("description","Días laborales sin registro de asistencia: $missing")
            .put("amount",amount).put("payrollId",old?.optString("payrollId").orEmpty())
        if(index==null)a.put(entry)else a.put(index,entry)
        check(saveArray(c,ENTRIES,a)){"No se pudieron sincronizar las faltas de asistencia"}
    }

    /**
     * Tope de préstamos y consumos (2026-12-01): un trabajador solo puede
     * pedir prestado o consumir hasta la mitad de lo que lleva ganado
     * (devengado) hasta ahora. Todo en centavos enteros, sin decimales.
     * Si todavía no lleva nada ganado, el tope es 0: no se le permite
     * pedir prestado ni consumir.
     */
    fun loanConsumptionCapCents(accruedGrossCents: Long): Long =
        accruedGrossCents.coerceAtLeast(0L) / 2L

    /**
     * Lo que todavía puede pedir prestado o consumir en el periodo:
     * la mitad de lo devengado menos lo que ya tomó en préstamos y
     * consumos en ese periodo. Nunca negativo.
     */
    fun loanConsumptionAvailableCents(accruedGrossCents: Long, loansTakenCents: Long, consumptionsTakenCents: Long): Long =
        (loanConsumptionCapCents(accruedGrossCents) - loansTakenCents.coerceAtLeast(0L) - consumptionsTakenCents.coerceAtLeast(0L)).coerceAtLeast(0L)

    /** ¿Cabe `amountCents` en lo que todavía puede pedir prestado o consumir? */
    fun canTakeLoanOrConsumption(accruedGrossCents: Long, loansTakenCents: Long, consumptionsTakenCents: Long, amountCents: Long): Boolean =
        amountCents > 0L && amountCents <= loanConsumptionAvailableCents(accruedGrossCents, loansTakenCents, consumptionsTakenCents)

    /**
     * Descuento por faltas, redondeado POR DÍA (2026-12-01, igual que
     * VENTAS): cada día laboral sin registro vale la tarifa diaria
     * redondeada al centavo más cercano; el total nunca pasa del sueldo
     * semanal. Antes se redondeaba una sola vez sobre el total
     * (sueldo*faltas/días): con 2 días daba $833.33 y VENTAS $833.34.
     * Lógica pura, sin teléfono: se prueba sin Context.
     */
    fun absenceDeductionCents(weeklySalaryCents: Long, daysPerWeek: Int, absences: Int): Long {
        if (weeklySalaryCents <= 0L || daysPerWeek <= 0 || absences <= 0) return 0L
        val dailyCents = (weeklySalaryCents + daysPerWeek / 2) / daysPerWeek
        return (dailyCents * absences).coerceAtMost(weeklySalaryCents)
    }

    /**
     * Minutos que faltaron para completar UN día, regla canónica
     * (2026-12-01, igual que VENTAS): se suman todos los turnos del día;
     * solo un día con todos los turnos cerrados y al menos un turno real
     * (con entrada) puede descontar. Un día con un turno todavía abierto
     * da 0 (sus minutos ya cuentan como parcial del día en el devengado)
     * y un día con solo un turno huérfano (salida sin entrada) también da
     * 0: esas horas se trabajaron el día anterior. El faltante se trunca
     * a minutos enteros: menos de 1 minuto no descuenta nada. Las horas
     * de más de un día no generan faltante negativo. Lógica pura.
     */
    fun earlyExitMissingMinutes(dailyHours: Int, shifts: List<WorkedShift>): Long {
        if (dailyHours <= 0) return 0L
        if (shifts.any { it.closedAt <= 0L }) return 0L
        if (shifts.none { it.startedAt > 0L }) return 0L
        val worked = unionMillis(shifts.map { it.startedAt to it.closedAt })
        return ((dailyHours * 3600000L - worked).coerceAtLeast(0L)) / 60000L
    }

    /**
     * Descuento por cierre anticipado de UN día cerrado: los minutos que
     * faltaron ([earlyExitMissingMinutes]) a tarifa por minuto, redondeado
     * al centavo más cercano, en centavos enteros y sin Double. Cada día
     * se redondea por separado, igual que el devengado. Lógica pura.
     */
    fun earlyExitDayDeductionCents(weeklySalaryCents: Long, daysPerWeek: Int, dailyHours: Int, missingMinutes: Long): Long {
        if (weeklySalaryCents <= 0L || daysPerWeek <= 0 || dailyHours <= 0 || missingMinutes <= 0L) return 0L
        val denom = daysPerWeek.toLong() * dailyHours.toLong() * 60L
        return ((weeklySalaryCents * missingMinutes + denom / 2) / denom).coerceAtLeast(0L)
    }

    /** Neto al pagar desglosado, en centavos. */
    data class PayrollNet(val grossCents: Long, val absenceCents: Long, val earlyExitCents: Long, val loanCents: Long, val consumptionCents: Long, val netCents: Long)

    /**
     * Neto al pagar (2026-12-01, igual que VENTAS): devengado por minutos
     * realmente trabajados menos los descuentos, en orden faltas → cierre
     * anticipado → préstamo → consumo, con el tope del 50% del devengado:
     * los descuentos juntos nunca pasan de la mitad de lo realmente
     * trabajado. Un préstamo o consumo que no cabe entero queda
     * recortado: se descuenta solo hasta el tope y el resto no se cobra
     * después ni pasa a la siguiente semana; al pagar el sábado el ciclo
     * queda cerrado y el siguiente empieza en cero (decisión del dueño
     * 2026-12-01). Lógica pura, sin teléfono: se prueba sin Context.
     */
    fun payrollNetCents(grossCents: Long, absenceCents: Long, earlyExitCents: Long, loanCents: Long, consumptionCents: Long): PayrollNet {
        // Decisión del dueño 2026-12-27: falta, retardo y salida
        // anticipada se cobran UNA sola vez, dentro del bruto por
        // tiempo realmente trabajado (día faltado $0, día corto vale
        // menos). No se restan otra vez en el neto ni ocupan el tope
        // del 50%: ese tope es solo para préstamos y consumos, en ese
        // orden. Los parámetros absence/earlyExit se conservan por
        // compatibilidad de firma y se reportan en $0.
        val gross = grossCents.coerceAtLeast(0L)
        var room = gross / 2L
        val loan = loanCents.coerceAtLeast(0L).coerceAtMost(room); room -= loan
        val consumption = consumptionCents.coerceAtLeast(0L).coerceAtMost(room)
        val net = (gross - loan - consumption).coerceAtLeast(0L)
        return PayrollNet(gross, 0L, 0L, loan, consumption, net)
    }

    /**
     * Un turno guardado en attendance_days, para el tope. Es el mismo
     * dato que la asistencia de VENTAS (employeeId, date, startedAt,
     * closedAt): closedAt 0 es un turno abierto.
     */
    data class WorkedShift(val profileId: String, val date: String, val startedAt: Long, val closedAt: Long)

    /**
     * Devengado hasta ahora por minutos realmente trabajados (2026-12-01,
     * alineado con `earnedSoFarCents` de VENTAS, decisión del dueño:
     * "Lo que realmente ha trabajado.. ambas apk deben coincidir en
     * todo"). Cada día con registro vale según los minutos trabajados
     * (un día completo = sueldo semanal / días laborables; un día corto
     * vale menos; el día en curso vale los minutos hasta ahora). Las
     * faltas no generan nada y las salidas anticipadas ya vienen
     * descontadas porque el día corto vale menos. Las horas de más de
     * un día solo cuentan hasta el valor de ese día, y el total nunca
     * pasa del sueldo semanal. Un turno abierto (sin cierre) cuenta
     * hasta ahora, nunca más; un registro solo con cierre y sin entrada
     * no aporta nada, porque no se sabe cuánto se trabajó.
     * Lógica pura, sin teléfono: se prueba sin Context.
     * La usa la revisión del tope al aplicar PR/CO y la nómina al pagar
     * ([createOrGetPayroll], 2026-12-01): el devengado de nómina es este
     * mismo, por minutos realmente trabajados, igual que VENTAS.
     */
    /** Milisegundos de la unión de intervalos [inicio, fin): los
     * turnos traslapados no suman dos veces el mismo tiempo. Pura. */
    fun unionMillis(intervals: List<Pair<Long, Long>>): Long {
        val valid = intervals.filter { it.first > 0L && it.second > it.first }.sortedBy { it.first }
        var total = 0L
        var curStart = 0L
        var curEnd = 0L
        for ((start, end) in valid) {
            if (curEnd == 0L || start > curEnd) {
                if (curEnd > curStart) total += curEnd - curStart
                curStart = start; curEnd = end
            } else if (end > curEnd) {
                curEnd = end
            }
        }
        if (curEnd > curStart) total += curEnd - curStart
        return total
    }

    fun earnedSoFarCents(weeklySalaryCents: Long, workDays: Int, dailyHours: Int, profileId: String, shifts: List<WorkedShift>, periodStartMillis: Long, nowMillis: Long): Long {
        if (weeklySalaryCents <= 0L || workDays <= 0 || dailyHours <= 0 || profileId.isBlank()) return 0L
        if (nowMillis <= periodStartMillis) return 0L
        val dayMillis = dailyHours * 3600000L
        val weekMillis = workDays.toLong() * dayMillis
        // Decisión del dueño 2026-12-27:
        // - Turno olvidado (abierto): acredita hasta el tope de la
        //   jornada, sin descuento extra.
        // - Traslapados: se unen los intervalos, no se suma dos veces.
        // - Medianoche / fin de ciclo: el intervalo se recorta al
        //   periodo [periodStartMillis, nowMillis]; la parte que cruza
        //   al ciclo siguiente se acredita en ese ciclo (su llamada
        //   recorta desde su inicio), no se pierde. Un turno vale como
        //   máximo una jornada en total entre los dos ciclos.
        val byDate = mutableMapOf<String, MutableList<Pair<Long, Long>>>()
        for (r in shifts) {
            if (r.profileId != profileId || r.startedAt <= 0L) continue
            val rawEnd = if (r.closedAt > 0L) r.closedAt else nowMillis
            val cappedEnd = minOf(rawEnd, r.startedAt + dayMillis, nowMillis)
            val start = maxOf(r.startedAt, periodStartMillis)
            if (cappedEnd <= start) continue
            val attribution = if (r.startedAt >= periodStartMillis) r.date
                else SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(periodStartMillis))
            byDate.getOrPut(attribution) { mutableListOf() }.add(start to cappedEnd)
        }
        var total = 0L
        for ((_, intervals) in byDate) {
            val millis = unionMillis(intervals).coerceAtMost(dayMillis)
            total += ((weeklySalaryCents * millis + weekMillis / 2) / weekMillis)
        }
        return total.coerceAtMost(weeklySalaryCents)
    }

    /** Turnos guardados de un trabajador en attendance_days, para el tope. */
    private fun workedShifts(c: Context, profileId: String): List<WorkedShift> {
        val worker = try { JSONObject(prefs(c).getString("attendance_days", "{}") ?: "{}").optJSONObject(profileId) } catch (_: Exception) { null } ?: return emptyList()
        val out = mutableListOf<WorkedShift>()
        val keys = worker.keys()
        while (keys.hasNext()) {
            val day = keys.next()
            val record = worker.optJSONObject(day) ?: continue
            val shifts = shiftArray(record)
            for (i in 0 until shifts.length()) {
                val shift = shifts.optJSONObject(i) ?: continue
                out.add(WorkedShift(profileId, day, shift.optLong("startedAt", 0L), shift.optLong("closedAt", 0L)))
            }
        }
        return out
    }

    // computeAccruedGross se eliminó 2026-12-01: contaba los días
    // laborales transcurridos como días completos aunque no hubiera
    // registro, sumaba horas extra por encima del día y el turno
    // abierto valía $0. La nómina al pagar ahora usa [earnedSoFarCents]
    // (minutos realmente trabajados, igual que VENTAS); nadie más la
    // usaba.


    /**
     * ¿Es un resto acarreado de una semana anterior? Las versiones
     * anteriores guardaban el resto que no cupo en el tope como un
     * movimiento con id "carry-..." para cobrarlo la semana siguiente.
     * Desde 2026-12-01 nada pasa a la siguiente semana (decisión del
     * dueño): esos restos viejos ya no se descuentan en ninguna nómina
     * ni cuentan para el tope. Lógica pura, sin teléfono.
     */
    fun isCarriedOverRemainder(entryId: String): Boolean =
        entryId.startsWith("carry-")

    /** Préstamos y consumos ya tomados en una semana, sin contar lo ya pagado.
     * [selfRequestId] es la solicitud que se está decidiendo (o reintentando):
     * su propio descuento huérfano —de un intento anterior cuyo último
     * guardado falló (M21)— no se cuenta dos veces, y su propia reserva
     * pendiente tampoco (M13). */
    fun loansConsumptionsTakenInPeriod(c:Context,profileId:String,periodWeek:String,selfRequestId:String?=null):Pair<Long,Long> {
        val p=profile(c,profileId)?:return 0L to 0L
        val paidPayrollIds=payrolls(c,profileId).filter{it.status=="PAGADA"}.map{it.id}.toSet()
        val effectiveStart=payrollStartDate(p)
        var loans=0L
        var consumptions=0L
        for(entry in entries(c,profileId)){
            // Un resto viejo con id "carry-..." ya no cuenta: desde
            // 2026-12-01 nada pasa a la siguiente semana.
            if(isCarriedOverRemainder(entry.id))continue
            // M21: el descuento de la propia solicitud (id = id de la
            // solicitud) ya existe por un intento anterior: no se
            // cuenta otra vez en el tope, o el reintento se bloquearía
            // por tope excedido con el descuento huérfano vivo.
            if(!selfRequestId.isNullOrBlank()&&entry.id==selfRequestId)continue
            val entryDate=isoDate(entry.date)
            if(entry.payrollId in paidPayrollIds)continue
            if(effectiveStart.isNotBlank()&&(entryDate.isBlank()||entryDate<effectiveStart))continue
            if(periodForDate(entry.date,payDayNumber(p.payDay))!=periodWeek)continue
            when(entry.type){
                "PRESTAMO"->loans+=entry.amountCents
                "CONSUMO"->consumptions+=entry.amountCents
            }
        }
        // M13 (auditoría 2026-12-06): las solicitudes PENDIENTES del
        // mismo trabajador y semana también reservan tope, como hace
        // VENTAS. Sin esto se podían autorizar dos préstamos que
        // juntos superan el 50% y el segundo quedaba recortado sin
        // aviso. Una solicitud pendiente que ya tiene su descuento
        // guardado (huérfano de un intento anterior) no se reserva:
        // su descuento ya se contó arriba como movimiento.
        val entryIds=entries(c,profileId).map{it.id}.toSet()
        for(request in requests(c,profileId)){
            if(request.status!="PENDING")continue
            if(request.type !in setOf("PRESTAMO","CONSUMO"))continue
            if(!selfRequestId.isNullOrBlank()&&request.id==selfRequestId)continue
            if(request.id in entryIds)continue
            if(periodForDate(request.date,payDayNumber(p.payDay))!=periodWeek)continue
            when(request.type){
                "PRESTAMO"->loans+=request.amountCents
                "CONSUMO"->consumptions+=request.amountCents
            }
        }
        return loans to consumptions
    }

    /**
     * ¿Puede este trabajador tomar `amountCents` en préstamo o consumo a
     * la fecha del evento? False si no hay perfil, si el perfil no tiene
     * sueldo, horas o días laborales, si todavía no lleva nada ganado o
     * si el monto supera lo disponible (mitad del devengado menos lo ya
     * tomado en el periodo).
     *
     * El devengado aquí es por minutos realmente trabajados, igual que
     * VENTAS ([earnedSoFarCents], 2026-12-01): un día sin registro vale
     * $0, un día corto vale menos y el turno abierto vale los minutos
     * hasta ahora. Las faltas y los cierres anticipados ya vienen
     * restados dentro de ese devengado. La nómina al pagar usa este mismo
     * devengado desde 2026-12-01 ([createOrGetPayroll]) y el mismo orden
     * de descuentos; el resto que no cupo en el tope no pasa a la
     * siguiente semana: al pagar, el ciclo queda cerrado y el siguiente
     * empieza en cero (decisión del dueño 2026-12-01).
     */
    fun canTakeLoanOrConsumptionNow(c:Context,profileId:String,amountCents:Long,eventDate:String,selfRequestId:String?=null):Boolean {
        if(amountCents<=0L)return false
        val p=profile(c,profileId)?:return false
        if(p.weeklySalaryCents<=0L||p.hours !in 1..24||p.workDays.isBlank()||p.payDay.isBlank())return false
        val day=isoDate(eventDate).takeIf{it.length==10}?:return false
        val week=periodForDate(day,payDayNumber(p.payDay))
        if(week.isBlank())return false
        val weekStart=try{val d=SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(week)!!;Calendar.getInstance().apply{time=d;add(Calendar.DAY_OF_YEAR,-6)}.let{SimpleDateFormat("yyyy-MM-dd",Locale.US).format(it.time)}}catch(_:Exception){week}
        val effectiveStart=payrollStartDate(p)
        val payableStart=if(effectiveStart.isBlank()||effectiveStart<weekStart)weekStart else effectiveStart
        val payableDays=scheduledDayCount(payableStart,week,p.workDays)
        if(payableDays<=0)return false
        val configuredDays=p.workDays.split(Regex("[,;|]")).map{it.trim().lowercase(Locale("es","MX"))
            .replace("á","a").replace("é","e").replace("í","i").replace("ó","o").replace("ú","u")}
            .filter{it.isNotBlank()}.distinct().size
        // Devengado por minutos realmente trabajados, igual que VENTAS:
        // el periodo empieza el primer día de la semana (weekStart), como
        // en VENTAS; la asistencia anterior a la creación del perfil no
        // existe (el perfil se crea antes del primer turno y al darlo de
        // baja se borra su asistencia), así que nada anterior se cuela.
        // La hora de referencia es la de aplicación (el evento llega al
        // instante por push); si se reintenta después, el devengado crece
        // con los minutos realmente trabajados hasta ese momento, igual
        // que si el trabajador pidiera en ese momento en VENTAS.
        val weekStartMillis=try{SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(weekStart)?.time?:return false}catch(_:Exception){return false}
        // M3 (auditoría 2026-12-07): el devengado suma el mismo crédito
        // de goce que usa la nómina (paidTimeOffCreditCents, igual que
        // VENTAS en capacity/earnedSoFarCents): sin él, un préstamo que
        // VENTAS permite pedir se rechaza aquí por tope. El total nunca
        // pasa del sueldo semanal, igual que en la nómina.
        // 2026-12-27: el devengado se corta al fin de ESTA semana:
        // autorizar en la semana siguiente una solicitud de una semana
        // vieja no pagada ya no suma turnos de la semana nueva.
        val weekEndMillis=try{SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(week)?.time?.plus(86399999L)?:System.currentTimeMillis()}catch(_:Exception){System.currentTimeMillis()}
        val accrued=(earnedSoFarCents(p.weeklySalaryCents,configuredDays,p.hours,profileId,workedShifts(c,profileId),weekStartMillis,minOf(System.currentTimeMillis(),weekEndMillis))+paidTimeOffCreditCents(c,p,weekStart,week,configuredDays)).coerceAtMost(p.weeklySalaryCents)
        val taken=loansConsumptionsTakenInPeriod(c,profileId,week,selfRequestId)
        return canTakeLoanOrConsumption(accrued,taken.first,taken.second,amountCents)
    }

    fun createOrGetPayroll(c:Context,profileId:String):Payroll{
        val p=profile(c,profileId)?:throw IllegalStateException("Perfil no encontrado")
        val today=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
        val week=periodForDate(today,payDayNumber(p.payDay))
        if(week.isBlank())throw IllegalStateException("Configura un día de pago válido")
        return createOrGetPayrollForPeriod(c,profileId,week)
    }

    /** Día `yyyy-MM-dd` movido deltaDays días ("" si no es válido). */
    private fun shiftDay(day:String,deltaDays:Int):String {
        return try{
            val parsed=SimpleDateFormat("yyyy-MM-dd",Locale.US).apply{isLenient=false}.parse(day)?:return ""
            val cal=Calendar.getInstance().apply{time=parsed;add(Calendar.DAY_OF_YEAR,deltaDays)}
            SimpleDateFormat("yyyy-MM-dd",Locale.US).format(cal.time)
        }catch(_:Exception){""}
    }

    /**
     * A2 (auditoría 2026-12-06) + A6 (2026-12-27): reconstruye las
     * nóminas pendientes de las semanas cerradas sin límite de 8
     * semanas (toda semana con evidencia). Sin esto, si el dueño abre
     * Nómina por primera vez el
     * domingo, la semana cerrada (por ejemplo periodo 2026-12-05,
     * $1,883.35) no existe nunca y sus préstamos/consumos aprobados
     * no se descuentan en ninguna nómina. Las semanas ya pagadas no
     * se tocan y las semanas sin nada que pagar no se crean.
     */
    fun reconstructClosedPendingPayrolls(c:Context,profileId:String):List<Payroll> {
        val p=profile(c,profileId)?:return emptyList()
        val today=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
        val currentWeek=periodForDate(today,payDayNumber(p.payDay))
        if(currentWeek.isBlank())return emptyList()
        // A6 (auditoría 2026-12-27): ya no hay límite de 8 semanas.
        // Se revisan las últimas 8 como antes y además TODA semana
        // cerrada con evidencia guardada (movimientos, solicitudes,
        // asistencia o nómina pendiente ya creada), por vieja que sea:
        // una pendiente mayor de 8 semanas sigue viéndose y se puede
        // confirmar. No se inventan semanas sin evidencia.
        val candidates=sortedSetOf<String>()
        var period=currentWeek
        for(i in 1..8){
            period=shiftDay(period,-7)
            if(period.isBlank())break
            candidates.add(period)
        }
        val payDay=payDayNumber(p.payDay)
        fun addEvidenceDate(date:String){
            val d=isoDate(date)
            if(d.length!=10)return
            val per=periodForDate(d,payDay)
            if(per.isNotBlank()&&per<currentWeek)candidates.add(per)
        }
        entries(c,profileId).forEach{addEvidenceDate(it.date)}
        requests(c,profileId).forEach{addEvidenceDate(it.date)}
        payrolls(c,profileId).filter{it.status!="PAGADA"}.forEach{
            if(it.period.isNotBlank()&&it.period<currentWeek)candidates.add(it.period)
        }
        try{
            val worker=JSONObject(prefs(c).getString("attendance_days","{}")?:"{}")
                .optJSONObject(profileId)
            if(worker!=null){
                val keys=worker.keys()
                while(keys.hasNext())addEvidenceDate(keys.next())
            }
        }catch(_:Exception){}
        val out=mutableListOf<Payroll>()
        for(candidate in candidates.sortedDescending()){
            if(payrolls(c,profileId).any{it.period==candidate&&it.status=="PAGADA"})continue
            val computed=try{createOrGetPayrollForPeriod(c,profileId,candidate,createIfEmpty=false)}catch(_:Exception){null}?:continue
            // También una semana con bruto $0 y préstamo/consumo
            // aprobado aparece: hay descuento que liquidar.
            if(computed.grossCents>0L||computed.loanCents>0L||computed.consumptionCents>0L)out.add(computed)
        }
        return out
    }

    /**
     * Crédito por días con goce de sueldo de una semana (orden del
     * dueño 2026-12-06: el patrón elige con o sin goce al aprobar
     * cada permiso o vacación; antes, M15 de la auditoría, las
     * vacaciones siempre se pagaban por ley federal y el permiso
     * nunca). Cada día con excepción PERMISO o VACACIONES, en día
     * laboral, sin turno trabajado ese día y marcado con goce,
     * acredita la tarifa diaria (igual que el descuento por falta,
     * pero al revés). Sin el dato guardado (días viejos), las
     * vacaciones se pagan y los permisos no, como antes.
     */
    /** M20: el goce solo acredita hasta hoy (igual que VENTAS), nunca días futuros. */
    fun paidTimeOffThrough(weekEnd:String,today:String):String =
        if(today.isNotBlank()&&today<weekEnd)today else weekEnd

    private fun paidTimeOffCreditCents(c:Context,p:Profile,weekStart:String,weekEnd:String,configuredDays:Int):Long {
        // M20: en la semana en curso, un permiso/vacación con goce de
        // un día futuro todavía no acredita (VENTAS solo cuenta hasta
        // hoy; el día de hoy sí cuenta completo, como antes).
        val todayStr=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
        val through=paidTimeOffThrough(weekEnd,todayStr)
        if(p.weeklySalaryCents<=0L||configuredDays<=0)return 0L
        val dailyCents=absenceDeductionCents(p.weeklySalaryCents,configuredDays,1)
        if(dailyCents<=0L)return 0L
        val scheduled=p.workDays.split(Regex("[,;|]")).map{it.trim().lowercase(Locale("es","MX"))
            .replace("á","a").replace("é","e").replace("í","i").replace("ó","o").replace("ú","u")}
            .filter{it.isNotBlank()}.toSet()
        if(scheduled.isEmpty())return 0L
        val worker=try{JSONObject(prefs(c).getString("attendance_days","{}")?:"{}").optJSONObject(p.id)?:JSONObject()}catch(_:Exception){JSONObject()}
        var days=0
        var day=weekStart
        while(day.isNotBlank()&&day<=through){
            val cal=try{Calendar.getInstance().apply{time=SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(day)!!}}catch(_:Exception){break}
            val dayName=when(cal.get(Calendar.DAY_OF_WEEK)){
                Calendar.MONDAY->"lunes";Calendar.TUESDAY->"martes";Calendar.WEDNESDAY->"miercoles"
                Calendar.THURSDAY->"jueves";Calendar.FRIDAY->"viernes";Calendar.SATURDAY->"sabado";else->"domingo"
            }
            if(dayName in scheduled){
                val record=worker.optJSONObject(day)
                val exception=record?.optString("exception").orEmpty()
                if(exception=="PERMISO"||exception=="VACACIONES"){
                    // Sin el dato guardado (días viejos): las
                    // vacaciones se pagan y los permisos no.
                    val paid=if(record?.has("exceptionPaid")==true) record.optBoolean("exceptionPaid") else exception=="VACACIONES"
                    if(paid){
                        val shifts=shiftArray(record)
                        val worked=(0 until shifts.length()).any{shifts.optJSONObject(it)?.optLong("startedAt",0L)?.let{it>0L}?:false}
                        if(!worked)days++
                    }
                }
            }
            day=shiftDay(day,1)
        }
        return dailyCents*days
    }

    /**
     * Nómina de un periodo semanal dado (A2/A3): el periodo es el
     * día de pago que cierra esa semana, no siempre la semana en
     * curso. Así se puede reconstruir y recalcular la nómina de una
     * semana cerrada con los datos de esa semana. Si
     * [createIfEmpty] es falso y la semana no tiene nada que pagar
     * (sin devengado ni descuentos) y no existe registro, se calcula
     * pero no se guarda.
     */
    fun createOrGetPayrollForPeriod(c:Context,profileId:String,periodEnd:String,createIfEmpty:Boolean=true):Payroll{
        val currentProfile=profile(c,profileId)?:throw IllegalStateException("Perfil no encontrado")
        // A7: si la semana ya cerró y tiene foto de configuración, se
        // calcula con ESA foto (sueldo/días/horas/día de pago de
        // entonces), no con la configuración de hoy. Los datos que
        // lleguen tarde de esa semana sí se siguen sumando.
        val todayForSnapshot=SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date())
        val existingSnapshot=payrolls(c,profileId).firstOrNull{it.period==periodEnd}
        val p=if(periodEnd<todayForSnapshot&&existingSnapshot!=null&&
            existingSnapshot.snapshotSalaryCents>0L&&existingSnapshot.snapshotHours in 1..24&&
            existingSnapshot.snapshotWorkDays.isNotBlank()&&existingSnapshot.snapshotPayDay.isNotBlank()){
            currentProfile.copy(
                weeklySalaryCents=existingSnapshot.snapshotSalaryCents,
                workDays=existingSnapshot.snapshotWorkDays,
                hours=existingSnapshot.snapshotHours,
                payDay=existingSnapshot.snapshotPayDay
            )
        }else currentProfile
        require(p.name.isNotBlank()) { "Falta el nombre del trabajador" }
        val phoneDigits = p.phone.filter{it.isDigit()}
        require(phoneDigits.isEmpty() || phoneDigits.length in 10..15) { "Configura el celular del trabajador antes de generar la nómina" }
        require(p.weeklySalaryCents>0L) { "El perfil todavía no tiene sueldo semanal configurado" }
        require(p.hours in 1..24) { "Configura las horas de jornada antes de generar la nómina" }
        require(p.workDays.isNotBlank()) { "Configura los días laborales antes de generar la nómina" }
        val payDay = when (p.payDay.trim().lowercase(Locale("es","MX"))) {
            "domingo" -> Calendar.SUNDAY
            "lunes" -> Calendar.MONDAY
            "martes" -> Calendar.TUESDAY
            "miércoles", "miercoles" -> Calendar.WEDNESDAY
            "jueves" -> Calendar.THURSDAY
            "viernes" -> Calendar.FRIDAY
            "sábado", "sabado" -> Calendar.SATURDAY
            else -> throw IllegalStateException("Configura un día de pago válido")
        }
        val week=periodEnd
        require(periodForDate(week,payDay)==week) { "El periodo no es un día de pago válido" }
        val weekStart=try{val d=SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(week)!!;Calendar.getInstance().apply{time=d;add(Calendar.DAY_OF_YEAR,-6)}.let{SimpleDateFormat("yyyy-MM-dd",Locale.US).format(it.time)}}catch(_:Exception){week}
        val effectiveStart=payrollStartDate(p)
        val payableStart=if(effectiveStart.isBlank()||effectiveStart<weekStart)weekStart else effectiveStart
        val payableDays=scheduledDayCount(payableStart,week,p.workDays)
        require(payableDays>0) { "Configura días laborales válidos antes de generar la nómina" }
        val configuredDays=p.workDays.split(Regex("[,;|]")).map{it.trim().lowercase(Locale("es","MX"))
            .replace("á","a").replace("é","e").replace("í","i").replace("ó","o").replace("ú","u")}
            .filter{it.isNotBlank()}.distinct().size
        // Devengado por minutos realmente trabajados (2026-12-01, igual
        // que VENTAS): el periodo empieza el primer día de la semana, como
        // en VENTAS; un día sin registro vale $0, un día corto vale menos
        // y el turno abierto vale los minutos hasta ahora. Las horas de
        // más de un día solo cuentan hasta el valor de ese día, y el total
        // nunca pasa del sueldo semanal. payableStart ya no recorta el
        // devengado: los días sin registro valen $0 solos, y VENTAS cuenta
        // desde el inicio de la semana; recortar aquí dejaría fuera turnos
        // trabajados antes de la fecha guardada del perfil (el lunes 30/11
        // de Mónica se trabajó antes de que el perfil tuviera fecha).
        val weekStartMillis=try{SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(weekStart)?.time?:0L}catch(_:Exception){0L}
        // A3: el devengado se calcula hasta el fin del periodo, no
        // hasta hoy: en una semana cerrada los turnos de la semana
        // siguiente no entran, y un turno abierto vale hasta el cierre
        // del periodo. En la semana en curso el tope es ahora, como antes.
        val periodEndMillis=try{SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(week)?.time?.plus(86399999L)?:0L}catch(_:Exception){0L}
        val accruedNow=if(periodEndMillis>0L)minOf(System.currentTimeMillis(),periodEndMillis) else System.currentTimeMillis()
        val workedGross=if(weekStartMillis>0L)earnedSoFarCents(p.weeklySalaryCents,configuredDays,p.hours,profileId,workedShifts(c,profileId),weekStartMillis,accruedNow) else 0L
        // Días con goce de sueldo (orden del dueño 2026-12-06: el
        // patrón elige con o sin goce al aprobar cada permiso o
        // vacación; tarifa diaria por día con goce en día laboral).
        // El total nunca pasa del sueldo semanal.
        val accruedGross=(workedGross+paidTimeOffCreditCents(c,p,weekStart,week,configuredDays)).coerceAtMost(p.weeklySalaryCents)
        val payrollArray=array(c,PAYROLLS)
        // Sincroniza faltas desde el calendario diario antes de calcular los descuentos.
        syncUnrecordedAbsences(c,p,week,weekStart)
        val profileEntries=entries(c,profileId)
        val currentPeriodIndex=(0 until payrollArray.length()).firstOrNull {
            val item=payrollArray.optJSONObject(it)
            item != null && item.optString("profileId")==profileId && item.optString("period")==week
        }
        // Migra una nómina pendiente creada con el periodo anterior si ya tenía
        // movimientos de esta semana asociados; evita dejar un registro $0 duplicado.
        val legacyPendingIndex=if(currentPeriodIndex!=null)null else (0 until payrollArray.length()).firstOrNull { index ->
            val item=payrollArray.optJSONObject(index) ?: return@firstOrNull false
            val oldId=item.optString("id")
            item.optString("profileId")==profileId && item.optString("status")!="PAGADA" && oldId.isNotBlank() &&
                profileEntries.any { entry ->
                    entry.payrollId==oldId && isoDate(entry.date)>=weekStart && isoDate(entry.date)<=week
                }
        }
        val existingIndex=currentPeriodIndex?:legacyPendingIndex
        val existing=existingIndex?.let { payrollArray.optJSONObject(it) }
        if(existing?.optString("status")=="PAGADA") {
            return payrolls(c,profileId).first { it.period==week }
        }
        val payrollId=existing?.optString("id")?.takeIf{it.isNotBlank()}?:UUID.randomUUID().toString()
        // Las nóminas pendientes creadas por la versión anterior pueden tener
        // movimientos ligados al periodo equivocado. Se vuelven a asociar por fecha
        // al periodo semanal correcto, pero nunca se toman movimientos ya pagados.
        val paidPayrollIds=payrolls(c,profileId).filter{it.status=="PAGADA"}.map{it.id}.toSet()
        val pendingPayrollIds=payrolls(c,profileId).filter{it.status!="PAGADA"}.map{it.id}.toSet()
        val relevant=profileEntries.filter {
            val entryDate=isoDate(it.date)
            val onOrAfterStart=effectiveStart.isBlank() || entryDate.isNotBlank() && entryDate>=effectiveStart
            val belongsToPeriod=periodForDate(it.date,payDay)==week
            // Un resto viejo con id "carry-..." (de cuando el resto pasaba
            // a la siguiente semana) ya no se descuenta en esta nómina:
            // desde 2026-12-01 nada pasa a la siguiente semana.
            !isCarriedOverRemainder(it.id) && onOrAfterStart && it.payrollId !in paidPayrollIds &&
                (belongsToPeriod || it.payrollId in pendingPayrollIds && entryDate>=weekStart && entryDate<=week)
        }
        val absence=relevant.filter{it.type=="FALTA"}.sumOf{it.amountCents}
        val earlyExit=relevant.filter{it.type=="SALIDA_ANTICIPADA"}.sumOf{it.amountCents}
        val loan=relevant.filter{it.type=="PRESTAMO"}.sumOf{it.amountCents}
        val consumption=relevant.filter{it.type=="CONSUMO"}.sumOf{it.amountCents}
        // El total de descuentos nunca supera el 50% de lo realmente
        // trabajado. Tope de préstamos y consumos (2026-12-01): el préstamo
        // y el consumo ya se revisan al llegar por sync contra la mitad de
        // lo devengado por minutos realmente trabajados
        // (canTakeLoanOrConsumptionNow, igual que VENTAS), pero aquí el
        // mismo tope del 50% se reparte sobre el devengado de la nómina, en
        // orden faltas → cierre anticipado → préstamo → consumo: un préstamo
        // que al llegar cabía puede quedar recortado en nómina si las faltas
        // o los cierres anticipados se comen el tope. Ese resto no se cobra
        // después: no pasa a la siguiente semana; al pagar el sábado el
        // ciclo queda cerrado y el siguiente empieza en cero (decisión
        // del dueño 2026-12-01).
        // El orden de los descuentos no se cambió. La cuenta vive en
        // [payrollNetCents] (lógica pura, con pruebas).
        val netResult=payrollNetCents(accruedGross,absence,earlyExit,loan,consumption)
        val allowedAbsence=netResult.absenceCents
        val allowedEarlyExit=netResult.earlyExitCents
        val allowedLoan=netResult.loanCents
        val allowedConsumption=netResult.consumptionCents
        val net=netResult.netCents
        // A7: la foto se toma de la configuración efectiva de ESTE
        // cálculo. En semana en curso se refresca en cada cálculo (es
        // la foto que quedará al cerrar); en semana cerrada con foto,
        // p ya es la foto, así que se conserva tal cual.
        val payroll=Payroll(payrollId,profileId,week,accruedGross,allowedAbsence,allowedEarlyExit,allowedLoan,allowedConsumption,net,"PENDIENTE",
            existing?.optString("createdAt")?.takeIf{it.isNotBlank()}?:SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.US).format(Date()),"",0L,
            p.weeklySalaryCents,p.workDays,p.hours,p.payDay,
            existingSnapshot?.snapshotAt?.takeIf{it.isNotBlank()&&week<todayForSnapshot}
                ?:SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.US).format(Date()))
        // A2: una semana cerrada sin nada que pagar no crea registro:
        // se calcula pero no se guarda (ni se asocian movimientos).
        // Si ya existe un registro pendiente, sí se actualiza.
        val shouldSave=createIfEmpty||existingIndex!=null||accruedGross>0L||allowedAbsence>0L||allowedEarlyExit>0L||allowedLoan>0L||allowedConsumption>0L
        if(shouldSave){
            if(existingIndex==null) payrollArray.put(payrollJson(payroll)) else payrollArray.put(existingIndex,payrollJson(payroll))
            check(saveArray(c,PAYROLLS,payrollArray)){"No se pudo guardar la nómina"}
            val entryArray=array(c,ENTRIES)
            val relevantIds=relevant.map{it.id}.toSet()
            for(i in 0 until entryArray.length()){
                val item=entryArray.optJSONObject(i)?:continue
                if(item.optString("profileId")==profileId && item.optString("id") in relevantIds)
                    item.put("payrollId",payrollId)
            }
            check(saveArray(c,ENTRIES,entryArray)){"No se pudieron asociar los movimientos a la nómina"}
        }
        // 2026-12-27: si VENTAS ya pagó esta semana (NP entrante,
        // quizá antes de que existiera el perfil/nómina aquí), la
        // nómina queda PAGADA con ese NET conciliado y no se vuelve
        // a pagar en SeneAdmin.
        val npNet=paidNetFromSyncNp(c,profileId,week)
        if(npNet!=null&&npNet>=0L){
            if(shouldSave&&markPaid(c,payrollId,npNet,fromSync=true)){
                return payrolls(c,profileId).firstOrNull{it.period==week}?:payroll.copy(status="PAGADA",netCents=npNet,deliveredCents=npNet)
            }
            if(!shouldSave){
                // Semana sin registro guardado pero ya pagada en
                // VENTAS: se devuelve como pagada para no ofrecerla.
                return payroll.copy(status="PAGADA",netCents=npNet,deliveredCents=npNet)
            }
        }
        return payroll
    }
    private fun periodForDate(value:String,payDay:Int):String {
        val date = try { SimpleDateFormat("yyyy-MM-dd",Locale.US).apply { isLenient=false }.parse(value) } catch (_:Exception) { null } ?: return ""
        val cal = Calendar.getInstance().apply { time = date }
        val delta=(payDay-cal.get(Calendar.DAY_OF_WEEK)+7)%7
        cal.add(Calendar.DAY_OF_YEAR,delta)
        return SimpleDateFormat("yyyy-MM-dd",Locale.US).format(cal.time)
    }
    private fun payrollJson(p:Payroll)=JSONObject().put("id",p.id).put("profileId",p.profileId).put("period",p.period)
        .put("gross",p.grossCents).put("absence",p.absenceCents).put("earlyExit",p.earlyExitCents).put("loan",p.loanCents).put("consumption",p.consumptionCents)
        .put("net",p.netCents).put("status",p.status).put("createdAt",p.createdAt).put("paidAt",p.paidAt).put("delivered",p.deliveredCents)
        .put("snapSalary",p.snapshotSalaryCents).put("snapWorkDays",p.snapshotWorkDays)
        .put("snapHours",p.snapshotHours).put("snapPayDay",p.snapshotPayDay).put("snapAt",p.snapshotAt)

    /** Neto ya pagado en VENTAS según el log de NP entrantes para
     * este trabajador y periodo, o null si no hay NP. 2026-12-27. */
    fun paidNetFromSyncNp(c:Context,profileId:String,period:String):Long? {
        return try {
            val log=SeneSyncStore.readLog(c,SeneSyncStore.LOG_PAYROLL_PAYMENTS)
            var found:Long?=null
            for(i in 0 until log.length()){
                val row=log.optJSONObject(i)?:continue
                if(row.optString("employeeId")==profileId&&row.optString("period")==period)
                    found=row.optLong("netCents")
            }
            found
        } catch(_:Exception){ null }
    }
    /** 2026-12-27: el sábado de cierre se puede pagar ese mismo
     * día (igual que VENTAS muestra el neto), no hasta el domingo. */
    fun payrollPayableOn(period:String,today:String):Boolean =
        period.isNotBlank()&&today.isNotBlank()&&period<=today

    fun markPaid(c:Context,payrollId:String,deliveredCents:Long,fromSync:Boolean=false):Boolean{
        // M8: con licencia no vigente no se paga desde SeneAdmin; un
        // pago que ya hizo VENTAS y llega por sync sí se anota.
        if(!fromSync&&LicenseGate.isReadOnly(c))return false
        if(deliveredCents<0)return false
        val a=array(c,PAYROLLS);var found=false
        for(i in 0 until a.length()){val o=a.optJSONObject(i)?:continue;if(o.optString("id")==payrollId){
            // Sin restricción de día de pago (decisión del dueño
            // 2026-12-06): una nómina pendiente se puede pagar
            // cualquier día, también después de que cerró su ciclo.
            // Solo la confirmación real del pago la marca PAGADA.
            // 2026-12-27: semana ya pagada no se vuelve a pagar, ni
            // en local ni por un NP entrante repetido.
            if(o.optString("status")=="PAGADA")return false
            // Al pagar el sábado el ciclo queda cerrado: el resto de
            // préstamo o consumo que no cupo en el tope del 50% no se cobra
            // después ni pasa a la siguiente semana; el siguiente ciclo
            // empieza en cero (decisión del dueño 2026-12-01).
            o.put("status","PAGADA").put("paidAt",SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.US).format(Date())).put("delivered",deliveredCents)
            // NP entrante: el NET que pagó VENTAS es el neto
            // conciliado de esta semana en las dos apps.
            if(fromSync)o.put("net",deliveredCents)
            found=true;break
        }}
        return found&&saveArray(c,PAYROLLS,a)
    }
    /** Importa órdenes cifradas recibidas desde la pantalla SOLICITA de SENE VENTAS.
     * A6 (auditoría 2026-12-06): una orden NUNCA crea un descuento
     * directo en nómina. Antes cada reporte SENE-ORDER|1 creaba un
     * movimiento sin autorización, sin estado y sin solicitud, y el
     * mismo préstamo podía descontarse dos veces (su id es distinto
     * del id del evento de la autorización normal). Ahora, como
     * mucho, crea una solicitud PENDIENTE con docId (el id del
     * préstamo en VENTAS) que pasa por la autorización normal del
     * patrón, como cualquier solicitud; si ese préstamo ya tiene
     * solicitud o ya se descontó, no se crea nada.
     */
    fun importOrder(c:Context, report:SeneReport):Boolean {
        if (!report.body.startsWith("SENE-ORDER|1")) return false
        // Las órdenes atrasadas tampoco deben resucitar perfiles eliminados ni
        // incorporarles movimientos a una nómina nueva.
        if(isDeletedProfile(c,report.workerId))return true
        val fields = report.body.lines().drop(1).mapNotNull { line ->
            val i = line.indexOf("="); if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
        }.toMap()
        val orderId = fields["ORDER_ID"].orEmpty()
        val profileId = fields["WORKER_ID"].orEmpty().ifBlank { report.workerId }
        if(isDeletedProfile(c,profileId))return true
        val type = when (fields["ORDER_TYPE"]) { "CONSUMO" -> "CONSUMO"; "PRESTAMO" -> "PRESTAMO"; else -> return false }
        val cents = fields["AMOUNT_CENTS"]?.toLongOrNull()?.takeIf { it > 0 } ?: return false
        if (orderId.isBlank()) return false
        val orderDate = isoDate(fields["DATE"].orEmpty())
        if(orderDate.length!=10)return false
        val orderDescription = fields["DESCRIPTION"].orEmpty().trim()
        // Ya descontado por cualquier vía (autorización normal o
        // reporte de cierre): no se crea solicitud ni descuento.
        val currentEntries = entries(c, profileId)
        if (currentEntries.any { it.id == orderId }) return true
        val alreadyInClosingReport = currentEntries.any { old ->
            old.type == type && old.amountCents == cents && isoDate(old.date) == orderDate &&
                orderDescription.isNotBlank() &&
                (old.description.equals(orderDescription, true) || old.description.contains(orderDescription, true))
        }
        if (alreadyInClosingReport) return true
        // Ya existe una solicitud para este mismo préstamo/consumo
        // (por sync o por otra orden): no se duplica. El docId es el
        // id del préstamo en VENTAS, el mismo que usa la decisión.
        val existingRequests = requests(c, profileId)
        if (existingRequests.any { it.docId == orderId && it.type == type }) return true
        if (existingRequests.any { it.id == "order-$orderId" }) return true
        val name = fields["WORKER_NAME"].orEmpty().ifBlank { profileId }
        val old = profile(c, profileId)
        if (old == null) upsertProfile(c, Profile(profileId, name, "", 0L, "", "", 0))
        // Solo solicitud PENDIENTE: sin descuento hasta que el patrón
        // la autorice (decideLocalRequest) y sin avisar a VENTAS
        // antes de eso. El id es propio de la orden, distinto del id
        // del evento sync, para que nunca se confunda con él.
        // Un consumo viejo puede no traer código ni cantidad: la
        // solicitud se crea igual y queda visible para decidir; al
        // autorizar, el descuento se crea y el inventario local solo
        // se baja si se conoce el producto (M23: el producto ya salió
        // del inventario de VENTAS al pedirlo).
        val productCode = fields["PRODUCT_CODE"].orEmpty().trim()
        val quantity = fields["QUANTITY"]?.toIntOrNull() ?: 0
        return upsertServerRequest(c, Request(
            id = "order-$orderId", profileId = profileId, type = type,
            date = orderDate, description = orderDescription,
            amountCents = cents, productCode = productCode, quantity = quantity,
            status = "PENDING", docId = orderId
        ))
    }

    fun isPayDay(p:Profile):Boolean{
        val expected=when(p.payDay.trim().lowercase(Locale("es","MX"))) {
            "domingo"->Calendar.SUNDAY
            "lunes"->Calendar.MONDAY
            "martes"->Calendar.TUESDAY
            "miércoles","miercoles"->Calendar.WEDNESDAY
            "jueves"->Calendar.THURSDAY
            "viernes"->Calendar.FRIDAY
            "sábado","sabado"->Calendar.SATURDAY
            else->return false
        }
        return Calendar.getInstance().get(Calendar.DAY_OF_WEEK)==expected
    }
    // F-34 (resto): el texto se forma desde centavos enteros, sin Double;
    // se conserva el separador de miles y el negativo como "$-5.00" (la
    // diferencia de caja puede ser negativa y sí se muestra).
    fun money(cents:Long):String{val neg=cents<0;val a=if(neg)-cents else cents;return "$"+(if(neg)"-" else "")+String.format(Locale.US,"%,d",a/100)+"."+String.format(Locale.US,"%02d",a%100)}
}
