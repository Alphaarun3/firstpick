package triage;

import javax.swing.*;
import java.awt.*;
import java.util.function.Consumer;

/** The Settings tab: pick the decision model and the payload model, enter keys or a local endpoint, test them, and
 *  edit the prompts. Scrollable, with fields that grow to the window and a Save bar that is always visible.
 *  Everything is here, so no terminal is needed. Keys are stored by Burp on this machine. */
final class SettingsPanel extends JPanel {
    private final Config cfg;
    private final Models models;
    private final Consumer<Runnable> background;
    private Consumer<String> onModel = m -> {};
    private Runnable onTextModels = () -> {};
    private boolean muting = false;

    private final JComboBox<String> decision = new JComboBox<>(Models.DECISION.toArray(new String[0]));
    private final JPasswordField typesafeKey = new JPasswordField();
    private final JPasswordField geminiKey = new JPasswordField();
    private final JTextField geminiModel = new JTextField();
    private final JTextField layaUrl = new JTextField();
    private final JPasswordField layaKey = new JPasswordField();

    private final JComboBox<String> textModel = new JComboBox<>();
    private final JLabel textModelInfo = new JLabel(" ");
    private final JCheckBox sendRaw = new JCheckBox("Send full request + response (local models only; skips secret-stripping)");
    private final JCheckBox refine = new JCheckBox("Refine in a second call (slower, better payloads)");
    private final JTextArea prompt = new JTextArea(8, 40);
    private final JTextArea refinePrompt = new JTextArea(6, 40);
    private final JTextArea featurePrompt = new JTextArea(8, 40);

    private final JTextField resultsDir = new JTextField();
    private final JLabel decisionResult = new JLabel(" ");
    private final JLabel payloadResult = new JLabel(" ");
    private final JLabel saved = new JLabel(" ");

    private final JPanel form = new JPanel(new GridBagLayout());
    private int y = 0;

    SettingsPanel(Config cfg, Models models, Consumer<Runnable> background) {
        super(new BorderLayout());
        this.cfg = cfg;
        this.models = models;
        this.background = background;

        decision.setSelectedItem(cfg.decisionModel);
        typesafeKey.setText(cfg.typesafeKey);
        geminiKey.setText(cfg.geminiKey);
        geminiModel.setText(cfg.geminiDecisionModel);
        layaUrl.setText(cfg.layaUrl);
        layaKey.setText(cfg.layaKey);
        sendRaw.setSelected(cfg.payloadSendRaw);
        refine.setSelected(cfg.payloadRefine);
        prompt.setText(cfg.payloadPrompt);
        prompt.setLineWrap(true);
        prompt.setWrapStyleWord(true);
        refinePrompt.setText(cfg.refinePrompt);
        featurePrompt.setText(cfg.featurePrompt);
        featurePrompt.setLineWrap(true);
        featurePrompt.setWrapStyleWord(true);
        refinePrompt.setLineWrap(true);
        refinePrompt.setWrapStyleWord(true);
        resultsDir.setText(cfg.resultsDir);

        form.setBorder(BorderFactory.createEmptyBorder(16, 22, 20, 22));

        section("Which request to test first", "Ranks your proxy history. Pick the decision model and add its key.");
        field("Decision model", decision);
        JButton testDecision = new JButton("Test decision model");
        buttonRow(testDecision, decisionResult);
        field("TypeSafe API key (jev)", typesafeKey);
        field("Gemini API key", geminiKey);
        field("Gemini decision model", geminiModel);
        field("Laya server URL", layaUrl);
        field("Laya API key (if set on server)", layaKey);
        hint("Laya runs on your machine: start it with  bash laya/start.sh  (Docker, CPU only). Its key is in "
                + "~/.config/firstpick/laya.env. Leave the key blank if laya-serve runs without LAYA_API_KEY.");
        hint("Keys you save are stored in plain text in Burp\u2019s extension preferences (~/.java/.userPrefs/burp/extensions/) on this machine. "
                + "Removing the extension from Burp can clear them: keep your own copy of each key.");

        section("Text models", "Write payload ideas, test cases and feature labels. Save as many as you like and switch "
                + "between them here or from the FirstPick tab.");
        field("Active text model", textModel);
        wide(textModelInfo);
        JButton add = new JButton("Add model\u2026"), edit = new JButton("Edit\u2026"), remove = new JButton("Remove");
        JPanel tm = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        tm.add(add); tm.add(edit); tm.add(remove);
        wide(tm);
        JButton testPayload = new JButton("Test active text model");
        buttonRow(testPayload, payloadResult);
        wide(refine);
        wide(sendRaw);
        hint("Add model offers presets for DeepSeek, Sarvam, Gemini, Ollama and MLX. Any OpenAI-compatible endpoint works (key sent as Bearer).\n"
                + "DeepSeek:  https://api.deepseek.com/chat/completions      "
                + "Sarvam (DeepSeek):  https://api.sarvam.ai/v2/chat/completions      "
                + "Ollama:  http://localhost:11434/v1/chat/completions      "
                + "MLX:  http://<mac-ip>:8081/v1/chat/completions\n"
                + "The Payload model must match the provider's model name EXACTLY, or you get a 404 \u2014 "
                + "DeepSeek: deepseek-chat,  Sarvam: deepseekv4.1-flash-1017,  Ollama: llama3.2:3b,  MLX: mlx-community/Llama-3.2-3B-Instruct-4bit.");
        area("Payload prompt", prompt);
        area("Refine prompt", refinePrompt);
        area("Feature test-case prompt", featurePrompt);
        hint("Generate test cases uses the active text model too. $feature and $requests are filled in.");

        section("Saving", null);
        field("Results folder", resultsDir);

        JScrollPane scroll = new JScrollPane(form,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        add(scroll, BorderLayout.CENTER);

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 10));
        bar.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, lineColor()));
        JButton save = new JButton("Save settings");
        bar.add(save);
        bar.add(saved);
        add(bar, BorderLayout.SOUTH);

        decision.addActionListener(e -> { if (!muting) { pull(); cfg.save(); onModel.accept((String) decision.getSelectedItem()); } });
        textModel.addActionListener(e -> {
            if (muting || textModel.getSelectedItem() == null) return;
            cfg.useTextModel((String) textModel.getSelectedItem());
            cfg.save();
            syncProvider();
            onTextModels.run();
        });
        add.addActionListener(e -> addTextModel());
        edit.addActionListener(e -> {
            Config.TextModel cur = cfg.textModel(cfg.activeTextModel);
            Config.TextModel t = TextModelDialog.show(this, cfg, cur, c -> models.testConnection(c, true));
            if (t == null) return;
            cfg.putTextModel(cur.name(), t);
            cfg.useTextModel(t.name());
            cfg.save();
            reloadTextModels();
            onTextModels.run();
        });
        remove.addActionListener(e -> {
            if (cfg.textModels.size() <= 1) { payloadResult.setText("  Keep at least one text model."); return; }
            String n = cfg.activeTextModel;
            if (JOptionPane.showConfirmDialog(this, "Remove the text model \"" + n + "\" and its saved key?", "Remove text model",
                    JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
            cfg.removeTextModel(n);
            cfg.save();
            reloadTextModels();
            onTextModels.run();
        });
        save.addActionListener(e -> { pull(); cfg.save(); saved.setText("  Saved."); });
        testDecision.addActionListener(e -> test(decisionResult, false));
        testPayload.addActionListener(e -> test(payloadResult, true));

        reloadTextModels();
    }

    /** Show where the active text model lives; full requests can only go to an OpenAI-compatible endpoint. */
    private void syncProvider() {
        Config.TextModel t = cfg.textModel(cfg.activeTextModel);
        boolean openai = t != null && "openai".equals(t.provider());
        sendRaw.setEnabled(openai);
        textModelInfo.setForeground(UIManager.getColor("Label.disabledForeground"));   // plain text: Burp shows no HTML in labels
        textModelInfo.setText(t == null ? " " : (openai ? t.url() : "Gemini API, uses the Gemini key above")
                + " \u00B7 model " + t.model() + (openai ? (t.key().isEmpty() ? " \u00B7 no key" : " \u00B7 key saved") : "")
                + (t.local() ? " \u00B7 runs on your network" : ""));
    }

    /** Refill the list of saved text models (after a change here or in the FirstPick tab). */
    void reloadTextModels() {
        muting = true;
        textModel.removeAllItems();
        for (Config.TextModel t : cfg.textModels) textModel.addItem(t.name());
        textModel.setSelectedItem(cfg.activeTextModel);
        muting = false;
        syncProvider();
    }

    void onTextModelsChange(Runnable r) { onTextModels = r; }

    private void addTextModel() {
        Config.TextModel t = TextModelDialog.show(this, cfg, null, c -> models.testConnection(c, true));
        if (t == null) return;
        cfg.putTextModel(null, t);
        cfg.useTextModel(t.name());
        cfg.save();
        reloadTextModels();
        onTextModels.run();
    }

    private void test(JLabel where, boolean payload) {
        pull();
        cfg.save();
        where.setText("Testing\u2026");
        background.accept(() -> {
            String msg = models.testConnection(cfg, payload);
            SwingUtilities.invokeLater(() -> where.setText("  " + msg));
        });
    }

    private void pull() {
        cfg.decisionModel = (String) decision.getSelectedItem();
        cfg.typesafeKey = new String(typesafeKey.getPassword()).trim();
        cfg.geminiKey = new String(geminiKey.getPassword()).trim();
        cfg.geminiDecisionModel = geminiModel.getText().trim();
        cfg.layaUrl = layaUrl.getText().trim();
        cfg.layaKey = new String(layaKey.getPassword()).trim();
        cfg.payloadSendRaw = sendRaw.isSelected();
        cfg.payloadRefine = refine.isSelected();
        cfg.refinePrompt = refinePrompt.getText();
        cfg.featurePrompt = featurePrompt.getText();
        cfg.resultsDir = resultsDir.getText().trim();
        cfg.payloadPrompt = prompt.getText();
    }

    void onModelChange(Consumer<String> listener) { onModel = listener; }

    void setDecisionModel(String m) { muting = true; decision.setSelectedItem(m); muting = false; }

    // ---- layout helpers ----

    private void section(String title, String desc) {
        if (y > 0) form.add(Box.createVerticalStrut(18), gc(0, 2, 0, GridBagConstraints.NONE, new Insets(0, 0, 0, 0)));
        JLabel t = new JLabel(title);
        t.setFont(t.getFont().deriveFont(Font.BOLD, t.getFont().getSize() + 3f));
        form.add(t, gc(0, 2, 1, GridBagConstraints.HORIZONTAL, new Insets(2, 0, 2, 0)));
        form.add(new JSeparator(), gc(0, 2, 1, GridBagConstraints.HORIZONTAL, new Insets(2, 0, desc == null ? 10 : 4, 0)));
        if (desc != null) form.add(muted(desc), gc(0, 2, 1, GridBagConstraints.HORIZONTAL, new Insets(0, 0, 10, 0)));
    }

    private void field(String label, JComponent comp) {
        int row = y;
        JLabel l = new JLabel(label);
        GridBagConstraints cl = gc(0, 1, 0, GridBagConstraints.NONE, new Insets(5, 0, 5, 14));
        cl.gridy = row;
        form.add(l, cl);
        GridBagConstraints cf = gc(1, 1, 1, GridBagConstraints.HORIZONTAL, new Insets(5, 0, 5, 0));
        cf.gridy = row;
        form.add(comp, cf);
    }

    private void buttonRow(JButton b, JLabel result) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        p.add(b);
        p.add(result);
        GridBagConstraints c = gc(1, 1, 1, GridBagConstraints.HORIZONTAL, new Insets(2, 0, 8, 0));
        form.add(p, c);
    }

    private void wide(JComponent comp) {
        form.add(comp, gc(1, 1, 1, GridBagConstraints.HORIZONTAL, new Insets(2, 0, 2, 0)));
    }

    private void area(String label, JTextArea ta) {
        int row = y;
        JLabel l = new JLabel(label);
        GridBagConstraints cl = gc(0, 1, 0, GridBagConstraints.NONE, new Insets(8, 0, 6, 14));
        cl.gridy = row;
        cl.anchor = GridBagConstraints.NORTHWEST;
        form.add(l, cl);
        GridBagConstraints cf = gc(1, 1, 1, GridBagConstraints.BOTH, new Insets(8, 0, 6, 0));
        cf.gridy = row;
        form.add(new JScrollPane(ta), cf);
    }

    private void hint(String text) {
        JTextArea a = new JTextArea(text);
        a.setEditable(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        a.setOpaque(false);
        a.setBorder(null);
        a.setFocusable(false);
        a.setFont(a.getFont().deriveFont(a.getFont().getSize() - 1f));
        Color c = UIManager.getColor("Label.disabledForeground");
        if (c != null) a.setForeground(c);
        form.add(a, gc(1, 1, 1, GridBagConstraints.HORIZONTAL, new Insets(0, 0, 8, 0)));
    }

    private JComponent muted(String text) {
        JLabel l = new JLabel(text);
        l.setFont(l.getFont().deriveFont(l.getFont().getSize() - 1f));
        Color c = UIManager.getColor("Label.disabledForeground");
        if (c != null) l.setForeground(c);
        return l;
    }

    /** One constraint, advancing the row counter. gridx/gridwidth/weightx/fill/insets set; anchor WEST. */
    private GridBagConstraints gc(int x, int w, double wx, int fill, Insets insets) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = x;
        c.gridy = y++;
        c.gridwidth = w;
        c.weightx = wx;
        c.fill = fill;
        c.anchor = GridBagConstraints.WEST;
        c.insets = insets;
        return c;
    }

    private static Color lineColor() {
        Color c = UIManager.getColor("Separator.foreground");
        if (c == null) c = UIManager.getColor("controlShadow");
        return c == null ? Color.GRAY : c;
    }
}
