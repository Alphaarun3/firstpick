package triage;

import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Read -> clean -> code rules -> ask the model -> score -> rank -> label unclear features with the LLM. It suggests what to test; it never sends a request to the target. */
final class Agent {
    record Msg(int id, String host, HttpRequest req, HttpResponse resp) {}

    static final class Row {
        int id;
        String bucket = "skip", method = "", host = "", path = "", reason = "", detail = "";
        String feature = Features.OTHER, featureBy = "rules";
        String endpoint = null;          // "METHOD | path | params" when the path rules couldn't place it: the LLM labels it
        String key = "";                 // host, method, path shape and parameter names: the same key = the same endpoint
        boolean fresh = false;           // ranked in the latest run (shown as NEW); not saved
        double score = 0;
        List<Score.Test> tests = List.of();
        int same = 0;
    }

    private static final Pattern STATIC = Pattern.compile("\\.(js|mjs|css|map|png|jpe?g|gif|svg|ico|webp|woff2?|ttf|eot|mp4|webm)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern STAFF = Pattern.compile("(^|[/_.-])(admin\\w*|manage\\w*|internal|debug|console|staff|roles?|actuator)([/_.-]|$)", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Integer> ORDER = Map.of("test now", 0, "check by hand", 1, "later", 2, "skip", 3);

    private final Models models;

    Agent(Models models) { this.models = models; }

    private List<Score.Test> codeTests(Analyze.Req r) {
        List<Score.Test> out = new ArrayList<>();
        if (r.upload()) out.add(new Score.Test("File upload", 0.9, "test now", "the request uploads a file"));
        if (r.xmlBody()) out.add(new Score.Test("XXE", 0.85, "test now", "the request body is XML"));
        if (r.respCtype().toLowerCase().contains("html")) {
            List<String> back = new ArrayList<>();
            for (Analyze.Param p : Analyze.inputs(r))
                if (p.value().length() >= 4 && !p.value().matches("\\d+") && r.respBody().contains(p.value()))
                    back.add(Analyze.cleanValue("", p.name()));
            if (!back.isEmpty())
                out.add(new Score.Test("XSS (reflected)", 0.7, "test now",
                        "the page prints back: " + back.stream().limit(3).collect(Collectors.joining(", "))));
        }
        return out;
    }

    private String codeRule(Analyze.Req r, List<Analyze.Id> ids) {
        if (r.method().equals("OPTIONS") || r.method().equals("HEAD")) return r.method() + " request";
        if (STATIC.matcher(r.path()).find() && Analyze.inputs(r).isEmpty()) return "static file";
        if (ids.isEmpty() && Analyze.inputs(r).isEmpty() && !STAFF.matcher(r.path()).find()) return "no value to test";
        return null;
    }

    Row lookAt(Config cfg, Msg m) {
        Row row = new Row();
        row.id = m.id();
        Analyze.Req r = Analyze.read(m.req(), m.resp());
        row.method = m.req().method();
        row.host = m.host();
        row.path = m.req().path();
        List<Analyze.Id> ids = Analyze.ids(r);
        String rule = codeRule(r, ids);
        List<Score.Test> code = codeTests(r);
        String byRules = Features.byRules(row.path, r.params().stream().map(Analyze.Param::name).toList());
        if (byRules != null) row.feature = byRules;
        else row.endpoint = row.method + " | " + Analyze.cleanText(r.path()) + " | "
                + r.params().stream().map(Analyze.Param::name).distinct().limit(15).collect(Collectors.joining(", "));
        if ("static file".equals(rule)) { row.feature = Features.STATIC; row.endpoint = null; }
        if (rule != null) {
            row.reason = rule;
            row.tests = Score.tests(Map.of(), List.of(), code, true);
            row.detail = "Decided by a code rule. Nothing was sent to the decision model.\n  " + rule;
            top(row);
            return row;
        }
        boolean hasInputs = !Analyze.inputs(r).isEmpty();
        LinkedHashMap<String, Object> questions = Questions.forRequest(!ids.isEmpty(), hasInputs);
        Map<String, Object> view = Analyze.modelView(r, ids, 1500);
        Map<String, Answer> answers;
        try {
            Models.PURPOSE.set("Rank " + row.method + " " + r.path());
            answers = models.decide(cfg, Json.write(view), questions);
        } catch (Models.ModelException e) {
            row.bucket = "check by hand";
            row.reason = e.getMessage();
            row.tests = Score.tests(Map.of(), List.of(), code, true);
            row.detail = "No model answer: " + e.getMessage();
            return row;
        }
        List<String> kinds = ids.stream().map(Analyze.Id::kind).toList();
        boolean hasText = Analyze.inputs(r).stream().anyMatch(p -> {
            String k = Analyze.idKind(p.value());
            return !"number".equals(k) && !"random".equals(k);
        });
        row.tests = Score.tests(answers, kinds, code, hasText);
        row.detail = detail(row.tests, answers, view);
        top(row);
        return row;
    }

    private static void top(Row row) {
        if (row.tests.isEmpty()) return;
        Score.Test t = row.tests.get(0);
        row.score = t.score();
        row.bucket = t.bucket();
        row.reason = t.why();
    }

    private static String detail(List<Score.Test> tests, Map<String, Answer> answers, Map<String, Object> view) {
        StringBuilder b = new StringBuilder("WHAT TO TEST HERE, BEST FIRST\n");
        for (Score.Test t : tests)
            b.append(String.format("  %.2f  %-26s %-9s %s%n", t.score(), t.name(), t.bucket(), t.why()));
        if (tests.isEmpty()) b.append("  nothing here fits a test well\n");
        b.append("\nANSWERS FROM THE MODEL\n");
        answers.forEach((q, a) -> {
            b.append(String.format("  %-17s ", q));
            if (a.type().equals("noul")) b.append(String.format("yes %.2f", a.pTrue()));
            else a.probs().forEach((k, p) -> b.append(String.format("%s %.2f   ", k, p)));
            b.append('\n');
        });
        b.append("\nWHAT THE MODEL SAW (secrets removed)\n");
        view.forEach((k, v) -> b.append("  ").append(k).append(": ").append(v).append('\n'));
        return b.toString();
    }

    /** What a ranking would do, worked out without calling any model, so the tester sees the cost first. */
    record Plan(int requests, int endpoints, int known, int byCode, int toAsk, int unclear) {
        int textCalls() { return (unclear + 149) / 150; }
    }

    Plan plan(List<Msg> items, Set<String> known, boolean askAgain) {
        Map<String, Msg> first = firstOfEach(items);
        int k = 0, code = 0, ask = 0, unclear = 0;
        for (Map.Entry<String, Msg> e : first.entrySet()) {
            if (!askAgain && known.contains(e.getKey())) { k++; continue; }
            Msg m = e.getValue();
            Analyze.Req r = Analyze.read(m.req(), m.resp());
            String rule = codeRule(r, Analyze.ids(r));
            if (rule != null) code++; else ask++;
            if (!"static file".equals(rule) && Features.byRules(m.req().path(), r.params().stream().map(Analyze.Param::name).toList()) == null)
                unclear++;
        }
        return new Plan(items.size(), first.size(), k, code, ask, unclear);
    }

    private static Map<String, Msg> firstOfEach(List<Msg> items) {
        Map<String, Msg> first = new LinkedHashMap<>();
        for (Msg m : items) first.putIfAbsent(template(m), m);
        return first;
    }

    /** Rank the endpoints not already known (all of them when askAgain). Each finished row goes to onRow at once, so
     *  the table fills while it runs. Cancel stops new questions; rows already answered are still returned and kept. */
    List<Row> rank(Config cfg, List<Msg> items, Set<String> known, boolean askAgain,
                   java.util.function.Consumer<Row> onRow, java.util.function.Consumer<String> progress,
                   java.util.concurrent.atomic.AtomicBoolean cancel) {
        Map<String, Msg> first = new LinkedHashMap<>();
        Map<String, List<Integer>> copies = new HashMap<>();
        for (Msg m : items) {
            String key = template(m);
            if (!askAgain && known.contains(key)) continue;
            if (first.containsKey(key)) copies.get(key).add(m.id());
            else { first.put(key, m); copies.put(key, new ArrayList<>()); }
        }
        int total = first.size();
        java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        // A self-hosted Laya on a CPU answers one or two requests at a time; more just queue and time out.
        ExecutorService pool = Executors.newFixedThreadPool("laya".equals(cfg.decisionModel) ? 2 : 8);
        List<Row> rows = Collections.synchronizedList(new ArrayList<>());
        try {
            List<Callable<Void>> jobs = new ArrayList<>();
            for (Map.Entry<String, Msg> e : first.entrySet())
                jobs.add(() -> {
                    if (cancel.get()) return null;
                    Row r;
                    try { r = lookAt(cfg, e.getValue()); }
                    catch (RuntimeException ex) { r = new Row(); r.id = e.getValue().id(); r.bucket = "check by hand"; r.reason = String.valueOf(ex.getMessage()); }
                    r.key = e.getKey();
                    r.same = copies.get(e.getKey()).size();
                    rows.add(r);
                    onRow.accept(r);
                    progress.accept("Asked " + done.incrementAndGet() + " / " + total);
                    return null;
                });
            pool.invokeAll(jobs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        List<Row> out = new ArrayList<>(rows);
        if (!cancel.get()) labelFeatures(cfg, out, progress);
        else for (Row r : out) r.detail = "FEATURE: " + r.feature + "  (ranking was cancelled before features were sorted)\n\n" + r.detail;
        out.sort(Comparator.comparingInt((Row r) -> ORDER.getOrDefault(r.bucket, 3)).thenComparing(r -> -r.score));
        return out;
    }

    /** Last ranking's note about feature labelling, for the status line ("" when the rules placed everything). */
    volatile String featureNote = "";

    /** The path rules couldn't place these: one text-model call (the payload model, e.g. DeepSeek) labels them all.
     *  If it fails they stay in Other and the reason goes in the note. */
    private void labelFeatures(Config cfg, List<Row> rows, java.util.function.Consumer<String> progress) {
        featureNote = "";
        List<Row> unclear = rows.stream().filter(r -> r.endpoint != null).toList();
        if (!unclear.isEmpty()) {
            progress.accept("Sorting " + unclear.size() + " unclear endpoints into features with " + cfg.payloadModel + "...");
            List<String> lines = unclear.stream().map(r -> r.id + " | " + r.endpoint).toList();
            try {
                Models.PURPOSE.set("Sort " + unclear.size() + " unclear endpoints into features");
                Map<String, String> got = models.labelFeatures(cfg, lines);
                for (Row r : unclear) {
                    r.feature = got.getOrDefault(String.valueOf(r.id), Features.OTHER);
                    r.featureBy = cfg.payloadModel;
                }
                featureNote = unclear.size() + " unclear endpoints sorted by " + cfg.payloadModel + ".";
            } catch (Models.ModelException e) {
                for (Row r : unclear) r.featureBy = "rules; " + cfg.payloadModel + " failed: " + e.getMessage();
                featureNote = unclear.size() + " endpoints left in Other: " + cfg.payloadModel + " failed (" + e.getMessage() + ").";
            }
        }
        for (Row r : rows) r.detail = "FEATURE: " + r.feature + "  (decided by " + r.featureBy + ")\n\n" + r.detail;
    }

    private static String template(Msg m) {
        Analyze.Req r = Analyze.read(m.req(), null);
        String path = Arrays.stream(r.path().split("/"))
                .map(s -> { String k = Analyze.idKind(s); return "number".equals(k) || "random".equals(k) ? "{id}" : s; })
                .collect(Collectors.joining("/"));
        String ps = r.params().stream().map(p -> p.where() + ":" + p.name()).distinct().sorted().collect(Collectors.joining(","));
        return m.host() + " " + r.method() + " " + path + " " + ps;
    }

    /** Full requests (cookies, tokens) only ever go to a model on this machine or its network, whatever the box says. */
    static boolean sendRaw(Config cfg) { return cfg.payloadSendRaw && cfg.textModelLocal(); }

    // ---- payload suggestion ----
    record Suggestion(String model, List<Map<String, String>> list, String savedTo) {}

    Suggestion suggestPayloads(Config cfg, Msg m, String bug) throws Models.ModelException {
        Analyze.Req r = Analyze.read(m.req(), m.resp());
        boolean raw = sendRaw(cfg);
        Map<String, Object> view = Analyze.modelView(r, Analyze.ids(r), raw ? 2000 : 1500);
        String params = Analyze.inputs(r).stream().map(Analyze.Param::name).distinct().collect(Collectors.joining(", "));
        String requestText = raw ? rawContext(m) : Json.write(view);
        String refine = cfg.payloadRefine ? cfg.refinePrompt : null;
        Models.PURPOSE.set("Payload ideas: " + bug + " on " + m.req().method() + " " + r.path());
        Models.Payloads p = models.suggestPayloads(cfg, bug, params, requestText, cfg.payloadPrompt, refine);
        String saved = save(cfg, bug, r, view, p, raw);
        return new Suggestion(p.model(), p.list(), saved);
    }

    // ---- feature test cases ----
    record FeatureResult(String feature, int requests, Models.FeatureTests tests, String savedTo) {}

    /** One text-model call for a whole feature: its requests in the order sent (one per endpoint, secrets removed,
     *  or raw for a local model when "Send full request" is on), then a saved test plan. Never sends to the target. */
    FeatureResult featureTests(Config cfg, String feature, List<Msg> msgs) throws Models.ModelException {
        List<Msg> ordered = new ArrayList<>(msgs);
        ordered.sort(Comparator.comparingInt(Msg::id));
        Map<String, Msg> unique = new LinkedHashMap<>();
        for (Msg m : ordered) unique.putIfAbsent(template(m), m);
        StringBuilder b = new StringBuilder();
        int n = 0;
        boolean raw = sendRaw(cfg);
        for (Msg m : unique.values()) {
            if (n >= 25 || b.length() > 24000) break;
            String one;
            if (raw) {
                one = trim(rawContext(m), 1500);
            } else {
                Analyze.Req r = Analyze.read(m.req(), m.resp());
                one = Json.write(Analyze.modelView(r, Analyze.ids(r), 400));
            }
            b.append(++n).append(". ").append(one).append("\n");
        }
        if (n == 0) throw new Models.ModelException("no requests in this feature");
        Models.PURPOSE.set("Test cases: " + feature + " (" + n + " requests)");
        Models.FeatureTests t = models.featureTests(cfg, feature, b.toString());
        return new FeatureResult(feature, n, t, saveFeature(cfg, feature, unique.values().iterator().next().host(), t, b.toString()));
    }

    private String saveFeature(Config cfg, String feature, String host, Models.FeatureTests t, String sent) {
        try {
            File dir = new File(cfg.resultsDir);
            if (!dir.exists() && !dir.mkdirs()) return null;
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            File f = new File(dir, "feature-" + slug(host) + "-" + slug(feature) + "-" + stamp + ".txt");
            StringBuilder b = new StringBuilder("# FirstPick feature test cases\n");
            b.append("# ").append(LocalDateTime.now()).append("  host ").append(host).append("  feature ").append(feature)
                    .append("  model ").append(t.model()).append('\n');
            b.append("# AI-generated. Review each one. Run only on a lab or a target you have written permission to test.\n\n");
            b.append(featureText(t)).append("\n# exactly what was sent to the model:\n").append(sent);
            Assessment.writeFile(f, b.toString());
            return f.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /** The test plan as a checklist, for the detail pane and the saved file. */
    @SuppressWarnings("unchecked")
    static String featureText(Models.FeatureTests t) {
        StringBuilder b = new StringBuilder("HOW IT WORKS\n  ").append(t.flow()).append("\n\nTEST CASES\n");
        if (t.tests().isEmpty()) b.append("  None came back. Try again, or rank more of this feature first.\n");
        int i = 0;
        for (Map<String, Object> x : t.tests()) {
            b.append(String.format("%n[ ] %d. %s   (%s)%n", ++i, x.get("title"), String.valueOf(x.get("risk")).toUpperCase(Locale.ROOT)));
            b.append("    Idea: ").append(x.get("idea")).append('\n');
            int s = 0;
            for (String step : (List<String>) x.get("steps")) b.append("    ").append(++s).append(") ").append(step).append('\n');
            b.append("    Secure app: ").append(x.get("expect")).append('\n');
            List<String> uses = (List<String>) x.get("uses");
            if (!uses.isEmpty()) b.append("    Uses: ").append(String.join(", ", uses)).append('\n');
        }
        return b.toString();
    }

    /** The full request and response as text, for a LOCAL model only (the user's own machine). This is NOT redacted. */
    private static String rawContext(Msg m) {
        StringBuilder b = new StringBuilder("REQUEST:\n");
        HttpRequest q = m.req();
        b.append(q.method()).append(' ').append(q.path()).append(' ').append(q.httpVersion()).append('\n');
        for (burp.api.montoya.http.message.HttpHeader h : q.headers()) b.append(h.name()).append(": ").append(h.value()).append('\n');
        String rb = q.bodyToString();
        if (rb != null && !rb.isEmpty()) b.append('\n').append(trim(rb, 4000));
        b.append("\n\nRESPONSE:\n");
        HttpResponse s = m.resp();
        if (s != null) {
            b.append(s.statusCode()).append('\n');
            for (burp.api.montoya.http.message.HttpHeader h : s.headers()) b.append(h.name()).append(": ").append(h.value()).append('\n');
            b.append('\n').append(trim(s.bodyToString(), 4000));
        }
        return trim(b.toString(), 12000);
    }

    private static String trim(String s, int n) { return s == null ? "" : (s.length() > n ? s.substring(0, n) : s); }

    private static String slug(String s) {
        String out = s.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        return out.isEmpty() ? "x" : out.substring(0, Math.min(out.length(), 40));
    }

    private String save(Config cfg, String bug, Analyze.Req r, Map<String, Object> view, Models.Payloads p, boolean raw) {
        try {
            File dir = new File(cfg.resultsDir);
            if (!dir.exists() && !dir.mkdirs()) return null;
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            File f = new File(dir, "payloads-" + slug(r.host()) + "-" + slug(bug) + "-" + stamp + ".txt");
            StringBuilder b = new StringBuilder("# FirstPick payload ideas\n");
            b.append("# ").append(LocalDateTime.now()).append("  host ").append(r.host())
                    .append("  bug ").append(bug).append("  model ").append(p.model()).append('\n');
            b.append("# ").append(r.method()).append(' ').append(r.path()).append('\n');
            b.append("# AI-generated. Review each one. Run only on a lab or a target you have written permission to test.\n\n");
            for (Map<String, String> x : p.list())
                b.append("[").append(x.get("where")).append("]  ").append(x.get("input")).append('\n')
                        .append("    ").append(x.get("why")).append("\n\n");
            if (raw) b.append("# NOTE: the full request+response were sent to a LOCAL model; the view below is only the redacted record:\n").append(Json.write(view));
            else b.append("# exactly what was sent to the model (secrets removed):\n").append(Json.write(view));
            Assessment.writeFile(f, b.toString());
            return f.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }
}
