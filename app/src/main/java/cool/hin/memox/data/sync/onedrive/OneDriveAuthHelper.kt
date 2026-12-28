package cool.hin.memox.data.sync.onedrive

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.preference.PreferenceManager
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Handles OAuth2 PKCE flow against the Microsoft identity platform (v2.0 endpoint),
 * plus access-token storage and automatic refresh.
 *
 * The redirect URI is the custom scheme `memox://onedrive-auth`, which is registered
 * as an intent-filter on MainActivity. When the browser redirects back, MainActivity
 * forwards the URI to [handleRedirect].
 */
object OneDriveAuthHelper {

    const val REDIRECT_URI = "memox://onedrive-auth"

    private const val CLIENT_ID = "770514b5-57d6-4cef-9789-bd2a181865d0"
    private const val SCOPES = "User.Read Files.ReadWrite offline_access"
    private const val AUTH_URL = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
    private const val TOKEN_URL = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
    private const val GRAPH_ME_URL = "https://graph.microsoft.com/v1.0/me"
    private const val GRAPH_PHOTO_URL = "https://graph.microsoft.com/v1.0/me/photo/\$value"
    private const val AVATAR_FILE_NAME = "onedrive_avatar.jpg"
    private const val SYNC_ACCOUNT = "onedrive_sync_account"
    private val refreshLock = Any()

    /** Cheap local target check for alarms and the sync center. Never expose a name or token. */
    internal fun syncAccount(context: Context): String =
        PreferenceManager.getDefaultSharedPreferences(context).getString(SYNC_ACCOUNT, "").orEmpty()

    private fun saveAccount(context: Context, account: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(SYNC_ACCOUNT, account).apply()
    }

    /** Existing installations predate the Graph identity field. Give that sign-in a durable scope. */
    @Synchronized
    internal fun ensureSyncAccount(context: Context): String {
        val prefs = MemoXPreferences.getInstance(context)
        if (prefs.onedriveRefreshToken.getFreshValue().isBlank()) return ""
        return syncAccount(context).ifEmpty {
            UUID.randomUUID().toString().also { saveAccount(context, it) }
        }
    }

    private val httpClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

    /** Whether the user currently has a (possibly expired) refresh token stored. */
    fun isLoggedIn(context: Context): Boolean {
        val prefs = MemoXPreferences.getInstance(context)
        return prefs.onedriveRefreshToken.value.isNotEmpty()
    }

    /**
     * Build the Microsoft consent URL and stash the PKCE verifier + state so that
     * [handleRedirect] can complete the exchange. Open the returned URL in a Custom Tab.
     */
    fun buildAuthUrl(context: Context): String {
        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        val state = generateState()

        // Persist verifier + state so the exchange survives even if the process is killed.
        val prefs = MemoXPreferences.getInstance(context)
        prefs.onedrivePkceVerifier.save(verifier)
        prefs.onedriveOauthState.save(state)

        return Uri.parse(AUTH_URL).buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("prompt", "select_account")
            .build()
            .toString()
    }

    /**
     * Called by MainActivity when it receives the `memox://onedrive-auth` redirect.
     * Exchanges the authorization code for tokens, stores them, and fetches the account name.
     * Returns an error message on failure, or null on success.
     */
    suspend fun handleRedirect(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        val error = uri.getQueryParameter("error")
        val errorDesc = uri.getQueryParameter("error_description")

        if (error != null) return@withContext "$error: $errorDesc"
        if (code == null) return@withContext "No authorization code in redirect"

        val prefs = MemoXPreferences.getInstance(context)
        val expectedState = prefs.onedriveOauthState.getFreshValue()
        if (state == null || state != expectedState) return@withContext "State mismatch (possible CSRF)"

        val verifier = prefs.onedrivePkceVerifier.getFreshValue()
        if (verifier.isEmpty()) return@withContext "Missing PKCE verifier"

        try {
            val tokenResponse = exchangeCodeForTokens(code, verifier)
            val token = tokenResponse.text("access_token") ?: return@withContext "Missing access token"
            if (tokenResponse.text("refresh_token") == null) return@withContext "Missing refresh token"
            val profile = fetchProfile(token)
            val identity = profile?.text("id")?.encodeUtf8()?.sha256()?.hex() ?: UUID.randomUUID().toString()
            val mail = profile?.text("mail") ?: profile?.text("userPrincipalName")
            val name = profile?.text("displayName")
            val display = if (name != null && mail != null) "$name ($mail)" else mail ?: name ?: "Microsoft account"
            synchronized(this@OneDriveAuthHelper) {
                if (prefs.onedriveOauthState.getFreshValue() != state) return@withContext "Sign-in expired"
                if (syncAccount(context) != identity) {
                    // A different sign-in must not inherit another account's background uploads.
                    SyncRouter.configure(context, MemoXPreferences.PROVIDER_ONEDRIVE, false, false)
                    prefs.onedriveLastSyncTime.save(0L)
                }
                // Publish the new identity last. An in-flight refresh cannot put the old credentials back.
                saveAccount(context, "")
                prefs.onedriveRefreshToken.save("")
                storeTokenResponse(context, tokenResponse)
                prefs.onedriveAccount.save(display)
                prefs.onedrivePkceVerifier.save("")
                prefs.onedriveOauthState.save("")
                saveAccount(context, identity)
            }
            fetchAndStoreAvatar(context)
            // Signing in only connects the account. A delayed redirect must not switch providers.
            null
        } catch (e: Exception) {
            e.message ?: "Token exchange failed"
        }
    }

    /** Called on IO. Serialize refreshes, but never hold the sign-in lock during a network call. */
    internal fun accessToken(context: Context, account: String): String? = synchronized(refreshLock) {
        val prefs = MemoXPreferences.getInstance(context)
        val refresh = synchronized(this) {
            if (account.isEmpty() || syncAccount(context) != account) return null
            val token = prefs.onedriveAccessToken.getFreshValue()
            if (token.isNotEmpty() && System.currentTimeMillis() < prefs.onedriveTokenExpiresAt.getFreshValue() - 60_000) {
                return token
            }
            prefs.onedriveRefreshToken.getFreshValue().ifEmpty { return null }
        }
        try {
            val response = refreshTokens(refresh)
            synchronized(this) {
                if (syncAccount(context) != account || prefs.onedriveRefreshToken.getFreshValue() != refresh) return null
                val token = response.text("access_token") ?: return null
                storeTokenResponse(context, response)
                token
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Clears all stored OneDrive credentials. */
    @Synchronized
    fun signOut(context: Context) {
        val prefs = MemoXPreferences.getInstance(context)
        saveAccount(context, "")
        SyncRouter.configure(context, MemoXPreferences.PROVIDER_ONEDRIVE, enabled = false, autoSync = false)
        prefs.onedriveLastSyncTime.save(0L)
        prefs.onedriveAccessToken.save("")
        prefs.onedriveRefreshToken.save("")
        prefs.onedriveTokenExpiresAt.save(0L)
        prefs.onedriveAccount.save("")
        prefs.onedrivePkceVerifier.save("")
        prefs.onedriveOauthState.save("")
        File(context.filesDir, AVATAR_FILE_NAME).takeIf { it.exists() }?.delete()
    }

    private suspend fun exchangeCodeForTokens(code: String, verifier: String): JSONObject {
        val body = buildString {
            append("client_id=").append(CLIENT_ID)
            append("&grant_type=authorization_code")
            append("&code=").append(Uri.encode(code))
            append("&redirect_uri=").append(Uri.encode(REDIRECT_URI))
            append("&code_verifier=").append(Uri.encode(verifier))
            append("&scope=").append(Uri.encode(SCOPES))
        }
        return postTokenRequest(body)
    }

    private fun refreshTokens(refreshToken: String): JSONObject {
        val body = buildString {
            append("client_id=").append(CLIENT_ID)
            append("&grant_type=refresh_token")
            append("&refresh_token=").append(Uri.encode(refreshToken))
            append("&scope=").append(Uri.encode(SCOPES))
        }
        return postTokenRequest(body)
    }

    private fun postTokenRequest(body: String): JSONObject {
        val request =
            Request.Builder()
                .url(TOKEN_URL)
                .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
        httpClient.newCall(request).execute().use { response ->
            val responseBody = response.body?.string()
                ?: throw Exception("Empty token response")
            if (!response.isSuccessful) {
                val error = try {
                    JSONObject(responseBody).optString("error_description")
                        .takeIf { it.isNotEmpty() }
                        ?: JSONObject(responseBody).optString("error")
                } catch (_: Exception) {
                    "HTTP ${response.code}"
                }
                throw Exception(error)
            }
            return JSONObject(responseBody)
        }
    }

    private fun storeTokenResponse(context: Context, json: JSONObject) {
        val prefs = MemoXPreferences.getInstance(context)
        val accessToken = json.getString("access_token")
        val expiresIn = json.optLong("expires_in", 3600)
        val refreshToken = json.optString("refresh_token", "")
            .takeIf { it.isNotEmpty() }

        prefs.onedriveAccessToken.save(accessToken)
        prefs.onedriveTokenExpiresAt.save(System.currentTimeMillis() + expiresIn * 1000)
        if (refreshToken != null) {
            prefs.onedriveRefreshToken.save(refreshToken)
        }
    }

    private fun fetchProfile(token: String): JSONObject? {
        val request = Request.Builder().url(GRAPH_ME_URL).header("Authorization", "Bearer $token").build()
        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) JSONObject(response.body?.string() ?: "{}") else null
            }
        } catch (_: Exception) {
            // The profile is optional. A fresh private scope still isolates this sign-in.
            null
        }
    }

    /**
     * Downloads the Microsoft account profile picture and caches it locally so the toolbar avatar
     * can show it. A 404 simply means the account has no picture; the stale cache is dropped then.
     */
    suspend fun fetchAndStoreAvatar(context: Context): Unit = withContext(Dispatchers.IO) {
        val token = MemoXPreferences.getInstance(context).onedriveAccessToken.value
        if (token.isEmpty()) return@withContext
        val file = File(context.filesDir, AVATAR_FILE_NAME)
        try {
            val request =
                Request.Builder()
                    .url(GRAPH_PHOTO_URL)
                    .header("Authorization", "Bearer $token")
                    .build()
            httpClient.newCall(request).execute().use { response ->
                val bytes = if (response.isSuccessful) response.body?.bytes() else null
                if (bytes != null && bytes.isNotEmpty()) {
                    file.writeBytes(bytes)
                } else if (file.exists()) {
                    file.delete()
                }
            }
        } catch (_: Exception) {
            // Non-fatal: fall back to the default avatar icon
        }
    }

    /** Locally cached Microsoft account picture, or null when there is none. */
    fun getAvatarFile(context: Context): File? =
        File(context.filesDir, AVATAR_FILE_NAME).takeIf { it.exists() && it.length() > 0L }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateState(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
