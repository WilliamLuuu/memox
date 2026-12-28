package cool.hin.memox.data.agent

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.presentation.view.misc.NotNullLiveData
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AgentApiSyncSecurityTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = MemoXPreferences.getInstance(app)
    private val db = Room.inMemoryDatabaseBuilder(app, MemoXDatabase::class.java).allowMainThreadQueries().build()
    private val server = AgentApiServer(app)

    @Before fun setup() {
        // Only replace the Android Keystore backend. Exercise the real pairing and HTTP handlers.
        ReflectionHelpers.setField(prefs, "encryptedPreferences\$delegate", lazy {
            app.getSharedPreferences("pairing-test", Context.MODE_PRIVATE)
        })
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(db))
    }

    @After fun close() {
        server.stop()
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
        db.close()
    }

    private suspend fun sync(token: String?): String {
        val loopback = InetAddress.getLoopbackAddress()
        return ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { peer ->
                peer.soTimeout = 3000
                val headers = buildString {
                    append("POST /v1/sync HTTP/1.1\r\nIdempotency-Key: sync-1\r\n")
                    if (token != null) append("Authorization: Bearer $token\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                peer.getOutputStream().write(headers.toByteArray())
                server.handle(listener.accept())
                peer.getInputStream().bufferedReader().readText()
            }
        }
    }

    @Test fun syncRequiresCurrentPairingEvenForCachedResponses() = runBlocking {
        assertTrue(sync(null).startsWith("HTTP/1.1 401 "))
        val token = server.ensureToken()
        assertTrue(sync("invalid").startsWith("HTTP/1.1 401 "))
        val reply = sync(token)
        assertTrue(reply.startsWith("HTTP/1.1 200 "))
        assertFalse(JSONObject(reply.substringAfter("\r\n\r\n")).getBoolean("started"))
        prefs.agentApiToken.save("")
        server.ensureToken()
        val rejected = sync(token)
        assertTrue(rejected.startsWith("HTTP/1.1 401 "))
        assertFalse(rejected.contains("started"))
        assertFalse(rejected.contains(token))
    }
}
