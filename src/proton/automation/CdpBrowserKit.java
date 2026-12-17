package proton.automation;

import java.awt.Rectangle;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import proton.ai.Brain;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.AppState.ExecutionMode;
import proton.core.AppState.Prefs;
import proton.core.MiniWebSocket;
import proton.core.NetKit;
import proton.core.SafetyGate;
import proton.ui.TargetRingOverlay;

public final class CdpBrowserKit {
    public static volatile boolean enabled = Prefs.getBool("browser.cdp", true);
    public static volatile int cdpPort = 9222;
    private static volatile MiniWebSocket ws = null;
    private static final Object LOCK = new Object();

    public static final class DomSnapshot {
        public final String url;
        public final String title;
        public final String compactMap;
        public final int count;
        public final long elapsedMs;
        public final Map<Integer, String> labelsById;

        public DomSnapshot(String url, String title, String compactMap, int count, long elapsedMs, Map<Integer, String> labelsById) {
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.compactMap = compactMap == null ? "" : compactMap;
            this.count = count;
            this.elapsedMs = elapsedMs;
            this.labelsById = labelsById == null ? Collections.emptyMap() : labelsById;
        }
    }

    private CdpBrowserKit() {}

    private static Object jparse(String s) {
        AppState.JsonBridge jb = AppState.jsonBridge;
        return jb != null ? jb.parse(s) : null;
    }

    private static Object jdig(Object o, Object... path) {
        AppState.JsonBridge jb = AppState.jsonBridge;
        return jb != null ? jb.dig(o, path) : null;
    }

    public static void setEnabled(boolean on) {
        enabled = on;
        Prefs.setBool("browser.cdp", on);
        if (!on) disconnect();
    }

    public static synchronized void disconnect() {
        if (ws != null) {
            try { ws.close(); } catch (Throwable ignored) {}
            ws = null;
        }
    }

    public static boolean hasAttachedSession() {
        MiniWebSocket cur = ws;
        return cur != null && cur.isOpen();
    }

    public static boolean isBrowserActive(UiaBridge.UiaSnapshot snap) {
        if (snap == null || snap.proc == null) return false;
        String p = snap.proc.toLowerCase(Locale.ROOT);
        return p.contains("brave") || p.contains("chrome") || p.contains("msedge");
    }

    public static File profileDir() {
        return new File(new File(System.getProperty("user.home", "."), ".proton"), "browser_profile");
    }

    public static String findBrowserExe() {
        String local = System.getenv("LOCALAPPDATA");
        String pf = System.getenv("ProgramFiles");
        String pf86 = System.getenv("ProgramFiles(x86)");
        List<String> cands = new ArrayList<>();
        if (pf != null) cands.add(pf + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
        if (pf86 != null) cands.add(pf86 + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
        if (local != null) cands.add(local + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
        if (pf != null) cands.add(pf + "\\Google\\Chrome\\Application\\chrome.exe");
        if (pf86 != null) cands.add(pf86 + "\\Google\\Chrome\\Application\\chrome.exe");
        if (local != null) cands.add(local + "\\Google\\Chrome\\Application\\chrome.exe");
        if (pf86 != null) cands.add(pf86 + "\\Microsoft\\Edge\\Application\\msedge.exe");
        if (pf != null) cands.add(pf + "\\Microsoft\\Edge\\Application\\msedge.exe");
        for (String p : cands) {
            if (p != null && new File(p).isFile()) return p;
        }
        return null;
    }

    public static String discoverPageWsUrl() {
        try {
            NetKit.HttpRes res = NetKit.get("http://127.0.0.1:" + cdpPort + "/json/list",
                    Collections.emptyMap(), 900, 1200, false, false, null);
            if (res.statusCode < 200 || res.statusCode >= 300 || res.body == null) return null;
            Object parsed = jparse(res.body);
            if (parsed instanceof List) {
                String fallbackWs = null;
                for (Object item : (List<?>) parsed) {
                    if (!(item instanceof Map)) continue;
                    Map<?, ?> m = (Map<?, ?>) item;
                    String type = AppState.sv(m.get("type"));
                    String wsUrl = AppState.sv(m.get("webSocketDebuggerUrl"));
                    String url = AppState.sv(m.get("url"));
                    if ("page".equalsIgnoreCase(type) && !wsUrl.isEmpty()) {
                        if (url.startsWith("http://") || url.startsWith("https://")) return wsUrl;
                        if (fallbackWs == null) fallbackWs = wsUrl;
                    }
                }
                if (fallbackWs != null) return fallbackWs;
            }
            // Endpoint alive but no page target yet -> open a fresh tab cleanly
            NetKit.HttpRes created = NetKit.get("http://127.0.0.1:" + cdpPort + "/json/new?about:blank",
                    Collections.emptyMap(), 900, 1200, false, false, null);
            if (created.statusCode >= 200 && created.statusCode < 300 && created.body != null) {
                Object obj = jparse(created.body);
                if (obj instanceof Map) {
                    String u = AppState.sv(((Map<?, ?>) obj).get("webSocketDebuggerUrl"));
                    if (!u.isEmpty()) return u;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean ensureConnected(Object brain) {
        if (!enabled) return false;
        synchronized (LOCK) {
            if (ws != null && ws.isOpen()) {
                try {
                    String pong = evalJson("1+1", 1200);
                    if (pong != null) return true;
                } catch (Throwable ignored) {}
                disconnect();
            }
            String wsUrl = discoverPageWsUrl();
            if (wsUrl == null && AppState.isWin()) {
                String exe = findBrowserExe();
                if (exe != null) {
                    try {
                        File prof = profileDir();
                        if (!prof.isDirectory()) prof.mkdirs();
                        new ProcessBuilder(
                                exe,
                                "--remote-debugging-port=" + cdpPort,
                                "--user-data-dir=" + prof.getAbsolutePath(),
                                "--no-first-run",
                                "--no-default-browser-check",
                                "about:blank"
                        ).start();
                        long deadline = System.currentTimeMillis() + 8500L;
                        while (System.currentTimeMillis() < deadline) {
                            Thread.sleep(200);
                            wsUrl = discoverPageWsUrl();
                            if (wsUrl != null) break;
                        }
                    } catch (Throwable ex) {
                        if (brain instanceof Brain) ((Brain) brain).log("cdp browser launch failed: " + AppState.shortStr(String.valueOf(ex.getMessage())));
                    }
                }
            }
            if (wsUrl == null) return false;
            try {
                ws = new MiniWebSocket(wsUrl, 4000, null);
                ws.sendCdp("Page.enable", "{}", 2500);
                ws.sendCdp("Runtime.enable", "{}", 2500);
                if (brain instanceof Brain) ((Brain) brain).log("cdp connected (port " + cdpPort + ")");
                else System.out.println("[proton] cdp connected (port " + cdpPort + ")");
                return true;
            } catch (Throwable ex) {
                if (brain instanceof Brain) ((Brain) brain).log("cdp connect failed: " + AppState.shortStr(String.valueOf(ex.getMessage())));
                disconnect();
                return false;
            }
        }
    }

    public static Object evalValue(String jsExpr, long timeoutMs) throws Exception {
        MiniWebSocket cur = ws;
        if (cur == null || !cur.isOpen()) throw new IOException("CDP not connected");
        String params = "{\"expression\":" + AppState.quoteJson(jsExpr) + ",\"returnByValue\":true,\"awaitPromise\":false}";
        String resp = cur.sendCdp("Runtime.evaluate", params, timeoutMs);
        Object root = jparse(resp);
        if (jdig(root, "error") != null) {
            throw new IOException("CDP error: " + jdig(root, "error", "message"));
        }
        return jdig(root, "result", "result", "value");
    }

    public static String evalJson(String jsExpr, long timeoutMs) throws Exception {
        Object val = evalValue(jsExpr, timeoutMs);
        return val == null ? null : val.toString();
    }

    public static String navigate(String url) throws Exception {
        long ep = AppState.activeRunEpoch.get();
        SafetyGate.Verdict sgv = SafetyGate.evaluate("cdp_navigate", url, "");
        if (sgv.isBlocked()) throw new IOException(sgv.reason);
        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            Rectangle vb = AppState.virtualBounds();
            TargetRingOverlay.showDryRunPreview(vb.x + vb.width / 2, vb.y + 84, "[DRY-RUN] Navigate " + AppState.shortStr(url));
            return "[DRY-RUN] " + url;
        }
        MiniWebSocket cur = ws;
        if (cur == null || !cur.isOpen()) throw new IOException("CDP not connected");
        String target = url == null ? "" : url.trim();
        if (!target.startsWith("http://") && !target.startsWith("https://")) {
            target = "https://" + target;
        }
        if (!AppState.isEpochCurrent(ep)) throw new IOException("Aborted (stale epoch)");
        cur.sendCdp("Page.navigate", "{\"url\":" + AppState.quoteJson(target) + "}", 8000);
        long deadline = System.currentTimeMillis() + 12000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                String rs = evalJson("document.readyState", 1200);
                if ("complete".equalsIgnoreCase(rs)) break;
            } catch (Throwable ignored) {}
            Thread.sleep(160);
        }
        Thread.sleep(320);
        String title = "";
        try { title = String.valueOf(evalValue("document.title", 1000)); } catch (Throwable ignored) {}
        return title;
    }

    public static DomSnapshot snapshot() throws Exception {
        long t0 = System.nanoTime();
        String js = "(() => {\n"
                + "  const sel = 'a[href],button,input,textarea,select,[role=button],[role=link],[role=tab],[role=menuitem],[contenteditable=true]';\n"
                + "  const nodes = Array.from(document.querySelectorAll(sel));\n"
                + "  const lines = [];\n"
                + "  const labels = {};\n"
                + "  let id = 0;\n"
                + "  for (const el of nodes) {\n"
                + "    if (id >= 80) break;\n"
                + "    const cs = getComputedStyle(el);\n"
                + "    if (!cs || cs.visibility === 'hidden' || cs.display === 'none' || parseFloat(cs.opacity || '1') === 0) continue;\n"
                + "    const r = el.getBoundingClientRect();\n"
                + "    if (r.width < 6 || r.height < 6 || r.bottom < -250 || r.top > window.innerHeight + 500) continue;\n"
                + "    id++;\n"
                + "    el.setAttribute('data-proton-id', String(id));\n"
                + "    const tag = (el.tagName || '').toLowerCase();\n"
                + "    const tp = (el.getAttribute('type') || '').toLowerCase();\n"
                + "    let lbl = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.innerText || el.getAttribute('title') || el.getAttribute('alt') || el.getAttribute('name') || '';\n"
                + "    if (!lbl && tag === 'input' && tp !== 'password') lbl = el.value || tp || 'input';\n"
                + "    lbl = String(lbl || '').replace(/\\s+/g, ' ').trim().slice(0, 64);\n"
                + "    if (!lbl) lbl = tp ? (tag + ':' + tp) : tag;\n"
                + "    labels[String(id)] = lbl;\n"
                + "    lines.push('[' + id + '] ' + tag + (tp ? '(' + tp + ')' : '') + ' \"' + lbl.replace(/\"/g, \"'\") + '\"');\n"
                + "  }\n"
                + "  return JSON.stringify({url: location.href || '', title: document.title || '', map: lines.join(' | '), count: id, labels: labels});\n"
                + "})()";
        String raw = evalJson(js, 3500);
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        Object parsed = jparse(raw);
        if (!(parsed instanceof Map)) throw new IOException("Empty CDP DOM snapshot");
        Map<?, ?> m = (Map<?, ?>) parsed;
        Map<Integer, String> lblMap = new LinkedHashMap<>();
        Object lo = m.get("labels");
        if (lo instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) lo).entrySet()) {
                try { lblMap.put(Integer.parseInt(String.valueOf(e.getKey())), String.valueOf(e.getValue())); }
                catch (Throwable ignored) {}
            }
        }
        int cnt = m.get("count") instanceof Number ? ((Number) m.get("count")).intValue() : lblMap.size();
        return new DomSnapshot(AppState.sv(m.get("url")), AppState.sv(m.get("title")),
                AppState.sv(m.get("map")), cnt, ms, lblMap);
    }

    public static boolean click(int id) throws Exception {
        long ep = AppState.activeRunEpoch.get();
        MiniWebSocket cur = ws;
        if (cur == null || !cur.isOpen()) throw new IOException("CDP not connected");
        String js = "(() => {\n"
                + "  const el = document.querySelector('[data-proton-id=\"' + " + id + " + '\"]');\n"
                + "  if (!el) return JSON.stringify({ok:false});\n"
                + "  el.scrollIntoView({block:'center', inline:'nearest'});\n"
                + "  const r = el.getBoundingClientRect();\n"
                + "  const lbl = (el.getAttribute('aria-label') || el.innerText || el.getAttribute('title') || el.tagName || '').trim();\n"
                + "  return JSON.stringify({ok:true, lbl: lbl.slice(0,80), x: r.left + r.width/2, y: r.top + r.height/2, w: r.width, h: r.height});\n"
                + "})()";
        String infoRaw = evalJson(js, 2500);
        Object info = jparse(infoRaw);
        if (!(info instanceof Map) || !Boolean.TRUE.equals(((Map<?, ?>) info).get("ok"))) return false;
        String elLbl = AppState.sv(((Map<?, ?>) info).get("lbl"));
        SafetyGate.Verdict sgv = SafetyGate.evaluate("cdp_click", elLbl + " #" + id, "");
        if (sgv.isBlocked()) throw new IOException(sgv.reason);
        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            Rectangle vb = AppState.virtualBounds();
            TargetRingOverlay.showDryRunPreview(vb.x + vb.width / 2, vb.y + vb.height / 2, "[DRY-RUN] CDP Click \"" + AppState.shortStr(elLbl.isEmpty() ? ("#" + id) : elLbl) + "\"");
            return true;
        }
        double x = ((Map<?, ?>) info).get("x") instanceof Number ? ((Number) ((Map<?, ?>) info).get("x")).doubleValue() : -1;
        double y = ((Map<?, ?>) info).get("y") instanceof Number ? ((Number) ((Map<?, ?>) info).get("y")).doubleValue() : -1;
        Thread.sleep(90);
        if (!AppState.isEpochCurrent(ep)) throw new IOException("Aborted (stale epoch)");
        if (x >= 0 && y >= 0) {
            cur.sendCdp("Input.dispatchMouseEvent",
                    "{\"type\":\"mouseMoved\",\"x\":" + Math.round(x) + ",\"y\":" + Math.round(y) + "}", 1500);
            cur.sendCdp("Input.dispatchMouseEvent",
                    "{\"type\":\"mousePressed\",\"x\":" + Math.round(x) + ",\"y\":" + Math.round(y) + ",\"button\":\"left\",\"clickCount\":1}", 1500);
            cur.sendCdp("Input.dispatchMouseEvent",
                    "{\"type\":\"mouseReleased\",\"x\":" + Math.round(x) + ",\"y\":" + Math.round(y) + ",\"button\":\"left\",\"clickCount\":1}", 1500);
        } else {
            evalJson("(() => { const el=document.querySelector('[data-proton-id=\"" + id + "\"]'); if(el){el.click();return '1';} return '0'; })()", 2000);
        }
        Thread.sleep(380);
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                if ("complete".equalsIgnoreCase(evalJson("document.readyState", 800))) break;
            } catch (Throwable ignored) {}
            Thread.sleep(150);
        }
        return true;
    }

    public static boolean type(int id, String text, boolean pressEnter) throws Exception {
        long ep = AppState.activeRunEpoch.get();
        SafetyGate.Verdict sgv = SafetyGate.evaluate("cdp_type", text + " #" + id, "");
        if (sgv.isBlocked()) throw new IOException(sgv.reason);
        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            Rectangle vb = AppState.virtualBounds();
            TargetRingOverlay.showDryRunPreview(vb.x + vb.width / 2, vb.y + vb.height / 2, "[DRY-RUN] CDP Type \"" + AppState.shortStr(text) + "\"");
            return true;
        }
        MiniWebSocket cur = ws;
        if (cur == null || !cur.isOpen()) throw new IOException("CDP not connected");
        if (!AppState.isEpochCurrent(ep)) throw new IOException("Aborted (stale epoch)");
        String js = "((val) => {\n"
                + "  const el = document.querySelector('[data-proton-id=\"' + " + id + " + '\"]');\n"
                + "  if (!el) return 'MISSING';\n"
                + "  el.scrollIntoView({block:'center', inline:'nearest'});\n"
                + "  el.focus();\n"
                + "  const tag = (el.tagName || '').toLowerCase();\n"
                + "  if (tag === 'input' || tag === 'textarea') {\n"
                + "    const proto = tag === 'textarea' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;\n"
                + "    const desc = Object.getOwnPropertyDescriptor(proto, 'value');\n"
                + "    if (desc && desc.set) desc.set.call(el, val); else el.value = val;\n"
                + "    el.dispatchEvent(new Event('input', {bubbles:true}));\n"
                + "    el.dispatchEvent(new Event('change', {bubbles:true}));\n"
                + "  } else {\n"
                + "    el.textContent = val;\n"
                + "    el.dispatchEvent(new Event('input', {bubbles:true}));\n"
                + "  }\n"
                + "  return 'OK';\n"
                + "})(" + AppState.quoteJson(text == null ? "" : text) + ")";
        String res = evalJson(js, 2500);
        if (!"OK".equals(res)) return false;
        if (pressEnter) {
            Thread.sleep(80);
            cur.sendCdp("Input.dispatchKeyEvent",
                    "{\"type\":\"rawKeyDown\",\"windowsVirtualKeyCode\":13,\"key\":\"Enter\",\"code\":\"Enter\"}", 1500);
            cur.sendCdp("Input.dispatchKeyEvent",
                    "{\"type\":\"keyUp\",\"windowsVirtualKeyCode\":13,\"key\":\"Enter\",\"code\":\"Enter\"}", 1500);
            Thread.sleep(450);
            long deadline = System.currentTimeMillis() + 6000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    if ("complete".equalsIgnoreCase(evalJson("document.readyState", 800))) break;
                } catch (Throwable ignored) {}
                Thread.sleep(150);
            }
        } else {
            Thread.sleep(150);
        }
        return true;
    }

    public static void scroll(int deltaY) throws Exception {
        evalJson("window.scrollBy({top:" + deltaY + ",behavior:'smooth'}); 'OK'", 1500);
        Thread.sleep(320);
    }

    public static String extractText(int maxChars) throws Exception {
        int lim = Math.max(200, Math.min(8000, maxChars));
        String js = "(() => (document.body ? (document.body.innerText || '') : '').replace(/\\n{3,}/g,'\\n\\n').trim().slice(0," + lim + "))()";
        String out = evalJson(js, 2500);
        return out == null ? "" : out;
    }
}
