package triage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.util.*;

/** The whole assessment in one place: the ranked requests (with their bytes), every AI answer, payload ideas and
 *  test cases with their status and notes. Burp Community has no project files, so this is saved to disk after each
 *  change and can be exported and imported. Nothing here is sent anywhere; reopening it costs no model calls.
 *  The file holds full requests and responses, cookies and tokens included: keep it private. */
final class Assessment {
    static final int VERSION = 1;
    static final List<String> STATUSES = List.of("To do", "Pass", "Fail", "Not applicable");
    static final int MAX_RESPONSE = 3_000_000;          // bigger responses (bundles, media) are saved without the body

    /** One business-logic test case, as the model wrote it plus what the tester recorded. */
    static final class Case {
        String feature = "", title = "", idea = "", expect = "", risk = "medium", model = "", created = "";
        String status = "To do", notes = "";
        List<String> steps = List.of(), uses = List.of();
        final Set<Integer> stepsDone = new TreeSet<>();          // steps the tester ticked
        final List<Evidence> evidence = new ArrayList<>();         // requests attached from Repeater as proof

        boolean touched() { return !"To do".equals(status) || !notes.isBlank() || !stepsDone.isEmpty() || !evidence.isEmpty(); }
    }

    record Payloads(String bug, String model, List<Map<String, String>> list) {}

    /** A request and response the tester attached to a test case, with a short note. */
    record Evidence(String at, String note, Agent.Msg msg) {}

    /** Turns a request/response into JSON and back. Burp's own factories only work inside Burp, so tests swap it. */
    interface Codec {
        Map<String, Object> encode(Agent.Msg m);
        Agent.Msg decode(Map<?, ?> m);
    }

    final List<Agent.Msg> messages = new ArrayList<>();
    final List<Agent.Row> rows = new ArrayList<>();
    final List<Case> cases = new ArrayList<>();
    final Map<String, String> flows = new LinkedHashMap<>();       // feature -> how it works, from the model
    final Map<Integer, Payloads> payloads = new HashMap<>();       // row id -> last payload ideas for it
    final List<Models.Call> calls = new ArrayList<>();               // every AI call: what it cost, kept with the work
    String savedAt = "";

    synchronized boolean isEmpty() { return rows.isEmpty() && cases.isEmpty(); }

    synchronized void clear() {
        messages.clear(); rows.clear(); cases.clear(); flows.clear(); payloads.clear(); calls.clear(); savedAt = "";
    }

    /** The next free id, so requests from a new ranking never clash with ones already saved. */
    synchronized int nextId() {
        int max = -1;
        for (Agent.Row r : rows) max = Math.max(max, r.id);
        for (Agent.Msg m : messages) max = Math.max(max, m.id());
        for (Case c : cases) for (Evidence e : c.evidence) max = Math.max(max, e.msg().id());
        return max + 1;
    }

    /** Endpoint key -> its ranked row, so a new ranking can skip what is already paid for. */
    synchronized Map<String, Agent.Row> known() {
        Map<String, Agent.Row> out = new HashMap<>();
        for (Agent.Row r : rows) if (r.key != null && !r.key.isEmpty()) out.put(r.key, r);
        return out;
    }

    /** A new ranking starts: earlier rows stop being NEW. */
    synchronized void startRun() { rows.forEach(r -> r.fresh = false); }

    /** Add one newly ranked row and its request. A row for an endpoint already here replaces it (only happens when
     *  the tester asked again); everything else stays, so ranking a little more never loses earlier answers. */
    synchronized void add(Agent.Msg m, Agent.Row r) {
        for (Iterator<Agent.Row> it = rows.iterator(); it.hasNext(); ) {
            Agent.Row old = it.next();
            if (old != r && old.key != null && !old.key.isEmpty() && old.key.equals(r.key)) {
                it.remove();
                payloads.remove(old.id);
                messages.removeIf(x -> x.id() == old.id);
            }
        }
        r.fresh = true;
        if (!rows.contains(r)) rows.add(r);
        if (m != null && message(m.id()) == null) messages.add(m);
    }

    synchronized void addCall(Models.Call c) { calls.add(c); }

    synchronized Agent.Msg message(int id) {
        for (Agent.Msg m : messages) if (m.id() == id) return m;
        return null;
    }

    /** New test cases for a feature replace that feature's untouched ones; any with a status or notes are kept. */
    synchronized void addCases(String feature, String model, String flow, List<Map<String, Object>> tests) {
        cases.removeIf(c -> c.feature.equals(feature) && !c.touched());
        if (flow != null && !flow.isBlank()) flows.put(feature, flow);
        String now = LocalDateTime.now().withNano(0).toString();
        for (Map<String, Object> t : tests) {
            Case c = new Case();
            c.feature = feature;
            c.model = model;
            c.created = now;
            c.title = str(t.get("title"));
            c.idea = str(t.get("idea"));
            c.expect = str(t.get("expect"));
            c.risk = str(t.get("risk"));
            c.steps = strs(t.get("steps"));
            c.uses = strs(t.get("uses"));
            cases.add(c);
        }
    }

    // ---- saving ----

    synchronized String toJson(Codec codec) {
        savedAt = LocalDateTime.now().withNano(0).toString();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("firstpick", VERSION);
        out.put("savedAt", savedAt);
        out.put("note", "Full requests and responses, cookies and tokens included. Keep this file private.");
        List<Object> ms = new ArrayList<>();
        for (Agent.Msg m : messages) ms.add(codec.encode(m));
        out.put("messages", ms);
        List<Object> rs = new ArrayList<>();
        for (Agent.Row r : rows) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", r.id); x.put("bucket", r.bucket); x.put("method", r.method); x.put("host", r.host);
            x.put("path", r.path); x.put("reason", r.reason); x.put("detail", r.detail); x.put("feature", r.feature);
            x.put("featureBy", r.featureBy); x.put("score", r.score); x.put("same", r.same); x.put("key", r.key);
            List<Object> ts = new ArrayList<>();
            for (Score.Test t : r.tests)
                ts.add(map("name", t.name(), "score", t.score(), "bucket", t.bucket(), "why", t.why()));
            x.put("tests", ts);
            rs.add(x);
        }
        out.put("rows", rs);
        List<Object> cs = new ArrayList<>();
        for (Case c : cases) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("feature", c.feature); x.put("title", c.title); x.put("idea", c.idea); x.put("steps", c.steps);
            x.put("expect", c.expect); x.put("uses", c.uses); x.put("risk", c.risk); x.put("model", c.model);
            x.put("created", c.created); x.put("status", c.status); x.put("notes", c.notes);
            x.put("stepsDone", new ArrayList<>(c.stepsDone));
            List<Object> ev = new ArrayList<>();
            for (Evidence e : c.evidence)
                ev.add(map("at", e.at(), "note", e.note(), "message", codec.encode(e.msg())));
            x.put("evidence", ev);
            cs.add(x);
        }
        out.put("cases", cs);
        out.put("flows", flows);
        Map<String, Object> ps = new LinkedHashMap<>();
        payloads.forEach((id, p) -> ps.put(String.valueOf(id), map("bug", p.bug(), "model", p.model(), "list", p.list())));
        out.put("payloads", ps);
        List<Object> cl = new ArrayList<>();
        for (Models.Call c : calls) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("at", c.at()); x.put("model", c.model()); x.put("purpose", c.purpose()); x.put("ms", c.ms());
            x.put("in", c.in()); x.put("out", c.out()); x.put("result", c.result());
            cl.add(x);
        }
        out.put("calls", cl);
        return Json.write(out);
    }

    /** Replace everything with what a saved file holds. Throws IllegalArgumentException if it isn't one. */
    synchronized void fromJson(String text, Codec codec) {
        if (!(Json.parse(text) instanceof Map<?, ?> in) || in.get("firstpick") == null)
            throw new IllegalArgumentException("not a FirstPick assessment file");
        clear();
        savedAt = str(in.get("savedAt"));
        for (Object o : list(in.get("messages")))
            if (o instanceof Map<?, ?> m) {
                try { messages.add(codec.decode(m)); } catch (RuntimeException ignored) { }   // one bad entry costs one row
            }
        for (Object o : list(in.get("rows"))) {
            if (!(o instanceof Map<?, ?> x)) continue;
            Agent.Row r = new Agent.Row();
            r.id = num(x.get("id"));
            r.bucket = str(x.get("bucket")); r.method = str(x.get("method")); r.host = str(x.get("host"));
            r.path = str(x.get("path")); r.reason = str(x.get("reason")); r.detail = str(x.get("detail"));
            r.feature = str(x.get("feature")); r.featureBy = str(x.get("featureBy"));
            r.score = x.get("score") instanceof Number n ? n.doubleValue() : 0;
            r.same = num(x.get("same"));
            r.key = str(x.get("key"));
            List<Score.Test> ts = new ArrayList<>();
            for (Object t : list(x.get("tests")))
                if (t instanceof Map<?, ?> tm)
                    ts.add(new Score.Test(str(tm.get("name")), tm.get("score") instanceof Number n ? n.doubleValue() : 0,
                            str(tm.get("bucket")), str(tm.get("why"))));
            r.tests = ts;
            rows.add(r);
        }
        for (Object o : list(in.get("cases"))) {
            if (!(o instanceof Map<?, ?> x)) continue;
            Case c = new Case();
            c.feature = str(x.get("feature")); c.title = str(x.get("title")); c.idea = str(x.get("idea"));
            c.steps = strs(x.get("steps")); c.expect = str(x.get("expect")); c.uses = strs(x.get("uses"));
            c.risk = str(x.get("risk")); c.model = str(x.get("model")); c.created = str(x.get("created"));
            c.status = STATUSES.contains(str(x.get("status"))) ? str(x.get("status")) : "To do";
            c.notes = str(x.get("notes"));
            for (Object n : list(x.get("stepsDone"))) if (n instanceof Number k) c.stepsDone.add(k.intValue());
            for (Object e : list(x.get("evidence")))
                if (e instanceof Map<?, ?> em && em.get("message") instanceof Map<?, ?> mm) {
                    try { c.evidence.add(new Evidence(str(em.get("at")), str(em.get("note")), codec.decode(mm))); }
                    catch (RuntimeException ignored) { }
                }
            cases.add(c);
        }
        if (in.get("flows") instanceof Map<?, ?> f) f.forEach((k, v) -> flows.put(String.valueOf(k), str(v)));
        if (in.get("payloads") instanceof Map<?, ?> p)
            p.forEach((k, v) -> {
                if (!(v instanceof Map<?, ?> x)) return;
                List<Map<String, String>> l = new ArrayList<>();
                for (Object e : list(x.get("list")))
                    if (e instanceof Map<?, ?> em) {
                        Map<String, String> one = new LinkedHashMap<>();
                        em.forEach((a, b) -> one.put(String.valueOf(a), str(b)));
                        l.add(one);
                    }
                try { payloads.put(Integer.parseInt(String.valueOf(k)), new Payloads(str(x.get("bug")), str(x.get("model")), l)); }
                catch (NumberFormatException ignored) { }
            });
        for (Object o : list(in.get("calls")))
            if (o instanceof Map<?, ?> x)
                calls.add(new Models.Call(str(x.get("at")), str(x.get("model")), str(x.get("purpose")),
                        x.get("ms") instanceof Number n ? n.longValue() : 0, num(x.get("in")), num(x.get("out")), str(x.get("result"))));
    }

    /** Write to a temp file, then move it into place, so a crash mid-save never leaves half a file. Owner-only. */
    static void writeFile(File f, String json) throws IOException {
        File dir = f.getAbsoluteFile().getParentFile();
        if (dir != null) Files.createDirectories(dir.toPath());
        Path tmp = Files.createTempFile(dir == null ? Path.of(".") : dir.toPath(), ".firstpick", ".tmp");
        try {
            try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) { }      // Windows: the user folder is private already
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            Files.move(tmp, f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static String readFile(File f) throws IOException { return Files.readString(f.toPath(), StandardCharsets.UTF_8); }

    static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }
    static byte[] unb64(Object o) { return o == null ? null : Base64.getDecoder().decode(String.valueOf(o)); }

    /** Like Map.of, but a null value is saved as "" instead of failing the whole save. */
    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1] == null ? "" : kv[i + 1]);
        return m;
    }

    private static String str(Object o) { return o == null ? "" : plain(String.valueOf(o)); }

    /** Swing draws any label text that starts with "<html" as HTML, and its HTML loads images from any URL (on
     *  Windows a file:// or UNC one leaks the user's NTLM hash). Text from an imported file or from a model must
     *  never do that: a leading space makes Swing treat it as plain text. */
    static String plain(String s) {
        if (s == null) return "";
        String t = s.stripLeading();
        return t.regionMatches(true, 0, "<html", 0, 5) ? " " + t : s;
    }
    private static int num(Object o) { return o instanceof Number n ? n.intValue() : 0; }
    private static List<?> list(Object o) { return o instanceof List<?> l ? l : List.of(); }
    private static List<String> strs(Object o) {
        if (o instanceof List<?> l) return l.stream().map(x -> plain(String.valueOf(x))).toList();
        return o == null || String.valueOf(o).isBlank() ? List.of() : List.of(plain(String.valueOf(o)));
    }
}
