package com.adamcarr.pixelapp

import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------- CarPi calls

@Composable
fun CarPiCallsSettings(tick: Int) {
    val ctx = LocalContext.current
    // Also refresh when the link or a call changes.
    var live by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val l: () -> Unit = { live++ }
        CarCalls.addListener(l)
        onDispose { CarCalls.removeListener(l) }
    }
    val key = tick + live
    val on = remember(key) { Prefs.enabled(ctx, Prefs.CARPI_CALLS) }
    val cars = remember(key) { CarCalls.pairedCars(ctx) }
    val companion = remember(key) { CarCalls.companionAllowed(ctx) }
    val otherApp = remember(key) { CarCalls.carPiLinkInstalled(ctx) }
    val phoneOk = remember(key) {
        Permissions.PHONE_PERMISSIONS.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    val askPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        live++
    }
    val pairScreen = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        live++
    }

    EnableSwitch(Prefs.CARPI_CALLS, on)
    Body(
        "Hands-free calls with CarPi in the car. CarPi shows who's calling with Accept and " +
            "Decline, and the steering-wheel buttons can answer and end calls. The call stays on " +
            "this phone and goes to the speaker when you answer from CarPi."
    )

    if (otherApp) {
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("CarPi Link is also installed", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Only one app should handle CarPi calls. Uninstall CarPi Link from this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = {
                    ctx.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${CarCalls.CARPI_LINK_PACKAGE}")))
                }) { Text("Open CarPi Link's App info") }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Status", style = MaterialTheme.typography.titleMedium)
            LabelValue("Car", if (cars.isEmpty()) "Not paired yet" else cars.joinToString())
            LabelValue("Answering", if (companion) "Full (answer, end, speaker)" else "Basic")
            LabelValue("Link", if (on) CarLinkService.status else "Off")
        }
    }

    var speakerOut by remember { mutableStateOf(CarCalls.speakerOutgoing(ctx)) }
    SwitchCard("Speaker for outgoing calls", speakerOut) {
        CarCalls.setSpeakerOutgoing(ctx, it); speakerOut = it
    }
    Body("While linked to the car, calls you make from this phone go to the speaker.")

    if (!phoneOk) {
        Button(
            onClick = { askPerms.launch(Permissions.PHONE_PERMISSIONS) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Allow phone and contacts") }
    }
    OutlinedButton(
        onClick = {
            pairWithCar(ctx) { sender -> pairScreen.launch(IntentSenderRequest.Builder(sender).build()) }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(if (cars.isEmpty()) "Pair with the car" else "Pair with the car again") }
    Body(
        "With CarPi's Bluetooth settings open (Settings > Connected devices > Pair new device), " +
            "tap Pair with the car and choose the Pi. That pairing also lets this app answer calls " +
            "and switch to the speaker."
    )

    NeededPermissions(key) {
        listOf(Permissions.phone(it), Permissions.notifications(it), Permissions.battery(it))
    }

    val events = remember(key) { CarCalls.log }
    if (events.isNotEmpty()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Recent activity", style = MaterialTheme.typography.titleMedium)
                val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.UK) }
                events.forEach { (time, message) ->
                    Row {
                        Text(
                            fmt.format(Date(time)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(76.dp),
                        )
                        Text(message, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/** Companion pairing with the watch profile, which also gives "manage ongoing calls". */
private fun pairWithCar(ctx: android.content.Context, launch: (IntentSender) -> Unit) {
    val req = AssociationRequest.Builder()
        .addDeviceFilter(BluetoothDeviceFilter.Builder().build())
        .setDeviceProfile(AssociationRequest.DEVICE_PROFILE_WATCH)
        .setSingleDevice(false)
        .build()
    val cdm = ctx.getSystemService(CompanionDeviceManager::class.java)
    try {
        cdm.associate(req, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(sender: IntentSender) = launch(sender)
            @Deprecated("Deprecated in Java")
            override fun onDeviceFound(sender: IntentSender) = launch(sender)
            override fun onAssociationCreated(info: AssociationInfo) {
                CarCalls.log("Paired with ${info.displayName ?: "the car"}")
                CarLinkService.sync(ctx)
            }
            override fun onFailure(error: CharSequence?) {
                CarCalls.log("Pairing failed: $error")
            }
        }, null)
    } catch (e: Exception) {
        CarCalls.log("Pairing failed: ${e.message}")
    }
}
