package tv.herrin.app.nativeplayback;

import org.json.JSONObject;
import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public final class SpiderRoute74Test {
    private static String json(String url) throws Exception { return new JSONObject().put("url", url).toString(); }

    @Test public void resourcePathsDispatchOnlyTheApprovedCallbackWithOriginalParameters() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("trusted", args -> {
            calls.incrementAndGet();
            assertEquals("a+b&c%2F", args.get("item"));
            assertEquals("trusted", args.get("siteKey"));
            assertFalse(args.containsKey("session"));
            return new Object[]{200, "video/mp4", new ByteArrayInputStream(new byte[]{7,8,9})};
        }, null)) {
            String query = "do=jar&siteKey=trusted&item=a%2Bb%26c%252F&type=mp4&type=mp4";
            for (String suffix : new String[]{"/", ".m3u8", "/stream/one.mp4"}) {
                String raw = proxy.baseUrl().replace("/proxy?", "/proxy" + suffix + "?") + "?" + query;
                assertEquals("ACTIVE_PROXY_SUFFIX", NativeFongMiRoute.routeShape(json(raw), proxy));
                String bound = new JSONObject(NativeFongMiRoute.playerContent(json(raw),"trusted",proxy)).getString("url");
                assertTrue(bound.startsWith(proxy.baseUrl() + "&"));
                assertTrue(NativeFongMiRoute.isNativeProxy(bound));
                assertEquals(NativeFongMiRoute.Health.READY, NativeFongMiRoute.probe(bound, "trusted"));
                try (var data = URI.create(bound).toURL().openStream()) {
                    assertArrayEquals(new byte[]{7,8,9}, data.readAllBytes());
                }
            }
            assertEquals(3,calls.get());
        }
    }

    @Test public void noArbitraryLocalServersTraversalForeignCapabilitiesOrAmbiguousKeys() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("ok", p -> null, p -> null)) {
            String loop = "http://127.0.0.1:9911";
            for (String tail : new String[]{"/admin?siteKey=ok","/proxyx?siteKey=ok",
                "/proxy/../file?siteKey=ok", "/proxy/%2e%2e/x?do=jar", "/proxy/content",
                "/proxy/a?do=jar&siteKey=other", "/proxy/a?do=jar&do=jar",
                "/proxy/a?do=jar&session=fake", "/proxy/a?siteKey=ok&siteKey=ok",
                "/proxy/stream?do=jar&type=ts&type=mp4", "/proxy/?do=jar&v=%0a",
                "/proxy.m3u8?do=jar&__herrin_static=1"}) {
                assertNull(NativeFongMiRoute.playerContent(json(loop + tail),"ok",proxy));
                assertNull(NativeFongMiRoute.playerContent(json(java.net.URLEncoder.encode(loop + tail, "UTF-8")),"ok",proxy));
            }
            String old = proxy.baseUrl().replace("/proxy?", "/proxy/a?") + "&siteKey=ok";
            proxy.renewPlaybackCapability();
            assertNull(NativeFongMiRoute.url(old,"ok",proxy));
            assertEquals("OTHER_MEDIA_PATH",NativeFongMiRoute.routeShape(json(loop+"/private-name.mp4?opaque=hidden"),proxy));
            assertEquals("OTHER_CUSTOM_PATH",NativeFongMiRoute.routeShape(json(loop+"/secret"),proxy));
            assertEquals("QUERY_DUPLICATE",NativeFongMiRoute.routeShape(json("proxy://item=a&item=b"),proxy));
            assertEquals("BAD_ESCAPE",NativeFongMiRoute.routeShape(json("proxy://item=%zz"),proxy));
            assertEquals("DEVICE_SCHEME",NativeFongMiRoute.routeShape(json("file:///private"),proxy));
        }
    }

    @Test public void encodedOnceWithoutInterpretingNestedCredentials() throws Exception {
        try (NativeFongMiProxy proxy = new NativeFongMiProxy("ok", p -> null, null)) {
            String remote = "https://example.org/signed?a=a%2Bb+c&sig=%25aa";
            String outer = java.net.URLEncoder.encode(remote, "UTF-8");
            assertEquals(remote,new JSONObject(NativeFongMiRoute.playerContent(json(outer),"ok",proxy)).getString("url"));
            assertEquals(remote,new JSONObject(NativeFongMiRoute.playerContent(json(remote),"ok",proxy)).getString("url"));
            assertNull(NativeFongMiRoute.playerContent(json(java.net.URLEncoder.encode(outer,"UTF-8")),"ok",proxy));
        }
    }
}
