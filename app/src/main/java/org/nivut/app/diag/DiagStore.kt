package org.nivut.app.diag

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * EL ARCHIVO DEL REGISTRO EN EL CELULAR y los números que lo acompañan.
 *
 * Un archivo de texto (`diag_ring.log`, un renglón por evento, ver [DiagEvent]) más unas
 * preferencias (`diag_state`) con algunos marcadores. Nunca sale del teléfono.
 *
 * ── POR QUÉ ESTÁ EN EL ALMACENAMIENTO «PROTEGIDO DEL DISPOSITIVO» ────────────────────
 * Tras un reinicio, hasta que el usuario desbloquea por primera vez, el almacenamiento
 * normal de la app (donde están las `SharedPreferences` cifradas de Nivut) NO se puede
 * leer. Justo en esa ventana pasan cosas que el dueño necesita ver («el celular se reinició
 * y Nivut no volvió»). Este registro vive en `createDeviceProtectedStorageContext`,
 * que SÍ está disponible desde el arranque. Por lo mismo NO usa `PrefsHelper`.
 *
 * ── LO QUE NO HAY QUE "SIMPLIFICAR" ──────────────────────────────────────────────────
 *  • `seq` nace del último `seq` del archivo + 1.
 *  • Antes de agregar se asegura que el archivo termine en salto de línea: un corte de
 *    energía a mitad de escritura deja una línea sin cerrar y el renglón siguiente se
 *    pegaría a ella, perdiendo los dos.
 *  • Cada escritura abre y cierra el archivo (sin buffer propio): si el proceso muere un
 *    milisegundo después, el renglón ya está en el kernel. Son decenas de renglones por día,
 *    no hay nada que optimizar acá. Solo los FATAL (el proceso se está muriendo) hacen
 *    además `fsync`.
 *  • Compactar (reescribir dejando lo más nuevo, ver [DiagRing]) usa un archivo temporal y
 *    `renameTo`: si algo falla en el medio, queda el archivo viejo intacto.
 *  • Todo está envuelto en try/catch y NUNCA lanza hacia afuera: el registro es una ayuda
 *    para diagnosticar, jamás puede ser la causa de una falla de la app. Si el disco
 *    falla 5 veces seguidas se deja de intentar en este proceso.
 */
internal object DiagStore {

    private const val FILE_NAME = "diag_ring.log"
    private const val TMP_NAME = "diag_ring.tmp"
    private const val PREFS = "diag_state"
    private const val MAX_FILE_BYTES = 160 * 1024L
    private const val MAX_IO_FAILURES = 5


    private val lock = Any()
    private var dir: File? = null
    private var prefs: SharedPreferences? = null
    private var loaded = false
    private var latestSeq = 0L
    private var lastErrorSeq = 0L
    private var fileBytes = 0L
    private var ioFailures = 0

    fun init(context: Context) {
        synchronized(lock) {
            if (dir != null) return
            try {
                val app = context.applicationContext ?: context
                val de = app.createDeviceProtectedStorageContext()
                dir = de.filesDir
                prefs = de.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            } catch (_: Throwable) {
                dir = null
                prefs = null
            }
        }
    }

    private fun file(): File? = dir?.let { File(it, FILE_NAME) }

    // ── lectura / escritura del archivo ──────────────────────────────────────────────

    /** Agrega un renglón. Devuelve su `seq`, o 0 si no se pudo. */
    fun append(at: Long, level: Char, tag: String, msg: String, count: Int, sync: Boolean): Long {
        synchronized(lock) {
            try {
                val f = file() ?: return 0L
                if (ioFailures >= MAX_IO_FAILURES) return 0L
                ensureLoadedLocked(f)
                val seq = latestSeq + 1
                val ev = DiagEvent(seq, at, level, tag, msg, count)
                val bytes = (ev.encode() + "\n").toByteArray(Charsets.UTF_8)
                FileOutputStream(f, true).use { out ->
                    out.write(bytes)
                    if (sync) out.fd.sync()
                }
                latestSeq = seq
                fileBytes += bytes.size
                if (ev.isImportant) lastErrorSeq = seq
                if (fileBytes > MAX_FILE_BYTES) compactLocked(f)
                ioFailures = 0
                return seq
            } catch (_: Throwable) {
                ioFailures++
                return 0L
            }
        }
    }

    /** Todos los renglones legibles del archivo, de más viejo a más nuevo. */
    fun readAll(): List<DiagEvent> {
        synchronized(lock) {
            return try {
                val f = file() ?: return emptyList()
                if (!f.exists()) return emptyList()
                f.bufferedReader(Charsets.UTF_8).useLines { seq -> seq.mapNotNull { DiagEvent.decode(it) }.toList() }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    fun readAfter(seq: Long): List<DiagEvent> = readAll().filter { it.seq > seq }

    fun readLast(n: Int): List<DiagEvent> = readAll().takeLast(n)

    private fun ensureLoadedLocked(f: File) {
        if (loaded) return
        var maxSeq = 0L
        var maxErr = 0L
        var bytes = 0L
        try {
            if (f.exists()) {
                bytes = f.length()
                f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val e = DiagEvent.decode(line) ?: continue
                        if (e.seq > maxSeq) maxSeq = e.seq
                        if (e.isImportant && e.seq > maxErr) maxErr = e.seq
                    }
                }
                // Si el último renglón quedó sin cerrar (corte de energía), se cierra.
                if (bytes > 0) {
                    RandomAccessFile(f, "r").use { raf ->
                        raf.seek(bytes - 1)
                        if (raf.read() != '\n'.code) {
                            FileOutputStream(f, true).use { it.write('\n'.code) }
                            bytes++
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        latestSeq = maxSeq
        lastErrorSeq = maxErr
        fileBytes = bytes
        loaded = true
    }

    private fun compactLocked(f: File) {
        try {
            val all = f.bufferedReader(Charsets.UTF_8).useLines { seq -> seq.mapNotNull { DiagEvent.decode(it) }.toList() }
            val keep = DiagRing.select(all)
            val tmp = File(f.parentFile, TMP_NAME)
            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                for (e in keep) { w.write(e.encode()); w.write("\n") }
            }
            if (tmp.renameTo(f)) {
                fileBytes = f.length()
            } else {
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    // ── marcadores varios (cursores de logcat y de cierres) ─────────────────────────

    fun getLong(key: String, def: Long = 0L): Long = synchronized(lock) { prefs?.getLong("m_$key", def) ?: def }
    fun putLong(key: String, v: Long) { synchronized(lock) { prefs?.edit()?.putLong("m_$key", v)?.apply() } }
    fun getString(key: String): String? = synchronized(lock) { prefs?.getString("m_$key", null) }
    fun putString(key: String, v: String?) { synchronized(lock) { prefs?.edit()?.putString("m_$key", v)?.apply() } }
}
