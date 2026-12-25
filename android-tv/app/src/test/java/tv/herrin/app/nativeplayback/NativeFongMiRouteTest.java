package tv.herrin.app.nativeplayback;

import java.io.ByteArrayInputStream;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class NativeFongMiRouteTest {
    @Test public void probeErrorsUseFiniteCodesAndKeepWrappedPolicyDistinct() {
        assertEquals(NativeFongMiRoute.Health.IO_POLICY, NativeFongMiRoute.healthFailure(
            new java.io.IOException("private-url", new SecurityException("Authorization=private"))));
        assertEquals(NativeFongMiRoute.Health.IO_TLS, NativeFongMiRoute.healthFailure(new javax.net.ssl.SSLException("private")));
        assertEquals(NativeFongMiRoute.Health.IO_SOCKET, NativeFongMiRoute.healthFailure(new java.net.SocketException("private")));
        assertEquals(NativeFongMiRoute.Health.IO_CONNECT, NativeFongMiRoute.healthFailure(new java.net.NoRouteToHostException("private")));
        assertEquals(NativeFongMiRoute.Health.CONNECT_REFUSED, NativeFongMiRoute.healthFailure(new java.net.ConnectException("private")));
        assertEquals(NativeFongMiRoute.Health.TIMEOUT, NativeFongMiRoute.healthFailure(new java.net.SocketTimeoutException("private")));
        assertEquals(NativeFongMiRoute.Health.IO_STREAM, NativeFongMiRoute.healthFailure(new java.io.EOFException("private")));
        assertEquals(NativeFongMiRoute.Health.IO_UNKNOWN, NativeFongMiRoute.healthFailure(new IllegalStateException("private")));
        assertEquals(NativeFongMiRoute.Health.IO_POLICY, NativeFongMiRoute.healthFailure(
            new java.net.UnknownServiceException("CLEARTEXT communication to private-url not permitted by network security policy")));
    }

    @Test public void healthyListenerDoesNotProveMediaCallbackSuccess() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p -> null, null)) {
            assertEquals(NativeFongMiRoute.Health.READY, NativeFongMiRoute.probe(proxy.siteUrl(), "approved"));
            java.net.HttpURLConnection connection = (java.net.HttpURLConnection) new java.net.URI(proxy.siteUrl()).toURL().openConnection();
            try { assertEquals(502, connection.getResponseCode()); }
            finally { connection.disconnect(); }
        }
    }
    @Test public void onlyIssuedSameJarStaticCapabilitiesMaySurviveSiteRotation() throws Exception {
        String oldUrl;
        java.util.List<NativeFongMiProxy.StaticOrigin> origins;
        try (NativeFongMiProxy previous = new NativeFongMiProxy("first", p -> null, p -> null)) {
            oldUrl = previous.baseUrl() + "&do=original-fixture";
            origins = previous.staticOrigins();
        }
        try (NativeFongMiProxy current = new NativeFongMiProxy("second", p -> null, p -> null)) {
            assertNull(NativeFongMiRoute.url(oldUrl, "second", current));
            current.inheritStaticOrigins(origins);
            String rebound = NativeFongMiRoute.url(oldUrl, "second", current);
            assertNotNull(rebound);
            assertTrue(rebound.startsWith(current.baseUrl()));
            assertTrue(rebound.contains("do=original-fixture"));
            assertNull(NativeFongMiRoute.url(oldUrl + "&siteKey=first", "second", current));
            assertNull(NativeFongMiRoute.url(oldUrl.replace("session=", "session=forged"), "second", current));
        }
        try (NativeFongMiProxy differentGrant = new NativeFongMiProxy("second", p -> null, p -> null)) {
            assertNull(NativeFongMiRoute.url(oldUrl, "second", differentGrant));
        }
    }
    @Test public void healthProbeChecksActualSessionIncludingStaticJarRoutes() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p -> null, p -> null)) {
            assertEquals(NativeFongMiRoute.Health.READY,
                NativeFongMiRoute.probe(proxy.siteUrl(), "approved"));
            assertEquals(NativeFongMiRoute.Health.READY,
                NativeFongMiRoute.probe(proxy.baseUrl() + "&do=parse", "approved"));
            assertEquals(NativeFongMiRoute.Health.HTTP_403,
                NativeFongMiRoute.probe(proxy.siteUrl(), "foreign"));
            assertEquals(NativeFongMiRoute.Health.NOT_PROXY,
                NativeFongMiRoute.probe("https://example.org/video.mp4", "approved"));
        }
    }

    @Test public void originalSpiderProxyAliasPreservesUnknownOperation() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p ->
            new Object[]{200, "video/mp4", new ByteArrayInputStream(new byte[]{1})}, p ->
            new Object[]{200, "video/mp4", new ByteArrayInputStream(new byte[]{2})})) {
            String out = NativeFongMiRoute.url("proxy://do=parse&url=https%3A%2F%2Fexample.org%2Fa",
                "approved", proxy);
            assertNotNull(out);
            assertTrue(out.startsWith(proxy.baseUrl()));
            assertTrue(out.contains("&do=parse"));
            assertTrue(out.contains("&url=https%3A%2F%2Fexample.org%2Fa"));
            assertFalse(out.contains("siteKey="));
        }
    }

    @Test public void rebasesApprovedSiteUrlButRejectsForgedSessionsAndSites() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p -> null, null)) {
            String original = "http://127.0.0.1:9978/proxy?do=jar&siteKey=approved&play=1";
            String result = NativeFongMiRoute.url(original, "approved", proxy);
            assertNotNull(result);
            assertTrue(result.startsWith(proxy.baseUrl()));
            assertTrue(result.contains("siteKey=approved"));
            assertTrue(result.contains("play=1"));
            assertNull(NativeFongMiRoute.url(
                "proxy://do=jar&siteKey=another", "approved", proxy));
            assertNull(NativeFongMiRoute.url(
                proxy.baseUrl().replace(proxy.sessionToken(), "stale") +
                    "&do=jar&siteKey=approved", "approved", proxy));
            // A foreign or stale capability must never be laundered into the active session.
            assertNull(NativeFongMiRoute.url(
                "http://127.0.0.1:9978/proxy?session=forged&do=jar&siteKey=approved",
                "approved", proxy));
            assertNull(NativeFongMiRoute.url(
                "http://127.0.0.1:9978/proxy?session=" + proxy.sessionToken()
                    + "&do=jar&siteKey=approved", "approved", proxy));
            assertNull(NativeFongMiRoute.url(
                "proxy://do=parse", "approved", proxy));
            assertNull(NativeFongMiRoute.url(
                "http://127.0.0.1:9978/private?do=jar&siteKey=approved", "approved", proxy));
            assertEquals("https://example.org/x.mp4",
                NativeFongMiRoute.url("https://example.org/x.mp4", "approved", proxy));
        }
    }

    @Test public void normalizesNestedAndArrayPlayerContentWithoutDroppingMediaOptions() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p -> null, p -> null)) {
            String raw = "{\"jx\":0,\"header\":{\"Referer\":\"https://example.org\"},"
                + "\"url\":{\"values\":[{\"n\":\"4K\",\"v\":\"proxy://do=parse&url=x\"},"
                + "{\"n\":\"1080p\",\"v\":\"https://example.org/a.mp4\"}]}}";
            String out = NativeFongMiRoute.playerContent(raw, "approved", proxy);
            assertNotNull(out);
            JSONObject object = new JSONObject(out);
            assertEquals(0, object.getInt("jx"));
            assertEquals("https://example.org", object.getJSONObject("header").getString("Referer"));
            assertTrue(object.getJSONObject("url").getJSONArray("values")
                .getJSONObject(0).getString("v").startsWith(proxy.baseUrl()));
            assertEquals("https://example.org/a.mp4", object.getJSONObject("url")
                .getJSONArray("values").getJSONObject(1).getString("v"));
            assertNull(NativeFongMiRoute.playerContent(
                "{\"url\":\"proxy://do=parse&siteKey=forged\"}", "approved", proxy));
        }
    }

    @Test public void labelledArraysPreserveCaptionsAndApplyAuthorityToEveryAddress() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p -> null, p -> null)) {
            JSONObject result = new JSONObject(NativeFongMiRoute.playerContent(
                "{\"url\":[\"4K 原画 HDR\",\"proxy://do=parse&siteKey=approved\","
                    + "\"HD 1080p\",\"https://example.org/movie.mkv\"]}", "approved", proxy));
            var urls = result.getJSONArray("url");
            assertEquals("4K 原画 HDR", urls.getString(0));
            assertTrue(urls.getString(1).startsWith(proxy.baseUrl()));
            assertEquals("HD 1080p", urls.getString(2));
            assertEquals("https://example.org/movie.mkv", urls.getString(3));
            assertNull(NativeFongMiRoute.playerContent(
                "{\"url\":[\"4K 原画 HDR\",\"proxy://do=parse&siteKey=foreign\"]}", "approved", proxy));
            assertNull(NativeFongMiRoute.playerContent(
                "{\"url\":[\"说明文字\",\"说明文字\"]}", "approved", proxy));
            assertNull(NativeFongMiRoute.playerContent(
                "{\"url\":[\"原画\",\"file:///private/example.mkv\"]}", "approved", proxy));
        }
    }

    @Test public void legacySessionDelimiterIsRepairedOnlyForVerifiedCapability() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("approved", p -> null, p -> null)) {
            String legacyStatic = proxy.baseUrl() + "?do=uc&type=m3u8";
            String repaired = NativeFongMiRoute.url(legacyStatic, "approved", proxy);
            assertNotNull(reboundOrNull(repaired));
            assertTrue(repaired.startsWith(proxy.baseUrl()));
            assertTrue(repaired.contains("&do=uc"));
            assertTrue(repaired.contains("&type=m3u8"));
            String legacySite = proxy.baseUrl() + "?do=jar&siteKey=approved&part=1";
            String repairedSite = NativeFongMiRoute.url(legacySite, "approved", proxy);
            assertNotNull(repairedSite);
            assertTrue(repairedSite.contains("&siteKey=approved"));
            assertTrue(repairedSite.contains("&part=1"));
            assertNull(NativeFongMiRoute.url(
                "http://127.0.0.1:" + proxy.port() + "/proxy?session=forged?do=uc&type=m3u8",
                "approved", proxy));
            assertNull(NativeFongMiRoute.url(
                "http://127.0.0.1:9978/proxy?session=" + proxy.sessionToken() + "?do=uc",
                "approved", proxy));
        }
    }

    private static String reboundOrNull(String value) { return value; }
}
