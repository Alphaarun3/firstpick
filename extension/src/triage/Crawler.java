package triage;

import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A small crawler for Burp Community, which has no crawler of its own. It only sends GET requests, only to URLs in
 *  Burp's target scope, waits between requests, stops at a page limit, and never follows links that look like they
 *  change something (logout, delete, reset…). It finds links in HTML (href, src, form action, refresh), redirects,
 *  robots.txt and sitemap.xml, and absolute paths quoted in JavaScript and JSON, which is how single-page apps name
 *  their API. It doesn't run JavaScript, so browsing the app yourself still finds more. Burp-free, so it can be tested. */
final class Crawler {

    /** One fetched page. payload is whatever the fetcher wants kept (in Burp, the HttpRequestResponse). */
    record Page(String url, int status, String contentType, String location, String body, Object payload) {}

    interface Fetcher { Page get(String url) throws Exception; }

    interface Listener {
        void fetched(Page p, int done, int queued);
        default void skipped(String url, String why) {}
    }

    record Limits(int maxPages, int maxDepth, long delayMs, int variantsPerPath) {
        static Limits defaults() { return new Limits(300, 6, 250, 3); }
    }

    record Result(int fetched, int found, int skippedRisky, int errors, boolean stopped) {}

    /** Links that usually change state on a GET. Never followed, whatever the scope. */
    static final Pattern RISKY = Pattern.compile(
            "(?i)(log[-_]?out|sign[-_]?out|logoff|delete|remove|destroy|drop|unsubscribe|deactivate|disable|reset|revoke|"
            + "cancel|purge|wipe|kill|shutdown|restart|/admin/.*(ban|block)|confirm|approve|transfer|pay(ment)?/|checkout)");

    /** Files with nothing to rank or follow. Never fetched. */
    static final Pattern STATIC = Pattern.compile(
            "(?i).*\\.(png|jpe?g|gif|svg|ico|webp|bmp|css|woff2?|ttf|otf|eot|mp[34]|webm|avi|mov|pdf|zip|gz|tar|7z|rar|"
            + "exe|dmg|iso|map|wasm)$");

    private static final Pattern ATTR = Pattern.compile(
            "(?i)(?:href|src|action|data-url|formaction)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>\"']+))");
    private static final Pattern REFRESH = Pattern.compile("(?i)http-equiv\\s*=\\s*[\"']?refresh[^>]*url\\s*=\\s*([^\"'>\\s]+)");
    private static final Pattern QUOTED_PATH = Pattern.compile("[\"'`](/[A-Za-z0-9_\\-./~%]*[A-Za-z][A-Za-z0-9_\\-./~%]*(?:\\?[A-Za-z0-9_\\-.~%=&]*)?)[\"'`]");
    private static final Pattern ABSOLUTE = Pattern.compile("https?://[A-Za-z0-9.\\-]+(?::\\d+)?(?:/[A-Za-z0-9_\\-./~%]*)?(?:\\?[A-Za-z0-9_\\-.~%=&]*)?");
    private static final Pattern ROBOTS = Pattern.compile("(?im)^\\s*(?:dis)?allow\\s*:\\s*(\\S+)");
    private static final Pattern SITEMAP = Pattern.compile("(?i)<loc>\\s*([^<\\s]+)\\s*</loc>");
    private static final int MAX_BODY = 2_000_000;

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

    /** Crawl from the start URLs. already: pages seen before (URL → body), mined for links but not fetched again. */
    Result run(List<String> starts, Map<String, String> already) {
        Deque<String[]> queue = new ArrayDeque<>();          // {url, depth}
        Set<String> seen = new HashSet<>();
        Map<String, Integer> variants = new HashMap<>();
        int[] risky = {0};
        java.util.function.BiConsumer<String, Integer> offer = (url, depth) -> {
            String u = normalise(url);
            if (u == null || depth > limits.maxDepth()) return;
            String key = key(u);
            if (!seen.add(key)) return;
            String path = pathOf(u);
            if (STATIC.matcher(path).matches()) return;
            if (RISKY.matcher(u.substring(origin(u).length())).find()) { risky[0]++; listener.skipped(u, "looks like it changes something"); return; }
            if (!inScope.test(u)) return;
            String shape = u.contains("?") ? u.substring(0, u.indexOf('?')) : u;
            if (u.contains("?") && variants.merge(shape, 1, Integer::sum) > limits.variantsPerPath()) return;
            queue.add(new String[]{u, String.valueOf(depth)});
        };
        for (Map.Entry<String, String> e : already.entrySet()) {
            String u = normalise(e.getKey());
            if (u != null) seen.add(key(u));
        }
        for (Map.Entry<String, String> e : already.entrySet())
            for (String link : links(e.getKey(), "", e.getValue())) offer.accept(link, 1);
        for (String s : starts) {
            offer.accept(s, 0);
            String origin = origin(s);
            if (origin != null) { offer.accept(origin + "/robots.txt", 1); offer.accept(origin + "/sitemap.xml", 1); }
        }

        int fetched = 0, errors = 0;
        while (!queue.isEmpty() && fetched < limits.maxPages() && !stop.get()) {
            String[] next = queue.poll();
            int depth = Integer.parseInt(next[1]);
            Page p;
            try {
                p = fetcher.get(next[0]);
            } catch (Exception e) {
                errors++;
                continue;
            } finally {
                fetched++;
            }
            if (p == null) continue;
            listener.fetched(p, fetched, queue.size());
            if (p.location() != null && !p.location().isBlank()) offer.accept(resolve(p.url(), p.location()), depth);
            if (p.status() < 400)
                for (String link : links(p.url(), p.contentType(), p.body())) offer.accept(link, depth + 1);
            if (limits.delayMs() > 0 && !queue.isEmpty())
                try { Thread.sleep(limits.delayMs()); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return new Result(fetched, seen.size(), risky[0], errors, stop.get());
    }

    /** Every link a page names, made absolute. Nothing is checked here (scope, risk): run() does that. */
    static List<String> links(String base, String contentType, String body) {
        if (body == null || body.isEmpty()) return List.of();
        String text = body.length() > MAX_BODY ? body.substring(0, MAX_BODY) : body;
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        String path = pathOf(base).toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        if (path.endsWith("/robots.txt")) {
            Matcher m = ROBOTS.matcher(text);
            while (m.find()) if (!m.group(1).contains("*")) out.add(resolve(base, m.group(1)));
            Matcher s = Pattern.compile("(?im)^\\s*sitemap\\s*:\\s*(\\S+)").matcher(text);
            while (s.find()) out.add(s.group(1));
            return clean(out);
        }
        if (path.endsWith(".xml") || type.contains("xml")) {
            Matcher m = SITEMAP.matcher(text);
            while (m.find()) out.add(resolve(base, m.group(1).replace("&amp;", "&")));
        }
        if (type.contains("html") || text.regionMatches(true, 0, "<!doctype html", 0, 14) || text.contains("<a ")) {
            Matcher m = ATTR.matcher(text);
            while (m.find()) {
                String v = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
                out.add(resolve(base, v.replace("&amp;", "&")));
            }
            Matcher r = REFRESH.matcher(text);
            while (r.find()) out.add(resolve(base, r.group(1)));
        }
        Matcher q = QUOTED_PATH.matcher(text);                  // JS, JSON and inline scripts: "/api/Products"
        while (q.find()) if (!q.group(1).startsWith("//")) out.add(resolve(base, q.group(1)));
        Matcher a = ABSOLUTE.matcher(text);
        while (a.find()) out.add(a.group());
        return clean(out);
    }

    private static List<String> clean(Set<String> in) {
        List<String> out = new ArrayList<>();
        for (String s : in) if (s != null) out.add(s);
        return out;
    }

    static String resolve(String base, String link) {
        if (link == null) return null;
        String l = link.trim();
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
        String[] names = Arrays.stream(url.substring(q + 1).split("&")).map(p -> p.split("=", 2)[0]).sorted().distinct().toArray(String[]::new);
        return url.substring(0, q) + "?" + String.join("&", names);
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
