package com.example.mobileapp

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.antitheft.tracker.BuildConfig
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : FlutterFragmentActivity() {
  private val nativeChannelName = "com.antitheft.tracker/native"
  private val eventsChannelName = "com.antitheft.tracker/events"

  private val ioExecutor get() = LocationHelper.ioExecutor
  private val mainHandler = Handler(Looper.getMainLooper())

  private var pendingPermResult: MethodChannel.Result? = null
  private var pendingPermGroup: String? = null
  @Volatile
  private var pendingDeepLinkPairCode: String = ""

  private fun capturePairingCodeFromIntent(intent: Intent?) {
    val data = intent?.data ?: return
    if (data.scheme.equals("recovery-sentinel", ignoreCase = true) &&
      data.host.equals("pair", ignoreCase = true)
    ) {
      val code = data.getQueryParameter("code")?.trim().orEmpty()
      if (code.isNotEmpty()) {
        pendingDeepLinkPairCode = code
        emitEvent("PAIR_LINK [$code]", "PAIRING")
      }
    }
  }

  override fun onCreate(savedInstanceState: android.os.Bundle?) {
    super.onCreate(savedInstanceState)
    capturePairingCodeFromIntent(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    capturePairingCodeFromIntent(intent)
  }

  private val settingsPermLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
      completePendingPermissionRequest()
    }

  private val prefs by lazy { resolvePrefs(applicationContext) }

  companion object {
    private const val PREFS_NAME = "recovery_sentinel_prefs"
    private const val KEY_LOGS = "logs"
    private const val KEY_BOUND_EMAIL = "bound_email"
    private const val KEY_DISCLOSURE_ACCEPTED = "prominent_disclosure_accepted"
    private const val KEY_CONSENT_PREFIX = "consent_accepted_"
    private const val KEY_FAKE_SHUTDOWN = "feat_fake_shutdown"
    private const val KEY_FAKE_SHUTDOWN_RUNNING = "fake_shutdown_overlay_running"
    private const val KEY_FAKE_SHUTDOWN_UNLOCK_REQUIRED = "fake_shutdown_unlock_required"
    private const val KEY_LOCATION_30S = "feat_location_30s"
    private const val KEY_HEARTBEAT_ACTIVE = "heartbeat_sms_active"
    private const val KEY_PHONE_STATUS = "feat_phone_status"
    private const val KEY_FRONT_CAMERA = "feat_front_camera"
    private const val KEY_EXTREME_OFFLINE_PHOTO_SMS = "feat_extreme_offline_photo_sms"
    private const val KEY_REMOTE_BEAT_TARGET = "remote_beat_target"
    private const val ALARM_REQ_CODE_30S = 2030

    @Volatile
    private var eventSink: EventChannel.EventSink? = null
    private val staticMainHandler = Handler(Looper.getMainLooper())

    fun resolvePrefs(context: Context): android.content.SharedPreferences {
      val appCtx = context.applicationContext
      val targetCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val um = appCtx.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um?.isUserUnlocked == true) {
          appCtx
        } else {
          appCtx.createDeviceProtectedStorageContext()
        }
      } else {
        appCtx
      }
      return targetCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun appendPersistedLog(context: Context, entry: String) {
      val p = resolvePrefs(context)
      val current = p.getStringList(KEY_LOGS)
      current.add(0, entry)
      if (current.size > 200) {
        current.subList(200, current.size).clear()
      }
      p.edit().putStringList(KEY_LOGS, current).apply()
    }

    fun emitEvent(message: String, tag: String = "EVENT") {
      staticMainHandler.post {
        eventSink?.success(mapOf("message" to message, "tag" to tag))
      }
    }

    fun getOrCreateDeviceId(context: Context): String {
      return LocationHelper.getOrCreateImmutableDeviceId(context)
    }

    fun isFakeShutdownActive(context: Context): Boolean {
      return resolvePrefs(context).getBoolean(KEY_FAKE_SHUTDOWN, false)
    }

    fun setFakeShutdownActive(context: Context, enabled: Boolean) {
      resolvePrefs(context).edit().putBoolean(KEY_FAKE_SHUTDOWN, enabled).apply()
    }

    fun isFakeShutdownOverlayRunning(context: Context): Boolean {
      return resolvePrefs(context).getBoolean(KEY_FAKE_SHUTDOWN_RUNNING, false)
    }

    fun setFakeShutdownOverlayRunning(context: Context, running: Boolean) {
      resolvePrefs(context).edit().putBoolean(KEY_FAKE_SHUTDOWN_RUNNING, running).apply()
    }

    fun isFakeShutdownUnlockRequired(context: Context): Boolean {
      return resolvePrefs(context).getBoolean(KEY_FAKE_SHUTDOWN_UNLOCK_REQUIRED, false)
    }

    fun setFakeShutdownUnlockRequired(context: Context, required: Boolean) {
      resolvePrefs(context).edit().putBoolean(KEY_FAKE_SHUTDOWN_UNLOCK_REQUIRED, required).apply()
    }

    fun isHeartbeatEnabled(context: Context): Boolean {
      return resolvePrefs(context).getBoolean(KEY_HEARTBEAT_ACTIVE, false)
    }

    fun setHeartbeatEnabled(context: Context, enabled: Boolean) {
      val editor = resolvePrefs(context).edit()
        .putBoolean(KEY_HEARTBEAT_ACTIVE, enabled)
        .putBoolean("live_track_active", enabled)
      if (enabled) {
        editor.putBoolean(KEY_LOCATION_30S, true)
      }
      editor.apply()
    }

    fun setRemoteBeatTargetEnabled(context: Context, enabled: Boolean) {
      resolvePrefs(context).edit().putBoolean(KEY_REMOTE_BEAT_TARGET, enabled).apply()
    }

    fun isFrontCameraEnabled(context: Context): Boolean {
      return resolvePrefs(context).getBoolean(KEY_FRONT_CAMERA, false)
    }

    fun isExtremeOfflinePhotoSmsEnabled(context: Context): Boolean {
      return resolvePrefs(context).getBoolean(KEY_EXTREME_OFFLINE_PHOTO_SMS, false)
    }

    fun scheduleNextExact30sAlarm(context: Context) {
      if (!isHeartbeatEnabled(context)) return
      val appCtx = context.applicationContext
      val alarmMgr = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
      val intent = Intent(appCtx, HeartbeatAlarmReceiver::class.java)
      val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      } else {
        PendingIntent.FLAG_UPDATE_CURRENT
      }
      val pi = PendingIntent.getBroadcast(appCtx, ALARM_REQ_CODE_30S, intent, flags)
      val triggerAt = SystemClock.elapsedRealtime() + 30_000L
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          alarmMgr.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        } else {
          alarmMgr.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
      } catch (_: SecurityException) {
        alarmMgr.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
      }
    }

    fun cancelExact30sAlarm(context: Context) {
      val appCtx = context.applicationContext
      val alarmMgr = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
      val intent = Intent(appCtx, HeartbeatAlarmReceiver::class.java)
      val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
      } else {
        PendingIntent.FLAG_NO_CREATE
      }
      PendingIntent.getBroadcast(appCtx, ALARM_REQ_CODE_30S, intent, flags)?.let {
        alarmMgr.cancel(it)
      }
    }
  }

  private fun appendLog(msg: String) {
    val line = "[${System.currentTimeMillis()}] $msg"
    appendPersistedLog(applicationContext, line)
    emitEvent(line, "APP")
  }

  private fun hasRuntimePermission(perm: String): Boolean {
    return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
  }

  private fun isAccessibilityServiceEnabled(): Boolean {
    return if (BuildConfig.IS_FULL_ADMIN) FlavorAdminBridge.isAccessibilityEnabled(this) else false
  }

  private fun isNotificationListenerEnabled(): Boolean {
    return if (BuildConfig.IS_FULL_ADMIN) FlavorAdminBridge.isNotificationListenerEnabled(this) else false
  }

  private fun canScheduleExactAlarmSafe(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    val alarmMgr = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
    return alarmMgr.canScheduleExactAlarms()
  }

  private fun getPermissionStatesMap(): Map<String, Boolean> {
    val smsOk = hasRuntimePermission(Manifest.permission.SEND_SMS) &&
      hasRuntimePermission(Manifest.permission.RECEIVE_SMS)
    val locOk = hasRuntimePermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
      hasRuntimePermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    val bgLocOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      hasRuntimePermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    } else {
      true
    }
    val phoneStateOk = hasRuntimePermission(Manifest.permission.READ_PHONE_STATE)
    val phoneNumbersOk = if (!BuildConfig.IS_FULL_ADMIN) {
      true
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      hasRuntimePermission(Manifest.permission.READ_PHONE_NUMBERS)
    } else {
      true
    }
    val phoneOk = phoneStateOk && phoneNumbersOk
    val camOk = hasRuntimePermission(Manifest.permission.CAMERA)
    val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      hasRuntimePermission(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      true
    }
    val overlayOk = if (!BuildConfig.IS_FULL_ADMIN) {
      false
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      Settings.canDrawOverlays(this)
    } else {
      true
    }
    val dndOk = if (!BuildConfig.IS_FULL_ADMIN) {
      false
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      nm.isNotificationPolicyAccessGranted
    } else {
      true
    }
    val alarmOk = canScheduleExactAlarmSafe()
    val accessibilityOk = isAccessibilityServiceEnabled()
    val notificationListenerOk = isNotificationListenerEnabled()
    val batteryOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
      pm?.isIgnoringBatteryOptimizations(packageName) == true
    } else {
      true
    }
    val deviceAdminOk = if (BuildConfig.IS_FULL_ADMIN) {
      FlavorAdminBridge.isDeviceAdminActive(this)
    } else {
      false
    }

    return mapOf(
      "sms" to smsOk,
      "location" to locOk,
      "background_location" to bgLocOk,
      "phone" to phoneOk,
      "camera" to camOk,
      "notifications" to notifOk,
      "overlay" to overlayOk,
      "dnd" to dndOk,
      "exact_alarm" to alarmOk,
      "accessibility" to accessibilityOk,
      "notification_listener" to notificationListenerOk,
      "battery_optimization" to batteryOk,
      "device_admin" to deviceAdminOk
    )
  }

  private fun getConsentStatesMap(): Map<String, Boolean> {
    val groups = listOf(
      "device_id",
      "accessibility",
      "overlay_dnd",
      "device_admin",
      "sms",
      "notification_listener",
      "background_location",
      "camera",
      "phone"
    )
    val map = mutableMapOf<String, Boolean>()
    for (g in groups) {
      map[g] = prefs.getBoolean("$KEY_CONSENT_PREFIX$g", false)
    }
    return map
  }

  private fun isDeviceIdConsentSatisfied(): Boolean {
    if (prefs.getBoolean(KEY_DISCLOSURE_ACCEPTED, false)) return true
    if (prefs.getBoolean("${KEY_CONSENT_PREFIX}device_id", false)) return true
    val bound = prefs.getString(KEY_BOUND_EMAIL, "") ?: ""
    if (bound.isNotEmpty()) return true
    return LocationHelper.getLockedOwnerEmail(applicationContext).isNotEmpty()
  }

  private fun requestPermissionGroup(group: String) {
    when (group) {
      "sms" -> ActivityCompat.requestPermissions(
        this,
        arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS),
        1001
      )
      "location" -> {
        ActivityCompat.requestPermissions(
          this,
          arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
          ),
          1002
        )
      }
      "background_location" -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
          !hasRuntimePermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        ) {
          ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            1005
          )
        }
      }
      "phone" -> {
        val perms = if (BuildConfig.IS_FULL_ADMIN && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          arrayOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_PHONE_NUMBERS
          )
        } else {
          arrayOf(Manifest.permission.READ_PHONE_STATE)
        }
        ActivityCompat.requestPermissions(this, perms, 1003)
      }
      "camera" -> ActivityCompat.requestPermissions(
        this,
        arrayOf(Manifest.permission.CAMERA),
        1004
      )
      "notifications" -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            1006
          )
        }
      }
      "overlay" -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
          val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
          )
          startActivity(intent)
        }
      }
      "dnd" -> {
        if (BuildConfig.IS_FULL_ADMIN && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
          if (!nm.isNotificationPolicyAccessGranted) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
          }
        }
      }
      "exact_alarm" -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !canScheduleExactAlarmSafe()) {
          val intent = Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            Uri.parse("package:$packageName")
          )
          startActivity(intent)
        }
      }
      "accessibility" -> {
        if (!isAccessibilityServiceEnabled()) {
          startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
      }
      "notification_listener" -> {
        if (!isNotificationListenerEnabled()) {
          startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
      }
      "battery_optimization" -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
          if (pm?.isIgnoringBatteryOptimizations(packageName) != true) {
            val intent = Intent(
              Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
              Uri.parse("package:$packageName")
            )
            startActivity(intent)
          }
        }
      }
      "device_admin" -> {
        if (BuildConfig.IS_FULL_ADMIN && !FlavorAdminBridge.isDeviceAdminActive(this)) {
          val intent = FlavorAdminBridge.buildAddDeviceAdminIntent(this@MainActivity)
          if (intent != null) {
            startActivity(intent)
          }
        }
      }
    }
  }

  private fun completePendingPermissionRequest() {
    val res = pendingPermResult ?: return
    val group = pendingPermGroup ?: ""
    pendingPermResult = null
    pendingPermGroup = null
    val granted = getPermissionStatesMap()[group] == true
    res.success(granted)
  }

  override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<out String>,
    grantResults: IntArray
  ) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    if (requestCode in 1001..1006) {
      completePendingPermissionRequest()
    }
  }

  private fun requestPermissionGroupAndWait(group: String, result: MethodChannel.Result) {
    if (!BuildConfig.IS_FULL_ADMIN &&
      group in setOf(
        "sms",
        "background_location",
        "overlay",
        "dnd",
        "device_admin",
        "accessibility",
        "notification_listener",
        "battery_optimization",
        "exact_alarm"
      )
    ) {
      result.success(false)
      return
    }
    if (getPermissionStatesMap()[group] == true) {
      result.success(true)
      return
    }
    pendingPermResult?.success(false)
    pendingPermResult = result
    pendingPermGroup = group

    val settingsIntent = when (group) {
      "overlay" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
      } else null
      "dnd" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
      } else null
      "exact_alarm" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))
      } else null
      "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
      "notification_listener" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
      "battery_optimization" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        Intent(
          Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
          Uri.parse("package:$packageName")
        )
      } else null
      "device_admin" -> FlavorAdminBridge.buildAddDeviceAdminIntent(this@MainActivity)
      else -> null
    }

    if (settingsIntent != null) {
      try {
        settingsPermLauncher.launch(settingsIntent)
      } catch (_: Exception) {
        completePendingPermissionRequest()
      }
      return
    }

    if (group in setOf("sms", "location", "background_location", "phone", "camera", "notifications")) {
      requestPermissionGroup(group)
    } else {
      completePendingPermissionRequest()
    }
  }

  private fun readSimStatusSummary(): String {
    if (!hasRuntimePermission(Manifest.permission.READ_PHONE_STATE)) {
      return "Phone permission not granted"
    }
    val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    val operator = tm.networkOperatorName?.takeIf { it.isNotBlank() } ?: "Unknown"
    val activeCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
      val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
      try {
        sm.activeSubscriptionInfoCount
      } catch (_: SecurityException) {
        -1
      }
    } else {
      -1
    }
    return "Operator: $operator | Active SIMs: ${if (activeCount >= 0) activeCount else "N/A"}"
  }

  private fun isValidEmail(email: String): Boolean {
    val pattern = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    return pattern.matches(email)
  }

  private fun authenticateBiometric(
    title: String,
    subtitle: String,
    result: MethodChannel.Result
  ) {
    mainHandler.post {
      val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        BiometricManager.Authenticators.BIOMETRIC_STRONG or
          BiometricManager.Authenticators.DEVICE_CREDENTIAL
      } else {
        BiometricManager.Authenticators.BIOMETRIC_WEAK or
          BiometricManager.Authenticators.DEVICE_CREDENTIAL
      }

      val biometricManager = BiometricManager.from(this)
      if (biometricManager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
        result.success(false)
        return@post
      }

      val completed = AtomicBoolean(false)
      val executor = ContextCompat.getMainExecutor(this)
      val prompt = BiometricPrompt(
        this,
        executor,
        object : BiometricPrompt.AuthenticationCallback() {
          override fun onAuthenticationSucceeded(authResult: BiometricPrompt.AuthenticationResult) {
            super.onAuthenticationSucceeded(authResult)
            setFakeShutdownUnlockRequired(applicationContext, false)
            if (completed.compareAndSet(false, true)) {
              result.success(true)
            }
          }

          override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            super.onAuthenticationError(errorCode, errString)
            if (completed.compareAndSet(false, true)) {
              result.success(false)
            }
          }

          override fun onAuthenticationFailed() {
            super.onAuthenticationFailed()
            // Do not finish yet; user may retry fingerprint/PIN
          }
        }
      )

      val promptInfo = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title.ifBlank { "Verify Identity" })
        .setSubtitle(subtitle.ifBlank { "Authenticate with Fingerprint or Device PIN" })
        .setAllowedAuthenticators(authenticators)
        .build()

      try {
        prompt.authenticate(promptInfo)
      } catch (_: Exception) {
        if (completed.compareAndSet(false, true)) {
          result.success(false)
        }
      }
    }
  }

  override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
    super.configureFlutterEngine(flutterEngine)

    LocationHelper.registerConnectivityCallback(applicationContext)
    if (BuildConfig.IS_FULL_ADMIN) {
      FlavorAdminBridge.ensureCommandSyncScheduled(applicationContext)
    }
    ioExecutor.execute {
      if (!isHeartbeatEnabled(applicationContext)) {
        cancelExact30sAlarm(applicationContext)
        LocationHelper.cancelActiveLocationRequest()
        try {
          applicationContext.stopService(
            Intent(applicationContext, ProtectionForegroundService::class.java)
          )
        } catch (_: Exception) {
        }
      }
      val flushed = LocationHelper.flushPendingDatabaseEvents(applicationContext)
      if (flushed > 0) {
        appendLog("DB_QUEUE_FLUSHED [$flushed queued events uploaded]")
      }
      if (BuildConfig.IS_FULL_ADMIN) {
        FlavorAdminBridge.pollAndExecuteDeviceCommands(applicationContext)
      }
    }

    EventChannel(flutterEngine.dartExecutor.binaryMessenger, eventsChannelName)
      .setStreamHandler(object : EventChannel.StreamHandler {
        override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
          eventSink = events
        }

        override fun onCancel(arguments: Any?) {
          eventSink = null
        }
      })

    MethodChannel(flutterEngine.dartExecutor.binaryMessenger, nativeChannelName)
      .setMethodCallHandler { call, result ->
        when (call.method) {
          "authenticateBiometric" -> {
            val reason = call.argument<String>("reason")
            val title = call.argument<String>("title") ?: "Verify Identity"
            val subtitle = reason?.takeIf { it.isNotBlank() }
              ?: call.argument<String>("subtitle")
              ?: "Authenticate with Fingerprint, Pattern, PIN, or Password"
            authenticateBiometric(title, subtitle, result)
          }
          "startBiometricAccountRecovery" -> {
            ioExecutor.execute {
              val res = LocationHelper.startBiometricAccountRecovery(applicationContext)
              mainHandler.post {
                result.success(
                  mapOf(
                    "ok" to res.ok,
                    "deviceId" to res.deviceId,
                    "maskedEmail" to res.maskedEmail,
                    "message" to res.message
                  )
                )
              }
            }
          }
          "verifyBiometricRecoveryOtp" -> {
            val token = (call.argument<String>("otp") ?: "").trim()
            ioExecutor.execute {
              val res = LocationHelper.verifyBiometricRecoveryOtp(applicationContext, token)
              if (res.ok) {
                prefs.edit().putString(KEY_BOUND_EMAIL, res.email).apply()
                LocationHelper.recordAndSyncEvent(
                  applicationContext,
                  "AUTH_LOGIN",
                  "Biometric + OTP account recovery verified for ${res.deviceId}"
                )
                appendLog("Biometric + OTP account recovery verified | DeviceID: ${res.deviceId}")
                if (BuildConfig.IS_FULL_ADMIN) {
                  FlavorAdminBridge.ensureCommandSyncScheduled(applicationContext)
                  FlavorAdminBridge.startForegroundCommandPolling(applicationContext)
                  FlavorAdminBridge.pollAndExecuteDeviceCommands(applicationContext)
                }
              }
              mainHandler.post {
                result.success(
                  mapOf(
                    "ok" to res.ok,
                    "email" to res.email,
                    "deviceId" to res.deviceId,
                    "message" to res.message
                  )
                )
              }
            }
          }
          "getDeviceId" -> {
            ioExecutor.execute {
              val devId = if (isDeviceIdConsentSatisfied()) {
                getOrCreateDeviceId(applicationContext)
              } else {
                ""
              }
              mainHandler.post { result.success(devId) }
            }
          }
          "getBoundEmail" -> {
            ioExecutor.execute {
              val email = prefs.getString(KEY_BOUND_EMAIL, "") ?: ""
              mainHandler.post { result.success(email) }
            }
          }
          "consumePendingPairingCode" -> {
            val code = pendingDeepLinkPairCode
            pendingDeepLinkPairCode = ""
            result.success(code)
          }
          "getDetectedSimNumbers" -> {
            ioExecutor.execute {
              val nums = LocationHelper.getDetectedSimNumbersList(applicationContext)
              mainHandler.post { result.success(nums) }
            }
          }
          "previewPairingSession" -> {
            val code = (call.argument<String>("code") ?: "").trim()
            ioExecutor.execute {
              val res = LocationHelper.previewPairingSession(applicationContext, code)
              mainHandler.post {
                result.success(
                  mapOf(
                    "ok" to res.ok,
                    "sessionId" to res.sessionId,
                    "maskedEmail" to res.maskedEmail,
                    "expiresAt" to res.expiresAt,
                    "message" to res.message
                  )
                )
              }
            }
          }
          "startPairingEmailOtp" -> {
            val code = (call.argument<String>("code") ?: "").trim()
            val email = (call.argument<String>("email") ?: "").trim()
            ioExecutor.execute {
              val devId = getOrCreateDeviceId(applicationContext)
              val response: Map<String, Any> = if (email.isEmpty() || !isValidEmail(email)) {
                mapOf(
                  "ok" to false,
                  "email" to "",
                  "deviceId" to devId,
                  "message" to "Enter a valid email address"
                )
              } else {
                val res = LocationHelper.startPairingEmailOtp(applicationContext, code, email)
                mapOf(
                  "ok" to res.ok,
                  "email" to res.email,
                  "deviceId" to res.deviceId,
                  "message" to res.message
                )
              }
              mainHandler.post { result.success(response) }
            }
          }
          "completeDevicePairing" -> {
            val otp = (call.argument<String>("otp") ?: "").trim()
            val phone = (call.argument<String>("phoneNumber") ?: "").trim()
            ioExecutor.execute {
              val res = LocationHelper.completeDevicePairing(applicationContext, otp, phone)
              if (res.ok) {
                prefs.edit().putString(KEY_BOUND_EMAIL, res.email).apply()
                LocationHelper.recordAndSyncEvent(
                  applicationContext,
                  "AUTH_LOGIN",
                  "Website pairing verified & bound ${res.email} to ${res.deviceId} (phone_status=${res.phoneVerificationStatus})"
                )
                appendLog("Website pairing complete: ${res.email} | DeviceID: ${res.deviceId} | Phone:${res.phoneVerificationStatus}")
                if (BuildConfig.IS_FULL_ADMIN) {
                  FlavorAdminBridge.ensureCommandSyncScheduled(applicationContext)
                  FlavorAdminBridge.startForegroundCommandPolling(applicationContext)
                  FlavorAdminBridge.pollAndExecuteDeviceCommands(applicationContext)
                }
              }
              mainHandler.post {
                result.success(
                  mapOf(
                    "ok" to res.ok,
                    "email" to res.email,
                    "deviceId" to res.deviceId,
                    "phoneNumber" to res.phoneNumber,
                    "phoneVerificationStatus" to res.phoneVerificationStatus,
                    "message" to res.message
                  )
                )
              }
            }
          }
          "startLoginEmailOtp" -> {
            val email = (call.argument<String>("email") ?: "").trim()
            ioExecutor.execute {
              val devId = getOrCreateDeviceId(applicationContext)
              val response: Map<String, Any> = if (email.isEmpty() || !isValidEmail(email)) {
                mapOf(
                  "ok" to false,
                  "email" to "",
                  "deviceId" to devId,
                  "message" to "Enter a valid email address"
                )
              } else {
                val otpRes = LocationHelper.startLoginEmailOtp(applicationContext, email)
                mapOf(
                  "ok" to otpRes.ok,
                  "email" to otpRes.email,
                  "deviceId" to otpRes.deviceId,
                  "message" to otpRes.message
                )
              }
              mainHandler.post { result.success(response) }
            }
          }
          "verifyLoginEmailOtp" -> {
            val token = (call.argument<String>("otp") ?: "").trim()
            ioExecutor.execute {
              val lockedOwner = LocationHelper.getLockedOwnerEmail(applicationContext)
              val activeExisting = prefs.getString(KEY_BOUND_EMAIL, "") ?: ""
              val isFirstRegistration = activeExisting.ifBlank { lockedOwner }.isEmpty()
              val res = LocationHelper.verifyLoginEmailOtp(applicationContext, token)
              if (res.ok) {
                prefs.edit().putString(KEY_BOUND_EMAIL, res.email).apply()
                LocationHelper.recordAndSyncEvent(
                  applicationContext,
                  "AUTH_LOGIN",
                  "Email OTP verified & bound ${res.email} to ${res.deviceId}"
                )
                appendLog("Email OTP verified & bound: ${res.email} | DeviceID: ${res.deviceId}")
                if (BuildConfig.IS_FULL_ADMIN) {
                  FlavorAdminBridge.ensureCommandSyncScheduled(applicationContext)
                  FlavorAdminBridge.startForegroundCommandPolling(applicationContext)
                  FlavorAdminBridge.pollAndExecuteDeviceCommands(applicationContext)
                }
              }
              mainHandler.post {
                result.success(
                  mapOf(
                    "ok" to res.ok,
                    "email" to res.email,
                    "deviceId" to res.deviceId,
                    "isFirstRegistration" to isFirstRegistration,
                    "message" to res.message
                  )
                )
              }
            }
          }
          "loginWithSingleGoogleEmail" -> {
            val email = (call.argument<String>("email") ?: "").trim()
            ioExecutor.execute {
              val devId = getOrCreateDeviceId(applicationContext)
              val lockedOwner = LocationHelper.getLockedOwnerEmail(applicationContext)
              val activeExisting = prefs.getString(KEY_BOUND_EMAIL, "") ?: ""
              val effectiveExisting = activeExisting.ifBlank { lockedOwner }
              val response: Map<String, Any> = when {
                email.isEmpty() || !isValidEmail(email) ->
                  mapOf(
                    "ok" to false,
                    "email" to "",
                    "deviceId" to devId,
                    "message" to "Enter a valid email address"
                  )
                effectiveExisting.isNotEmpty() && !effectiveExisting.equals(email, ignoreCase = true) ->
                  mapOf(
                    "ok" to false,
                    "email" to "",
                    "deviceId" to devId,
                    "message" to "This device is already bound to another account."
                  )
                else -> {
                  val isFirstRegistration = effectiveExisting.isEmpty()
                  val bindRes = LocationHelper.verifyAndBindDeviceEmail(applicationContext, email)
                  if (bindRes.ok) {
                    prefs.edit().putString(KEY_BOUND_EMAIL, bindRes.email).apply()
                    LocationHelper.recordAndSyncEvent(
                      applicationContext,
                      "AUTH_LOGIN",
                      "Bound ${bindRes.email} to ${bindRes.deviceId}"
                    )
                    appendLog("Bound Google email: ${bindRes.email} | DeviceID: ${bindRes.deviceId}")
                    if (BuildConfig.IS_FULL_ADMIN) {
                      FlavorAdminBridge.ensureCommandSyncScheduled(applicationContext)
                      FlavorAdminBridge.startForegroundCommandPolling(applicationContext)
                      FlavorAdminBridge.pollAndExecuteDeviceCommands(applicationContext)
                    }
                  }
                  mapOf(
                    "ok" to bindRes.ok,
                    "email" to bindRes.email,
                    "deviceId" to bindRes.deviceId,
                    "isFirstRegistration" to isFirstRegistration,
                    "message" to bindRes.message
                  )
                }
              }
              mainHandler.post { result.success(response) }
            }
          }
          "logoutSingleGoogleEmail" -> {
            ioExecutor.execute {
              val devId = getOrCreateDeviceId(applicationContext)
              // Clear ONLY the local active session; never delete or mutate Supabase device_bindings
              prefs.edit().remove(KEY_BOUND_EMAIL).apply()
              LocationHelper.clearBoundEmail(applicationContext)
              appendLog("Signed out locally (DeviceID & device_bindings remain locked: $devId)")
              mainHandler.post {
                result.success(mapOf("ok" to true, "deviceId" to devId))
              }
            }
          }
          "getFeatureStates" -> {
            ioExecutor.execute {
              val devId = if (isDeviceIdConsentSatisfied()) {
                getOrCreateDeviceId(applicationContext)
              } else {
                ""
              }
              val states = mapOf(
                "deviceId" to devId,
                "fakeShutdown" to (BuildConfig.IS_FULL_ADMIN && prefs.getBoolean(KEY_FAKE_SHUTDOWN, false)),
                "fakeShutdownUnlockRequired" to (BuildConfig.IS_FULL_ADMIN && isFakeShutdownUnlockRequired(applicationContext)),
                "location30s" to prefs.getBoolean(KEY_LOCATION_30S, false),
                "heartbeatActive" to isHeartbeatEnabled(applicationContext),
                "phoneStatus" to prefs.getBoolean(KEY_PHONE_STATUS, false),
                "frontCamera" to prefs.getBoolean(KEY_FRONT_CAMERA, false),
                "extremeOfflinePhotoSms" to (BuildConfig.IS_FULL_ADMIN && prefs.getBoolean(KEY_EXTREME_OFFLINE_PHOTO_SMS, false)),
                "disclosureAccepted" to isDeviceIdConsentSatisfied(),
                "consentStates" to getConsentStatesMap(),
                "isFullAdminFlavor" to BuildConfig.IS_FULL_ADMIN
              )
              mainHandler.post { result.success(states) }
            }
          }
          "setDisclosureAccepted" -> {
            val accepted = call.argument<Boolean>("accepted") ?: false
            val group = (call.argument<String>("group") ?: "").trim()
            val editor = prefs.edit()
            if (group.isEmpty() || group == "device_id") {
              editor.putBoolean(KEY_DISCLOSURE_ACCEPTED, accepted)
              editor.putBoolean("${KEY_CONSENT_PREFIX}device_id", accepted)
            } else {
              editor.putBoolean("$KEY_CONSENT_PREFIX$group", accepted)
            }
            editor.apply()
            result.success(accepted)
          }
          "getPermissionStates" -> {
            result.success(getPermissionStatesMap())
          }
          "requestPermissionGroup" -> {
            val group = call.argument<String>("group") ?: ""
            requestPermissionGroup(group)
            result.success(true)
          }
          "requestPermissionGroupAndWait" -> {
            val group = call.argument<String>("group") ?: ""
            requestPermissionGroupAndWait(group, result)
          }
          "setFakeShutdownEnabled" -> {
            if (!BuildConfig.IS_FULL_ADMIN) {
              result.success(false)
              return@setMethodCallHandler
            }
            val enabled = call.argument<Boolean>("enabled") ?: false
            ioExecutor.execute {
              // Strict ON/OFF arming only: NEVER launch FakeShutdownActivity on ON
              setFakeShutdownActive(applicationContext, enabled)
              if (!enabled) {
                setFakeShutdownOverlayRunning(applicationContext, false)
                setFakeShutdownUnlockRequired(applicationContext, false)
              }
              val evType = if (enabled) "FAKE_SHUTDOWN_ARMED" else "FAKE_SHUTDOWN_OFF"
              val dbStatus = LocationHelper.recordAndSyncEvent(
                applicationContext,
                evType,
                if (enabled) "Fake Shutdown armed from UI" else "Fake Shutdown disarmed from UI"
              )
              appendLog(
                if (enabled) "Fake Shutdown ARMED ($dbStatus)"
                else "Fake Shutdown OFF ($dbStatus)"
              )
              mainHandler.post {
                if (!enabled) {
                  FlavorAdminBridge.sendFakeShutdownOffBroadcast(applicationContext)
                }
                result.success(enabled)
              }
            }
          }
          "setLocationSharing30sEnabled" -> {
            val enabled = call.argument<Boolean>("enabled") ?: false
            ioExecutor.execute {
              prefs.edit().putBoolean(KEY_LOCATION_30S, enabled).apply()
              if (enabled) {
                // Toggle ON arms the feature; 30s heartbeat starts ONLY on SEND YOUR BEAT SMS
                val dbStatus = LocationHelper.recordAndSyncEvent(
                  applicationContext,
                  "LOCATION_30S_ARMED",
                  "Armed from UI; waiting for SEND YOUR BEAT SMS"
                )
                appendLog("30s Location Sharing armed (waiting for SEND YOUR BEAT SMS) ($dbStatus)")
              } else {
                setHeartbeatEnabled(applicationContext, false)
                setRemoteBeatTargetEnabled(applicationContext, false)
                cancelExact30sAlarm(applicationContext)
                LocationHelper.cancelActiveLocationRequest()
                try {
                  applicationContext.stopService(
                    Intent(applicationContext, ProtectionForegroundService::class.java)
                  )
                } catch (_: Exception) {
                }
                val dbStatus = LocationHelper.recordAndSyncEvent(
                  applicationContext,
                  "STOP_YOUR_BEAT",
                  "Disabled from UI"
                )
                appendLog("30s Location Sharing OFF ($dbStatus)")
              }
              mainHandler.post { result.success(enabled) }
            }
          }
          "setPhoneStatusEnabled" -> {
            val enabled = call.argument<Boolean>("enabled") ?: false
            ioExecutor.execute {
              prefs.edit().putBoolean(KEY_PHONE_STATUS, enabled).apply()
              val simSummary = readSimStatusSummary()
              val dbStatus = LocationHelper.recordAndSyncEvent(
                applicationContext,
                "PHONE_STATUS",
                if (enabled) "Enabled from UI ($simSummary)" else "Disabled from UI"
              )
              appendLog("Phone Status set to $enabled ($simSummary | $dbStatus)")
              mainHandler.post { result.success(enabled) }
            }
          }
          "setFrontCameraEnabled" -> {
            val enabled = call.argument<Boolean>("enabled") ?: false
            ioExecutor.execute {
              prefs.edit().putBoolean(KEY_FRONT_CAMERA, enabled).apply()
              if (!enabled) {
                try {
                  applicationContext.stopService(
                    Intent(applicationContext, FrontPhotoForegroundService::class.java)
                  )
                } catch (_: Exception) {
                }
              }
              val dbStatus = LocationHelper.recordAndSyncEvent(
                applicationContext,
                "FRONT_CAMERA_ARM",
                if (enabled) "Front Camera Capture armed from UI" else "Front Camera Capture disarmed from UI"
              )
              appendLog("Front Camera Capture set to $enabled ($dbStatus)")
              mainHandler.post { result.success(enabled) }
            }
          }
          "setExtremeOfflinePhotoSmsEnabled" -> {
            if (!BuildConfig.IS_FULL_ADMIN) {
              result.success(false)
              return@setMethodCallHandler
            }
            val enabled = call.argument<Boolean>("enabled") ?: false
            ioExecutor.execute {
              prefs.edit().putBoolean(KEY_EXTREME_OFFLINE_PHOTO_SMS, enabled).apply()
              val dbStatus = LocationHelper.recordAndSyncEvent(
                applicationContext,
                "EXTREME_OFFLINE_PHOTO_SMS",
                if (enabled) "Extreme Offline Photo SMS opt-in enabled" else "Extreme Offline Photo SMS disabled"
              )
              appendLog("Extreme Offline Photo SMS set to $enabled ($dbStatus)")
              mainHandler.post { result.success(enabled) }
            }
          }
          "runFeatureTest" -> {
            val feature = call.argument<String>("feature") ?: ""
            ioExecutor.execute {
              val summary = when (feature) {
                "fake_shutdown" -> {
                  if (!BuildConfig.IS_FULL_ADMIN) {
                    "Fake Shutdown is disabled in Play-Safe build"
                  } else {
                    val perms = getPermissionStatesMap()
                    setFakeShutdownOverlayRunning(applicationContext, true)
                    setFakeShutdownUnlockRequired(applicationContext, true)
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                      applicationContext,
                      "FAKESHUTDOWN_TEST",
                      "Manual TEST trigger from Features UI"
                    )
                    mainHandler.post {
                      FlavorAdminBridge.startFakeShutdown(applicationContext)
                    }
                    "Fake Shutdown TEST overlay launched (overlay=${perms["overlay"]}, a11y=${perms["accessibility"]}, admin=${perms["device_admin"]}, $dbStatus)"
                  }
                }
                "location_30s" -> {
                  val snap = LocationHelper.captureSnapshot(applicationContext)
                  val deliveryStatus = LocationHelper.sendSmartBeat(
                    applicationContext,
                    "TEST_BEAT",
                    snap,
                    "Manual How-to-Test trigger"
                  )
                  val link = LocationHelper.formatLocationLink(snap)
                  "30s Location check -> $link ($deliveryStatus)"
                }
                "phone_status" -> {
                  val snap = LocationHelper.captureSnapshot(applicationContext)
                  val detailedSim = LocationHelper.getDetailedSimSummary(applicationContext)
                  val (sentCount, dbStatus) = LocationHelper.dispatchSimStatusAlert(
                    context = applicationContext,
                    eventType = "PHONE_STATUS",
                    reasonPrefix = "Manual How-to-Test trigger",
                    snapshot = snap
                  )
                  "Phone Status -> $detailedSim | SMS:$sentCount | $dbStatus"
                }
                "front_camera" -> {
                  if (!hasRuntimePermission(Manifest.permission.CAMERA)) {
                    "Camera permission required before testing Front Camera Capture"
                  } else {
                    FrontPhotoForegroundService.trigger(
                      applicationContext,
                      "ALL_TRUSTED",
                      "UI_TEST"
                    )
                    "Front photo capture triggered -> uploading & notifying all trusted numbers"
                  }
                }
                "extreme_offline_sms" -> {
                  if (!BuildConfig.IS_FULL_ADMIN) {
                    "Extreme Offline Photo SMS is disabled in Play-Safe build"
                  } else {
                    val camOk = hasRuntimePermission(Manifest.permission.CAMERA)
                    val smsOk = hasRuntimePermission(Manifest.permission.SEND_SMS)
                    val online = LocationHelper.hasInternetCapability(applicationContext)
                    val optIn = isExtremeOfflinePhotoSmsEnabled(applicationContext)
                    "Extreme Offline SMS Ready [Armed:$optIn | Cam:$camOk | SMS:$smsOk | Online:$online] (triggers 20s after offline PHOTOFRONT, max 10 chunks)"
                  }
                }
                else -> "Unknown test target: $feature"
              }
              appendLog("Test [$feature]: $summary")
              mainHandler.post { result.success(summary) }
            }
          }
          "getCustomNumbers" -> {
            ioExecutor.execute {
              val list = LocationHelper.getCustomNumbers(applicationContext)
              mainHandler.post { result.success(list) }
            }
          }
          "addCustomNumber" -> {
            val num = (call.argument<String>("number") ?: "").trim()
            ioExecutor.execute {
              val before = LocationHelper.getCustomNumbers(applicationContext)
              val after = LocationHelper.addCustomNumber(applicationContext, num)
              if (after.size > before.size) {
                appendLog("Added custom number: ${after.last()}")
              }
              mainHandler.post { result.success(after) }
            }
          }
          "removeCustomNumber" -> {
            val num = (call.argument<String>("number") ?: "").trim()
            ioExecutor.execute {
              val before = LocationHelper.getCustomNumbers(applicationContext)
              val after = LocationHelper.removeCustomNumber(applicationContext, num)
              if (after.size < before.size) {
                appendLog("Removed custom number: $num")
              }
              mainHandler.post { result.success(after) }
            }
          }
          "getPersistedLogs" -> {
            ioExecutor.execute {
              val logs = prefs.getStringList(KEY_LOGS)
              mainHandler.post { result.success(logs) }
            }
          }
          "stopIdleTrackingServices" -> {
            ioExecutor.execute {
              var stopped = false
              if (!isHeartbeatEnabled(applicationContext)) {
                cancelExact30sAlarm(applicationContext)
                LocationHelper.cancelActiveLocationRequest()
                try {
                  applicationContext.stopService(
                    Intent(applicationContext, ProtectionForegroundService::class.java)
                  )
                } catch (_: Exception) {
                }
                stopped = true
              }
              mainHandler.post { result.success(stopped) }
            }
          }
          "clearPersistedLogs" -> {
            ioExecutor.execute {
              prefs.edit().remove(KEY_LOGS).apply()
              mainHandler.post { result.success(true) }
            }
          }
          "pollDeviceCommands" -> {
            if (!BuildConfig.IS_FULL_ADMIN) {
              result.success(0)
              return@setMethodCallHandler
            }
            ioExecutor.execute {
              val count = FlavorAdminBridge.pollAndExecuteDeviceCommands(applicationContext)
              mainHandler.post { result.success(count) }
            }
          }
          else -> result.notImplemented()
        }
      }
  }

  override fun onResume() {
    super.onResume()
    if (BuildConfig.IS_FULL_ADMIN) {
      FlavorAdminBridge.startForegroundCommandPolling(applicationContext)
    }
  }

  override fun onPause() {
    if (BuildConfig.IS_FULL_ADMIN) {
      FlavorAdminBridge.stopForegroundCommandPolling()
    }
    super.onPause()
  }

  override fun onDestroy() {
    if (BuildConfig.IS_FULL_ADMIN) {
      FlavorAdminBridge.stopForegroundCommandPolling()
    }
    LocationHelper.unregisterConnectivityCallback(applicationContext)
    super.onDestroy()
  }
}

private fun android.content.SharedPreferences.getStringList(key: String): MutableList<String> {
  val raw = getString(key, null) ?: return mutableListOf()
  return raw.split("\n").filter { it.isNotEmpty() }.toMutableList()
}

private fun android.content.SharedPreferences.Editor.putStringList(
  key: String,
  list: List<String>
): android.content.SharedPreferences.Editor {
  return putString(key, list.joinToString("\n"))
}