package triage;

import java.util.*;

/** Step 4: the answers become a score for each bug type, then a bucket. A score is how well the request fits that
 *  test, not the chance a bug exists. The numbers are a first guess, the same as the Python version. */
final class Score {
    record Test(String name, double score, String bucket, String why) {}

    static final double TEST_NOW = 0.45, TEST_LATER = 0.15, SQL_ONLY_IDS = 0.5;
    private static final Map<String, Double> ACTION = Map.of("delete", 1.0, "change", 0.95, "read", 0.85);
    private static final Map<String, Double> IDW = Map.of("number", 1.0, "name", 0.95, "random", 0.85);

    private record Rule(String question, String why, double weight) {}

    // bug type -> which question drives it, what "yes" means, and how far it waits behind the serious ones.
    private static final LinkedHashMap<String, Rule> FROM = new LinkedHashMap<>();
    static {
        FROM.put("SQL injection", new Rule("db_lookup", "a value is used in a database lookup", 0.85));
        FROM.put("SSRF", new Rule("fetches_url", "the server calls an address from the request", 1.0));
        FROM.put("Command injection", new Rule("runs_command", "the server seems to run a system tool with a value", 1.0));
        FROM.put("Path traversal", new Rule("opens_file", "a value names a file the server opens", 0.9));
        FROM.put("Template injection (SSTI)", new Rule("fills_template", "user text is rendered as a template", 0.9));
        FROM.put("Open redirect", new Rule("sends_browser_on", "a value decides the next page", 0.6));
        FROM.put("XSS (stored)", new Rule("shown_to_others", "saved text is shown to other people", 0.75));
        FROM.put("Broken access control", new Rule("staff_only", "looks like a staff-only function", 0.95));
    }

    static String bucket(double s) { return s >= TEST_NOW ? "test now" : s >= TEST_LATER ? "later" : "skip"; }

    private static double idor(Map<String, Answer> a, List<String> idKinds) {
        Answer acts = a.get("action");
        double total = acts.probs().values().stream().mapToDouble(Double::doubleValue).sum();
        double action = total == 0 ? 0.85 : acts.probs().entrySet().stream()
                .mapToDouble(e -> ACTION.getOrDefault(e.getKey(), 0.85) * e.getValue()).sum() / total;
        double kind = idKinds.stream().mapToDouble(k -> IDW.getOrDefault(k, 0.0)).max().orElse(0.0);
        return a.get("owner").prob("one_user") * a.get("picks_object").pTrue() * action
                * (0.6 + 0.4 * a.get("private_data").pTrue()) * kind;
    }

    /** Every bug type that reaches "later" or higher, best first. `fromCode` are the ones code decided without a model. */
    static List<Test> tests(Map<String, Answer> a, List<String> idKinds, List<Test> fromCode, boolean hasText) {
        List<Test> out = new ArrayList<>(fromCode);
        if (a.containsKey("owner")) {
            String verb = switch (a.get("action").choice() == null ? "" : a.get("action").choice()) {
                case "read" -> "reads"; case "change" -> "changes"; case "delete" -> "deletes"; default -> "uses"; };
            out.add(new Test("IDOR", idor(a, idKinds), "", "an ID picks one user's data, and the request " + verb + " it"));
        }
        for (var e : FROM.entrySet()) {
            Rule r = e.getValue();
            if (!a.containsKey(r.question())) continue;
            double w = r.weight();
            if (e.getKey().equals("SQL injection") && !hasText) w *= SQL_ONLY_IDS;
            out.add(new Test(e.getKey(), a.get(r.question()).pTrue() * w, "", r.why()));
        }
        List<Test> ranked = new ArrayList<>();
        for (Test t : out) {
            double s = Math.round(t.score() * 100) / 100.0;
            String b = bucket(s);
            if (!b.equals("skip")) ranked.add(new Test(t.name(), s, b, t.why()));
        }
        ranked.sort(Comparator.comparingDouble(Test::score).reversed());
        return ranked;
    }
}
