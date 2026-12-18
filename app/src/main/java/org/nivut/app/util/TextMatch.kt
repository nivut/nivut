package org.nivut.app.util

/**
 * Helpers de texto puros (sin Android) que comparten las políticas de Capa 3
 * (WhatsApp, WebView/IAB, menú de Accesibilidad).
 *
 * Antes vivían dentro de una política de una app de pagos que ya no existe; se
 * movieron acá tal cual para no duplicar el algoritmo.
 */
object TextMatch {

    /** Minúsculas sin tildes, en un solo recorrido. */
    fun plegarAcentos(cs: CharSequence): String {
        val sb = StringBuilder(cs.length)
        for (c in cs) {
            val lc = c.lowercaseChar()
            sb.append(
                when (lc) {
                    'á', 'à', 'ä', 'â', 'ã' -> 'a'
                    'é', 'è', 'ë', 'ê' -> 'e'
                    'í', 'ì', 'ï', 'î' -> 'i'
                    'ó', 'ò', 'ö', 'ô', 'õ' -> 'o'
                    'ú', 'ù', 'ü', 'û' -> 'u'
                    else -> lc
                }
            )
        }
        return sb.toString()
    }

    /**
     * Coincidencia por palabra completa: `"cupon"` no matchea dentro de otra palabra.
     */
    fun contienePalabraCompleta(pajar: String, palabra: String): Boolean {
        if (palabra.isEmpty()) return false
        var i = pajar.indexOf(palabra)
        while (i >= 0) {
            val antesOk = i == 0 || !pajar[i - 1].isLetterOrDigit()
            val fin = i + palabra.length
            val despuesOk = fin >= pajar.length || !pajar[fin].isLetterOrDigit()
            if (antesOk && despuesOk) return true
            i = pajar.indexOf(palabra, i + 1)
        }
        return false
    }
}
