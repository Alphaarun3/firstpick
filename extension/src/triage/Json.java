package triage;

import java.util.*;

/** Just enough JSON to talk to our own local agent, so the extension needs no extra library. */
final class Json {
    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    static String quote(String v) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : v.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || Character.isSurrogate(c)) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** Objects become Map, arrays List, numbers Double. */
    static Object parse(String text) {
        Json p = new Json(text);
        Object v = p.value();
        p.space();
        if (p.i != text.length()) throw p.bad();
        return v;
    }

    private IllegalArgumentException bad() { return new IllegalArgumentException("unexpected answer from the agent"); }

    private void space() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }

    private char next() { if (i >= s.length()) throw bad(); return s.charAt(i++); }

    private boolean take(char c) {
        space();
        if (i < s.length() && s.charAt(i) == c) { i++; return true; }
        return false;
    }

    private void need(char c) { if (!take(c)) throw bad(); }

    private Object value() {
        space();
        if (take('{')) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (take('}')) return m;
            do { need('"'); String k = string(); need(':'); m.put(k, value()); } while (take(','));
            need('}');
            return m;
        }
        if (take('[')) {
            List<Object> l = new ArrayList<>();
            if (take(']')) return l;
            do l.add(value()); while (take(','));
            need(']');
            return l;
        }
        if (take('"')) return string();
        int from = i;
        while (i < s.length() && ",]} \n\r\t".indexOf(s.charAt(i)) < 0) i++;
        String w = s.substring(from, i);
        return switch (w) {
            case "true" -> true;
            case "false" -> false;
            case "null" -> null;
            default -> { try { yield Double.valueOf(w); } catch (NumberFormatException e) { throw bad(); } }
        };
    }

    private String string() {
        StringBuilder b = new StringBuilder();
        for (char c = next(); c != '"'; c = next()) {
            if (c != '\\') { b.append(c); continue; }
            char e = next();
            switch (e) {
                case 'n' -> b.append('\n');
                case 't' -> b.append('\t');
                case 'r' -> b.append('\r');
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'u' -> {
                    if (i + 4 > s.length()) throw bad();
                    b.append((char) Integer.parseInt(s.substring(i, i += 4), 16));
                }
                default -> b.append(e);
            }
        }
        return b.toString();
    }

    /** Serialise Map/List/String/Number/Boolean/null to JSON. Used to build request bodies. */
    static String write(Object o) {
        StringBuilder b = new StringBuilder();
        write(o, b);
        return b.toString();
    }

    private static void write(Object o, StringBuilder b) {
        if (o == null) b.append("null");
        else if (o instanceof String s) b.append(quote(s));
        else if (o instanceof Map<?, ?> m) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append(quote(String.valueOf(e.getKey()))).append(':');
                write(e.getValue(), b);
            }
            b.append('}');
        } else if (o instanceof List<?> l) {
            b.append('[');
            boolean first = true;
            for (Object x : l) {
                if (!first) b.append(',');
                first = false;
                write(x, b);
            }
            b.append(']');
        } else if (o instanceof Boolean || o instanceof Number) b.append(o.toString());
        else b.append(quote(o.toString()));
    }
}
