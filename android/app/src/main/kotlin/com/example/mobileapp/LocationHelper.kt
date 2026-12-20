package com.example.mobileapp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.media.MediaDrm
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Base64
import androidx.core.content.ContextCompat
import com.antitheft.tracker.BuildConfig
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

data class TelemetrySnapshot(
    val lat: Double?,
    val lon: Double?,
    val carrierSummary: String,
    val simNumbersSummary: String,
    val activeSimCount: Int
)

object LocationHelper {
    val SUPABASE_URL: String get() = BuildConfig.SUPABASE_URL
    val SUPABASE_ANON_KEY: String get() = BuildConfig.SUPABASE_ANON_KEY
    const val SUPABASE_TABLE = "device_locations"
    const val SUPABASE_BINDINGS_TABLE = "device_bindings"
    const val SUPABASE_CAPTURE_BUCKET = "device-captures"
    val PHOTO_EMAIL_ENDPOINT: String get() = "${SUPABASE_URL.trimEnd('/')}/functions/v1/send-photo-alert"

    private const val MIN_ACTIVE_LOCATION_INTERVAL_MS = 28_000L
    private const val MIN_ACTIVE_LOCATION_DISTANCE_M = 15f
    private const val BASE_FLUSH_BACKOFF_MS = 15_000L
    private const val MAX_FLUSH_BACKOFF_MS = 30 * 60 * 1000L
    private const val MAX_PENDING_PHOTOS = 15

    private const val PREFS_NAME = "antitheft_custom_numbers_prefs"
    private const val KEY_CUSTOM_NUMBERS_JSON = "custom_numbers_json"
    private const val KEY_AUTO_SIM_SIG = "last_auto_sim_signature"
    private const val KEY_AUTO_SIM_SENT_MS = "last_auto_sim_sent_ms"
    private const val KEY_PENDING_SIM_SMS_JSON = "pending_sim_sms_json"
    private const val MIN_AUTO_SIM_SMS_COOLDOWN_MS = 60_000L

    private const val AUTH_PREFS_NAME = "antitheft_device_auth_prefs"
    private const val KEY_BOUND_EMAIL = "bound_google_email"
    private const val KEY_LOCKED_OWNER_EMAIL = "locked_owner_email"
    private const val KEY_LOCKED_DEVICE_ID = "locked_device_id"
    private const val KEY_SUPABASE_ACCESS_TOKEN = "supabase_access_token"
    private const val KEY_SUPABASE_REFRESH_TOKEN = "supabase_refresh_token"
    private const val KEY_SUPABASE_TOKEN_EXPIRES_MS = "supabase_token_expires_ms"

    private const val DEVICE_ID_PREFS_NAME = "antitheft_immutable_device_id_prefs"
    private const val KEY_IMMUTABLE_DEVICE_ID = "immutable_device_id"
    private const val DEVICE_ID_BACKUP_FILE = "sentinel_immutable_device_id.txt"

    private const val DB_QUEUE_PREFS_NAME = "antitheft_db_queue_prefs"
    private const val KEY_PENDING_EVENTS_JSON = "pending_events_json"
    private const val KEY_PENDING_BINDING_JSON = "pending_binding_json"
    private const val KEY_PENDING_PHOTOS_JSON = "pending_photos_json"
    private const val MAX_PENDING_EVENTS = 100

    val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Exception) {
            }
            runnable.run()
        }, "RecoverySentinel-IO").apply {
            isDaemon = true
        }
    }

    init {
        try {
            System.setProperty("http.keepAlive", "true")
            System.setProperty("http.maxConnections", "4")
        } catch (_: Exception) {
        }
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val deviceIdLock = Any()
    @Volatile
    private var cachedDeviceId: String? = null

    private val dbQueueLock = Any()
    private val flushInFlight = AtomicBoolean(false)
    private val connectivityCallbackRegistered = AtomicBoolean(false)
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var consecutiveFlushFailures = 0
    @Volatile
    private var nextAllowedFlushElapsedMs = 0L
    @Volatile
    private var workingSchemaTier: Int? = null
    @Volatile
    private var activeLocationSignal: CancellationSignal? = null
    @Volatile
    private var lastActiveFixElapsedMs = 0L
    @Volatile
    private var lastKnownFixLocation: Location? = null

    data class BindingResult(
        val ok: Boolean,
        val email: String,
        val deviceId: String,
        val message: String
    )

    data class OtpVerifyResult(
        val ok: Boolean,
        val email: String,
        val accessToken: String,
        val message: String
    )

    private fun safePrefs(context: Context, name: String): android.content.SharedPreferences {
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
        return targetCtx.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    private fun deviceProtectedPrefs(context: Context, name: String): android.content.SharedPreferences {
        val appCtx = context.applicationContext
        val dpCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appCtx.createDeviceProtectedStorageContext()
        } else {
            appCtx
        }
        return dpCtx.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    private fun readBackupDeviceIdFile(context: Context): String? {
        val appCtx = context.applicationContext
        val dirs = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(appCtx.createDeviceProtectedStorageContext().noBackupFilesDir)
            }
            add(appCtx.noBackupFilesDir)
        }
        for (dir in dirs) {
            try {
                val f = File(dir, DEVICE_ID_BACKUP_FILE)
                if (f.exists()) {
                    val value = f.readText(Charsets.UTF_8).trim()
                    if (value.isNotBlank()) return value
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun writeBackupDeviceIdFile(context: Context, id: String) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val dpFile = File(
                    appCtx.createDeviceProtectedStorageContext().noBackupFilesDir,
                    DEVICE_ID_BACKUP_FILE
                )
                if (!dpFile.exists()) {
                    dpFile.writeText(id, Charsets.UTF_8)
                }
            } catch (_: Exception) {
            }
        }
        try {
            val file = File(appCtx.noBackupFilesDir, DEVICE_ID_BACKUP_FILE)
            if (!file.exists()) {
                file.writeText(id, Charsets.UTF_8)
            }
        } catch (_: Exception) {
        }
    }

    private fun readWidevineDeviceUniqueIdHex(): String? {
        val widevineUuid = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(widevineUuid)
            val bytes = drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (bytes.isNotEmpty()) {
                bytes.joinToString("") { "%02x".format(it) }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    drm?.close()
                } else {
                    @Suppress("DEPRECATION")
                    drm?.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun getOrCreateImmutableDeviceId(context: Context): String {
        cachedDeviceId?.let { return it }
        synchronized(deviceIdLock) {
            cachedDeviceId?.let { return it }
            val appCtx = context.applicationContext
            val dpPrefs = deviceProtectedPrefs(appCtx, DEVICE_ID_PREFS_NAME)
            val safeStorePrefs = safePrefs(appCtx, DEVICE_ID_PREFS_NAME)

            val widevineHex = readWidevineDeviceUniqueIdHex()
            val androidId = try {
                Settings.Secure.getString(
                    appCtx.contentResolver,
                    Settings.Secure.ANDROID_ID
                )?.trim()?.takeIf { it.isNotBlank() && it != "9774d56d682e549c" }
            } catch (_: Exception) {
                null
            }

            if (widevineHex != null || androidId != null) {
                val seed = listOf(
                    widevineHex ?: "NO_WIDEVINE",
                    androidId ?: "NO_AID",
                    Build.BOARD,
                    Build.MANUFACTURER,
                    Build.MODEL
                ).joinToString("|")
                val digestHex = MessageDigest.getInstance("SHA-256")
                    .digest(seed.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                    .take(24)
                    .uppercase(Locale.US)
                val generated = "WD-$digestHex"
                dpPrefs.edit().putString(KEY_IMMUTABLE_DEVICE_ID, generated).apply()
                safeStorePrefs.edit().putString(KEY_IMMUTABLE_DEVICE_ID, generated).apply()
                writeBackupDeviceIdFile(appCtx, generated)
                cachedDeviceId = generated
                return generated
            }

            val existing = sequenceOf(
                dpPrefs.getString(KEY_IMMUTABLE_DEVICE_ID, null),
                safeStorePrefs.getString(KEY_IMMUTABLE_DEVICE_ID, null),
                readBackupDeviceIdFile(appCtx)
            ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.firstOrNull()

            if (existing != null) {
                cachedDeviceId = existing
                return existing
            }

            val fallbackHex = UUID.randomUUID().toString().replace("-", "").take(24).uppercase(Locale.US)
            val fallbackId = "WD-$fallbackHex"
            dpPrefs.edit().putString(KEY_IMMUTABLE_DEVICE_ID, fallbackId).apply()
            safeStorePrefs.edit().putString(KEY_IMMUTABLE_DEVICE_ID, fallbackId).apply()
            writeBackupDeviceIdFile(appCtx, fallbackId)
            cachedDeviceId = fallbackId
            return fallbackId
        }
    }

    fun getBoundEmail(context: Context): String {
        return safePrefs(context, AUTH_PREFS_NAME)
            .getString(KEY_BOUND_EMAIL, "")
            ?.trim()
            .orEmpty()
    }

    fun getLockedOwnerEmail(context: Context): String {
        val prefs = safePrefs(context, AUTH_PREFS_NAME)
        val active = prefs.getString(KEY_BOUND_EMAIL, "")?.trim().orEmpty()
        if (active.isNotBlank()) return active
        return prefs.getString(KEY_LOCKED_OWNER_EMAIL, "")?.trim().orEmpty()
    }

    fun setBoundEmail(context: Context, email: String) {
        val normalized = email.trim().lowercase(Locale.US)
        val deviceId = getOrCreateImmutableDeviceId(context)
        val prefs = safePrefs(context, AUTH_PREFS_NAME)
        val editor = prefs.edit()
            .putString(KEY_BOUND_EMAIL, normalized)
            .putString(KEY_LOCKED_OWNER_EMAIL, normalized)
        if (prefs.getString(KEY_LOCKED_DEVICE_ID, null).isNullOrBlank()) {
            editor.putString(KEY_LOCKED_DEVICE_ID, deviceId)
        }
        editor.apply()
    }

    fun clearBoundEmail(context: Context) {
        // Clear ONLY active session; keep KEY_LOCKED_OWNER_EMAIL, KEY_LOCKED_DEVICE_ID, and Supabase device_bindings intact
        safePrefs(context, AUTH_PREFS_NAME)
            .edit()
            .remove(KEY_BOUND_EMAIL)
            .remove(KEY_SUPABASE_ACCESS_TOKEN)
            .remove(KEY_SUPABASE_REFRESH_TOKEN)
            .remove(KEY_SUPABASE_TOKEN_EXPIRES_MS)
            .apply()
    }

    private fun saveAuthSessionTokens(
        context: Context,
        accessToken: String,
        refreshToken: String,
        expiresInSec: Long
    ) {
        if (accessToken.isBlank()) return
        val expiresAtMs = System.currentTimeMillis() + (expiresInSec.coerceAtLeast(60L) * 1000L)
        safePrefs(context, AUTH_PREFS_NAME)
            .edit()
            .putString(KEY_SUPABASE_ACCESS_TOKEN, accessToken.trim())
            .putString(KEY_SUPABASE_REFRESH_TOKEN, refreshToken.trim())
            .putLong(KEY_SUPABASE_TOKEN_EXPIRES_MS, expiresAtMs)
            .apply()
    }

    internal fun getValidAuthAccessToken(context: Context): String {
        val prefs = safePrefs(context, AUTH_PREFS_NAME)
        val access = prefs.getString(KEY_SUPABASE_ACCESS_TOKEN, "").orEmpty().trim()
        val refresh = prefs.getString(KEY_SUPABASE_REFRESH_TOKEN, "").orEmpty().trim()
        val expiresAt = prefs.getLong(KEY_SUPABASE_TOKEN_EXPIRES_MS, 0L)
        val now = System.currentTimeMillis()

        if (access.count { it == '.' } == 2 && (expiresAt == 0L || now < (expiresAt - 60_000L))) {
            return access
        }

        if (refresh.isNotBlank() && isNetworkOnline(context)) {
            val payload = JSONObject().apply {
                put("refresh_token", refresh)
            }
            val (code, body) = postAuthEndpoint("token?grant_type=refresh_token", payload)
            if (code in 200..299 && body.isNotBlank()) {
                try {
                    val obj = JSONObject(body)
                    val newAccess = obj.optString("access_token", "").trim()
                    val newRefresh = obj.optString("refresh_token", refresh).trim()
                    val expiresIn = obj.optLong("expires_in", 3600L)
                    if (newAccess.count { it == '.' } == 2) {
                        saveAuthSessionTokens(context, newAccess, newRefresh, expiresIn)
                        return newAccess
                    }
                } catch (_: Exception) {
                }
            }
        }

        return if (access.count { it == '.' } == 2) access else SUPABASE_ANON_KEY
    }

    internal fun logSupabaseFailure(
        context: Context,
        op: String,
        code: Int,
        detail: String
    ) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val snippet = detail.replace("\n", " ").trim().take(180)
        val entry = "[$ts] SUPABASE_ERR [$op | HTTP:$code | ${snippet.ifBlank { "no response body" }}] (DB_DIAG)"
        MainActivity.appendPersistedLog(context, entry)
        MainActivity.emitEvent(entry, "DB_DIAG")
    }

    internal fun executeSupabaseHttp(
        method: String,
        endpoint: String,
        payload: JSONObject? = null,
        bearerToken: String = SUPABASE_ANON_KEY,
        preferHeader: String? = null,
        timeoutMs: Int = 6000
    ): Pair<Int, String> {
        if (SUPABASE_URL.contains("YOUR_PROJECT_ID") ||
            SUPABASE_ANON_KEY.contains("YOUR_SUPABASE_ANON_KEY")
        ) {
            return Pair(-1, "Supabase URL/Key not configured")
        }
        return try {
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .header("Accept", "application/json")
                .header("apikey", SUPABASE_ANON_KEY)

            // Only send Authorization: Bearer when token is a real 3-part JWT (access_token or legacy anon JWT),
            // because sb_publishable_... keys trigger PGRST301 JWT parse 401 errors in PostgREST.
            if (bearerToken.count { it == '.' } == 2) {
                reqBuilder.header("Authorization", "Bearer $bearerToken")
            }
            if (preferHeader != null) {
                reqBuilder.header("Prefer", preferHeader)
            }

            if (payload != null) {
                val body = payload.toString().toRequestBody(jsonMediaType)
                reqBuilder.method(method, body)
            } else {
                reqBuilder.method(method, null)
            }

            val client = if (timeoutMs != 6000) {
                httpClient.newBuilder()
                    .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .build()
            } else {
                httpClient
            }

            client.newCall(reqBuilder.build()).execute().use { response ->
                val respBody = response.body?.string().orEmpty()
                Pair(response.code, respBody)
            }
        } catch (e: Exception) {
            Pair(-1, e.message ?: e.javaClass.simpleName)
        }
    }

    internal fun querySupabaseRows(
        table: String,
        queryParams: String,
        timeoutMs: Int = 5500,
        bearerToken: String = SUPABASE_ANON_KEY
    ): Pair<Int, JSONArray?> {
        val endpoint = "${SUPABASE_URL.trimEnd('/')}/rest/v1/$table?$queryParams"
        val (code, body) = executeSupabaseHttp(
            method = "GET",
            endpoint = endpoint,
            bearerToken = bearerToken,
            timeoutMs = timeoutMs
        )
        return try {
            val arr = if (code in 200..299 && body.isNotBlank()) JSONArray(body) else null
            Pair(code, arr)
        } catch (_: Exception) {
            Pair(-1, null)
        }
    }

    private fun postJsonToSupabaseTable(
        table: String,
        payload: JSONObject,
        preferHeader: String = "return=minimal",
        timeoutMs: Int = 5500
    ): Pair<Int, String> {
        val endpoint = "${SUPABASE_URL.trimEnd('/')}/rest/v1/$table"
        return executeSupabaseHttp(
            method = "POST",
            endpoint = endpoint,
            payload = payload,
            preferHeader = preferHeader,
            timeoutMs = timeoutMs
        )
    }

    private fun postRpc(
        rpcName: String,
        payload: JSONObject,
        bearerToken: String = SUPABASE_ANON_KEY,
        timeoutMs: Int = 6000
    ): Pair<Int, String> {
        val endpoint = "${SUPABASE_URL.trimEnd('/')}/rest/v1/rpc/$rpcName"
        return executeSupabaseHttp(
            method = "POST",
            endpoint = endpoint,
            payload = payload,
            bearerToken = bearerToken,
            timeoutMs = timeoutMs
        )
    }

    private fun postAuthEndpoint(
        path: String,
        payload: JSONObject
    ): Pair<Int, String> {
        val endpoint = "${SUPABASE_URL.trimEnd('/')}/auth/v1/$path"
        return executeSupabaseHttp(
            method = "POST",
            endpoint = endpoint,
            payload = payload,
            timeoutMs = 7000
        )
    }

    private fun extractAuthError(body: String, fallback: String): String {
        return try {
            val obj = JSONObject(body)
            obj.optString("msg").ifBlank {
                obj.optString("error_description").ifBlank {
                    obj.optString("message").ifBlank { fallback }
                }
            }
        } catch (_: Exception) {
            fallback
        }
    }

    @Volatile
    private var pendingRecoveryEmail: String = ""
    @Volatile
    private var pendingLoginEmail: String = ""
    @Volatile
    private var pendingPairingCode: String = ""
    @Volatile
    private var pendingPairingEmail: String = ""

    data class PairingPreviewResult(
        val ok: Boolean,
        val sessionId: String,
        val maskedEmail: String,
        val expiresAt: String,
        val message: String
    )

    data class PairingCompleteResult(
        val ok: Boolean,
        val email: String,
        val deviceId: String,
        val phoneNumber: String,
        val phoneVerificationStatus: String,
        val message: String
    )

    fun getDetectedSimNumbersList(context: Context): List<String> {
        return try {
            val phoneStateGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
            val phoneNumsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_PHONE_NUMBERS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            if (!phoneStateGranted || !phoneNumsGranted) return emptyList()
            val subManager =
                context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val subs = subManager.activeSubscriptionInfoList ?: emptyList()
            subs.mapNotNull { sub ->
                try {
                    val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        subManager.getPhoneNumber(sub.subscriptionId)
                    } else {
                        @Suppress("DEPRECATION")
                        sub.number
                    }
                    raw?.trim()?.takeIf { it.any(Char::isDigit) }
                } catch (_: Exception) {
                    null
                }
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun previewPairingSession(context: Context, rawCode: String): PairingPreviewResult {
        val code = rawCode.trim()
        if (code.isEmpty()) {
            return PairingPreviewResult(false, "", "", "", "Enter the pairing code shown on the website.")
        }
        if (!isNetworkOnline(context)) {
            return PairingPreviewResult(false, "", "", "", "Internet connection is required to verify pairing code.")
        }
        val (rpcCode, rpcBody) = postRpc(
            "preview_pairing_session",
            JSONObject().apply { put("p_pairing_code", code) }
        )
        if (rpcCode !in 200..299 || rpcBody.isBlank()) {
            logSupabaseFailure(context, "rpc/preview_pairing_session", rpcCode, rpcBody)
            return PairingPreviewResult(false, "", "", "", "Unable to verify pairing code (HTTP $rpcCode).")
        }
        return try {
            val obj = if (rpcBody.trimStart().startsWith("[")) {
                JSONArray(rpcBody).optJSONObject(0) ?: JSONObject()
            } else {
                JSONObject(rpcBody)
            }
            val ok = obj.optBoolean("ok", false)
            if (!ok) {
                PairingPreviewResult(
                    false,
                    "",
                    "",
                    "",
                    obj.optString("message", "Invalid or expired pairing code.")
                )
            } else {
                PairingPreviewResult(
                    ok = true,
                    sessionId = obj.optString("session_id", ""),
                    maskedEmail = obj.optString("masked_email", ""),
                    expiresAt = obj.optString("expires_at", ""),
                    message = "Pairing session verified."
                )
            }
        } catch (_: Exception) {
            PairingPreviewResult(false, "", "", "", "Unexpected response from pairing service.")
        }
    }

    fun startPairingEmailOtp(
        context: Context,
        rawCode: String,
        rawEmail: String
    ): BindingResult {
        pendingPairingCode = ""
        pendingPairingEmail = ""
        val code = rawCode.trim()
        val email = rawEmail.trim().lowercase(Locale.US)
        val deviceId = getOrCreateImmutableDeviceId(context)

        if (code.isEmpty() || email.isEmpty()) {
            return BindingResult(false, "", deviceId, "Pairing code and matching account email are required.")
        }
        val lockedOwner = getLockedOwnerEmail(context).trim().lowercase(Locale.US)
        if (lockedOwner.isNotBlank() && !lockedOwner.equals(email, ignoreCase = true)) {
            return BindingResult(false, "", deviceId, "This device is already bound to another account.")
        }
        if (!isNetworkOnline(context)) {
            return BindingResult(false, "", deviceId, "Internet connection is required to send pairing OTP.")
        }

        val (rpcCode, rpcBody) = postRpc(
            "verify_pairing_session_email",
            JSONObject().apply {
                put("p_pairing_code", code)
                put("p_confirm_email", email)
            }
        )
        if (rpcCode !in 200..299 || rpcBody.isBlank()) {
            logSupabaseFailure(context, "rpc/verify_pairing_session_email", rpcCode, rpcBody)
            return BindingResult(false, "", deviceId, "Unable to validate pairing email (HTTP $rpcCode).")
        }
        try {
            val obj = if (rpcBody.trimStart().startsWith("[")) {
                JSONArray(rpcBody).optJSONObject(0) ?: JSONObject()
            } else {
                JSONObject(rpcBody)
            }
            if (!obj.optBoolean("ok", false)) {
                return BindingResult(
                    false,
                    "",
                    deviceId,
                    obj.optString("message", "Email does not match this pairing session.")
                )
            }
        } catch (_: Exception) {
            return BindingResult(false, "", deviceId, "Invalid pairing verification response.")
        }

        val otpPayload = JSONObject().apply {
            put("email", email)
            put("create_user", true)
        }
        val (otpCode, otpBody) = postAuthEndpoint("otp", otpPayload)
        if (otpCode !in 200..299) {
            return BindingResult(
                false,
                "",
                deviceId,
                extractAuthError(otpBody, "Failed to send OTP (HTTP $otpCode)")
            )
        }
        pendingPairingCode = code
        pendingPairingEmail = email
        return BindingResult(true, email, deviceId, "6-digit OTP sent to $email")
    }

    fun completeDevicePairing(
        context: Context,
        rawOtp: String,
        rawPhoneNumber: String
    ): PairingCompleteResult {
        val deviceId = getOrCreateImmutableDeviceId(context)
        val code = pendingPairingCode.trim()
        val email = pendingPairingEmail.trim().lowercase(Locale.US)
        val token = rawOtp.trim()
        val phone = rawPhoneNumber.trim()

        if (code.isEmpty() || email.isEmpty()) {
            return PairingCompleteResult(
                false, "", deviceId, "", "UNVERIFIED",
                "Pairing session expired. Start pairing again."
            )
        }
        if (token.length < 6) {
            return PairingCompleteResult(
                false, "", deviceId, "", "UNVERIFIED",
                "Enter the 6-digit OTP code."
            )
        }
        val verifyRes = verifyEmailOtpToken(context, email, token)
        if (!verifyRes.ok) {
            return PairingCompleteResult(false, "", deviceId, "", "UNVERIFIED", verifyRes.message)
        }

        val simNumbers = getDetectedSimNumbersList(context)
        val simArr = JSONArray().apply { simNumbers.forEach { put(it) } }
        val payload = JSONObject().apply {
            put("p_pairing_code", code)
            put("p_device_id", deviceId)
            put("p_device_model", Build.MODEL ?: "Android")
            if (phone.isNotBlank()) put("p_phone_number", phone) else put("p_phone_number", JSONObject.NULL)
            put("p_sim_numbers_json", simArr)
        }
        val bearer = getValidAuthAccessToken(context)
        val (rpcCode, rpcBody) = postRpc("complete_device_pairing", payload, bearerToken = bearer)
        if (rpcCode !in 200..299 || rpcBody.isBlank()) {
            clearBoundEmail(context)
            logSupabaseFailure(context, "rpc/complete_device_pairing", rpcCode, rpcBody)
            return PairingCompleteResult(
                false, "", deviceId, "", "UNVERIFIED",
                "Failed to complete device pairing (HTTP $rpcCode)."
            )
        }
        return try {
            val obj = if (rpcBody.trimStart().startsWith("[")) {
                JSONArray(rpcBody).optJSONObject(0) ?: JSONObject()
            } else {
                JSONObject(rpcBody)
            }
            if (!obj.optBoolean("ok", false)) {
                clearBoundEmail(context)
                PairingCompleteResult(
                    false, "", deviceId, "", "UNVERIFIED",
                    obj.optString("message", "Device pairing was rejected.")
                )
            } else {
                pendingPairingCode = ""
                pendingPairingEmail = ""
                setBoundEmail(context, email)
                PairingCompleteResult(
                    ok = true,
                    email = email,
                    deviceId = obj.optString("device_id", deviceId),
                    phoneNumber = obj.optString("phone_number", phone),
                    phoneVerificationStatus = obj.optString("phone_verification_status", "UNVERIFIED"),
                    message = obj.optString("message", "Device paired successfully.")
                )
            }
        } catch (_: Exception) {
            clearBoundEmail(context)
            PairingCompleteResult(false, "", deviceId, "", "UNVERIFIED", "Unexpected pairing response.")
        }
    }

    data class BiometricRecoveryStartResult(
        val ok: Boolean,
        val deviceId: String,
        val maskedEmail: String,
        val message: String
    )

    fun startLoginEmailOtp(context: Context, rawEmail: String): BindingResult {
        pendingLoginEmail = ""
        val email = rawEmail.trim().lowercase(Locale.US)
        val deviceId = getOrCreateImmutableDeviceId(context)
        if (email.isEmpty()) {
            return BindingResult(false, "", deviceId, "Enter a valid email address.")
        }
        val lockedOwner = getLockedOwnerEmail(context).trim().lowercase(Locale.US)
        if (lockedOwner.isNotBlank() && !lockedOwner.equals(email, ignoreCase = true)) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "This device is already bound to another account."
            )
        }
        if (!isNetworkOnline(context)) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "Internet connection is required to verify your email with OTP."
            )
        }

        // Prevent sending OTP to another person's email if this device is already bound
        val (rpcCode, rpcBody) = postRpc(
            "get_bound_email_for_device",
            JSONObject().apply { put("p_device_id", deviceId) }
        )
        if (rpcCode in 200..299 && rpcBody.isNotBlank()) {
            try {
                val obj = if (rpcBody.trimStart().startsWith("[")) {
                    JSONArray(rpcBody).optJSONObject(0) ?: JSONObject()
                } else {
                    JSONObject(rpcBody)
                }
                if (obj.optBoolean("ok", false)) {
                    val existingEmail = obj.optString("bound_email", "").trim().lowercase(Locale.US)
                    if (existingEmail.isNotBlank() && !existingEmail.equals(email, ignoreCase = true)) {
                        return BindingResult(
                            ok = false,
                            email = "",
                            deviceId = deviceId,
                            message = "This device is already bound to another account."
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        val otpPayload = JSONObject().apply {
            put("email", email)
            put("create_user", true)
        }
        val (otpCode, otpBody) = postAuthEndpoint("otp", otpPayload)
        if (otpCode !in 200..299) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = extractAuthError(otpBody, "Failed to send OTP (HTTP $otpCode)")
            )
        }
        pendingLoginEmail = email
        return BindingResult(
            ok = true,
            email = email,
            deviceId = deviceId,
            message = "6-digit OTP sent to $email"
        )
    }

    fun verifyLoginEmailOtp(context: Context, rawOtp: String): BindingResult {
        val deviceId = getOrCreateImmutableDeviceId(context)
        val email = pendingLoginEmail.trim().lowercase(Locale.US)
        val token = rawOtp.trim()
        if (email.isEmpty()) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "Login OTP session expired. Tap CONTINUE again."
            )
        }
        if (token.length < 6) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "Enter the 6-digit OTP code."
            )
        }
        val verifyRes = verifyEmailOtpToken(context, email, token)
        if (!verifyRes.ok) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = verifyRes.message
            )
        }
        val bindRes = verifyAndBindDeviceEmail(context, email)
        if (!bindRes.ok) {
            clearBoundEmail(context)
            return bindRes
        }
        pendingLoginEmail = ""
        return bindRes
    }

    fun maskEmail(rawEmail: String): String {
        val email = rawEmail.trim().lowercase(Locale.US)
        val atIdx = email.indexOf('@')
        if (atIdx <= 0 || atIdx >= email.length - 1) return ""
        val local = email.substring(0, atIdx)
        val domain = email.substring(atIdx + 1)
        val maskedLocal = when {
            local.length >= 4 -> "${local.take(2)}****${local.takeLast(2)}"
            local.length >= 2 -> "${local.take(1)}****${local.takeLast(1)}"
            else -> "${local.take(1)}****"
        }
        return "$maskedLocal@$domain"
    }

    fun startBiometricAccountRecovery(context: Context): BiometricRecoveryStartResult {
        pendingRecoveryEmail = ""
        val deviceId = getOrCreateImmutableDeviceId(context)
        if (!isNetworkOnline(context)) {
            return BiometricRecoveryStartResult(
                ok = false,
                deviceId = deviceId,
                maskedEmail = "",
                message = "Internet connection is required to look up your bound account and send OTP."
            )
        }

        val (rpcCode, rpcBody) = postRpc(
            "get_bound_email_for_device",
            JSONObject().apply { put("p_device_id", deviceId) }
        )

        var boundEmail = ""
        var maskedEmail = ""

        if (rpcCode in 200..299 && rpcBody.isNotBlank()) {
            try {
                val obj = if (rpcBody.trimStart().startsWith("[")) {
                    JSONArray(rpcBody).optJSONObject(0) ?: JSONObject()
                } else {
                    JSONObject(rpcBody)
                }
                val ok = obj.optBoolean("ok", false)
                if (!ok) {
                    return BiometricRecoveryStartResult(
                        ok = false,
                        deviceId = deviceId,
                        maskedEmail = "",
                        message = obj.optString("message", "No account is bound to this device yet.")
                    )
                }
                boundEmail = obj.optString("bound_email", "").trim().lowercase(Locale.US)
                maskedEmail = obj.optString("masked_email", "").trim().ifBlank { maskEmail(boundEmail) }
            } catch (_: Exception) {
            }
        } else if (rpcCode == 404) {
            val localOwner = getLockedOwnerEmail(context).trim().lowercase(Locale.US)
            if (localOwner.isNotBlank()) {
                boundEmail = localOwner
                maskedEmail = maskEmail(localOwner)
            }
        } else {
            return BiometricRecoveryStartResult(
                ok = false,
                deviceId = deviceId,
                maskedEmail = "",
                message = "Unable to look up bound account (HTTP $rpcCode)."
            )
        }

        if (boundEmail.isBlank()) {
            return BiometricRecoveryStartResult(
                ok = false,
                deviceId = deviceId,
                maskedEmail = "",
                message = "No account is bound to this device yet."
            )
        }

        // Allow creating the Supabase Auth user on demand so existing device_bindings
        // owners missing from auth.users do not fail with "Signups not allowed for otp".
        val otpPayload = JSONObject().apply {
            put("email", boundEmail)
            put("create_user", true)
        }
        val (otpCode, otpBody) = postAuthEndpoint("otp", otpPayload)
        if (otpCode !in 200..299) {
            return BiometricRecoveryStartResult(
                ok = false,
                deviceId = deviceId,
                maskedEmail = maskedEmail,
                message = extractAuthError(otpBody, "Failed to send OTP (HTTP $otpCode)")
            )
        }

        pendingRecoveryEmail = boundEmail
        return BiometricRecoveryStartResult(
            ok = true,
            deviceId = deviceId,
            maskedEmail = maskedEmail,
            message = "OTP sent to $maskedEmail"
        )
    }

    fun verifyBiometricRecoveryOtp(
        context: Context,
        rawOtp: String
    ): BindingResult {
        val deviceId = getOrCreateImmutableDeviceId(context)
        val email = pendingRecoveryEmail.trim().lowercase(Locale.US)
        val token = rawOtp.trim()
        if (email.isEmpty()) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "Recovery session expired. Tap Forgot Mail / Recover Account again."
            )
        }
        if (token.length < 6) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "Enter the 6-digit OTP code."
            )
        }
        val verifyRes = verifyEmailOtpToken(context, email, token)
        if (!verifyRes.ok) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = verifyRes.message
            )
        }
        pendingRecoveryEmail = ""
        setBoundEmail(context, email)
        return BindingResult(
            ok = true,
            email = email,
            deviceId = deviceId,
            message = "Account recovered and signed in."
        )
    }

    fun verifyEmailOtpToken(
        context: Context,
        rawEmail: String,
        rawOtp: String
    ): OtpVerifyResult {
        val email = rawEmail.trim().lowercase(Locale.US)
        val token = rawOtp.trim()
        if (email.isEmpty() || token.length < 6) {
            return OtpVerifyResult(false, "", "", "Enter valid email and 6-digit OTP.")
        }
        if (!isNetworkOnline(context)) {
            return OtpVerifyResult(false, "", "", "Internet connection is required.")
        }

        val verifyPayload = JSONObject().apply {
            put("email", email)
            put("token", token)
            put("type", "email")
        }
        val (verifyCode, verifyBody) = postAuthEndpoint("verify", verifyPayload)
        if (verifyCode !in 200..299) {
            return OtpVerifyResult(
                false,
                "",
                "",
                extractAuthError(verifyBody, "Invalid or expired OTP code.")
            )
        }

        val (accessToken, refreshToken, expiresIn) = try {
            val obj = JSONObject(verifyBody)
            Triple(
                obj.optString("access_token", "").trim(),
                obj.optString("refresh_token", "").trim(),
                obj.optLong("expires_in", 3600L)
            )
        } catch (_: Exception) {
            Triple("", "", 3600L)
        }
        if (accessToken.isBlank()) {
            return OtpVerifyResult(false, "", "", "OTP verification failed. Please try again.")
        }
        saveAuthSessionTokens(context, accessToken, refreshToken, expiresIn)
        return OtpVerifyResult(true, email, accessToken, "OTP verified.")
    }

    private fun savePendingBindingSync(context: Context, deviceId: String, email: String) {
        val obj = JSONObject().apply {
            put("device_id", deviceId)
            put("bound_email", email)
            put("device_model", Build.MODEL ?: "Android")
        }
        safePrefs(context, DB_QUEUE_PREFS_NAME)
            .edit()
            .putString(KEY_PENDING_BINDING_JSON, obj.toString())
            .apply()
        OfflineSyncWorker.enqueue(context)
    }

    private fun clearPendingBindingSync(context: Context) {
        safePrefs(context, DB_QUEUE_PREFS_NAME)
            .edit()
            .remove(KEY_PENDING_BINDING_JSON)
            .apply()
    }

    fun flushPendingBindingSync(context: Context): Boolean {
        if (!hasInternetCapability(context)) return false
        val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
        val raw = prefs.getString(KEY_PENDING_BINDING_JSON, null) ?: return false
        return try {
            val obj = JSONObject(raw)
            val deviceId = obj.optString("device_id", "").trim()
            val email = obj.optString("bound_email", "").trim().lowercase(Locale.US)
            val model = obj.optString("device_model", Build.MODEL ?: "Android")
            if (deviceId.isBlank() || email.isBlank()) {
                clearPendingBindingSync(context)
                return false
            }
            val rpcPayload = JSONObject().apply {
                put("p_device_id", deviceId)
                put("p_email", email)
                put("p_device_model", model)
            }
            val (rpcCode, rpcBody) = postRpc("bind_device_email", rpcPayload)
            if (rpcCode in 200..299 && rpcBody.isNotBlank()) {
                clearPendingBindingSync(context)
                return true
            }
            val nowIso = currentIsoTimestamp()
            val row = JSONObject().apply {
                put("device_id", deviceId)
                put("bound_email", email)
                put("device_model", model)
                put("is_active", true)
                put("bound_at", nowIso)
                put("updated_at", nowIso)
            }
            val (postCode, postBody) = postJsonToSupabaseTable(
                SUPABASE_BINDINGS_TABLE,
                row,
                "resolution=ignore-duplicates,return=minimal"
            )
            if (postCode in 200..299) {
                clearPendingBindingSync(context)
                true
            } else {
                logSupabaseFailure(context, "device_bindings_retry", postCode, postBody)
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun verifyAndBindDeviceEmail(context: Context, rawEmail: String): BindingResult {
        val email = rawEmail.trim().lowercase(Locale.US)
        val deviceId = getOrCreateImmutableDeviceId(context)
        val lockedOwner = getLockedOwnerEmail(context)

        if (lockedOwner.isNotBlank() && !lockedOwner.equals(email, ignoreCase = true)) {
            return BindingResult(
                ok = false,
                email = "",
                deviceId = deviceId,
                message = "This device is already bound to another account."
            )
        }

        if (hasInternetCapability(context)) {
            // Try Supabase RPC bind_device_email(p_device_id, p_email, p_device_model) first
            val rpcPayload = JSONObject().apply {
                put("p_device_id", deviceId)
                put("p_email", email)
                put("p_device_model", Build.MODEL ?: "Android")
            }
            val (rpcCode, rpcBody) = postRpc("bind_device_email", rpcPayload)
            if (rpcCode in 200..299 && rpcBody.isNotBlank()) {
                try {
                    val rpcJson = if (rpcBody.trimStart().startsWith("[")) {
                        JSONArray(rpcBody).optJSONObject(0) ?: JSONObject()
                    } else {
                        JSONObject(rpcBody)
                    }
                    val rpcOk = rpcJson.optBoolean("ok", true)
                    val rpcMsg = rpcJson.optString("message", "").trim()
                    if (!rpcOk) {
                        // Never expose any stored email in rejection message
                        val safeMsg = if (rpcMsg.contains("@") || rpcMsg.isBlank()) {
                            "This device is already bound to another account."
                        } else {
                            rpcMsg
                        }
                        return BindingResult(
                            ok = false,
                            email = "",
                            deviceId = deviceId,
                            message = safeMsg
                        )
                    }
                    clearPendingBindingSync(context)
                    setBoundEmail(context, email)
                    return BindingResult(
                        ok = true,
                        email = email,
                        deviceId = deviceId,
                        message = rpcMsg.ifBlank { "Logged in & bound to $deviceId" }
                    )
                } catch (_: Exception) {
                }
            } else {
                logSupabaseFailure(context, "rpc/bind_device_email", rpcCode, rpcBody)
            }

            // Fallback REST check + insert when bind_device_email RPC is unavailable
            val encodedDevice = URLEncoder.encode(deviceId, "UTF-8")
            val encodedEmail = URLEncoder.encode(email, "UTF-8")

            // 1. Ensure this device_id is not already bound to a different email
            val (devCode, devRows) = querySupabaseRows(
                SUPABASE_BINDINGS_TABLE,
                "device_id=eq.$encodedDevice&select=device_id,bound_email"
            )
            if (devCode in 200..299 && devRows != null && devRows.length() > 0) {
                val existingRow = devRows.optJSONObject(0)
                val remoteEmail = existingRow?.optString("bound_email", "").orEmpty().trim()
                if (remoteEmail.isNotBlank() && !remoteEmail.equals(email, ignoreCase = true)) {
                    return BindingResult(
                        ok = false,
                        email = "",
                        deviceId = deviceId,
                        message = "This device is already bound to another account."
                    )
                }
            }

            // 2. Multiple devices per verified email are allowed;
            //    only device_id -> single owner email immutability is enforced above.

            // 3. Insert immutable (device_id, bound_email) binding if not yet registered
            val alreadyMatches = (devCode in 200..299 && devRows != null && devRows.length() > 0)
            if (!alreadyMatches && devCode != 404) {
                val nowIso = currentIsoTimestamp()
                val fullBinding = JSONObject().apply {
                    put("device_id", deviceId)
                    put("bound_email", email)
                    put("device_model", Build.MODEL ?: "Android")
                    put("is_active", true)
                    put("bound_at", nowIso)
                    put("updated_at", nowIso)
                }
                val (postCode, postBody) = postJsonToSupabaseTable(
                    SUPABASE_BINDINGS_TABLE,
                    fullBinding,
                    "resolution=ignore-duplicates,return=minimal"
                )
                if (postCode == 400 || postCode == 422) {
                    val minimalBinding = JSONObject().apply {
                        put("device_id", deviceId)
                        put("bound_email", email)
                    }
                    val (minCode, minBody) = postJsonToSupabaseTable(
                        SUPABASE_BINDINGS_TABLE,
                        minimalBinding,
                        "resolution=ignore-duplicates,return=minimal"
                    )
                    if (minCode !in 200..299) {
                        logSupabaseFailure(context, "device_bindings_insert_min", minCode, minBody)
                        savePendingBindingSync(context, deviceId, email)
                    } else {
                        clearPendingBindingSync(context)
                    }
                } else if (postCode !in 200..299) {
                    logSupabaseFailure(context, "device_bindings_insert", postCode, postBody)
                    savePendingBindingSync(context, deviceId, email)
                } else {
                    clearPendingBindingSync(context)
                }
            }
        } else {
            savePendingBindingSync(context, deviceId, email)
        }

        setBoundEmail(context, email)
        return BindingResult(
            ok = true,
            email = email,
            deviceId = deviceId,
            message = "Logged in & bound to $deviceId"
        )
    }

    fun normalizePhoneDigits(raw: String?): String {
        val digits = raw.orEmpty().filter { it.isDigit() }.dropWhile { it == '0' }
        return if (digits.length >= 10) digits.takeLast(10) else digits
    }

    fun formatForSms(rawOrDigits: String): String {
        val trimmed = rawOrDigits.trim()
        val rawDigits = trimmed.filter { it.isDigit() }
        if (rawDigits.isEmpty()) return ""
        if (trimmed.startsWith("+")) {
            return "+$rawDigits"
        }
        val noLeadingZeros = rawDigits.dropWhile { it == '0' }
        if (noLeadingZeros.isEmpty()) return ""
        return when {
            noLeadingZeros.length == 10 -> "+91$noLeadingZeros"
            noLeadingZeros.length == 12 && noLeadingZeros.startsWith("91") -> "+$noLeadingZeros"
            else -> "+$noLeadingZeros"
        }
    }

    private fun phoneNumbersMatch(a: String?, b: String?): Boolean {
        val fullA = a.orEmpty().filter { it.isDigit() }.dropWhile { it == '0' }
        val fullB = b.orEmpty().filter { it.isDigit() }.dropWhile { it == '0' }
        if (fullA.isEmpty() || fullB.isEmpty()) return false
        if (fullA == fullB) return true
        val normA = normalizePhoneDigits(fullA)
        val normB = normalizePhoneDigits(fullB)
        return normA.length >= 10 && normA == normB
    }

    fun getCustomNumbers(context: Context): List<String> {
        val prefs = safePrefs(context, PREFS_NAME)
        val rawJson = prefs.getString(KEY_CUSTOM_NUMBERS_JSON, "[]") ?: "[]"
        return try {
            val arr = JSONArray(rawJson)
            val result = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val formatted = formatForSms(arr.optString(i, ""))
                val keyDigits = normalizePhoneDigits(formatted)
                if (keyDigits.length >= 7 &&
                    result.none { normalizePhoneDigits(it) == keyDigits }
                ) {
                    result.add(formatted)
                }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveCustomNumbers(context: Context, numbers: List<String>) {
        val arr = JSONArray()
        numbers.forEach { arr.put(it) }
        safePrefs(context, PREFS_NAME)
            .edit()
            .putString(KEY_CUSTOM_NUMBERS_JSON, arr.toString())
            .apply()
    }

    fun addCustomNumber(context: Context, rawNumber: String): List<String> {
        val formatted = formatForSms(rawNumber)
        val keyDigits = normalizePhoneDigits(formatted)
        val current = getCustomNumbers(context).toMutableList()
        if (keyDigits.length >= 7 &&
            current.none { normalizePhoneDigits(it) == keyDigits }
        ) {
            current.add(formatted)
            saveCustomNumbers(context, current)
        }
        return current
    }

    fun removeCustomNumber(context: Context, rawNumber: String): List<String> {
        val targetDigits = normalizePhoneDigits(rawNumber)
        val updated = getCustomNumbers(context).filterNot {
            normalizePhoneDigits(it) == targetDigits
        }
        saveCustomNumbers(context, updated)
        return updated
    }

    fun getAllAlertNumbers(context: Context): List<String> {
        return getCustomNumbers(context)
    }

    fun isCommandSender(context: Context, senderAddress: String?): Boolean {
        if (senderAddress.isNullOrBlank()) return false
        return getCustomNumbers(context).any { phoneNumbersMatch(it, senderAddress) }
    }

    fun hasInternetCapability(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isNetworkOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun acquireBoundedWakeLock(
        context: Context,
        tag: String,
        timeoutMs: Long
    ): PowerManager.WakeLock? {
        return try {
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RecoverySentinel:$tag").apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    fun releaseWakeLockSafe(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock != null && wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (_: Exception) {
        }
    }

    fun cancelActiveLocationRequest() {
        try {
            activeLocationSignal?.cancel()
        } catch (_: Exception) {
        } finally {
            activeLocationSignal = null
        }
    }

    fun hasPendingSync(context: Context): Boolean {
        val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
        if (!prefs.getString(KEY_PENDING_BINDING_JSON, null).isNullOrBlank()) return true
        val rawEvents = prefs.getString(KEY_PENDING_EVENTS_JSON, "[]") ?: "[]"
        if (rawEvents.length > 2) return true
        val rawPhotos = prefs.getString(KEY_PENDING_PHOTOS_JSON, "[]") ?: "[]"
        if (rawPhotos.length > 2) return true
        val rawSimSms = prefs.getString(KEY_PENDING_SIM_SMS_JSON, "[]") ?: "[]"
        return rawSimSms.length > 2
    }

    fun registerConnectivityCallback(context: Context) {
        if (!connectivityCallbackRegistered.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            connectivityCallbackRegistered.set(false)
            return
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) {
                    if (hasPendingSync(appCtx)) {
                        consecutiveFlushFailures = 0
                        nextAllowedFlushElapsedMs = 0L
                        ioExecutor.execute {
                            flushPendingDatabaseEvents(appCtx, forceImmediate = true)
                        }
                    }
                    if (BuildConfig.IS_FULL_ADMIN) {
                        FlavorAdminBridge.onInternetAvailable(appCtx)
                    }
                }
            }
        }
        activeNetworkCallback = callback
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (_: Exception) {
            activeNetworkCallback = null
            connectivityCallbackRegistered.set(false)
        }
    }

    fun unregisterConnectivityCallback(context: Context) {
        val callback = activeNetworkCallback ?: return
        activeNetworkCallback = null
        connectivityCallbackRegistered.set(false)
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }

    fun getLastKnownLocation(context: Context): Location? {
        val fineGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineGranted && !coarseGranted) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(
            LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )

        var bestLocation: Location? = null
        for (provider in providers) {
            try {
                if (lm.isProviderEnabled(provider)) {
                    val loc = lm.getLastKnownLocation(provider) ?: continue
                    if (bestLocation == null || loc.time > bestLocation.time) {
                        bestLocation = loc
                    }
                }
            } catch (_: SecurityException) {
            }
        }
        if (bestLocation != null) {
            lastKnownFixLocation = bestLocation
        }
        return bestLocation
    }

    private fun refreshBalancedLocationIfArmed(context: Context): Location? {
        val passiveLoc = getLastKnownLocation(context)
        if (!MainActivity.isHeartbeatEnabled(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return passiveLoc
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (passiveLoc != null && (nowElapsed - lastActiveFixElapsedMs) < MIN_ACTIVE_LOCATION_INTERVAL_MS) {
            return passiveLoc
        }
        val fineGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) return passiveLoc

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return passiveLoc
        val provider = when {
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            fineGranted && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> return passiveLoc
        }

        val signal = CancellationSignal()
        activeLocationSignal?.cancel()
        activeLocationSignal = signal
        val latch = CountDownLatch(1)
        var freshLoc: Location? = null
        try {
            // Use main executor so ioExecutor never blocks waiting for itself
            lm.getCurrentLocation(
                provider,
                signal,
                ContextCompat.getMainExecutor(context),
                Consumer { loc ->
                    freshLoc = loc
                    latch.countDown()
                }
            )
            latch.await(3, TimeUnit.SECONDS)
            signal.cancel()
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        } finally {
            if (activeLocationSignal === signal) {
                activeLocationSignal = null
            }
        }

        val candidate = freshLoc ?: passiveLoc
        if (freshLoc != null) {
            lastActiveFixElapsedMs = SystemClock.elapsedRealtime()
            val prev = lastKnownFixLocation
            if (prev == null || freshLoc!!.distanceTo(prev) >= MIN_ACTIVE_LOCATION_DISTANCE_M || freshLoc!!.time > prev.time) {
                lastKnownFixLocation = freshLoc
            }
        }
        return candidate
    }

    private fun resolveCleanOperator(
        sub: SubscriptionInfo,
        subTm: TelephonyManager,
        slotNum: Int
    ): String {
        val netOp = subTm.networkOperatorName?.trim()?.takeIf { it.isNotBlank() }
        val simOp = subTm.simOperatorName?.trim()?.takeIf { it.isNotBlank() }
        val carrier = sub.carrierName?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val display = sub.displayName?.toString()?.trim()?.takeIf {
            it.isNotBlank() && !it.startsWith("SIM", ignoreCase = true)
        }
        val candidates = listOfNotNull(netOp, simOp, carrier, display)
        return when {
            candidates.any {
                it.contains("VI", ignoreCase = true) ||
                    it.contains("VODAFONE", ignoreCase = true) ||
                    it.contains("IDEA", ignoreCase = true)
            } -> "Vi"
            candidates.any { it.contains("JIO", ignoreCase = true) } -> "Jio"
            candidates.any { it.contains("AIRTEL", ignoreCase = true) } -> "Airtel"
            candidates.any { it.contains("BSNL", ignoreCase = true) } -> "BSNL"
            else -> netOp ?: simOp ?: carrier ?: display ?: "SIM $slotNum"
        }
    }

    private fun simStateLabel(state: Int): String {
        return when (state) {
            TelephonyManager.SIM_STATE_READY -> "READY"
            TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
            TelephonyManager.SIM_STATE_PIN_REQUIRED -> "PIN_REQ"
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> "PUK_REQ"
            TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "NET_LOCKED"
            TelephonyManager.SIM_STATE_NOT_READY -> "NOT_READY"
            TelephonyManager.SIM_STATE_PERM_DISABLED -> "PERM_DISABLED"
            TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "IO_ERR"
            TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "RESTRICTED"
            else -> "UNKNOWN"
        }
    }

    private fun resolveSimPhoneNumber(
        context: Context,
        subManager: SubscriptionManager,
        sub: SubscriptionInfo
    ): String {
        val hasPhoneStatePerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val hasPhoneNumbersPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_NUMBERS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (!hasPhoneStatePerm) return "PermDenied"
        if (!hasPhoneNumbersPerm) return "PhoneNumPermNeeded"

        return try {
            val rawNum = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                subManager.getPhoneNumber(sub.subscriptionId)
            } else {
                @Suppress("DEPRECATION")
                sub.number
            }
            rawNum?.trim()?.takeIf { it.isNotBlank() } ?: "Unavailable (Carrier Hidden)"
        } catch (_: SecurityException) {
            "PermDenied"
        } catch (_: Exception) {
            "Unavailable (Carrier Hidden)"
        }
    }

    fun getDetailedSimSummary(context: Context): String {
        return try {
            val phoneGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
            if (!phoneGranted) {
                return "SIM:Permission Pending"
            }

            val subManager =
                context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val subs: List<SubscriptionInfo> = (subManager.activeSubscriptionInfoList ?: emptyList())
                .sortedBy { if (it.simSlotIndex >= 0) it.simSlotIndex else Int.MAX_VALUE }
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

            if (subs.isEmpty()) {
                val stateName = simStateLabel(tm.simState)
                return "SIM:ABSENT($stateName)"
            }

            val details = subs.mapIndexed { idx, sub ->
                val slotNum = if (sub.simSlotIndex >= 0) sub.simSlotIndex + 1 else idx + 1
                val subTm = tm.createForSubscriptionId(sub.subscriptionId)
                val opName = resolveCleanOperator(sub, subTm, slotNum)
                val phoneNum = resolveSimPhoneNumber(context, subManager, sub)
                val stateStr = simStateLabel(subTm.simState)
                val roamingStr = try {
                    if (subManager.isNetworkRoaming(sub.subscriptionId) || subTm.isNetworkRoaming) {
                        "Roam:Yes"
                    } else {
                        "Roam:No"
                    }
                } catch (_: Exception) {
                    "Roam:Unk"
                }
                val iccidOrSub = try {
                    val rawIccid = sub.iccId?.trim().orEmpty()
                    if (rawIccid.length >= 4) "ICCID:*${rawIccid.takeLast(4)}" else "Sub:${sub.subscriptionId}"
                } catch (_: SecurityException) {
                    "Sub:${sub.subscriptionId}"
                } catch (_: Exception) {
                    "Sub:${sub.subscriptionId}"
                }
                "SIM$slotNum:$opName($stateStr,Slot:${sub.simSlotIndex},$iccidOrSub,$roamingStr,$phoneNum)"
            }
            details.joinToString(" | ")
        } catch (_: SecurityException) {
            "SIM:Permission Required"
        } catch (_: Exception) {
            "SIM:Unavailable"
        }
    }

    fun buildSimStatusSmsBody(
        context: Context,
        tag: String,
        snapshot: TelemetrySnapshot = captureSnapshot(context)
    ): String {
        val batPct = getBatteryPercent(context)
        val batLabel = if (batPct >= 0) "$batPct%" else "N/A"
        val simDetail = getDetailedSimSummary(context)
        return "[$tag] Bat:$batLabel | $simDetail | ${formatLocationLink(snapshot)}"
    }

    fun shouldSendAutoSimAlert(context: Context, signature: String): Boolean {
        val prefs = safePrefs(context, PREFS_NAME)
        val now = System.currentTimeMillis()
        val lastSig = prefs.getString(KEY_AUTO_SIM_SIG, "") ?: ""
        val lastMs = prefs.getLong(KEY_AUTO_SIM_SENT_MS, 0L)
        if (signature == lastSig && (now - lastMs) < MIN_AUTO_SIM_SMS_COOLDOWN_MS) {
            return false
        }
        // Also enforce a 10s minimum rate limit across rapid dual-SIM churn broadcasts
        if (lastMs > 0L && (now - lastMs) < 10_000L && signature.startsWith(lastSig.substringBefore("|"))) {
            return false
        }
        prefs.edit()
            .putString(KEY_AUTO_SIM_SIG, signature)
            .putLong(KEY_AUTO_SIM_SENT_MS, now)
            .apply()
        return true
    }

    private fun enqueuePendingSimSmsRetry(context: Context, body: String) {
        synchronized(dbQueueLock) {
            val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
            val arr = try {
                JSONArray(prefs.getString(KEY_PENDING_SIM_SMS_JSON, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            if (arr.length() >= 3) return
            arr.put(JSONObject().apply {
                put("body", body)
                put("ts", System.currentTimeMillis())
            })
            prefs.edit().putString(KEY_PENDING_SIM_SMS_JSON, arr.toString()).apply()
        }
        OfflineSyncWorker.enqueue(context)
    }

    fun flushPendingSimSmsRetries(context: Context): Int {
        synchronized(dbQueueLock) {
            val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
            val arr = try {
                JSONArray(prefs.getString(KEY_PENDING_SIM_SMS_JSON, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            if (arr.length() == 0) return 0

            val remaining = JSONArray()
            var sentBatches = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val body = obj.optString("body", "").trim()
                if (body.isBlank()) continue
                if (sendSmsToAllAlertNumbers(context, body) > 0) {
                    sentBatches++
                } else {
                    val ageMs = System.currentTimeMillis() - obj.optLong("ts", 0L)
                    if (ageMs < 6 * 60 * 60 * 1000L) {
                        remaining.put(obj)
                    }
                }
            }
            prefs.edit().putString(KEY_PENDING_SIM_SMS_JSON, remaining.toString()).apply()
            return sentBatches
        }
    }

    fun dispatchSimStatusAlert(
        context: Context,
        eventType: String,
        reasonPrefix: String,
        snapshot: TelemetrySnapshot = captureSnapshot(context)
    ): Pair<Int, String> {
        val detailedSim = getDetailedSimSummary(context)
        val batPct = getBatteryPercent(context)
        val batLabel = if (batPct >= 0) "$batPct%" else "N/A"
        val smsBody = "[$eventType] Bat:$batLabel | $detailedSim | ${formatLocationLink(snapshot)}"
        val sentCount = sendSmsToAllAlertNumbers(context, smsBody)
        if (sentCount == 0 && ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.SEND_SMS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            enqueuePendingSimSmsRetry(context, smsBody)
        }
        val dbStatus = recordAndSyncEvent(
            context,
            eventType,
            "$reasonPrefix | Bat:$batLabel | $detailedSim",
            snapshot
        )
        return Pair(sentCount, dbStatus)
    }

    fun getDualSimDetails(context: Context): Triple<String, String, Int> {
        return try {
            val phoneGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED

            if (!phoneGranted) {
                return Triple("Permission Pending", "Grant Phone Permission", 0)
            }

            val subManager =
                context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val subs: List<SubscriptionInfo> = (subManager.activeSubscriptionInfoList ?: emptyList())
                .sortedBy { if (it.simSlotIndex >= 0) it.simSlotIndex else Int.MAX_VALUE }
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

            if (subs.isEmpty()) {
                val fallback = tm.simOperatorName?.trim()?.takeIf { it.isNotBlank() }
                    ?: tm.networkOperatorName?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Unknown"
                return Triple(fallback, "No Active SIM", 0)
            }

            val operatorList = mutableListOf<String>()
            val numberList = mutableListOf<String>()

            subs.forEachIndexed { idx, sub ->
                val slotNum = if (sub.simSlotIndex >= 0) sub.simSlotIndex + 1 else idx + 1
                val subTm = tm.createForSubscriptionId(sub.subscriptionId)
                val opName = resolveCleanOperator(sub, subTm, slotNum)
                val phoneNum = resolveSimPhoneNumber(context, subManager, sub)

                operatorList.add("SIM$slotNum: $opName")
                numberList.add("SIM$slotNum: $phoneNum")
            }

            Triple(
                operatorList.joinToString(" | "),
                numberList.joinToString(" | "),
                subs.size
            )
        } catch (_: SecurityException) {
            Triple("Permission Required", "Permission Required", 0)
        }
    }

    fun captureSnapshot(context: Context, allowBalancedRefresh: Boolean = false): TelemetrySnapshot {
        val loc = if (allowBalancedRefresh) {
            refreshBalancedLocationIfArmed(context)
        } else {
            getLastKnownLocation(context)
        }
        val (opSummary, numSummary, count) = getDualSimDetails(context)
        return TelemetrySnapshot(
            lat = loc?.latitude,
            lon = loc?.longitude,
            carrierSummary = opSummary,
            simNumbersSummary = numSummary,
            activeSimCount = count
        )
    }

    fun formatLocationLink(snapshot: TelemetrySnapshot): String {
        val latitude = snapshot.lat
        val longitude = snapshot.lon
        return if (latitude != null && longitude != null) {
            "https://maps.google.com/?q=$latitude,$longitude"
        } else {
            "GPS:Unavailable"
        }
    }

    internal fun currentIsoTimestamp(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun buildEventPayload(
        context: Context,
        eventType: String,
        reason: String,
        snapshot: TelemetrySnapshot,
        timestampIso: String,
        schemaTier: Int,
        boundEmailOverride: String? = null,
        photoPath: String? = null,
        photoUrl: String? = null
    ): JSONObject {
        val deviceId = getOrCreateImmutableDeviceId(context)
        val email = boundEmailOverride?.trim()?.takeIf { it.isNotBlank() }
            ?: getLockedOwnerEmail(context).ifBlank { "unbound_device" }
        val cleanReason = reason.trim().ifBlank { eventType }

        return JSONObject().apply {
            when (schemaTier) {
                0 -> {
                    // Full schema: device_id + bound_email + device_email + event_type + event_reason + event_timestamp + tag + photo fields
                    put("device_id", deviceId)
                    put("bound_email", email)
                    put("device_email", email)
                    put("event_type", eventType)
                    put("tag", eventType)
                    put("event_reason", cleanReason)
                    put("event_timestamp", timestampIso)
                    if (!photoPath.isNullOrBlank()) put("photo_path", photoPath)
                    if (!photoUrl.isNullOrBlank()) put("photo_url", photoUrl)
                }
                1 -> {
                    // Medium schema without event_reason/event_timestamp/photo columns
                    put("device_id", deviceId)
                    put("bound_email", email)
                    put("device_email", email)
                    put("event_type", eventType)
                    put("tag", "$eventType | $cleanReason | $timestampIso")
                }
                2 -> {
                    // Core schema with device_id + device_email + tag
                    put("device_id", deviceId)
                    put("device_email", email)
                    put("tag", "$eventType | $cleanReason | $timestampIso")
                }
                else -> {
                    // Legacy fallback schema if device_id column isn't created yet
                    put("device_email", email)
                    put("tag", "[$deviceId] $eventType | $cleanReason | $timestampIso")
                }
            }
            if (snapshot.lat != null) put("lat", snapshot.lat) else put("lat", JSONObject.NULL)
            if (snapshot.lon != null) put("lon", snapshot.lon) else put("lon", JSONObject.NULL)
            put("maps_url", formatLocationLink(snapshot))
            put("carrier_summary", snapshot.carrierSummary)
            put("sim_numbers_summary", snapshot.simNumbersSummary)
            put("active_sim_count", snapshot.activeSimCount)
        }
    }

    private fun postPayloadToSupabase(
        payload: JSONObject,
        timeoutMs: Int = 6000
    ): Pair<Int, String> {
        return postJsonToSupabaseTable(SUPABASE_TABLE, payload, "return=minimal", timeoutMs)
    }

    private fun postEventWithSchemaFallback(
        context: Context,
        eventType: String,
        reason: String,
        snapshot: TelemetrySnapshot,
        timestampIso: String,
        boundEmailOverride: String? = null,
        timeoutMs: Int = 6000,
        photoPath: String? = null,
        photoUrl: String? = null
    ): Boolean {
        val startTier = workingSchemaTier ?: 0
        var lastCode = -1
        var lastBody = ""
        for (tier in startTier..3) {
            val payload = buildEventPayload(
                context = context,
                eventType = eventType,
                reason = reason,
                snapshot = snapshot,
                timestampIso = timestampIso,
                schemaTier = tier,
                boundEmailOverride = boundEmailOverride,
                photoPath = photoPath,
                photoUrl = photoUrl
            )
            val (code, body) = postPayloadToSupabase(payload, timeoutMs)
            if (code in 200..299) {
                workingSchemaTier = tier
                return true
            }
            lastCode = code
            lastBody = body
            if (code == 400 || code == 404 || code == 422) {
                continue
            }
            logSupabaseFailure(context, "device_locations[$eventType]", lastCode, lastBody)
            return false
        }
        logSupabaseFailure(context, "device_locations[$eventType]", lastCode, lastBody)
        return false
    }

    private fun enqueuePendingEvent(
        context: Context,
        eventType: String,
        reason: String,
        snapshot: TelemetrySnapshot,
        timestampIso: String,
        photoPath: String? = null,
        photoUrl: String? = null
    ) {
        synchronized(dbQueueLock) {
            val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
            val raw = prefs.getString(KEY_PENDING_EVENTS_JSON, "[]") ?: "[]"
            val arr = try {
                JSONArray(raw)
            } catch (_: Exception) {
                JSONArray()
            }
            val item = JSONObject().apply {
                put("device_id", getOrCreateImmutableDeviceId(context))
                put("bound_email", getLockedOwnerEmail(context).ifBlank { "unbound_device" })
                put("event_type", eventType)
                put("event_reason", reason)
                put("event_timestamp", timestampIso)
                if (snapshot.lat != null) put("lat", snapshot.lat) else put("lat", JSONObject.NULL)
                if (snapshot.lon != null) put("lon", snapshot.lon) else put("lon", JSONObject.NULL)
                put("carrier_summary", snapshot.carrierSummary)
                put("sim_numbers_summary", snapshot.simNumbersSummary)
                put("active_sim_count", snapshot.activeSimCount)
                if (!photoPath.isNullOrBlank()) put("photo_path", photoPath)
                if (!photoUrl.isNullOrBlank()) put("photo_url", photoUrl)
            }
            arr.put(item)
            val trimmed = if (arr.length() > MAX_PENDING_EVENTS) {
                JSONArray().apply {
                    for (i in (arr.length() - MAX_PENDING_EVENTS) until arr.length()) {
                        put(arr.getJSONObject(i))
                    }
                }
            } else {
                arr
            }
            prefs.edit().putString(KEY_PENDING_EVENTS_JSON, trimmed.toString()).apply()
        }
        OfflineSyncWorker.enqueue(context)
    }

    fun flushPendingDatabaseEvents(context: Context, forceImmediate: Boolean = false): Int {
        if (!hasInternetCapability(context)) return 0
        if (!hasPendingSync(context)) {
            consecutiveFlushFailures = 0
            nextAllowedFlushElapsedMs = 0L
            return 0
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!forceImmediate && nowElapsed < nextAllowedFlushElapsedMs) {
            return 0
        }
        if (!flushInFlight.compareAndSet(false, true)) {
            return 0
        }

        val wakeLock = acquireBoundedWakeLock(context, "QueueFlush", 15_000L)
        try {
            flushPendingBindingSync(context)
            flushPendingSimSmsRetries(context)
            val flushedPhotos = flushPendingPhotos(context)
            synchronized(dbQueueLock) {
                val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
                val raw = prefs.getString(KEY_PENDING_EVENTS_JSON, "[]") ?: "[]"
                val arr = try {
                    JSONArray(raw)
                } catch (_: Exception) {
                    JSONArray()
                }
                if (arr.length() == 0) {
                    if (flushedPhotos == 0 && !hasPendingSync(context)) {
                        consecutiveFlushFailures = 0
                        nextAllowedFlushElapsedMs = 0L
                    }
                    return flushedPhotos
                }

                val remaining = JSONArray()
                var flushedCount = flushedPhotos
                var stopUploading = false

                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (stopUploading) {
                        remaining.put(obj)
                        continue
                    }
                    val lat = if (obj.isNull("lat")) null else obj.optDouble("lat")
                    val lon = if (obj.isNull("lon")) null else obj.optDouble("lon")
                    val snap = TelemetrySnapshot(
                        lat = lat,
                        lon = lon,
                        carrierSummary = obj.optString("carrier_summary", "Unknown"),
                        simNumbersSummary = obj.optString("sim_numbers_summary", "Unavailable"),
                        activeSimCount = obj.optInt("active_sim_count", 0)
                    )
                    val evType = obj.optString("event_type", "EVENT")
                    val evReason = obj.optString("event_reason", evType)
                    val evTs = obj.optString("event_timestamp", currentIsoTimestamp())
                    val evEmail = obj.optString("bound_email", "").takeIf { it.isNotBlank() }
                    val evPhotoPath = obj.optString("photo_path", "").takeIf { it.isNotBlank() }
                    val evPhotoUrl = obj.optString("photo_url", "").takeIf { it.isNotBlank() }

                    if (postEventWithSchemaFallback(
                            context = context,
                            eventType = evType,
                            reason = evReason,
                            snapshot = snap,
                            timestampIso = evTs,
                            boundEmailOverride = evEmail,
                            photoPath = evPhotoPath,
                            photoUrl = evPhotoUrl
                        )
                    ) {
                        flushedCount++
                    } else {
                        stopUploading = true
                        remaining.put(obj)
                    }
                }

                prefs.edit().putString(KEY_PENDING_EVENTS_JSON, remaining.toString()).commit()
                if (stopUploading || hasPendingSync(context)) {
                    val shift = minOf(consecutiveFlushFailures, 7)
                    consecutiveFlushFailures++
                    nextAllowedFlushElapsedMs =
                        SystemClock.elapsedRealtime() + minOf(BASE_FLUSH_BACKOFF_MS shl shift, MAX_FLUSH_BACKOFF_MS)
                } else {
                    consecutiveFlushFailures = 0
                    nextAllowedFlushElapsedMs = 0L
                }
                return flushedCount
            }
        } finally {
            releaseWakeLockSafe(wakeLock)
            flushInFlight.set(false)
        }
    }

    fun recordAndSyncEvent(
        context: Context,
        eventType: String,
        reason: String,
        snapshot: TelemetrySnapshot = captureSnapshot(context)
    ): String {
        val timestampIso = currentIsoTimestamp()
        if (hasInternetCapability(context)) {
            if (postEventWithSchemaFallback(context, eventType, reason, snapshot, timestampIso)) {
                consecutiveFlushFailures = 0
                nextAllowedFlushElapsedMs = 0L
                flushPendingDatabaseEvents(context, forceImmediate = false)
                return "DB_SENT"
            }
        }
        enqueuePendingEvent(context, eventType, reason, snapshot, timestampIso)
        return "DB_QUEUED"
    }

    fun recordAndSyncEventFast(
        context: Context,
        eventType: String,
        reason: String,
        snapshot: TelemetrySnapshot = captureSnapshot(context),
        timeoutMs: Int = 2500
    ): String {
        val timestampIso = currentIsoTimestamp()
        if (hasInternetCapability(context)) {
            if (postEventWithSchemaFallback(
                    context = context,
                    eventType = eventType,
                    reason = reason,
                    snapshot = snapshot,
                    timestampIso = timestampIso,
                    timeoutMs = timeoutMs
                )
            ) {
                return "DB_SENT"
            }
        }
        enqueuePendingEvent(context, eventType, reason, snapshot, timestampIso)
        return "DB_QUEUED"
    }

    fun postLocationToSupabase(
        context: Context,
        tag: String,
        snapshot: TelemetrySnapshot
    ): Boolean {
        return postEventWithSchemaFallback(
            context = context,
            eventType = tag,
            reason = tag,
            snapshot = snapshot,
            timestampIso = currentIsoTimestamp()
        )
    }

    fun sendSmartBeat(
        context: Context,
        tag: String,
        snapshot: TelemetrySnapshot,
        reason: String = "30s beat"
    ): String {
        val dbStatus = recordAndSyncEvent(context, tag, reason, snapshot)
        val smsSent = sendBeatSmsToCommandNumber(context, tag, snapshot)
        val smsStatus = if (smsSent) "SMS_SENT" else "SMS_SKIPPED"
        return "$dbStatus|$smsStatus"
    }

    fun sendSmsToNumber(
        context: Context,
        targetNumber: String,
        body: String
    ): Boolean {
        return FlavorAdminBridge.sendSmsToNumber(context, targetNumber, body)
    }

    private fun dispatchReplySms(context: Context, replyTarget: String, body: String): Boolean {
        return if (replyTarget == "ALL_TRUSTED") {
            sendSmsToAllAlertNumbers(context, body) > 0
        } else {
            sendSmsToNumber(context, replyTarget, body)
        }
    }

    fun sendSmsToAllAlertNumbers(context: Context, body: String): Int {
        var sentCount = 0
        for (target in getAllAlertNumbers(context)) {
            if (sendSmsToNumber(context, target, body)) {
                sentCount++
            }
        }
        return sentCount
    }

    fun sendRecoverySms(context: Context, tag: String, snapshot: TelemetrySnapshot): Boolean {
        val locText = formatLocationLink(snapshot)
        val body = "[$tag] ${snapshot.carrierSummary} | ${snapshot.simNumbersSummary} | $locText"
        return sendSmsToAllAlertNumbers(context, body) > 0
    }

    fun sendBeatSmsToCommandNumber(
        context: Context,
        tag: String,
        snapshot: TelemetrySnapshot
    ): Boolean {
        val locText = formatLocationLink(snapshot)
        val body = "[$tag] ${snapshot.carrierSummary} | ${snapshot.simNumbersSummary} | $locText"
        return sendSmsToAllAlertNumbers(context, body) > 0
    }

    private fun getBatteryPercent(context: Context): Int {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun uploadPhotoBytesToSupabase(
        context: Context,
        photoFile: File,
        objectPath: String
    ): Pair<Boolean, String> {
        if (!photoFile.exists()) return Pair(false, "")
        return try {
            val bytes = photoFile.readBytes()
            val endpoint = "${SUPABASE_URL.trimEnd('/')}/storage/v1/object/$SUPABASE_CAPTURE_BUCKET/$objectPath"
            val req = Request.Builder()
                .url(endpoint)
                .header("apikey", SUPABASE_ANON_KEY)
                .header("x-upsert", "true")
                .post(bytes.toRequestBody("image/jpeg".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.code in 200..299) {
                    val publicUrl =
                        "${SUPABASE_URL.trimEnd('/')}/storage/v1/object/public/$SUPABASE_CAPTURE_BUCKET/$objectPath"
                    Pair(true, publicUrl)
                } else {
                    logSupabaseFailure(context, "storage/$SUPABASE_CAPTURE_BUCKET", resp.code, body)
                    Pair(false, "")
                }
            }
        } catch (e: Exception) {
            logSupabaseFailure(
                context,
                "storage/$SUPABASE_CAPTURE_BUCKET",
                -1,
                e.message ?: e.javaClass.simpleName
            )
            Pair(false, "")
        }
    }

    private fun sendPhotoEmailNotification(
        context: Context,
        boundEmail: String,
        deviceId: String,
        photoUrl: String,
        storagePath: String,
        snapshot: TelemetrySnapshot,
        timestampIso: String
    ): String {
        if (boundEmail.isBlank() || boundEmail == "unbound_device") {
            return "EMAIL_SKIPPED(UNBOUND)"
        }
        val batPct = getBatteryPercent(context)
        val batLabel = if (batPct >= 0) "$batPct%" else "N/A"
        val payload = JSONObject().apply {
            put("to", boundEmail)
            put("bound_email", boundEmail)
            put("subject", "Recovery Sentinel Front Photo [$deviceId]")
            put("device_id", deviceId)
            put("photo_url", photoUrl)
            put("photo_path", storagePath)
            put("storage_path", storagePath)
            put("maps_url", formatLocationLink(snapshot))
            put("timestamp", timestampIso)
            put("carrier", snapshot.carrierSummary)
            put("battery", batLabel)
            put("battery_pct", batLabel)
            put(
                "message",
                "Front camera photo captured at $timestampIso (Battery: $batLabel). View: $photoUrl | Location: ${formatLocationLink(snapshot)}"
            )
        }
        val endpoint = PHOTO_EMAIL_ENDPOINT
        val endpointPath = endpoint.substringAfter(SUPABASE_URL.trimEnd('/'), endpoint)
        val (code, respBody) = executeSupabaseHttp(
            method = "POST",
            endpoint = endpoint,
            payload = payload,
            timeoutMs = 7000
        )
        return if (code in 200..299) {
            "EMAIL_SENT"
        } else {
            val snippet = respBody.replace("\n", " ").trim().take(120)
            logSupabaseFailure(context, endpointPath, code, snippet)
            if (snippet.isNotBlank()) {
                "EMAIL_SKIPPED(HTTP_$code:$snippet)"
            } else {
                "EMAIL_SKIPPED(HTTP_$code)"
            }
        }
    }

    private fun enqueuePendingPhoto(
        context: Context,
        filePath: String,
        deviceId: String,
        objectPath: String,
        timestampIso: String,
        replyTarget: String,
        snapshot: TelemetrySnapshot,
        boundEmail: String,
        eventType: String,
        eventReason: String
    ) {
        synchronized(dbQueueLock) {
            val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
            val raw = prefs.getString(KEY_PENDING_PHOTOS_JSON, "[]") ?: "[]"
            val arr = try {
                JSONArray(raw)
            } catch (_: Exception) {
                JSONArray()
            }
            val item = JSONObject().apply {
                put("file_path", filePath)
                put("device_id", deviceId)
                put("object_path", objectPath)
                put("timestamp_iso", timestampIso)
                put("reply_target", replyTarget)
                put("bound_email", boundEmail)
                put("event_type", eventType)
                put("event_reason", eventReason)
                if (snapshot.lat != null) put("lat", snapshot.lat) else put("lat", JSONObject.NULL)
                if (snapshot.lon != null) put("lon", snapshot.lon) else put("lon", JSONObject.NULL)
                put("carrier_summary", snapshot.carrierSummary)
                put("sim_numbers_summary", snapshot.simNumbersSummary)
                put("active_sim_count", snapshot.activeSimCount)
                put("extreme_sent", false)
            }
            arr.put(item)
            val trimmed = if (arr.length() > MAX_PENDING_PHOTOS) {
                JSONArray().apply {
                    for (i in 0 until (arr.length() - MAX_PENDING_PHOTOS)) {
                        val droppedPath = arr.optJSONObject(i)?.optString("file_path", "").orEmpty()
                        if (droppedPath.isNotBlank()) {
                            try {
                                File(droppedPath).delete()
                            } catch (_: Exception) {
                            }
                        }
                    }
                    for (i in (arr.length() - MAX_PENDING_PHOTOS) until arr.length()) {
                        put(arr.getJSONObject(i))
                    }
                }
            } else {
                arr
            }
            prefs.edit().putString(KEY_PENDING_PHOTOS_JSON, trimmed.toString()).apply()
        }
        OfflineSyncWorker.enqueue(context)
    }

    internal fun markPendingPhotoExtremeSentIfOffline(
        context: Context,
        filePath: String
    ): Boolean {
        return synchronized(dbQueueLock) {
            if (hasInternetCapability(context)) return@synchronized false
            val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
            val arr = try {
                JSONArray(prefs.getString(KEY_PENDING_PHOTOS_JSON, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            var matched = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("file_path") == filePath && !obj.optBoolean("extreme_sent", false)) {
                    obj.put("extreme_sent", true)
                    matched = true
                    break
                }
            }
            if (matched) {
                prefs.edit().putString(KEY_PENDING_PHOTOS_JSON, arr.toString()).apply()
            }
            matched
        }
    }

    fun flushPendingPhotos(context: Context): Int {
        if (!hasInternetCapability(context)) return 0
        synchronized(dbQueueLock) {
            val prefs = safePrefs(context, DB_QUEUE_PREFS_NAME)
            val raw = prefs.getString(KEY_PENDING_PHOTOS_JSON, "[]") ?: "[]"
            val arr = try {
                JSONArray(raw)
            } catch (_: Exception) {
                JSONArray()
            }
            if (arr.length() == 0) return 0

            val remaining = JSONArray()
            var syncedCount = 0
            var stopUploading = false

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (stopUploading) {
                    remaining.put(obj)
                    continue
                }
                val filePath = obj.optString("file_path", "")
                val file = File(filePath)
                if (!file.exists()) {
                    continue
                }
                val objectPath = obj.optString("object_path", "")
                val timestampIso = obj.optString("timestamp_iso", currentIsoTimestamp())
                val replyTarget = obj.optString("reply_target", "ALL_TRUSTED").ifBlank { "ALL_TRUSTED" }
                val boundEmail = obj.optString("bound_email", getLockedOwnerEmail(context))
                val evType = obj.optString("event_type", "PHOTO_FRONT").ifBlank { "PHOTO_FRONT" }
                val evReasonBase = obj.optString("event_reason", "Queued front photo uploaded")
                val lat = if (obj.isNull("lat")) null else obj.optDouble("lat")
                val lon = if (obj.isNull("lon")) null else obj.optDouble("lon")
                val snap = TelemetrySnapshot(
                    lat = lat,
                    lon = lon,
                    carrierSummary = obj.optString("carrier_summary", "Unknown"),
                    simNumbersSummary = obj.optString("sim_numbers_summary", "Unavailable"),
                    activeSimCount = obj.optInt("active_sim_count", 0)
                )

                val existingUrl = obj.optString("uploaded_url", "").trim()
                val (ok, publicUrl) = if (existingUrl.isNotBlank()) {
                    Pair(true, existingUrl)
                } else {
                    uploadPhotoBytesToSupabase(context, file, objectPath)
                }
                if (!ok) {
                    stopUploading = true
                    remaining.put(obj)
                    continue
                }
                if (existingUrl.isBlank()) {
                    obj.put("uploaded_url", publicUrl)
                }

                val deviceId = getOrCreateImmutableDeviceId(context)
                val dbOk = postEventWithSchemaFallback(
                    context = context,
                    eventType = evType,
                    reason = "$evReasonBase | View: $publicUrl",
                    snapshot = snap,
                    timestampIso = timestampIso,
                    boundEmailOverride = boundEmail.takeIf { it.isNotBlank() },
                    photoPath = objectPath,
                    photoUrl = publicUrl
                )
                if (!dbOk) {
                    stopUploading = true
                    remaining.put(obj)
                    continue
                }
                val emailStatus = sendPhotoEmailNotification(
                    context = context,
                    boundEmail = boundEmail,
                    deviceId = deviceId,
                    photoUrl = publicUrl,
                    storagePath = objectPath,
                    snapshot = snap,
                    timestampIso = timestampIso
                )
                val shortTs = timestampIso.take(19).replace("T", " ")
                val batPct = getBatteryPercent(context)
                val batLabel = if (batPct >= 0) "$batPct%" else "N/A"
                val smsSent = dispatchReplySms(
                    context,
                    replyTarget,
                    "[PHOTO_FRONT_SYNCED] $shortTs | Bat:$batLabel | View: $publicUrl | ${formatLocationLink(snap)}"
                )
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                syncedCount++

                val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val entry =
                    "[$ts] PHOTO_FRONT_SYNCED [DB:${if (dbOk) "OK" else "FAIL"} | $emailStatus | SMS:${if (smsSent) "OK" else "SKIP"}]"
                MainActivity.appendPersistedLog(context, entry)
                MainActivity.emitEvent(entry, "PHOTO_SYNC")
            }

            prefs.edit().putString(KEY_PENDING_PHOTOS_JSON, remaining.toString()).commit()
            return syncedCount
        }
    }

    fun processCapturedFrontPhoto(
        context: Context,
        photoFile: File,
        replyTarget: String,
        sourceLabel: String
    ): String {
        val deviceId = getOrCreateImmutableDeviceId(context)
        val boundEmail = getLockedOwnerEmail(context)
        val snapshot = captureSnapshot(context)
        val timestampIso = currentIsoTimestamp()
        val hhmmss = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val stampSlug = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val objectPath = "$deviceId/${stampSlug}_${UUID.randomUUID().toString().take(8)}.jpg"

        val photoEventType = if (sourceLabel == "SMS_CMD") "SMS_PHOTO" else "PHOTO_FRONT"
        val photoEventReason = "Front photo captured ($sourceLabel)"

        if (hasInternetCapability(context)) {
            val (uploadOk, publicUrl) = uploadPhotoBytesToSupabase(context, photoFile, objectPath)
            if (uploadOk) {
                val dbOk = postEventWithSchemaFallback(
                    context = context,
                    eventType = photoEventType,
                    reason = "$photoEventReason | View: $publicUrl",
                    snapshot = snapshot,
                    timestampIso = timestampIso,
                    photoPath = objectPath,
                    photoUrl = publicUrl
                )
                if (!dbOk) {
                    enqueuePendingEvent(
                        context = context,
                        eventType = photoEventType,
                        reason = "$photoEventReason | View: $publicUrl",
                        snapshot = snapshot,
                        timestampIso = timestampIso,
                        photoPath = objectPath,
                        photoUrl = publicUrl
                    )
                }
                val emailStatus = sendPhotoEmailNotification(
                    context = context,
                    boundEmail = boundEmail,
                    deviceId = deviceId,
                    photoUrl = publicUrl,
                    storagePath = objectPath,
                    snapshot = snapshot,
                    timestampIso = timestampIso
                )
                val batPct = getBatteryPercent(context)
                val batLabel = if (batPct >= 0) "$batPct%" else "N/A"
                val smsSent = dispatchReplySms(
                    context,
                    replyTarget,
                    "[PHOTO_FRONT] Captured $hhmmss | Bat:$batLabel | View: $publicUrl | ${formatLocationLink(snapshot)}"
                )
                try {
                    photoFile.delete()
                } catch (_: Exception) {
                }
                return "UPLOADED|$emailStatus|DB:${if (dbOk) "SENT" else "QUEUED"}|SMS:${if (smsSent) "SENT" else "SKIPPED"}"
            }
        }

        // Offline fallback (or upload failure): SMS immediately + persist photo queue + WorkManager + optional extreme fallback
        val batPct = getBatteryPercent(context)
        val batLabel = if (batPct >= 0) "$batPct%" else "N/A"
        val offlineSms =
            "[PHOTO_FRONT] Photo captured offline & queued | $hhmmss | Bat:$batLabel | ${formatLocationLink(snapshot)}"
        val smsSent = dispatchReplySms(context, replyTarget, offlineSms)

        enqueuePendingPhoto(
            context = context,
            filePath = photoFile.absolutePath,
            deviceId = deviceId,
            objectPath = objectPath,
            timestampIso = timestampIso,
            replyTarget = replyTarget,
            snapshot = snapshot,
            boundEmail = boundEmail,
            eventType = photoEventType,
            eventReason = photoEventReason
        )

        if (BuildConfig.IS_FULL_ADMIN && MainActivity.isExtremeOfflinePhotoSmsEnabled(context)) {
            FlavorAdminBridge.scheduleExtremeOfflineFallback(context, photoFile.absolutePath, replyTarget)
        }
        return "QUEUED|Bat:$batLabel|SMS:${if (smsSent) "SENT" else "SKIPPED"}"
    }
}