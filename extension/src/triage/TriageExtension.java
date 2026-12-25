package triage;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.params.HttpParameter;
import burp.api.montoya.http.message.params.HttpParameterType;
import burp.api.montoya.http.message.params.ParsedHttpParameter;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.proxy.ProxyHttpRequestResponse;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider;

import javax.swing.*;
import java.awt.Component;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.*;
import java.util.concurrent.*;

/** FirstPick: ranks Burp's proxy history by what to test, and (optionally) asks a text model for inputs to try.
 *  Everything runs inside the extension. It never changes or sends traffic to the target. */
public final class TriageExtension implements BurpExtension {
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private volatile List<Agent.Msg> current = List.of();
    private MontoyaApi api;
    private Config cfg;
    private Agent agent;
    private TriagePanel panel;

    @Override
    public void initialize(MontoyaApi api) {
        this.api = api;
        cfg = new Config(api.persistence().preferences());
        Models models = new Models();
        agent = new Agent(models);
        api.extension().setName("FirstPick");

        panel = new TriagePanel(cfg, this::rankHistory, this::toRepeater, this::suggestPayloads, this::sendWithPayload);
        SettingsPanel settings = new SettingsPanel(cfg, models, worker::submit);
        panel.onModelChange(settings::setDecisionModel);
        panel.onFeatureTests(this::featureTests);
        settings.onModelChange(panel::setModel);

        api.userInterface().registerSuiteTab("FirstPick", panel);
        api.userInterface().registerSuiteTab("FirstPick settings", settings);
        api.userInterface().registerContextMenuItemsProvider(new ContextMenuItemsProvider() {
            @Override
            public List<Component> provideMenuItems(ContextMenuEvent event) {
                List<HttpRequestResponse> picked = event.selectedRequestResponses();
                if (picked.isEmpty()) return List.of();
                JMenuItem item = new JMenuItem("Rank selected with FirstPick");
                item.addActionListener(e -> rank(() -> {
                    List<Agent.Msg> out = new ArrayList<>();
                    for (HttpRequestResponse p : picked)
                        out.add(new Agent.Msg(out.size(), p.request().httpService().host(), p.request(), p.response()));
                    return out;
                }));
                return List.of(item);
            }
        });
        api.extension().registerUnloadingHandler(worker::shutdownNow);
        api.logging().logToOutput("FirstPick loaded. Set your model and API key in the FirstPick settings tab.");
    }

    private void rankHistory() {
        boolean scoped = panel.inScope.isSelected();
        rank(() -> {
            List<Agent.Msg> out = new ArrayList<>();
            for (ProxyHttpRequestResponse p : api.proxy().history())
                if (!scoped || p.finalRequest().isInScope())
                    out.add(new Agent.Msg(out.size(), p.finalRequest().httpService().host(), p.finalRequest(), p.response()));
            return out;
        });
    }

    private void rank(Callable<List<Agent.Msg>> source) {
        if (cfg.decisionModel.equals("jev") && cfg.typesafeKey.isEmpty()
                || cfg.decisionModel.equals("gemini") && cfg.geminiKey.isEmpty()) {
            panel.message("Set the " + cfg.decisionModel + " API key in the FirstPick settings tab first.");
            return;
        }
        panel.busy("Asking " + cfg.decisionModel + "...");
        worker.submit(() -> {
            try {
                List<Agent.Msg> messages = source.call();
                if (messages.isEmpty()) {
                    SwingUtilities.invokeLater(() -> panel.message("No requests. Set the target scope, then browse the site through Burp."));
                    return;
                }
                current = messages;
                List<Agent.Row> rows = agent.rank(cfg, messages, text -> SwingUtilities.invokeLater(() -> panel.busy(text)));
                String note = agent.featureNote;
                SwingUtilities.invokeLater(() -> { panel.show(rows); if (!note.isEmpty()) panel.note(note); });
            } catch (Exception e) {
                api.logging().logToError("FirstPick: " + e);
                SwingUtilities.invokeLater(() -> panel.message(String.valueOf(e.getMessage())));
            }
        });
    }

    private void toRepeater(int id) {
        HttpRequest req = requestFor(id);
        if (req != null) api.repeater().sendToRepeater(req, "FirstPick");
    }

    /** Open Repeater with the chosen payload already inserted into parameter `where`. The tester still sends it. */
    private void sendWithPayload(int id, String where, String input, String bug) {
        HttpRequest req = requestFor(id);
        if (req == null) return;
        String payload = input.replace("\r", "").replace("\n", " ");
        HttpParameterType type = null;
        for (ParsedHttpParameter p : req.parameters())
            if (p.name().equals(where)) { type = p.type(); break; }
        String tab = (bug.split(" ")[0] + " " + where);
        if (type == null) {
            api.repeater().sendToRepeater(req, tab);
            SwingUtilities.invokeLater(() -> panel.message("Parameter '" + where
                    + "' isn't in this request. Sent it unchanged \u2014 add the payload by hand in Repeater."));
            return;
        }
        String value = switch (type) {
            case URL, BODY -> URLEncoder.encode(payload, StandardCharsets.UTF_8);
            case JSON -> payload.replace("\\", "\\\\").replace("\"", "\\\"");
            default -> payload;
        };
        HttpRequest updated = req.withUpdatedParameters(HttpParameter.parameter(where, value, type));
        api.repeater().sendToRepeater(updated, tab);
        SwingUtilities.invokeLater(() -> panel.message("Sent to Repeater with the payload in '" + where
                + "'. Check it in the Repeater tab, then send it yourself."));
    }

    private HttpRequest requestFor(int id) {
        for (Agent.Msg m : current) if (m.id() == id) return m.req();
        return null;
    }

    /** One text-model call for a whole feature. Shows the test plan as a checklist; never sends to the target. */
    private void featureTests(String feature, List<Integer> ids) {
        List<Agent.Msg> msgs = current.stream().filter(m -> ids.contains(m.id())).toList();
        if (msgs.isEmpty()) { panel.message("No requests for " + feature + ". Rank proxy history first."); return; }
        panel.busy("Asking " + cfg.payloadModel + " for " + feature + " test cases...");
        worker.submit(() -> {
            try {
                Agent.FeatureResult r = agent.featureTests(cfg, feature, msgs);
                StringBuilder b = new StringBuilder("FEATURE TEST CASES \u2014 " + feature + "\n");
                b.append("From ").append(r.tests().model()).append(", based on ").append(r.requests())
                        .append(" requests. AI-generated: review each one, run only on labs or targets you may test.\n\n");
                b.append(Agent.featureText(r.tests()));
                b.append("\nSelect a request in the table and Send to Repeater to work through a test case. FirstPick never sends for you.");
                if (r.savedTo() != null) b.append("\n\nSaved to ").append(r.savedTo());
                String text = b.toString();
                SwingUtilities.invokeLater(() -> {
                    panel.showPayloads(text);
                    panel.message(r.tests().tests().size() + " test cases for " + feature + " from " + r.tests().model() + ".");
                });
            } catch (Models.ModelException e) {
                SwingUtilities.invokeLater(() -> panel.message(feature + ": " + e.getMessage()));
            } catch (RuntimeException e) {
                api.logging().logToError("FirstPick feature tests: " + e);
                SwingUtilities.invokeLater(() -> panel.message(feature + ": " + e.getMessage()));
            }
        });
    }

    private void suggestPayloads(int id, String bug) {
        Agent.Msg msg = null;
        for (Agent.Msg m : current) if (m.id() == id) msg = m;
        if (msg == null) return;
        Agent.Msg chosen = msg;
        panel.busy("Asking " + cfg.payloadModel + " for " + bug + " ideas...");
        worker.submit(() -> {
            try {
                Agent.Suggestion s = agent.suggestPayloads(cfg, chosen, bug);
                StringBuilder b = new StringBuilder("PAYLOAD IDEAS \u2014 " + bug + "\n");
                b.append("From ").append(s.model()).append(". AI-generated: review each one, run only on labs or targets you may test.\n\n");
                if (s.list().isEmpty()) b.append("  No ideas came back. Try again, or pick another row.\n");
                for (Map<String, String> x : s.list())
                    b.append("  [").append(x.get("where")).append("]  ").append(x.get("input")).append('\n')
                            .append("      ").append(x.get("why")).append('\n');
                b.append("\nPick one in the Payload box and 'Send to Repeater with payload'. FirstPick never sends for you.");
                if (s.savedTo() != null) b.append("\n\nSaved to ").append(s.savedTo());
                String text = b.toString();
                SwingUtilities.invokeLater(() -> {
                    panel.showPayloads(text);
                    panel.setPayloads(id, bug, s.list());
                    panel.message(s.list().size() + " payload ideas from " + s.model() + ". Pick one and send it to Repeater.");
                });
            } catch (Models.ModelException e) {
                SwingUtilities.invokeLater(() -> panel.message(e.getMessage()));
            }
        });
    }
}
