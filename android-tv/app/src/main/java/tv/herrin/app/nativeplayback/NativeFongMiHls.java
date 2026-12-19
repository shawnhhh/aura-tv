/* SPDX-License-Identifier: GPL-3.0-only
 * FongMi host adaptation: rebind HLS nested references from upstream fixed
 * ports to the selected Spider's private NanoHTTPD session.
 */
package tv.herrin.app.nativeplayback;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Real HLS playlist URI conversion; never touches MP4/TS bytes. */
public final class NativeFongMiHls {
    // 2-hour movies with 2-second signed CDN segments commonly exceed 256 KiB (up to ~1.5 MiB).
    public static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;
    private static final Pattern URI_ATTRIBUTE =
        Pattern.compile("URI=\"([^\"\\r\\n]{1,4096})\"");

    private NativeFongMiHls() {}

    /** Fixed codes only; never export playlist text or private nested references. */
    public static String rejectionCode(String playlist) {
        if (playlist == null || playlist.isEmpty()) return "HLS_BODY_EMPTY";
        if (playlist.length() > MAX_MANIFEST_BYTES) return "HLS_MANIFEST_SIZE_LIMIT";
        String header = playlist.startsWith("\uFEFF") ? playlist.substring(1) : playlist;
        if (header.length() >= 2 && header.charAt(0) == 0x1F && header.charAt(1) == 0xFFFD)
            return "HLS_BODY_GZIP";
        header = header.stripLeading();
        if (header.startsWith("#EXTM3U")) return "HLS_REFERENCE_REWRITE_REJECTED";
        if (header.startsWith("{") || header.startsWith("[")) return "HLS_BODY_JSON";
        if (header.startsWith("http://") || header.startsWith("https://")) return "HLS_BODY_URL";
        if (header.startsWith("<?xml") || header.startsWith("<Error")) return "HLS_BODY_XML";
        if (header.startsWith("\uFFFD\uFFFD") || header.indexOf('\u0000') >= 0) return "HLS_BODY_BINARY_OR_UTF16";
        if (header.startsWith("I0VYVE0zV")) return "HLS_BODY_BASE64";
        if (header.regionMatches(true, 0, "forbidden", 0, 9) ||
            header.regionMatches(true, 0, "access denied", 0, 13)) return "HLS_BODY_ACCESS_DENIED";
        if (header.regionMatches(true, 0, "error", 0, 5)) return "HLS_BODY_ERROR_TEXT";
        if (header.regionMatches(true, 0, "<html", 0, 5) ||
            header.regionMatches(true, 0, "<!doctype", 0, 9)) return "HLS_BODY_HTML";
        return "HLS_HEADER_INVALID";
    }

    /** Returns a canonical playlist starting with #EXTM3U if the input is a valid HLS playlist
     * (allowing leading comments or Spider playlists starting directly with #EXT-X- / #EXTINF:). */
    public static String normalizeHeader(String playlist) {
        if (playlist == null || playlist.length() > MAX_MANIFEST_BYTES) return null;
        String header = playlist.startsWith("\uFEFF") ? playlist.substring(1) : playlist;
        String trimmed = header.stripLeading();
        if (trimmed.startsWith("#EXTM3U")) return trimmed;
        if (trimmed.startsWith("#EXT-X-") || trimmed.startsWith("#EXTINF:")) {
            return "#EXTM3U\n" + trimmed;
        }
        int headLimit = Math.min(trimmed.length(), 512);
        String prefix = trimmed.substring(0, headLimit);
        int marker = prefix.indexOf("\n#EXTM3U");
        if (marker >= 0) {
            String before = prefix.substring(0, marker);
            boolean onlyComments = true;
            for (String line : before.split("\n")) {
                String t = line.trim();
                if (!t.isEmpty() && !t.startsWith("#")) { onlyComments = false; break; }
            }
            if (onlyComments) return trimmed.substring(marker + 1);
        }
        return null;
    }

    /** A callback may carry one media reference, never a multiline URL list. */
    public static String singleReference(String body) {
        if (body == null) return null;
        String value = body.trim();
        if (value.length() < 1 || value.length() > 8192) return null;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) <= ' ' || value.charAt(i) == '\\') return null;
        try {
            URI uri = new URI(value);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())) ||
                uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) return null;
            return value;
        } catch (Exception ignored) { return null; }
    }

    /** Only a fetched same-origin manifest has a trustworthy remote relative base. */
    public static String resolveReferences(String playlist, String source) {
        String body = normalizeHeader(playlist);
        if (body == null) return null;
        final URI base;
        try { base = new URI(source); } catch (Exception ignored) { return null; }
        StringBuilder output = new StringBuilder();
        for (String line : body.split("\n", -1)) {
            String plain = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            if (plain.startsWith("#")) {
                Matcher finder = URI_ATTRIBUTE.matcher(plain);
                StringBuffer changed = new StringBuffer();
                while (finder.find()) {
                    String resolved = sameOriginReference(base, finder.group(1));
                    if (resolved == null) return null;
                    finder.appendReplacement(changed, Matcher.quoteReplacement("URI=\"" + resolved + "\""));
                }
                finder.appendTail(changed);
                plain = changed.toString();
            } else if (!plain.isBlank()) {
                plain = sameOriginReference(base, plain);
                if (plain == null) return null;
            }
            if (output.length() > 0) output.append('\n');
            output.append(plain);
        }
        return output.toString();
    }

    private static String sameOriginReference(URI base, String ref) {
        try {
            String candidate = singleReference(base.resolve(ref.trim()).toString());
            if (candidate == null) return null;
            URI uri = new URI(candidate);
            if (!base.getScheme().equalsIgnoreCase(uri.getScheme()) ||
                !base.getHost().equalsIgnoreCase(uri.getHost()) || effectivePort(base) != effectivePort(uri)) return null;
            return candidate;
        } catch (Exception ignored) { return null; }
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    public static String rewrite(String playlist, String siteKey, NativeFongMiProxy proxy) {
        return rewrite(playlist, siteKey, proxy, null);
    }

    interface Reference { String bind(String original); }
    static String rewrite(String playlist, String siteKey, NativeFongMiProxy proxy, Reference mapper) {
        String header = normalizeHeader(playlist);
        if (header == null) return null;
        // Emit a canonical UTF-8 HLS header. A decoded U+FEFF BOM can make
        // Media3's HlsPlaylistParser reject otherwise valid Spider playlists.
        String[] lines = header.split("\n", -1);
        StringBuilder result = new StringBuilder(header.length() + 128);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String plain = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            String changed;
            if (plain.startsWith("#")) {
                Matcher finder = URI_ATTRIBUTE.matcher(plain);
                StringBuffer output = new StringBuffer();
                while (finder.find()) {
                    String bound = mapper == null ? translate(finder.group(1), siteKey, proxy) : mapper.bind(finder.group(1));
                    if (bound == null) return null;
                    finder.appendReplacement(output,
                        Matcher.quoteReplacement("URI=" + (char) 34 + bound + (char) 34));
                }
                finder.appendTail(output);
                changed = output.toString();
            } else if (plain.isBlank()) {
                changed = plain;
            } else {
                changed = mapper == null ? translate(plain, siteKey, proxy) : mapper.bind(plain.trim());
                if (changed == null) return null;
            }
            result.append(changed);
            if (line.endsWith("\r")) result.append('\r');
            if (i < lines.length - 1) result.append('\n');
        }
        return result.toString();
    }

    private static String translate(String original, String siteKey, NativeFongMiProxy proxy) {
        String candidate = original.trim();
        if (candidate.regionMatches(true, 0, "proxy://", 0, 8)) {
            return NativeFongMiRoute.url(candidate, siteKey, proxy);
        }
        if (candidate.regionMatches(true, 0, "http://", 0, 7) ||
            candidate.regionMatches(true, 0, "https://", 0, 8)) {
            // Use the same authority, site and capability checks as playerContent,
            // including IPv6 and alternative loopback forms. Never fall back to a
            // raw local URL when a malformed reference fails validation.
            return NativeFongMiRoute.providerReference(sanitizeHttpReference(candidate), siteKey, proxy);
        }
        return original;
    }

    /**
     * Escapes illegal literal path/query characters (spaces, pipes, braces, brackets, quotes)
     * in HTTP(S) HLS references so local loopback detection and Media3 OkHttpDataSource never
     * fail with Malformed URL, while keeping scheme, authority, %XX escapes, and signed query order intact.
     */
    static String sanitizeHttpReference(String candidate) {
        if (candidate == null || candidate.isEmpty()) return candidate;
        int schemeEnd;
        if (candidate.regionMatches(true, 0, "http://", 0, 7)) schemeEnd = 7;
        else if (candidate.regionMatches(true, 0, "https://", 0, 8)) schemeEnd = 8;
        else return candidate;
        int pathStart = candidate.indexOf('/', schemeEnd);
        int queryStart = candidate.indexOf('?', schemeEnd);
        int split = pathStart >= 0 && queryStart >= 0 ? Math.min(pathStart, queryStart)
            : pathStart >= 0 ? pathStart : queryStart;
        if (split < 0) return candidate;
        String suffix = candidate.substring(split);
        StringBuilder out = null;
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            // Media3 must still be able to substitute HLS variables.
            if (c == '{' && suffix.startsWith("{$", i)) {
                int end = suffix.indexOf('}', i + 2);
                if (end > i && suffix.substring(i + 2, end).matches("[A-Za-z0-9_-]+")) {
                    if (out != null) out.append(suffix, i, end + 1);
                    i = end;
                    continue;
                }
            }
            String escaped = switch (c) {
                case ' ' -> "%20";
                case '|' -> "%7C";
                case '{' -> "%7B";
                case '}' -> "%7D";
                case '"' -> "%22";
                case '<' -> "%3C";
                case '>' -> "%3E";
                case '[' -> "%5B";
                case ']' -> "%5D";
                case '^' -> "%5E";
                case '`' -> "%60";
                case '\\' -> "%5C";
                default -> null;
            };
            if (escaped != null) {
                if (out == null) {
                    out = new StringBuilder(candidate.length() + 16);
                    out.append(candidate, 0, split);
                    out.append(suffix, 0, i);
                }
                out.append(escaped);
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? candidate : out.toString();
    }
}
