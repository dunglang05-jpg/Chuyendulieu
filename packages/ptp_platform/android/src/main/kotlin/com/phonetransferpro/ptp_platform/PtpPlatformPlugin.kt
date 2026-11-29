// Phone Transfer Pro — Android platform adapter. NOT YET BUILT OR DEVICE-TESTED (see docs/STATUS.md).
package com.phonetransferpro.ptp_platform

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.phonetransferpro.ptp_platform.usb.UsbTransport
import java.io.File

class PtpPlatformPlugin : FlutterPlugin, MethodChannel.MethodCallHandler, ActivityAware,
    PluginRegistry.RequestPermissionsResultListener, PluginRegistry.ActivityResultListener {

    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private var activity: Activity? = null
    private var binding: ActivityPluginBinding? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var media: MediaAdapter
    private lateinit var contacts: ContactsAdapter
    private lateinit var usbTransport: UsbTransport
    private lateinit var vault: SecureVault
    private lateinit var hotspot: Hotspot
    private lateinit var apps: AppsAdapter
    private lateinit var files: FilesAdapter
    private lateinit var pbap: PbapClient

    private var pendingPermission: Pair<Int, MethodChannel.Result>? = null
    private var pendingPermissionCategory: String? = null
    private var pendingPick: MethodChannel.Result? = null
    private var pendingPickCategory: String = "documents"

    override fun onAttachedToEngine(b: FlutterPlugin.FlutterPluginBinding) {
        context = b.applicationContext
        media = MediaAdapter(context)
        vault = SecureVault(context)
        contacts = ContactsAdapter(context)
        usbTransport = UsbTransport(context)
        hotspot = Hotspot(context)
        apps = AppsAdapter(context)
        files = FilesAdapter(context)
        pbap = PbapClient(context)
        channel = MethodChannel(b.binaryMessenger, "com.phonetransferpro/ptp_platform")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(b: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        media.closeAll()
        usbTransport.stop()
        hotspot.stop()
        hotspot.leave()
        scope.cancel()
    }

    override fun onAttachedToActivity(b: ActivityPluginBinding) {
        activity = b.activity
        binding = b
        b.addRequestPermissionsResultListener(this)
        b.addActivityResultListener(this)
    }

    override fun onDetachedFromActivity() {
        binding?.removeRequestPermissionsResultListener(this)
        binding?.removeActivityResultListener(this)
        activity = null
        binding = null
    }

    override fun onReattachedToActivityForConfigChanges(b: ActivityPluginBinding) = onAttachedToActivity(b)
    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    /** Runs [block] on IO and answers on the main thread. Never logs file names or content. */
    private fun io(result: MethodChannel.Result, block: suspend () -> Any?) {
        scope.launch {
            try {
                val v = block()
                withContext(Dispatchers.Main) { result.success(v) }
            } catch (e: SecurityException) {
                withContext(Dispatchers.Main) { result.error("PERMISSION_DENIED", e.javaClass.simpleName, null) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { result.error("INTERNAL_ERROR", e.javaClass.simpleName, null) }
            }
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "probe" -> io(result) { probe() }
            "requestPermission" -> requestPermission(call.argument<String>("category")!!, call.argument<Boolean>("forImport") ?: false, result)
            "scan" -> io(result) {
                val cat = call.argument<String>("category")!!
                val limit = call.argument<Int>("limit") ?: 100000
                when (cat) {
                    "contacts" -> contacts.scan()
                    "apps" -> apps.scan()
                    "files" -> files.scan(limit)
                    else -> media.scan(cat, limit)
                }
            }
            "pickDocuments" -> pickDocuments(call.argument<String>("category") ?: "documents", result)
            "openForRead" -> io(result) {
                val id = call.argument<String>("id")!!
                if (id == ContactsAdapter.ALL_CONTACTS_ID) media.openFile(contacts.exportAll(File(context.cacheDir, "export")))
                else if (id.startsWith(FilesAdapter.PREFIX)) media.openFile(files.resolve(id))
                else if (id.startsWith(AppsAdapter.PREFIX)) media.openFile(apps.pack(id, File(context.cacheDir, "stage")), deleteOnClose = true)
                else media.openForRead(Uri.parse(id))
            }
            "closeRead" -> io(result) { media.closeRead(call.argument<String>("token")!!); null }
            "inboxDir" -> result.success(File(context.filesDir, "inbox").apply { mkdirs() }.absolutePath)
            "freeBytes" -> io(result) { StatFs(call.argument<String>("path")!!).availableBytes }
            "importFile" -> io(result) {
                val path = call.argument<String>("path")!!
                val cat = call.argument<String>("category")!!
                val name = call.argument<String>("name")!!
                val mime = call.argument<String>("mime")
                when (cat) {
                    "contacts" -> contacts.importViaSystemApp(activity, File(path))
                    // One system "Install?" dialog per app; waits for the user's answer (NOT TESTED ON DEVICES).
                    "apps" -> apps.install(activity, File(path)) { intent, code ->
                        withContext(Dispatchers.Main) {
                            val act = activity
                            if (act == null) false else {
                                act.startActivityForResult(intent, code)
                                true
                            }
                        }
                    }
                    else -> media.importFile(File(path), cat, name, mime, call.argument<String>("subdir"))
                }
            }
            // Receive straight into MediaStore (audit P1-7). NOT TESTED ON DEVICES.
            "mediaCreate" -> io(result) {
                media.createPending(call.argument<String>("category")!!, call.argument<String>("name")!!, call.argument<String>("mime"))
            }
            // Continuation key (audit P1-10), sealed by Android Keystore. NOT TESTED ON DEVICES.
            "vaultPut" -> io(result) {
                vault.put(call.argument<String>("name")!!, android.util.Base64.decode(call.argument<String>("data")!!, android.util.Base64.NO_WRAP))
                null
            }
            "vaultGet" -> io(result) {
                vault.get(call.argument<String>("name")!!)?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
            }
            "vaultDelete" -> io(result) { vault.delete(call.argument<String>("name")!!); null }
            "mediaReopen" -> io(result) { media.reopenPending(call.argument<String>("uri")!!) }
            "mediaPublish" -> io(result) { media.publishPending(call.argument<String>("uri")!!) }
            "mediaDelete" -> io(result) { media.deletePending(call.argument<String>("uri")!!); null }
            "setTransferActive" -> {
                TransferService.setActive(context, call.argument<Boolean>("active") ?: false)
                result.success(null)
            }
            "deviceState" -> result.success(deviceState())
            // USB-C Android↔Android link (AOA). See docs/USB_C_OTG_ARCHITECTURE.md. NOT TESTED ON DEVICES.
            "usbStatus" -> result.success(usbTransport.status())
            "usbStart" -> {
                usbTransport.start(
                    call.argument<String>("mode") ?: "listen",
                    call.argument<Int>("port") ?: 0,
                    (call.argument<Number>("timeoutMs")?.toLong() ?: 90_000L).coerceIn(5_000L, 12 * 3_600_000L),
                )
                result.success(usbTransport.status())
            }
            "usbStop" -> {
                usbTransport.stop()
                result.success(null)
            }
            // Run in background with the screen off: battery optimisation status / one-time system request.
            "backgroundStatus" -> {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                result.success(mapOf(
                    "ignoringBatteryOptimizations" to pm.isIgnoringBatteryOptimizations(context.packageName),
                    "manufacturer" to Build.MANUFACTURER.lowercase(),
                ))
            }
            "requestBackground" -> {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isIgnoringBatteryOptimizations(context.packageName)) {
                    result.success("granted")
                } else {
                    try {
                        @Suppress("BatteryLife")
                        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                        (activity ?: context).startActivity(if (activity == null) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else i)
                        result.success("asked")
                    } catch (e: Exception) {
                        result.success("unavailable")
                    }
                }
            }
            "openBatterySettings" -> {
                try {
                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                result.success(null)
            }
            // Direct phone-to-phone Wi-Fi ("Điểm phát"). NOT TESTED ON DEVICES. Name/password are never logged.
            "hotspotStart" -> hotspot.start(call.argument<Boolean>("force24") ?: false) { info, err ->
                if (err != null) result.error(err, err, null) else result.success(info)
            }
            "hotspotStop" -> {
                hotspot.stop()
                result.success(null)
            }
            "hotspotJoin" -> hotspot.join(
                call.argument<String>("ssid")!!,
                call.argument<String>("psk")!!,
                call.argument<String>("sec") ?: "wpa2",
                call.argument<String>("mode") ?: "ap",
                call.argument<String>("band") ?: "a",
                (call.argument<Int>("timeoutMs") ?: 60_000).coerceIn(5_000, 180_000),
            ) { gw, err -> if (err != null) result.error(err, err, null) else result.success(gw) }
            "hotspotLeave" -> {
                hotspot.leave()
                result.success(null)
            }
            "wifiLinkMbps" -> result.success(hotspot.linkMbps())
            // "Danh bạ qua Bluetooth" (PBAP pull from an old phone, no app needed there). NOT TESTED ON DEVICES.
            "btState" -> result.success(pbap.state())
            "btBonded" -> io(result) { pbap.bonded() }
            "btPullContacts" -> io(result) {
                try {
                    pbap.pull(call.argument<String>("address")!!, File(context.filesDir, "bt-contacts"))
                } catch (e: java.io.IOException) {
                    // Our own codes start with BT_; anything else is the link dropping mid-transfer.
                    mapOf("error" to (e.message?.takeIf { it.startsWith("BT_") } ?: "BT_LINK_LOST"))
                }
            }
            "btCancel" -> {
                pbap.close()
                result.success(null)
            }
            "btSettings" -> {
                val act = activity
                if (act == null) result.success(false) else {
                    act.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    result.success(true)
                }
            }
            "importContactsFile" -> io(result) {
                withContext(Dispatchers.Main) { contacts.importViaSystemApp(activity, File(call.argument<String>("path")!!)) }
            }
            "openAppSettings" -> {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    // ------------------------------------------------------------------ capabilities (runtime-probed)
    private fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    private fun mediaPermissions(cat: String): List<String> = when {
        Build.VERSION.SDK_INT >= 33 -> when (cat) {
            "photos" -> listOf(Manifest.permission.READ_MEDIA_IMAGES)
            "videos" -> listOf(Manifest.permission.READ_MEDIA_VIDEO)
            "audio" -> listOf(Manifest.permission.READ_MEDIA_AUDIO)
            else -> emptyList()
        }
        else -> if (cat in listOf("photos", "videos", "audio")) listOf(Manifest.permission.READ_EXTERNAL_STORAGE) else emptyList()
    }

    /** Local-only hotspot / Wi-Fi network request: "Nearby devices" on 13+, location before that. */
    private fun nearbyWifiPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun permissionState(cat: String): String {
        if (cat == "notifications") {
            return if (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)) "granted" else "denied"
        }
        if (cat == "contacts") return if (granted(Manifest.permission.READ_CONTACTS)) "granted" else "denied"
        if (cat == "apps") return "granted" // APK files of installed apps need no runtime permission
        if (cat == "bluetooth") return if (Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT)) "granted" else "denied"
        if (cat == "files") return if (files.granted) "granted" else if (Build.VERSION.SDK_INT >= 30) "denied" else "unsupported"
        if (cat == "nearbyWifi") return if (nearbyWifiPermissions().all { granted(it) }) "granted" else "denied"
        val perms = mediaPermissions(cat)
        if (perms.isEmpty()) return "not_applicable"
        if (perms.all { granted(it) }) return "granted"
        if (Build.VERSION.SDK_INT >= 34 && cat != "audio" && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) return "limited"
        return "denied"
    }

    private fun probe(): Map<String, Any?> {
        val cats = listOf("photos", "videos", "audio", "documents", "contacts", "calendar", "apps", "files")
        val perms = cats.associateWith { permissionState(it) }
        fun exportStatus(c: String) = when (c) {
            "calendar" -> "unsupported"
            "documents", "apps" -> "supported"
            "files" -> if (Build.VERSION.SDK_INT < 30) "partial" else if (perms[c] == "granted") "supported" else "permission_required"
            else -> if (perms[c] == "granted") "supported" else if (perms[c] == "limited") "partial" else "permission_required"
        }
        fun importStatus(c: String) = when (c) {
            "calendar" -> "unsupported"
            "contacts", "apps" -> "official_flow" // system install dialog per app
            else -> "supported" // writing into our own MediaStore entries needs no permission on API 29+
        }
        val categories = cats.map {
            // "files" needs Android 11+ All files access to READ; receiving works on every version.
            val export = it != "calendar" && !(it == "files" && Build.VERSION.SDK_INT < 30)
            mapOf("id" to it, "export" to export, "import" to (it != "calendar"),
                "status" to if (exportStatus(it) == "unsupported") "unsupported" else exportStatus(it),
                "importStatus" to importStatus(it))
        }
        return mapOf(
            "platform" to "android",
            "osVersion" to "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "deviceName" to (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL),
            "freeBytes" to StatFs(context.filesDir.absolutePath).availableBytes,
            "backgroundConstraints" to "foreground_service",
            "permissions" to perms,
            "categories" to categories,
        )
    }

    // ------------------------------------------------------------------ permissions, asked in context
    private fun requestPermission(cat: String, forImport: Boolean, result: MethodChannel.Result) {
        val act = activity ?: return result.error("INTERNAL_ERROR", "no activity", null)
        if (forImport && cat != "contacts") return result.success("granted") // own MediaStore inserts need none
        if (cat == "files") return requestAllFiles(act, result)
        val perms = when (cat) {
            "notifications" -> if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
            "nearbyWifi" -> nearbyWifiPermissions()
            "apps" -> emptyList()
            "bluetooth" -> if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
            "contacts" -> if (forImport) emptyList() else listOf(Manifest.permission.READ_CONTACTS)
            else -> mediaPermissions(cat).toMutableList().apply {
                if (Build.VERSION.SDK_INT >= 34 && cat != "audio") add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            }
        }
        if (perms.isEmpty() || perms.all { granted(it) }) return result.success("granted")
        pendingPermission?.second?.error("INTERNAL_ERROR", "superseded", null)
        val code = 0x5054 + (System.nanoTime() and 0xFF).toInt()
        pendingPermission = code to result
        pendingPermissionCategory = cat
        ActivityCompat.requestPermissions(act, perms.toTypedArray(), code)
    }

    /** "All files access" is a Settings toggle, not a runtime dialog: open it and report when the user comes back. */
    private var pendingAllFiles: MethodChannel.Result? = null

    private fun requestAllFiles(act: Activity, result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < 30) return result.success("unsupported")
        if (files.granted) return result.success("granted")
        pendingAllFiles?.success(permissionState("files"))
        pendingAllFiles = result
        try {
            act.startActivityForResult(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")), ALL_FILES_CODE)
        } catch (_: Exception) {
            act.startActivityForResult(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), ALL_FILES_CODE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        val pending = pendingPermission ?: return false
        if (pending.first != requestCode) return false
        pendingPermission = null
        pending.second.success(permissionState(pendingPermissionCategory ?: ""))
        return true
    }

    // ------------------------------------------------------------------ Storage Access Framework picker
    private fun pickDocuments(cat: String, result: MethodChannel.Result) {
        val act = activity ?: return result.error("INTERNAL_ERROR", "no activity", null)
        pendingPick?.error("INTERNAL_ERROR", "superseded", null)
        pendingPick = result
        pendingPickCategory = cat
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (cat == "audio") "audio/*" else "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        act.startActivityForResult(intent, PICK_CODE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == ALL_FILES_CODE) {
            pendingAllFiles?.success(permissionState("files"))
            pendingAllFiles = null
            return true
        }
        if (requestCode == AppsAdapter.INSTALL_PERMISSION_CODE) {
            apps.onInstallPermissionResult()
            return true
        }
        if (requestCode != PICK_CODE) return false
        val result = pendingPick ?: return true
        pendingPick = null
        if (resultCode != Activity.RESULT_OK || data == null) {
            result.success(emptyList<Any>())
            return true
        }
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        io(result) { uris.map { media.describeDocument(it, pendingPickCategory) } }
        return true
    }

    private fun deviceState(): Map<String, Any?> {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE, PowerManager.THERMAL_STATUS_LIGHT -> "nominal"
            PowerManager.THERMAL_STATUS_MODERATE -> "fair"
            PowerManager.THERMAL_STATUS_SEVERE -> "serious"
            else -> "critical"
        }
        return mapOf(
            "batteryPct" to bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            "charging" to bm.isCharging,
            "thermal" to thermal,
        )
    }

    companion object {
        private const val ALL_FILES_CODE = 0x5057
        private const val PICK_CODE = 0x5055
    }
}
