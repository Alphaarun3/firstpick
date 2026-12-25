package triage;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.RedirectionMode;
import burp.api.montoya.http.RequestOptions;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.params.HttpParameter;
import burp.api.montoya.http.message.params.HttpParameterType;
import burp.api.montoya.http.message.params.ParsedHttpParameter;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.proxy.ProxyHttpRequestResponse;
import burp.api.montoya.ui.Theme;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider;
import burp.api.montoya.ui.editor.EditorOptions;
import burp.api.montoya.ui.editor.HttpRequestEditor;
import burp.api.montoya.ui.editor.HttpResponseEditor;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** FirstPick: ranks Burp's proxy history by what to test, groups it by feature, keeps test cases and evidence, and
 *  saves the whole assessment. It never changes or sends traffic to the target: Repeater is where the tester sends. */
public final class TriageExtension implements BurpExtension {
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final ExecutorService saver = Executors.newSingleThreadExecutor();   // saves run one at a time, in order
    private final Assessment store = new Assessment();
    private final AtomicBoolean cancel = new AtomicBoolean();
    private volatile boolean ranking = false;
    private javax.swing.Timer saveSoon, refreshSoon;
    private MontoyaApi api;
    private Config cfg;
    private Agent agent;
    private Models models;
    private TriagePanel panel;

    @Override
    public void initialize(MontoyaApi api) {
        this.api = api;
        cfg = new Config(api.persistence().preferences());
        models = new Models();
        models.log = c -> { store.addCall(c); SwingUtilities.invokeLater(() -> saveSoon.restart()); };
        agent = new Agent(models);
        api.extension().setName("FirstPick");

        TriagePanel.RequestView main = editors(), evidence = editors();
        SettingsPanel settings = new SettingsPanel(cfg, models, worker::submit);
        panel = new TriagePanel(cfg, store, new Actions(settings), main, evidence, this::look);
        settings.onModelChange(panel::setModel);
        settings.onTextModelsChange(panel::textModels);
        saveSoon = new javax.swing.Timer(800, e -> save());        // typing a note saves once, after a pause
        saveSoon.setRepeats(false);
        refreshSoon = new javax.swing.Timer(400, e -> panel.refresh());   // rows arriving fast redraw a few times a second
        refreshSoon.setRepeats(false);

        api.userInterface().registerSuiteTab("FirstPick", panel);
        api.userInterface().registerSuiteTab("FirstPick settings", settings);
        api.userInterface().registerContextMenuItemsProvider(new ContextMenuItemsProvider() {
            @Override
            public List<Component> provideMenuItems(ContextMenuEvent event) {
                List<Component> items = new ArrayList<>();
                List<HttpRequestResponse> picked = event.selectedRequestResponses();
                if (!picked.isEmpty()) {
                    JMenuItem rank = new JMenuItem("Rank selected with FirstPick");
                    rank.addActionListener(e -> rank(() -> {
                        List<Agent.Msg> out = new ArrayList<>();
                        int next = store.nextId();
                        for (HttpRequestResponse p : picked)
                            out.add(new Agent.Msg(next + out.size(), p.request().httpService().host(), p.request(), p.response()));
                        return out;
                    }));
                    items.add(rank);
                }
                HttpRequestResponse one = event.messageEditorRequestResponse().map(m -> m.requestResponse())
                        .orElse(picked.isEmpty() ? null : picked.get(0));
                if (one != null) {
                    JMenuItem attach = new JMenuItem("Attach to FirstPick test case…");
                    attach.addActionListener(e -> attachEvidence(one));
                    items.add(attach);
                }
                return items;
            }
        });
        api.extension().registerUnloadingHandler(() -> {
            cancel.set(true);
            crawlStop.set(true);
            worker.shutdownNow();
            saveSoon.stop();
            refreshSoon.stop();
            saver.submit(this::writeAutosave);          // a note typed just before unloading still gets saved
            saver.shutdown();
        });
        api.logging().logToOutput("FirstPick loaded. Set your model and API key in the FirstPick settings tab.");
        restore();
    }

    private Look look() {
        try {
            return new Look(api.userInterface().currentTheme() == Theme.DARK,
                    api.userInterface().currentDisplayFont(), api.userInterface().currentEditorFont());
        } catch (RuntimeException e) {
            return Look.fallback();
        }
    }

    /** A pair of Burp's own read-only editors, request beside response, like Repeater. */
    private TriagePanel.RequestView editors() {
        HttpRequestEditor req = api.userInterface().createHttpRequestEditor(EditorOptions.READ_ONLY);
        HttpResponseEditor resp = api.userInterface().createHttpResponseEditor(EditorOptions.READ_ONLY);
        JSplitPane pair = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, req.uiComponent(), resp.uiComponent());
        pair.setResizeWeight(0.5);
        pair.setBorder(null);
        return new TriagePanel.RequestView() {
            public Component component() { return pair; }
            public void show(Agent.Msg m) {
                if (m.req() != null) req.setRequest(m.req());
                resp.setResponse(m.resp() != null ? m.resp() : HttpResponse.httpResponse());
            }
        };
    }

    /** What the panel's buttons do. */
    private final class Actions implements TriagePanel.Actions {
        private final SettingsPanel settings;
        Actions(SettingsPanel settings) { this.settings = settings; }
        public void rank() { rankHistory(); }
        public void crawl() { TriageExtension.this.crawl(); }
        public void stopCrawl() {
            crawlStop.set(true);
            panel.message("Stopping the crawl after the current request…");
        }
        public void cancelRank() {
            cancel.set(true);
            panel.progress(0, 0, "Cancelling… finishing the requests already asked");
        }
        public void toRepeater(Agent.Msg m, String tab) {
            if (m.req() == null) return;
            api.repeater().sendToRepeater(m.req(), tab);
            panel.message("Opened " + m.req().method() + " " + m.req().pathWithoutQuery() + " in Repeater. Send it there yourself.");
        }
        public void suggest(int rowId, String bug) { suggestPayloads(rowId, bug); }
        public void sendPayload(int rowId, String where, String input, String bug) { sendWithPayload(rowId, where, input, bug); }
        public void featureTests(String feature, List<Integer> ids) { TriageExtension.this.featureTests(feature, ids); }
        public void exportFile() { TriageExtension.this.exportFile(); }
        public void importFile() { TriageExtension.this.importFile(); }
        public void newAssessment() { TriageExtension.this.newAssessment(); }
        public void showCalls() { callLog(); }
        public void modelChanged(String model) {
            cfg.decisionModel = model;                 // the header picks it: save it, not only the settings dropdown
            cfg.save();
            settings.setDecisionModel(model);
            if (panel != null) panel.message("Decision model: " + model + ".");
        }
        public void textModelChanged(String name) {
            cfg.useTextModel(name);
            cfg.save();
            settings.reloadTextModels();
            panel.textModels();
            Config.TextModel t = cfg.textModel(name);
            panel.message("Text model: " + name + " (" + t.model() + "). Payload ideas, test cases and feature labels use it from now on.");
        }
        public void addTextModel() {
            Config.TextModel t = TextModelDialog.show(panel, cfg, null, c -> models.testConnection(c, true));
            if (t == null) return;
            cfg.putTextModel(null, t);
            cfg.useTextModel(t.name());
            cfg.save();
            settings.reloadTextModels();
            panel.textModels();
            panel.message("Added " + t.name() + " and made it the text model.");
        }
        public void changed() { saveSoon.restart(); }
    }

    // ---- ranking: cost first, rows as they come, cancel keeps what was answered ----

    private void rankHistory() {
        boolean scoped = panel.scope.getSelectedIndex() == 0;
        rank(() -> {
            List<Agent.Msg> out = new ArrayList<>();
            int next = store.nextId();
            for (ProxyHttpRequestResponse p : api.proxy().history())
                if (!scoped || p.finalRequest().isInScope())
                    out.add(new Agent.Msg(next + out.size(), p.finalRequest().httpService().host(), p.finalRequest(), p.response()));
            synchronized (crawled) {                    // pages the crawler fetched (they aren't in proxy history)
                for (HttpRequestResponse rr : crawled)
                    if (!scoped || rr.request().isInScope())
                        out.add(new Agent.Msg(next + out.size(), rr.request().httpService().host(), rr.request(), rr.response()));
            }
            return out;
        });
    }

    // ---- crawling the target scope (Burp Community has no crawler) ----

    private final List<HttpRequestResponse> crawled = new ArrayList<>();
    private final AtomicBoolean crawlStop = new AtomicBoolean();
    private volatile boolean crawlRunning;

    private void crawl() {
        if (ranking || crawlRunning) return;
        // What we already have: in-scope pages from proxy history and earlier crawls. Their links are read for free.
        Map<String, String> already = new LinkedHashMap<>();
        Set<String> origins = new LinkedHashSet<>();
        Map<String, Map<String, String>> auth = new HashMap<>();      // host -> Cookie / Authorization, latest wins
        for (ProxyHttpRequestResponse p : api.proxy().history()) {
            HttpRequest r = p.finalRequest();
            if (!r.isInScope()) continue;
            String o = Crawler.origin(r.url());
            if (o != null) origins.add(o + "/");
            if ("GET".equals(r.method())) already.put(r.url(), text(p.response()));
            Map<String, String> h = new LinkedHashMap<>();
            for (String name : new String[]{"Cookie", "Authorization"}) {
                String v = r.headerValue(name);
                if (v != null && !v.isBlank()) h.put(name, v);
            }
            if (!h.isEmpty()) auth.merge(o, h, (a, b) -> { a.putAll(b); return a; });
        }
        synchronized (crawled) { for (HttpRequestResponse rr : crawled) already.put(rr.request().url(), text(rr.response())); }

        JTextArea starts = new JTextArea(String.join("\n", origins), 4, 48);
        JSpinner pages = new JSpinner(new SpinnerNumberModel(300, 10, 5000, 50));
        JSpinner delay = new JSpinner(new SpinnerNumberModel(250, 0, 5000, 50));
        JCheckBox asMe = new JCheckBox("Crawl as me: copy Cookie and Authorization from my latest request to each site", !auth.isEmpty());
        asMe.setEnabled(!auth.isEmpty());
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0; g.gridy = 0; g.anchor = GridBagConstraints.WEST; g.insets = new Insets(3, 0, 3, 8); g.fill = GridBagConstraints.HORIZONTAL;
        g.gridwidth = 2;
        form.add(line("Start URLs, one per line. Only URLs in Burp's target scope are visited.", false, false), g);
        g.gridy++;
        form.add(new JScrollPane(starts), g);
        g.gridy++; g.gridwidth = 1;
        form.add(new JLabel("Most pages"), g); g.gridx = 1; form.add(pages, g);
        g.gridx = 0; g.gridy++;
        form.add(new JLabel("Wait between requests (ms)"), g); g.gridx = 1; form.add(delay, g);
        g.gridx = 0; g.gridy++; g.gridwidth = 2;
        form.add(asMe, g);
        g.gridy++;
        form.add(line("GET requests only. Links that look like logout, delete, reset, cancel or pay are skipped.", false, true), g);
        g.gridy++;
        form.add(line("It doesn't run JavaScript: it reads API paths from scripts, but browsing the app finds more.", false, true), g);
        g.gridy++;
        form.add(line("Use only on labs and targets you have permission to test.", false, true), g);
        Object[] options = {"Crawl", "Cancel"};
        if (JOptionPane.showOptionDialog(panel, form, "Crawl the target scope", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE, null, options, options[0]) != 0) return;

        List<String> seeds = new ArrayList<>();
        List<String> outside = new ArrayList<>();
        for (String s : starts.getText().split("\\s+")) {
            String u = Crawler.normalise(s);
            if (u == null) continue;
            if (api.scope().isInScope(u)) seeds.add(u); else outside.add(u);
        }
        if (seeds.isEmpty()) {
            panel.error(outside.isEmpty() ? "Add your target to Burp's scope (Target → Scope) and give a start URL to crawl."
                    : "Not in Burp's target scope: " + String.join(", ", outside) + ". Add it in Target → Scope first.");
            return;
        }
        boolean useAuth = asMe.isSelected();
        Crawler.Limits limits = new Crawler.Limits((Integer) pages.getValue(), 6, ((Integer) delay.getValue()).longValue(), 3);
        RequestOptions opts = RequestOptions.requestOptions().withRedirectionMode(RedirectionMode.NEVER).withResponseTimeout(20_000);
        Crawler.Fetcher fetch = url -> {
            HttpRequest req = HttpRequest.httpRequestFromUrl(url);
            Map<String, String> h = useAuth ? auth.get(Crawler.origin(url)) : null;
            if (h != null) for (Map.Entry<String, String> e : h.entrySet()) req = req.withAddedHeader(e.getKey(), e.getValue());
            HttpRequestResponse rr = api.http().sendRequest(req, opts);
            if (rr == null || rr.response() == null) return null;
            api.siteMap().add(rr);                                  // shows under Target, like a browsed page
            synchronized (crawled) { crawled.add(rr); }
            HttpResponse res = rr.response();
            return new Crawler.Page(url, res.statusCode(), res.headerValue("Content-Type"), res.headerValue("Location"), text(res), rr);
        };
        crawlStop.set(false);
        crawlRunning = true;
        panel.crawling(true);
        panel.message("Crawling " + String.join(", ", seeds) + "…" + (outside.isEmpty() ? "" : " (skipped, not in scope: " + String.join(", ", outside) + ")"));
        long[] lastUi = {0};
        Thread t = new Thread(() -> {
            Crawler.Result res = null;
            String err = null;
            try {
                res = new Crawler(fetch, api.scope()::isInScope, limits, crawlStop, new Crawler.Listener() {
                    public void fetched(Crawler.Page p, int done, int queued) {
                        long now = System.currentTimeMillis();
                        if (now - lastUi[0] < 300) return;
                        lastUi[0] = now;
                        SwingUtilities.invokeLater(() -> panel.message("Crawling: " + done + " pages, " + queued + " waiting · "
                                + p.status() + " " + Crawler.pathOf(p.url())));
                    }
                }).run(seeds, already);
            } catch (RuntimeException e) {
                err = String.valueOf(e.getMessage());
                api.logging().logToError("FirstPick crawl: " + e);
            }
            Crawler.Result r = res;
            String error = err;
            SwingUtilities.invokeLater(() -> crawlDone(r, error));
        }, "FirstPick crawler");
        t.setDaemon(true);
        t.start();
    }

    private void crawlDone(Crawler.Result r, String error) {
        crawlRunning = false;
        panel.crawling(false);
        if (r == null) { panel.error("The crawl stopped: " + error); return; }
        String what = (r.stopped() ? "Crawl stopped: " : "Crawl finished: ") + r.fetched() + " pages fetched"
                + (r.skippedRisky() > 0 ? ", " + r.skippedRisky() + " risky links skipped" : "")
                + (r.errors() > 0 ? ", " + r.errors() + " failed" : "") + ". They're in Target → Site map.";
        panel.message(what);
        if (r.fetched() == 0) return;
        int ask = JOptionPane.showConfirmDialog(panel, what + "\nRank the new endpoints now? Only ones not ranked before are asked about.",
                "Crawl finished", JOptionPane.YES_NO_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ask == JOptionPane.YES_OPTION) rankHistory();
    }

    /** A response body as text for link finding: text types only, at most 2 MB. */
    private static String text(HttpResponse res) {
        if (res == null) return "";
        String type = String.valueOf(res.headerValue("Content-Type")).toLowerCase(Locale.ROOT);
        boolean texty = type.contains("text") || type.contains("json") || type.contains("javascript") || type.contains("xml")
                || type.equals("null");
        if (!texty || res.body().length() > 2_000_000) return "";
        return res.bodyToString();
    }

    private void rank(Callable<List<Agent.Msg>> source) {
        if (ranking) return;
        if (crawlRunning) { panel.message("Wait for the crawl to finish, or stop it, first."); return; }
        panel.message("Reading proxy history…");
        worker.submit(() -> {
            try {
                List<Agent.Msg> messages = source.call();
                if (messages.isEmpty()) {
                    SwingUtilities.invokeLater(() -> panel.message(panel.scope.getSelectedIndex() == 0
                            ? "No in-scope requests. Add the target to Burp's scope, or pick All proxy history."
                            : "No requests in proxy history yet. Browse the site through Burp first."));
                    return;
                }
                Set<String> known = store.known().keySet();
                Agent.Plan plan = agent.plan(messages, known, false);
                Agent.Plan again = agent.plan(messages, known, true);
                SwingUtilities.invokeLater(() -> {
                    Boolean askAgain = confirmPlan(plan, again);
                    if (askAgain != null) startRanking(messages, known, askAgain, askAgain ? again : plan);
                    else panel.message("Ranking cancelled. Nothing was sent.");
                });
            } catch (Exception e) {
                api.logging().logToError("FirstPick: " + e);
                SwingUtilities.invokeLater(() -> panel.error(String.valueOf(e.getMessage())));
            }
        });
    }

    /** Shows what a ranking will cost before anything is sent. Returns null to cancel, else whether to ask again. */
    private Boolean confirmPlan(Agent.Plan p, Agent.Plan again) {
        boolean local = "laya".equals(cfg.decisionModel);
        JPanel box = new JPanel();
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        JPanel text = new JPanel();
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        text.setAlignmentX(0);
        JCheckBox ask = new JCheckBox("Ask again about endpoints already ranked");
        Runnable fill = () -> {
            Agent.Plan x = ask.isSelected() ? again : p;
            // plain labels, one per line: Burp shows no HTML in extension labels
            text.removeAll();
            text.add(line(x.requests() + " requests in proxy history, " + x.endpoints() + " endpoints.", true, false));
            text.add(Box.createVerticalStrut(8));
            if (x.known() > 0) text.add(line("\u2713  " + x.known() + " already ranked: reused from the saved assessment, no cost.", false, false));
            if (x.byCode() > 0) text.add(line("\u2713  " + x.byCode() + " settled by code rules (static files, no inputs): no model call.", false, false));
            text.add(line("\u2022  " + x.toAsk() + " call" + (x.toAsk() == 1 ? "" : "s") + " to " + cfg.decisionModel
                    + (local ? " (runs on your machine)" : "") + ", one per new endpoint.", true, false));
            if (x.textCalls() > 0)
                text.add(line("\u2022  " + x.textCalls() + " call to " + cfg.payloadModel + " to sort " + x.unclear()
                        + " unclear endpoints into features.", true, false));
            if (x.toAsk() == 0 && x.textCalls() == 0) text.add(line("Nothing new to ask about.", false, false));
            text.add(Box.createVerticalStrut(8));
            text.add(line("You can cancel at any time; answers already received are kept.", false, true));
            text.revalidate();
            text.repaint();
        };
        fill.run();
        ask.setToolTipText("Re-ranks everything, replacing earlier answers. Costs one call per endpoint.");
        ask.setEnabled(p.known() > 0);
        ask.addActionListener(e -> fill.run());
        box.add(text);
        box.add(Box.createVerticalStrut(8));
        box.add(ask);
        Object[] options = {"Rank", "Cancel"};
        int r = JOptionPane.showOptionDialog(panel, box, "Rank proxy history", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE, null, options, options[0]);
        return r == 0 ? ask.isSelected() : null;
    }

    /** One line of plain dialog text (bold or muted). */
    private static JLabel line(String s, boolean bold, boolean muted) {
        JLabel l = new JLabel(s);
        l.setAlignmentX(0);
        if (bold) l.setFont(l.getFont().deriveFont(Font.BOLD));
        if (muted) l.setForeground(UIManager.getColor("Label.disabledForeground"));
        return l;
    }

    private void startRanking(List<Agent.Msg> messages, Set<String> known, boolean askAgain, Agent.Plan plan) {
        ranking = true;
        cancel.set(false);
        panel.running(true);
        int total = plan.toAsk() + plan.byCode();
        Map<Integer, Agent.Msg> byId = new HashMap<>();
        messages.forEach(m -> byId.put(m.id(), m));
        AtomicInteger done = new AtomicInteger();
        int callsBefore;
        synchronized (store) { callsBefore = store.calls.size(); }
        store.startRun();
        worker.submit(() -> {
            List<Agent.Row> rows = List.of();
            try {
                rows = agent.rank(cfg, messages, known, askAgain,
                        r -> {
                            store.add(byId.get(r.id), r);
                            int d = done.incrementAndGet();
                            SwingUtilities.invokeLater(() -> { panel.progress(d, total, "Asked " + d + " / " + total); refreshSoon.restart(); });
                        },
                        text -> { if (!text.startsWith("Asked")) SwingUtilities.invokeLater(() -> panel.progress(0, 0, text)); },
                        cancel);
            } catch (RuntimeException e) {
                api.logging().logToError("FirstPick rank: " + e);
            }
            boolean stopped = cancel.get();
            String note = stopped ? "" : agent.featureNote;
            int n = rows.size();
            long now = rows.stream().filter(r -> "test now".equals(r.bucket)).count();
            long failed;
            synchronized (store) { failed = store.calls.subList(Math.min(callsBefore, store.calls.size()), store.calls.size())
                    .stream().filter(c -> !"ok".equals(c.result())).count(); }
            String failNote = failed == 0 ? "" : " " + failed + " model call" + (failed == 1 ? "" : "s")
                    + " failed: those endpoints are marked check by hand. Details in Assessment → AI call log.";
            save();
            SwingUtilities.invokeLater(() -> {
                ranking = false;
                panel.running(false);
                panel.refresh();
                panel.message(stopped
                        ? "Cancelled: " + n + " endpoints were ranked and kept. The rest will be asked next time you rank."
                        : "Ranked " + n + " new endpoints" + (plan.known() > 0 ? ", reused " + plan.known() + " already ranked" : "")
                        + " · " + now + " test now. " + note + failNote);
                if (failed > 0 && !stopped) panel.error("Ranked " + n + " endpoints." + failNote);
            });
        });
    }

    // ---- payloads and test cases ----

    /** Open Repeater with the chosen payload already inserted into parameter `where`. The tester still sends it. */
    private void sendWithPayload(int id, String where, String input, String bug) {
        Agent.Msg m = store.message(id);
        if (m == null || m.req() == null) return;
        HttpRequest req = m.req();
        String payload = input.replace("\r", "").replace("\n", " ");
        HttpParameterType type = null;
        for (ParsedHttpParameter p : req.parameters())
            if (p.name().equals(where)) { type = p.type(); break; }
        String tab = (bug.split(" ")[0] + " " + where);
        if (type == null) {
            api.repeater().sendToRepeater(req, tab);
            panel.message("Parameter '" + where + "' isn't in this request. Sent it unchanged — add the payload by hand in Repeater.");
            return;
        }
        String value = switch (type) {
            case URL, BODY -> URLEncoder.encode(payload, StandardCharsets.UTF_8);
            case JSON -> payload.replace("\\", "\\\\").replace("\"", "\\\"");
            default -> payload;
        };
        api.repeater().sendToRepeater(req.withUpdatedParameters(HttpParameter.parameter(where, value, type)), tab);
        panel.message("Opened Repeater with the payload in '" + where + "'. Check it there, then send it yourself.");
    }

    /** One text-model call for a whole feature. The cases go into the Test cases tab; nothing is sent to the target. */
    private void featureTests(String feature, List<Integer> ids) {
        List<Agent.Msg> msgs;
        synchronized (store) { msgs = store.messages.stream().filter(m -> ids.contains(m.id()) && m.req() != null).toList(); }
        if (msgs.isEmpty()) { panel.featureError(feature, "No requests for " + feature + " yet. Rank proxy history first."); return; }
        panel.message("Asking " + cfg.payloadModel + " for " + feature + " test cases…");
        worker.submit(() -> {
            try {
                Agent.FeatureResult r = agent.featureTests(cfg, feature, msgs);
                store.addCases(feature, r.tests().model(), r.tests().flow(), r.tests().tests());
                save();
                SwingUtilities.invokeLater(() -> {
                    panel.casesArrived(feature);
                    panel.message(r.tests().tests().size() + " test cases for " + feature + " from " + r.tests().model()
                            + " (based on " + r.requests() + " requests). AI-generated: review each one.");
                });
            } catch (Models.ModelException e) {
                SwingUtilities.invokeLater(() -> panel.featureError(feature, e.getMessage()));
            } catch (RuntimeException e) {
                api.logging().logToError("FirstPick feature tests: " + e);
                SwingUtilities.invokeLater(() -> panel.featureError(feature, String.valueOf(e.getMessage())));
            }
        });
    }

    private void suggestPayloads(int id, String bug) {
        Agent.Msg chosen = store.message(id);
        if (chosen == null || chosen.req() == null) return;
        panel.message("Asking " + cfg.payloadModel + " for " + bug + " ideas…");
        worker.submit(() -> {
            try {
                Agent.Suggestion s = agent.suggestPayloads(cfg, chosen, bug);
                synchronized (store) { store.payloads.put(id, new Assessment.Payloads(bug, s.model(), s.list())); }
                save();
                SwingUtilities.invokeLater(() -> {
                    panel.payloadsArrived(id);
                    panel.message(s.list().size() + " payload ideas from " + s.model() + ". Pick one in the Payloads tab.");
                });
            } catch (Models.ModelException e) {
                SwingUtilities.invokeLater(() -> panel.rowError(id, e.getMessage()));
            }
        });
    }

    // ---- evidence from Repeater ----

    private void attachEvidence(HttpRequestResponse rr) {
        List<Assessment.Case> all;
        synchronized (store) { all = new ArrayList<>(store.cases); }
        if (all.isEmpty()) {
            JOptionPane.showMessageDialog(panel, "There are no test cases yet. In FirstPick, pick a feature and generate test cases first.",
                    "Attach to test case", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        Map<String, Integer> numbers = new HashMap<>();
        String[] labels = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            Assessment.Case c = all.get(i);
            int n = numbers.merge(c.feature, 1, Integer::sum);
            labels[i] = c.feature + " — #" + n + " " + c.title + "  [" + c.status + "]";
        }
        JComboBox<String> pick = new JComboBox<>(labels);
        int sel = all.indexOf(panel.selectedCase());
        if (sel >= 0) pick.setSelectedIndex(sel);
        JTextField note = new JTextField(36);
        JComboBox<String> status = new JComboBox<>(new String[]{"Keep its status", "Fail", "Pass", "Not applicable"});
        JPanel p = new JPanel(new GridLayout(0, 1, 0, 4));
        p.add(new JLabel("Test case"));
        p.add(pick);
        p.add(new JLabel("Note (what this shows)"));
        p.add(note);
        p.add(new JLabel("Status"));
        p.add(status);
        if (JOptionPane.showConfirmDialog(panel, p, "Attach to FirstPick test case", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
        Assessment.Case c = all.get(pick.getSelectedIndex());
        Agent.Msg m = new Agent.Msg(store.nextId(), rr.request().httpService().host(), rr.request(), rr.response());
        synchronized (store) {
            c.evidence.add(new Assessment.Evidence(LocalDateTime.now().withNano(0).toString(), note.getText().trim(), m));
            if (status.getSelectedIndex() > 0) c.status = String.valueOf(status.getSelectedItem());
        }
        save();
        panel.refresh();
        panel.message("Attached to " + labels[pick.getSelectedIndex()].replaceAll("\\s+\\[.*]$", "") + ". It is in that test case's Evidence tab.");
    }

    // ---- the AI call log ----

    private void callLog() {
        List<Models.Call> calls;
        synchronized (store) { calls = new ArrayList<>(store.calls); }
        String[] cols = {"Time", "Model", "What for", "Took", "Tokens in", "Tokens out", "Result"};
        AbstractTableModel m = new AbstractTableModel() {
            public int getRowCount() { return calls.size(); }
            public int getColumnCount() { return cols.length; }
            public String getColumnName(int c) { return cols[c]; }
            public Object getValueAt(int r, int c) {
                Models.Call x = calls.get(calls.size() - 1 - r);           // newest first
                return switch (c) {
                    case 0 -> x.at().replace('T', ' ');
                    case 1 -> x.model();
                    case 2 -> x.purpose();
                    case 3 -> String.format("%.1f s", x.ms() / 1000.0);
                    case 4 -> x.in() == 0 ? "—" : String.valueOf(x.in());
                    case 5 -> x.out() == 0 ? "—" : String.valueOf(x.out());
                    default -> x.result();
                };
            }
        };
        JTable t = new JTable(m);
        int[] w = {150, 110, 380, 60, 80, 80, 200};
        for (int i = 0; i < w.length; i++) t.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        Map<String, int[]> per = new TreeMap<>();
        long in = 0, out = 0;
        int failed = 0;
        for (Models.Call c : calls) {
            int[] k = per.computeIfAbsent(c.model().isEmpty() ? "?" : c.model(), x -> new int[1]);
            k[0]++;
            in += c.in();
            out += c.out();
            if (!"ok".equals(c.result())) failed++;
        }
        StringBuilder sum = new StringBuilder(calls.size() + " calls");
        per.forEach((k, v) -> sum.append(" · ").append(k).append(" ").append(v[0]));
        sum.append(" · ").append(in).append(" tokens in, ").append(out).append(" out");
        if (failed > 0) sum.append(" · ").append(failed).append(" failed");
        JPanel p = new JPanel(new BorderLayout(0, 8));
        JPanel head = new JPanel(new GridLayout(2, 1, 0, 2));
        head.add(line(sum.toString(), true, false));
        head.add(line("Tokens show only where the model reports them. Check your provider's prices for the cost. Saved with the assessment.", false, true));
        p.add(head, BorderLayout.NORTH);
        JScrollPane sp = new JScrollPane(t);
        sp.setPreferredSize(new Dimension(1000, 420));
        p.add(sp, BorderLayout.CENTER);
        JOptionPane.showMessageDialog(panel, p, "AI call log", JOptionPane.PLAIN_MESSAGE);
    }

    // ---- the saved assessment ----

    private final Assessment.Codec codec = new Assessment.Codec() {
        public Map<String, Object> encode(Agent.Msg m) {
            Map<String, Object> x = new LinkedHashMap<>();
            HttpService s = m.req().httpService();
            x.put("id", m.id());
            x.put("host", s.host());
            x.put("port", s.port());
            x.put("secure", s.secure());
            x.put("request", Assessment.b64(m.req().toByteArray().getBytes()));
            if (m.resp() != null) {
                byte[] b = m.resp().toByteArray().getBytes();
                if (b.length <= Assessment.MAX_RESPONSE) x.put("response", Assessment.b64(b));
                else x.put("response", Assessment.b64(m.resp().withBody("").toByteArray().getBytes()));   // headers only
            }
            return x;
        }
        public Agent.Msg decode(Map<?, ?> x) {
            HttpService s = HttpService.httpService(String.valueOf(x.get("host")),
                    ((Number) x.get("port")).intValue(), Boolean.TRUE.equals(x.get("secure")));
            HttpRequest req = HttpRequest.httpRequest(s, ByteArray.byteArray(Assessment.unb64(x.get("request"))));
            byte[] resp = Assessment.unb64(x.get("response"));
            return new Agent.Msg(((Number) x.get("id")).intValue(), s.host(), req,
                    resp == null ? null : HttpResponse.httpResponse(ByteArray.byteArray(resp)));
        }
    };

    private File autosaveFile() { return new File(cfg.resultsDir, "firstpick-assessment.json"); }

    /** Save the whole assessment in the background. Called after every AI answer and every status or note change. */
    private void save() { saver.submit(this::writeAutosave); }

    private void writeAutosave() {
        File f = autosaveFile();
        try {
            Assessment.writeFile(f, store.toJson(codec));
            String at = LocalTime.now().withNano(0).toString();
            int r, c;
            synchronized (store) { r = store.rows.size(); c = store.cases.size(); }
            SwingUtilities.invokeLater(() -> panel.savedNote("● Saved " + at + " · " + r + " requests · " + c + " test cases"));
        } catch (Exception e) {
            api.logging().logToError("FirstPick save: " + e);
            SwingUtilities.invokeLater(() -> panel.savedNote("Couldn't save: " + e.getMessage()));
        }
    }

    /** Burp Community forgets everything on restart; this brings the last assessment back. No model is called. */
    private void restore() {
        File f = autosaveFile();
        if (!f.isFile()) return;
        worker.submit(() -> {
            try {
                store.fromJson(Assessment.readFile(f), codec);
                SwingUtilities.invokeLater(() -> {
                    panel.refresh();
                    panel.message(restoredText("Restored the last assessment", store.savedAt));
                });
            } catch (Exception | StackOverflowError e) {
                api.logging().logToError("FirstPick restore: " + e);
                File aside = new File(f.getPath() + ".unreadable-" + System.currentTimeMillis());
                String where = f.renameTo(aside) ? aside.getPath() : f.getPath();   // so the next autosave can't overwrite it
                SwingUtilities.invokeLater(() -> panel.error("Couldn't read the saved assessment (" + e.getMessage()
                        + "). It was kept at " + where + "; a new one starts now."));
            }
        });
    }

    private String restoredText(String what, String when) {
        int rows, cases;
        synchronized (store) { rows = store.rows.size(); cases = store.cases.size(); }
        return what + (when.isEmpty() ? "" : " from " + when.replace('T', ' ')) + ": " + rows + " requests, "
                + cases + " test cases. No model was called.";
    }

    private void exportFile() {
        if (store.isEmpty()) { panel.message("Nothing to export yet. Rank some requests first."); return; }
        String host;
        synchronized (store) { host = store.rows.isEmpty() ? "assessment" : store.rows.get(0).host; }
        JFileChooser fc = new JFileChooser(cfg.resultsDir);
        fc.setDialogTitle("Export assessment (holds full requests with cookies and tokens: keep it private)");
        fc.setSelectedFile(new File(cfg.resultsDir, "firstpick-" + host.replaceAll("[^A-Za-z0-9.-]", "_") + "-" + LocalDate.now() + ".json"));
        if (fc.showSaveDialog(panel) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (f.exists() && JOptionPane.showConfirmDialog(panel, f.getName() + " exists. Replace it?", "Export",
                JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        saver.submit(() -> {
            try {
                Assessment.writeFile(f, store.toJson(codec));
                SwingUtilities.invokeLater(() -> panel.message("Exported to " + f.getPath() + ". It holds full requests: keep it private."));
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> panel.error("Export failed: " + e.getMessage()));
            }
        });
    }

    private void importFile() {
        if (ranking) { panel.message("Wait for the ranking to finish, or cancel it, before importing."); return; }
        if (!store.isEmpty() && JOptionPane.showConfirmDialog(panel,
                "Importing replaces the current assessment. Export it first if you want to keep it.\nImport anyway?",
                "Import", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        JFileChooser fc = new JFileChooser(cfg.resultsDir);
        fc.setDialogTitle("Import a FirstPick assessment");
        if (fc.showOpenDialog(panel) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        worker.submit(() -> {
            try {
                String text = Assessment.readFile(f);
                new Assessment().fromJson(text, codec);            // read it fully before touching the current one
                store.fromJson(text, codec);
                save();
                SwingUtilities.invokeLater(() -> {
                    panel.refresh();
                    panel.message(restoredText("Imported " + f.getName(), store.savedAt));
                });
            } catch (Exception | StackOverflowError e) {
                SwingUtilities.invokeLater(() -> panel.error("Couldn't import " + f.getName() + ": " + e.getMessage()));
            }
        });
    }

    private void newAssessment() {
        if (ranking) { panel.message("Wait for the ranking to finish, or cancel it, first."); return; }
        if (!store.isEmpty() && JOptionPane.showConfirmDialog(panel,
                "Clear the requests, AI answers, test cases, notes and evidence and start again?\nExport first if you want to keep them.",
                "New assessment", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        store.clear();
        panel.refresh();
        panel.message("New assessment. Set your target scope, browse the site, then rank.");
        save();
    }
}
