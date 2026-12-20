/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from FongMi/TV fongmi@305dff233cde512e2c83f71529b7c3ecfd61fefc
 * app/src/main/java/com/fongmi/android/tv/server/process/Proxy.java.
 * Host changes: bound 127.0.0.1 socket, 192-bit per-session capability,
 * approved-site isolation, and injected authorized Spider callbacks.
 */
package tv.herrin.app.nativeplayback;

import fi.iki.elonen.NanoHTTPD;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PushbackInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * FongMi's HTTP proxy response model for one approved Java Spider runtime.
 * The server forwards raw do operations to THAT approved Spider; it never
 * loads arbitrary plugins and does not whitelist guessed operation names.
 */
public final class NativeFongMiProxy extends NanoHTTPD implements AutoCloseable {
    public interface SpiderCallback {
        Object[] proxy(Map<String, String> arguments) throws Exception;
    }

    public interface ManifestResolver extends AutoCloseable {
        String load(String reference, Map<String, String> requestHeaders) throws Exception;
        @Override void close();
    }
    /** Only registered by the approved DEX worker. Opaque keys never contain a
     * provider URL and expire with the host's current playback capability. */
    public interface OwnedMedia {
        String bind(String source, String site, String capability);
        Object[] open(String id, String site, String capability, boolean head,
                      Map<String, String> headers) throws IOException;
        String child(String id, String site, String capability, String reference);
        void clear();
    }
    private volatile OwnedMedia ownedMedia;
    public void setOwnedMedia(OwnedMedia owner) { this.ownedMedia = owner; }
    public OwnedMedia getOwnedMedia() { return ownedMedia; }
    public String bindOwnedMedia(String source, String site) {
        OwnedMedia owner = ownedMedia;
        return owner != null && hasSite(site) ? owner.bind(source, site, token) : null;
    }

    private volatile ManifestResolver manifestResolver;
    public void setManifestResolver(ManifestResolver resolver) { manifestResolver = resolver; }

    private final String siteKey;
    private volatile String token;
    private final SpiderCallback staticJarProxy;
    private final java.util.concurrent.ConcurrentHashMap<String, SpiderCallback> siteProxies =
        new java.util.concurrent.ConcurrentHashMap<>();
    private volatile java.util.List<StaticOrigin> inheritedStaticOrigins = java.util.List.of();
    // Init may cache a site-free URL before the first play. Its origin is
    // evidence for reminting inside this exact approved JAR, not a valid
    // HTTP capability after playback release.
    private final StaticOrigin initialStaticOrigin;

    /** In-memory capabilities issued by this exact approved JAR/grant, never URLs from config. */
    public static final class StaticOrigin {
        private final int port;
        private final String token;
        private StaticOrigin(int port, String token) { this.port = port; this.token = token; }
        @Override public String toString() { return "StaticOrigin([redacted])"; }
    }

    public void inheritStaticOrigins(java.util.List<StaticOrigin> origins) {
        if (staticJarProxy == null) throw new IllegalStateException("Static JAR handler required");
        inheritedStaticOrigins = java.util.List.copyOf(origins);
    }

    public java.util.List<StaticOrigin> staticOrigins() {
        if (staticJarProxy == null) return java.util.List.of();
        java.util.List<StaticOrigin> result = new java.util.ArrayList<>(inheritedStaticOrigins);
        result.add(new StaticOrigin(port(), token));
        return java.util.List.copyOf(result);
    }

    boolean ownsRetiredStaticOrigin(int port, String supplied) {
        if (staticJarProxy == null || supplied == null) return false;
        if (initialStaticOrigin != null && initialStaticOrigin.port == port && MessageDigest.isEqual(
                initialStaticOrigin.token.getBytes(StandardCharsets.US_ASCII),
                supplied.getBytes(StandardCharsets.US_ASCII))) return true;
        for (StaticOrigin origin : inheritedStaticOrigins) {
            if (origin.port == port && MessageDigest.isEqual(
                    origin.token.getBytes(StandardCharsets.US_ASCII),
                    supplied.getBytes(StandardCharsets.US_ASCII))) return true;
        }
        return false;
    }

    public NativeFongMiProxy(String siteKey, SpiderCallback siteProxy,
                             SpiderCallback staticJarProxy) throws IOException {
        super("127.0.0.1", 0);
        if (siteKey == null || siteKey.trim().isEmpty() || siteKey.length() > 128 ||
            siteProxy == null) throw new IllegalArgumentException("Approved Spider required");
        this.siteKey = siteKey;
        this.staticJarProxy = staticJarProxy;
        this.siteProxies.put(siteKey, siteProxy);
        renewPlaybackCapability();
        start(SOCKET_READ_TIMEOUT, true);
        initialStaticOrigin = staticJarProxy == null ? null : new StaticOrigin(port(), token);
    }

    public void registerSite(String key, SpiderCallback callback) {
        if (key == null || key.trim().isEmpty() || key.length() > 128 || callback == null) {
            throw new IllegalArgumentException("Approved Spider site required");
        }
        siteProxies.put(key, callback);
    }

    public void unregisterSite(String key) {
        if (key != null) {
            siteProxies.remove(key);
        }
    }

    public boolean hasSite(String key) {
        return key != null && siteProxies.containsKey(key);
    }

    public int port() { return getListeningPort(); }
    public String sessionToken() { return token; }
    public synchronized String renewPlaybackCapability() {
        byte[] secret = new byte[24];
        new SecureRandom().nextBytes(secret);
        diagnosticBudget.set(16);
        if (ownedMedia != null) ownedMedia.clear();
        token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        return token;
    }
    public boolean hasStaticHandler() { return staticJarProxy != null; }
    public String baseUrl() {
        return "http://127.0.0.1:" + port() + "/proxy?session=" + token;
    }
    public String siteUrl() {
        return siteUrl(siteKey);
    }
    public String siteUrl(String targetSiteKey) {
        String effective = (targetSiteKey != null && !targetSiteKey.isBlank()) ? targetSiteKey : siteKey;
        return baseUrl() + "&do=jar&siteKey=" +
            URLEncoder.encode(effective, StandardCharsets.UTF_8);
    }

    public interface Diagnostic {
        void httpResponse(int status, boolean range);
        default void failure(String code) {}
    }
    private volatile Diagnostic diagnostic;
    private final java.util.concurrent.atomic.AtomicInteger diagnosticBudget = new java.util.concurrent.atomic.AtomicInteger(16);
    public void setDiagnostic(Diagnostic diagnostic) { this.diagnostic = diagnostic; }

    @Override public Response serve(IHTTPSession session) {
        Response response = dispatch(session);
        Diagnostic sink = diagnostic;
        if (sink != null && diagnosticBudget.getAndDecrement() > 0) {
            // The callback cannot access request URLs, headers, cookies or plugin exceptions.
            try { sink.httpResponse(response.getStatus().getRequestStatus(), session.getHeaders().containsKey("range")); }
            catch (RuntimeException ignored) { /* Diagnostics cannot alter the media response. */ }
        }
        int status = response.getStatus().getRequestStatus();
        if (session.getMethod() == Method.HEAD || status == 204 || status == 304) {
            try {
                return new HeadersOnly(response);
            } finally {
                try { response.close(); }
                catch (IOException ignored) { diagnosticFailure("PROXY_BODY_CLOSE"); }
            }
        }
        return response;
    }

    // NanoHTTPD 2.3.1 disables chunk framing on HEAD but still writes the
    // InputStream. Leftover MP4 bytes then become the next HTTP status line
    // on this connection. Do not read the stream, gzip it or advertise -1/0
    // as the size of an unknown representation. Keep GET/Range streaming intact.
    private static final class HeadersOnly extends Response {
        private static final String[] METADATA = {
            "Accept-Ranges", "Content-Range", "Content-Encoding", "Content-Language",
            "Content-Disposition", "Cache-Control", "ETag", "Last-Modified", "Expires",
            "Vary", "Location", "Retry-After", "X-TV-Proxy-Error", "X-TV-Proxy-Origin"
        };
        HeadersOnly(Response original) {
            super(original.getStatus(), original.getMimeType(), new ByteArrayInputStream(new byte[0]), 0);
            for (String name : METADATA) {
                String value = original.getHeader(name);
                if (value != null && value.indexOf('\r') < 0 && value.indexOf('\n') < 0)
                    addHeader(name, value);
            }
        }
        @Override public void setGzipEncoding(boolean enabled) { super.setGzipEncoding(false); }
        @Override protected long sendContentLengthHeaderIfNotAlreadyPresent(java.io.PrintWriter out, long size) {
            return 0L;
        }
    }

    private void diagnosticFailure(String code) {
        Diagnostic sink = diagnostic;
        if (sink != null && diagnosticBudget.getAndDecrement() > 0) {
            try { sink.failure(code); }
            catch (Throwable ignored) { /* Diagnostics never alter a response. */ }
        }
    }

    private Response dispatch(IHTTPSession session) {
        if (session.getMethod() != Method.GET && session.getMethod() != Method.HEAD) {
            return error(Response.Status.METHOD_NOT_ALLOWED);
        }
        String path = session.getUri();
        if (!"/proxy".equals(path) && !"/health".equals(path)) {
            return error(Response.Status.NOT_FOUND);
        }
        Map<String, String> params = new LinkedHashMap<>(session.getParms());
        String supplied = params.remove("session");
        int nestedQuestion = supplied != null ? supplied.indexOf('?') : -1;
        if (nestedQuestion > 0) {
            String candidateToken = supplied.substring(0, nestedQuestion);
            if (validToken(candidateToken)) {
                String appended = supplied.substring(nestedQuestion + 1);
                supplied = candidateToken;
                if (!appended.isEmpty()) {
                    int eq = appended.indexOf('=');
                    String extraKey = eq >= 0 ? appended.substring(0, eq) : appended;
                    String extraVal = eq >= 0 ? appended.substring(eq + 1) : "";
                    if (!extraKey.isEmpty() && !"session".equals(extraKey) && !params.containsKey(extraKey)) {
                        params.put(extraKey, extraVal);
                    }
                }
            }
        }
        if (!validToken(supplied)) {
            diagnosticFailure("SESSION_REJECTED");
            return error(Response.Status.FORBIDDEN);
        }
        String selectedSite = params.get("siteKey");
        if (selectedSite != null && !siteProxies.containsKey(selectedSite)) {
            return error(Response.Status.FORBIDDEN);
        }
        if ("/health".equals(path)) {
            if (selectedSite == null || !siteProxies.containsKey(selectedSite)) return error(Response.Status.FORBIDDEN);
            return NanoHTTPD.newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "");
        }
        final String ownedId = params.get("__herrin_media");
        final OwnedMedia owner = ownedMedia;
        if (ownedId != null && (owner == null || selectedSite == null || params.size() != 2))
            return error(Response.Status.FORBIDDEN);
        SpiderCallback callback = selectedSite == null ? staticJarProxy : siteProxies.get(selectedSite);
        if (callback == null) return error(Response.Status.FORBIDDEN);
        // FongMi forwards HTTP headers as Spider arguments, but host auth
        // cannot be overridden by a forged header.
        for (Map.Entry<String, String> header : session.getHeaders().entrySet()) {
            if (!header.getKey().equalsIgnoreCase("session") &&
                !header.getKey().equalsIgnoreCase("siteKey")) {
                // Never let the localhost Host/Connection or a forged do header
                // replace an upstream authority or the selected operation.
                String key = header.getKey().toLowerCase(java.util.Locale.ROOT);
                if (key.equals("host") || key.equals("connection") || key.equals("do") ||
                    key.equals("remote-addr") || key.equals("http-client-ip")) continue;
                if (key.equals("range")) params.put(key, header.getValue());
                else params.putIfAbsent(key, header.getValue());
            }
        }
        try {
            String requestSite = selectedSite != null ? selectedSite : siteKey;
            Object[] upstream;
            if (ownedId != null) {
                upstream = owner.open(ownedId, requestSite, supplied, session.getMethod() == Method.HEAD,
                    session.getHeaders());
            } else try {
                upstream = callback.proxy(params);
            } catch (IOException transientFailure) {
                // Retry once on stale pooled upstream socket / transient reset for idempotent GET/HEAD.
                upstream = callback.proxy(new LinkedHashMap<>(params));
            }
            if (upstream == null || upstream.length == 0) diagnosticFailure("CALLBACK_EMPTY");
            else if (upstream[0] instanceof Integer status && status >= 400)
                diagnosticFailure((session.getMethod() == Method.HEAD ? "CALLBACK_HEAD_HTTP_" :
                    ownedId != null ? "LISTENER_GET_HTTP_" : "CALLBACK_HTTP_") + (status <= 599 ? status : 0));
            else if (upstream[0] instanceof Response raw && raw.getStatus().getRequestStatus() >= 400)
                diagnosticFailure("CALLBACK_RESPONSE_ERROR");
            else if (!(upstream[0] instanceof Response) && (upstream.length < 3 || !(upstream[0] instanceof Integer)))
                diagnosticFailure("CALLBACK_INVALID_SHAPE");
            Object[] response = rewriteHls(upstream, session.getHeaders(), supplied,
                session.getMethod() == Method.HEAD, requestSite, ownedId);
            if (!validToken(supplied)) {
                // An in-flight callback must not return a playlist signed for the new player.
                if (response != null && response.length > 2 && response[2] instanceof InputStream input)
                    input.close();
                if (response != null && response.length > 0 && response[0] instanceof Response raw)
                    raw.close();
                return error(Response.Status.FORBIDDEN);
            }
            long rangeLength = ownedId != null && session.getMethod() == Method.GET
                ? ownedRangeLength(response, session.getHeaders().get("range")) : -1;
            return fromUpstreamResponse(response, rangeLength);
        } catch (Throwable failure) {
            // Never disclose plugin URLs, credentials or stack traces on wire.
            diagnosticFailure("PROXY_CALLBACK_OR_REWRITE_FAILED");
            diagnosticFailure("CALLBACK_" + NativeFongMiRoute.healthFailure(failure).name());
            return error(BAD_GATEWAY);
        }
    }

    private boolean validToken(String supplied) {
        return supplied != null && MessageDigest.isEqual(
            token.getBytes(StandardCharsets.US_ASCII),
            supplied.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * FongMi's fixed-port aliases inside an HLS manifest must use the current
     * private Spider session. Inspect only status-200 playlist/error bytes and
     * leave binary MP4/MKV/TS media untouched, while rejecting disguised error
     * pages (HTML/JSON/XML/empty) before Media3 hits a 3003 parsing error.
     */
    private Object[] rewriteHls(Object[] response, Map<String, String> headers, String capability,
                                boolean isHead, String activeSiteKey, String ownedId) throws Exception {
        if (!isHead && response != null && response.length >= 1 && response[0] instanceof Response raw) {
            Response.IStatus status = raw.getStatus();
            InputStream rawData = raw.getData();
            if (status != null && status.getRequestStatus() == 200 && rawData != null) {
                String rawMime = raw.getMimeType() != null && !raw.getMimeType().isEmpty()
                    ? raw.getMimeType() : "application/octet-stream";
                Map<String, String> copied = new LinkedHashMap<>();
                for (String name : HeadersOnly.METADATA) {
                    String value = raw.getHeader(name);
                    if (value != null) copied.put(name, value);
                }
                response = new Object[]{200, rawMime, rawData, copied};
            }
        }
        if (response != null && response.length >= 3 && response[1] == null && response[2] instanceof InputStream) {
            response = response.clone();
            response[1] = "application/octet-stream";
        }
        if (isHead || response == null || response.length < 3 ||
            !(response[0] instanceof Integer) || ((Integer) response[0]) != 200 ||
            !(response[1] instanceof String) || !(response[2] instanceof InputStream)) {
            return response;
        }
        String mime = ((String) response[1]).toLowerCase(java.util.Locale.ROOT);
        boolean declared = mime.contains("mpegurl") || mime.contains("m3u8");
        boolean gzipped = false;
        Map<?, ?> rawHeaders = response.length > 3 && response[3] instanceof Map ? (Map<?, ?>) response[3] : null;
        if (rawHeaders != null) {
            for (Map.Entry<?, ?> entry : rawHeaders.entrySet()) {
                if ("content-encoding".equalsIgnoreCase(String.valueOf(entry.getKey())) &&
                    String.valueOf(entry.getValue()).toLowerCase(java.util.Locale.ROOT).contains("gzip")) {
                    gzipped = true;
                }
            }
        }
        if (gzipped) {
            if (!declared && !mime.startsWith("text/") && !mime.contains("json") &&
                !mime.contains("xml") && !mime.startsWith("application/octet-stream")) {
                return response;
            }
            InputStream sourceStream = (InputStream) response[2];
            Object[] copy = response.clone();
            // Stream uncompressed data through the same bounded prefix probe.
            // Large gzip-compressed media segments are not manifest-sized.
            try {
                copy[2] = new java.util.zip.GZIPInputStream(sourceStream);
            } catch (IOException failure) {
                sourceStream.close();
                throw failure;
            }
            if (rawHeaders != null) {
                Map<Object, Object> cleaned = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : rawHeaders.entrySet()) {
                    if (!"content-encoding".equalsIgnoreCase(String.valueOf(entry.getKey())) &&
                        !"content-length".equalsIgnoreCase(String.valueOf(entry.getKey()))) {
                        cleaned.put(entry.getKey(), entry.getValue());
                    }
                }
                copy[3] = cleaned;
            }
            return rewriteHls(copy, headers, capability, false, activeSiteKey, ownedId);
        }
        // Peek up to 512 bytes so leading whitespace/BOM or error envelopes are
        // classified accurately without consuming binary MP4/MKV/TS streams.
        final int peekLimit = 512;
        PushbackInputStream probe = new PushbackInputStream((InputStream) response[2], peekLimit);
        byte[] first = new byte[peekLimit];
        int count = 0;
        while (count < first.length) {
            int bytes;
            try { bytes = probe.read(first, count, first.length - count); }
            catch (IOException | RuntimeException | Error failure) {
                try { probe.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                diagnosticFailure("HLS_PREFIX_READ_FAILED");
                throw failure;
            }
            if (bytes <= 0) break;
            count += bytes;
        }
        if (count == 0) {
            probe.close();
            diagnosticFailure("PROXY_BODY_EMPTY");
            throw new IOException("Proxy upstream returned empty 200 body");
        }
        probe.unread(first, 0, count);
        if (looksLikeBinaryContainer(first, count)) {
            Object[] copy = response.clone();
            copy[2] = probe;
            return copy;
        }
        int offset = count >= 3 && first[0] == (byte) 0xEF &&
            first[1] == (byte) 0xBB && first[2] == (byte) 0xBF ? 3 : 0;
        while (offset < count && (first[offset] == ' ' || first[offset] == '\t' ||
            first[offset] == '\r' || first[offset] == '\n')) {
            offset++;
        }
        String preview = offset < count
            ? new String(first, offset, count - offset, StandardCharsets.UTF_8) : "";
        boolean identifiedHls = preview.startsWith("#EXTM3U") ||
            preview.startsWith("#EXT-X-") || preview.startsWith("#EXTINF:") ||
            (preview.startsWith("#") && preview.contains("\n#EXTM3U"));
        boolean printableText = looksLikePrintableText(first, offset, count);
        // Many Spider proxies label binary segments (encrypted TS, fake-PNG TS, mid-stream
        // Range chunks, fMP4 fragments) with an m3u8 MIME type. Never buffer binary media
        // into memory as a manifest — pass it directly to Media3.
        if (!identifiedHls && !printableText) {
            Object[] copy = response.clone();
            copy[2] = probe;
            return copy;
        }
        String previewLower = preview.toLowerCase(java.util.Locale.ROOT);
        if (!declared && !identifiedHls) {
            boolean html = previewLower.startsWith("<!doctype") || previewLower.startsWith("<html");
            boolean json = (preview.startsWith("{") || preview.startsWith("[")) &&
                (preview.contains("\"") || preview.contains(":"));
            boolean xmlError = (previewLower.startsWith("<error") || previewLower.startsWith("<?xml")) &&
                !preview.contains("<MPD");
            boolean textError = previewLower.startsWith("forbidden") ||
                previewLower.startsWith("access denied") ||
                (previewLower.startsWith("error") && preview.length() < 256);
            if (html || json || xmlError || textError) {
                probe.close();
                diagnosticFailure(html ? "PROXY_BODY_HTML" : json ? "PROXY_BODY_JSON"
                    : xmlError ? "PROXY_BODY_XML_ERROR" : "PROXY_BODY_TEXT_ERROR");
                throw new IOException("Proxy upstream returned non-media error payload");
            }
            String singleRef = NativeFongMiHls.singleReference(preview);
            if (singleRef == null || manifestResolver == null) {
                Object[] copy = response.clone();
                copy[2] = probe;
                return copy;
            }
        }
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        try {
            int size;
            while ((size = probe.read(chunk)) != -1) {
                if (content.size() + size > NativeFongMiHls.MAX_MANIFEST_BYTES) {
                    diagnosticFailure("HLS_MANIFEST_SIZE_LIMIT");
                    throw new IOException("HLS manifest exceeded safe size");
                }
                content.write(chunk, 0, size);
            }
        } finally {
            probe.close();
        }
        String playlist = new String(content.toByteArray(), StandardCharsets.UTF_8);
        String reference = NativeFongMiHls.singleReference(playlist);
        if (reference != null && manifestResolver != null) {
            diagnosticFailure("HLS_URL_REFERENCE");
            playlist = manifestResolver.load(reference, headers);
        }
        String rewritten;
        synchronized (this) {
            if (!validToken(capability)) throw new IOException("Playback capability retired");
            OwnedMedia owner = ownedMedia;
            if (ownedId != null && owner == null) throw new IOException("Playback retired");
            rewritten = NativeFongMiHls.rewrite(playlist, activeSiteKey, this, ownedId == null ? null :
                ref -> owner.child(ownedId, activeSiteKey, capability, ref));
        }
        if (rewritten == null) {
            diagnosticFailure("HLS_MANIFEST_REJECTED");
            diagnosticFailure(NativeFongMiHls.rejectionCode(playlist));
            throw new IOException("Invalid approved HLS playlist");
        }
        Object[] copy = response.clone();
        copy[1] = "application/vnd.apple.mpegurl";
        copy[2] = new ByteArrayInputStream(rewritten.getBytes(StandardCharsets.UTF_8));
        return copy;
    }

    private static boolean looksLikePrintableText(byte[] bytes, int offset, int size) {
        if (offset >= size) return false;
        int checked = Math.min(size, offset + 256);
        for (int i = offset; i < checked; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) return false;
            if (b < 0x20 && b != '\t' && b != '\r' && b != '\n') return false;
        }
        return true;
    }

    private static boolean looksLikeBinaryContainer(byte[] bytes, int size) {
        if (size >= 8 && ((bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') ||
            (bytes[4] == 's' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') ||
            (bytes[4] == 'm' && bytes[5] == 'o' && bytes[6] == 'o' && bytes[7] == 'f'))) return true;
        if (size >= 4 && bytes[0] == 0x1A && bytes[1] == 0x45 && bytes[2] == (byte) 0xDF && bytes[3] == (byte) 0xA3) return true;
        if (size >= 189 && bytes[0] == 0x47 && bytes[188] == 0x47) return true;
        if (size >= 4 && bytes[0] == 'F' && bytes[1] == 'L' && bytes[2] == 'V') return true;
        if (size >= 4 && bytes[0] == 'O' && bytes[1] == 'g' && bytes[2] == 'g' && bytes[3] == 'S') return true;
        if (size >= 4 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F') return true;
        if (size >= 3 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') return true;
        // PNG/GIF/JPEG disguised TS segments and raw ADTS audio frames.
        if (size >= 4 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') return true;
        if (size >= 4 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') return true;
        if (size >= 3 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) return true;
        if (size >= 2 && bytes[0] == (byte) 0xFF && (bytes[1] & 0xF6) == 0xF0) return true;
        return false;
    }

    private static final java.util.regex.Pattern CONTENT_RANGE =
        java.util.regex.Pattern.compile("bytes ([0-9]{1,19})-([0-9]{1,19})/([0-9]{1,19}|\\*)",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern BYTE_RANGE =
        java.util.regex.Pattern.compile("bytes=([0-9]{1,19})-([0-9]{0,19})",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static long ownedRangeLength(Object[] values, String request) {
        if (values == null || values.length < 4 || !Integer.valueOf(206).equals(values[0]) ||
            !(values[3] instanceof Map<?, ?> headers)) return -1;
        String contentRange = null;
        String contentLength = null;
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String value)) continue;
            if ("Content-Range".equalsIgnoreCase(key)) contentRange = value;
            else if ("Content-Length".equalsIgnoreCase(key)) contentLength = value;
            else if ("Content-Encoding".equalsIgnoreCase(key) && !value.equalsIgnoreCase("identity")) return -1;
        }
        if (contentRange == null) return -1;
        var actual = CONTENT_RANGE.matcher(contentRange);
        if (!actual.matches()) return -1;
        try {
            long start = Long.parseLong(actual.group(1));
            long end = Long.parseLong(actual.group(2));
            long total = "*".equals(actual.group(3)) ? -1 : Long.parseLong(actual.group(3));
            if (start > end || end == Long.MAX_VALUE || (total >= 0 && end >= total)) return -1;
            if (request == null) {
                if (start != 0 || total < 0 || end != total - 1) return -1;
            } else {
                var wanted = BYTE_RANGE.matcher(request);
                if (!wanted.matches() || Long.parseLong(wanted.group(1)) != start ||
                    (!wanted.group(2).isEmpty() && end > Long.parseLong(wanted.group(2)))) return -1;
            }
            long length = end - start + 1;
            if (contentLength != null && Long.parseLong(contentLength) != length) return -1;
            return length;
        } catch (NumberFormatException overflow) {
            return -1;
        }
    }

    /** FongMi Proxy.createResponse(Object[]) with a private-host error body. */
    public static Response fromUpstreamResponse(Object[] values) {
        return fromUpstreamResponse(values, -1);
    }

    private static Response fromUpstreamResponse(Object[] values, long rangeLength) {
        if (values == null || values.length == 0) {
            return error(BAD_GATEWAY);
        }
        if (values[0] instanceof Response) return mark((Response) values[0]);
        if (values.length < 3 || !(values[0] instanceof Integer)) {
            return error(BAD_GATEWAY);
        }
        int code = (Integer) values[0];
        boolean emptyBodyAllowed = (code >= 400 && code <= 599) || code == 204 || code == 304 || (code >= 300 && code <= 308);
        if (!(values[1] instanceof String) && !(values[1] == null && emptyBodyAllowed)) {
            return error(BAD_GATEWAY);
        }
        if (!(values[2] instanceof InputStream) && !(values[2] == null && emptyBodyAllowed)) {
            return error(BAD_GATEWAY);
        }
        String mime = values[1] instanceof String && !((String) values[1]).isEmpty()
            ? (String) values[1] : "text/plain";
        InputStream input = (InputStream) values[2];
        Response.Status known = Response.Status.lookup(code);
        Response.IStatus status = known != null ? known :
            code >= 100 && code <= 599 ? new CustomStatus(code) :
            Response.Status.INTERNAL_ERROR;
        try {
            Response result;
            if (input == null) {
                result = NanoHTTPD.newFixedLengthResponse(status, mime, "");
            } else if (rangeLength > 0) {
                // The peer-verified listener supplied a matching, identity-encoded 206.
                // Keep its long length so a truncated body reaches Media3 as an I/O error.
                result = NanoHTTPD.newFixedLengthResponse(status, mime, input, rangeLength);
                result.closeConnection(true);
            } else {
                result = NanoHTTPD.newChunkedResponse(status, mime, input);
            }
            if (values.length > 3 && values[3] instanceof Map) {
                Map<?, ?> headers = (Map<?, ?>) values[3];
                for (Map.Entry<?, ?> header : headers.entrySet()) {
                    if (!(header.getKey() instanceof String) ||
                        !(header.getValue() instanceof String)) continue;
                    String name = (String) header.getKey();
                    String value = (String) header.getValue();
                    if (name.equalsIgnoreCase("content-length") ||
                        name.equalsIgnoreCase("transfer-encoding") ||
                        name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0 ||
                        value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) continue;
                    result.addHeader(name, value);
                }
            }
            return mark(result);
        } catch (RuntimeException | Error failure) {
            if (input != null) {
                try { input.close(); } catch (IOException closeError) {
                    failure.addSuppressed(closeError);
                }
            }
            throw failure;
        }
    }

    private static final Response.IStatus BAD_GATEWAY = new CustomStatus(502);

    private static Response mark(Response response) {
        if (response.getStatus().getRequestStatus() >= 400) {
            response.addHeader("X-TV-Proxy-Error", "1");
            response.addHeader("X-TV-Proxy-Origin", "callback");
        }
        return response;
    }
    private static Response error(Response.IStatus status) {
        Response local = NanoHTTPD.newFixedLengthResponse(status, "text/plain", "Proxy unavailable");
        local.addHeader("X-TV-Proxy-Error", "1");
        local.addHeader("X-TV-Proxy-Origin", "local");
        return local;
    }
    private static final class CustomStatus implements Response.IStatus {
        private final int code;
        private CustomStatus(int code) { this.code = code; }
        @Override public int getRequestStatus() { return code; }
        @Override public String getDescription() { return code + " Proxy Status"; }
    }
    @Override public void close() {
        diagnostic = null;
        OwnedMedia owner = ownedMedia;
        ownedMedia = null;
        if (owner != null) owner.clear();
        ManifestResolver resolver = manifestResolver;
        manifestResolver = null;
        try { if (resolver != null) resolver.close(); }
        finally { stop(); }
    }
}
