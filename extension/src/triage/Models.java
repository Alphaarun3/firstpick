package triage;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/** Calls the AI models directly from the extension: Jev and Gemini decisions, a self-hosted Laya, and a text model
 *  for payload ideas. No separate server. Keys come from Config and never appear in logs. */
final class Models {
    static final List<String> DECISION = List.of("jev", "gemini", "laya");
    private static final String JEV = "https://api.typesafe.ai/v1/systemone";
    private static final String GEMINI_DECIDE = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final String GEMINI_GEN = "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent";

    static final class ModelException extends Exception {
        final boolean refused;
        ModelException(String m, boolean refused) { super(m); this.refused = refused; }
        ModelException(String m) { this(m, false); }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();

    /** One AI call, for the call log: when, which model, what for, how long, tokens in and out (0 if not reported). */
    record Call(String at, String model, String purpose, long ms, int in, int out, String result) {}

    /** What the current thread's next call is for; set by Agent just before it calls. */
    static final ThreadLocal<String> PURPOSE = ThreadLocal.withInitial(() -> "");
    private static final ThreadLocal<String> MODEL = ThreadLocal.withInitial(() -> "");
    volatile java.util.function.Consumer<Call> log = c -> {};

    private void record(long t0, Map<?, ?> body, String result) {
        int in = 0, out = 0;
        if (body != null) {
            if (body.get("usage") instanceof Map<?, ?> u) {
                in = num(u.get("prompt_tokens"), u.get("input_tokens"));
                out = num(u.get("completion_tokens"), u.get("output_tokens"));
            } else if (body.get("usageMetadata") instanceof Map<?, ?> u) {
                in = num(u.get("promptTokenCount"), null);
                out = num(u.get("candidatesTokenCount"), null);
            } else if (body.get("tokens") instanceof Number n) in = n.intValue();
        }
        try {
            log.accept(new Call(java.time.LocalDateTime.now().withNano(0).toString(), MODEL.get(), PURPOSE.get(),
                    System.currentTimeMillis() - t0, in, out, result));
        } catch (RuntimeException ignored) { }
    }

    private static int num(Object a, Object b) {
        return a instanceof Number n ? n.intValue() : b instanceof Number m ? m.intValue() : 0;
    }

    private record Reply(Map<?, ?> body, int status, long ms) {}

    private Reply post(String url, String json, Map<String, String> headers) throws ModelException {
        return post(url, json, headers, 60);
    }

    /** Laya: allow 3 minutes (CPU, ~1 s a question) and retry once when it says it is busy (503). */
    private Reply postLaya(String url, String json, Map<String, String> headers) throws ModelException {
        try {
            return post(url, json, headers, 180);
        } catch (ModelException e) {
            if (!e.getMessage().startsWith("HTTP 503")) throw e;
            try { Thread.sleep(3000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw e; }
            return post(url, json, headers, 180);
        }
    }

    private Reply post(String url, String json, Map<String, String> headers, int seconds) throws ModelException {
        long t0 = System.currentTimeMillis();
        HttpRequest req;
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url.trim())).timeout(Duration.ofSeconds(seconds))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
            headers.forEach(b::header);
            req = b.build();
        } catch (IllegalArgumentException e) {      // a typo in a URL or model name, or a bad character in a key
            record(t0, null, "bad URL or setting");
            throw new ModelException("can't use this model's URL or name (" + e.getMessage() + "): check it in FirstPick settings");
        }
        Map<?, ?> seen = null;
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            long ms = System.currentTimeMillis() - t0;
            int code = res.statusCode();
            Object parsed;
            try { parsed = Json.parse(res.body()); } catch (RuntimeException e) { parsed = null; }
            Map<?, ?> m = parsed instanceof Map<?, ?> pm ? pm : null;
            seen = m;
            if (code == 400 && res.body().toLowerCase().contains("blocked"))
                throw new ModelException("the model's filter refused this request", true);
            if (code == 401 || code == 403)
                throw new ModelException("HTTP " + code + " from " + host(url) + ": check the API key in FirstPick settings");
            if (code == 429) throw new ModelException("rate limit reached: wait a minute, or rank fewer requests");
            if (code != 200) throw new ModelException("HTTP " + code + " from " + host(url) + ": " + (m == null ? "not a JSON answer" : errorText(m)));
            if (m == null) throw new ModelException("unexpected answer from " + host(url));
            record(t0, m, "ok");
            return new Reply(m, res.statusCode(), ms);
        } catch (ConnectException e) {
            record(t0, null, "can't reach " + host(url));
            throw new ModelException("can't reach " + host(url) + " (is it running?)");
        } catch (ModelException e) {
            record(t0, seen, e.getMessage());
            throw e;
        } catch (Exception e) {
            record(t0, null, String.valueOf(e.getMessage()));
            throw new ModelException(host(url) + ": " + e.getMessage());
        }
    }

    private static String host(String url) { try { return URI.create(url.trim()).getHost(); } catch (RuntimeException e) { return "the model"; } }

    private static String errorText(Map<?, ?> m) {
        Object e = m.get("error");
        return e instanceof Map<?, ?> em ? String.valueOf(em.get("message")) : String.valueOf(e);
    }

    /** Ask one request's questions. Same answers whichever model runs. */
    Map<String, Answer> decide(Config cfg, String state, LinkedHashMap<String, Object> questions) throws ModelException {
        Map<String, Object> body = new LinkedHashMap<>();
        Reply r;
        MODEL.set(cfg.decisionModel);
        if (cfg.decisionModel.equals("gemini")) {
            body.put("model", cfg.geminiDecisionModel);
            body.put("input", state);
            body.put("questions", questions);
            r = post(GEMINI_DECIDE, Json.write(body), key("x-goog-api-key", cfg.geminiKey, "Gemini"));
        } else {
            boolean jev = cfg.decisionModel.equals("jev");
            body.put("model", jev ? "jev-latest" : "laya");
            body.put("state", state);
            body.put("questions", Questions.fold(questions));
            Map<String, String> h = jev ? key("Authorization", "Bearer " + cfg.typesafeKey, "TypeSafe")
                    : cfg.layaKey.isEmpty() ? Map.of() : Map.of("Authorization", "Bearer " + cfg.layaKey);
            r = jev ? post(JEV, Json.write(body), h) : postLaya(cfg.layaUrl, Json.write(body), h);
        }
        Object answers = r.body().get("answers");
        if (!(answers instanceof Map<?, ?> am)) throw new ModelException("the model sent no answers");
        Map<String, Answer> out = new LinkedHashMap<>();
        for (String name : questions.keySet()) {
            if (!(am.get(name) instanceof Map<?, ?> a)) throw new ModelException("the model didn't answer: " + name);
            out.put(name, answer(a));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Answer answer(Map<?, ?> a) {
        if (a.get("noul") instanceof Number p) return Answer.noul(p.doubleValue());
        String choice = String.valueOf(a.get("choice"));
        Map<String, Double> probs = new LinkedHashMap<>();
        if (a.get("probabilities") instanceof Map<?, ?> pm)
            pm.forEach((k, v) -> probs.put(String.valueOf(k), ((Number) v).doubleValue()));
        else probs.put(choice, 1.0);
        return Answer.choice(choice, probs);
    }

    private static Map<String, String> key(String header, String value, String name) {
        return Map.of(header, value);
    }

    /** A text model suggests inputs to try on one request. Jev/Laya can't do this (they write no text). */
    record Payloads(String model, List<Map<String, String>> list) {}

    /** One text call to whichever text model is set: Gemini, or any OpenAI-compatible endpoint (Ollama, MLX, DeepSeek). */
    private String callText(Config cfg, String prompt) throws ModelException {
        MODEL.set(cfg.payloadModel);
        if (cfg.payloadProvider.equals("openai")) {
            if (cfg.payloadUrl.isEmpty()) throw new ModelException("set the payload endpoint URL in Settings");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", cfg.payloadModel);
            body.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            body.put("temperature", 0.4);
            body.put("stream", false);
            Map<String, String> h = cfg.payloadKey.isEmpty() ? Map.of() : Map.of("Authorization", "Bearer " + cfg.payloadKey);
            Reply r = post(cfg.payloadUrl, Json.write(body), h, cfg.textModelLocal() ? 180 : 60);   // local models are slow
            try {
                var choices = (List<?>) r.body().get("choices");
                var msg = (Map<?, ?>) ((Map<?, ?>) choices.get(0)).get("message");
                return String.valueOf(msg.get("content"));
            } catch (RuntimeException e) {
                throw new ModelException("the endpoint answered in an unexpected shape (is it OpenAI-compatible?)");
            }
        }
        if (cfg.geminiKey.isEmpty())
            throw new ModelException("set a Gemini API key in Settings, or switch the payload provider to a local model");
        Map<String, Object> part = Map.of("text", prompt);
        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("role", "user", "parts", List.of(part))),
                "generationConfig", Map.of("responseMimeType", "application/json", "temperature", 0.4));
        Reply r = post(String.format(GEMINI_GEN, cfg.payloadModel), Json.write(body), key("x-goog-api-key", cfg.geminiKey, "Gemini"));
        try {
            var cands = (List<?>) r.body().get("candidates");
            var parts = (List<?>) ((Map<?, ?>) ((Map<?, ?>) cands.get(0)).get("content")).get("parts");
            return String.valueOf(((Map<?, ?>) parts.get(0)).get("text"));
        } catch (RuntimeException e) {
            throw new ModelException("the model's answer could not be read");
        }
    }

    /** Suggest inputs for one request. One call, then (if refinePrompt is set) a second call that keeps the likely-working ones. */
    Payloads suggestPayloads(Config cfg, String bug, String params, String requestText, String prompt, String refinePrompt) throws ModelException {
        List<Map<String, String>> list = parseList(callText(cfg, fill(prompt, params, requestText, bug)));
        if (refinePrompt != null && !list.isEmpty()) {
            String rp = fill(refinePrompt, params, requestText, bug).replace("$candidates", Json.write(Map.of("payloads", list)));
            try {
                List<Map<String, String>> refined = parseList(callText(cfg, rp));
                if (!refined.isEmpty()) list = refined;        // keep the first list if the refine pass gives nothing
            } catch (ModelException ignored) {
            }
        }
        return new Payloads(cfg.payloadModel, list);
    }

    /** Endpoints the path rules can't place go to the text model (e.g. DeepSeek) in one call per 150, not one per request.
     *  Each line is "id | METHOD | path | parameter names": no values, no headers, no bodies. Returns id -> feature name;
     *  an id the model left out or gave an unknown name gets Other. */
    Map<String, String> labelFeatures(Config cfg, List<String> lines) throws ModelException {
        StringBuilder features = new StringBuilder();
        Features.ALL.forEach((name, covers) -> features.append("- ").append(name).append(": ").append(covers).append('\n'));
        Map<String, String> out = new HashMap<>();
        for (int from = 0; from < lines.size(); from += 150) {
            List<String> part = lines.subList(from, Math.min(lines.size(), from + 150));
            String prompt = Config.FEATURE_LABEL.replace("$features", features.toString().strip())
                    .replace("$endpoints", String.join("\n", part));
            Object data;
            try {
                data = Json.parse(unfence(callText(cfg, prompt)));
            } catch (RuntimeException e) {
                throw new ModelException("the model's answer could not be read");
            }
            if (!(data instanceof Map<?, ?> m) || !(m.get("features") instanceof Map<?, ?> got))
                throw new ModelException("the model's answer had no features");
            got.forEach((id, name) -> {
                String n = String.valueOf(name).strip();
                out.put(String.valueOf(id).strip(), Features.ALL.containsKey(n) ? n : Features.OTHER);
            });
        }
        return out;
    }

    /** Business-logic test cases for one feature: one call to the same text model as payloads (e.g. DeepSeek). */
    record FeatureTests(String model, String flow, List<Map<String, Object>> tests) {}

    FeatureTests featureTests(Config cfg, String feature, String requestsText) throws ModelException {
        String prompt = cfg.featurePrompt.replace("$feature", feature).replace("$requests", requestsText);
        Object data;
        try {
            data = Json.parse(unfence(callText(cfg, prompt)));
        } catch (RuntimeException e) {
            throw new ModelException("the model's answer could not be read");
        }
        if (!(data instanceof Map<?, ?> m) || !(m.get("tests") instanceof List<?> items))
            throw new ModelException("the model's answer had no test cases");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : items) {
            if (out.size() >= 10 || !(o instanceof Map<?, ?> t) || t.get("title") == null) continue;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("title", cut(t.get("title"), 120));
            x.put("idea", cut(t.get("idea"), 400));
            x.put("steps", strings(t.get("steps"), 8, 300));
            x.put("expect", cut(t.get("expect"), 300));
            x.put("uses", strings(t.get("uses"), 6, 120));
            String risk = cut(t.get("risk"), 10).toLowerCase(Locale.ROOT);
            x.put("risk", risk.equals("high") || risk.equals("low") ? risk : "medium");
            out.add(x);
        }
        return new FeatureTests(cfg.payloadModel, cut(m.get("flow"), 1200), out);
    }

    private static List<String> strings(Object o, int max, int len) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) if (x != null && out.size() < max) out.add(cut(x, len));
        } else if (o != null) {
            out.add(cut(o, len));
        }
        return out;
    }

    private static String fill(String prompt, String params, String requestText, String bug) {
        return prompt.replace("$params", params == null || params.isEmpty() ? "(none)" : params)
                .replace("$request", requestText == null ? "" : requestText).replace("$bug", bug);
    }

    /** Pull the JSON payload list out of a text answer, even when it is wrapped in prose or ``` fences. */
    private static List<Map<String, String>> parseList(String text) throws ModelException {
        Object data;
        try {
            data = Json.parse(unfence(text));
        } catch (RuntimeException e) {
            throw new ModelException("the model's answer could not be read");
        }
        List<?> items = data instanceof Map<?, ?> dm ? asList(dm.get("payloads"))
                : data instanceof List<?> l ? l : null;
        if (items == null) throw new ModelException("the model's answer could not be read");
        List<Map<String, String>> out = new ArrayList<>();
        for (Object o : items) {
            if (out.size() >= 8 || !(o instanceof Map<?, ?> p) || p.get("input") == null) continue;
            out.add(Map.of("where", cut(p.get("where"), 80), "input", cut(p.get("input"), 300), "why", cut(p.get("why"), 200)));
        }
        return out;
    }

    private static List<?> asList(Object o) { return o instanceof List<?> l ? l : null; }

    /** Narrow a text answer to its JSON object or array, dropping any ``` fences or chat around it. */
    private static String unfence(String s) {
        if (s == null) return "";
        int a = s.indexOf('{'), b = s.indexOf('[');
        int start = (a < 0) ? b : (b < 0) ? a : Math.min(a, b);
        if (start < 0) return s.trim();
        int end = Math.max(s.lastIndexOf('}'), s.lastIndexOf(']'));
        return end > start ? s.substring(start, end + 1) : s.substring(start);
    }

    private static String cut(Object o, int n) {
        String s = Assessment.plain(o == null ? "" : o.toString());    // model text is shown in Swing labels
        return s.length() > n ? s.substring(0, n) : s;
    }

    /** Settings "Test connection": one tiny real call, so the user knows the key/endpoint and model work. */
    String testConnection(Config cfg, boolean payload) {
        try {
            if (payload) {
                suggestPayloads(cfg, "SQL injection", "q",
                        "{\"method\":\"GET\",\"path\":\"/x\",\"parameters\":[{\"in\":\"query\",\"name\":\"q\",\"value\":\"a\"}]}",
                        "Suggest at most 1 test input for $bug on this request. Return only JSON {\"payloads\":[{\"where\":\"q\",\"input\":\"...\",\"why\":\"...\"}]}. PARAMS_IN_REQUEST: $params REQUEST: $request",
                        null);
                return "OK: " + cfg.payloadModel + " answered.";
            }
            LinkedHashMap<String, Object> q = new LinkedHashMap<>();
            Map<String, Object> ask = new LinkedHashMap<>();
            ask.put("type", "noul");
            ask.put("instructions", "Is the sky blue?");
            ask.put("criteria", Map.of("true_description", "yes", "false_description", "no"));
            q.put("ok", ask);
            decide(cfg, "The daytime sky is blue.", q);
            return "OK: " + cfg.decisionModel + " answered.";
        } catch (ModelException e) {
            return "Failed: " + e.getMessage();
        }
    }
}
