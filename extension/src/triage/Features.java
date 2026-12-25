package triage;

import java.util.*;
import java.util.regex.Pattern;

/** Groups endpoints into app features (Dashboard, Change password, Add funds, Transactions...) so a tester can work
 *  feature by feature. Code rules on the path and parameter names decide first; only an endpoint they can't place
 *  gets one extra multiple-choice question in the same model call it already makes (no extra request). */
final class Features {
    static final String OTHER = "Other";
    static final String STATIC = "Static files";     // set by the code rule, never offered to the model

    /** Feature -> what it covers. Order matters: the first rule that matches wins, so specific ones come first. */
    static final LinkedHashMap<String, String> ALL = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Pattern> PATH_RULES = new LinkedHashMap<>();
    private static final Map<String, Pattern> PARAM_RULES = new HashMap<>();

    /** Whole words only, split on / _ - . and camelCase, so "addFunds", "add-funds" and "add_funds" all match. */
    private static Pattern words(List<?> alternatives) {
        String alt = String.join("|", alternatives.stream().map(w -> Pattern.quote(String.valueOf(w))).toList());
        return Pattern.compile("(^| )(" + alt + ")s?( |$)");   // s?: "wallets", Juice Shop's "Addresss"
    }

    /** The rules live in triage/features.json, shared with the Python package so both group the same way. */
    static {
        String text;
        try (java.io.InputStream in = Features.class.getResourceAsStream("/features.json")) {
            text = in == null ? null : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            text = null;
        }
        if (text != null && Json.parse(text) instanceof Map<?, ?> root && root.get("rules") instanceof List<?> rules)
            for (Object o : rules) {
                if (!(o instanceof Map<?, ?> r)) continue;
                String f = String.valueOf(r.get("feature"));
                ALL.put(f, String.valueOf(r.get("covers")));
                if (r.get("path") instanceof List<?> pw && !pw.isEmpty()) PATH_RULES.put(f, words(pw));
                if (r.get("params") instanceof List<?> qw && !qw.isEmpty()) PARAM_RULES.put(f, words(qw));
            }
        ALL.put(OTHER, "anything else");   // no rules file: everything is Other, and the model is asked
        // STATIC is not in ALL: the code rule sets it, the model is never offered it, and it sorts last.
    }

    /** Normalise a path or name to lower-case words: "/rest/user/changePassword" -> "rest user change password". */
    static String wordsOf(String s) {
        if (s == null) return "";
        String w = s.replaceAll("\\?.*$", "")
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replaceAll("[^A-Za-z0-9]+", " ")
                .toLowerCase(Locale.ROOT).trim();
        return w.replaceAll(" +", " ");
    }

    /** The feature the code rules give, or null when they can't tell. Path decides first, then parameter names. */
    static String byRules(String path, Collection<String> paramNames) {
        String p = wordsOf(path);
        // Read the path from its last segment back: "/api/account/transactions" is Transactions, not Profile.
        String[] segs = path == null ? new String[0] : path.replaceAll("\\?.*$", "").split("/");
        for (int i = segs.length - 1; i >= 0; i--) {
            String seg = wordsOf(segs[i]);
            if (seg.isEmpty() || seg.matches("\\d+|v\\d+|api|rest|[0-9a-f-]{16,}")) continue;
            for (var e : PATH_RULES.entrySet()) if (e.getValue().matcher(seg).find()) return e.getKey();
        }
        String names = paramNames == null ? "" : String.join(" ", paramNames.stream().map(Features::wordsOf).toList());
        // "password" in the body with "new"/"current" beside it is a change; alone it is a login.
        for (var e : PARAM_RULES.entrySet())
            if (e.getKey().equals("Change password") && e.getValue().matcher(names).find()) return e.getKey();
        for (String f : ALL.keySet()) {
            Pattern pr = PARAM_RULES.get(f);
            if (pr != null && !f.equals("Change password") && pr.matcher(names).find()) return f;
        }
        if (p.isEmpty()) return "Dashboard";
        return null;
    }

    /** One choice question for an endpoint the rules couldn't place. Asked in the same model call as the others. */
    static Map<String, Object> question() {
        Map<String, String> options = new LinkedHashMap<>();
        ALL.forEach((f, covers) -> options.put(key(f), f + ": " + covers + "."));
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("type", "choice");
        q.put("instructions", "Which feature of the web application does this request belong to?");
        q.put("criteria", options);
        return q;
    }

    /** The model's pick, or Other when it is less than half sure: a wrong group hides an endpoint, Other doesn't. */
    static String fromAnswer(Answer a) {
        if (a == null || a.choice() == null) return OTHER;
        return a.prob(a.choice()) < 0.5 ? OTHER : fromKey(a.choice());
    }

    /** Model answers use option keys; map one back to the feature name. */
    static String fromKey(String k) {
        for (String f : ALL.keySet()) if (key(f).equals(k)) return f;
        return OTHER;
    }

    static String key(String feature) { return wordsOf(feature).replace(' ', '_'); }
}
