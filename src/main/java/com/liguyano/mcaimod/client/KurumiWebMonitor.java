package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** LAN-accessible dashboard; game actions are dispatched onto the Minecraft client thread. */
public final class KurumiWebMonitor {
    private static final Map<KurumiTaskPlanner.Statement, Integer> LINES = new IdentityHashMap<>();
    private static final Map<KurumiTaskPlanner.Program, String> SOURCES = new IdentityHashMap<>();
    private static final Deque<Task> HISTORY = new ArrayDeque<>();
    private static final KurumiRecentLog RECENT_LOG = new KurumiRecentLog(200);
    private static final int HISTORY_LIMIT = 30;
    private static Task current;
    private static Task pending;
    private static String nextRequirement = "";
    private static long nextId = 1;
    private static HttpServer server;
    private static long speechId;
    private static final Deque<String> SPEECH = new ArrayDeque<>();
    private record AudioData(byte[] bytes, String mimeType) {}
    private static final java.util.Map<Long, AudioData> AUDIO = new java.util.LinkedHashMap<>();
    /** Only Kurumi-authored speech enters the Web audio feed. */
    public static synchronized void publishAudio(String spoken, byte[] audio, String mimeType) {
        if (spoken == null || spoken.isBlank() || audio == null || audio.length == 0 || audio.length > 8_000_000
                || !java.util.Set.of("audio/wav", "audio/mpeg").contains(mimeType)) return;
        long id = ++speechId;
        AUDIO.put(id, new AudioData(audio, mimeType));
        JsonObject event = new JsonObject();
        event.addProperty("id", id);
        event.addProperty("text", spoken.substring(0, Math.min(200, spoken.length())));
        event.addProperty("audio", "/api/audio/" + id);
        SPEECH.addLast(event.toString());
        while (SPEECH.size() > 20) SPEECH.removeFirst();
        while (AUDIO.size() > 20) AUDIO.remove(AUDIO.keySet().iterator().next());
    }
    /** Publish synthesis errors too, so the Web player never waits indefinitely after a failed request. */
    public static synchronized void publishVoiceError(String spoken, String reason) {
        JsonObject event = new JsonObject();
        event.addProperty("id", ++speechId);
        event.addProperty("text", spoken == null ? "" : spoken.substring(0, Math.min(200, spoken.length())));
        event.addProperty("error", reason == null ? "语音合成失败" : reason.substring(0, Math.min(500, reason.length())));
        SPEECH.addLast(event.toString());
        while (SPEECH.size() > 20) SPEECH.removeFirst();
    }
    private static synchronized String speechEvents(long after) {
        JsonObject result = new JsonObject();
        result.addProperty("latest", speechId);
        JsonArray entries = new JsonArray();
        for (String encoded : SPEECH) {
            JsonObject item = JsonParser.parseString(encoded).getAsJsonObject();
            if (item.get("id").getAsLong() > after) entries.add(item);
        }
        result.add("events", entries);
        return result.toString();
    }
    private static JsonObject skillJson(KurumiSkillMemory.Skill skill) {
        JsonObject item = new JsonObject();
        item.addProperty("name", skill.name());
        item.addProperty("group", skill.group());
        item.addProperty("title", skill.title());
        item.addProperty("description", skill.description());
        item.addProperty("code", skill.code());
        item.addProperty("version", skill.version());
        JsonArray triggers = new JsonArray();
        for (String trigger : skill.triggers()) triggers.add(trigger);
        item.add("triggers", triggers);
        JsonArray shortcuts = new JsonArray();
        for (KurumiSkillMemory.Shortcut shortcut : KurumiSkillMemory.configured().shortcuts(skill.group(), skill.name())) {
            JsonObject preset = new JsonObject();
            preset.addProperty("phrase", shortcut.phrase());
            preset.addProperty("args", shortcut.args());
            shortcuts.add(preset);
        }
        item.add("shortcuts", shortcuts);
        return item;
    }

    private static void handleSkills(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if (!"GET".equals(method) && !"POST".equals(method)) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        KurumiSkillMemory store = KurumiSkillMemory.configured();
        if ("GET".equals(method)) {
            JsonObject result = new JsonObject();
            JsonArray skills = new JsonArray();
            for (KurumiSkillMemory.Skill skill : store.all()) skills.add(skillJson(skill));
            result.add("skills", skills);
            reply(exchange, 200, result);
            return;
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (!"1".equals(exchange.getRequestHeaders().getFirst("X-Kurumi-Web"))
                || contentType == null || !contentType.startsWith("application/json")) {
            JsonObject error = new JsonObject();
            error.addProperty("error", "请通过 Kurumi Web 面板提交 JSON 请求");
            reply(exchange, 400, error);
            return;
        }
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(16385);
            if (bytes.length > 16384) {
                JsonObject error = new JsonObject();
                error.addProperty("error", "请求内容过长");
                reply(exchange, 413, error);
                return;
            }
            JsonObject payload = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            String action = payload.has("action") ? payload.get("action").getAsString() : "save";
            if ("delete".equals(action)) {
                String name = payload.get("name").getAsString();
                String group = payload.has("group") ? payload.get("group").getAsString() : "skills";
                boolean deleted = store.delete(group, name);
                JsonObject result = new JsonObject();
                result.addProperty("accepted", deleted);
                if (!deleted) result.addProperty("error", "技能不存在或删除失败");
                reply(exchange, deleted ? 200 : 404, result);
                return;
            }
            if ("add_shortcut".equals(action) || "remove_shortcut".equals(action)) {
                String group = payload.has("group") ? payload.get("group").getAsString() : "skills";
                String name = payload.get("name").getAsString();
                String phrase = payload.get("phrase").getAsString();
                boolean accepted = "add_shortcut".equals(action)
                        ? store.addShortcut(group, name, phrase, payload.get("args").getAsString())
                        : store.removeShortcut(group, name, phrase);
                JsonObject result = new JsonObject();
                result.addProperty("accepted", accepted);
                if (!accepted) result.addProperty("error", "快捷触发无效：检查技能是否已保存、参数个数/格式及触发词是否冲突");
                reply(exchange, accepted ? 200 : 400, result);
                return;
            }
            String name = payload.get("name").getAsString();
            String group = payload.has("group") ? payload.get("group").getAsString() : "skills";
            String title = payload.get("title").getAsString();
            String description = payload.get("description").getAsString();
            String code = payload.get("code").getAsString();
            JsonArray triggerArray = payload.has("triggers") && payload.get("triggers").isJsonArray()
                    ? payload.getAsJsonArray("triggers") : new JsonArray();
            List<String> triggers = new java.util.ArrayList<>();
            for (var trigger : triggerArray) triggers.add(trigger.getAsString());
            // Editing a saved skill must not discard existing shortcut configuration.
            if (!payload.has("triggers"))
                store.read(group, name).ifPresent(existing -> triggers.addAll(existing.triggers()));
            KurumiSkillMemory.Skill candidate = new KurumiSkillMemory.Skill(
                    name, title, description, List.copyOf(triggers), code, 1, group);
            boolean saved = store.saveApproved(candidate);
            JsonObject result = new JsonObject();
            result.addProperty("accepted", saved);
            if (!saved) result.addProperty("error",
                    "技能校验失败、触发词冲突或技能数量已达上限；请检查函数定义、名称和触发词");
            else result.add("skill", skillJson(store.read(group, name).orElse(candidate)));
            reply(exchange, saved ? 200 : 400, result);
        } catch (RuntimeException ex) {
            JsonObject error = new JsonObject();
            error.addProperty("error", "请求 JSON 格式错误或字段缺失");
            reply(exchange, 400, error);
        }
    }

    private static final class Task {
        final long id = nextId++;
        final String requirement;
        String script;
        final String startedAt = java.time.LocalDateTime.now().toString();
        final Deque<String> events = new ArrayDeque<>();
        String state = "执行中", operation = "";
        String endedAt = "";
        int line, actions, iteration;
        boolean result;
        Task(String requirement, String script) {
            this.requirement = requirement;
            this.script = script;
        }
        JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("requirement", requirement);
            o.addProperty("script", script);
            o.addProperty("state", state);
            o.addProperty("operation", operation);
            o.addProperty("startedAt", startedAt);
            o.addProperty("endedAt", endedAt);
            o.addProperty("line", line);
            o.addProperty("actions", actions);
            o.addProperty("iteration", iteration);
            o.addProperty("lastResultSuccess", result);
            JsonArray logs = new JsonArray();
            for (String entry : events) logs.add(entry);
            o.add("events", logs);
            return o;
        }
    }

    public static synchronized void registerLine(KurumiTaskPlanner.Statement stmt, int number) {
        LINES.put(stmt, number);
    }
    public static synchronized void register(KurumiTaskPlanner.Program program, String source) {
        SOURCES.put(program, source);
        if (SOURCES.size() > 32) SOURCES.clear();
        if (LINES.size() > 512) LINES.clear();
    }
    /** Set only after the model returns a valid program, before executor.start(). */
    public static synchronized void requirement(String message) {
        nextRequirement = message == null ? "" : message.strip();
    }
    /** Begin tracking as soon as a chat request is accepted, including model failures. */
    public static synchronized void requestReceived(String message) {
        if (pending != null) finishPending("已中断");
        pending = new Task(message == null || message.isBlank() ? "未记录原始需求" : message.strip(), "");
        pending.state = "生成中";
        addEvent(pending, "收到需求，正在请求 AI 生成脚本");
    }
    /** Record a successfully dispatched non-script action, including long-task launches. */
    public static synchronized void requestDispatched(String operation) {
        if (pending == null) return;
        pending.operation = operation;
        addEvent(pending, "动作请求已接受：" + operation + "；运行结果仍待游戏确认");
        finishPending("已提交执行");
    }
    /** Archive a normal Java chat response without a running script. */
    public static synchronized void requestAnswered(String detail) {
        if (pending == null) return;
        addEvent(pending, "Java Agent 已完成：" + (detail == null ? "已回复" : detail));
        finishPending("已完成");
    }
    public static synchronized void requestFailed(String reason) {
        if (pending == null) return;
        addEvent(pending, "请求失败：" + reason);
        finishPending("生成失败");
    }
    private static void finishPending(String status) {
        if (pending == null) return;
        pending.state = status;
        pending.endedAt = java.time.LocalDateTime.now().toString();
        HISTORY.addFirst(pending);
        while (HISTORY.size() > HISTORY_LIMIT) HISTORY.removeLast();
        pending = null;
    }
    public static synchronized void begin(KurumiTaskPlanner.Program program) {
        if (current != null) archive("已中断");
        String source = SOURCES.remove(program);
        if (pending != null) {
            current = pending;
            pending = null;
            current.script = source == null ? "(结构化任务，无原始脚本)" : source;
        } else {
            current = new Task(nextRequirement.isBlank() ? "未记录原始需求" : nextRequirement,
                    source == null ? "(结构化任务，无原始脚本)" : source);
        }
        current.state = "执行中";
        nextRequirement = "";
        log("任务启动");
    }
    private static void archive(String status) {
        if (current == null) return;
        current.state = status;
        current.endedAt = java.time.LocalDateTime.now().toString();
        HISTORY.addFirst(current);
        while (HISTORY.size() > HISTORY_LIMIT) HISTORY.removeLast();
        current = null;
    }
    public static synchronized void step(KurumiTaskPlanner.Statement stmt, int actionCount, int loop, boolean success) {
        if (current == null) return;
        current.line = LINES.getOrDefault(stmt, 0);
        current.operation = stmt.op();
        current.actions = actionCount;
        current.iteration = loop;
        current.result = success;
    }
    public static synchronized void state(String value) {
        log(value);
        if (current == null) {
            if (pending != null && !"执行中".equals(value)) {
                addEvent(pending, "任务结束：" + value);
                finishPending(value);
            }
            return;
        }
        current.state = value;
        if (!"执行中".equals(value)) archive(value);
    }
    private static void addEvent(Task task, String value) {
        if (task == null) return;
        task.events.addLast(java.time.LocalTime.now().withNano(0) + "  " + value);
        while (task.events.size() > 100) task.events.removeFirst();
    }
    public static synchronized void log(String value) {
        RECENT_LOG.add(value);
        addEvent(pending != null ? pending : current, value);
    }
    private static synchronized JsonObject logSnapshot() {
        JsonObject o = new JsonObject();
        o.add("current", current == null ? com.google.gson.JsonNull.INSTANCE : current.json());
        o.add("pending", pending == null ? com.google.gson.JsonNull.INSTANCE : pending.json());
        JsonArray history = new JsonArray();
        for (Task task : HISTORY) history.add(task.json());
        o.add("history", history);
        JsonArray recentLog = new JsonArray();
        for (String line : RECENT_LOG.entries()) recentLog.add(line);
        o.add("recentLog", recentLog);
        return o;
    }
    private static String snapshot() {
        // Never acquire the WebActions lock while holding the monitor lock.
        JsonObject o = logSnapshot();
        o.add("controls", KurumiWebActions.status());
        return o.toString();
    }
    private static void reply(HttpExchange exchange, int code, JsonObject payload) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
    private static void handlePost(HttpExchange exchange, boolean preview) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        // The page may be opened through any LAN IP or host name. Do not restrict
        // Host/Origin/Sec-Fetch-Site to localhost, but keep the explicit page header
        // so unrelated sites cannot send browser requests to run game actions.
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String gate = exchange.getRequestHeaders().getFirst("X-Kurumi-Web");
        if (!"1".equals(gate)
                || contentType == null || !contentType.startsWith("application/json")) {
            JsonObject denied = new JsonObject();
            denied.addProperty("error", "请通过 Kurumi Web 面板提交 JSON 请求");
            reply(exchange, 400, denied);
            return;
        }
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(16385);
            if (bytes.length > 16384) {
                JsonObject tooLarge = new JsonObject();
                tooLarge.addProperty("error", "请求内容过长");
                reply(exchange, 413, tooLarge);
                return;
            }
            JsonObject payload = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            String value = payload.get(preview ? "requirement" : "script").getAsString();
            String engine = preview ? "legacy" : payload.has("engine") ? payload.get("engine").getAsString() : "legacy";
            String error = preview ? KurumiWebActions.submitGenerate(value)
                    : KurumiWebActions.submitRun(value, engine);
            JsonObject result = new JsonObject();
            result.addProperty("accepted", error == null);
            if (error != null) result.addProperty("error", error);
            reply(exchange, error == null ? 202 : 400, result);
        } catch (RuntimeException error) {
            JsonObject response = new JsonObject();
            response.addProperty("error", "请求 JSON 格式错误");
            reply(exchange, 400, response);
        }
    }
    public static synchronized void install() {
        if (server != null) return;
        try {
            server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8765), 0);
            server.createContext("/api/audio/", exchange -> {
                if (!"GET".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
                String idString = exchange.getRequestURI().getPath().substring("/api/audio/".length());
                long id;
                try { id = Long.parseLong(idString); }
                catch (NumberFormatException e) { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
                AudioData audio;
                synchronized (KurumiWebMonitor.class) { audio = AUDIO.get(id); }
                if (audio == null) { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
                exchange.getResponseHeaders().set("Content-Type", audio.mimeType());
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, audio.bytes().length);
                try (var out = exchange.getResponseBody()) { out.write(audio.bytes()); }
            });
            server.createContext("/api/speech", exchange -> {
                if (!"GET".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
                long after = 0;
                String query = exchange.getRequestURI().getRawQuery();
                if (query != null && query.matches("after=[0-9]{1,18}")) {
                    try { after = Long.parseLong(query.substring(6)); } catch (NumberFormatException ignored) {}
                }
                byte[] bytes = speechEvents(after).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.createContext("/api/voice/test", exchange -> {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1); exchange.close(); return;
                }
                if (!"1".equals(exchange.getRequestHeaders().getFirst("X-Kurumi-Web"))
                        || !"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                    JsonObject error = new JsonObject(); error.addProperty("error", "请通过 Kurumi 语音测试页面提交");
                    reply(exchange, 400, error); return;
                }
                byte[] input = exchange.getRequestBody().readNBytes(2049);
                if (input.length > 2048) {
                    JsonObject error = new JsonObject(); error.addProperty("error", "请求过长");
                    reply(exchange, 413, error); return;
                }
                try {
                    JsonObject payload = JsonParser.parseString(new String(input, StandardCharsets.UTF_8)).getAsJsonObject();
                    KurumiVoiceManager.preview(payload.get("text").getAsString(),
                            payload.has("emotion") ? payload.get("emotion").getAsString() : "normal");
                    JsonObject result = new JsonObject(); result.addProperty("accepted", true);
                    reply(exchange, 202, result);
                } catch (RuntimeException ex) {
                    JsonObject error = new JsonObject(); error.addProperty("error", "语音文本无效：" + ex.getMessage());
                    reply(exchange, 400, error);
                }
            });
            server.createContext("/voice", exchange -> {
                if (!"GET".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
                byte[] bytes = VOICE_PAGE.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.createContext("/api/skills", KurumiWebMonitor::handleSkills);
            server.createContext("/api/generate", exchange -> handlePost(exchange, true));
            server.createContext("/api/run", exchange -> handlePost(exchange, false));
            server.createContext("/api/status", exchange -> {
                if (!"GET".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
                        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                byte[] bytes = snapshot().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.createContext("/", exchange -> {
                if (!"GET".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); exchange.close(); return; }
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                byte[] bytes = PAGE.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.setExecutor(Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "Kurumi-Web-Monitor");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        } catch (Exception e) {
            server = null;
            System.err.println("Kurumi web monitor failed: " + e.getMessage());
        }
    }
    private static final String VOICE_PAGE = """
        <!doctype html><html lang="ja"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Kurumi Voice</title><style>
        body{font:16px system-ui,sans-serif;background:#121624;color:#f0eaff;max-width:650px;margin:40px auto;padding:20px}
        button,input,textarea,select{font:inherit;margin:7px;padding:9px;border-radius:8px}button{cursor:pointer}
        section{padding:20px;background:#20263b;border-radius:18px}#last{white-space:pre-wrap;min-height:60px}
        textarea{display:block;width:95%;background:#121624;color:#fff;border:1px solid #64748b}
        </style></head><body><h1>くるみ ♡ Voice Player</h1><section>
        <p>くるみの音声をこの端末で再生します。再生開始を押してくださいね♪</p>
        <button id="start">▶ 再生開始</button><button id="stop">■ 停止</button>
        <label>音量 <input id="volume" type="range" min="0" max="1" step="0.05" value="0.8"></label>
        <h3>语音试听</h3>
        <textarea id="previewText" maxlength="200" rows="3">こんにちは、ご主人様！私はくるみです。</textarea>
        <label>情绪 <select id="emotion">
          <option value="normal">普通</option><option value="happy">开心</option>
          <option value="fear">害怕</option><option value="affection">撒娇</option>
          <option value="shy">害羞</option><option value="sad">难过</option>
        </select></label>
        <button id="preview">生成并试听</button><span id="previewStatus"></span>
        <p id="status">停止中</p><h3>最後のメッセージ</h3><div id="last">まだありません</div>
        </section><script>
        const player=new Audio(),pending=[];let active=false,last=0,initialized=false,playing=false;
        player.onended=()=>{playing=false;playNext();};
        player.onerror=()=>{playing=false;playNext();};
        function playNext(){
          if(!active||playing||!pending.length)return;
          playing=true;player.src=pending.shift();player.volume=Number(document.getElementById('volume').value);
          player.play().catch(()=>{playing=false;document.getElementById('status').textContent='再生を許可してください';});
        }
        document.getElementById('volume').oninput=e=>{player.volume=Number(e.target.value);};
        document.getElementById('start').onclick=()=>{
          active=true;document.getElementById('status').textContent='再生中';playNext();
        };
        document.getElementById('stop').onclick=()=>{
          active=false;pending.length=0;player.pause();player.removeAttribute('src');playing=false;
          document.getElementById('status').textContent='停止中';
        };
        document.getElementById('preview').onclick=async()=>{
          const btn=document.getElementById('preview');
          const status=document.getElementById('previewStatus');
          btn.disabled=true;status.textContent='正在提交…';
          active=true;document.getElementById('status').textContent='再生中';
          try{
            const res=await fetch('/api/voice/test',{method:'POST',headers:{'Content-Type':'application/json','X-Kurumi-Web':'1'},
              body:JSON.stringify({text:document.getElementById('previewText').value,
                emotion:document.getElementById('emotion').value})});
            const body=await res.json();
            if(!res.ok)throw Error(body.error||res.status);
            status.textContent='已提交，等待合成…';
          }catch(err){status.textContent='提交失败：'+err.message;}
          finally{btn.disabled=false;}
        };
        async function poll(){
          try{
            const r=await fetch('/api/speech?after='+last,{cache:'no-store'});
            if(!r.ok)throw Error(r.status);const data=await r.json();
            if(!initialized){initialized=true;last=data.latest||0;return;}
            for(const e of data.events||[]){if(e.id<=last)continue;
              last=e.id;document.getElementById('last').textContent=e.text;
              document.getElementById('previewStatus').textContent=e.error?'生成失败：'+e.error:'已生成';
              if(active&&e.audio){pending.push(e.audio);if(pending.length>10)pending.shift();}
            }
            last=Math.max(last,data.latest||0);playNext();
          }catch(e){document.getElementById('status').textContent='接続確認中';}
        }
        setInterval(poll,650);poll();
        </script></body></html>
        """;
    private static final String PAGE = """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Kurumi · 任务监测</title>
        <style>
        *{box-sizing:border-box}body{background:#0d1320;color:#e5ecf7;font:15px system-ui,sans-serif;margin:0;padding:24px;max-width:1100px;margin:auto}
        header{display:flex;align-items:center;justify-content:space-between;gap:16px;flex-wrap:wrap;margin-bottom:22px}
        h1{font-size:24px;margin:0}h2{font-size:17px;margin:24px 0 12px}h3{font-size:15px;margin:15px 0 9px}
        .muted{color:#92a1b7;font-size:13px}.card{background:#192334;border:1px solid #334258;border-radius:14px;padding:20px;margin:14px 0}
        .current{border-color:#4b9bd5}.head{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
        .status{border-radius:20px;background:#324257;padding:5px 11px;font-size:12px}
        .running{background:#174b68;color:#9bddff}.success{background:#1a4938;color:#a4ecc6}
        .stats{display:flex;flex-wrap:wrap;gap:10px 22px;margin:14px 0;color:#b6c8db}
        .stats strong{color:#e5f4ff}.requirement{white-space:pre-wrap;overflow-wrap:anywhere;margin:0}
        .code{background:#101825;border-radius:9px;padding:8px 0;overflow-x:auto;font:13px ui-monospace,SFMono-Regular,Consolas,monospace;line-height:1.65}
        .code-line{white-space:pre;padding:2px 12px;min-width:max-content}
        .code-line.active{background:#234b6a;border-left:4px solid #7dd0ff;padding-left:8px}
        .number{color:#8090a6;display:inline-block;min-width:3ch;margin-right:12px;user-select:none}
        details{margin-top:12px}summary{cursor:pointer;color:#a9c8e3}
        .logs{white-space:pre-wrap;overflow-wrap:anywhere;font:12px ui-monospace,monospace;color:#a2b8cd;max-height:180px;overflow:auto}
        .empty{border:1px dashed #46556a;border-radius:12px;padding:24px;color:#a1b0c4}
        textarea{display:block;width:100%;min-height:155px;resize:vertical;background:#101825;color:#e6f1ff;border:1px solid #415773;border-radius:8px;padding:12px;font:13px ui-monospace,Consolas,monospace}
        textarea:focus{outline:2px solid #4185b9}button{background:#2d6da1;color:#fff;border:0;padding:9px 15px;border-radius:8px;cursor:pointer;font-weight:600}
        button.secondary{background:#394960}button:disabled{opacity:.5;cursor:default}
        .controls{display:flex;gap:9px;align-items:center;flex-wrap:wrap;margin:10px 0}
        .section-head{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-top:12px}
        .section-head h3{margin:0}.copy-btn{padding:6px 11px;font-size:12px}
        .feedback{color:#b8cee4;font-size:13px;white-space:pre-wrap}
        .cols{display:grid;grid-template-columns:1fr 1fr;gap:14px}
        input{display:block;width:100%;background:#101825;color:#e6f1ff;border:1px solid #415773;border-radius:8px;padding:10px;margin:6px 0 12px}
        .login-overlay{position:fixed;inset:0;z-index:1000;background:#0d1320;display:grid;place-items:center;padding:20px}
        .login-overlay[hidden]{display:none}.login-box{width:min(420px,100%);background:#192334;border:1px solid #334258;border-radius:16px;padding:26px;box-shadow:0 18px 60px #0008}
        .skill-row{border:1px solid #334258;border-radius:10px;padding:12px;margin:10px 0;background:#101825}
        .skill-row p{overflow-wrap:anywhere}.skill-actions{display:flex;gap:8px;flex-wrap:wrap;margin-top:8px}
        @media(max-width:750px){.cols{grid-template-columns:1fr}body{padding:12px}}

        </style></head><body>
        <header><h1>Kurumi · 任务监测</h1><span class="muted" id="connection">连接中…</span></header>
        <div class="cols">
          <section class="card">
            <h2>生成脚本 · 仅测试</h2>
            <p class="muted">输入自然语言需求，调用已配置的 AI 生成和校验脚本。不会在游戏里执行。</p>
            <textarea id="requirement" placeholder="例如：用铁斧给附近4个橡木原木去皮"></textarea>
            <div class="controls"><button id="generateBtn">生成脚本（不执行）</button><span id="previewStatus" class="feedback">空闲</span></div>
            <h3>生成结果</h3>
            <textarea id="previewScript" readonly placeholder="生成结果会显示在这里"></textarea>
            <div class="controls"><button class="secondary" id="copyPreviewBtn">复制到执行区</button></div>
          </section>
          <section class="card">
            <h2>手动执行 · 引擎调试</h2>
            <p class="muted">当前使用 Java 手写解释器执行脚本，不需要安装 Python 或 LangGraph。</p>
            <label for="runEngine">执行引擎</label>
            <select id="runEngine"><option value="legacy">Java 内置脚本解释器</option></select>
            <textarea id="runScript" placeholder="talk(get_player_status())"></textarea>
            <div class="controls"><button id="runBtn">确认并执行</button><span id="runStatus" class="feedback">空闲</span></div>
            <p class="muted" id="engineHelp">Java 内置解释器：支持受限 Python 风格语法，无需额外运行时。</p>
          </section>
        </div>
        <h2>生成请求</h2><div id="pending" class="empty">暂无生成请求</div>
        <h2>当前任务</h2><div id="current" class="empty">等待新任务…</div>
        <h2>历史任务 <span class="muted">最近30条 · 新结束的排在最上方</span></h2>
        <div id="history" class="empty">暂无已结束任务</div>
        <h2>实时诊断日志 <span class="muted">最近200条 · 不依赖任务状态</span></h2>
        <section class="card"><pre id="recentLog" class="logs" style="max-height:320px;overflow:auto;white-space:pre-wrap">等待日志…</pre></section>
        <h2>技能库与快捷指令</h2>
        <div class="cols">
          <section class="card">
            <h3>手动新增 / 编辑技能</h3>
            <p class="muted">代码必须是解释器支持的 def 函数。先保存技能，再在右侧技能管理中添加带固定参数的快捷触发；修改会保留最近版本。</p>
            <label for="skillGroup">分组名（默认 skills）</label><input id="skillGroup" placeholder="skills" value="skills" maxlength="24">
            <label for="skillName">函数名（例如 loot_corpse）</label><input id="skillName" placeholder="loot_corpse" maxlength="24">
            <label for="skillTitle">标题</label><input id="skillTitle" placeholder="捡尸体" maxlength="48">
            <label for="skillDescription">说明</label><input id="skillDescription" placeholder="寻找最近的尸体并取出所有物品" maxlength="240">
            <label for="skillCode">函数代码</label><textarea id="skillCode" placeholder="def loot_corpse():"></textarea>
            <div class="controls"><button id="saveSkillBtn" type="button">保存技能</button><button id="clearSkillBtn" class="secondary" type="button">清空表单</button><span id="skillFeedback" class="feedback"></span></div>
          </section>
          <section class="card">
            <div class="section-head"><h3>已保存技能</h3><button id="refreshSkillsBtn" class="secondary" type="button">刷新</button></div>
            <div id="skillList" class="empty">正在加载技能列表</div>
          </section>
        </div>
        <script>
        function el(tag,cls,content){const n=document.createElement(tag);if(cls)n.className=cls;if(content!==undefined)n.textContent=String(content);return n;}
        const logViews=new Map();
        function authHeaders(extra={}){return extra;}
        function rememberLogViews(){
          for(const card of document.querySelectorAll('#pending article.card, #current article.card, #history article.card')){
            const details=card.querySelector('details[data-task-id]');
            if(!details)continue;
            const logs=details.querySelector('.logs');
            logViews.set(details.dataset.taskId,{open:details.open,scrollTop:logs?logs.scrollTop:0});
          }
        }
        async function copyText(text,button){
          const value=String(text??'');
          if(!value){button.textContent='没有内容';return;}
          try{
            if(navigator.clipboard && window.isSecureContext){
              await navigator.clipboard.writeText(value);
            }else{
              // LAN HTTP pages usually lack navigator.clipboard; use selectable temporary textarea.
              const temporary=document.createElement('textarea');
              temporary.value=value;temporary.setAttribute('readonly','');
              temporary.style.cssText='position:fixed;left:-9999px;top:0;opacity:0';
              document.body.append(temporary);
              temporary.focus();temporary.select();
              let copied=false;
              try{copied=document.execCommand('copy');}
              finally{temporary.remove();}
              if(!copied)throw Error('浏览器拒绝复制，请手动选中文本');
            }
            button.textContent='已复制';
          }catch(error){button.textContent='复制失败';button.title=String(error.message||error);}
        }
        function createCopyButton(label,value){
          const button=el('button','secondary copy-btn',label);
          button.type='button';
          button.addEventListener('click',()=>copyText(value,button));
          return button;
        }
        function createTask(t,active){
          const card=el('article','card'+(active?' current':''));
          const head=el('div','head'), title=el('strong','', '任务 #'+t.id);
          const status=el('span','status '+(active?'running':t.state==='已完成'?'success':''),t.state);
          head.append(title,status);card.append(head);
          card.append(el('div','muted',(t.startedAt||'').replace('T',' ')+(t.endedAt?' → '+t.endedAt.replace('T',' '):'')));
          card.append(el('h3','','需求'),el('p','requirement',t.requirement||'未记录'));
          const stats=el('div','stats');
          [['当前行',t.line||'-'],['步骤',t.operation||'-'],['动作数',t.actions||0],['循环次数',t.iteration||0]].forEach(([k,v])=>{
            const x=el('span','',k+'：');x.append(el('strong','',v));stats.append(x);
          });
          const scriptHeader=el('div','section-head');
          scriptHeader.append(el('h3','','脚本'),createCopyButton('复制脚本',t.script||''));
          card.append(stats,scriptHeader);
          const code=el('div','code');
          (t.script||'（无脚本）').split('\\n').forEach((line,i)=>{
            const row=el('div','code-line'+(active&&i+1===t.line?' active':''));
            row.append(el('span','number',i+1),document.createTextNode(line));code.append(row);
          });card.append(code);
          if(t.events&&t.events.length){
            const details=el('details');const summary=el('summary','','执行日志（'+t.events.length+'）');
            details.dataset.taskId=String(t.id);
            const logs=el('div','logs',t.events.join('\\n'));
            const previous=logViews.get(String(t.id));
            if(previous){details.open=previous.open;logs.scrollTop=previous.scrollTop;}
            const logCopy=createCopyButton('复制日志',t.events.join('\\n'));
            const logHead=el('div','section-head');logHead.append(details,logCopy);
            details.append(summary,logs);card.append(logHead);
            if(previous && previous.scrollTop)requestAnimationFrame(()=>{logs.scrollTop=previous.scrollTop;});
          }
          return card;
        }
        async function loadSkills(){
          
          const list=document.getElementById('skillList');
          try{
            const response=await fetch('/api/skills',{headers:authHeaders(),cache:'no-store'});
            
            const data=await response.json();
            if(!response.ok)throw Error(data.error||'读取技能失败');
            renderSkills(data.skills||[]);
          }catch(error){list.textContent='读取技能失败：'+String(error.message||error);}
        }
        function renderSkills(skills){
          const list=document.getElementById('skillList');list.replaceChildren();
          if(!skills.length){list.className='empty';list.textContent='暂无技能；可以在左侧手动新增。';return;}
          list.className='';
          for(const skill of skills){
            const card=el('article','skill-row');
            card.append(el('strong','',skill.title+' ('+(skill.group||'skills')+'.'+skill.name+') · v'+skill.version));
            card.append(el('p','muted',skill.description||''));
            const shortcutList=el('div','');
            shortcutList.append(el('p','muted','快捷触发（固定参数按函数参数顺序填写）：'));
            for(const shortcut of (skill.shortcuts||[])){
              const line=el('div','skill-actions');
              line.append(el('span','',shortcut.phrase+' → '+skill.name+'('+(shortcut.args||'')+')'));
              const drop=el('button','secondary','删除触发');drop.type='button';
              drop.addEventListener('click',async()=>{
                if(!confirm('删除快捷触发「'+shortcut.phrase+'」？'))return;
                await changeShortcut('remove_shortcut',skill,shortcut.phrase,'');
              });
              line.append(drop);shortcutList.append(line);
            }
            if(!(skill.shortcuts||[]).length)shortcutList.append(el('p','muted','暂无快捷触发'));
            const phraseInput=el('input');phraseInput.placeholder='快捷触发词，例如：砍樱花树';phraseInput.maxLength=28;
            const argsInput=el('input');argsInput.placeholder='固定参数，例如："minecraft:cherry_log", 16';
            const add=el('button','secondary','添加快捷触发');add.type='button';
            add.addEventListener('click',async()=>{
              const phrase=phraseInput.value.trim();
              if(!phrase){document.getElementById('skillFeedback').textContent='请填写快捷触发词';return;}
              await changeShortcut('add_shortcut',skill,phrase,argsInput.value.trim());
            });
            shortcutList.append(phraseInput,argsInput,add);card.append(shortcutList);
            const details=el('details');details.append(el('summary','','查看函数代码'));
            const code=el('pre','logs',skill.code||'');code.style.maxHeight='240px';code.style.overflow='auto';
            details.append(code);card.append(details);
            const actions=el('div','skill-actions');
            const edit=el('button','secondary','编辑');edit.type='button';
            edit.addEventListener('click',()=>{
              document.getElementById('skillGroup').value=skill.group||'skills';
              document.getElementById('skillName').value=skill.name;
              document.getElementById('skillTitle').value=skill.title;
              document.getElementById('skillDescription').value=skill.description;
              document.getElementById('skillCode').value=skill.code||'';
              document.getElementById('skillFeedback').textContent='已载入 '+skill.name+'，保存后会生成新版本';
              document.getElementById('skillName').focus();
            });
            const remove=el('button','secondary','删除');remove.type='button';
            remove.addEventListener('click',async()=>{
              if(!confirm('确定删除技能 '+skill.name+' 及其快捷触发词吗？'))return;
              try{
                const response=await fetch('/api/skills',{method:'POST',headers:authHeaders({'Content-Type':'application/json','X-Kurumi-Web':'1'}),
                  body:JSON.stringify({action:'delete',name:skill.name,group:skill.group||'skills'})});
                const data=await response.json();
                
                if(!response.ok||!data.accepted)throw Error(data.error||'删除失败');
                document.getElementById('skillFeedback').textContent='已删除 '+skill.name;
                await loadSkills();
              }catch(error){document.getElementById('skillFeedback').textContent=String(error.message||error);}
            });
            actions.append(edit,remove);card.append(actions);list.append(card);
          }
        }
        async function changeShortcut(action,skill,phrase,args){
          const feedback=document.getElementById('skillFeedback');
          try{
            const response=await fetch('/api/skills',{method:'POST',headers:authHeaders({'Content-Type':'application/json','X-Kurumi-Web':'1'}),
              body:JSON.stringify({action,group:skill.group||'skills',name:skill.name,phrase,args})});
            const data=await response.json();
            if(!response.ok||!data.accepted)throw Error(data.error||'操作失败');
            feedback.textContent=(action==='add_shortcut'?'已添加':'已删除')+'快捷触发：'+phrase;
            await loadSkills();
          }catch(error){feedback.textContent=String(error.message||error);}
        }
        async function saveSkill(){
          const name=document.getElementById('skillName').value.trim();
          const group=document.getElementById('skillGroup').value.trim()||'skills';
          const title=document.getElementById('skillTitle').value.trim();
          const description=document.getElementById('skillDescription').value.trim();
          const code=document.getElementById('skillCode').value;
          const feedback=document.getElementById('skillFeedback');
          try{
            const response=await fetch('/api/skills',{method:'POST',headers:authHeaders({'Content-Type':'application/json','X-Kurumi-Web':'1'}),
              body:JSON.stringify({action:'save',group,name,title,description,code})});
            const data=await response.json();
            
            if(!response.ok||!data.accepted)throw Error(data.error||'保存失败');
            feedback.textContent='已保存 '+name+'（v'+(data.skill?.version||1)+'）';
            await loadSkills();
          }catch(error){feedback.textContent=String(error.message||error);}
        }
        document.getElementById('saveSkillBtn').addEventListener('click',saveSkill);
        document.getElementById('clearSkillBtn').addEventListener('click',()=>{
          document.getElementById('skillGroup').value='skills';
          for(const id of ['skillName','skillTitle','skillDescription','skillCode'])document.getElementById(id).value='';
          document.getElementById('skillFeedback').textContent='表单已清空';
        });
        document.getElementById('refreshSkillsBtn').addEventListener('click',loadSkills);
        let refreshing=false;
        async function refresh(){
          if(refreshing)return;
          refreshing=true;
          const controller=new AbortController();
          const timeout=setTimeout(()=>controller.abort(),8000);
          try{
            const response=await fetch('/api/status',{headers:authHeaders(),cache:'no-store',signal:controller.signal});
            
            if(!response.ok)throw Error(response.status);
            const data=await response.json();
            rememberLogViews();
            const controls=data.controls||{};
            document.getElementById('previewStatus').textContent=(controls.previewStatus||'空闲')+(controls.previewError?'：'+controls.previewError:'');
            document.getElementById('runStatus').textContent=(controls.runStatus||'空闲')+(controls.runError?'：'+controls.runError:'');
            document.getElementById('previewScript').value=controls.previewScript||'';
            document.getElementById('generateBtn').disabled=controls.previewStatus==='生成中';
            document.getElementById('runBtn').disabled=controls.runStatus==='检查中';
            const pending=document.getElementById('pending');
            pending.className=data.pending?'':'empty';
            pending.replaceChildren(data.pending?createTask(data.pending,false):document.createTextNode('暂无生成请求'));
            const current=document.getElementById('current');current.className=data.current?'':'empty';
            current.replaceChildren(data.current?createTask(data.current,true):document.createTextNode('等待新任务…'));
            const history=document.getElementById('history');history.replaceChildren();
            for(const task of data.history||[])history.append(createTask(task,false));
            history.className=history.children.length?'':'empty';
            if(!history.children.length)history.textContent='暂无已结束任务';
            const recent=document.getElementById('recentLog');
            const nearBottom=recent.scrollTop+recent.clientHeight>=recent.scrollHeight-24;
            recent.textContent=(data.recentLog||[]).join('\\n')||'暂无诊断日志';
            if(nearBottom)recent.scrollTop=recent.scrollHeight;
            document.getElementById('connection').textContent='已连接 · 每秒刷新';
          }catch(e){
            document.getElementById('connection').textContent='监测刷新失败：'+String(e.message||e);
          }finally{clearTimeout(timeout);refreshing=false;}
        }

        async function submit(path,body,feedback){
          try{
            const response=await fetch(path,{method:'POST',headers:authHeaders({'Content-Type':'application/json','X-Kurumi-Web':'1'}),
              body:JSON.stringify(body)});
            const contentType=response.headers.get('content-type')||'';
            if(!contentType.toLowerCase().includes('application/json')){
              const message='执行接口没有返回 JSON（HTTP '+response.status+
                '，类型 '+(contentType||'未知')+'，地址 '+response.url+
                '）。请检查当前网页是否连接到 Minecraft 模组的 8765 端口，'
                +'以及是否存在代理或其他网页服务接管 /api/run。';
              throw Error(message);
            }
            let data;
            try{data=await response.json();}
            catch(e){throw Error('执行接口返回无效 JSON（HTTP '+response.status+'，地址 '+response.url+'）');}
            if(!response.ok||!data.accepted)throw Error(data.error||'提交失败 (HTTP '+response.status+')');
            feedback.textContent='请求已提交';
            refresh();
          }catch(e){feedback.textContent=String(e.message||e);}
        }
        document.getElementById('generateBtn').addEventListener('click',()=>{
          submit('/api/generate',{requirement:document.getElementById('requirement').value},
            document.getElementById('previewStatus'));
        });
        document.getElementById('copyPreviewBtn').addEventListener('click',()=>{
          document.getElementById('runScript').value=document.getElementById('previewScript').value;
          document.getElementById('runScript').focus();
        });
        document.getElementById('runBtn').addEventListener('click',()=>{
          const script=document.getElementById('runScript').value;
          const engine=document.getElementById('runEngine').value;
          if(!script.trim())return;
          const kind=engine==='langgraph'?'自然语言任务':'脚本';
          if(!confirm('将使用 '+engine+' 在当前 Minecraft 世界中执行'+kind+'。确定执行吗？'))return;
          submit('/api/run',{script,engine},document.getElementById('runStatus'));
        });
        document.getElementById('runEngine').addEventListener('change',function(){
          const engine=this.value;
          document.getElementById('engineHelp').textContent='Java 内置解释器：仅支持受限 Python 风格语法，无需 GraalPy。';
          document.getElementById('runScript').placeholder='talk(get_player_status())';
        });
        refresh();loadSkills();
        setInterval(refresh,1000);
        </script></body></html>
        """;
    private KurumiWebMonitor() {}
}
