package com.rescue.beacon.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical

enum class HelpPage(val menuLabel: String) {
    HOW_TO("📖 How to use"),
    TROUBLE("🛠 Troubleshooting"),
    ABOUT("ℹ️ About & limits"),
}

private data class Topic(val title: String, val lines: List<String>)

private fun topic(title: String, vararg lines: String) = Topic(title, lines.toList())

private val howTo = listOf(
    topic(
        "1. Getting started",
        "Turn Bluetooth on. No internet or mobile signal is needed — Airplane Mode is fine with Bluetooth on.",
        "Allow the permissions the app asks for.",
        "Use the bar at the bottom: Home, Help me, Find and Listen. The back button returns to Home.",
        "Top right: the sun/moon switch changes light and dark mode. The menu has this guide.",
    ),
    topic(
        "2. If you need help",
        "On Home or Help me, tap Send SOS now. Rescuers nearby will see you on their phone.",
        "Or tap Start with a 30-second check: it asks \"Are you okay?\" and sends SOS only if you don't answer.",
        "Lock the screen to save battery. The beacon keeps working.",
        "Tap Stop beacon when you are safe.",
    ),
    topic(
        "3. Tell rescuers how you are",
        "Under \"How are you?\" tap all that apply: Injured, Trapped, Hard to breathe.",
        "Choose how many people are with you.",
        "The phone also sends its battery level and whether it detected a fall.",
    ),
    topic(
        "4. When rescuers call your phone",
        "Your phone rings loudly, flashes and vibrates — even on silent — so rescuers can find you.",
        "Tap Silence alarm to stop it.",
        "When rescuers reach you, you will see \"You have been found\".",
    ),
    topic(
        "5. Find people who sent SOS",
        "Open Find, choose With the app, and tap Start searching.",
        "The most urgent person is at the top: Critical, High or Stable, with the reasons.",
        "The bar fills and turns red as you get closer. The distance is an estimate — walls make people seem farther away.",
        "Tap a person for actions: Make it ring, Find direction, Mark as found.",
    ),
    topic(
        "6. Make their phone ring",
        "Make it ring: 3 seconds of alarm, then 5 seconds of quiet. Listen for voices or tapping in the quiet gaps.",
        "Ring nonstop and Stop ringing are next to it.",
        "When you reach the person, tap Mark as found, then tap again to confirm. Their beacon turns off to save battery.",
        "Security test shows that fake or old commands are refused.",
    ),
    topic(
        "7. Find direction",
        "Hold the phone flat against your chest and turn slowly in a full circle (about 30 seconds).",
        "Your body blocks the signal from behind, so the arrow shows where it is strongest. Follow it.",
        "If it says Unclear, move 5–10 m and try again.",
    ),
    topic(
        "8. Find people without the app",
        "Open Find, choose Any device, and tap Start searching. Keep the screen on.",
        "First tap Hide my team's devices, with only your team nearby. Anything new after that could be a person.",
        "Choose People (default: phones, watches, earbuds), Phones, or All.",
        "The closest device is at the top. \"Possibly offline phone\" marks an iPhone that has lost signal.",
        "Tap a device to find its direction or hide it.",
    ),
    topic(
        "9. Listen for knocking",
        "Works even if the person has no phone. Open Listen and ask everyone to be quiet.",
        "Call out & listen asks the person to knock three times, then listens for 10 seconds.",
        "Two or more knocks shows \"Someone may be there\". Try again from another spot: louder means closer.",
    ),
)

private val demo = topic(
    "11. Try it with one phone (Demo mode)",
    "Menu (top right) → Demo mode. The Find page then shows three simulated people, each marked \"Demo\".",
    "Tap one: Make it ring rings this phone, Mark as found moves them to the Found list.",
    "Security test runs the real signature checks: the fake and the old command are refused.",
    "Find direction is not available for demo people, because it needs a real Bluetooth signal.",
    "Turn Demo mode off from the menu or the banner. It is always off after the app restarts.",
)

private val battery = topic(
    "10. Making the battery last",
    "SOS sends a signal 4 times a second; otherwise once a second. Below 30 % battery or with Battery Saver on, it slows down further.",
    "Lock the screen while the beacon runs.",
    "When searching, battery saver is on by default. Tap the line under the button for faster updates.",
    "Searching pauses when you leave the app and resumes when you come back.",
    "The app never keeps the phone awake on its own, except while the alarm rings (15 minutes at most).",
)

private val trouble = listOf(
    topic(
        "Nobody appears",
        "Check Bluetooth is on for both phones and the other phone shows \"SOS is on\".",
        "Android 11 or older: turn Location on.",
        "Move closer — concrete and metal block Bluetooth.",
    ),
    topic(
        "Make it ring doesn't work",
        "Move closer and try again, and check their beacon is still on.",
        "If it says \"Timestamp\", both phones' clocks must be within 5 minutes of each other.",
    ),
    topic(
        "No alarm sound",
        "Do Not Disturb set to total silence can block alarms.",
    ),
    topic(
        "Beacon stops in the background",
        "Check the \"Survivor beacon active\" notification is still there.",
        "Only if it keeps stopping: allow this app to run in the background in phone Settings → Battery.",
    ),
    topic(
        "Battery drains fast",
        "Keep battery saver on while searching and leave the app when you are not using it.",
    ),
    topic(
        "A permission was denied",
        "Open phone Settings → Apps → Vigil → Permissions and allow it.",
    ),
)

private val about = listOf(
    topic(
        "What this is",
        "An offline prototype that helps find people after disasters using Bluetooth.",
        "It does not replace emergency services. Call your emergency number whenever you can.",
    ),
    topic(
        "Limits",
        "Bluetooth reaches only short distances through rubble.",
        "Distance, direction and fall detection are estimates and can be wrong.",
        "No response does not mean nobody is there.",
        "Prototype security: the rescuer key is inside the app. A real system keeps it only on rescuers' phones.",
    ),
)

@Composable
fun HelpScreen(page: HelpPage, onClose: () -> Unit) {
    val topics = when (page) {
        HelpPage.HOW_TO -> howTo + battery + demo
        HelpPage.TROUBLE -> trouble
        HelpPage.ABOUT -> about
    }
    var open by rememberSaveable(page) { mutableStateOf<String?>(topics.first().title) }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BigButton("← BACK", onClose, container = Tactical.PanelHi, content = Tactical.Text)
        Text(page.menuLabel, color = Tactical.Amber, fontSize = 26.sp, fontWeight = FontWeight.Black)
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            topics.forEach { t ->
                val expanded = open == t.title
                Column(Modifier.clickable { open = if (expanded) null else t.title }) {
                    Panel {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(t.title, color = Tactical.Text, fontSize = 19.sp, fontWeight = FontWeight.Black,
                                modifier = Modifier.weight(1f))
                            Text(if (expanded) "▲" else "▼", color = Tactical.Amber, fontSize = 18.sp)
                        }
                        if (expanded) t.lines.forEach { line ->
                            Row(Modifier.padding(top = 6.dp)) {
                                Text("•  ", color = Tactical.Amber, fontSize = 17.sp)
                                Text(line, color = Tactical.Text, fontSize = 17.sp, lineHeight = 23.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
