package triage;

import burp.api.montoya.persistence.Preferences;

import java.io.File;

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
