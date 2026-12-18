package org.nivut.app.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.mdm.PlayStoreCatalog
import org.nivut.app.mdm.PlayStoreManager

/**
 * "Play Store" group of the device's own Policies tab.
 *
 * Local selector with four options (Closed, Kosher, Work, Lite); the chosen one is marked.
 * Changing it calls [PlayStoreManager.setMode], the SAME path used by the automatic profiles
 * and the end of the setup period: it saves the mode, pauses or resumes what applies and
 * updates the whitelist.
 *
 * Which apps each level brings is NOT chosen here: it comes from the catalog stored on the
 * device ([PlayStoreManager.replaceConfig]). This screen only says how many each mode opens.
 *
 * @param refreshKey changes every time the tab must re-read the state.
 * @param onChanged  called after the mode changes, so the tab re-reads itself.
 */
@Composable
fun PlayStoreModeGroup(refreshKey: Int, onChanged: () -> Unit) {
    val context = LocalContext.current
    val current = remember(refreshKey) { PlayStoreManager.mode(context) }

    val options = listOf(
        Triple(PlayStoreCatalog.MODE_CLOSED, stringResource(R.string.ui_ps_closed), stringResource(R.string.ui_ps_closed_desc)),
        Triple(PlayStoreCatalog.MODE_KOSHER, stringResource(R.string.ui_ps_kosher), stringResource(R.string.ui_ps_kosher_desc)),
        Triple(PlayStoreCatalog.MODE_WORK, stringResource(R.string.ui_ps_work), stringResource(R.string.ui_ps_work_desc)),
        Triple(PlayStoreCatalog.MODE_LITE, stringResource(R.string.ui_ps_lite), stringResource(R.string.ui_ps_lite_desc))
    )

    PolicyGroupCard(title = stringResource(R.string.ui_ps_title)) {
        Text(
            text = stringResource(R.string.ui_ps_subtitle),
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 12.sp,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { option ->
                val mode = option.first
                val selected = mode == current
                val choose: () -> Unit = {
                    if (!selected) {
                        PlayStoreManager.setMode(context, mode)
                        onChanged()
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (selected) Color(0xFFF5C438).copy(alpha = 0.14f) else Color.Transparent
                        )
                        .clickable { choose() }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = { choose() },
                        colors = RadioButtonDefaults.colors(
                            selectedColor = Color(0xFFF5C438),
                            unselectedColor = Color.White.copy(alpha = 0.6f)
                        )
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = option.second,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = option.third,
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}
