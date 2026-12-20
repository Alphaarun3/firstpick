package triage;

import javax.swing.*;
import javax.swing.table.*;
import java.awt.*;
import java.util.List;
import java.util.*;
import java.util.function.*;

/** The FirstPick tab: pick the model, rank the proxy history, read why, filter by bug type, send one to Repeater. */
final class TriagePanel extends JPanel {
    private static final String[] COLUMNS = {"Priority", "Score", "Test for", "Method", "Host", "Path", "Same", "Why"};
    private static final String ALL = "All bug types";

    final JComboBox<String> model = new JComboBox<>(Models.DECISION.toArray(new String[0]));
    final JCheckBox inScope = new JCheckBox("In-scope only", true);
    final JButton rank = new JButton("Rank proxy history");
    final JComboBox<String> filter = new JComboBox<>(new String[]{ALL});
    private final JButton toRepeater = new JButton("Send to Repeater");
    private final JButton suggest = new JButton("Suggest payloads");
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
                case 1 -> t != null ? String.format("%.2f", t.score()) : x.tests.isEmpty() ? "-" : String.format("%.2f", x.tests.get(0).score());
                case 2 -> String.join(", ", x.tests.stream().map(Score.Test::name).toList());
                case 3 -> x.method;
                case 4 -> x.host;
                case 5 -> x.path;
                case 6 -> x.same == 0 ? "" : "+" + x.same;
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
                new JLabel("Show:"), filter, toRepeater, suggest}) top.add(comp);
        JPanel payloadBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        payloadPick.setPrototypeDisplayValue("[parameter]  a reasonably long example payload here");
        for (Component comp : new Component[]{new JLabel("Payload:"), payloadPick, sendWithPayload}) payloadBar.add(comp);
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
        int[] widths = {110, 45, 320, 60, 150, 250, 40, 380};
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
        showPrivacy();
    }

    void onModelChange(Consumer<String> listener) { onModel = listener; }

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
        if (ALL.equals(filter.getSelectedItem())) rows.addAll(all);
        else all.stream().filter(r -> picked(r) != null)
                .sorted(Comparator.comparingDouble((Agent.Row r) -> picked(r).score()).reversed()).forEach(rows::add);
        data.fireTableDataChanged();
    }

    void busy(String text) { rank.setEnabled(false); suggest.setEnabled(false); status.setText(text); }

    void message(String text) { rank.setEnabled(true); suggest.setEnabled(table.getSelectedRow() >= 0); status.setText(text); }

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
        applyFilter();
        long now = all.stream().filter(r -> r.bucket.equals("test now")).count();
        message(all.size() + " requests, test now: " + now + ". A high score is a reason to test, not a bug.");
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
