package com.rescue.beacon.ui.theme

import android.content.Context
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Light or dark look. Dark is easier on the eyes at night and saves power on OLED screens. */
object ThemeState {
    private const val PREFS = "ui_prefs"
    private const val KEY = "dark"

    var dark by mutableStateOf(false)
        private set

    fun load(context: Context) {
        dark = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }

    fun set(context: Context, value: Boolean) {
        dark = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply()
    }
}

/**
 * App colours. Names are kept from the original dark design so every screen switches theme
 * automatically. [Black] stays dark in both themes: it is the text colour on coloured buttons.
 */
object Tactical {
    private val d get() = ThemeState.dark

    /** Page background. */
    val Bg get() = if (d) Color(0xFF000000) else Color(0xFFF2F2F5)
    /** Cards. */
    val Panel get() = if (d) Color(0xFF141414) else Color(0xFFFFFFFF)
    /** Secondary buttons, chips, empty bars. */
    val PanelHi get() = if (d) Color(0xFF242424) else Color(0xFFEDEDF0)
    val Text get() = if (d) Color(0xFFF5F5F5) else Color(0xFF15151A)
    val Dim get() = if (d) Color(0xFF9E9E9E) else Color(0xFF6B6B75)

    // Accents: bright in dark mode, deeper in light mode so text stays readable on white.
    val Amber get() = if (d) Color(0xFFFFB300) else Color(0xFFE68A00)
    val Green get() = if (d) Color(0xFF00E676) else Color(0xFF00A65A)
    val Red get() = if (d) Color(0xFFFF1744) else Color(0xFFE0233F)
    val Blue get() = if (d) Color(0xFF40C4FF) else Color(0xFF1F7AE0)

    /** Ink on coloured buttons: dark on bright accents, white on deeper ones. */
    val Black get() = if (d) Color(0xFF000000) else Color(0xFFFFFFFF)
}

@Composable
fun TacticalTheme(content: @Composable () -> Unit) {
    val scheme = if (ThemeState.dark) {
        darkColorScheme(
            primary = Tactical.Amber, onPrimary = Tactical.Black,
            background = Tactical.Bg, onBackground = Tactical.Text,
            surface = Tactical.Panel, onSurface = Tactical.Text,
            surfaceVariant = Tactical.PanelHi, onSurfaceVariant = Tactical.Dim,
            error = Tactical.Red,
        )
    } else {
        lightColorScheme(
            primary = Tactical.Amber, onPrimary = Tactical.Black,
            background = Tactical.Bg, onBackground = Tactical.Text,
            surface = Tactical.Panel, onSurface = Tactical.Text,
            surfaceVariant = Tactical.PanelHi, onSurfaceVariant = Tactical.Dim,
            error = Tactical.Red,
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Large pill button, at least 64 dp tall so it is easy to hit with gloves or shaky hands. */
@Composable
fun BigButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    container: Color = Tactical.Amber,
    content: Color = Tactical.Black,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 64.dp),
        shape = RoundedCornerShape(percent = 50),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = Tactical.PanelHi,
            disabledContentColor = Tactical.Dim,
        ),
    ) {
        Text(sentenceCase(text), fontSize = 19.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

/** Short words that must stay in capitals. */
private val keepUpper = setOf("SOS", "GPS", "ID", "OK", "TV", "PC", "PCS/TVS", "ON", "OFF")

/**
 * "START SURVIVOR MODE" → "Start survivor mode": calmer and easier to read than all capitals.
 * Labels already in mixed case are left alone.
 */
fun sentenceCase(text: String): String {
    if (text != text.uppercase()) return text
    var first = true
    return text.split(" ").joinToString(" ") { word ->
        val letters = word.filter { it.isLetter() }
        when {
            letters.isEmpty() -> word
            word.uppercase().trim(':', '(', ')', '.', ',') in keepUpper -> word
            first -> { first = false; word.lowercase().replaceFirstChar { it.uppercase() } }
            else -> word.lowercase()
        }.also { if (letters.isNotEmpty()) first = false }
    }.replace(" i'm ", " I'm ").replace(" i ", " I ")
}
