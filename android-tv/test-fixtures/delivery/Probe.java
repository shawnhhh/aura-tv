// SPDX-License-Identifier: GPL-3.0-only
// Original, local DEX fixture for the two delivery APKs. Never linked into either.
package com.github.catvod.spider;
import android.content.Context;
import android.os.SystemClock;
import com.github.catvod.crawler.Spider;
import java.io.*;
import java.util.*;
import java.net.*;
import org.json.*;

public final class Probe extends Spider {
    private File dir;
    private static final String TITLE = "HERRIN Delivery Film";
    @Override public void init(Context context, String extend) {
        if (Init.base == null) throw new IllegalStateException();
        dir = context.getCacheDir();
    }
    @Override public String homeContent(boolean filter) {
        return "{\"list\":[{\"vod_id\":\"probe\",\"vod_name\":\"" + TITLE + "\",\"type_name\":\"电影\"}]}";
    }
    @Override public String searchContent(String query, boolean quick) { return homeContent(false); }
    @Override public String detailContent(List<String> ids) {
        String versions = new File(dir, "codec0").isFile()
            ? "A$codec0#B$codec1#C$codec2#D$codec3#E$codec4#F$codec5#G$codec6#H$codec7#I$codec8"
            : "Fail$fail#Play$play";
        return "{\"list\":[{\"vod_id\":\"probe\",\"vod_name\":\"" + TITLE +
            "\",\"vod_play_from\":\"Controlled\",\"vod_play_url\":\"" + versions + "\"}]}";
    }
    @Override public String playerContent(String flag, String id, List<String> vip) throws Exception {
        String query = "do=jar&siteKey=" + siteKey + "&part=";
        if (id.matches("codec[0-8]")) {
            return new JSONObject().put("parse",0).put("format",mime(id))
                .put("url","proxy://" + query + id + "&signed=a%2Bb%3Dc%26d").toString();
        }
        JSONObject track = new JSONObject().put("format","vtt").put("lang","zh").put("flag",1)
            .put("name","Controlled").put("url","proxy://" + query + "captions.vtt");
        // Exercise a symbolic CatVod callback, an independently bound listener
        // or /proxy resource, plus the canonical subtitle alias.
        String prefix = "http://127.0.0.1:-1/proxy?";
        if ("play".equals(id)) {
            String active = (String) Class.forName("com.github.catvod.Proxy")
                .getMethod("getUrl", boolean.class).invoke(null, true);
            prefix = active.replace("/proxy?", "/proxy/video.mp4?") + "&";
        }
        String url = prefix + query + id + "&signed=a%2Bb%3Dc%26d";
        if ("play".equals(id) && !new File(dir,"probe-uhd").exists()) url = listen();
        return new JSONObject().put("parse",0).put("format","mp4")
            .put("url","fail".equals(id) ? new JSONArray().put("").put(url) : (Object)url)
            .put("subs",new JSONArray().put(track)).toString();
    }
    // Exercise an actual JAR-owned media service on an unrelated, ephemeral port.
    // The service exposes only our synthetic fixture. It never resolves a URL.
    private String listen() throws IOException {
        ServerSocket local = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        local.setSoTimeout(120000);
        new Thread(() -> {
            try (ServerSocket server = local) {
                while (!server.isClosed()) {
                    Socket accepted = server.accept();
                    new Thread(() -> send(accepted)).start();
                }
            } catch (IOException ignored) { }
        }).start();
        return "http://127.0.0.1:" + local.getLocalPort() + "/media/private.mp4?signed=a%2Bb%3Dc%26d";
    }
    @SuppressWarnings("unchecked")
    private void send(Socket accepted) {
        try (Socket socket = accepted) {
            socket.setSoTimeout(5000);
            BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(),"US-ASCII"));
            String method = input.readLine();
            if (method == null || !(method.equals("GET /media/private.mp4?signed=a%2Bb%3Dc%26d HTTP/1.1")
                || method.equals("HEAD /media/private.mp4?signed=a%2Bb%3Dc%26d HTTP/1.1"))) return;
            Map<String,String> params = new HashMap<>();
            params.put("siteKey",siteKey);
            params.put("part","play");
            params.put("signed","a+b=c&d");
            for (String line; (line = input.readLine()) != null && !line.isEmpty();) {
                if (line.regionMatches(true,0,"Range:",0,6)) params.put("range",line.substring(6).trim());
            }
            Object[] data = proxy(params);
            OutputStream out = socket.getOutputStream();
            if (data.length < 4) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"));
                return;
            }
            try (InputStream stream = (InputStream)data[2]) {
                StringBuilder header = new StringBuilder("HTTP/1.1 " + data[0] + " OK\r\nContent-Type: video/mp4\r\nConnection: close\r\n");
                for (Map.Entry<String,String> field : ((Map<String,String>)data[3]).entrySet())
                    header.append(field.getKey()).append(": ").append(field.getValue()).append("\r\n");
                out.write(header.append("\r\n").toString().getBytes("US-ASCII"));
                out.flush();
                if (method.startsWith("HEAD")) return;
                byte[] bytes = new byte[16384];
                for (int n; (n = stream.read(bytes)) >= 0;) out.write(bytes,0,n);
            }
        } catch (Exception ignored) { /* The player can cancel range transfers. */ }
    }
    private String mime(String part) {
        if ("codec3".equals(part) || "codec4".equals(part)) return "video/webm";
        if ("codec5".equals(part)) return "video/mp2t";
        if ("codec0".equals(part) || "play".equals(part)) return "video/mp4";
        return "video/x-matroska";
    }
    @Override public Object[] proxy(Map<String,String> params) throws Exception {
        if (!siteKey.equals(params.get("siteKey"))) throw new SecurityException();
        String part = params.get("part");
        if ("captions.vtt".equals(part)) {
            byte[] data = "WEBVTT\n\n00:00:00.000 --> 06:00:00.000\nHERRIN Subtitle\n\n".getBytes("UTF-8");
            return new Object[]{200,"text/vtt",new ByteArrayInputStream(data)};
        }
        if (!"a+b=c&d".equals(params.get("signed"))) throw new IOException();
        if ("fail".equals(part)) {
            new File(dir,"probe-failure").createNewFile();
            return new Object[]{400,null,null};
        }
        if (!"play".equals(part) && (part==null || !part.matches("codec[0-8]"))) throw new IOException();
        File file = new File(dir,"play".equals(part) ? "probe.mp4" : part);
        String range = params.get("range");
        if (range == null) range = params.get("Range");
        boolean ranged = range != null && range.matches("bytes=[0-9]+-.*");
        long start = ranged ? Long.parseLong(range.substring(6,range.indexOf('-'))) : 0;
        if (new File(dir,"probe-uhd").exists()) return remote(start, ranged);
        if (start >= file.length()) return new Object[]{416,null,null};
        Map<String,String> headers = new HashMap<>();
        headers.put("Accept-Ranges","bytes");
        headers.put("Content-Length",Long.toString(file.length()-start));
        if (ranged) headers.put("Content-Range","bytes " + start + "-" + (file.length()-1) + "/" + file.length());
        FileInputStream in = new FileInputStream(file);
        in.getChannel().position(start);
        final boolean slow = start > 0 && new File(dir,"probe-slow").exists();
        if (slow) new File(dir,"probe-range").createNewFile();
        return new Object[]{ranged ? 206 : 200,mime(part),new FilterInputStream(in) {
            int reads;
            @Override public int read(byte[] bytes,int off,int count) throws IOException {
                // Delayed first byte, restricted throughput, then a short stall after a seek.
                if (slow) {
                    SystemClock.sleep(reads == 0 ? 1800 : reads == 4 ? 1400 : 80);
                    reads++;
                    count = Math.min(count,4096);
                }
                return super.read(bytes,off,count);
            }
        },headers};
    }

    // Test-only server on the separate CI host via adb reverse. No user URL,
    // credentials, inbound headers or redirects are accepted by this fixture.
    private Object[] remote(long start, boolean ranged) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
            new java.net.URL("http://127.0.0.1:17673/fixture.mp4").openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(5000);
        c.setReadTimeout(10000);
        c.setUseCaches(false);
        if (ranged) c.setRequestProperty("Range","bytes=" + start + "-");
        try {
            int status = c.getResponseCode();
            if (status != (ranged ? 206 : 200)) throw new IOException();
            long length = Long.parseLong(c.getHeaderField("Content-Length"));
            if (length <= 0 || length + start <= 4294967296L) throw new IOException();
            Map<String,String> headers = new HashMap<>();
            headers.put("Accept-Ranges","bytes");
            headers.put("Content-Length",Long.toString(length));
            if (ranged) headers.put("Content-Range",c.getHeaderField("Content-Range"));
            boolean slow = start > 0 && new File(dir,"probe-slow").exists();
            if (slow) new File(dir,"probe-range").createNewFile();
            return new Object[]{status,"video/mp4",new FilterInputStream(c.getInputStream()) {
                int reads;
                @Override public int read(byte[] bytes, int off, int count) throws IOException {
                    if (slow) {
                        SystemClock.sleep(reads == 0 ? 1500 : reads == 8 ? 600 : 6);
                        reads++;
                    }
                    return super.read(bytes,off,count);
                }
                @Override public void close() throws IOException {
                    try { super.close(); } finally { c.disconnect(); }
                }
            },headers};
        } catch (Exception e) {
            c.disconnect();
            throw e;
        }
    }
}
