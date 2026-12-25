package triage;

import javax.swing.*;
import java.awt.*;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** Add or edit a saved text model. Presets fill the endpoint and model name; Test asks the model once before saving.
 *  Used from the FirstPick tab's header and from the settings tab. */
final class TextModelDialog {
    private TextModelDialog() {}

    /** provider, url, model for each preset. */
    private static final Map<String, String[]> PRESETS = new LinkedHashMap<>();
    static {
        PRESETS.put("DeepSeek", new String[]{"openai", "https://api.deepseek.com/chat/completions", "deepseek-chat"});
        PRESETS.put("Sarvam (DeepSeek)", new String[]{"openai", "https://api.sarvam.ai/v2/chat/completions", "deepseekv4.1-flash-1017"});
        PRESETS.put("Gemini", new String[]{"gemini", "", "gemini-3.5-flash-lite"});
        PRESETS.put("Ollama (this machine)", new String[]{"openai", "http://localhost:11434/v1/chat/completions", "llama3.2:3b"});
        PRESETS.put("MLX (this machine)", new String[]{"openai", "http://127.0.0.1:8081/v1/chat/completions", "mlx-community/Llama-3.2-3B-Instruct-4bit"});
        PRESETS.put("Other OpenAI-compatible", new String[]{"openai", "", ""});
    }

    /** Returns the model to save, or null if cancelled. `tester` runs on a background thread and returns a message. */
    static Config.TextModel show(Component parent, Config cfg, Config.TextModel start, Function<Config, String> tester) {
        boolean editing = start != null;
        JComboBox<String> preset = new JComboBox<>(PRESETS.keySet().toArray(new String[0]));
        JTextField name = new JTextField(28), model = new JTextField(28), url = new JTextField(28);
        JPasswordField key = new JPasswordField(28);
        JLabel keyNote = new JLabel(" ");
        JLabel result = new JLabel(" ");
        String[] provider = {"openai"};
        boolean[] nameTouched = {editing};

        Runnable sync = () -> {
            boolean gemini = "gemini".equals(provider[0]);
            url.setEnabled(!gemini);
            key.setEnabled(!gemini);
            keyNote.setText(gemini ? "Uses the Gemini API key from the FirstPick settings tab."
                    : "Blank for a model on this machine. Cloud keys are stored by Burp on this machine.");
        };
        preset.addActionListener(e -> {
            String[] p = PRESETS.get((String) preset.getSelectedItem());
            provider[0] = p[0];
            url.setText(p[1]);
            model.setText(p[2]);
            if (!nameTouched[0]) name.setText(p[2].isEmpty() ? "" : (String) preset.getSelectedItem());
            sync.run();
        });
        name.addKeyListener(new java.awt.event.KeyAdapter() {
            @Override public void keyTyped(java.awt.event.KeyEvent e) { nameTouched[0] = true; }
        });
        if (editing) {
            provider[0] = start.provider();
            name.setText(start.name());
            model.setText(start.model());
            url.setText(start.url());
            key.setText(start.key());
            preset.setSelectedItem(guessPreset(start));
            // setSelectedItem fired the listener and overwrote the fields: put the saved values back
            provider[0] = start.provider(); name.setText(start.name()); model.setText(start.model()); url.setText(start.url());
        } else {
            preset.setSelectedIndex(0);
        }
        sync.run();

        JPanel p = new JPanel(new GridBagLayout());
        int[] row = {0};
        java.util.function.BiConsumer<String, JComponent> add = (label, c) -> {
            GridBagConstraints l = new GridBagConstraints();
            l.gridx = 0; l.gridy = row[0]; l.anchor = GridBagConstraints.WEST; l.insets = new Insets(4, 0, 4, 12);
            p.add(new JLabel(label), l);
            GridBagConstraints f = new GridBagConstraints();
            f.gridx = 1; f.gridy = row[0]++; f.fill = GridBagConstraints.HORIZONTAL; f.weightx = 1; f.insets = new Insets(4, 0, 4, 0);
            p.add(c, f);
        };
        add.accept("Start from", preset);
        add.accept("Name in FirstPick", name);
        add.accept("Model name", model);
        add.accept("Endpoint URL", url);
        add.accept("API key", key);
        add.accept("", keyNote);
        JButton test = new JButton("Test");
        JPanel tr = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        tr.add(test);
        tr.add(result);
        add.accept("", tr);
        JTextArea hint = new JTextArea("The model name must match the provider's exactly, "
                + "or the call fails with 404. A hosted model receives cleaned requests: use it only on labs and targets you may test.", 3, 40);
        hint.setEditable(false); hint.setFocusable(false); hint.setOpaque(false); hint.setBorder(null);
        hint.setLineWrap(true); hint.setWrapStyleWord(true);
        hint.setFont(UIManager.getFont("Label.font"));
        hint.setForeground(UIManager.getColor("Label.disabledForeground"));
        add.accept("", hint);

        java.util.function.Supplier<Config.TextModel> read = () -> new Config.TextModel(name.getText().trim(), provider[0],
                model.getText().trim(), url.getText().trim(), new String(key.getPassword()).trim());
        test.addActionListener(e -> {
            Config.TextModel t = read.get();
            if (t.model().isEmpty()) { result.setText("Enter a model name first."); return; }
            result.setText("Testing…");
            test.setEnabled(false);
            new SwingWorker<String, Void>() {
                protected String doInBackground() { return tester.apply(cfg.withTextModel(t)); }
                protected void done() {
                    test.setEnabled(true);
                    try { result.setText(get()); } catch (Exception ex) { result.setText("Failed: " + ex.getMessage()); }
                }
            }.execute();
        });

        while (true) {
            int r = JOptionPane.showConfirmDialog(parent, p, editing ? "Edit text model" : "Add a text model",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
            if (r != JOptionPane.OK_OPTION) return null;
            Config.TextModel t = read.get();
            String problem = t.name().isEmpty() ? "Give it a name."
                    : t.name().startsWith("\uFF0B") || t.name().startsWith("<") ? "Pick a name that doesn't start with \"\uFF0B\" or \"<\"."
                    : t.model().isEmpty() ? "Enter the model name."
                    : t.model().matches(".*[\\s/?#].*") && "gemini".equals(t.provider()) ? "A Gemini model name has no spaces or slashes."
                    : "openai".equals(t.provider()) && !validUrl(t.url()) ? "Enter the endpoint URL (http:// or https://, no spaces)."
                    : !t.name().equals(editing ? start.name() : null) && cfg.textModel(t.name()) != null ? "There is already a model called " + t.name() + "."
                    : null;
            if (problem == null) return t;
            JOptionPane.showMessageDialog(parent, problem, "Text model", JOptionPane.WARNING_MESSAGE);
        }
    }

    static boolean validUrl(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            return ("http".equalsIgnoreCase(u.getScheme()) || "https".equalsIgnoreCase(u.getScheme())) && u.getHost() != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static String guessPreset(Config.TextModel t) {
        if ("gemini".equals(t.provider())) return "Gemini";
        for (Map.Entry<String, String[]> e : PRESETS.entrySet())
            if (!e.getValue()[1].isEmpty() && t.url().startsWith(e.getValue()[1].replaceAll("/v\\d.*|/chat.*", ""))) return e.getKey();
        return "Other OpenAI-compatible";
    }
}
