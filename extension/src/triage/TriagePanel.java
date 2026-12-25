package triage;

import javax.swing.*;
import javax.swing.table.*;
import java.awt.*;
import java.util.List;
import java.util.*;
import java.util.function.*;

/** The FirstPick tab: pick the model, rank the proxy history, read why, filter by bug type, send one to Repeater. */
final class TriagePanel extends JPanel {
    private static final String[] COLUMNS = {"Priority", "Feature", "Score", "Test for", "Method", "Host", "Path", "Same", "Why"};
    private static final String ALL = "All bug types";
    private static final String ALL_FEATURES = "All features";

    final JComboBox<String> model = new JComboBox<>(Models.DECISION.toArray(new String[0]));
    final JCheckBox inScope = new JCheckBox("In-scope only", true);
    final JButton rank = new JButton("Rank proxy history");
    final JComboBox<String> filter = new JComboBox<>(new String[]{ALL});
    final JComboBox<String> featureFilter = new JComboBox<>(new String[]{ALL_FEATURES});
    final JCheckBox groupByFeature = new JCheckBox("Group by feature", true);
    private final JButton toRepeater = new JButton("Send to Repeater");
    private final JButton suggest = new JButton("Suggest payloads");
    private final JButton featureTests = new JButton("Suggest test cases for feature");
    private BiConsumer<String, List<Integer>> onFeatureTests = (f, ids) -> {};
    private final JComboBox<String> payloadPick = new JComboBox<>();
    private final JButton sendWithPayload = new JButton("Send to Repeater with payload");
    private final JLabel status = new JLabel("Set your target scope, browse the site, then rank.");
    private final JLabel privacy = new JLabel();
    private final JTextArea detail = new JTextArea();
    private final List<Agent.Row> all = new ArrayList<>();
    private final List<Agent.Row> rows = new ArrayList<>();
    private final List<Map<String, String>> payloads = new ArrayList<>();
    private int payloadRowId = -1;
    private String payloadBug = "";
    private Consumer<String> onModel = m -> {};
    private boolean muting = false;

    /** Build the picked request with the chosen payload already in parameter `where`, and send it to Repeater. */
    interface PayloadSender { void send(int id, String where, String input, String bug); }

    private final AbstractTableModel data = new AbstractTableModel() {
        public int getRowCount() { return rows.size(); }
        public int getColumnCount() { return COLUMNS.length; }
        public String getColumnName(int c) { return COLUMNS[c]; }
        public Object getValueAt(int r, int c) {
            Agent.Row x = rows.get(r);
            Score.Test t = picked(x);
            return switch (c) {
                case 0 -> (t == null ? x.bucket : t.bucket()).toUpperCase(Locale.ROOT);
                case 1 -> x.feature;
                case 2 -> t != null ? String.format("%.2f", t.score()) : x.tests.isEmpty() ? "-" : String.format("%.2f", x.tests.get(0).score());
                case 3 -> String.join(", ", x.tests.stream().map(Score.Test::name).toList());
                case 4 -> x.method;
                case 5 -> x.host;
                case 6 -> x.path;
                case 7 -> x.same == 0 ? "" : "+" + x.same;
                default -> t == null ? x.reason : t.why();
            };
        }
    };
    final JTable table = new JTable(data);

    TriagePanel(Config cfg, Runnable onRank, IntConsumer sendToRepeater, BiConsumer<Integer, String> onSuggest,
                PayloadSender onSendPayload) {
        super(new BorderLayout(8, 8));
        setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        model.setSelectedItem(cfg.decisionModel);

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        for (Component comp : new Component[]{new JLabel("Model:"), model, inScope, rank,
                new JLabel("Show:"), filter, new JLabel("Feature:"), featureFilter, groupByFeature,
                toRepeater, suggest}) top.add(comp);
        JPanel payloadBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        payloadPick.setPrototypeDisplayValue("[parameter]  a reasonably long example payload here");
        for (Component comp : new Component[]{new JLabel("Payload:"), payloadPick, sendWithPayload,
                new JLabel("   "), featureTests}) payloadBar.add(comp);
        JPanel bars = new JPanel(new GridLayout(0, 1, 0, 2));
        bars.add(top);
        bars.add(payloadBar);
        JPanel head = new JPanel(new BorderLayout(0, 4));
        head.add(bars, BorderLayout.NORTH);
        head.add(status, BorderLayout.CENTER);
        head.add(privacy, BorderLayout.SOUTH);
        status.setBorder(BorderFactory.createEmptyBorder(2, 4, 0, 4));
        add(head, BorderLayout.NORTH);

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setRowHeight(table.getRowHeight() + 6);
        int[] widths = {110, 150, 45, 300, 60, 150, 250, 40, 360};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.getColumnModel().getColumn(0).setCellRenderer(new PriorityCell());
        detail.setEditable(false);
        detail.setLineWrap(true);
        detail.setWrapStyleWord(true);
        detail.setFont(new Font(Font.MONOSPACED, Font.PLAIN, table.getFont().getSize()));
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(table), new JScrollPane(detail));
        split.setResizeWeight(0.6);
        add(split, BorderLayout.CENTER);

        toRepeater.setEnabled(false);
        suggest.setEnabled(false);
        payloadPick.setEnabled(false);
        sendWithPayload.setEnabled(false);
        featureTests.setEnabled(false);
        featureTests.setToolTipText("One text-model call (the payload model, e.g. DeepSeek) describes the chosen feature "
                + "and suggests logic test cases for it. Pick a feature in the Feature menu, or select one of its rows.");
        featureTests.addActionListener(e -> {
            String f = chosenFeature();
            if (f == null) { status.setText("Pick a feature in the Feature menu, or select a row, first."); return; }
            List<Integer> ids = all.stream().filter(r -> f.equals(r.feature)).map(r -> r.id).toList();
            onFeatureTests.accept(f, ids);
        });
        suggest.setToolTipText("A text model suggests inputs to try. Labs and authorised targets only.");
        sendWithPayload.setToolTipText("Opens Repeater with this payload already in the parameter. It never sends for you.");
        sendWithPayload.addActionListener(e -> {
            int i = payloadPick.getSelectedIndex();
            if (i < 0 || i >= payloads.size() || payloadRowId < 0) return;
            Map<String, String> p = payloads.get(i);
            onSendPayload.send(payloadRowId, p.get("where"), p.get("input"), payloadBug);
        });
        rank.addActionListener(e -> onRank.run());
        toRepeater.addActionListener(e -> { int r = table.getSelectedRow(); if (r >= 0) sendToRepeater.accept(rows.get(r).id); });
        suggest.addActionListener(e -> {
            int r = table.getSelectedRow();
            if (r < 0) return;
            Agent.Row row = rows.get(r);
            Score.Test t = picked(row);
            String bug = t != null ? t.name() : row.tests.isEmpty() ? "" : row.tests.get(0).name();
            if (bug.isEmpty()) { status.setText("No bug type on this row to suggest for."); return; }
            onSuggest.accept(row.id, bug);
        });
        table.getSelectionModel().addListSelectionListener(e -> {
            int r = table.getSelectedRow();
            toRepeater.setEnabled(r >= 0);
            suggest.setEnabled(r >= 0);
            detail.setText(r < 0 ? "" : rows.get(r).detail);
            detail.setCaretPosition(0);
        });
        model.addActionListener(e -> { if (!muting) { showPrivacy(); onModel.accept((String) model.getSelectedItem()); } });
        filter.addActionListener(e -> applyFilter());
        featureFilter.addActionListener(e -> applyFilter());
        groupByFeature.addActionListener(e -> applyFilter());
        featureFilter.setToolTipText("Endpoints grouped by app feature: code rules on the path first, then the model for unclear ones.");
        showPrivacy();
    }

    void onModelChange(Consumer<String> listener) { onModel = listener; }

    void onFeatureTests(BiConsumer<String, List<Integer>> listener) { onFeatureTests = listener; }

    /** The feature picked in the Feature menu, else the selected row's feature. */
    private String chosenFeature() {
        String f = featureName(String.valueOf(featureFilter.getSelectedItem()));
        if (f != null) return f;
        int r = table.getSelectedRow();
        return r >= 0 ? rows.get(r).feature : null;
    }

    void setModel(String m) { muting = true; model.setSelectedItem(m); muting = false; showPrivacy(); }

    private void showPrivacy() {
        privacy.setText("laya".equals(model.getSelectedItem())
                ? "  laya is self-hosted: requests go only to the Laya server you set."
                : "  " + model.getSelectedItem() + " is a hosted model: cleaned requests leave this computer. Client work needs permission first.");
    }

    private Score.Test picked(Agent.Row r) {
        return r.tests.stream().filter(t -> t.name().equals(filter.getSelectedItem())).findFirst().orElse(null);
    }

    private void applyFilter() {
        rows.clear();
        String feature = featureName(String.valueOf(featureFilter.getSelectedItem()));
        List<Agent.Row> kept = new ArrayList<>();
        for (Agent.Row r : all)
            if ((feature == null || feature.equals(r.feature)) && (ALL.equals(filter.getSelectedItem()) || picked(r) != null))
                kept.add(r);
        if (!ALL.equals(filter.getSelectedItem()))
            kept.sort(Comparator.comparingDouble((Agent.Row r) -> picked(r).score()).reversed());
        if (groupByFeature.isSelected())   // stable sort: keeps the priority order inside each feature
            kept.sort(Comparator.comparingInt(r -> featureOrder(r.feature)));
        rows.addAll(kept);
        data.fireTableDataChanged();
    }

    private static int featureOrder(String f) {
        int i = new ArrayList<>(Features.ALL.keySet()).indexOf(f);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    /** "Add funds (4)" -> "Add funds"; "All features" -> null. */
    private static String featureName(String item) {
        if (ALL_FEATURES.equals(item)) return null;
        int i = item.lastIndexOf(" (");
        return i > 0 ? item.substring(0, i) : item;
    }

    void busy(String text) { rank.setEnabled(false); suggest.setEnabled(false); featureTests.setEnabled(false); status.setText(text); }

    void message(String text) {
        rank.setEnabled(true);
        suggest.setEnabled(table.getSelectedRow() >= 0);
        featureTests.setEnabled(!all.isEmpty());
        status.setText(text);
    }

    void showPayloads(String text) { detail.setText(text); detail.setCaretPosition(0); }

    /** Load the suggested payloads into the picker so they can go straight to Repeater, inserted into the parameter. */
    void setPayloads(int rowId, String bug, List<Map<String, String>> list) {
        payloadRowId = rowId;
        payloadBug = bug;
        payloads.clear();
        payloads.addAll(list);
        DefaultComboBoxModel<String> m = new DefaultComboBoxModel<>();
        for (Map<String, String> p : list) {
            String in = p.getOrDefault("input", "");
            m.addElement("[" + p.getOrDefault("where", "?") + "]  " + (in.length() > 60 ? in.substring(0, 60) + "\u2026" : in));
        }
        payloadPick.setModel(m);
        boolean any = !list.isEmpty();
        payloadPick.setEnabled(any);
        sendWithPayload.setEnabled(any);
    }

    void show(List<Agent.Row> result) {
        all.clear();
        all.addAll(result);
        TreeSet<String> names = new TreeSet<>();
        all.forEach(r -> r.tests.forEach(t -> names.add(t.name())));
        DefaultComboBoxModel<String> choices = new DefaultComboBoxModel<>();
        choices.addElement(ALL);
        names.forEach(choices::addElement);
        filter.setModel(choices);
        Map<String, Long> counts = new TreeMap<>(Comparator.comparingInt(TriagePanel::featureOrder).thenComparing(x -> x));
        all.forEach(r -> counts.merge(r.feature, 1L, Long::sum));
        DefaultComboBoxModel<String> features = new DefaultComboBoxModel<>();
        features.addElement(ALL_FEATURES);
        counts.forEach((f, n) -> features.addElement(f + " (" + n + ")"));
        featureFilter.setModel(features);
        applyFilter();
        long now = all.stream().filter(r -> r.bucket.equals("test now")).count();
        message(all.size() + " requests in " + counts.size() + " features, test now: " + now
                + ". A high score is a reason to test, not a bug.");
    }

    private static final class PriorityCell extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean focus, int r, int c) {
            Component x = super.getTableCellRendererComponent(t, v, sel, focus, r, c);
            x.setFont(x.getFont().deriveFont(Font.BOLD));
            if (!sel) x.setForeground(switch (String.valueOf(v)) {
                case "TEST NOW" -> new Color(0xD9480F);
                case "CHECK BY HAND" -> new Color(0x9C36B5);
                case "LATER" -> new Color(0xB08900);
                default -> Color.GRAY;
            });
            return x;
        }
    }
}
