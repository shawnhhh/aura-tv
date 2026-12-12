// SPDX-License-Identifier: GPL-3.0-only
// Original, local DEX fixture for the two delivery APKs. Never linked into either.
package com.github.catvod.spider;
import android.content.Context;
import android.os.SystemClock;
import com.github.catvod.crawler.Spider;
import java.io.*;
import java.util.*;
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
        return "{\"list\":[{\"vod_id\":\"probe\",\"vod_name\":\"" + TITLE +
            "\",\"vod_play_from\":\"Controlled\",\"vod_play_url\":\"Fail$fail#Play$play\"}]}";
    }
    @Override public String playerContent(String flag, String id, List<String> vip) throws Exception {
        String query = "do=jar&siteKey=" + siteKey + "&part=";
        JSONObject track = new JSONObject().put("format","vtt").put("lang","zh").put("flag",1)
            .put("name","Controlled").put("url",Init.base + "&" + query + "captions.vtt");
        return new JSONObject().put("parse",0).put("format","mp4")
            .put("url","proxy://" + query + id + "&signed=a%2Bb%3Dc%26d")
            .put("subs",new JSONArray().put(track)).toString();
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
        if (!"play".equals(part)) throw new IOException();
        File file = new File(dir,"probe.mp4");
        String range = params.get("range");
        if (range == null) range = params.get("Range");
        boolean ranged = range != null && range.matches("bytes=[0-9]+-.*");
        long start = ranged ? Long.parseLong(range.substring(6,range.indexOf('-'))) : 0;
        if (start >= file.length()) return new Object[]{416,null,null};
        Map<String,String> headers = new HashMap<>();
        headers.put("Accept-Ranges","bytes");
        headers.put("Content-Length",Long.toString(file.length()-start));
        if (ranged) headers.put("Content-Range","bytes " + start + "-" + (file.length()-1) + "/" + file.length());
        FileInputStream in = new FileInputStream(file);
        in.getChannel().position(start);
        final boolean slow = start > 0 && new File(dir,"probe-slow").exists();
        if (slow) new File(dir,"probe-range").createNewFile();
        return new Object[]{ranged ? 206 : 200,"video/mp4",new FilterInputStream(in) {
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
}
