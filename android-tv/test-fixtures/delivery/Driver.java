// SPDX-License-Identifier: GPL-3.0-only
package tv.herrin.audit;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.*;
import android.content.*;
import android.content.pm.ApplicationInfo;
import android.graphics.*;
import android.os.*;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import fi.iki.elonen.NanoHTTPD;
import org.json.*;
import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

import static android.os.SystemClock.*;
import static android.view.KeyEvent.*;
import static android.view.accessibility.AccessibilityNodeInfo.*;

/**
 * Runs against installed APK bytes, with no references to application classes.
 * The driver may only install the original pinned fixture and control its network.
 * UI, paired LAN configuration and exported events are the observation points.
 * Never print a tree, screen, request body, exception message or source URL.
 */
public final class Driver extends Instrumentation {
    private String stage = "launch", origin, session = "", variant, commit;
    private Activity activity;
    private UiAutomation ui;
    private final StringBuilder trace = new StringBuilder();
    private final Set<String> seen = new TreeSet<>();
    private File scratch;
    private boolean uhd, codecs;
    private static final String[] samples = {
        "high10.mp4", "main10.mkv", "av1.mkv", "vp8.webm", "vp9.webm",
        "mpeg2.ts", "avc-flac.mkv", "avc-truehd.mkv", "avc-mp3.mkv"
    };
    private final Set<String> codecSessions = new HashSet<>();

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        variant = args.getString("variant");
        commit = args.getString("commit");
        uhd = "true".equals(args.getString("uhd"));
        codecs = "codecs".equals(args.getString("uhd"));
        start();
    }
    private void step(String name) {
        stage = name;
        trace.append(" ").append(name);
    }
    static void check(boolean value) { if (!value) throw new AssertionError(); }
    interface Condition { boolean ready() throws Exception; }
    void await(String name, int seconds, Condition condition) throws Exception {
        step(name);
        long end = uptimeMillis() + seconds * 1000L;
        do {
            if (condition.ready()) return;
            sleep(180);
        } while (uptimeMillis() < end);
        throw new AssertionError();
    }
    private AccessibilityNodeInfo match(AccessibilityNodeInfo n, String id) {
        if (n == null) return null;
        String tag = n.getViewIdResourceName();
        if (tag != null && (tag.equals(id) || tag.endsWith(":id/" + id))) return n;
        for (int i=0; i<n.getChildCount(); ++i) {
            AccessibilityNodeInfo result = match(n.getChild(i),id);
            if (result != null) return result;
        }
        return null;
    }
    private AccessibilityNodeInfo find(String id) { return match(ui.getRootInActiveWindow(),id); }
    private AccessibilityNodeInfo node(String id) throws Exception {
        AccessibilityNodeInfo[] result = {null};
        await(id,20,() -> (result[0] = find(id)) != null);
        return result[0];
    }
    private void click(String id) throws Exception {
        AccessibilityNodeInfo n = node(id);
        for (; n != null; n = n.getParent()) {
            if (n.performAction(ACTION_CLICK)) { sleep(360); return; }
        }
        throw new AssertionError();
    }
    private void focused(String id) throws Exception {
        await("focus-" + id,25,() -> {
            AccessibilityNodeInfo n = find(id);
            // Virtual Compose nodes may retain their pre-move accessibility state.
            return n != null && n.refresh() && n.isFocused();
        });
    }
    private void reportFocus() {
        // Never print arbitrary descriptions, tag values, URLs or the tree.
        for (String id : new String[]{"player-root-focus","transport-rewind","transport-toggle",
                "transport-forward","transport-audio","transport-subtitle","player-menu-popup","player-error"}) {
            AccessibilityNodeInfo n = find(id);
            if (n != null && n.refresh()) trace.append(" ").append(id).append(n.isFocused() ? "=focused" : "=present");
        }
    }
    private void event(long t, int action, int code, int count, boolean cancel) {
        KeyEvent event = new KeyEvent(t, uptimeMillis(), action, code, count, 0, -1, 0,
                cancel ? FLAG_CANCELED : 0, android.view.InputDevice.SOURCE_DPAD);
        runOnMainSync(() -> activity.dispatchKeyEvent(event));
    }
    private void press(int key) {
        long down = uptimeMillis();
        event(down,ACTION_DOWN,key,0,false);
        event(down,ACTION_UP,key,0,false);
        sleep(250);
    }
    private void hold(int code, int seconds, boolean cancel) throws Exception {
        step("hold" + seconds);
        long down = uptimeMillis();
        event(down,ACTION_DOWN,code,0,false);
        sleep(240);
        event(down,ACTION_DOWN,code,1,false);
        long until = uptimeMillis() + seconds * 1000L;
        int repeats = 1;
        while (uptimeMillis() < until) {
            sleep(165);
            event(down,ACTION_DOWN,code,++repeats,false);
        }
        event(down,ACTION_UP,code,0,cancel);
    }
    static byte[] read(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n=input.read(buf)) != -1) {
            out.write(buf,0,n);
            if (out.size()> 12*1024*1024) throw new IOException();
        }
        return out.toByteArray();
    }
    private byte[] asset(String name) throws Exception {
        try (InputStream in = getContext().getAssets().open(name)) { return read(in); }
    }
    private String seed() throws Exception {
        step("fixture");
        byte[] dex = asset("probe.jar");
        StringBuilder md5 = new StringBuilder();
        for (byte b : MessageDigest.getInstance("MD5").digest(dex)) md5.append(String.format(Locale.ROOT,"%02x",b));
        File dir = new File(getTargetContext().getCodeCacheDir(),"herrin-spider");
        check(dir.isDirectory() || dir.mkdir());
        File jar = new File(dir,md5 + ".jar");
        try (FileOutputStream out = new FileOutputStream(jar)) {
            check(jar.setReadOnly());
            out.write(dex);
        }
        scratch = getTargetContext().getCacheDir();
        if (codecs) {
            for (int i = 0; i < samples.length; i++) {
                try (FileOutputStream out = new FileOutputStream(new File(scratch, "codec" + i))) {
                    out.write(asset(samples[i]));
                }
            }
        } else if (uhd) {
            step("remote-3840x2160");
            check(new File(scratch,"probe-uhd").createNewFile());
        } else try (FileOutputStream out = new FileOutputStream(new File(scratch,"probe.mp4"))) {
            out.write(asset("probe.mp4"));
        }
        return "{\"spider\":\"https://controlled.invalid/probe.jar;md5;" + md5 +
            "\",\"sites\":[{\"key\":\"audit\",\"name\":\"HERRIN\",\"api\":\"csp_Probe\"}]}";
    }
    private HttpURLConnection request(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection)new URL(origin+path).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(4000);
        c.setReadTimeout(12000);
        return c;
    }
    private JSONObject post(String path, JSONObject body) throws Exception {
        HttpURLConnection c = request(path);
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Origin",origin);
            c.setRequestProperty("Content-Type","application/json; charset=utf-8");
            c.setRequestProperty("X-Herrin-Session",session);
            try (OutputStream out = c.getOutputStream()) { out.write(body.toString().getBytes("UTF-8")); }
            int status = c.getResponseCode();
            if (status < 200 || status >= 300) {
                step("http-" + status);
                throw new IOException();
            }
            try (InputStream in = c.getInputStream()) { return new JSONObject(new String(read(in),"UTF-8")); }
        } finally { c.disconnect(); }
    }
    private String qr() throws Exception {
        Rect area = new Rect();
        node("phone-config-qr").getBoundsInScreen(area);
        sleep(350);
        Bitmap shot = ui.takeScreenshot();
        Bitmap copy = shot.copy(Bitmap.Config.ARGB_8888,false);
        shot.recycle();
        int w = area.width(), h = area.height();
        int[] rgb = new int[w*h];
        copy.getPixels(rgb,0,w,area.left,area.top,w,h);
        copy.recycle();
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
            new RGBLuminanceSource(w,h,rgb)))).getText();
    }
    private void configure(int port) throws Exception {
        click("settings");
        click("phone-config-main");
        String raw = qr();
        step("pair");
        origin = raw.substring(0, raw.indexOf("/#"));
        JSONObject args = new JSONObject().put("pairing", raw.substring(raw.indexOf('#')+1));
        check(post("/pair",args).getBoolean("pending"));
        click("phone-config-approve");
        session = post("/pair",args).getString("session");
        step("import");
        JSONObject job = post("/sources",new JSONObject().put("url","http://127.0.0.1:"+port+"/box.json"));
        JSONObject status = new JSONObject().put("importId",job.getString("importId"));
        await("active",35,() -> post("/sources/status",status).getString("state").equals("ACTIVE"));
        sleep(650);
        sendKeyDownUpSync(KEYCODE_BACK);
        await("dismiss",8,() -> find("phone-config-dialog")==null && activity.hasWindowFocus());
        sendKeyDownUpSync(KEYCODE_BACK);
        node("browse-scroll");
        sleep(550);
    }
    private void play() throws Exception {
        click("details");
        node("film-detail-list");
        await("versions",25,() -> {
            if (find("episode-1") != null) return true;
            AccessibilityNodeInfo list = find("film-detail-list");
            if (list != null) list.performAction(ACTION_SCROLL_FORWARD);
            sleep(300);
            return false;
        });
        if (codecs) {
            playSamples();
            return;
        }
        click("episode-1");
        await("callback400",25,() -> new File(scratch,"probe-failure").exists());
        focused("episode-1");
        sendKeyDownUpSync(KEYCODE_DPAD_UP);
        await("line",8,() -> {
            AccessibilityNodeInfo card = find("episode-1");
            return card == null || !card.isFocused();
        });
        sendKeyDownUpSync(KEYCODE_DPAD_DOWN);
        focused("episode-1");
        sendKeyDownUpSync(KEYCODE_DPAD_RIGHT);
        focused("episode-2");
        sendKeyDownUpSync(KEYCODE_DPAD_CENTER);
        node("player-root-focus");
        String[] firstSession = {""};
        await("render",45,() -> !(firstSession[0] = videoSession()).isEmpty());
        // Two physical Back presses exit the current player. Play the exact
        // same focused card and require a decoded frame in a different session.
        sendKeyDownUpSync(KEYCODE_BACK);
        sleep(360);
        sendKeyDownUpSync(KEYCODE_BACK);
        focused("episode-2");
        step("same-version-replay");
        sendKeyDownUpSync(KEYCODE_DPAD_CENTER);
        node("player-root-focus");
        await("replay-render",45,() -> {
            String current = videoSession();
            return !current.isEmpty() && !current.equals(firstSession[0]);
        });
    }
    private void playSamples() throws Exception {
        for (int i=0; i<samples.length; i++) {
            String card = "episode-" + (i+1);
            step("matrix-" + (i+1));
            if (i==0) click(card);
            else {
                sendKeyDownUpSync(KEYCODE_DPAD_RIGHT);
                focused(card);
                sendKeyDownUpSync(KEYCODE_DPAD_CENTER);
            }
            node("player-root-focus");
            await("sample-frame",22,() -> {
                String id = videoSession();
                return !id.isEmpty() && codecSessions.add(id);
            });
            sleep(350);
            if (i+1 < samples.length) {
                sendKeyDownUpSync(KEYCODE_BACK);
                sleep(360);
                sendKeyDownUpSync(KEYCODE_BACK);
                focused(card);
            }
        }
    }
    private void checkSamples(String rows) throws Exception {
        // Check only fixed format labels and session IDs. Never emit metadata.
        Set<String> audio = new HashSet<>(), soft = new HashSet<>(), softAudio = new HashSet<>();
        Map<String,String> pictures = new HashMap<>(), sound = new HashMap<>();
        for (String row : rows.split("\n")) {
            if (row.trim().isEmpty()) continue;
            JSONObject event = new JSONObject(row);
            String id = event.optString("session");
            if (!codecSessions.contains(id)) continue;
            switch (event.getString("event")) {
                case "VIDEO_SOFTWARE_INITIALIZED": soft.add(id); break;
                case "AUDIO_SOFTWARE_INITIALIZED": softAudio.add(id); break;
                case "AUDIO_OUTPUT_MODE": audio.add(id); break;
                case "VIDEO_TRACK_FORMAT": pictures.put(id,event.getJSONObject("evidence").getString("mime")); break;
                case "AUDIO_TRACK_FORMAT": sound.put(id,event.getJSONObject("evidence").getString("mime")); break;
                case "PLAYBACK_TERMINAL": throw new AssertionError();
            }
        }
        Set<String> observed = new HashSet<>();
        for (String sessionId : codecSessions)
            observed.add(pictures.get(sessionId) + " " + sound.get(sessionId));
        trace.append(" samples=").append(codecSessions.size()).append(" audio=").append(audio.size())
            .append(" software=").append(soft.size()).append(" software-audio=").append(softAudio.size());
        check(codecSessions.size()==samples.length && audio.equals(codecSessions));
        for (String pair : new String[]{
            "video/avc audio/mp4a-latm", "video/hevc audio/vnd.dts", "video/av01 audio/eac3",
            "video/x-vnd.on2.vp8 audio/vorbis", "video/x-vnd.on2.vp9 audio/opus",
            "video/mpeg2 audio/ac3", "video/avc audio/flac", "video/avc audio/true-hd", "video/avc audio/mpeg"
        }) {
            step("expect-" + pair.replace(" ","+"));
            check(observed.contains(pair));
        }
        // An ordinary AVC High 10 stream is outside this TV image's AVC profiles.
        // This protects the optimized JNI path without modifying the APK's selector.
        step("software-renderer");
        check(!soft.isEmpty() && !softAudio.isEmpty());
    }
    private String videoSession() throws Exception {
        sleep(500);
        JSONArray events = post("/diagnostics/view", new JSONObject().put("query","FIRST_VIDEO_FRAME"))
            .getJSONArray("events");
        for (int i=0; i<events.length(); ++i) {
            JSONObject event = events.getJSONObject(i);
            if ("FIRST_VIDEO_FRAME".equals(event.optString("event"))) return event.optString("session");
        }
        return "";
    }
    private void inspect(String rows) throws Exception {
        int releases=0, cancels=0, first=0;
        boolean callback400 = false;
        Set<String> renderedSessions = new HashSet<>();
        boolean resumedFrame = false, pausedFrame = false;
        Map<Long,Integer> playback = new HashMap<>();
        long gaps=0, startBuffer=0, bufferChanges=0;
        for (String row : rows.split("\n")) {
            if (row.trim().isEmpty()) continue;
            JSONObject e = new JSONObject(row);
            String kind = e.optString("event");
            seen.add(kind);
            if ("FIRST_VIDEO_FRAME".equals(kind) && !e.optString("session").isEmpty())
                renderedSessions.add(e.getString("session"));
            if ("MEDIA_HTTP_CALLBACK".equals(kind) && e.getJSONObject("fields").getInt("STATUS")==400)
                callback400 = true;
            if (kind.equals("SEEK_FIRST_FRAME")) {
                first++;
                JSONObject frame = e.getJSONObject("fields");
                int ready = frame.getInt("PLAY_WHEN_READY");
                trace.append(" release-to-frame-ms=").append(frame.getLong("MS")).append(",ready=").append(ready);
                check(Objects.equals(playback.get(frame.getLong("GESTURE")),ready));
                if (ready==1) resumedFrame=true; else pausedFrame=true;
            }
            boolean cancel = kind.equals("SEEK_CANCEL");
            if (!cancel && !kind.equals("SEEK_RELEASE")) continue;
            JSONObject f = e.getJSONObject("fields");
            int initial = f.getInt("WAS_PLAYING");
            playback.put(f.getLong("GESTURE"),initial);
            trace.append(" initial=").append(initial);
            check(initial==(releases<2 ? 1 : 0));
            long duration = f.getLong("HELD_MS");
            long gap = f.getLong("MAX_GAP_MS");
            gaps = Math.max(gaps,gap);
            startBuffer += f.optInt("BUFFERING_START");
            bufferChanges += f.optInt("BUFFER_CHANGES");
            trace.append(" held=").append(duration).append(",gap=").append(gap)
                .append(",seek=").append(f.getInt("PREVIEW_SEEKS")).append('/').append(f.getInt("TOTAL_SEEKS"))
                .append(",ticks=").append(f.getLong("TICKS")).append(",rev=").append(f.getLong("REVERSALS"))
                .append(",target=").append(f.getLong("TARGET_MS"));
            check(f.getInt("PREVIEW_SEEKS")==0 && f.getInt("TOTAL_SEEKS")== (cancel ? 0 : 1));
            check(f.getLong("REVERSALS")==0 && f.getLong("TICKS")>duration/250 && gap<1000);
            if (cancel) cancels++;
            else {
                check(f.getLong("TARGET_MS") > 0);
                if (releases==0) check(duration>=19900);
                if (releases==1) check(duration>=4900);
                if (releases==2) check(duration>=9900);
                releases++;
            }
        }
        trace.append(" buffering=").append(startBuffer).append('/').append(bufferChanges)
            .append(" frames=").append(first);
        check(releases==3 && cancels==1 && first>0 && gaps>0 && pausedFrame && resumedFrame);
        check(startBuffer + bufferChanges > 0);
        step("verify-proxy");
        check(callback400);
        trace.append(" replay-sessions=").append(renderedSessions.size());
        check(renderedSessions.size() >= 2);
        for (String name : new String[]{"FIRST_VIDEO_FRAME","SUBTITLE_OUTPUT","SUBTITLE_OFFSET","PLAYBACK_ERROR",
            uhd ? "ADDRESS_BOUND_ACTIVE_PROXY_SUFFIX" : "ADDRESS_LISTENER_BOUND"}) {
            step("check-" + name);
            check(seen.contains(name));
        }
    }
    private void export() throws Exception {
        step("export");
        JSONObject args = new JSONObject().put("job",post("/diagnostics/export",new JSONObject()).getString("job"));
        await("zip",32,() -> {
            sleep(300);
            String phase = post("/diagnostics/export/status",args).getString("phase");
            check(!phase.equals("FAILED"));
            return phase.equals("READY");
        });
        String path = post("/diagnostics/export/ticket",args).getString("download");
        HttpURLConnection c = request(path);
        Map<String,String> entries = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(c.getInputStream())) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (Arrays.asList("device.json","manifest.json","playback.jsonl","subtitles.jsonl").contains(name))
                    entries.put(name,new String(read(zip),"UTF-8"));
            }
        } finally { c.disconnect(); }
        check(entries.size()==4);
        JSONObject device = new JSONObject(entries.get("device.json"));
        check(commit.equals(device.getString("sourceCommit")));
        check(variant.equals(device.getString("buildType")));
        check(device.getBoolean("debuggable") == variant.equals("debug"));
        if (codecs) {
            step("verify-codecs");
            checkSamples(entries.get("playback.jsonl"));
            return;
        }
        step("verify-seeks");
        inspect(entries.get("playback.jsonl") + "\n" + entries.get("subtitles.jsonl"));
    }
    private long visibleSeconds() {
        AccessibilityNodeInfo n = find("player-position-label");
        if (n == null || !n.refresh() || n.getText()==null) return -1;
        String[] parts = n.getText().toString().trim().split(":");
        if (parts.length<2 || parts.length>3) return -1;
        long value = 0;
        for (String part : parts) value = value*60+Long.parseLong(part);
        return value;
    }
    private void transport() throws Exception {
        step("subtitle");
        press(KEYCODE_MEDIA_PAUSE);
        click("transport-subtitle");
        node("player-menu-popup");
        if (find("subtitle-offset")==null) {
            // Only the synthetic VTT is supplied in this fixture.
            String track = null;
            for (int i=0; i<8; i++) if (find("player-track-"+i+"-0")!=null) track="player-track-"+i+"-0";
            check(track!=null);
            click(track);
            sleep(750);
            click("transport-subtitle");
        }
        click("subtitle-step-100");
        check(String.valueOf(node("subtitle-offset").getText()).contains("+0.1"));
        click("subtitle-default");
        sendKeyDownUpSync(KEYCODE_BACK);
        sleep(800);
        press(KEYCODE_MEDIA_PLAY);
        sleep(1000);
        check(new File(scratch,"probe-slow").createNewFile());
        hold(KEYCODE_MEDIA_FAST_FORWARD,20,false);
        await("range",6,() -> new File(scratch,"probe-range").exists());
        hold(KEYCODE_MEDIA_REWIND,5,false);
        sleep(uhd ? 12000 : 6000);
        press(KEYCODE_MEDIA_PAUSE);
        // Compose accessibility ACTION_FOCUS is not the TV D-pad entry contract.
        // Enter the controls via the real remote, then traverse the permanent row.
        // Keep the actual focus assertion: never use an accessibility click to
        // stand in for the held centre key or bypass a focus regression.
        step("remote-controls-entry");
        sendKeyDownUpSync(KEYCODE_DPAD_UP);
        focused("player-root-focus");
        sendKeyDownUpSync(KEYCODE_DPAD_DOWN);
        focused("transport-toggle");
        waitForIdleSync();
        sendKeyDownUpSync(KEYCODE_DPAD_RIGHT);
        focused("transport-forward");
        hold(KEYCODE_DPAD_CENTER,10,false);
        // The paused seek needs a rendered frame of its own before starting
        // the separate cancellation case. The first two holds stay back to back.
        sleep(uhd ? 12000 : 4500);
        hold(KEYCODE_MEDIA_REWIND,2,true);
        sleep(5000);
        // Verify actual media time and the player state recorded on rendered
        // frames. A Compose accessibility wrapper may not carry the button text.
        node("transport-toggle");
        node("player-position-label");
        step("paused-clock");
        long position = visibleSeconds();
        check(position>0);
        for (int i=0;i<4;i++) {
            sleep(500);
            check(visibleSeconds()==position);
        }
        press(KEYCODE_MEDIA_PLAY);
        await("resumed-clock",4,() -> visibleSeconds()>position);
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        NanoHTTPD server = null;
        int code = Activity.RESULT_CANCELED;
        try {
            boolean debug = (getTargetContext().getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE)!=0;
            check(debug==variant.equals("debug"));
            if (uhd) {
                android.media.MediaFormat format = android.media.MediaFormat.createVideoFormat("video/avc",3840,2160);
                android.media.MediaCodecList codecs = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
                if (codecs.findDecoderForFormat(format)==null) {
                    result.putString("audit","UNSUPPORTED-4K-" + variant);
                    return;
                }
            }
            ui = getUiAutomation();
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            ui.setServiceInfo(info);
            String config = seed();
            server = new NanoHTTPD("127.0.0.1",0) {
                @Override public Response serve(IHTTPSession s) {
                    if ("/box.json".equals(s.getUri())) return newFixedLengthResponse(Response.Status.OK,"application/json",config);
                    return newFixedLengthResponse(Response.Status.NOT_FOUND,"text/plain","");
                }
            };
            server.start(5000,true);
            activity = startActivitySync(new Intent(Intent.ACTION_MAIN).setClassName("tv.herrin.app","tv.herrin.app.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            await("home",25,() -> find("settings")!=null && find("splash-curtain")==null);
            sleep(700);
            configure(server.getListeningPort());
            play();
            if (codecs) {
                export();
                code = Activity.RESULT_OK;
                result.putString("audit","PASS-codecs-" + variant);
                return;
            }
            try {
                transport();
            } catch (Throwable transportFailure) {
                String original = stage;
                try { reportFocus(); export(); }
                catch (Throwable secondary) { trace.append(" partial-audit=").append(stage); }
                stage = original;
                throw transportFailure;
            }
            export();
            code = Activity.RESULT_OK;
            result.putString("audit", (uhd ? "PASS-4K-" : "PASS-") + variant);
        } catch (Throwable error) {
            result.putString("audit","FAIL-" + variant + "-" + stage + "-" + error.getClass().getSimpleName());
        } finally {
            result.putString("steps",trace.toString());
            if (server!=null) server.stop();
            finish(code,result);
        }
    }
}
