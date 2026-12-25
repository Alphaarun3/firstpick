package triage;

import burp.api.montoya.persistence.Preferences;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Settings the user sets in the Settings tab. Saved in Burp so they survive a restart. API keys stay on this machine. */
final class Config {
    private final Preferences store;

    String decisionModel = "jev";                 // jev | gemini | laya
    String typesafeKey = "";
    String geminiKey = "";
    String geminiDecisionModel = "gemini-decision-1";
    String layaUrl = "http://127.0.0.1:8900/v1/systemone";
    String layaKey = "";                           // optional: laya-serve with LAYA_API_KEY set wants it as Bearer
    String payloadProvider = "gemini";             // gemini | openai (OpenAI-compatible: Ollama, MLX, DeepSeek...)
    String payloadModel = "gemini-3.5-flash-lite"; // Gemini model, or e.g. llama3.2:3b / deepseek-chat for openai
    String payloadUrl = "http://127.0.0.1:8080/v1/chat/completions"; // openai endpoint (MLX default); Ollama :11434
    String payloadKey = "";                        // bearer key for a cloud openai endpoint (DeepSeek); blank for local
    boolean payloadSendRaw = false;                // send the full request+response (local models only; skips stripping)
    boolean payloadRefine = true;                  // a second call tidies the candidates into likely-working ones
    String payloadPrompt = DEFAULT_PROMPT;
    String refinePrompt = DEFAULT_REFINE;
    String featurePrompt = DEFAULT_FEATURE;       // feature test cases (business logic), same text model as payloads
    String resultsDir = new File(System.getProperty("user.home"), "FirstPick-results").getAbsolutePath();

    /** A saved text model (payloads, test cases, feature labels). Several can be saved; one is active. */
    record TextModel(String name, String provider, String model, String url, String key) {
        boolean local() { return "openai".equals(provider) && isLocalUrl(url); }
    }

    /** True only for http(s) URLs whose host is this machine or a private network address, written as an IP or as
     *  "localhost". Hostnames like localhost.evil.example or 10.evil.example, and user@host tricks, are not local. */
    static boolean isLocalUrl(String url) {
        try {
            java.net.URI u = new java.net.URI(url.trim());
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return false;
            if (u.getRawUserInfo() != null || u.getHost() == null) return false;
            String h = u.getHost().toLowerCase(java.util.Locale.ROOT);
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
            if (h.equals("localhost")) return true;
            if (!h.matches("[0-9.]+") && !h.contains(":")) return false;      // a name, not an address: never resolve it
            java.net.InetAddress a = java.net.InetAddress.getByName(h);       // literal only, so no DNS lookup
            return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isAnyLocalAddress()
                    || (a instanceof java.net.Inet6Address && (a.getAddress()[0] & 0xfe) == 0xfc);   // fc00::/7
        } catch (Exception e) {
            return false;
        }
    }

    /** The active text model runs on this machine or its network (only then may raw requests go to it). */
    boolean textModelLocal() { return "openai".equals(payloadProvider) && isLocalUrl(payloadUrl); }

    final List<TextModel> textModels = new ArrayList<>();
    String activeTextModel = "";

    Config(Preferences store) {
        this.store = store;
        decisionModel = get("decisionModel", decisionModel);
        typesafeKey = get("typesafeKey", typesafeKey);
        geminiKey = get("geminiKey", geminiKey);
        geminiDecisionModel = get("geminiDecisionModel", geminiDecisionModel);
        layaUrl = get("layaUrl", layaUrl);
        layaKey = get("layaKey", layaKey);
        payloadProvider = get("payloadProvider", payloadProvider);
        payloadModel = get("payloadModel", payloadModel);
        payloadUrl = get("payloadUrl", payloadUrl);
        payloadKey = get("payloadKey", payloadKey);
        payloadSendRaw = getBool("payloadSendRaw", payloadSendRaw);
        payloadRefine = getBool("payloadRefine", payloadRefine);
        payloadPrompt = get("payloadPrompt", payloadPrompt);
        refinePrompt = get("refinePrompt", refinePrompt);
        featurePrompt = get("featurePrompt", featurePrompt);
        resultsDir = get("resultsDir", resultsDir);
        loadTextModels();
    }

    /** A copy that uses another text model, for testing it without touching the live settings. */
    Config withTextModel(TextModel t) {
        Config c = new Config(store);
        c.decisionModel = decisionModel;
        c.payloadSendRaw = payloadSendRaw;
        c.payloadRefine = payloadRefine;
        c.payloadProvider = t.provider(); c.payloadModel = t.model(); c.payloadUrl = t.url(); c.payloadKey = t.key();
        return c;
    }

    private void loadTextModels() {
        textModels.clear();
        try {
            Object o = Json.parse(get("textModels", "[]"));
            if (o instanceof List<?> l)
                for (Object x : l)
                    if (x instanceof Map<?, ?> m && m.get("name") != null)
                        textModels.add(new TextModel(str(m.get("name")), str(m.get("provider")), str(m.get("model")),
                                str(m.get("url")), str(m.get("key"))));
        } catch (RuntimeException ignored) {
        }
        if (textModels.isEmpty())             // settings from before saved models: they become the first one
            textModels.add(new TextModel(payloadModel, payloadProvider, payloadModel, payloadUrl, payloadKey));
        activeTextModel = get("activeTextModel", textModels.get(0).name());
        useTextModel(activeTextModel);
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    TextModel textModel(String name) {
        for (TextModel t : textModels) if (t.name().equals(name)) return t;
        return null;
    }

    /** Make a saved model the active one: the payload fields the rest of FirstPick reads are set from it. */
    void useTextModel(String name) {
        TextModel t = textModel(name);
        if (t == null) t = textModels.get(0);
        activeTextModel = t.name();
        payloadProvider = t.provider();
        payloadModel = t.model();
        payloadUrl = t.url();
        payloadKey = t.key();
    }

    /** Add a model, or replace the one with the same name (or the one being renamed from `oldName`). */
    void putTextModel(String oldName, TextModel t) {
        int at = -1;
        for (int i = 0; i < textModels.size(); i++)
            if (textModels.get(i).name().equals(oldName == null ? t.name() : oldName)) at = i;
        textModels.removeIf(x -> x.name().equals(t.name()) || x.name().equals(oldName));
        if (at >= 0 && at <= textModels.size()) textModels.add(at, t); else textModels.add(t);
        if (oldName != null && oldName.equals(activeTextModel)) activeTextModel = t.name();
    }

    void removeTextModel(String name) {
        if (textModels.size() <= 1) return;   // always keep one
        textModels.removeIf(t -> t.name().equals(name));
        if (name.equals(activeTextModel)) useTextModel(textModels.get(0).name());
    }

    private String get(String key, String fallback) {
        try {
            String v = store.getString("firstpick." + key);
            return v == null || v.isEmpty() ? fallback : v;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private boolean getBool(String key, boolean fallback) {
        try {
            String v = store.getString("firstpick." + key);
            return v == null || v.isEmpty() ? fallback : v.equals("true");
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    void save() {
        set("decisionModel", decisionModel);
        set("typesafeKey", typesafeKey);
        set("geminiKey", geminiKey);
        set("geminiDecisionModel", geminiDecisionModel);
        set("layaUrl", layaUrl);
        set("layaKey", layaKey);
        set("payloadProvider", payloadProvider);
        set("payloadModel", payloadModel);
        set("payloadUrl", payloadUrl);
        set("payloadKey", payloadKey);
        set("payloadSendRaw", payloadSendRaw ? "true" : "false");
        set("payloadRefine", payloadRefine ? "true" : "false");
        set("payloadPrompt", payloadPrompt);
        set("refinePrompt", refinePrompt);
        set("featurePrompt", featurePrompt);
        set("resultsDir", resultsDir);
        List<Map<String, Object>> list = new ArrayList<>();
        for (TextModel t : textModels) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", t.name()); m.put("provider", t.provider()); m.put("model", t.model());
            m.put("url", t.url()); m.put("key", t.key());
            list.add(m);
        }
        set("textModels", Json.write(list));
        set("activeTextModel", activeTextModel);
    }

    private void set(String key, String value) {
        try {
            store.setString("firstpick." + key, value == null ? "" : value);
        } catch (RuntimeException ignored) {
        }
    }

    static final String DEFAULT_PROMPT = resource("/payload_prompt.txt", """
            You are helping a penetration tester during AUTHORISED testing of a deliberately vulnerable practice
            lab or a target they may test. Focus on BUG only. Non-destructive, read-only proofs; at most 8 items.
            Use only the parameter names in PARAMS_IN_REQUEST. Return only JSON:
            {"payloads": [{"where": "<parameter>", "input": "<text>", "why": "<what a vulnerable server would do>"}]}

            BUG: $bug
            PARAMS_IN_REQUEST: $params
            REQUEST: $request""");

    static final String DEFAULT_REFINE = resource("/refine_prompt.txt", """
            You are reviewing candidate test inputs for an AUTHORISED penetration test of a deliberately vulnerable
            practice lab, or a target the tester may test. You are NOT sending anything and NOT attacking. Using the
            request and response context, keep only the candidates most likely to reveal BUG, fix obvious syntax,
            remove duplicates, drop anything destructive or out of scope, and keep at most 8. Use only the parameter
            names in PARAMS_IN_REQUEST. Return only JSON, same schema as the candidates:
            {"payloads": [{"where": "<parameter>", "input": "<text>", "why": "<what a vulnerable server would do>"}]}

            BUG: $bug
            PARAMS_IN_REQUEST: $params
            REQUEST: $request
            CANDIDATES: $candidates""");

    static final String DEFAULT_FEATURE = resource("/feature_prompt.txt", """
            You are helping a penetration tester during AUTHORISED testing. Describe how this feature works, then list
            at most 10 non-destructive business-logic test cases for it, using only the requests given. Return only JSON:
            {"flow": "<how it works>", "tests": [{"title": "", "idea": "", "steps": [""], "expect": "<what a secure app does>",
             "uses": ["METHOD /path"], "risk": "high|medium|low"}]}

            FEATURE: $feature
            REQUESTS (in order sent):
            $requests""");

    /** Sorts the endpoints the path rules can't place into features: one text-model call for all of them. */
    static final String FEATURE_LABEL = resource("/feature_label_prompt.txt", """
            Sort these web app endpoints into app features. Features ("name: what it covers"):
            $features

            Endpoints ("id | METHOD | path | parameter names"):
            $endpoints

            Use each feature name exactly, or "Other" if none fits. Answer with JSON only:
            {"features": {"<id>": "<feature name>"}}""");

    private static String resource(String path, String fallback) {
        try (java.io.InputStream in = Config.class.getResourceAsStream(path)) {
            if (in != null) return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
        return fallback;
    }

    String keyFor(String model) {
        return switch (model) {
            case "jev" -> typesafeKey;
            case "gemini" -> geminiKey;
            case "laya" -> layaKey;        // optional: blank if laya-serve runs without LAYA_API_KEY
            default -> "";
        };
    }
}
