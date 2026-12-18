package com.adamcarr.pixelapp

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.ContactsContract.PhoneLookup
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import android.util.Log
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/*
 * CarPi calls: hands-free calling with the CarPi car stereo (Raspberry Pi 4).
 * The same code and protocol as the standalone CarPi Link app (CarPi repo, link/ module);
 * keep the two in step. The phone keeps the call (its own mic and speakerphone); CarPi shows
 * the caller and sends Accept / Decline / End over Bluetooth.
 *
 * Bluetooth lines, tab separated:
 *   phone → car: HELLO model, RINGING name number, DIALING name number,
 *                ACTIVE name number seconds, ENDED, PONG
 *   car → phone: ACCEPT, DECLINE, END, PING
 */
object CarCalls {
    const val CARPI_LINK_PACKAGE = "io.github.carrisma1978.carpilink"
    /** Must match CarPi's CallLink. */
    val SERVICE_UUID: UUID = UUID.fromString("6c1f3b2e-8a4d-4c55-9b1e-2f0a7c3d5e91")

    private val main = Handler(Looper.getMainLooper())

    var service: CarCallService? = null
    var call: Call? = null
    private var acceptedByUs = false
    private var outgoing = false

    /** Outgoing calls go to the speaker while linked to the car (switch on the CarPi calls page). */
    fun speakerOutgoing(ctx: Context) = Prefs.get(ctx).getBoolean(Prefs.CARPI_SPEAKER_OUT, true)
    fun setSpeakerOutgoing(ctx: Context, on: Boolean) = Prefs.get(ctx).edit().putBoolean(Prefs.CARPI_SPEAKER_OUT, on).apply()

    /** Speaker for this call: answered from CarPi, or an outgoing call while the car is linked. */
    private fun wantSpeaker(ctx: Context) =
        acceptedByUs || (outgoing && CarLinkService.connected && speakerOutgoing(ctx))

    // What CarPi was last told, so it can be told again after reconnecting.
    private var state = "ENDED"          // RINGING, DIALING, ACTIVE, ENDED
    private var name = ""
    private var number = ""
    private var activeSince = 0L

    fun enabled(ctx: Context) = Prefs.enabled(ctx, Prefs.CARPI_CALLS)

    // ----- activity log and listeners (for the settings page) -----
    private val lines = ArrayDeque<Pair<Long, String>>()
    private val listeners = mutableSetOf<() -> Unit>()
    val log: List<Pair<Long, String>> get() = synchronized(lines) { lines.toList() }
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    fun changed() = main.post { listeners.toList().forEach { it() } }

    fun log(msg: String) {
        Log.i(TAG, "CarPi calls: $msg")
        synchronized(lines) {
            lines.addFirst(System.currentTimeMillis() to msg)
            while (lines.size > 30) lines.removeLast()
        }
        changed()
    }

    // ----- status -----
    /** True when Android lets this app manage ongoing calls (given by the companion pairing). */
    fun companionAllowed(ctx: Context): Boolean = try {
        val aom = ctx.getSystemService(AppOpsManager::class.java)
        aom.unsafeCheckOpNoThrow("android:manage_ongoing_calls", Process.myUid(), ctx.packageName) ==
            AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) { false }

    /** Names of the cars paired as companion devices. */
    fun pairedCars(ctx: Context): List<String> = try {
        val cdm = ctx.getSystemService(CompanionDeviceManager::class.java)
        if (Build.VERSION.SDK_INT >= 33) cdm.myAssociations.map {
            it.displayName?.toString() ?: it.deviceMacAddress?.toString() ?: "?"
        } else @Suppress("DEPRECATION") cdm.associations
    } catch (e: Exception) { emptyList() }

    fun carPiLinkInstalled(ctx: Context) = try {
        ctx.packageManager.getPackageInfo(CARPI_LINK_PACKAGE, 0); true
    } catch (e: Exception) { false }

    private fun contactName(ctx: Context, number: String?): String? {
        if (number.isNullOrBlank()) return null
        return try {
            val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            ctx.contentResolver.query(uri, arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) { null }
    }

    // ----- telling CarPi -----
    private fun report(ctx: Context, newState: String, num: String? = null) {
        if (!enabled(ctx)) return
        if (num != null || newState == "RINGING" || newState == "DIALING") {
            number = num ?: ""
            name = contactName(ctx, num) ?: ""
        }
        if (newState == "ACTIVE" && state != "ACTIVE") activeSince = SystemClock.elapsedRealtime()
        if (newState == state && newState != "ACTIVE") return
        state = newState
        log("Call ${newState.lowercase()} ${name.ifEmpty { number }}".trim())
        CarLinkService.sync(ctx)
        CarLinkService.send(currentLine())
    }

    fun currentLine(): String = when (state) {
        "ENDED" -> "ENDED"
        "ACTIVE" -> "ACTIVE\t$name\t$number\t${(SystemClock.elapsedRealtime() - activeSince) / 1000}"
        else -> "$state\t$name\t$number"
    }

    // ----- call companion route (CarCallService) -----
    private val callback = object : Call.Callback() {
        override fun onStateChanged(c: Call, s: Int) {
            val ctx = service ?: return
            when (s) {
                Call.STATE_ACTIVE -> {
                    if (wantSpeaker(ctx)) service?.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
                    report(ctx, "ACTIVE")
                }
                Call.STATE_DISCONNECTED -> report(ctx, "ENDED")
            }
        }
    }

    fun onCallAdded(ctx: Context, c: Call) {
        val num = c.details.handle?.schemeSpecificPart
        call = c
        acceptedByUs = false
        outgoing = c.state in setOf(Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_NEW, Call.STATE_SELECT_PHONE_ACCOUNT)
        c.registerCallback(callback)
        if (wantSpeaker(ctx)) {
            service?.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
            log("Outgoing call: speaker on")
        }
        when (c.state) {
            Call.STATE_RINGING -> report(ctx, "RINGING", num)
            Call.STATE_ACTIVE -> report(ctx, "ACTIVE", num)
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_NEW, Call.STATE_SELECT_PHONE_ACCOUNT ->
                report(ctx, "DIALING", num)
        }
    }

    fun onCallRemoved(ctx: Context, c: Call) {
        c.unregisterCallback(callback)
        if (call == c) call = null
        if (call == null) report(ctx, "ENDED")
    }

    // ----- fallback route (CarPhoneStateReceiver), only when the companion route isn't allowed -----
    fun phoneState(ctx: Context, s: String?, num: String?) {
        if (call != null || companionAllowed(ctx)) return
        when (s) {
            TelephonyManager.EXTRA_STATE_RINGING -> if (num != null) report(ctx, "RINGING", num)
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (acceptedByUs) main.postDelayed({ speakerFallback(ctx) }, 1500)
                report(ctx, "ACTIVE", num)
            }
            TelephonyManager.EXTRA_STATE_IDLE -> { acceptedByUs = false; report(ctx, "ENDED") }
        }
    }

    private fun speakerFallback(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java)
        val spk = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val ok = try { spk != null && am.setCommunicationDevice(spk) } catch (e: Exception) { false }
        log("Speaker (fallback): ${if (ok) "on" else "refused"}")
    }

    // ----- commands from CarPi -----
    fun accept(ctx: Context) {
        acceptedByUs = true
        val c = call
        if (c != null) {
            if (c.state == Call.STATE_RINGING) c.answer(VideoProfile.STATE_AUDIO_ONLY)
        } else try {
            @Suppress("DEPRECATION")
            ctx.getSystemService(TelecomManager::class.java).acceptRingingCall()
        } catch (e: SecurityException) { log("Answer refused: ${e.message}") }
    }

    fun decline(ctx: Context) {
        val c = call
        if (c != null) {
            if (c.state == Call.STATE_RINGING) c.reject(false, null) else c.disconnect()
        } else try {
            @Suppress("DEPRECATION")
            ctx.getSystemService(TelecomManager::class.java).endCall()
        } catch (e: SecurityException) { log("End call refused: ${e.message}") }
    }
}

/** Bound by Android during calls once this app may manage ongoing calls (companion pairing). */
class CarCallService : InCallService() {
    override fun onCreate() {
        super.onCreate()
        CarCalls.service = this
        CarLinkService.sync(this)
    }

    override fun onDestroy() {
        if (CarCalls.service == this) CarCalls.service = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) = CarCalls.onCallAdded(this, call)
    override fun onCallRemoved(call: Call) = CarCalls.onCallRemoved(this, call)
}

/** Fallback call detection. The number only comes with call-log access. */
class CarPhoneStateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED || !CarCalls.enabled(ctx)) return
        @Suppress("DEPRECATION")
        CarCalls.phoneState(ctx,
            intent.getStringExtra(TelephonyManager.EXTRA_STATE),
            intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER))
    }
}

/**
 * Keeps the Bluetooth link to CarPi while CarPi calls is on: connects to the car paired as a
 * companion device and retries every 10 s while it's out of range.
 */
class CarLinkService : Service() {
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        notice("Waiting for the car")
        running = true
        thread = Thread(::loop, "CarPiLink").apply { start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        running = false
        closeSocket()
        thread?.interrupt()
        setStatus(false, "Off")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun carAddress(): String? = try {
        val cdm = getSystemService(CompanionDeviceManager::class.java)
        if (Build.VERSION.SDK_INT >= 33)
            cdm.myAssociations.firstNotNullOfOrNull { it.deviceMacAddress?.toString()?.uppercase() }
        else @Suppress("DEPRECATION") cdm.associations.firstOrNull()?.uppercase()
    } catch (e: Exception) { null }

    @SuppressLint("MissingPermission")
    private fun loop() {
        var waitLogged = false
        while (running) {
            val mac = carAddress()
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (mac == null || adapter == null || !adapter.isEnabled) {
                setStatus(false, if (mac == null) "Not paired with the car" else "Bluetooth is off")
                sleep(15_000); continue
            }
            try {
                val s = adapter.getRemoteDevice(mac).createRfcommSocketToServiceRecord(CarCalls.SERVICE_UUID)
                s.connect()
                socket = s
                out = s.outputStream
                waitLogged = false
                val car = try { s.remoteDevice.name } catch (e: SecurityException) { null } ?: "the car"
                setStatus(true, "Connected to $car")
                CarCalls.log("Connected to $car")
                write("HELLO\t${Build.MODEL}")
                write(CarCalls.currentLine())
                val reader = s.inputStream.bufferedReader()
                while (running) {
                    val line = reader.readLine() ?: break
                    handle(line.trim())
                }
                if (running) CarCalls.log("Link to the car closed")
            } catch (e: Exception) {
                if (!waitLogged && running) { CarCalls.log("Car not in range, retrying"); waitLogged = true }
            }
            closeSocket()
            if (running) setStatus(false, "Waiting for the car")
            sleep(10_000)
        }
    }

    private fun handle(line: String) {
        when (line.substringBefore('\t')) {
            "PING" -> write("PONG")
            "ACCEPT" -> main.post { CarCalls.log("CarPi: answer"); CarCalls.accept(this) }
            "DECLINE", "END" -> main.post { CarCalls.log("CarPi: ${line.lowercase()}"); CarCalls.decline(this) }
        }
    }

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null; out = null
    }

    private fun setStatus(isConnected: Boolean, text: String) {
        if (connected == isConnected && status == text) return
        connected = isConnected; status = text
        if (running) notice(text)
        CarCalls.changed()
    }

    private fun notice(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "CarPi link", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Keeps the Bluetooth link to CarPi for hands-free calls"
                setShowBadge(false)
            })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("CarPi calls")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Log.w(TAG, "CarPi link couldn't start in the foreground", e)
        }
    }

    companion object {
        private const val CHANNEL = "carpi_link"
        private const val NOTIFICATION_ID = 2
        private val main = Handler(Looper.getMainLooper())
        private val writer = Executors.newSingleThreadExecutor()

        @Volatile private var socket: BluetoothSocket? = null
        @Volatile private var out: OutputStream? = null
        @Volatile var connected = false; private set
        @Volatile var status = "Off"; private set

        /** Runs the link only while CarPi calls is on. */
        fun sync(ctx: Context) {
            val i = Intent(ctx, CarLinkService::class.java)
            try {
                if (CarCalls.enabled(ctx)) ctx.startForegroundService(i) else ctx.stopService(i)
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start or stop the CarPi link", e)
            }
        }

        fun send(line: String) = writer.execute { write(line) }

        private fun write(line: String) {
            val o = out ?: return
            try { o.write((line + "\n").toByteArray()); o.flush() }
            catch (e: Exception) { try { socket?.close() } catch (_: Exception) {} }
        }
    }
}
