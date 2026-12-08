package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Plain HTTP LAN boundary check: unauthenticated requests, wrong origins, plaintext secrets, and public binds remain blocked. */
class LanHttpConfigurationTest {
    @Test fun cleartextCannotSubmitSourcesOrSensitiveCredentialsAndSocketCloses() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=Preferences(context)
        val before=listOf(prefs.tmdbReadToken,prefs.tvBoxWarehouseUrl,prefs.nasWebDavUrl,
            prefs.tvBoxTrustedSpiderRootUrl,prefs.tvBoxTrustedSpiderJarSpec)
        val credentials=HerrinPersonalCredentialStore(context,"nas").load()
        val events=java.util.concurrent.CopyOnWriteArrayList<String>()
        val server=LanConfigServer(context,"127.0.0.1"){events.add(it)}
        val client=OkHttpClient.Builder().callTimeout(2,java.util.concurrent.TimeUnit.SECONDS).build()
        try {
            server.start(5000,true)
            val origin=server.origin
            assertTrue(origin.startsWith("http://127.0.0.1:"))
            val body=JSONObject().put("token","sensitive").put("username","account").put("password","secret")
                .put("url","http://饭太硬.net/tv").toString()
            for(path in listOf("/sources","/entries/save","/entries/batch","/tmdb","/nas","/live","/smb","/smb/test","/personal/save")) {
                client.newCall(Request.Builder().url(origin+path).header("Origin",origin)
                    .post(body.toRequestBody("application/json".toMediaType())).build()).execute().use {
                    assertEquals("Unauthenticated HTTP POST to $path must be rejected", 403, it.code)
                }
            }
            assertFalse(server.pairing.pending())
            val pairBody=JSONObject().put("pairing",server.pairing.pairing).toString()
            client.newCall(Request.Builder().url("$origin/pair").header("Origin",origin)
                .post(pairBody.toRequestBody("application/json".toMediaType())).build()).execute().use {
                assertTrue(JSONObject(it.body!!.string()).getBoolean("pending"))
            }
            server.pairing.confirm()
            val session=client.newCall(Request.Builder().url("$origin/pair").header("Origin",origin)
                .post(pairBody.toRequestBody("application/json".toMediaType())).build()).execute().use {
                JSONObject(it.body!!.string()).getString("session")
            }
            client.newCall(Request.Builder().url("$origin/sources").header("Origin","https://evil.example")
                .header("X-Herrin-Session",session)
                .post(body.toRequestBody("application/json".toMediaType())).build()).execute().use {
                assertEquals(403, it.code)
            }
            for(path in listOf("/tmdb","/nas","/smb","/personal/save")) {
                client.newCall(Request.Builder().url(origin+path).header("Origin",origin)
                    .header("X-Herrin-Session",session)
                    .post(body.toRequestBody("application/json".toMediaType())).build()).execute().use {
                    assertEquals("Paired plain HTTP still blocks plaintext credentials on $path", 403, it.code)
                    assertEquals("CREDENTIAL_REQUIRES_TV_LOCAL_INPUT", JSONObject(it.body!!.string()).getString("code"))
                }
            }
            assertTrue(events.isEmpty())
            assertEquals(before,listOf(prefs.tmdbReadToken,prefs.tvBoxWarehouseUrl,prefs.nasWebDavUrl,
                prefs.tvBoxTrustedSpiderRootUrl,prefs.tvBoxTrustedSpiderJarSpec))
            assertEquals(credentials,HerrinPersonalCredentialStore(context,"nas").load())
        }finally{server.end()}
        assertFalse(server.isAlive)
        try {
            client.newCall(Request.Builder().url(server.origin).build()).execute().close()
            fail("Listener must close")
        }catch(_:java.io.IOException) { }
    }
    @Test fun wildcardAndPublicListenersAreRejected() {
        for(host in listOf("0.0.0.0","8.8.8.8","::")) {
            try{LanConfigServer(InstrumentationRegistry.getInstrumentation().targetContext,host){};fail("Public bind")}
            catch(_:IllegalArgumentException) { }
        }
    }
}
