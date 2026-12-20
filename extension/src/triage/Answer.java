package triage;

import java.util.Map;

/** One model answer. A yes/no question fills pTrue; a choice question fills choice + probs. */
record Answer(String type, double pTrue, String choice, Map<String, Double> probs) {
    static Answer noul(double p) { return new Answer("noul", p, null, Map.of()); }

    static Answer choice(String c, Map<String, Double> probs) { return new Answer("choice", 0, c, probs); }

    double prob(String option) { return probs.getOrDefault(option, 0.0); }
}
