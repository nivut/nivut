package org.nivut.app.update

/**
 * Versión semántica simple (`MAYOR.MENOR.PARCHE`) para comparar el `tag_name` de un release de
 * GitHub (formato `v1.2.3`) con el `versionName` instalado (`1.2.3`).
 *
 * Kotlin puro, sin Android: lo prueba `ReleaseVersionTest`.
 *
 * Reglas:
 *  - Se acepta una `v`/`V` inicial y se ignora un sufijo de pre-release o metadatos
 *    (`-beta.1`, `+build5`): `v1.2.3-beta` se compara como `1.2.3`.
 *  - Faltan componentes = 0 (`v1.2` == `1.2.0`).
 *  - Cualquier otra cosa (texto, números negativos, vacío) es ilegible → `null`, y un tag
 *    ilegible NUNCA se considera más nuevo (fallar cerrado: no molestar con avisos falsos).
 */
data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {

    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""^[vV]?(\d{1,6})(?:\.(\d{1,6}))?(?:\.(\d{1,6}))?(?:[-+].*)?$""")

        fun parse(raw: String?): ReleaseVersion? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val m = PATTERN.matchEntire(text) ?: return null
            val major = m.groupValues[1].toIntOrNull() ?: return null
            val minor = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            val patch = m.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            return ReleaseVersion(major, minor, patch)
        }

        /** true solo si los dos se pueden leer y [latestTag] es estrictamente más nuevo que [installed]. */
        fun isNewer(latestTag: String?, installed: String?): Boolean {
            val latest = parse(latestTag) ?: return false
            val current = parse(installed) ?: return false
            return latest > current
        }
    }
}
