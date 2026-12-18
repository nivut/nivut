package org.nivut.app.mdm

/**
 * IsraeliAppCatalog — SUGERENCIAS LOCALES PARA LA LISTA DE INTERNET (Perfil 2).
 *
 * Lista fija, dentro del APK y sin red: el usuario toca una sugerencia (con PIN) y la
 * app pasa a la lista de internet. Solo se usan NOMBRES DE PAQUETE (la regla es por
 * app: la VPN la saca del túnel); no hay dominios inventados.
 *
 * `confident = false` marca los nombres de paquete que hay que verificar en Google Play
 * antes de confiar en ellos (están en el informe como "// verify"). Un paquete
 * equivocado no rompe nada: simplemente no coincide con ninguna app instalada y la
 * sugerencia aparece como "no instalada".
 */
object IsraeliAppCatalog {

    enum class Category { PAYMENTS, BANKS, CARDS, HEALTH, TRANSPORT, GOVERNMENT }

    data class Suggestion(
        val packageName: String,
        /** Nombre para mostrar (marca: no se traduce). */
        val label: String,
        val category: Category,
        /** `false` = paquete a verificar en Play antes de confiar. */
        val confident: Boolean
    )

    val SUGGESTIONS: List<Suggestion> = listOf(
        // Pagos
        Suggestion("com.bnhp.payments.paymentsapp", "Bit", Category.PAYMENTS, true),
        Suggestion("com.payboxapp", "PayBox", Category.PAYMENTS, false),
        Suggestion("com.pepper.ldb", "Pepper", Category.PAYMENTS, false),
        // Bancos
        Suggestion("com.ideomobile.hapoalim", "Bank Hapoalim", Category.BANKS, true),
        Suggestion("com.leumi.leumiwallet", "Bank Leumi", Category.BANKS, false),
        Suggestion("com.ideomobile.discount", "Discount Bank", Category.BANKS, true),
        Suggestion("com.MizrahiTefahot.nh", "Mizrahi-Tefahot", Category.BANKS, false),
        Suggestion("com.fibi.nativeapp", "First International (FIBI)", Category.BANKS, false),
        Suggestion("com.mercantile.nativeapp", "Mercantile", Category.BANKS, false),
        Suggestion("com.yahav.nativeapp", "Bank Yahav", Category.BANKS, false),
        // Tarjetas
        Suggestion("com.max.android", "Max", Category.CARDS, false),
        Suggestion("com.isracard.isracardapp", "Isracard", Category.CARDS, false),
        Suggestion("com.onoapps.cal4u", "Cal", Category.CARDS, false),
        // Salud (kupot holim)
        Suggestion("com.clalit.android", "Clalit", Category.HEALTH, false),
        Suggestion("com.ideomobile.maccabi", "Maccabi", Category.HEALTH, true),
        Suggestion("com.meuhedet.app", "Meuhedet", Category.HEALTH, false),
        Suggestion("com.leumit.app", "Leumit", Category.HEALTH, false),
        // Transporte
        Suggestion("com.tranzmate", "Moovit", Category.TRANSPORT, true),
        Suggestion("il.co.ravkav.ravkavonline", "Rav-Kav Online", Category.TRANSPORT, false),
        Suggestion("com.gettaxi.android", "Gett", Category.TRANSPORT, true),
        Suggestion("com.unicell.pangoandroid", "Pango", Category.TRANSPORT, true),
        Suggestion("com.cellopark.app", "Cellopark", Category.TRANSPORT, false),
        Suggestion("com.israelrail.mobile", "Israel Railways (Rakevet Israel)", Category.TRANSPORT, false),
        // Gobierno y servicios
        Suggestion("il.co.israelpost", "Israel Post (Doar Israel)", Category.GOVERNMENT, false),
        Suggestion("il.gov.mygov", "My Gov (gov.il)", Category.GOVERNMENT, false)
    )

    fun byPackage(packageName: String): Suggestion? = SUGGESTIONS.firstOrNull { it.packageName == packageName }

    /** Las que todavía no están en la lista del usuario. */
    fun notYetIn(userList: Collection<String>): List<Suggestion> {
        val set = userList.toSet()
        return SUGGESTIONS.filter { it.packageName !in set }
    }

    /** Paquetes a verificar (para el informe y el panel). */
    fun unverified(): List<Suggestion> = SUGGESTIONS.filter { !it.confident }
}
