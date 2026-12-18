package org.nivut.app.ui.launcher

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import android.content.Context
import androidx.annotation.StringRes
import org.nivut.app.R

/**
 * Feature-phone style icon set for keypad mode.
 *
 * This does NOT copy any other launcher's or Nokia's artwork. The retro look comes from three
 * style decisions that can be reproduced with Material Icons:
 *
 *   1. A flat, thick, white silhouette on a plain colored tile (no gradients or shadows).
 *   2. A short, saturated palette reused across the whole menu.
 *   3. One icon per FUNCTION, not per app: whichever contacts app is installed, the menu
 *      shows "Contacts" with the address-book silhouette.
 *
 * To add an app, add an entry to `REGLAS`. Order matters: the FIRST match wins, so specific
 * rules go before generic ones. Keywords are compared in lowercase against both the package
 * name and the visible app label, so include Spanish, English and Hebrew variants.
 */
data class NokiaIcon(
    val label: String,
    val icon: ImageVector,
    val tile: Color
)

object NokiaIconSet {

    // Short, saturated palette; reused on purpose.
    private val VERDE = Color(0xFF2E9E4F)     // calls, phone
    private val AZUL = Color(0xFF1F6FB2)      // messages, contacts
    private val AMBAR = Color(0xFFE0952A)     // multimedia, notes
    private val ROJO = Color(0xFFC0392B)      // camera, alarm
    private val VIOLETA = Color(0xFF7A4FA3)   // gallery, music
    private val GRIS = Color(0xFF5B6770)      // tools, generic
    private val TEAL = Color(0xFF17807A)      // calendar, clock

    /** Rule definition; the label is resolved lazily so it follows the app language. */
    private class Def(@StringRes val labelRes: Int, val icon: ImageVector, val tile: Color)

    private data class Regla(
        val claves: List<String>,
        val icono: Def
    )

    /** Rules in priority order. The classic main-menu functions come first. */
    private val REGLAS: List<Regla> = listOf(
        // Nivut's own store entry goes first: its package is synthetic and must not
        // fall into a generic rule by accident.
        Regla(
            listOf("org.nivut.app.playstore"),
            Def(R.string.ui_app_store, Icons.Filled.ShoppingCart, VERDE)
        ),
        // Confined Google verification viewer.
        Regla(
            listOf("org.nivut.app.googleverify"),
            Def(R.string.ui_app_google_verify, Icons.Filled.QrCodeScanner, AMBAR)
        ),
        // Classic menu functions.
        Regla(
            listOf("dialer", "incallui", "telecom", "phone", "telefono", "tel\u00e9fono", "llamada", "marcador", "טלפון", "חיוג"),
            Def(R.string.ui_app_calls, Icons.Filled.Call, VERDE)
        ),
        Regla(
            listOf("contacts", "contactos", "people", "agenda", "אנשי קשר", "contact"),
            Def(R.string.ui_app_contacts, Icons.Filled.Contacts, AZUL)
        ),
        Regla(
            listOf("mms", "sms", "messaging", "messages", "mensaje", "mensajes", "הודעות"),
            Def(R.string.ui_app_messages, Icons.Filled.Email, AZUL)
        ),
        Regla(
            listOf("alarm", "clock", "reloj", "alarma", "deskclock", "שעון"),
            Def(R.string.ui_app_clock, Icons.Filled.AccessAlarm, TEAL)
        ),
        Regla(
            listOf("calendar", "calendario", "agenda", "לוח שנה"),
            Def(R.string.ui_app_calendar, Icons.Filled.CalendarMonth, TEAL)
        ),
        Regla(
            listOf("calculator", "calculadora", "calc", "מחשבון"),
            Def(R.string.ui_app_calculator, Icons.Filled.Calculate, GRIS)
        ),
        Regla(
            listOf("camera", "camara", "c\u00e1mara", "מצלמה"),
            Def(R.string.ui_app_camera, Icons.Filled.PhotoCamera, ROJO)
        ),
        Regla(
            listOf("gallery", "galeria", "galer\u00eda", "photos", "fotos", "image", "גלריה"),
            Def(R.string.ui_app_gallery, Icons.Filled.Image, VIOLETA)
        ),
        Regla(
            listOf("music", "musica", "m\u00fasica", "mp3", "player", "reproductor", "נגן"),
            Def(R.string.ui_app_music, Icons.Filled.MusicNote, VIOLETA)
        ),
        Regla(
            listOf("record", "grabadora", "voice", "recorder", "grabaci\u00f3n", "הקלטה"),
            Def(R.string.ui_app_recorder, Icons.Filled.Mic, AMBAR)
        ),
        Regla(
            listOf("note", "notas", "memo", "keep", "פתקים"),
            Def(R.string.ui_app_notes, Icons.Filled.Description, AMBAR)
        ),
        Regla(
            listOf("radio", "fm"),
            Def(R.string.ui_app_radio, Icons.Filled.Radio, AMBAR)
        ),
        Regla(
            listOf("flash", "linterna", "torch", "פנס"),
            Def(R.string.ui_app_flashlight, Icons.Filled.FlashlightOn, AMBAR)
        ),
        Regla(
            listOf("file", "archivo", "explorer", "documents", "קבצים"),
            Def(R.string.ui_app_files, Icons.Filled.Folder, GRIS)
        ),
        Regla(
            listOf("setting", "ajustes", "config", "הגדרות"),
            Def(R.string.ui_app_settings, Icons.Filled.Settings, GRIS)
        ),
        // Extras that a kosher phone needs.
        Regla(
            listOf("whatsapp"),
            Def(R.string.ui_app_whatsapp, Icons.Filled.Chat, VERDE)
        ),
        Regla(
            listOf("map", "waze", "gps", "navegacion", "navegaci\u00f3n"),
            Def(R.string.ui_app_maps, Icons.Filled.Map, VERDE)
        ),
        Regla(
            listOf("sidur", "siddur", "tefila", "סדור", "תפילה"),
            Def(R.string.ui_app_sidur, Icons.Filled.MenuBook, AZUL)
        ),
        Regla(
            listOf("bank", "banco", "pago", "wallet", "bit", "paybox"),
            Def(R.string.ui_app_payments, Icons.Filled.AccountBalanceWallet, VERDE)
        ),
        Regla(
            listOf("bus", "colectivo", "transporte", "subte", "train"),
            Def(R.string.ui_app_transport, Icons.Filled.DirectionsBus, AZUL)
        )
    )

    private val GENERICO = Def(R.string.ui_app_generic, Icons.Filled.Apps, GRIS)

    /**
     * Keypad-style icon for a package.
     *
     * @param conservarEtiqueta if `true`, keeps the app's real name instead of the generic
     *   function name. For classic functions (Calls, Contacts, Messages) use `false` so the
     *   menu shows "Contacts" rather than the installed contacts app's name.
     */
    fun para(context: Context, packageName: String, label: String, conservarEtiqueta: Boolean = false): NokiaIcon {
        val pkg = packageName.lowercase()
        val lbl = label.lowercase()
        val encontrada = REGLAS.firstOrNull { regla ->
            regla.claves.any { clave -> pkg.contains(clave) || lbl.contains(clave) }
        }?.icono
        return when {
            encontrada == null -> NokiaIcon(label, GENERICO.icon, GENERICO.tile)
            conservarEtiqueta -> NokiaIcon(label, encontrada.icon, encontrada.tile)
            else -> NokiaIcon(context.getString(encontrada.labelRes), encontrada.icon, encontrada.tile)
        }
    }
}
