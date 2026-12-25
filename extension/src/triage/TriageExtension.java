package triage;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.http.HttpService;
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
            return out;
        });
    }

    private void rank(Callable<List<Agent.Msg>> source) {
        if (ranking) return;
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
        JLabel text = new JLabel();
        JCheckBox ask = new JCheckBox("Ask again about endpoints already ranked");
        Runnable fill = () -> {
            Agent.Plan x = ask.isSelected() ? again : p;
            StringBuilder b = new StringBuilder("<html><div style='width:430px'>");
            b.append("<b>").append(x.requests()).append(" requests</b> in proxy history → <b>").append(x.endpoints()).append(" endpoints</b>.<br><br>");
            if (x.known() > 0) b.append("✓ ").append(x.known()).append(" already ranked: reused from the saved assessment, <b>no cost</b>.<br>");
            if (x.byCode() > 0) b.append("✓ ").append(x.byCode()).append(" settled by code rules (static files, no inputs): no model call.<br>");
            b.append("→ <b>").append(x.toAsk()).append(" call").append(x.toAsk() == 1 ? "" : "s").append(" to ").append(cfg.decisionModel).append("</b>")
                    .append(local ? " (runs on your machine)" : "").append(", one per new endpoint.<br>");
            if (x.textCalls() > 0)
                b.append("→ <b>").append(x.textCalls()).append(" call to ").append(cfg.payloadModel).append("</b> to sort ")
                        .append(x.unclear()).append(" unclear endpoints into features.<br>");
            if (x.toAsk() == 0 && x.textCalls() == 0) b.append("<br>Nothing new to ask about.");
            b.append("<br><span style='color:gray'>You can cancel at any time; answers already received are kept.</span></div></html>");
            text.setText(b.toString());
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
        p.add(new JLabel("<html>" + sum + "<br><span style='color:gray'>Tokens show only where the model reports them. "
                + "Check your provider's prices for the cost. Saved with the assessment.</span></html>"), BorderLayout.NORTH);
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
            } catch (Exception e) {
                api.logging().logToError("FirstPick restore: " + e);
                SwingUtilities.invokeLater(() -> panel.error("Couldn't read the saved assessment (" + e.getMessage()
                        + "). It was left as is at " + f.getPath() + "."));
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
            } catch (Exception e) {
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
