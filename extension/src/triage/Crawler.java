package triage;

import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A small crawler for Burp Community, which has no crawler of its own.
 *
 *  Rules it never breaks: only GET requests, only URLs in Burp's target scope, a wait between requests, a page
 *  limit, and no link whose words say it changes something (logout, delete, change, update, send…).
 *
 *  Where it finds pages: HTML (links, scripts, GET forms filled with harmless values, refresh, base href), redirects,
 *  robots.txt, sitemap.xml, OpenAPI/Swagger files (probed at the usual places), and JavaScript, JSON and source maps:
 *  quoted absolute paths ("/api/x"), API-looking relative paths ("rest/x"), script chunks ("chunk-12.js") and
 *  sourceMappingURL. Endpoints it learns about but must not GET (POST in a spec, POST forms, GET answered 405) are
 *  listed, never requested. Pages answering 404/405/410/501 aren't kept for ranking. Numbered or ID-like path
 *  segments count as one page shape, so /product/1…/product/500 can't use up the page limit.
 *
 *  It doesn't run JavaScript, so browsing the app yourself still finds more. Burp-free, so it can be tested. */
final class Crawler {

    /** One fetched page. payload is whatever the fetcher wants kept (in Burp, the HttpRequestResponse). */
    record Page(String url, int status, String contentType, String location, String body, Object payload) {}

    interface Fetcher { Page get(String url) throws Exception; }

    interface Listener {
        /** keep: worth ranking (not a 404/405/410/501). */
        void fetched(Page p, boolean keep, int done, int queued);
        default void skipped(String url, String why) {}
    }

    record Limits(int maxPages, int maxDepth, long delayMs, int variantsPerShape) {
        static Limits defaults() { return new Limits(300, 6, 250, 3); }
    }

    /** notRequested: "METHOD url  (why)" for endpoints found but not fetched. authFailures: 401/403 answers. */
    record Result(int fetched, int kept, int found, int skippedRisky, int errors, boolean stopped,
                  List<String> notRequested, int authFailures) {}

    /** Words that mean a GET may change something. A path or query containing one as a word is never requested.
     *  Words are split at / - _ . ? = & and camelCase, so "dropdown.js" or "/address" are fine but "deleteUser",
     *  "/rest/user/change-password" and "?action=remove" are skipped. */
    static final Set<String> RISKY_WORDS = Set.of(
            "logout", "signout", "logoff", "delete", "del", "remove", "destroy", "drop", "purge", "wipe", "erase", "clear",
            "unsubscribe", "deactivate", "disable", "enable", "reset", "revoke", "cancel", "kill", "shutdown", "restart",
            "reboot", "ban", "block", "unblock", "confirm", "approve", "reject", "transfer", "pay", "payment", "checkout",
            "buy", "purchase", "refund", "withdraw", "deposit", "change", "update", "edit", "modify", "create", "add",
            "insert", "toggle", "vote", "like", "unlike", "follow", "unfollow", "send", "invite", "share", "save",
            "submit", "set", "upload", "import", "mark", "archive", "restore", "rename", "move", "copy", "install",
            "uninstall", "execute", "exec", "run", "trigger", "subscribe", "register", "signup", "join", "leave", "close",
            "lock", "unlock", "grant", "promote", "demote", "impersonate");
    private static final Set<List<String>> RISKY_PAIRS = Set.of(List.of("log", "out"), List.of("sign", "out"),
            List.of("log", "off"), List.of("sign", "up"));

    /** Files with nothing to rank or follow. Never fetched. (.js and .map are fetched: they name the API.) */
    static final Pattern STATIC = Pattern.compile(
            "(?i).*\\.(png|jpe?g|gif|svg|ico|webp|avif|bmp|tiff?|css|woff2?|ttf|otf|eot|mp[34]|webm|avi|mov|m4a|wav|ogg|"
            + "pdf|zip|gz|tgz|tar|7z|rar|exe|dmg|iso|apk|wasm|docx?|xlsx?|pptx?)$");

    /** Where API descriptions usually live; each is one GET, and a 404 costs nothing in ranking. */
    static final List<String> PROBES = List.of("/robots.txt", "/sitemap.xml", "/swagger.json", "/openapi.json",
            "/api-docs", "/v2/api-docs", "/v3/api-docs", "/swagger/v1/swagger.json", "/api/swagger.json",
            "/api/openapi.json", "/api/v1/openapi.json");

    private static final String Q = "[\"'`]", QE = "\\\\?[\"'`]";          // QE: a closing quote, maybe JSON-escaped
    private static final Pattern ATTR = Pattern.compile(
            "(?i)\\b(?:href|src|data-url|data-src)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>\"']+))");
    private static final Pattern FORM = Pattern.compile("(?is)<form\\b([^>]*)>(.*?)</form>");
    private static final Pattern FIELD = Pattern.compile("(?is)<(input|select|textarea)\\b([^>]*)>");
    private static final Pattern BASE = Pattern.compile("(?i)<base\\b[^>]*href\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern REFRESH = Pattern.compile("(?i)http-equiv\\s*=\\s*[\"']?refresh[^>]*url\\s*=\\s*([^\"'>\\s]+)");
    private static final Pattern QUOTED_PATH = Pattern.compile(
            Q + "(/[A-Za-z0-9_\\-./~%]*[A-Za-z][A-Za-z0-9_\\-./~%]*(?:\\?[A-Za-z0-9_\\-.~%=&]*)?)" + QE);
    private static final Pattern REL_API = Pattern.compile(
            Q + "((?:api|rest|graphql|services?|ajax|rpc|auth|internal|backend|ws|v[0-9]{1,2})/[A-Za-z0-9_\\-./~%]*"
            + "(?:\\?[A-Za-z0-9_\\-.~%=&]*)?)" + QE);
    private static final Pattern CHUNK = Pattern.compile(Q + "((?:[A-Za-z0-9_\\-.]+/)*[A-Za-z0-9_\\-.]+\\.(?:m?js|map))" + QE);
    private static final Pattern SOURCE_MAP = Pattern.compile("//[#@]\\s*sourceMappingURL=([^\\s'\"]+)");
    private static final Pattern ABSOLUTE = Pattern.compile("https?://[A-Za-z0-9.\\-]+(?::\\d+)?(?:/[A-Za-z0-9_\\-./~%]*)?(?:\\?[A-Za-z0-9_\\-.~%=&]*)?");
    private static final Pattern ROBOTS = Pattern.compile("(?im)^\\s*(?:dis)?allow\\s*:\\s*(\\S+)");
    private static final Pattern ROBOTS_MAP = Pattern.compile("(?im)^\\s*sitemap\\s*:\\s*(\\S+)");
    private static final Pattern SITEMAP = Pattern.compile("(?i)<loc>\\s*([^<\\s]+)\\s*</loc>");
    private static final Pattern ATTR_IN_TAG = Pattern.compile("(?i)\\b([a-z-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>\"']+))");
    static final int MAX_BODY = 8_000_000;                      // big bundles hold most API paths: read up to 8 MB

    /** Links found on a page: GET-able ones, and ones that must not be requested ("METHOD url  (why)"). */
    record Links(List<String> get, List<String> other, Set<String> block) {
        Links(List<String> get, List<String> other) { this(get, other, blockOf(get, other)); }
    }

    /** Endpoints that must never be fetched with GET: listed as non-GET here, with no GET form of their own. */
    private static Set<String> blockOf(List<String> get, List<String> other) {
        Set<String> gets = new HashSet<>();
        for (String g : get) { String u = normalise(g); if (u != null) gets.add(u.replaceAll("\\?.*$", "")); }
        Set<String> block = new HashSet<>();
        for (String o : other) {
            String u = urlOf(o);
            if (u != null && (o.contains("(form") || !gets.contains(u))) block.add(u);
        }
        return block;
    }

    private final Fetcher fetcher;
    private final Predicate<String> inScope;
    private final Limits limits;
    private final AtomicBoolean stop;
    private final Listener listener;

    Crawler(Fetcher fetcher, Predicate<String> inScope, Limits limits, AtomicBoolean stop, Listener listener) {
        this.fetcher = fetcher;
        this.inScope = inScope;
        this.limits = limits;
        this.stop = stop;
        this.listener = listener;
    }

    /** Crawl from the start URLs. already: pages seen before (URL → body), read for links but not fetched again. */
    Result run(List<String> starts, Map<String, String> already) {
        Deque<Object[]> queue = new ArrayDeque<>();            // {url, depth, fromGuess}
        Set<String> seen = new HashSet<>();
        Map<String, Integer> shapes = new HashMap<>();
        Set<String> notRequested = new LinkedHashSet<>();
        Set<String> noGet = new HashSet<>();                    // POST forms, password forms, non-GET API paths
        int[] risky = {0};
        Offer offer = (url, depth, guess) -> {
            String u = normalise(url);
            if (u == null || depth > limits.maxDepth()) return;
            if (noGet.contains(key(u.replaceAll("\\?.*$", "")))) return;
            if (!seen.add(key(u))) return;
            if (STATIC.matcher(pathOf(u)).matches()) return;
            if (risky(u)) { risky[0]++; listener.skipped(u, "looks like it changes something"); return; }
            if (!inScope.test(u)) return;
            if (shapes.merge(shape(u), 1, Integer::sum) > limits.variantsPerShape()) return;
            queue.add(new Object[]{u, depth, guess});
        };
        Map<String, String> mined = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : already.entrySet()) {
            String u = normalise(e.getKey());
            if (u == null) continue;
            seen.add(key(u));
            shapes.merge(shape(u), 1, Integer::sum);
            mined.put(u, e.getValue());
        }
        for (Map.Entry<String, String> e : mined.entrySet()) {
            Links l = links(e.getKey(), "", e.getValue());
            noGet.addAll(l.block());
            for (String link : l.get()) offer.add(link, 1, true);
            addOther(l.other(), notRequested);
        }
        Set<String> origins = new LinkedHashSet<>();
        for (String s : starts) {
            offer.add(s, 0, false);
            String o = origin(s);
            if (o != null) origins.add(o);
        }
        for (String o : origins) for (String p : PROBES) offer.add(o + p, 1, true);

        int fetched = 0, kept = 0, errors = 0, auth = 0;
        while (!queue.isEmpty() && fetched < limits.maxPages() && !stop.get()) {
            Object[] next = queue.poll();
            String url = (String) next[0];
            int depth = (Integer) next[1];
            boolean guess = (Boolean) next[2];
            Page p;
            try {
                p = fetcher.get(url);
            } catch (Exception e) {
                errors++;
                continue;
            } finally {
                fetched++;
            }
            if (p == null) continue;
            int s = p.status();
            boolean keep = s != 404 && s != 405 && s != 410 && s != 501;
            if (keep) kept++;
            if (s == 401 || s == 403) auth++;
            if (s == 405) notRequested.add("?    " + url + "  (GET not allowed: probably POST or PUT)");
            listener.fetched(p, keep, fetched, queue.size());
            if (p.location() != null && !p.location().isBlank()) offer.add(resolve(url, p.location()), depth, false);
            if (s < 400) {
                Links l = links(url, p.contentType(), p.body());
                noGet.addAll(l.block());
                for (String link : l.get()) offer.add(link, depth + 1, guess);
                addOther(l.other(), notRequested);
            }
            if (limits.delayMs() > 0 && !queue.isEmpty())
                try { Thread.sleep(limits.delayMs()); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        List<String> other = new ArrayList<>();
        for (String o : notRequested) {                       // only in-scope ones are worth listing
            String u = urlOf(o);
            if (u != null && inScope.test(u)) other.add(o);
        }
        return new Result(fetched, kept, seen.size(), risky[0], errors, stop.get(), other, auth);
    }

    private interface Offer { void add(String url, int depth, boolean guess); }

    private static void addOther(List<String> found, Set<String> into) {
        for (String o : found) if (into.size() < 2000) into.add(o);
    }

    /** The URL in a "METHOD url  (why)" line, without its query. */
    static String urlOf(String line) {
        String u = normalise(line.replaceAll("^\\S+\\s+(\\S+).*$", "$1"));
        return u == null ? null : u.replaceAll("\\?.*$", "");
    }

    /** Every link a page names, made absolute. Nothing is checked here (scope, risk): run() does that. */
    static Links links(String base, String contentType, String body) {
        if (body == null || body.isEmpty()) return new Links(List.of(), List.of());
        String text = body.length() > MAX_BODY ? body.substring(0, MAX_BODY) : body;
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        String path = pathOf(base).toLowerCase(Locale.ROOT);
        String origin = origin(base);
        Set<String> out = new LinkedHashSet<>();
        List<String> other = new ArrayList<>();
        if (path.endsWith("/robots.txt")) {
            Matcher m = ROBOTS.matcher(text);
            while (m.find()) out.add(resolve(base, m.group(1).replaceAll("[*$].*$", "")));
            Matcher s = ROBOTS_MAP.matcher(text);
            while (s.find()) out.add(resolve(base, s.group(1)));
            return new Links(clean(out), other);
        }
        if (path.endsWith(".xml") || type.contains("xml")) {
            Matcher m = SITEMAP.matcher(text);
            while (m.find()) out.add(resolve(base, m.group(1).replace("&amp;", "&")));
        }
        String trimmed = text.stripLeading();
        if (trimmed.startsWith("{") && text.contains("\"paths\"") && (text.contains("\"openapi\"") || text.contains("\"swagger\"")))
            openApi(base, text, out, other);
        boolean html = type.contains("html") || trimmed.regionMatches(true, 0, "<!doctype html", 0, 14)
                || trimmed.regionMatches(true, 0, "<html", 0, 5);
        String root = origin == null ? base : origin + "/";
        if (html) {
            Matcher b = BASE.matcher(text);
            String pageBase = b.find() ? resolve(base, b.group(1)) : base;
            if (pageBase == null) pageBase = base;
            Matcher m = ATTR.matcher(text);
            while (m.find()) {
                String v = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
                out.add(resolve(pageBase, v.replace("&amp;", "&")));
            }
            Matcher r = REFRESH.matcher(text);
            while (r.find()) out.add(resolve(pageBase, r.group(1)));
            forms(pageBase, text, out, other);
            root = pageBase;
        }
        Matcher q = QUOTED_PATH.matcher(text);                  // "/api/Products" in JS, JSON, inline scripts, source maps
        while (q.find()) if (!q.group(1).startsWith("//")) out.add(resolve(base, q.group(1)));
        Matcher ra = REL_API.matcher(text);                     // "rest/products": relative to the app's root
        while (ra.find()) out.add(resolve(root, ra.group(1)));
        boolean script = html || type.contains("javascript") || type.contains("ecmascript") || path.endsWith(".js")
                || path.endsWith(".mjs") || path.endsWith(".map") || type.contains("json");
        if (script) {
            String dir = base.contains("/") ? base.substring(0, base.lastIndexOf('/') + 1) : base;
            Matcher c = CHUNK.matcher(text);                    // lazy-loaded chunks, next to the script that names them
            while (c.find()) if (!c.group(1).contains("//")) out.add(resolve(html ? root : dir, c.group(1)));
            Matcher sm = SOURCE_MAP.matcher(text);
            while (sm.find()) if (!sm.group(1).startsWith("data:")) out.add(resolve(base, sm.group(1)));
        }
        Matcher a = ABSOLUTE.matcher(text);
        while (a.find()) out.add(a.group());
        return new Links(clean(out), other);
    }

    /** GET forms become one URL with harmless values; other methods are listed, never sent. */
    private static void forms(String base, String html, Set<String> out, List<String> other) {
        Matcher f = FORM.matcher(html);
        while (f.find()) {
            Map<String, String> attrs = attrs(f.group(1));
            String method = attrs.getOrDefault("method", "get").trim().toUpperCase(Locale.ROOT);
            String action = resolve(base, attrs.getOrDefault("action", ""));
            if (action == null) action = base;
            if (!method.equals("GET")) { other.add(method + " " + action + "  (form)"); continue; }
            StringBuilder qs = new StringBuilder();
            boolean secret = false;
            int n = 0;
            Matcher in = FIELD.matcher(f.group(2));
            while (in.find() && n < 12) {
                Map<String, String> a = attrs(in.group(2));
                String name = a.get("name");
                String kind = a.getOrDefault("type", in.group(1)).toLowerCase(Locale.ROOT);
                if (kind.equals("password") || kind.equals("file")) { secret = true; break; }
                if (name == null || name.isBlank() || kind.equals("submit") || kind.equals("button") || kind.equals("reset")
                        || kind.equals("image")) continue;
                String v = a.get("value");
                if (v == null || v.isBlank() || !kind.equals("hidden")) v = switch (kind) {
                    case "number", "range" -> "1";
                    case "email" -> "test@example.com";
                    case "date" -> "2026-01-01";
                    case "checkbox", "radio" -> v == null || v.isBlank() ? "on" : v;
                    case "select" -> "1";
                    default -> "test";
                };
                qs.append(qs.length() == 0 ? "" : "&").append(enc(name)).append('=').append(enc(v));
                n++;
            }
            if (secret) { other.add("GET  " + action + "  (form with a password or file field: not sent)"); continue; }
            out.add(qs.length() == 0 ? action : action.replaceAll("\\?.*$", "") + "?" + qs);
        }
    }

    /** OpenAPI / Swagger JSON: GET paths are crawled (path parameters set to 1); other methods are listed only. */
    private static void openApi(String base, String text, Set<String> out, List<String> other) {
        Object doc;
        try { doc = Json.parse(text); } catch (RuntimeException e) { return; }
        if (!(doc instanceof Map<?, ?> d) || !(d.get("paths") instanceof Map<?, ?> paths)) return;
        String prefix = "";
        if (d.get("basePath") instanceof String bp) prefix = bp;
        if (d.get("servers") instanceof List<?> sv && !sv.isEmpty() && sv.get(0) instanceof Map<?, ?> s0 && s0.get("url") instanceof String su) {
            String r = resolve(base, su);
            String o = origin(base);
            if (r != null && o != null && r.startsWith(o)) prefix = pathOf(r);
        }
        prefix = prefix.replaceAll("/+$", "");
        for (Map.Entry<?, ?> e : paths.entrySet()) {
            String p = String.valueOf(e.getKey());
            if (!(e.getValue() instanceof Map<?, ?> ops)) continue;
            String filled = (prefix + (p.startsWith("/") ? p : "/" + p)).replaceAll("\\{[^}/]+}", "1");
            String url = resolve(base, filled);
            if (url == null) continue;
            for (Object m : ops.keySet()) {
                String method = String.valueOf(m).toUpperCase(Locale.ROOT);
                if (method.equals("GET")) out.add(url);
                else if (Set.of("POST", "PUT", "PATCH", "DELETE").contains(method)) other.add(method + " " + url + "  (API description)");
            }
        }
    }

    private static Map<String, String> attrs(String tag) {
        Map<String, String> m = new HashMap<>();
        Matcher a = ATTR_IN_TAG.matcher(tag);
        while (a.find()) m.put(a.group(1).toLowerCase(Locale.ROOT), a.group(2) != null ? a.group(2) : a.group(3) != null ? a.group(3) : a.group(4));
        return m;
    }

    private static String enc(String s) { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }

    private static List<String> clean(Set<String> in) {
        List<String> out = new ArrayList<>();
        for (String s : in) if (s != null) out.add(s);
        return out;
    }

    /** True when any word of the path or query says the GET may change something. */
    static boolean risky(String url) {
        String o = origin(url);
        String rest = o == null ? url : url.substring(o.length());
        try { rest = java.net.URLDecoder.decode(rest, java.nio.charset.StandardCharsets.UTF_8); } catch (RuntimeException ignored) { }
        String spaced = rest.replaceAll("([a-z0-9])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
        String[] words = spaced.split("[^a-z0-9]+");
        for (int i = 0; i < words.length; i++) {
            if (RISKY_WORDS.contains(words[i])) return true;
            if (i + 1 < words.length && RISKY_PAIRS.contains(List.of(words[i], words[i + 1]))) return true;
        }
        return false;
    }

    static String resolve(String base, String link) {
        if (link == null) return null;
        String l = link.trim().replace("\\/", "/");
        if (l.isEmpty() || l.startsWith("#") || l.startsWith("{") || l.contains("{{") || l.contains("${")) return null;
        String lower = l.toLowerCase(Locale.ROOT);
        if (lower.startsWith("javascript:") || lower.startsWith("mailto:") || lower.startsWith("tel:") || lower.startsWith("data:"))
            return null;
        try {
            return URI.create(base).resolve(l.replace(" ", "%20")).toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** http(s) only, no fragment, default ports dropped. Null if it isn't a usable URL. */
    static String normalise(String url) {
        if (url == null) return null;
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") || u.getHost() == null || u.getRawUserInfo() != null) return null;
            int port = u.getPort();
            if (port == 80 && scheme.equals("http") || port == 443 && scheme.equals("https")) port = -1;
            String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
            path = path.replaceAll("/{2,}", "/");
            return scheme + "://" + u.getHost().toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port) + path
                    + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
        } catch (Exception e) {
            return null;
        }
    }

    /** Same page: same path and the same parameter names (values ignored). */
    static String key(String url) {
        int q = url.indexOf('?');
        if (q < 0) return url;
        return url.substring(0, q) + "?" + names(url.substring(q + 1));
    }

    /** Same page shape: like key(), and numbers, UUIDs and long IDs in the path count as one. */
    static String shape(String url) {
        int q = url.indexOf('?');
        String path = q < 0 ? url : url.substring(0, q);
        String o = origin(path);
        String p = o == null ? path : path.substring(o.length());
        String[] segs = p.split("/", -1);
        for (int k = 0; k < segs.length; k++) if (idLike(segs[k])) segs[k] = "{id}";
        return (o == null ? "" : o) + String.join("/", segs) + (q < 0 ? "" : "?" + names(url.substring(q + 1)));
    }

    static boolean idLike(String seg) {
        return seg.matches("\\d+") || seg.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                || seg.matches("(?i)[0-9a-f]{16,}") || seg.length() >= 20 && seg.matches("[A-Za-z0-9_\\-]+") && seg.matches(".*\\d.*");
    }

    private static String names(String query) {
        return String.join("&", Arrays.stream(query.split("&")).map(p -> p.split("=", 2)[0]).sorted().distinct().toArray(String[]::new));
    }

    static String origin(String url) {
        String u = normalise(url);
        if (u == null) return null;
        int i = u.indexOf('/', u.indexOf("://") + 3);
        return i < 0 ? u : u.substring(0, i);
    }

    static String pathOf(String url) {
        try { String p = URI.create(url).getRawPath(); return p == null ? "/" : p; } catch (Exception e) { return "/"; }
    }
}
