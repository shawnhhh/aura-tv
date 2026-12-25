/* SPDX-License-Identifier: GPL-3.0-only
 * FongMi/TV proxy URL conversion in the authorized Herrin Android host.
 * No do= operation whitelist: selected Spider determines its own dispatch.
 */
package tv.herrin.app.nativeplayback;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Routes original FongMi proxy:// aliases and site-bound /proxy URLs onto the
 * current authorized site's native FongMi HTTP proxy, without a second proxy.
 */
public final class NativeFongMiRoute {
    private static final int MAX_URL = 8192;
    private NativeFongMiRoute() {}

    /** An authenticated native loopback route, independent of do operation. */
    public static boolean isNativeProxy(String mediaUrl) {
        try {
            URI uri = new URI(mediaUrl);
            if (!isLoopback(uri) || !"/proxy".equals(uri.getRawPath())) return false;
            Map<String, String> params = parse(uri.getRawQuery());
            return params != null && params.containsKey("session");
        } catch (Exception ignored) {
            return false;
        }
    }

    public enum Health {
        READY, NOT_PROXY, INVALID_SESSION, INVALID_PORT,
        HTTP_403, HTTP_404, HTTP_5XX, HTTP_OTHER,
        CONNECT_REFUSED, TIMEOUT, IO_MAIN_THREAD, IO_CONNECT, IO_SOCKET,
        IO_POLICY, IO_TLS, IO_STREAM, IO_UNKNOWN, IO_FAILURE
    }

    /** A bounded real HTTP probe of this exact active loopback session. */
    public static Health probe(String mediaUrl, String authorizedSite) {
        URI uri;
        try { uri = new URI(mediaUrl); }
        catch (Exception invalid) { return Health.NOT_PROXY; }
        if (!isLoopback(uri) || !"/proxy".equals(uri.getPath())) return Health.NOT_PROXY;
        if (uri.getPort() < 1 || uri.getPort() > 65535) return Health.INVALID_PORT;
        Map<String, String> args = parse(uri.getRawQuery());
        if (args == null || args.get("session") == null ||
            args.get("session").length() < 24 ||
            authorizedSite == null || authorizedSite.isBlank()) return Health.INVALID_SESSION;
        if (args.containsKey("siteKey") &&
            !authorizedSite.equals(args.get("siteKey"))) return Health.HTTP_403;
        String healthUrl = "http://127.0.0.1:" + uri.getPort() +
            "/health?session=" + URLEncoder.encode(args.get("session"), StandardCharsets.UTF_8) +
            "&siteKey=" + URLEncoder.encode(authorizedSite, StandardCharsets.UTF_8);
        // A media GET can leave a closed keep-alive socket in Android's
        // process-wide HTTP pool. Never reuse it to authorize another session.
        // No cookie jar, cache, redirect, system proxy or media callback here.
        okhttp3.Request request = new okhttp3.Request.Builder().url(healthUrl)
            .header("Connection", "close").header("Cache-Control", "no-store").build();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        for (int attempt = 0; attempt < 2; attempt++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return Health.TIMEOUT;
            try {
                okhttp3.Call call = HealthClient.INSTANCE.newCall(request);
                call.timeout().timeout(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
                try (okhttp3.Response response = call.execute()) {
                    int status = response.code();
                    if (status == 204) return Health.READY;
                    if (status == 403) return Health.HTTP_403;
                    if (status == 404) return Health.HTTP_404;
                    if (status >= 500 && status <= 599) return Health.HTTP_5XX;
                    return Health.HTTP_OTHER;
                }
            } catch (Exception failure) {
                Health code = healthFailure(failure);
                // A truncated response to this idempotent loopback health GET
                // may be rechecked once, within the same deadline and capability.
                // No retry on an HTTP status, authorization error or timeout.
                if (attempt != 0 || code != Health.IO_STREAM ||
                    !(failure instanceof java.io.EOFException || failure.getCause() instanceof java.io.EOFException))
                    return code;
            }
        }
        return Health.IO_STREAM;
    }

    private static final class HealthClient {
        private static final okhttp3.OkHttpClient INSTANCE = new okhttp3.OkHttpClient.Builder()
            .connectionPool(new okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS))
            .proxy(java.net.Proxy.NO_PROXY)
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .build();
    }

    /** Fixed codes only: never expose exception messages, private URLs or credentials. */
    public static Health healthFailure(Throwable failure) {
        java.util.List<Throwable> causes = new java.util.ArrayList<>();
        for (Throwable next = failure; next != null && causes.size() < 12; next = next.getCause()) causes.add(next);
        for (Throwable next : causes) {
            if (next.getClass().getName().equals("android.os.NetworkOnMainThreadException")) return Health.IO_MAIN_THREAD;
            if (next instanceof SecurityException) return Health.IO_POLICY;
            if (next instanceof javax.net.ssl.SSLException || next instanceof java.security.cert.CertificateException) return Health.IO_TLS;
            // Android cleartext denial is UnknownServiceException. Inspect only
            // its fixed platform marker; never retain or return the message.
            if (next instanceof java.net.UnknownServiceException &&
                String.valueOf(next.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("cleartext")) return Health.IO_POLICY;
        }
        for (Throwable next : causes) {
            if (next instanceof java.net.SocketTimeoutException) return Health.TIMEOUT;
            if (next instanceof java.net.ConnectException) return Health.CONNECT_REFUSED;
            if (next instanceof java.net.UnknownHostException || next instanceof java.net.NoRouteToHostException) return Health.IO_CONNECT;
            if (next instanceof java.net.SocketException) return Health.IO_SOCKET;
        }
        for (Throwable next : causes) if (next instanceof java.io.IOException) return Health.IO_STREAM;
        return Health.IO_UNKNOWN;
    }

    /** Returns null for an invalid or foreign proxy. Ordinary external media
     * URLs are unchanged and validated by the existing media URL boundary. */
    public static String url(String source, String siteKey, NativeFongMiProxy proxy) {
        if (source == null || source.isBlank() || source.length() > MAX_URL ||
            siteKey == null || siteKey.isBlank() || proxy == null) return null;
        if (source.chars().anyMatch(Character::isISOControl)) return null;
        final boolean legacy = source.regionMatches(true, 0, "proxy://", 0, 8);
        boolean proxySuffix = false;
        final URI uri;
        final String query;
        if (legacy) {
            String tail = source.substring(8);
            if (tail.startsWith("/?")) tail = tail.substring(2);
            else if (tail.startsWith("?")) tail = tail.substring(1);
            if (tail.startsWith("/") || tail.startsWith("#") || tail.contains("#")) return null;
            query = tail;
            uri = null;
        } else {
            URI parsed = null;
            try { parsed = new URI(escapeQuery(source)); } catch (Exception ignored) { /* fallback authority check below */ }
            if (parsed != null) {
                if (!isLoopback(parsed)) {
                    if (isLoopbackHost(extractExternalHost(source))) return null;
                    return source;
                }
                if (parsed.getRawUserInfo() != null || parsed.getRawFragment() != null) return null;
                uri = parsed;
            } else {
                // External URLs from Spider playerContent frequently contain unencoded
                // Unicode, pipes, or brackets in query strings. Only loopback/proxy URLs
                // require strict URI parsing and session capability binding.
                String host = extractExternalHost(source);
                if (host != null && !isLoopbackHost(host)) return source;
                return null;
            }
            proxySuffix = !"/proxy".equals(uri.getRawPath());
            if (proxySuffix && !proxyResource(uri.getRawPath())) return null;
            query = repairSessionDelimiter(uri.getRawQuery(), uri.getPort(), proxy);
        }
        Map<String, String> params = parse(query);
        if (params == null || params.size() > 32) return null;
        // A suffix is only a format hint. Dispatch by the same explicit
        // CatVod arguments as /proxy. Never open the supplied local port.
        if (proxySuffix && params.getOrDefault("do", "").isBlank() &&
            params.getOrDefault("siteKey", "").isBlank()) return null;
        String routeSite = params.get("siteKey");
        if (routeSite != null && !siteKey.equals(routeSite)) return null;
        boolean currentPort = !legacy && uri.getPort() == proxy.port();
        String priorToken = params.remove("session");
        // Current URLs require their real session. The host may also carry
        // static capabilities it issued to this same approved JAR/grant; Init
        // can cache one before the active site (and its listener) changes.
        boolean inheritedStatic = !legacy && routeSite == null &&
            proxy.ownsRetiredStaticOrigin(uri.getPort(), priorToken);
        if (currentPort && !proxy.sessionToken().equals(priorToken) && !inheritedStatic) return null;
        // Never exchange an unknown local server's token for our capability.
        // Site-bound URLs remain subject to the full site check above.
        if (!currentPort && priorToken != null && !inheritedStatic) return null;
        // Site-free FongMi routes are the already authorized JAR's static
        // Proxy.proxy callback. They never execute arbitrary scripts.
        if (routeSite == null && !proxy.hasStaticHandler()) return null;
        if (params.containsKey("__herrin_static")) return null;
        if (params.containsKey("__herrin_media") && (!currentPort || routeSite == null ||
            params.size() != 2 || inheritedStatic)) return null;
        StringBuilder answer = new StringBuilder(proxy.baseUrl());
        for (Map.Entry<String, String> entry : params.entrySet()) {
            answer.append('&')
                .append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return answer.length() <= MAX_URL ? answer.toString() : null;
    }

    // FongMi/TV 305dff2 server/process/Proxy matches a /proxy prefix and
    // passes parameters, not the path, to BaseLoader.proxy. Keep only a
    // resource suffix in that namespace. The canonical listener and health
    // checks still accept /proxy exclusively, with the real session token.
    private static boolean proxyResource(String path) {
        if (path == null || path.length() > 512) return false;
        if (path.matches("/proxy\\.[A-Za-z0-9]{1,12}")) return true;
        if (!path.startsWith("/proxy/")) return false;
        if (path.equals("/proxy/")) return true;
        for (String component : path.substring(7).split("/", -1)) {
            if (!component.matches("[A-Za-z0-9_~-][A-Za-z0-9._~-]{0,127}")) return false;
        }
        return true;
    }

    public static String playerContent(String json, String siteKey, NativeFongMiProxy proxy) {
        try {
            JSONObject root = new JSONObject(json);
            Object data = root.opt("url");
            if (data instanceof String) {
                String rawUrl = ((String) data).trim();
                String playUrl = root.optString("playUrl", "").trim();
                String next = mediaUrl(rawUrl, siteKey, proxy);
                if (next == null) {
                    boolean parseWithPlayUrl = root.optInt("parse", 0) == 1 && !rawUrl.isEmpty() &&
                        !rawUrl.contains("://") && !playUrl.isEmpty() &&
                        hasMediaScheme(playUrl.startsWith("json:") ? playUrl.substring(5) : playUrl) &&
                        !isLoopbackHost(extractExternalHost(playUrl.startsWith("json:") ? playUrl.substring(5) : playUrl));
                    if (!parseWithPlayUrl) return null;
                    next = rawUrl;
                }
                // The opaque binding hides the original file extension. Retain
                // an explicit HLS hint for listeners without HEAD support.
                if (root.optString("format", "").trim().isEmpty() && next.contains("&__herrin_media=")
                        && isNativeProxy(next) && rawUrl.split("[?]", 2)[0].toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8"))
                    root.put("format", "m3u8");
                root.put("url", next);
            } else if (data instanceof JSONArray) {
                JSONArray all = addressList((JSONArray) data);
                if (all == null) return null;
                root.put("url", all);
                boolean captionPending = false;
                for (int i = 0; i < all.length(); i++) {
                    Object entry = all.opt(i);
                    if (!(entry instanceof String)) return null;
                    String value = ((String) entry).trim();
                    if (hasMediaScheme(value) || encodedMedia(value) || value.startsWith("//")) {
                        String next = mediaUrl(value, siteKey, proxy);
                        if (next == null) return null;
                        all.put(i, next);
                        captionPending = false;
                    } else {
                        // CatVod alternates its human-readable labels with addresses.
                        // Only the address is subject to the native proxy authority.
                        if (captionPending || !validCaption(value)) return null;
                        captionPending = true;
                    }
                }
                if (captionPending) return null;
            } else if (data instanceof JSONObject) {
                JSONArray values = ((JSONObject) data).optJSONArray("values");
                if (values == null || values.length() == 0 || values.length() > 20) return null;
                for (int i = 0; i < values.length(); i++) {
                    JSONObject row = values.optJSONObject(i);
                    if (row == null || !(row.opt("v") instanceof String)) return null;
                    String next = mediaUrl(row.optString("v"), siteKey, proxy);
                    if (next == null) return null;
                    row.put("v", next);
                }
            } else {
                return null;
            }
            // A subtitle is independently optional. Bind each proxy alias to
            // this same site, never replay a foreign/retired capability.
            JSONArray subs = root.optJSONArray("subs");
            if (subs != null) {
                JSONArray bound = new JSONArray();
                for (int i = 0; i < Math.min(6, subs.length()); ++i) {
                    JSONObject track = subs.optJSONObject(i);
                    if (track == null || !(track.opt("url") instanceof String)) continue;
                    String next = mediaUrl(track.optString("url"), siteKey, proxy);
                    if (next != null) bound.put(track.put("url", next));
                }
                root.put("subs", bound);
            }
            return root.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    // FongMi's UrlAdapter reads a flat name/value array. Normalize only
    // unambiguous name/value pairs before checking every URL in original order.
    // Never drop a rejected entry and silently switch quality or credentials.
    private static JSONArray addressList(JSONArray input) throws org.json.JSONException {
        if (input.length() == 0 || input.length() > 32) return null;
        JSONArray result = new JSONArray();
        boolean objects = input.opt(0) instanceof JSONObject;
        for (int i = 0; i < input.length(); ++i) {
            Object item = input.opt(i);
            if (objects) {
                if (!(item instanceof JSONObject) || input.length() > 16) return null;
                JSONObject row = (JSONObject) item;
                String key = row.has("v") ? "v" : "url";
                String name = "v".equals(key) ? "n" : "name";
                if (!(row.opt(key) instanceof String) || row.length() != (row.has(name) ? 2 : 1))
                    return null; // includes per-entry headers or competing address keys
                if (row.has(name) && !(row.opt(name) instanceof String || row.opt(name) instanceof Number))
                    return null;
                String label = row.optString(name, "").trim();
                if (!label.isEmpty()) {
                    if (!validCaption(label)) return null;
                    result.put(label);
                }
                String address = row.getString(key).trim();
                if (!hasMediaScheme(address) && !encodedMedia(address) && !address.startsWith("//")) return null;
                result.put(address);
            } else if (item instanceof String || item instanceof Number) {
                String value = String.valueOf(item).trim();
                if (value.isEmpty() || item instanceof Number) {
                    // Some legal pairs have an empty or numerical display name.
                    if ((i & 1) != 0 || input.length() % 2 != 0 || !(input.opt(i + 1) instanceof String))
                        return null;
                    String next = input.getString(i + 1).trim();
                    if (!hasMediaScheme(next) && !encodedMedia(next) && !next.startsWith("//")) return null;
                    if (value.isEmpty()) continue;
                }
                result.put(value);
            } else return null;
        }
        return result;
    }

    // Quote only illegal literal query characters. Keep existing escapes, +, and
    // signed query order intact. Authority, fragments and percent errors remain strict.
    public static String escapeQuery(String value) {
        int q = value.indexOf('?');
        if (q < 0) return value;
        return value.substring(0, q) + value.substring(q).replace(" ", "%20")
            .replace("|", "%7C").replace("{", "%7B").replace("}", "%7D")
            .replace("\"", "%22").replace("<", "%3C").replace(">", "%3E");
    }

    /** Fixed diagnostic classification after a failed conversion. Never return payload data. */
    public static String rejection(String json, String site, NativeFongMiProxy proxy) {
        final JSONObject root;
        try { root = new JSONObject(json); } catch (Exception ignored) { return "INVALID_JSON"; }
        Object value = root.opt("url");
        if (root.isNull("url")) return "NO_MEDIA";
        if (!(value instanceof String)) return "INVALID_SHAPE";
        String url = ((String) value).trim();
        if (url.isEmpty() || "null".equalsIgnoreCase(url)) return "NO_MEDIA";
        if (url.length() > MAX_URL) return "URL_LIMIT";
        url = unwrapMedia(url);
        if (url.startsWith("//")) url = "https:" + url;
        if (!hasMediaScheme(url)) return "UNSUPPORTED_URL";
        boolean alias = url.regionMatches(true, 0, "proxy://", 0, 8);
        try {
            URI uri = alias ? null : new URI(escapeQuery(url));
            if (!alias && !isLoopback(uri)) return "UNSUPPORTED_URL";
            if (!alias && !"/proxy".equals(uri.getRawPath()) && !proxyResource(uri.getRawPath()))
                return "INVALID_PROXY_PATH";
            Map<String, String> args = parse(alias ? url.substring(8).replaceFirst("^/?[?]", "")
                : repairSessionDelimiter(uri.getRawQuery(), uri.getPort(), proxy));
            if (args == null || args.size() > 32) return "INVALID_QUERY";
            if (args.containsKey("siteKey") && !site.equals(args.get("siteKey"))) return "SITE_MISMATCH";
            if (args.containsKey("__herrin_static")) return "RESERVED_PARAMETER";
            if (proxy.port() <= 0) return "SESSION_CLOSED";
            if (!alias && proxy.port() == uri.getPort() && !proxy.sessionToken().equals(args.get("session")))
                return "SESSION_EXPIRED";
            if (args.containsKey("session") && (alias || proxy.port() != uri.getPort())) return "FOREIGN_SESSION";
            if (!args.containsKey("siteKey") && !proxy.hasStaticHandler()) return "NO_STATIC_CALLBACK";
            return "INVALID_ROUTE";
        } catch (Exception ignored) { return "INVALID_QUERY"; }
    }

    /** No raw path, host, operation, query key/value, or plugin message in diagnostics. */
    public static String routeShape(String json, NativeFongMiProxy proxy) {
        try {
            Object raw = new JSONObject(json).opt("url");
            if (raw instanceof JSONArray) {
                JSONArray array = addressList((JSONArray) raw);
                if (array == null) return "ARRAY_SHAPE";
                boolean pending = false;
                for (int i = 0; i < array.length(); i++) {
                    String part = array.getString(i).trim();
                    if (hasMediaScheme(part) || encodedMedia(part) || part.startsWith("//")) {
                        pending = false;
                        String shape = routeShape(new JSONObject().put("url", part).toString(), proxy);
                        if (!"EXTERNAL".equals(shape)) return "ARRAY_" + shape;
                    } else {
                        if (pending || !validCaption(part)) return "ARRAY_ITEM";
                        pending = true;
                    }
                }
                return pending ? "ARRAY_UNPAIRED" : "ARRAY_EXTERNAL";
            }
            if (!(raw instanceof String)) return "NON_STRING";
            String value = ((String) raw).trim();
            if (value.isEmpty()) return "EMPTY";
            if (value.length() > MAX_URL) return "OVERSIZE";
            if (value.chars().anyMatch(Character::isISOControl)) return "CONTROL";
            if (encodedMedia(value)) return "ENCODED";
            if (value.startsWith("//")) return "SCHEME_RELATIVE";
            if (!hasMediaScheme(value)) {
                if (value.startsWith("/")) return "RELATIVE_PATH";
                if (value.matches("(?i)^(magnet|ed2k|rtsp|rtmp|ftp|thunder):.*")) return "NON_HTTP";
                if (value.matches("(?i)^(file|content|data|intent):.*")) return "DEVICE_SCHEME";
                if (value.startsWith("{") || value.startsWith("[")) return "JSON_STRING";
                return value.contains("://") ? "OTHER_SCHEME" : "PLAIN_VALUE";
            }
            boolean alias = value.regionMatches(true, 0, "proxy://", 0, 8);
            if (value.contains("#")) return "FRAGMENT";
            if (value.matches(".*%(?![A-Fa-f0-9]{2}).*")) return "BAD_ESCAPE";
            String query;
            if (!alias) {
                URI uri = new URI(escapeQuery(value));
                if (uri.getRawUserInfo() != null) return "USER_INFO";
                if (!isLoopback(uri)) {
                    if (isLoopbackHost(extractExternalHost(value))) {
                        if ("https".equalsIgnoreCase(uri.getScheme())) return "LOCAL_TLS";
                        String authorityText = uri.getRawAuthority();
                        if (authorityText == null) return "LOCAL_NO_AUTHORITY";
                        if (authorityText.contains("%")) return "LOCAL_ENCODED_AUTHORITY";
                        int colon = authorityText.lastIndexOf(':');
                        if (colon > 0) {
                            String port = authorityText.substring(colon + 1);
                            if (port.isEmpty()) return "LOCAL_EMPTY_PORT";
                            if (!port.matches("[0-9]+")) {
                                String kind = "-1".equals(port) ? "UNSET" :
                                    "port".equalsIgnoreCase(port) ? "PLACEHOLDER" : "NON_DECIMAL";
                                String path = uri.getRawPath();
                                return "LOCAL_" + kind + ("/proxy".equals(path) || proxyResource(path)
                                    ? "_PROXY" : "_PORT");
                            }
                            if (port.length() > 5 || Integer.parseInt(port) > 65535) return "LOCAL_PORT_RANGE";
                        }
                        return "LOCAL_INVALID_AUTHORITY";
                    }
                    return "EXTERNAL";
                }
                String path = uri.getRawPath();
                String owner = uri.getPort() == proxy.port() ? "ACTIVE_" : "OTHER_";
                if (path == null || path.isEmpty() || path.equals("/")) return owner + "ROOT";
                if (!"/proxy".equals(path)) {
                    if (path.startsWith("/proxy")) return owner + "PROXY_SUFFIX";
                    if (path.matches("(?i).+\\.(m3u8|mp4|ts|mkv|mpd|m4s|mov|webm)")) return owner + "MEDIA_PATH";
                    return owner + "CUSTOM_PATH";
                }
                query = repairSessionDelimiter(uri.getRawQuery(), uri.getPort(), proxy);
            } else query = value.substring(8).replaceFirst("^/?[?]", "");
            if (query == null || query.isEmpty()) return "QUERY_EMPTY";
            java.util.HashSet<String> keys = new java.util.HashSet<>();
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) continue;
                String key = URLDecoder.decode(pair.split("=", 2)[0], StandardCharsets.UTF_8);
                if (key.isEmpty()) return "QUERY_KEY_EMPTY";
                if (!keys.add(key)) return "QUERY_DUPLICATE";
                if (keys.size() > 32) return "QUERY_COUNT_LIMIT";
                if (URLDecoder.decode(pair, StandardCharsets.UTF_8).chars().anyMatch(Character::isISOControl))
                    return "QUERY_CONTROL";
            }
            return alias ? "ALIAS" : "CANONICAL";
        } catch (Exception ignored) { return "MALFORMED"; }
    }

    private static boolean hasMediaScheme(String value) {
        return value.regionMatches(true, 0, "https://", 0, 8) ||
            value.regionMatches(true, 0, "http://", 0, 7) ||
            value.regionMatches(true, 0, "proxy://", 0, 8);
    }

    private static boolean validCaption(String value) {
        if (value.isEmpty() || value.length() > 128 || value.contains("://") ||
            value.startsWith("/") || value.startsWith("\\") ||
            value.chars().anyMatch(Character::isISOControl)) return false;
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        return !(lower.startsWith("http:") || lower.startsWith("https:") ||
            lower.startsWith("proxy:") || lower.startsWith("file:") ||
            lower.startsWith("content:") || lower.startsWith("javascript:") ||
            lower.startsWith("data:") || lower.startsWith("intent:") ||
            lower.startsWith("ftp:") || lower.startsWith("rtmp:") ||
            lower.startsWith("rtsp:") || lower.startsWith("android-app:"));
    }

    private static boolean encodedMedia(String value) {
        return value.regionMatches(true, 0, "https%3A%2F%2F", 0, 14) ||
            value.regionMatches(true, 0, "http%3A%2F%2F", 0, 13) ||
            value.regionMatches(true, 0, "proxy%3A%2F%2F", 0, 14);
    }

    private static String unwrapMedia(String value) {
        if (!encodedMedia(value) || value.length() > MAX_URL) return value;
        // Unwrap at most one outer encoding. Never decode a regular signed
        // URL or turn a literal plus into a space. Validate the result normally.
        try { return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException badEncoding) { return value; }
    }

    // A missing CatVod port can only represent a symbolic callback, never
    // permission to guess a server or to reuse a stale listener. Restrict
    // translation to the exact /proxy namespace and explicit callback arguments.
    private static String symbolicProxy(String value) {
        if (!value.regionMatches(true, 0, "http://", 0, 7)) return null;
        int slash = value.indexOf('/', 7);
        int q = value.indexOf('?');
        if (slash < 0 || slash > 27 || q <= slash || value.indexOf('#') >= 0) return null;
        String authority = value.substring(7, slash);
        if (!authority.matches("(?i)(127[.]0[.]0[.]1|localhost):(-1|port)")) return null;
        String path = value.substring(slash, q);
        if (!"/proxy".equals(path) && !proxyResource(path)) return null;
        String query = value.substring(q + 1);
        Map<String,String> args = parse(query);
        if (args == null || args.getOrDefault("do", "").isBlank() ||
            args.containsKey("session") || args.containsKey("__herrin_media") ||
            args.containsKey("__herrin_static")) return null;
        return "proxy://?" + query;
    }

    // Only an approved playerContent response or its HLS manifest can
    // supply a symbolic callback. Generic URL validation remains strict.
    static String providerReference(String value, String siteKey, NativeFongMiProxy proxy) {
        if (value == null || value.length() > MAX_URL || value.chars().anyMatch(Character::isISOControl))
            return null;
        String alias = symbolicProxy(value);
        return url(alias == null ? value : alias, siteKey, proxy);
    }

    private static String mediaUrl(String source, String siteKey, NativeFongMiProxy proxy) {
        String value = unwrapMedia(source.trim());
        if (value.startsWith("//") && value.length() > 4) value = "https:" + value;
        if (!hasMediaScheme(value)) return null;
        if (value.length() > MAX_URL || value.chars().anyMatch(Character::isISOControl)) return null;
        String normalized = providerReference(value, siteKey, proxy);
        if (normalized != null || !value.regionMatches(true, 0, "http://", 0, 7)) return normalized;
        // Only a playerContent URL can mint a route. Never reinterpret a denied
        // /proxy, a stale session, or an arbitrary player request as provider media.
        return proxy.bindOwnedMedia(value, siteKey);
    }

    private static boolean isLoopback(URI uri) {
        if (!"http".equalsIgnoreCase(uri.getScheme())) return false;
        return isLoopbackHost(uri.getHost());
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String clean = host.trim();
        if (clean.startsWith("[") && clean.endsWith("]")) clean = clean.substring(1, clean.length() - 1);
        return clean.equalsIgnoreCase("localhost") || clean.equals("127.0.0.1") ||
            clean.equals("::1") || clean.equals("0:0:0:0:0:0:0:1") || clean.startsWith("127.");
    }

    private static String extractExternalHost(String source) {
        int schemeEnd = source.indexOf("://");
        if (schemeEnd <= 0) return null;
        String scheme = source.substring(0, schemeEnd).toLowerCase(java.util.Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
        int authStart = schemeEnd + 3;
        if (authStart >= source.length()) return null;
        int authEnd = source.length();
        for (int i = authStart; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authEnd = i;
                break;
            }
        }
        String authority = source.substring(authStart, authEnd);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.isEmpty()) return null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            return close > 1 ? authority.substring(0, close + 1) : null;
        }
        int colon = authority.indexOf(':');
        String host = colon >= 0 ? authority.substring(0, colon) : authority;
        return host.isEmpty() ? null : host;
    }

    private static Map<String, String> parse(String query) {
        if (query == null || query.length() > MAX_URL) return null;
        Map<String, String> out = new LinkedHashMap<>();
        if (query.isEmpty()) return out;
        try {
            for (String pair : query.split("&", -1)) {
                // String builders can leave an extra & after the session or at the end.
                if (pair.isEmpty()) continue;
                String key = URLDecoder.decode(pair.substring(0,
                    pair.indexOf('=') < 0 ? pair.length() : pair.indexOf('=')),
                    StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.contains("=") ?
                    pair.substring(pair.indexOf('=') + 1) : "", StandardCharsets.UTF_8);
                if (key.isEmpty() || key.chars().anyMatch(Character::isISOControl) ||
                    val.chars().anyMatch(Character::isISOControl)) return null;
                if (out.containsKey(key)) {
                    // An identical media hint has one unambiguous value. Never
                    // collapse duplicate authority, dispatch or credential keys.
                    if (!val.equals(out.get(key)) || !(key.equals("type") || key.equals("format") ||
                            key.equals("quality") || key.equals("flag"))) return null;
                    continue;
                }
                out.put(key, val);
            }
            return out;
        } catch (IllegalArgumentException invalidPercentEncoding) {
            return null;
        }
    }

    /**
     * Original CatVod JARs append "?do=..." onto Proxy.getUrl(), which had no
     * query string in FongMi. Repair that single delimiter only after proving
     * the prefix matches this live proxy's capability or owned static origin.
     */
    private static String repairSessionDelimiter(String query, int port, NativeFongMiProxy proxy) {
        if (query == null || !query.startsWith("session=")) return query;
        int question = query.indexOf('?', 8);
        if (question < 0) return query;
        int amp = query.indexOf('&', 8);
        if (amp >= 0 && amp < question) return query;
        String candidateToken = query.substring(8, question);
        boolean current = port == proxy.port() && proxy.sessionToken().equals(candidateToken);
        boolean retired = proxy.ownsRetiredStaticOrigin(port, candidateToken);
        if (!current && !retired) return query;
        return "session=" + candidateToken + "&" + query.substring(question + 1);
    }
}
