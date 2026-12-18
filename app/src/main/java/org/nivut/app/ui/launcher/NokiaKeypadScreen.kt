package org.nivut.app.ui.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Feature-phone style kiosk mode: home screen with a big clock, a 3x3 numbered menu,
 * d-pad navigation, center key to select and right soft key to go back.
 *
 * Only the interaction model of a keypad phone is reproduced (a general industry convention);
 * the icons are our own (see `NokiaIconSet`).
 *
 * State lives in the Activity, not here: physical keys arrive through `onKeyDown()`, not
 * through Compose's focus system. Bridging them with `focusRequester`/`onKeyEvent` means
 * fighting focus on every recomposition and keeping focus order equal to visual order, which
 * is where this kind of screen usually breaks. The Activity owns the selection and the
 * "in menu" flag; this composable only draws, so there is a single source of truth.
 *
 * Look: cream background (like Series 40 LCDs), monospaced clock, each app on a plain colored
 * square with a white silhouette. The selected item gets a thick dark border rather than a
 * color change: on a small, backlit screen the border stays visible and the hue does not.
 */

private val CREMA = Color(0xFFF5EFE3)
private val TINTA = Color(0xFF1E1E1E)
private val TINTA_SUAVE = Color(0xFF5B6770)
private val BARRA = Color(0xFFDCD3C2)

@Composable
fun NokiaKeypadScreen(
    apps: List<AppItem>,
    enMenu: Boolean,
    seleccion: Int,
    pagina: Int,
    hora: String,
    fecha: String,
    bateria: Int,
    touchHabilitado: Boolean,
    onAbrirMenu: () -> Unit = {},
    onVolverInicio: () -> Unit = {},
    onSeleccionarApp: (Int) -> Unit = {},
    onApagarPantalla: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CREMA)
    ) {
        BarraEstado(bateria = bateria, touchHabilitado = touchHabilitado)

        Box(modifier = Modifier.weight(1f)) {
            if (enMenu) {
                MenuApps(
                    apps = apps,
                    seleccion = seleccion,
                    pagina = pagina,
                    touchHabilitado = touchHabilitado,
                    onSeleccionarApp = onSeleccionarApp
                )
            } else {
                Inicio(
                    hora = hora,
                    fecha = fecha,
                    touchHabilitado = touchHabilitado,
                    onAbrirMenu = onAbrirMenu
                )
            }
        }

        // Soft-key bar. On a real keypad phone these labels map to the two keys under the
        // screen; on a touch device they act as visual hints and direct touch buttons.
        BarraTeclas(
            izquierda = stringResource(if (enMenu) R.string.ui_kp_open else R.string.ui_kp_menu),
            derecha = stringResource(if (enMenu) R.string.ui_kp_back else R.string.ui_kp_screen_off),
            touchHabilitado = touchHabilitado,
            onIzquierda = { if (enMenu) onSeleccionarApp(seleccion) else onAbrirMenu() },
            onDerecha = { if (enMenu) onVolverInicio() else onApagarPantalla() }
        )
    }
}

@Composable
private fun BarraEstado(bateria: Int, touchHabilitado: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(BARRA)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Filled.SignalCellularAlt,
            contentDescription = null,
            tint = TINTA,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.weight(1f))
        // When touch is off, say so explicitly instead of using an icon the user has to guess:
        // it separates "the device is stuck" from "the device is in keypad mode".
        if (!touchHabilitado) {
            Text(
                text = stringResource(R.string.ui_kp_keys_only),
                color = TINTA_SUAVE,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = "$bateria%",
            color = TINTA,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun Inicio(
    hora: String,
    fecha: String,
    touchHabilitado: Boolean,
    onAbrirMenu: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (touchHabilitado) {
                    Modifier.clickable(onClick = onAbrirMenu)
                } else Modifier
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = hora,
            color = TINTA,
            fontSize = 64.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = fecha,
            color = TINTA_SUAVE,
            fontSize = 15.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun MenuApps(
    apps: List<AppItem>,
    seleccion: Int,
    pagina: Int,
    touchHabilitado: Boolean,
    onSeleccionarApp: (Int) -> Unit
) {
    val porPagina = 9
    val desde = pagina * porPagina
    val visibles = apps.drop(desde).take(porPagina)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        // Three rows of three. The full grid is always drawn, even with missing apps, so each
        // cell number stays put across pages: on a keypad phone the position IS the shortcut.
        for (fila in 0 until 3) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                for (col in 0 until 3) {
                    val indiceEnPagina = fila * 3 + col
                    val app = visibles.getOrNull(indiceEnPagina)
                    val indiceGlobal = desde + indiceEnPagina
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        if (app != null) {
                            Casilla(
                                app = app,
                                numero = indiceEnPagina + 1,
                                seleccionada = indiceGlobal == seleccion,
                                touchHabilitado = touchHabilitado,
                                onClick = { onSeleccionarApp(indiceGlobal) }
                            )
                        }
                    }
                }
            }
            if (fila < 2) Spacer(Modifier.height(10.dp))
        }

        val paginas = if (apps.isEmpty()) 1 else ((apps.size + porPagina - 1) / porPagina)
        if (paginas > 1) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${pagina + 1} / $paginas",
                color = TINTA_SUAVE,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun Casilla(
    app: AppItem,
    numero: Int,
    seleccionada: Boolean,
    touchHabilitado: Boolean,
    onClick: () -> Unit
) {
    val nokia = NokiaIconSet.para(LocalContext.current, app.packageName, app.label)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (seleccionada) {
                    Modifier.border(3.dp, TINTA, RoundedCornerShape(8.dp))
                } else {
                    Modifier
                }
            )
            .then(
                if (touchHabilitado) {
                    Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)
                } else Modifier
            )
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(nokia.tile),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = nokia.icon,
                contentDescription = nokia.label,
                tint = Color.White,
                modifier = Modifier.size(26.dp)
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = nokia.label,
            color = TINTA,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        Text(
            text = numero.toString(),
            color = TINTA_SUAVE,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun BarraTeclas(
    izquierda: String,
    derecha: String,
    touchHabilitado: Boolean,
    onIzquierda: () -> Unit,
    onDerecha: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(BARRA)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = izquierda,
            color = TINTA,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = if (touchHabilitado) Modifier.clickable(onClick = onIzquierda).padding(4.dp) else Modifier
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = derecha,
            color = TINTA,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = if (touchHabilitado) Modifier.clickable(onClick = onDerecha).padding(4.dp) else Modifier
        )
    }
}
