package triage;

import burp.api.montoya.http.message.HttpHeader;
import burp.api.montoya.http.message.params.HttpParameterType;
import burp.api.montoya.http.message.params.ParsedHttpParameter;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;

import java.util.*;
import java.util.regex.Pattern;

/** Turns a Burp request/response into the small, cleaned picture we send to a model, and finds the id-like values.
 *  Secrets are removed by code here, before anything leaves Burp. */
final class Analyze {
    record Param(String where, String name, String value) {}

    record Id(String where, String name, String kind) {}

    /** What we read from one request. Cookies and auth headers are noted but never sent. */
    record Req(String method, String path, List<Param> params, boolean loggedIn, boolean upload,
               boolean xmlBody, int status, String respCtype, String respBody, String host) {}

    private static final Pattern UUID = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER_FILE = Pattern.compile("^\\d+(\\.[a-z0-9]{1,5})?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEXISH = Pattern.compile("^[0-9a-f]{16,}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern VERSION = Pattern.compile("^v\\d+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAMEISH = Pattern.compile("^[\\w.@+-]{2,64}$");
    static final Pattern SECRET_NAME = Pattern.compile(
            "(pass(word|wd)?|pwd|secret|token|csrf|xsrf|session|sessid|api[-_]?key|apikey|auth|otp|jwt|cvv|card)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern JWT = Pattern.compile("eyJ[\\w-]{8,}\\.[\\w-]{8,}\\.[\\w-]*");
    private static final Pattern URL_HOST = Pattern.compile("(?i)\\b([a-z][a-z0-9+.-]*://)[^/\\s:\"'<>?#]+(?:@[^/\\s:\"'<>?#]+)?");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.-]+");
    private static final Pattern NAMED_SECRET = Pattern.compile(
            "(?i)([\\w-]*(?:pass(?:word|wd)?|pwd|secret|token|csrf|api[\\s_-]?key|session|otp|cvv)[\\w-]*\\s*(?:[:=]|\\bis\\b)\\s*[\"']?)([^\\s\"'<>,;&}]{3,})");
    private static final Pattern LONG_RANDOM = Pattern.compile("\\b(?=[A-Za-z0-9_-]*\\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{24,}\\b");
    private static final Pattern UUID_ANY = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAGS = Pattern.compile("(?is)<(script|style|svg|head)\\b.*?</\\1>");

    static Req read(HttpRequest req, HttpResponse resp) {
        String ctype = header(req.headers(), "content-type").toLowerCase();
        List<Param> params = new ArrayList<>();
        for (ParsedHttpParameter p : req.parameters()) {
            String where = switch (p.type()) {
                case URL -> "query";
                case COOKIE -> "cookie";
                case XML, XML_ATTRIBUTE -> "xml";
                default -> "body";
            };
            params.add(new Param(where, p.name(), p.value()));
        }
        boolean loggedIn = req.hasHeader("Cookie") || req.hasHeader("Authorization");
        int status = resp != null ? resp.statusCode() : 0;
        String rc = resp != null ? header(resp.headers(), "content-type") : "";
        String body = resp != null ? resp.bodyToString() : "";
        return new Req(req.method(), req.pathWithoutQuery(), params, loggedIn,
                ctype.contains("multipart/form-data"), ctype.contains("xml"),
                status, rc, body, req.httpService().host());
    }

    static String header(List<HttpHeader> headers, String name) {
        for (HttpHeader h : headers) if (h.name().equalsIgnoreCase(name)) return h.value();
        return "";
    }

    static String idKind(String value) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty() || v.length() > 100) return null;
        if (NUMBER_FILE.matcher(v).matches()) return "number";
        if (UUID.matcher(v).matches() || HEXISH.matcher(v).matches()) return "random";
        if (NAMEISH.matcher(v).matches()) return "name";
        return null;
    }

    static List<Id> ids(Req r) {
        List<Id> out = new ArrayList<>();
        for (String seg : r.path().split("/")) {
            String k = idKind(seg);
            if (("number".equals(k) || "random".equals(k)) && !VERSION.matcher(seg).matches())
                out.add(new Id("path", seg, k));
        }
        for (Param p : r.params()) {
            String k = idKind(p.value());
            if (k != null && !p.where().equals("cookie") && !SECRET_NAME.matcher(p.name()).find())
                out.add(new Id(p.where(), p.name(), k));
        }
        return out;
    }

    /** Parameters a tester could change (passwords and CSRF tokens left out). */
    static List<Param> inputs(Req r) {
        List<Param> out = new ArrayList<>();
        for (Param p : r.params()) if (!p.where().equals("cookie") && !SECRET_NAME.matcher(p.name()).find()) out.add(p);
        return out;
    }

    // ---- redaction ----
    static String cleanText(String text) {
        if (text == null) return "";
        text = JWT.matcher(text).replaceAll("[token]");
        text = URL_HOST.matcher(text).replaceAll("$1[host]");
        text = EMAIL.matcher(text).replaceAll("[email]");
        text = NAMED_SECRET.matcher(text).replaceAll("$1[secret]");
        StringBuilder b = new StringBuilder();
        var m = LONG_RANDOM.matcher(text);
        while (m.find()) m.appendReplacement(b, UUID_ANY.matcher(m.group()).matches() ? "[id]" : "[secret]");
        m.appendTail(b);
        return b.toString();
    }

    static String cleanValue(String name, String value) {
        return SECRET_NAME.matcher(name).find() ? "[secret]" : trim(cleanText(value), 120);
    }

    static String pageText(String body, String host, int limit) {
        if (body == null) return "";
        if (host != null && !host.isEmpty()) body = body.replace(host, "[host]");
        body = TAGS.matcher(body).replaceAll(" ");
        body = body.replaceAll("<[^>]+>", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"");
        return trim(cleanText(body.replaceAll("\\s+", " ").trim()), limit);
    }

    private static String trim(String s, int n) { return s.length() > n ? s.substring(0, n) : s; }

    /** Exactly what leaves this computer for the model. No cookies, no auth headers, no host name. */
    static Map<String, Object> modelView(Req r, List<Id> ids, int bodyLimit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("method", r.method());
        view.put("path", cleanText(r.path()));
        List<Object> ps = new ArrayList<>();
        int n = 0;
        for (Param p : r.params()) {
            if (n++ >= 30) break;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("in", p.where());
            one.put("name", p.name());
            one.put("value", cleanValue(p.name(), p.value()));
            ps.add(one);
        }
        view.put("parameters", ps);
        List<Object> idList = new ArrayList<>();
        for (Id id : ids) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("in", id.where());
            one.put("name", cleanValue("", id.name()));
            one.put("type", id.kind());
            idList.add(one);
        }
        view.put("values_that_look_like_ids", idList);
        view.put("sent_a_cookie_or_login_header", r.loggedIn());
        view.put("response_status", r.status() == 0 ? null : r.status());
        view.put("response_text", pageText(r.respBody(), r.host(), bodyLimit));
        return view;
    }
}
