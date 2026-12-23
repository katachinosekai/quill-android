package io.github.katachinosekai.quillremote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * The kmem assistant's chat on the phone (phase 2): ChatView.Actions that call /phone/kmem/assistant/* instead of the
 * session routes, and the items/queue/state the chat shows. Network on remote.work, results on the UI thread.
 */
final class KmemAssistant implements ChatView.Actions {
    final Remote remote;
    final ChatView chat;
    /** Called on the UI thread when the assistant state changed (header, card, countdown). */
    Runnable onModel;
    volatile KmemAssistModel model;
    boolean loaded;
    int epoch = -1;
    long rev;
    final TreeMap<Integer, JSONObject> items = new TreeMap<>();
    JSONArray queue = new JSONArray();
    final java.util.concurrent.atomic.AtomicBoolean fetching = new java.util.concurrent.atomic.AtomicBoolean();

    /** True for the Quill operator (same chat, other routes and summary key). */
    final boolean quill;
    final String key;

    KmemAssistant(Remote remote, ChatView chat) {
        this(remote, chat, false);
    }

    KmemAssistant(Remote remote, ChatView chat, boolean quill) {
        this.remote = remote;
        this.chat = chat;
        this.quill = quill;
        this.key = quill ? "operator" : "assistant";
        chat.actions = this;
        chat.hint = quill ? "Message the Quill operator" : "Message the kmem assistant";
        chat.syncHint();
    }

    PhoneApi.Reply itemsCall(int ep, long since, String have) {
        return quill ? remote.api.quillItems(ep, since, have) : remote.api.kmemAssistItems(ep, since, have);
    }

    PhoneApi.Reply opCall(String op, JSONObject body) {
        return quill ? remote.api.quillOp(op, body) : remote.api.kmemAssist(op, body);
    }

    static JSONObject actionBody(JSONObject body, KmemAssistModel shown) {
        JSONObject payload = body == null ? new JSONObject() : body;
        if (shown != null) {
            try {
                payload.put("operatorEpoch", shown.epoch);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        return payload;
    }

    /** Reload when the stream (or a tap) says the assistant changed; fresh = whole window. */
    void refresh(boolean fresh) {
        if (!fetching.compareAndSet(false, true)) {
            // A change that arrives during a fetch must not be dropped: the reply's last chunk can come right then and
            // nothing else would ever bring it (an empty bubble for good). Run once more when this fetch is done.
            again.set(true);
            if (fresh) {
                againFresh.set(true);
            }
            return;
        }
        remote.work.execute(() -> {
            boolean f = fresh;
            while (true) {
                again.set(false);
                try {
                    fetch(f);
                } catch (RuntimeException e) {
                    android.util.Log.w("QuillKmem", "items fetch failed", e);
                }
                f = againFresh.getAndSet(false);
                if (again.get()) {
                    continue;
                }
                fetching.set(false);
                // A request that came in between the check and the release goes on from here.
                if (!again.get() || !fetching.compareAndSet(false, true)) {
                    return;
                }
            }
        });
    }

    final java.util.concurrent.atomic.AtomicBoolean again = new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicBoolean againFresh = new java.util.concurrent.atomic.AtomicBoolean();

    /** The stream's {epoch, rev}: refetch only when they differ from what was loaded. */
    void streamChanged(long streamEpoch, long streamRev) {
        KmemAssistModel m = model;
        if (m == null || !loaded || m.itemsChanged(streamEpoch, streamRev)) {
            refresh(false);
        }
    }

    void fetch(boolean fresh) {
        int ep;
        long since;
        StringBuilder have = new StringBuilder();
        synchronized (this) {
            ep = fresh ? -1 : epoch;
            since = rev;
            int n = 0;
            for (JSONObject it : items.descendingMap().values()) {
                String k = it.optString("kind");
                String t = it.optString("text");
                if (n < Delta.MAX_HAVE && it.optBoolean("streaming") && ("assistant".equals(k) || "thinking".equals(k)) && !t.isEmpty()) {
                    have.append(have.length() == 0 ? "" : ",").append(Delta.entry(it.optInt("seq"), t));
                    n++;
                }
            }
        }
        PhoneApi.Reply r = itemsCall(ep, since, have.toString());
        if (r.code == 400 && have.length() > 0) {
            r = itemsCall(ep, since, "");
        }
        if (r.ok()) {
            apply(r.body, fresh);
        } else if (r.code == 401 && "locked".equals(r.error())) {
            remote.expired();
        }
    }

    synchronized void apply(JSONObject o, boolean fresh) {
        KmemAssistModel m = KmemAssistModel.parse(o, key, System.currentTimeMillis());
        int nextEpoch = o.optInt("epoch");
        boolean reset = fresh || epoch < 0 || o.optBoolean("reset") || nextEpoch != epoch;
        if (reset) {
            items.clear();
        }
        rev = KmemAssistModel.itemRevision(rev, o.optLong("rev"), reset);
        epoch = nextEpoch;
        JSONArray arr = o.optJSONArray("items");
        boolean broken = false;
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) {
                continue;
            }
            if (it.has("textFrom")) {
                JSONObject old = items.get(it.optInt("seq"));
                String all = old == null ? null : Delta.append(old.optString("text"), it.optInt("textFrom"), it.optString("text"), it.optInt("textLen", -1));
                if (all == null) {
                    broken = true;
                    continue;
                }
                try {
                    it.put("text", all);
                } catch (JSONException e) {
                    broken = true;
                    continue;
                }
                it.remove("textFrom");
                it.remove("textLen");
            }
            items.put(it.optInt("seq"), it);
        }
        if (broken && !fresh) {
            remote.work.execute(() -> fetch(true));
        }
        queue = o.optJSONArray("queue") == null ? new JSONArray() : o.optJSONArray("queue");
        loaded = true;
        healBlanks(m, fresh);
        List<ChatView.Item> list = new ArrayList<>();
        boolean busy = false;
        for (JSONObject it : items.values()) {
            list.add(ChatView.Item.from(it));
            busy |= it.optBoolean("streaming");
        }
        JSONArray q = queue;
        boolean b = busy;
        remote.postLatest(uiItems, () -> {
            boolean atEnd = chat.follow;
            chat.setItems(list);
            if (model != null && m != null && model.epoch != m.epoch) {
                chat.hiding.clear();
            }
            chat.setQueue(q);
            setModel(m, b);
            if (atEnd) {
                chat.stickToBottom();
            }
        });
    }

    long lastHeal;
    final java.util.Set<String> healed = new java.util.HashSet<>();

    /**
     * Blank self-heal, as in Remote.healBlanks: a reply that stays an empty bubble (the phone kept a half-arrived copy)
     * gets one fresh reload of the window, at most every 10 s and never from a fresh reload itself.
     */
    void healBlanks(KmemAssistModel m, boolean fresh) {
        if (fresh) {
            return;
        }
        List<String> found = blankKeys(itemList(), m != null && m.can("stop"), epoch, healed);
        long now = System.currentTimeMillis();
        if (!found.isEmpty() && now - lastHeal >= 10_000) {
            healed.addAll(found);
            lastHeal = now;
            remote.work.execute(() -> fetch(true));
        }
    }

    List<ChatView.Item> itemList() {
        List<ChatView.Item> l = new ArrayList<>();
        for (JSONObject it : items.values()) {
            l.add(ChatView.Item.from(it));
        }
        return l;
    }

    /** Keys ("epoch:seq") of the text items that are blank for good: no text and not streaming, or "streaming" while the assistant isn't running; each is reloaded once. */
    static List<String> blankKeys(List<ChatView.Item> all, boolean running, int epoch, java.util.Set<String> healed) {
        List<String> found = new ArrayList<>();
        for (ChatView.Item it : all) {
            if (("assistant".equals(it.kind) || "user".equals(it.kind)) && it.text.trim().isEmpty() && (!it.streaming || !running)) {
                String key = epoch + ":" + it.seq;
                if (!healed.contains(key)) {
                    found.add(key);
                }
            }
        }
        return found;
    }

    final java.util.concurrent.atomic.AtomicReference<Runnable> uiItems = new java.util.concurrent.atomic.AtomicReference<>();
    boolean busy;

    /** UI thread. */
    void setModel(KmemAssistModel m, boolean busyNow) {
        if (m != null) {
            model = m;
        }
        busy = busyNow;
        syncChat();
        Runnable r = onModel;
        if (r != null) {
            r.run();
        }
    }

    /** Input only when "send" is offered and control is on; one status line says why not. */
    void syncChat() {
        KmemAssistModel m = model;
        boolean control = remote.control;
        chat.setReadOnly(!control || m == null || !m.canSend());
        String line = !control ? "Read only (Quill Desktop → Settings → Sessions → Devices)"
                : m != null && !m.canSend() ? (quill ? "Quill operator: " : "kmem assistant: ") + KmemModels.stateText(m.state) + " (can't take messages now)" : "";
        chat.setBusy(busy, line);
    }

    /** Send an action for the conversation currently shown in the panel. */
    void write(String what, String op, JSONObject body, KmemAssistModel shown, Runnable onStale) {
        JSONObject payload = actionBody(body, shown);
        remote.work.execute(() -> {
            PhoneApi.Reply r = opCall(op, payload);
            if (r.ok()) {
                fetch(false);
                return;
            }
            if (r.code == 401 && "locked".equals(r.error())) {
                remote.expired();
                return;
            }
            String msg;
            if (KmemAssistModel.alreadyDone(r.code, r.error())) {
                msg = "The operator changed or this action was already handled.";
                if (onStale != null && "stale".equals(r.error())) {
                    remote.ui.post(onStale);
                }
                fetch(false);
            } else if (r.code == 403 && "control_off".equals(r.error())) {
                remote.control = false;
                msg = "Quill Desktop doesn't let paired devices control sessions. Turn on \"Let paired devices control sessions\" in Quill Desktop → Settings → Sessions → Devices.";
                remote.ui.post(this::syncChat);
            } else if ("unreachable".equals(r.error())) {
                msg = "Can't reach Quill Desktop; " + what + " not sent.";
            } else {
                msg = what + " failed: " + r.error();
            }
            String notice = msg;
            remote.ui.post(() -> remote.host.toast(notice));
        });
    }

    @Override
    public void send(String text) {
        write("message", "send", PhoneApi.obj("text", text), model, () -> {
            chat.box.getText().insert(0, chat.box.length() == 0 ? text : text + "\n");
            chat.saveDraft();
        });
    }

    @Override
    public void answer(String requestId, String action, JSONObject extra) {
        JSONObject body = Remote.answerBody(requestId, action, extra);
        if (body == null) {
            return;
        }
        write("answer", "answer", body, model, null);
    }

    @Override
    public void interrupt() {
        write("stop", "interrupt", null, model, null);
    }

    @Override
    public void queueOp(String op, int index, String text) {
        // Retarget a moved entry only while the fetched queue is from the rendered conversation.
        KmemAssistModel shown = model;
        remote.work.execute(() -> {
            int at = -1;
            synchronized (this) {
                if (shown != null && shown.epoch != epoch) {
                    remote.ui.post(() -> chat.queueDone(text));
                    return;
                }
                for (int i = 0; queue != null && i < queue.length(); i++) {
                    JSONObject e = queue.optJSONObject(i);
                    if (e != null && text.equals(e.optString("text"))) {
                        at = e.optInt("index", i);
                        break;
                    }
                }
            }
            if (at < 0) {
                remote.ui.post(() -> chat.queueDone(text));
                return;
            }
            PhoneApi.Reply r = opCall("queue/" + op, actionBody(PhoneApi.obj("index", at, "text", text), shown));
            if (r.ok()) {
                remote.ui.post(() -> chat.queueDone(text));
                fetch(false);
            } else {
                remote.ui.post(() -> {
                    chat.queueFailed(text);
                    remote.host.toast(("delete".equals(op) ? "Couldn't remove" : "Couldn't send") + " the queued message (" + r.error() + "); it's back in the list.");
                });
                fetch(false);
            }
        });
    }

    @Override
    public void resume() {
    }

    @Override
    public void typing() {
        remote.touch();
    }

    /** Start, stop, restart or save, when offered by the displayed panel. */
    void lifecycle(String op, KmemAssistModel shown) {
        write(op, op, null, shown, null);
    }

    /** Answer the save-timeout question; a stale 409 just refreshes and the card goes away. */
    void choose(int choice, KmemAssistModel shown) {
        write("choice", "choose", PhoneApi.obj("choice", choice), shown, null);
    }
}
