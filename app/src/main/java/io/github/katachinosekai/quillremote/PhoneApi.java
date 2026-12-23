package io.github.katachinosekai.quillremote;

import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import org.json.JSONException;
import org.json.JSONObject;

final class PhoneApi {
    static final int MAX_BYTES = 4 << 20;

    static final class Reply {
        final int code;
        final JSONObject body;
        final boolean replay;

        Reply(int code, JSONObject body, boolean replay) {
            this.code = code;
            this.body = body;
            this.replay = replay;
        }

        boolean ok() {
            return code >= 200 && code < 300 && body != null;
        }

        String detail() {
            JSONObject e = body == null ? null : body.optJSONObject("error");
            return e == null ? "" : e.optString("message");
        }

        String error() {
            JSONObject e = body == null ? null : body.optJSONObject("error");
            return e == null ? (code == 0 ? "unreachable" : "http_" + code) : e.optString("code");
        }
    }

    final SharedPreferences prefs;
    final SecureRandom random = new SecureRandom();
    /**
     * Quill Desktop's paired-device unlock token (POST /phone/unlock), memory only; sent as X-Quill-Unlock. Bound to
     * the certificate fingerprint of the Quill Desktop that issued it, so after a re-pair it is never sent to another
     * host (security review f436bdd); pairing and unpairing also drop it.
     */
    static final class Unlock {
        final String token;
        final String fp;

        Unlock(String token, String fp) {
            this.token = token;
            this.fp = fp;
        }
    }

    static volatile Unlock unlock;

    static void unlocked(String token, String fp) {
        unlock = token == null || token.isEmpty() || fp == null || fp.isEmpty() ? null : new Unlock(token, fp);
    }

    static void dropUnlock() {
        unlock = null;
    }

    static boolean isUnlocked() {
        return unlock != null;
    }

    /** The unlock token for the Quill Desktop with this certificate fingerprint, or null. */
    static String unlockToken(String fp) {
        Unlock u = unlock;
        return u != null && fp != null && !fp.isEmpty() && u.fp.equals(fp) ? u.token : null;
    }

    PhoneApi(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    boolean paired2() {
        return prefs.getInt("pair.v", 0) >= 2 && !prefs.getString("pair.key", "").isEmpty();
    }

    boolean available() {
        return !prefs.getBoolean("phone.unsupported", false) && prefs.getInt("pair.v", 0) >= 2 && !prefs.getString("pair.key", "").isEmpty()
                && !prefs.getString("pair.fp", "").isEmpty() && prefs.getInt("pair.port", -1) > 0;
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (IOException e) {
            return s;
        }
    }

    String newKey() {
        byte[] b = new byte[18];
        random.nextBytes(b);
        return android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
    }

    List<String> hosts() {
        return Net.hosts(prefs);
    }

    static boolean ipLiteral(String h) {
        return h.matches("[0-9.]+") || (h.contains(":") && h.matches("[\\[\\]0-9a-fA-F:.%]+"));
    }

    Reply get(String path, int readTimeoutMs) {
        return call("GET", path, null, null, readTimeoutMs);
    }

    Reply post(String path, JSONObject body) {
        String key = newKey();
        Reply r = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            r = call("POST", path, body, key, 15000);
            boolean retry = r.code == 0 || r.code == 503 || r.code == 429
                    || (r.code == 409 && "in_progress".equals(r.error()));
            if (!retry) {
                return r;
            }
            long wait = r.code == 429 ? retryAfterMs(r.body == null ? 1 : r.body.optInt("retryAfter", 1)) : 600L * (attempt + 1);
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return r;
            }
        }
        return r;
    }

    /** Longest wait for one 429 retry (security review f436bdd: Quill Desktop's Retry-After was taken as is). */
    static final int MAX_RETRY_AFTER_S = 10;

    /** A 429's Retry-After seconds as a wait: at least 1 s, at most MAX_RETRY_AFTER_S. */
    static long retryAfterMs(int seconds) {
        return 1000L * Math.max(1, Math.min(MAX_RETRY_AFTER_S, seconds));
    }

    Reply call(String method, String path, JSONObject body, String idem, int readTimeoutMs) {
        String key = prefs.getString("pair.key", "");
        String fp = prefs.getString("pair.fp", "");
        int port = prefs.getInt("pair.port", -1);
        if (key.isEmpty() || fp.isEmpty() || port <= 0) {
            return new Reply(0, null, false);
        }
        javax.net.ssl.SSLSocketFactory factory;
        try {
            factory = Net.factory(fp);
        } catch (IOException e) {
            return new Reply(0, null, false);
        }
        byte[] payload = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        for (String host : hosts()) {
            HttpsURLConnection conn = null;
            try {
                Net.log("api", method, path);
                conn = (HttpsURLConnection) new URL(Net.url(host, port, path)).openConnection();
                conn.setSSLSocketFactory(factory);
                conn.setHostnameVerifier(Net.ANY_HOST);
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(readTimeoutMs);
                conn.setRequestMethod(method);
                conn.setRequestProperty("X-Quill-Key", key);
                conn.setRequestProperty("Accept", "application/json");
                String unlock = unlockToken(fp);
                if (unlock != null) {
                    conn.setRequestProperty("X-Quill-Unlock", unlock);
                }
                if (idem != null) {
                    conn.setRequestProperty("Idempotency-Key", idem);
                }
                if (payload != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream o = conn.getOutputStream()) {
                        o.write(payload);
                    }
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String text = in == null ? "" : read(in);
                JSONObject json = null;
                if (!text.isEmpty()) {
                    try {
                        json = new JSONObject(text);
                    } catch (JSONException ignored) {
                    }
                }
                if (json != null && code == 429) {
                    String ra = conn.getHeaderField("Retry-After");
                    try {
                        json.put("retryAfter", ra == null ? 1 : Integer.parseInt(ra.trim()));
                    } catch (JSONException | NumberFormatException ignored) {
                    }
                }
                Net.answered(prefs, host);
                return new Reply(code, json, "true".equals(conn.getHeaderField("Idempotent-Replay")));
            } catch (IOException ignored) {
                // No disconnect() after a reply was read in full: the connection goes back to the pool for reuse.
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return new Reply(0, null, false);
    }

    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        try (InputStream s = in) {
            while ((n = s.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_BYTES) {
                    throw new IOException("reply too large");
                }
            }
        }
        return out.toString("UTF-8");
    }

    static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                o.put((String) kv[i], kv[i + 1]);
            }
        } catch (JSONException ignored) {
        }
        return o;
    }

    Reply unlock(String password) {
        return post("/phone/unlock", obj("password", password));
    }

    /** Home-network unlock (Quill Desktop b12fad1): register this phone's Keystore public key (std base64 SPKI DER). */
    Reply unlockKey(String publicKey) {
        return post("/phone/unlock/key", obj("publicKey", publicKey));
    }

    Reply unlockChallenge() {
        return post("/phone/unlock/challenge", new JSONObject());
    }

    Reply unlockSigned(String nonce, String sig) {
        return post("/phone/unlock", obj("nonce", nonce, "sig", sig));
    }

    Reply touch() {
        return post("/phone/unlock/touch", new JSONObject());
    }

    Reply hello(String name, String app) {
        return post("/phone/hello", obj("name", name, "app", app));
    }

    /** A file the session mentioned (Quill Desktop file endpoint); path as found in the text, without the :N hint. */
    Reply file(String id, String path) {
        return get("/phone/session/" + enc(id) + "/file?path=" + enc(path), 20000);
    }

    Reply sessions() {
        return get("/phone/sessions", 8000);
    }

    Reply folders() {
        return get("/phone/folders", 8000);
    }

    Reply items(String id, int epoch, long since) {
        return items(id, epoch, since, "");
    }

    /** have: streaming deltas (Delta.entry list, comma separated); only with epoch + since. */
    Reply items(String id, int epoch, long since, String have) {
        String q = epoch >= 0 ? "?epoch=" + epoch + "&since=" + since + (have.isEmpty() ? "" : "&delta=1&have=" + enc(have)) : "";
        return get("/phone/session/" + enc(id) + "/items" + q, 10000);
    }

    Reply older(String id, int before) {
        return get("/phone/session/" + enc(id) + "/items?before=" + before, 10000);
    }

    Reply stream(long cursor) {
        return get("/phone/stream?cursor=" + cursor + "&wait=25", 35000);
    }

    Reply send(String id, String text) {
        return post("/phone/session/" + enc(id) + "/send", obj("text", text));
    }

    Reply answer(String id, JSONObject body) {
        return post("/phone/session/" + enc(id) + "/answer", body);
    }

    static String sessionPath(String id, String action) {
        return "/phone/session/" + enc(id) + "/" + action;
    }

    Reply action(String id, String action, JSONObject body) {
        return post(sessionPath(id, action), body == null ? new JSONObject() : body);
    }

    Reply interrupt(String id) {
        return post("/phone/session/" + enc(id) + "/interrupt", new JSONObject());
    }

    Reply queue(String id, String op, int index, String text) {
        return post("/phone/session/" + enc(id) + "/queue/" + op, obj("index", index, "text", text));
    }

    /** Quill Desktop's session settings (POST /phone/settings): {"buildGate": bool} and/or {"coordinator": bool}. */
    Reply settings(JSONObject body) {
        return post("/phone/settings", body);
    }

    /** Quill Desktop's pending settings questions after its updates (0.1.25+): [{id, kind, title, text, choices, recommended}]. */
    Reply settingsQuestions() {
        return get("/phone/settings/questions", 8000);
    }

    /** choice = index into the question's choices; null for a Notice (no choice is sent). */
    Reply settingsAnswer(String id, Integer choice) {
        return post("/phone/settings/answer", choice == null ? obj("id", id) : obj("id", id, "choice", choice));
    }

    Reply resume() {
        return post("/phone/usage/resume", new JSONObject());
    }

    Reply newSession(String folder, String backend, String model, String mode, JSONObject start) {
        JSONObject b = obj("folder", folder, "backend", backend, "model", model, "mode", mode);
        if (start != null) {
            try {
                b.put("start", start);
            } catch (JSONException ignored) {
            }
        }
        return post("/phone/sessions/new", b);
    }

    Reply handoffs() {
        return get("/phone/handoffs", 8000);
    }

    Reply slug(String title) {
        return get("/phone/handoffs/slug?title=" + enc(title), 5000);
    }

    /** kmem (Quill Desktop's kmem window, phase 1: read-only). 503 kmem_unavailable, 409 kmem_busy, 401 locked. */
    Reply kmemOverview() {
        return get("/phone/kmem/overview", 20000);
    }

    /** all: also the claimed tasks; topic "" = every topic. */
    Reply kmemTasks(String topic, boolean all) {
        return get("/phone/kmem/tasks?" + (topic.isEmpty() ? "" : "topic=" + enc(topic) + "&") + "all=" + (all ? 1 : 0), 20000);
    }

    /** The kmem assistant's chat (phase 2): same paging as items(); epoch < 0 = the whole window. */
    Reply kmemAssistItems(int epoch, long since, String have) {
        String q = epoch >= 0 ? "?epoch=" + epoch + "&since=" + since + (have.isEmpty() ? "" : "&delta=1&have=" + enc(have)) : "";
        return get("/phone/kmem/assistant/items" + q, 10000);
    }

    /** op: send, answer, interrupt, queue/delete, queue/send-now, start, stop, restart, save, choose. 409 stale = not offered now. */
    Reply kmemAssist(String op, JSONObject body) {
        return post("/phone/kmem/assistant/" + op, body == null ? new JSONObject() : body);
    }

    /** Open a topic from the topic list: POST /phone/sessions/new {openTopic:{topic}}. Topic "quill" answers {operator, starting} and never a session. */
    Reply openTopic(String slug) {
        return post("/phone/sessions/new", new JSONObject(SessionLaunch.existingTopic(slug)));
    }

    Reply newTopic(String title, String folder, boolean supportsTopicChoices, String backend, String model, String mode) {
        return post("/phone/sessions/new",
                new JSONObject(SessionLaunch.newTopic(title, folder, supportsTopicChoices, backend, model, mode)));
    }

    /** The Quill operator (Quill Desktop 0.1.x+, hello.quillOperator): state, chat, changes and Undo. 503 quill_unavailable. */
    Reply quillState() {
        return get("/phone/quill", 10000);
    }

    Reply quillItems(int epoch, long since, String have) {
        String q = epoch >= 0 ? "?epoch=" + epoch + "&since=" + since + (have.isEmpty() ? "" : "&delta=1&have=" + enc(have)) : "";
        return get("/phone/quill/operator/items" + q, 10000);
    }

    /** op: send, answer, interrupt, queue/delete, queue/send-now, start, stop, restart. */
    Reply quillOp(String op, JSONObject body) {
        return post("/phone/quill/operator/" + op, body == null ? new JSONObject() : body);
    }

    Reply quillChanges() {
        return get("/phone/quill/settings/changes", 10000);
    }

    Reply quillUndo(int change) {
        try {
            return post("/phone/quill/settings/undo", new JSONObject(QuillOpModel.undoBody(change)));
        } catch (JSONException e) {
            return new Reply(0, null, false);
        }
    }

    /** Memory tab (phase 3, read-only): find is limited to one per second (429 + Retry-After). */
    Reply kmemFind(String q) {
        return get("/phone/kmem/find?q=" + enc(q), 20000);
    }

    Reply kmemGet(String topic) {
        return get("/phone/kmem/get?topic=" + enc(topic), 20000);
    }

    Reply kmemFact(String id) {
        return get("/phone/kmem/fact?id=" + enc(id), 20000);
    }

    Reply kmemTopics() {
        return get("/phone/kmem/topics", 20000);
    }

    /** kmem phase 4: task text, recycle bin, and the prepare/commit pairs (nothing is written before commit). */
    Reply kmemTask(String id) {
        return get("/phone/kmem/task/" + enc(id), 20000);
    }

    Reply kmemBin() {
        return get("/phone/kmem/bin", 20000);
    }

    /** kind "task" or "bin"; action done|release|restore. */
    Reply kmemPrepare(String kind, String id, String action, JSONObject body) {
        return post("/phone/kmem/" + kind + "/" + enc(id) + "/" + action + "/prepare", body == null ? new JSONObject() : body);
    }

    Reply kmemCommit(String kind, String id, String action, String confirm) {
        return post("/phone/kmem/" + kind + "/" + enc(id) + "/" + action + "/commit", obj("confirm", confirm));
    }
}
