package triage;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.*;
import javax.swing.tree.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.font.TextAttribute;
import java.awt.geom.RoundRectangle2D;
import java.util.List;
import java.util.*;
import java.util.function.Supplier;

/** The FirstPick tab. One header (target, models, Rank), a feature tree on the left like Burp's site map, the
 *  selected feature's requests and test cases in the middle, and an inspector below that changes with what is
 *  selected. Actions sit next to the thing they act on. Everything shown lives in the Assessment and is saved. */
final class TriagePanel extends JPanel {

    /** What the tab asks the extension to do. The panel itself never calls a model or sends a request. */
    interface Actions {
        void rank();
        void cancelRank();
        void crawl();                       // GET-only crawl of Burp's target scope (Community has no crawler)
        void stopCrawl();
        void toRepeater(Agent.Msg m, String tab);
        void suggest(int rowId, String bug);
        void sendPayload(int rowId, String where, String input, String bug);
        void featureTests(String feature, List<Integer> ids);
        void exportFile();
        void importFile();
        void newAssessment();
        void showCalls();
        void modelChanged(String model);
        void textModelChanged(String name); // one of the saved text models was picked
        void addTextModel();                // "Add model…" in the text-model list
        void changed();                     // a status, note, tick or evidence changed: save soon
    }

    /** Burp's own read-only request and response editors, side by side. */
    interface RequestView { Component component(); void show(Agent.Msg m); }

    private static final String ALL_BUGS = "All";
    private static final String[] REQ_COLUMNS = {"Priority", "Method", "Path", "Test for", "Score", "Copies", "Feature"};
    private static final String[] CASE_COLUMNS = {"Status", "#", "Test case", "Risk", "Uses", "Notes"};
    private static final List<String> BUCKETS = List.of("test now", "check by hand", "later", "skip");

    private final Config cfg;
    private final Assessment store;
    private final Actions act;
    private final RequestView view, evidenceView;
    private final Supplier<Look> looks;
    private Look look = Look.fallback();

    // header
    final JComboBox<String> model = new JComboBox<>(Models.DECISION.toArray(new String[0]));
    final JComboBox<String> scope = new JComboBox<>(new String[]{"In-scope requests", "All proxy history"});
    private static final String ADD_MODEL = "\uFF0B  Add model\u2026";
    final JComboBox<String> textModel = new JComboBox<>();
    private final AccentButton rank = new AccentButton("Rank proxy history");
    private final JLabel keyWarning = new JLabel();
    private final JButton crawlButton = new JButton("Crawl scope");
    private boolean crawling;
    private final JLabel saved = new JLabel(" ");
    private final JButton assessmentMenu = new JButton("Assessment ▾");
    private final Strip strip = new Strip();
    private boolean stripHidden = false;
    private boolean running = false;

    // sidebar
    private final JTextField treeSearch = new JTextField();
    private final DefaultMutableTreeNode root = new DefaultMutableTreeNode("All features");
    private final DefaultTreeModel treeModel = new DefaultTreeModel(root);
    private final JTree tree = new JTree(treeModel);
    private String feature = null;                     // null = all features
    private boolean syncing = false;

    // feature header
    private final JLabel featureTitle = new JLabel("All features");
    private final JLabel featureMeta = new JLabel(" ");
    private final JLabel featureNote = new JLabel();
    private final JButton generate = new JButton("✦  Generate test cases");

    // middle
    private final CardLayout mainCards = new CardLayout();
    private final JPanel main = new JPanel(mainCards);
    private final JLabel emptyKey = new JLabel();
    private final JTabbedPane topTabs = new JTabbedPane();
    private final JTextField pathSearch = new JTextField();
    private final Map<String, JToggleButton> chips = new LinkedHashMap<>();
    private final JComboBox<String> bugType = new JComboBox<>(new String[]{ALL_BUGS});
    private final List<Agent.Row> rows = new ArrayList<>();
    private final List<Assessment.Case> cases = new ArrayList<>();
    private final JLabel caseDone = new JLabel();
    private final Segments segments = new Segments();
    private final JLabel caseLegend = new JLabel();
    private final JToggleButton casesAll = new JToggleButton("All", true), casesTodo = new JToggleButton("To do"),
            casesFail = new JToggleButton("Fail");
    private TableColumn featureColumn;

    // inspector
    private final CardLayout inspCards = new CardLayout();
    private final JPanel inspector = new JPanel(inspCards);
    private final JLabel rowPill = new JLabel(), rowTitle = new JLabel(), rowHost = new JLabel(), rowNote = new JLabel();
    private final JButton rowRepeater = new JButton("Send to Repeater");
    private final JButton rowSuggest = new JButton("✦  Suggest payloads ▾");
    private final JTabbedPane rowTabs = new JTabbedPane();
    private final JTextArea notes = new JTextArea();
    private final JPanel rowViewHolder = new JPanel(new BorderLayout());
    private final List<Map<String, String>> payloadList = new ArrayList<>();
    private final JLabel payloadInfo = new JLabel();
    private final JLabel casePill = new JLabel(), caseTitle = new JLabel(), caseRisk = new JLabel();
    private final JButton pass = new JButton("✓ Pass"), fail = new JButton("✗ Fail"), na = new JButton("N/A");
    private final JButton caseRepeater = new JButton("Send to Repeater");
    private final JTabbedPane caseTabs = new JTabbedPane();
    private final JPanel caseLeft = new JPanel(), caseRight = new JPanel();
    private final JPanel caseViewHolder = new JPanel(new BorderLayout());
    private final DefaultListModel<Assessment.Evidence> evidenceModel = new DefaultListModel<>();
    private final JList<Assessment.Evidence> evidenceList = new JList<>(evidenceModel);
    private Agent.Row shownRow;
    private Assessment.Case shownCase;
    private Agent.Msg shownMsg;

    // status bar
    private final JLabel status = new JLabel("Set your target scope, browse the site, then rank.");
    private final JProgressBar progress = new JProgressBar();
    private final JLabel hint = new JLabel("A high score is a reason to test, not a bug.");

    private final AbstractTableModel reqData = new AbstractTableModel() {
        public int getRowCount() { return rows.size(); }
        public int getColumnCount() { return REQ_COLUMNS.length; }
        public String getColumnName(int c) { return REQ_COLUMNS[c]; }
        public Object getValueAt(int r, int c) {
            Agent.Row x = rows.get(r);
            Score.Test t = picked(x);
            return switch (c) {
                case 0 -> t == null ? x.bucket : t.bucket();
                case 1 -> x.method;
                case 2 -> x;
                case 3 -> x.tests.stream().map(Score.Test::name).toList();
                case 4 -> t != null ? t.score() : x.tests.isEmpty() ? -1.0 : x.tests.get(0).score();
                case 5 -> x.same == 0 ? "—" : "+" + x.same;
                default -> x.feature;
            };
        }
    };
    final JTable table = new JTable(reqData);

    private final AbstractTableModel caseData = new AbstractTableModel() {
        public int getRowCount() { return cases.size(); }
        public int getColumnCount() { return CASE_COLUMNS.length; }
        public String getColumnName(int c) { return CASE_COLUMNS[c]; }
        public boolean isCellEditable(int r, int c) { return c == 0 || c == 5; }
        public Object getValueAt(int r, int c) {
            Assessment.Case x = cases.get(r);
            return switch (c) {
                case 0 -> x.status;
                case 1 -> caseNumber(x);
                case 2 -> x.title;
                case 3 -> x.risk;
                case 4 -> String.join(", ", x.uses);
                default -> x.notes.isBlank() ? "—" : x.notes.replace('\n', ' ');
            };
        }
        public void setValueAt(Object v, int r, int c) {
            Assessment.Case x = cases.get(r);
            synchronized (store) {
                if (c == 0) x.status = String.valueOf(v);
                else if (c == 5 && !"—".equals(v)) x.notes = String.valueOf(v);
            }
            act.changed();
            refreshCasesOnly();
            if (x == shownCase) showCase(x);
        }
    };
    final JTable caseTable = new JTable(caseData);

    TriagePanel(Config cfg, Assessment store, Actions act, RequestView view, RequestView evidenceView, Supplier<Look> looks) {
        super(new BorderLayout());
        this.cfg = cfg;
        this.store = store;
        this.act = act;
        this.view = view;
        this.evidenceView = evidenceView;
        this.looks = looks;
        this.look = looks.get();

        JPanel north = new JPanel(new BorderLayout());
        north.add(header(), BorderLayout.NORTH);
        north.add(strip, BorderLayout.SOUTH);
        add(north, BorderLayout.NORTH);

        JSplitPane body = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sidebar(), middle());
        body.setOneTouchExpandable(true);            // a small screen can fold the tree away
        body.setDividerLocation(290);
        body.setResizeWeight(0);
        body.setBorder(null);
        add(body, BorderLayout.CENTER);
        add(statusBar(), BorderLayout.SOUTH);

        keys();
        // These show text from proxy history, imported files and models: never as HTML.
        for (JComponent c : new JComponent[]{rowHost, rowTitle, featureTitle, featureMeta, caseRisk, caseTitle})
            c.putClientProperty("html.disable", Boolean.TRUE);
        for (JTable t : new JTable[]{table, caseTable, payloadTable})
            for (int i = 0; i < t.getColumnModel().getColumnCount(); i++) {
                TableColumn col = t.getColumnModel().getColumn(i);
                if (col.getCellRenderer() == null) col.setCellRenderer(new DefaultTableCellRenderer());
                if (col.getCellRenderer() instanceof JComponent r) r.putClientProperty("html.disable", Boolean.TRUE);
            }
        addHierarchyListener(e -> {                   // Burp's theme or font may have changed while we were hidden
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && isShowing()) applyLook();
        });
        syncing = true;                                // showing the saved choice is not a change: don't report it
        model.setSelectedItem(cfg.decisionModel);
        syncing = false;
        textModels();
        applyLook();
        refresh();
    }

    // ================= building =================

    private JComponent header() {
        JPanel h = new JPanel(new BorderLayout(12, 0));
        h.setBorder(new EmptyBorder(8, 14, 8, 14));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        left.setOpaque(false);
        JLabel brand = new JLabel("FirstPick", new Logo(30), SwingConstants.LEFT);
        brand.setIconTextGap(8);
        brand.setName("brand");
        left.add(brand);
        left.add(new JSeparator(SwingConstants.VERTICAL) {{ setPreferredSize(new Dimension(1, 30)); }});
        left.add(field("Target", scope));
        left.add(field("Decision model", model));
        textModel.setToolTipText("Writes payload ideas, test cases and feature labels. Pick a saved model, or add one.");
        textModel.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean f) {
                super.getListCellRendererComponent(l, v, i, sel, f);
                Config.TextModel t = v == null ? null : cfg.textModel(String.valueOf(v));
                if (ADD_MODEL.equals(v)) { setForeground(look.accent()); if (i >= 0) setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(1, 0, 0, 0, look.line()), new EmptyBorder(4, 6, 4, 6))); }
                else if (i >= 0) setBorder(new EmptyBorder(4, 6, 4, 6));
                if (t != null && i >= 0) setText(t.name() + "   \u00B7 "
                        + ("gemini".equals(t.provider()) ? "Gemini" : t.local() ? "your network" : t.url().replaceAll("https?://([^/@]+).*", "$1")));
                return this;
            }
        });
        textModel.addActionListener(e -> {
            if (syncing) return;
            Object v = textModel.getSelectedItem();
            if (ADD_MODEL.equals(v)) {
                syncing = true; textModel.setSelectedItem(cfg.activeTextModel); syncing = false;   // keep showing the active one
                act.addTextModel();
            } else if (v != null && !v.equals(cfg.activeTextModel)) {
                act.textModelChanged(String.valueOf(v));
            }
        });
        left.add(field("Text model", textModel));
        rank.setToolTipText("Shows what it will cost first. Ctrl+Enter");
        left.add(rank);
        crawlButton.setToolTipText("Visit the pages in your Burp target scope (GET only) so there is more to rank.");
        crawlButton.addActionListener(e -> { if (crawling) act.stopCrawl(); else act.crawl(); });
        left.add(crawlButton);
        keyWarning.setVisible(false);
        left.add(keyWarning);
        h.add(left, BorderLayout.CENTER);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        right.setOpaque(false);
        right.add(saved);
        JPopupMenu menu = new JPopupMenu();
        menu.add(item("Export…", "Save everything to a file you choose. It holds full requests: keep it private.", act::exportFile));
        menu.add(item("Import…", "Open an exported assessment. No model is called.", act::importFile));
        menu.add(item("New assessment…", "Clear everything and start again.", act::newAssessment));
        menu.addSeparator();
        menu.add(item("AI call log…", "Every model call: when, which model, what for, tokens.", act::showCalls));
        assessmentMenu.addActionListener(e -> menu.show(assessmentMenu, 0, assessmentMenu.getHeight()));
        right.add(assessmentMenu);
        h.add(right, BorderLayout.EAST);

        rank.addActionListener(e -> { if (running) act.cancelRank(); else act.rank(); });
        model.addActionListener(e -> { if (!syncing) { act.modelChanged((String) model.getSelectedItem()); updateStrip(); checkKeys(); } });
        scope.setToolTipText("Rank only requests in Burp's target scope, or all of proxy history.");
        return h;
    }

    private static JComponent field(String caption, JComponent c) {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        JLabel l = new JLabel(caption.toUpperCase(Locale.ROOT));
        l.setName("caption");
        l.setAlignmentX(0);
        c.setAlignmentX(0);
        p.add(l);
        p.add(c);
        return p;
    }

    private static JMenuItem item(String text, String tip, Runnable r) {
        JMenuItem i = new JMenuItem(text);
        i.setToolTipText(tip);
        i.addActionListener(e -> r.run());
        return i;
    }

    private JComponent sidebar() {
        JPanel side = new JPanel(new BorderLayout());
        JPanel top = new JPanel(new BorderLayout(0, 6));
        top.setBorder(new EmptyBorder(10, 12, 6, 12));
        JLabel cap = new JLabel("FEATURES");
        cap.setName("caption");
        top.add(cap, BorderLayout.NORTH);
        treeSearch.putClientProperty("JTextField.placeholderText", "Filter endpoints");
        treeSearch.setToolTipText("Filter endpoints by path");
        treeSearch.getDocument().addDocumentListener(onType(this::rebuildTree));
        top.add(treeSearch, BorderLayout.CENTER);
        side.add(top, BorderLayout.NORTH);

        tree.setRootVisible(true);
        tree.setShowsRootHandles(true);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.setCellRenderer(new TreeCell());
        tree.setRowHeight(0);
        ToolTipManager.sharedInstance().registerComponent(tree);
        tree.addTreeSelectionListener(e -> onTreeSelect());
        JScrollPane sp = new JScrollPane(tree);
        sp.setBorder(null);
        sp.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);   // long paths are cut with …; hover shows them
        tree.addComponentListener(new ComponentAdapter() {      // rows stretch to the sidebar's width so counts line up
            @Override public void componentResized(ComponentEvent e) { measureIndent(); refreshTreeWidths(); }
        });
        side.add(sp, BorderLayout.CENTER);

        JPanel legend = new JPanel(new GridLayout(0, 2, 8, 4));
        legend.setBorder(new EmptyBorder(8, 12, 10, 12));
        legend.add(legendItem(new Badge("2"), "test now"));
        legend.add(legendItem(new Pill("3/8", true), "cases done"));
        for (String b : BUCKETS) legend.add(legendItem(new Pill(Look.shortPriority(b), b), cap(b)));
        legend.setName("legend");
        side.add(legend, BorderLayout.SOUTH);
        side.setMinimumSize(new Dimension(0, 0));
        return side;
    }

    private static JComponent legendItem(JComponent mark, String text) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        p.setOpaque(false);
        p.add(mark);
        JLabel l = new JLabel(text);
        l.setName("muted");
        p.add(l);
        return p;
    }

    private JComponent middle() {
        JPanel m = new JPanel(new BorderLayout());
        JPanel head = new JPanel(new BorderLayout(12, 0));
        head.setBorder(new EmptyBorder(10, 18, 8, 18));
        JPanel titles = new JPanel();
        titles.setOpaque(false);
        titles.setLayout(new BoxLayout(titles, BoxLayout.Y_AXIS));
        featureTitle.setName("title");
        featureMeta.setName("muted");
        featureNote.setName("error");
        titles.add(featureTitle);
        titles.add(featureMeta);
        titles.add(featureNote);
        head.add(titles, BorderLayout.CENTER);
        JPanel gen = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 6));
        gen.setOpaque(false);
        gen.add(generate);
        head.add(gen, BorderLayout.EAST);
        generate.addActionListener(e -> {
            if (feature == null) return;
            List<Integer> ids;
            synchronized (store) { ids = store.rows.stream().filter(r -> feature.equals(r.feature)).map(r -> r.id).toList(); }
            act.featureTests(feature, ids);
        });
        m.add(head, BorderLayout.NORTH);

        main.add(emptyState(), "empty");
        JSplitPane work = new JSplitPane(JSplitPane.VERTICAL_SPLIT, topTabs, inspector());
        work.setResizeWeight(0.55);
        work.setBorder(null);
        main.add(work, "work");
        m.add(main, BorderLayout.CENTER);

        topTabs.addTab("Requests", requestsTab());
        topTabs.addTab("Test cases", casesTab());
        topTabs.addChangeListener(e -> {
            if (topTabs.getSelectedIndex() == 0 && table.getSelectedRow() >= 0) showRow(rows.get(table.getSelectedRow()));
            else if (topTabs.getSelectedIndex() == 1 && caseTable.getSelectedRow() >= 0) showCase(cases.get(caseTable.getSelectedRow()));
        });
        return m;
    }

    private JComponent emptyState() {
        JPanel outer = new JPanel(new GridBagLayout());
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        JLabel mark = new JLabel(new Logo(72));
        mark.setAlignmentX(0);
        p.add(mark);
        p.add(Box.createVerticalStrut(12));
        JLabel t = new JLabel("Start an assessment");
        t.setName("title");
        p.add(t);
        p.add(Box.createVerticalStrut(14));
        String[][] steps = {
                {"1", "Add your target to Burp's scope (Target → Scope)."},
                {"2", "Browse the app through Burp's proxy. Log in and use every feature."},
                {"3", "Click Rank proxy history. FirstPick shows what it will cost before it calls any model."}};
        for (String[] s : steps) {
            JLabel l = new JLabel(s[1], new Step(s[0]), SwingConstants.LEFT);
            l.setIconTextGap(10);
            l.setBorder(new EmptyBorder(4, 0, 4, 0));
            p.add(l);
        }
        p.add(Box.createVerticalStrut(10));
        emptyKey.setName("error");
        p.add(emptyKey);
        p.add(Box.createVerticalStrut(6));
        JLabel imp = new JLabel("Have an exported assessment? Open it from Assessment → Import…");
        imp.setName("muted");
        p.add(imp);
        outer.add(p);
        return outer;
    }

    private JComponent requestsTab() {
        JPanel p = new JPanel(new BorderLayout());
        JPanel filters = new JPanel(new BorderLayout(10, 0));
        filters.setBorder(new EmptyBorder(6, 12, 6, 12));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        left.setOpaque(false);
        pathSearch.setColumns(18);
        pathSearch.putClientProperty("JTextField.placeholderText", "Search path");
        pathSearch.setToolTipText("Search path");
        pathSearch.getDocument().addDocumentListener(onType(this::refreshRowsOnly));
        left.add(pathSearch);
        for (String b : BUCKETS) {
            JToggleButton chip = new JToggleButton(cap(b));
            chip.setToolTipText("Show only " + b + " (combine several, or none for all)");
            chip.addActionListener(e -> refreshRowsOnly());
            chips.put(b, chip);
            left.add(chip);
        }
        filters.add(left, BorderLayout.CENTER);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        right.setOpaque(false);
        right.add(new JLabel("Bug type"));
        bugType.addActionListener(e -> { if (!syncing) refreshRowsOnly(); });
        right.add(bugType);
        filters.add(right, BorderLayout.EAST);
        p.add(filters, BorderLayout.NORTH);

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setShowVerticalLines(false);
        table.setFillsViewportHeight(true);
        table.setAutoCreateRowSorter(false);
        int[] w = {120, 64, 330, 260, 130, 64, 150};
        for (int i = 0; i < w.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        table.getColumnModel().getColumn(0).setCellRenderer(new PillCell(false));
        table.getColumnModel().getColumn(1).setCellRenderer(new MethodCell());
        table.getColumnModel().getColumn(2).setCellRenderer(new PathCell());
        table.getColumnModel().getColumn(3).setCellRenderer(new TagsCell());
        table.getColumnModel().getColumn(4).setCellRenderer(new ScoreCell());
        table.getColumnModel().getColumn(5).setCellRenderer(new MutedCell());
        table.getColumnModel().getColumn(6).setCellRenderer(new MutedCell());
        featureColumn = table.getColumnModel().getColumn(6);
        table.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            int r = table.getSelectedRow();
            if (r >= 0 && r < rows.size()) showRow(rows.get(r));
        });
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && shownMsg != null) act.toRepeater(shownMsg, "FirstPick");
            }
        });
        JScrollPane sp = new JScrollPane(table);
        sp.setBorder(null);
        p.add(sp, BorderLayout.CENTER);
        return p;
    }

    private JComponent casesTab() {
        JPanel p = new JPanel(new BorderLayout());
        JPanel bar = new JPanel(new BorderLayout(10, 0));
        bar.setBorder(new EmptyBorder(6, 12, 6, 12));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        left.setOpaque(false);
        caseDone.setName("bold");
        left.add(caseDone);
        left.add(segments);
        caseLegend.setName("muted");
        left.add(caseLegend);
        bar.add(left, BorderLayout.CENTER);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        right.setOpaque(false);
        ButtonGroup g = new ButtonGroup();
        for (JToggleButton b : new JToggleButton[]{casesAll, casesTodo, casesFail}) {
            g.add(b);
            right.add(b);
            b.addActionListener(e -> refreshCasesOnly());
        }
        bar.add(right, BorderLayout.EAST);
        p.add(bar, BorderLayout.NORTH);

        caseTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        caseTable.setShowVerticalLines(false);
        caseTable.setFillsViewportHeight(true);
        caseTable.putClientProperty("JTable.autoStartsEdit", Boolean.FALSE);     // P / F / N mark, they don't edit
        caseTable.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        int[] w = {120, 40, 380, 80, 280, 300};
        for (int i = 0; i < w.length; i++) caseTable.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        caseTable.getColumnModel().getColumn(0).setCellRenderer(new PillCell(true));
        caseTable.getColumnModel().getColumn(0).setCellEditor(
                new DefaultCellEditor(new JComboBox<>(Assessment.STATUSES.toArray(new String[0]))));
        caseTable.getColumnModel().getColumn(1).setCellRenderer(new MutedCell());
        caseTable.getColumnModel().getColumn(3).setCellRenderer(new RiskCell());
        caseTable.getColumnModel().getColumn(4).setCellRenderer(new CodeCell());
        caseTable.getColumnModel().getColumn(5).setCellRenderer(new MutedCell());
        caseTable.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            int r = caseTable.getSelectedRow();
            if (r >= 0 && r < cases.size()) showCase(cases.get(r));
        });
        JScrollPane sp = new JScrollPane(caseTable);
        sp.setBorder(null);
        p.add(sp, BorderLayout.CENTER);
        return p;
    }

    private JComponent inspector() {
        JLabel none = new JLabel("Select a request or a test case to see it here.", SwingConstants.CENTER);
        none.setName("muted");
        inspector.add(none, "none");

        // ---- a ranked request ----
        JPanel row = new JPanel(new BorderLayout());
        JPanel rh = new JPanel(new BorderLayout(10, 0));
        rh.setBorder(new EmptyBorder(6, 14, 6, 14));
        JPanel rl = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        rl.setOpaque(false);
        rowTitle.setName("code-bold");
        rowHost.setName("muted");
        rowNote.setName("error");
        rl.add(rowPill); rl.add(rowTitle); rl.add(rowHost); rl.add(rowNote);
        rh.add(rl, BorderLayout.CENTER);
        JPanel rr = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        rr.setOpaque(false);
        rowRepeater.setToolTipText("Open this request in Repeater. Ctrl+R. FirstPick never sends it for you.");
        rowSuggest.setToolTipText("A text model suggests inputs to try for a bug type. Labs and authorised targets only.");
        rr.add(rowRepeater); rr.add(rowSuggest);
        rh.add(rr, BorderLayout.EAST);
        row.add(rh, BorderLayout.NORTH);
        notes.setEditable(false);
        notes.setLineWrap(true);
        notes.setWrapStyleWord(true);
        notes.setBorder(new EmptyBorder(8, 12, 8, 12));
        rowTabs.addTab("AI notes", new JScrollPane(notes));
        rowTabs.addTab("Request / Response", rowViewHolder);
        rowTabs.addTab("Payloads", payloadsTab());
        rowTabs.addChangeListener(e -> { if (rowTabs.getSelectedIndex() == 1) placeView(rowViewHolder); });
        row.add(rowTabs, BorderLayout.CENTER);
        inspector.add(row, "row");
        rowRepeater.addActionListener(e -> { if (shownMsg != null) act.toRepeater(shownMsg, "FirstPick"); });
        rowSuggest.addActionListener(e -> suggestMenu());

        // ---- a test case ----
        JPanel cs = new JPanel(new BorderLayout());
        JPanel ch = new JPanel(new BorderLayout(10, 0));
        ch.setBorder(new EmptyBorder(6, 14, 6, 14));
        JPanel cl = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        cl.setOpaque(false);
        caseTitle.setName("bold");
        cl.add(casePill); cl.add(caseTitle); cl.add(caseRisk);
        ch.add(cl, BorderLayout.CENTER);
        JPanel cr = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        cr.setOpaque(false);
        pass.setToolTipText("Mark as passed. P");
        fail.setToolTipText("Mark as failed: the app has the bug. F");
        na.setToolTipText("Doesn't apply to this app. N");
        caseRepeater.setToolTipText("Open the first request this case uses in Repeater. Ctrl+R");
        cr.add(pass); cr.add(fail); cr.add(na);
        cr.add(new JSeparator(SwingConstants.VERTICAL) {{ setPreferredSize(new Dimension(1, 22)); }});
        cr.add(caseRepeater);
        ch.add(cr, BorderLayout.EAST);
        cs.add(ch, BorderLayout.NORTH);
        pass.addActionListener(e -> setStatus("Pass"));
        fail.addActionListener(e -> setStatus("Fail"));
        na.addActionListener(e -> setStatus("Not applicable"));
        caseRepeater.addActionListener(e -> { if (shownMsg != null) act.toRepeater(shownMsg, "FirstPick case"); });

        caseLeft.setLayout(new BoxLayout(caseLeft, BoxLayout.Y_AXIS));
        caseRight.setLayout(new BoxLayout(caseRight, BoxLayout.Y_AXIS));
        caseLeft.setBorder(new EmptyBorder(10, 16, 10, 16));
        caseRight.setBorder(new EmptyBorder(10, 16, 10, 16));
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, scroll(caseLeft), scroll(caseRight));
        split.setResizeWeight(0.55);
        split.setBorder(null);
        caseTabs.addTab("Test case", split);
        caseTabs.addTab("Request / Response", caseViewHolder);
        caseTabs.addTab("Evidence", evidenceTab());
        caseTabs.addChangeListener(e -> { if (caseTabs.getSelectedIndex() == 1) placeView(caseViewHolder); });
        cs.add(caseTabs, BorderLayout.CENTER);
        inspector.add(cs, "case");
        return inspector;
    }

    private static JScrollPane scroll(JComponent c) {
        JScrollPane sp = new JScrollPane(c);
        sp.setBorder(null);
        sp.getVerticalScrollBar().setUnitIncrement(16);
        return sp;
    }

    private final AbstractTableModel payloadData = new AbstractTableModel() {
        public int getRowCount() { return payloadList.size(); }
        public int getColumnCount() { return 3; }
        public String getColumnName(int c) { return new String[]{"Parameter", "Payload", "Why"}[c]; }
        public Object getValueAt(int r, int c) {
            Map<String, String> p = payloadList.get(r);
            return switch (c) { case 0 -> p.get("where"); case 1 -> p.get("input"); default -> p.get("why"); };
        }
    };
    private final JTable payloadTable = new JTable(payloadData);

    private JComponent payloadsTab() {
        JPanel p = new JPanel(new BorderLayout());
        JPanel top = new JPanel(new BorderLayout(8, 0));
        top.setBorder(new EmptyBorder(6, 12, 6, 12));
        payloadInfo.setName("muted");
        top.add(payloadInfo, BorderLayout.CENTER);
        JButton send = new JButton("Open in Repeater with this payload");
        send.setToolTipText("Puts the payload into the parameter and opens Repeater. You review and send it.");
        send.addActionListener(e -> sendPayload());
        top.add(send, BorderLayout.EAST);
        p.add(top, BorderLayout.NORTH);
        payloadTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        payloadTable.setShowVerticalLines(false);
        payloadTable.getColumnModel().getColumn(0).setPreferredWidth(120);
        payloadTable.getColumnModel().getColumn(1).setPreferredWidth(360);
        payloadTable.getColumnModel().getColumn(2).setPreferredWidth(420);
        payloadTable.getColumnModel().getColumn(1).setCellRenderer(new CodeCell());
        payloadTable.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) sendPayload(); }
        });
        JScrollPane sp = new JScrollPane(payloadTable);
        sp.setBorder(null);
        p.add(sp, BorderLayout.CENTER);
        return p;
    }

    private JComponent evidenceTab() {
        JPanel p = new JPanel(new BorderLayout());
        JPanel left = new JPanel(new BorderLayout(0, 6));
        left.setBorder(new EmptyBorder(8, 10, 8, 10));
        JTextArea help = wrapped("In Repeater, right-click a request and choose \"Attach to FirstPick test case\" to save it here as proof.");
        help.setForeground(look.muted());
        left.add(help, BorderLayout.NORTH);
        evidenceList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        evidenceList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean f) {
                Assessment.Evidence e = (Assessment.Evidence) v;
                String what = e.msg().req() == null ? "" : e.msg().req().method() + " " + e.msg().req().pathWithoutQuery();
                super.getListCellRendererComponent(l, e.at().replace('T', ' ') + "   " + what
                        + (e.note().isBlank() ? "" : "   \u2014 " + e.note()), i, sel, f);
                setBorder(new EmptyBorder(4, 6, 4, 6));
                return this;
            }
        });
        evidenceList.addListSelectionListener(e -> {
            Assessment.Evidence ev = evidenceList.getSelectedValue();
            if (!e.getValueIsAdjusting() && ev != null) evidenceView.show(ev.msg());
        });
        left.add(new JScrollPane(evidenceList), BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JButton toRep = new JButton("Send to Repeater");
        JButton remove = new JButton("Remove");
        toRep.addActionListener(e -> { Assessment.Evidence ev = evidenceList.getSelectedValue(); if (ev != null) act.toRepeater(ev.msg(), "FirstPick evidence"); });
        remove.addActionListener(e -> {
            Assessment.Evidence ev = evidenceList.getSelectedValue();
            if (ev == null || shownCase == null) return;
            if (JOptionPane.showConfirmDialog(this, "Remove this evidence from the test case?", "Remove evidence",
                    JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
            synchronized (store) { shownCase.evidence.remove(ev); }
            act.changed();
            showCase(shownCase);
        });
        buttons.add(toRep);
        buttons.add(remove);
        left.add(buttons, BorderLayout.SOUTH);
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, evidenceView.component());
        split.setResizeWeight(0.3);
        split.setBorder(null);
        p.add(split, BorderLayout.CENTER);
        return p;
    }

    private JComponent statusBar() {
        JPanel s = new JPanel(new BorderLayout(12, 0));
        s.setBorder(new EmptyBorder(4, 14, 4, 14));
        status.setName("muted");
        hint.setName("muted");
        s.add(status, BorderLayout.CENTER);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        right.setOpaque(false);
        progress.setStringPainted(true);
        progress.setPreferredSize(new Dimension(220, 18));
        progress.setVisible(false);
        right.add(progress);
        right.add(hint);
        s.add(right, BorderLayout.EAST);
        return s;
    }

    private void keys() {
        InputMap im = getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT);
        ActionMap am = getActionMap();
        int menu;
        try { menu = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx(); }   // Cmd on macOS, Ctrl elsewhere
        catch (HeadlessException e) { menu = InputEvent.CTRL_DOWN_MASK; }
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, menu), "rank");
        am.put("rank", new AbstractAction() { public void actionPerformed(ActionEvent e) { if (rank.isEnabled()) rank.doClick(); } });
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_R, menu), "repeater");
        am.put("repeater", new AbstractAction() { public void actionPerformed(ActionEvent e) {
            if (shownMsg != null) act.toRepeater(shownMsg, shownCase != null ? "FirstPick case" : "FirstPick"); } });
        InputMap ct = caseTable.getInputMap(WHEN_FOCUSED);
        ct.put(KeyStroke.getKeyStroke('p'), "pass"); ct.put(KeyStroke.getKeyStroke('P'), "pass");
        ct.put(KeyStroke.getKeyStroke('f'), "fail"); ct.put(KeyStroke.getKeyStroke('F'), "fail");
        ct.put(KeyStroke.getKeyStroke('n'), "na"); ct.put(KeyStroke.getKeyStroke('N'), "na");
        caseTable.getActionMap().put("pass", new AbstractAction() { public void actionPerformed(ActionEvent e) { setStatus("Pass"); } });
        caseTable.getActionMap().put("fail", new AbstractAction() { public void actionPerformed(ActionEvent e) { setStatus("Fail"); } });
        caseTable.getActionMap().put("na", new AbstractAction() { public void actionPerformed(ActionEvent e) { setStatus("Not applicable"); } });
    }

    // ================= what the extension calls =================

    /** Redraw everything from the store. Keeps the selected feature and row where it can. */
    void refresh() {
        boolean any;
        synchronized (store) { any = !store.isEmpty(); }
        mainCards.show(main, any || running ? "work" : "empty");
        syncing = true;
        try {
            TreeSet<String> bugs = new TreeSet<>();
            synchronized (store) { store.rows.forEach(r -> r.tests.forEach(t -> bugs.add(t.name()))); }
            Object keep = bugType.getSelectedItem();
            DefaultComboBoxModel<String> m = new DefaultComboBoxModel<>();
            m.addElement(ALL_BUGS);
            bugs.forEach(m::addElement);
            bugType.setModel(m);
            if (keep != null && bugs.contains(keep)) bugType.setSelectedItem(keep);
        } finally { syncing = false; }
        rebuildTree();
        refreshFeatureHead();
        refreshRowsOnly();
        refreshCasesOnly();
        savedSummary();
        checkKeys();
    }

    void setModel(String m) { syncing = true; model.setSelectedItem(m); syncing = false; updateStrip(); checkKeys(); }

    void message(String text) { status.setText(text); status.setForeground(look.muted()); }

    void error(String text) { status.setText(text); status.setForeground(look.errorFg()); }

    void savedNote(String text) { saved.setText(text); }

    /** Ranking started or stopped: the Rank button becomes Cancel, and the progress bar shows. */
    void running(boolean on) {
        running = on;
        rank.setText(on ? "Cancel ranking" : "Rank proxy history");
        rank.setIcon(new Glyph(on ? 's' : 'p', 10));
        rank.revalidate();
        rank.setToolTipText(on ? "Stop asking. Requests already answered are kept." : "Shows what it will cost first. Ctrl+Enter");
        progress.setVisible(on);
        hint.setVisible(!on);
        if (on) { progress.setIndeterminate(true); progress.setString("Starting…"); mainCards.show(main, "work"); }
        model.setEnabled(!on);
        textModel.setEnabled(!on);
        scope.setEnabled(!on);
        crawlButton.setEnabled(!on);
        checkKeys();
    }

    /** The crawl button becomes Stop while a crawl runs; ranking waits until it ends. */
    void crawling(boolean on) {
        crawling = on;
        crawlButton.setText(on ? "Stop crawl" : "Crawl scope");
        crawlButton.setIcon(on ? new Glyph('s', 9) : null);
        crawlButton.revalidate();
        checkKeys();
    }

    void progress(int done, int total, String text) {
        progress.setIndeterminate(total <= 0);
        if (total > 0) { progress.setMaximum(total); progress.setValue(done); }
        progress.setString(text);
    }

    /** A model call for the shown feature failed: say so under the feature's name, not only at the bottom. */
    void featureError(String f, String text) {
        if (Objects.equals(f, feature)) featureNote.setText(text);
        error(f + ": " + text);
    }

    void rowError(int rowId, String text) {
        if (shownRow != null && shownRow.id == rowId) rowNote.setText(text);
        error(text);
    }

    /** New payload ideas arrived for a row: show them in its Payloads tab. */
    void payloadsArrived(int rowId) {
        if (shownRow != null && shownRow.id == rowId) { showRow(shownRow); rowTabs.setSelectedIndex(2); }
    }

    /** New test cases arrived: show the feature's Test cases tab. */
    void casesArrived(String f) {
        featureNote.setText("");
        refresh();
        if (Objects.equals(f, feature)) topTabs.setSelectedIndex(1);
    }

    Assessment.Case selectedCase() { return shownCase; }

    /** Refill the text-model list from the saved models; the active one is selected. */
    void textModels() {
        syncing = true;
        try {
            textModel.removeAllItems();
            for (Config.TextModel t : cfg.textModels) textModel.addItem(t.name());
            textModel.addItem(ADD_MODEL);
            textModel.setSelectedItem(cfg.activeTextModel);
        } finally { syncing = false; }
        updateStrip();
        refreshFeatureHead();
    }

    // ================= filling in =================

    private void rebuildTree() {
        String q = treeSearch.getText().trim().toLowerCase(Locale.ROOT);
        List<Agent.Row> all;
        synchronized (store) { all = new ArrayList<>(store.rows); }
        Map<String, List<Agent.Row>> by = new TreeMap<>(Comparator.comparingInt(TriagePanel::featureOrder).thenComparing(x -> x));
        for (Agent.Row r : all) by.computeIfAbsent(r.feature, k -> new ArrayList<>()).add(r);
        Map<String, int[]> caseCounts = new HashMap<>();
        synchronized (store) {
            for (Assessment.Case c : store.cases) {
                int[] n = caseCounts.computeIfAbsent(c.feature, k -> new int[2]);
                n[1]++;
                if (!"To do".equals(c.status)) n[0]++;
            }
            for (String f : caseCounts.keySet()) by.putIfAbsent(f, new ArrayList<>());
        }
        syncing = true;
        try {
            root.removeAllChildren();
            root.setUserObject(new Folder(null, all.size(), count(all, "test now"), 0, 0));
            for (Map.Entry<String, List<Agent.Row>> e : by.entrySet()) {
                List<Agent.Row> rs = new ArrayList<>(e.getValue());
                rs.sort(Comparator.comparingInt((Agent.Row r) -> BUCKETS.indexOf(r.bucket)).thenComparing(r -> -r.score));
                int[] cc = caseCounts.getOrDefault(e.getKey(), new int[2]);
                DefaultMutableTreeNode folder = new DefaultMutableTreeNode(new Folder(e.getKey(), rs.size(), count(rs, "test now"), cc[0], cc[1]));
                for (Agent.Row r : rs)
                    if (q.isEmpty() || r.path.toLowerCase(Locale.ROOT).contains(q)) folder.add(new DefaultMutableTreeNode(r, false));
                if (q.isEmpty() || folder.getChildCount() > 0) root.add(folder);
            }
            treeModel.reload();
            tree.expandPath(new TreePath(root));
            DefaultMutableTreeNode sel = folderNode(feature);
            if (sel != null) {
                TreePath p = new TreePath(sel.getPath());
                tree.expandPath(p);
                tree.setSelectionPath(p);
            } else {
                feature = null;
                tree.setSelectionPath(new TreePath(root));
            }
            if (!q.isEmpty()) for (int i = 0; i < root.getChildCount(); i++)
                tree.expandPath(new TreePath(((DefaultMutableTreeNode) root.getChildAt(i)).getPath()));
        } finally { syncing = false; }
        measureIndent();
    }

    private int lastTreeWidth = -1;
    private int ownIndent = 0;                         // extra left padding for endpoints when the tree UI doesn't indent

    /** Some tree UIs (Burp's, in some setups) draw every level at the same x. Measure, and indent endpoints ourselves. */
    private void measureIndent() {
        for (int row = 0; row < tree.getRowCount() - 1; row++) {
            TreePath p = tree.getPathForRow(row), next = tree.getPathForRow(row + 1);
            if (next.getPathCount() == p.getPathCount() + 1 && p.getPathCount() >= 2) {    // a feature, then its first endpoint
                Rectangle a = tree.getRowBounds(row), b = tree.getRowBounds(row + 1);
                if (a == null || b == null) return;            // not laid out yet: measure again on resize
                int want = b.x - a.x >= 8 ? 0 : 18;
                if (want != ownIndent) { ownIndent = want; lastTreeWidth = -1; refreshTreeWidths(); }
                return;
            }
        }
    }

    private void refreshTreeWidths() {
        if (tree.getWidth() == lastTreeWidth) return;
        lastTreeWidth = tree.getWidth();
        javax.swing.plaf.TreeUI ui = tree.getUI();
        if (ui instanceof javax.swing.plaf.basic.BasicTreeUI) {       // make the UI forget its cached row sizes
            tree.setRowHeight(tree.getRowHeight() == 0 ? 1 : 0);
            tree.setRowHeight(0);
        }
        tree.repaint();
    }

    private static int count(List<Agent.Row> rs, String bucket) { return (int) rs.stream().filter(r -> bucket.equals(r.bucket)).count(); }

    private DefaultMutableTreeNode folderNode(String f) {
        if (f == null) return null;
        for (int i = 0; i < root.getChildCount(); i++) {
            DefaultMutableTreeNode n = (DefaultMutableTreeNode) root.getChildAt(i);
            if (n.getUserObject() instanceof Folder fo && f.equals(fo.name())) return n;
        }
        return null;
    }

    private void onTreeSelect() {
        if (syncing) return;
        TreePath p = tree.getSelectionPath();
        if (p == null) return;
        Object o = ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
        String f = o instanceof Folder fo ? fo.name() : o instanceof Agent.Row r ? r.feature : null;
        boolean changed = !Objects.equals(f, feature);
        feature = f;
        featureNote.setText("");
        if (changed) { refreshFeatureHead(); refreshRowsOnly(); refreshCasesOnly(); }
        if (o instanceof Agent.Row r) {
            topTabs.setSelectedIndex(0);
            for (int i = 0; i < rows.size(); i++)
                if (rows.get(i).id == r.id) {
                    table.setRowSelectionInterval(i, i);
                    table.scrollRectToVisible(table.getCellRect(i, 0, true));
                    return;
                }
            showRow(r);                                     // filtered out of the table: still show it below
        }
    }

    private void refreshFeatureHead() {
        List<Agent.Row> fr;
        synchronized (store) { fr = store.rows.stream().filter(r -> feature == null || feature.equals(r.feature)).toList(); }
        featureTitle.setText(feature == null ? "All features" : feature);
        String covers = feature == null ? "" : Features.ALL.getOrDefault(feature, "");
        featureMeta.setText(fr.size() + " endpoints · " + count(fr, "test now") + " test now" + (covers.isEmpty() ? "" : " · " + covers));
        generate.setText(feature == null ? "✦  Generate test cases" : "✦  Generate test cases for " + feature);
        generate.setEnabled(feature != null && !fr.isEmpty() && !Features.STATIC.equals(feature));
        generate.setToolTipText(feature == null ? "Pick a feature in the tree first."
                : "One call to " + cfg.payloadModel + " with this feature's requests (secrets removed). Untouched cases are replaced; ones with a status or notes are kept.");
        TableColumnModel cm = table.getColumnModel();
        boolean has = false;
        for (int i = 0; i < cm.getColumnCount(); i++) if (cm.getColumn(i) == featureColumn) has = true;
        if (feature == null && !has) cm.addColumn(featureColumn);
        if (feature != null && has) cm.removeColumn(featureColumn);
    }

    private Score.Test picked(Agent.Row r) {
        Object b = bugType.getSelectedItem();
        if (b == null || ALL_BUGS.equals(b)) return null;
        return r.tests.stream().filter(t -> t.name().equals(b)).findFirst().orElse(null);
    }

    private void refreshRowsOnly() {
        int keepId = shownRow != null ? shownRow.id : -1;
        String q = pathSearch.getText().trim().toLowerCase(Locale.ROOT);
        Set<String> on = new HashSet<>();
        chips.forEach((b, c) -> { if (c.isSelected()) on.add(b); });
        boolean anyBug = ALL_BUGS.equals(bugType.getSelectedItem()) || bugType.getSelectedItem() == null;
        List<Agent.Row> all;
        synchronized (store) { all = new ArrayList<>(store.rows); }
        Map<String, Integer> perBucket = new HashMap<>();
        rows.clear();
        for (Agent.Row r : all) {
            if (feature != null && !feature.equals(r.feature)) continue;
            if (!q.isEmpty() && !r.path.toLowerCase(Locale.ROOT).contains(q)) continue;
            if (!anyBug && picked(r) == null) continue;
            perBucket.merge(r.bucket, 1, Integer::sum);
            if (!on.isEmpty() && !on.contains(r.bucket)) continue;
            rows.add(r);
        }
        if (!anyBug) rows.sort(Comparator.comparingDouble((Agent.Row r) -> picked(r).score()).reversed());
        else rows.sort(Comparator.comparingInt((Agent.Row r) -> BUCKETS.indexOf(r.bucket)).thenComparing(r -> -r.score));
        if (feature == null) rows.sort(Comparator.comparingInt(r -> featureOrder(r.feature)));   // stable: priority kept inside
        chips.forEach((b, c) -> c.setText(cap(b) + " " + perBucket.getOrDefault(b, 0)));
        reqData.fireTableDataChanged();
        topTabs.setTitleAt(0, "Requests  " + rows.size());
        for (int i = 0; i < rows.size(); i++)
            if (rows.get(i).id == keepId) { table.setRowSelectionInterval(i, i); break; }
    }

    private void refreshCasesOnly() {
        Assessment.Case keep = shownCase;
        List<Assessment.Case> fc = new ArrayList<>();
        synchronized (store) { for (Assessment.Case c : store.cases) if (feature == null || feature.equals(c.feature)) fc.add(c); }
        int passN = 0, failN = 0, naN = 0;
        for (Assessment.Case c : fc) switch (c.status) {
            case "Pass" -> passN++;
            case "Fail" -> failN++;
            case "Not applicable" -> naN++;
            default -> { }
        }
        int done = passN + failN + naN, todo = fc.size() - done;
        cases.clear();
        for (Assessment.Case c : fc) {
            if (casesTodo.isSelected() && !"To do".equals(c.status)) continue;
            if (casesFail.isSelected() && !"Fail".equals(c.status)) continue;
            cases.add(c);
        }
        if (feature == null) cases.sort(Comparator.comparingInt(c -> featureOrder(c.feature)));
        caseDone.setText(fc.isEmpty() ? "No test cases yet" : done + " of " + fc.size() + " done");
        segments.set(fc.size(), passN, failN, naN);
        segments.setVisible(!fc.isEmpty());
        caseLegend.setText(fc.isEmpty() ? (feature == null ? "Pick a feature, then Generate test cases."
                : "Click Generate test cases for " + feature + " above.")
                : passN + " pass · " + failN + " fail · " + naN + " not applicable");
        casesTodo.setText("To do " + todo);
        casesFail.setText("Fail " + failN);
        caseData.fireTableDataChanged();
        topTabs.setTitleAt(1, fc.isEmpty() ? "Test cases" : "Test cases  " + todo + " to do / " + fc.size());
        int i = cases.indexOf(keep);
        if (i >= 0) caseTable.setRowSelectionInterval(i, i);
        tree.repaint();
    }

    private void savedSummary() {
        if (!saved.getText().isBlank()) return;
        int r, c;
        synchronized (store) { r = store.rows.size(); c = store.cases.size(); }
        saved.setText(r + " requests · " + c + " test cases");
    }

    private void showRow(Agent.Row r) {
        shownRow = r;
        shownCase = null;
        rowNote.setText("");
        Score.Test t = picked(r);
        String bucket = t == null ? r.bucket : t.bucket();
        rowPill.setIcon(new PillIcon(bucket.toUpperCase(Locale.ROOT), look.priority(bucket)));
        rowTitle.setText(r.method + " " + r.path);
        rowHost.setText(r.host);
        Assessment.Payloads p;
        synchronized (store) { p = store.payloads.get(r.id); }
        notes.setText(r.detail);
        notes.setCaretPosition(0);
        payloadList.clear();
        if (p != null) payloadList.addAll(p.list());
        payloadData.fireTableDataChanged();
        payloadInfo.setText(p == null ? "No payload ideas yet. Use Suggest payloads above."
                : p.list().size() + " ideas for " + p.bug() + " from " + p.model() + ". AI-generated: review each one. Double-click to open in Repeater.");
        rowTabs.setTitleAt(2, p == null ? "Payloads" : "Payloads (" + p.list().size() + ")");
        rowSuggest.setEnabled(!r.tests.isEmpty());
        rowSuggest.setText(r.tests.isEmpty() ? "✦  Suggest payloads" : "✦  Suggest payloads for " + r.tests.get(0).name() + (r.tests.size() > 1 ? " ▾" : ""));
        shownMsg = store.message(r.id);
        rowRepeater.setEnabled(shownMsg != null);
        if (shownMsg != null) view.show(shownMsg);
        inspCards.show(inspector, "row");
        if (rowTabs.getSelectedIndex() == 1) placeView(rowViewHolder);
    }

    private void showCase(Assessment.Case c) {
        shownCase = c;
        shownRow = null;
        casePill.setIcon(new PillIcon(Look.shortStatus(c.status), look.status(c.status)));
        caseTitle.setText("#" + caseNumber(c) + "  " + c.title);
        caseRisk.setText(c.risk.toUpperCase(Locale.ROOT) + " RISK");
        caseRisk.setForeground(look.risk(c.risk));
        caseRisk.setFont(look.caption());
        String flow;
        synchronized (store) { flow = store.flows.getOrDefault(c.feature, ""); }

        caseLeft.removeAll();
        section(caseLeft, "Idea", c.idea);
        if (!c.steps.isEmpty()) {
            caseLeft.add(caption("Steps"));
            for (int i = 0; i < c.steps.size(); i++) {
                int n = i;
                JCheckBox box = new JCheckBox("", c.stepsDone.contains(i));
                box.setOpaque(false);
                box.setAlignmentY(0);
                box.addActionListener(e -> {
                    synchronized (store) { if (box.isSelected()) c.stepsDone.add(n); else c.stepsDone.remove(n); }
                    act.changed();
                });
                JTextArea step = wrapped(c.steps.get(i));      // plain text that wraps: Burp shows no HTML in labels
                step.setAlignmentY(0);
                step.addMouseListener(new MouseAdapter() { @Override public void mouseClicked(MouseEvent e) { box.doClick(); } });
                JPanel line = new JPanel() {      // as tall as its text, never stretched by the column
                    @Override public Dimension getMaximumSize() { return new Dimension(Integer.MAX_VALUE, getPreferredSize().height); }
                };
                line.setLayout(new BoxLayout(line, BoxLayout.X_AXIS));
                line.setBorder(new EmptyBorder(1, 0, 1, 0));
                box.setBorder(new EmptyBorder(0, 0, 0, 6));
                line.setOpaque(false);
                line.setAlignmentX(0);
                line.add(box);
                line.add(step);
                caseLeft.add(line);
            }
        }
        section(caseLeft, "A secure app", c.expect);
        caseLeft.add(Box.createVerticalGlue());

        caseRight.removeAll();
        caseRight.add(caption("Your notes"));
        JTextArea note = new JTextArea(c.notes, 4, 30);
        note.setLineWrap(true);
        note.setWrapStyleWord(true);
        note.setFont(look.text());
        note.getDocument().addDocumentListener(onType(() -> {
            synchronized (store) { c.notes = note.getText(); }
            caseData.fireTableRowsUpdated(0, Math.max(0, cases.size() - 1));
            act.changed();
        }));
        JScrollPane ns = new JScrollPane(note);
        ns.setAlignmentX(0);
        ns.setMaximumSize(new Dimension(Integer.MAX_VALUE, 120));
        caseRight.add(ns);
        if (!c.uses.isEmpty()) {
            caseRight.add(caption("Requests it uses"));
            for (String use : c.uses) caseRight.add(useRow(use));
        }
        if (!flow.isBlank()) section(caseRight, "How " + c.feature + " works", flow);
        JTextArea from = wrapped("From " + c.model + ", " + c.created.replace('T', ' ')
                + ". AI-generated: check it before you rely on it.");
        from.setForeground(look.muted());
        from.setAlignmentX(0);
        from.setBorder(new EmptyBorder(10, 0, 0, 0));
        caseRight.add(from);
        caseRight.add(Box.createVerticalGlue());
        styleTree(caseLeft);
        styleTree(caseRight);
        caseLeft.revalidate(); caseLeft.repaint();
        caseRight.revalidate(); caseRight.repaint();

        evidenceModel.clear();
        synchronized (store) { c.evidence.forEach(evidenceModel::addElement); }
        caseTabs.setTitleAt(2, c.evidence.isEmpty() ? "Evidence" : "Evidence (" + c.evidence.size() + ")");
        int id = requestFor(c);
        shownMsg = id >= 0 ? store.message(id) : null;
        caseRepeater.setEnabled(shownMsg != null);
        if (shownMsg != null) view.show(shownMsg);
        inspCards.show(inspector, "case");
        if (caseTabs.getSelectedIndex() == 1) placeView(caseViewHolder);
    }

    private JComponent useRow(String use) {
        JPanel p = new JPanel(new BorderLayout(8, 0));
        p.setAlignmentX(0);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));
        p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(look.line()), new EmptyBorder(3, 8, 3, 4)));
        String[] parts = use.trim().split("\\s+", 2);
        JLabel m = new JLabel(parts[0]);
        m.setFont(look.caption());
        m.setForeground(look.method(parts[0]));
        JLabel path = new JLabel(parts.length > 1 ? parts[1] : "");
        path.setFont(look.code());
        JPanel l = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        l.setOpaque(false);
        l.add(m);
        l.add(path);
        p.add(l, BorderLayout.CENTER);
        JPanel b = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        b.setOpaque(false);
        int id = idFor(use);
        JButton viewBtn = new JButton("View");
        JButton rep = new JButton("Repeater");
        viewBtn.setEnabled(id >= 0);
        rep.setEnabled(id >= 0);
        if (id < 0) p.setToolTipText("Not in the ranked requests. Browse it through Burp, then rank again.");
        viewBtn.addActionListener(e -> { shownMsg = store.message(id); if (shownMsg != null) { view.show(shownMsg); caseTabs.setSelectedIndex(1); } });
        rep.addActionListener(e -> { Agent.Msg msg = store.message(id); if (msg != null) act.toRepeater(msg, "FirstPick case"); });
        b.add(viewBtn);
        b.add(rep);
        p.add(b, BorderLayout.EAST);
        return p;
    }

    /** Read-only text that wraps to its width. Burp turns off HTML in extension labels, so this replaces <html> labels. */
    private JTextArea wrapped(String text) {
        JTextArea t = new JTextArea(text);
        t.setEditable(false);
        t.setFocusable(false);
        t.setLineWrap(true);
        t.setWrapStyleWord(true);
        t.setOpaque(false);
        t.setBorder(null);
        t.setAlignmentX(0);
        t.setFont(look.text());
        return t;
    }

    private void section(JPanel into, String title, String text) {
        if (text == null || text.isBlank()) return;
        into.add(caption(title));
        JTextArea t = new JTextArea(text);
        t.setEditable(false);
        t.setLineWrap(true);
        t.setWrapStyleWord(true);
        t.setOpaque(false);
        t.setBorder(null);
        t.setAlignmentX(0);
        t.setFont(look.text());
        into.add(t);
    }

    private JLabel caption(String text) {
        JLabel l = new JLabel(text.toUpperCase(Locale.ROOT));
        l.setName("caption");
        l.setAlignmentX(0);
        l.setBorder(new EmptyBorder(10, 0, 4, 0));
        return l;
    }

    private void setStatus(String s) {
        Assessment.Case c = shownCase;
        if (c == null) return;
        synchronized (store) { c.status = s; }
        act.changed();
        refreshCasesOnly();
        showCase(c);
        message("#" + caseNumber(c) + " " + c.title + " marked " + s + ".");
    }

    private void suggestMenu() {
        Agent.Row r = shownRow;
        if (r == null || r.tests.isEmpty()) return;
        if (r.tests.size() == 1) { act.suggest(r.id, r.tests.get(0).name()); return; }
        JPopupMenu m = new JPopupMenu();
        for (Score.Test t : r.tests) {
            JMenuItem i = new JMenuItem(t.name() + String.format("   (%.2f)", t.score()));
            i.addActionListener(e -> act.suggest(r.id, t.name()));
            m.add(i);
        }
        m.show(rowSuggest, 0, rowSuggest.getHeight());
    }

    private void sendPayload() {
        int i = payloadTable.getSelectedRow();
        if (shownRow == null || i < 0 || i >= payloadList.size()) { message("Pick a payload in the list first."); return; }
        Assessment.Payloads p;
        synchronized (store) { p = store.payloads.get(shownRow.id); }
        Map<String, String> x = payloadList.get(i);
        act.sendPayload(shownRow.id, x.get("where"), x.get("input"), p == null ? "" : p.bug());
    }

    /** Burp's request/response editors exist once; move them into whichever tab is showing. */
    private void placeView(JPanel holder) {
        Component c = view.component();
        if (c.getParent() != holder) {
            holder.removeAll();
            holder.add(c, BorderLayout.CENTER);
            holder.revalidate();
            holder.repaint();
        }
    }

    private int requestFor(Assessment.Case c) {
        for (String use : c.uses) { int id = idFor(use); if (id >= 0) return id; }
        return -1;
    }

    /** "POST /rest/x" -> the id of a ranked row with that method and path (exact first, then the same shape). */
    private int idFor(String use) {
        String[] parts = use.trim().split("\\s+", 2);
        if (parts.length < 2) return -1;
        String method = parts[0], path = noQuery(parts[1]);
        List<Agent.Row> all;
        synchronized (store) { all = new ArrayList<>(store.rows); }
        for (Agent.Row r : all) if (r.method.equalsIgnoreCase(method) && noQuery(r.path).equals(path)) return r.id;
        String shape = path.replaceAll("\\{[^}]*}|\\d+", "#");
        for (Agent.Row r : all)
            if (r.method.equalsIgnoreCase(method) && noQuery(r.path).replaceAll("\\d+", "#").equals(shape)) return r.id;
        return -1;
    }

    private static String noQuery(String p) { int i = p.indexOf('?'); return i < 0 ? p : p.substring(0, i); }

    private int caseNumber(Assessment.Case x) {
        int n = 0;
        synchronized (store) {
            for (Assessment.Case c : store.cases) {
                if (c.feature.equals(x.feature)) n++;
                if (c == x) return n;
            }
        }
        return n;
    }

    private static int featureOrder(String f) {
        int i = new ArrayList<>(Features.ALL.keySet()).indexOf(f);
        return i >= 0 ? i : Features.STATIC.equals(f) ? Integer.MAX_VALUE : Integer.MAX_VALUE - 1;
    }

    private void checkKeys() {
        String m = String.valueOf(model.getSelectedItem());
        String missing = "jev".equals(m) && cfg.typesafeKey.isEmpty() ? "Add your jev (TypeSafe) API key in the FirstPick settings tab to rank."
                : "gemini".equals(m) && cfg.geminiKey.isEmpty() ? "Add your Gemini API key in the FirstPick settings tab to rank." : null;
        keyWarning.setText(missing == null ? "" : "key needed");
        keyWarning.setIcon(missing == null ? null : new Glyph('!', 12));
        keyWarning.setToolTipText(missing);
        keyWarning.setVisible(missing != null && !running);
        rank.setEnabled(running || missing == null && !crawling);
        emptyKey.setText(missing == null ? " " : missing);
    }

    private void updateStrip() {
        String m = String.valueOf(model.getSelectedItem());
        boolean localDecide = "laya".equals(m);
        boolean localText = cfg.textModelLocal();
        String hosted = !localDecide && !localText ? m + " and " + cfg.payloadModel + " are hosted"
                : !localDecide ? m + " is hosted" : !localText ? cfg.payloadModel + " is hosted" : null;
        strip.setText(hosted == null ? "Both models run on your own machine: requests stay here. Use on labs and targets you may test."
                : hosted + ": cleaned requests leave this machine. Use on labs and targets you may test.");
        strip.setVisible(!stripHidden);
    }

    // ================= look =================

    private void applyLook() {
        look = looks.get();
        setFont(look.text());
        updateStrip();
        int h = Math.max(30, look.base() * 2 + 6);
        table.setRowHeight(h);
        caseTable.setRowHeight(h);
        payloadTable.setRowHeight(h - 4);
        notes.setFont(look.code());
        rank.setFont(look.bold());                     // set before Swing measures it, so the text is never cut
        rank.setBorder(new EmptyBorder(7, 14, 7, 14));

        for (JTable t : new JTable[]{table, caseTable, payloadTable}) {
            t.getTableHeader().setFont(look.caption());
            t.setSelectionBackground(look.selection());
            t.setSelectionForeground(look.text1());
        }
        styleTree(this);
        checkKeys();                                   // keys and the text model are set in the settings tab
        repaint();
    }

    /** Named labels get the matching type style; everything else keeps Burp's look. */
    private void styleTree(Container c) {
        for (Component k : c.getComponents()) {
            if (k instanceof JLabel l && l.getName() != null) {
                switch (l.getName()) {
                    case "brand" -> l.setFont(look.ui.deriveFont(Font.BOLD, look.base() + 3f));
                    case "title" -> l.setFont(look.title());
                    case "caption" -> { l.setFont(look.caption()); l.setForeground(look.muted()); }
                    case "muted" -> { l.setFont(look.small()); l.setForeground(look.muted()); }
                    case "error" -> { l.setFont(look.small()); l.setForeground(look.errorFg()); }
                    case "bold" -> l.setFont(look.bold());
                    case "code-bold" -> l.setFont(look.mono.deriveFont(Font.BOLD, (float) look.base()));
                    default -> { }
                }
            }
            if (k instanceof Container ch) styleTree(ch);
        }
        keyWarning.setForeground(look.errorFg());
        keyWarning.setFont(look.caption());
    }

    // ================= small pieces =================

    private static DocumentListener onType(Runnable r) {
        return new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { r.run(); }
            public void removeUpdate(DocumentEvent e) { r.run(); }
            public void changedUpdate(DocumentEvent e) { r.run(); }
        };
    }

    private static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    private static String esc(String s) { return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    /** A feature folder: name (null = all), endpoints, test-now count, test cases done / total. */
    private record Folder(String name, int count, int now, int done, int total) {}

    /** One tree row, drawn in one piece: a priority pill on endpoints; name, then at the right edge the
     *  cases-done pill, the orange test-now badge and the endpoint count on features. */
    private final class TreeCell extends JComponent implements TreeCellRenderer {
        private String text = "", count = "", badge = "", prog = "", leaf = null;
        private Look.Tone leafTone;
        private boolean sel, fresh, dim;
        private Font font;
        private int indent, pad;

        @Override
        public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean exp, boolean isLeaf, int row, boolean focus) {
            DefaultMutableTreeNode node = (DefaultMutableTreeNode) v;
            Object o = node.getUserObject();
            this.sel = sel;
            fresh = false; dim = false; leaf = null; count = ""; badge = ""; prog = "";
            indent = 8 + node.getLevel() * 20;                 // room the tree keeps on the left for handles
            pad = o instanceof Agent.Row ? ownIndent : 0;
            if (o instanceof Agent.Row r) {
                leaf = Look.shortPriority(r.bucket);
                leafTone = look.priority(r.bucket);
                text = r.method + " " + r.path;
                fresh = r.fresh;
                dim = "skip".equals(r.bucket);
                font = look.small();
                setToolTipText(r.host + r.path + " • " + r.bucket.toUpperCase(Locale.ROOT) + (r.fresh ? " • new in the latest ranking" : ""));
            } else if (o instanceof Folder f) {
                text = f.name() == null ? "All features" : f.name();
                dim = Features.STATIC.equals(f.name());
                font = sel ? look.bold() : look.text();
                count = String.valueOf(f.count());
                if (f.now() > 0) badge = String.valueOf(f.now());
                if (f.total() > 0) prog = f.done() + "/" + f.total();
                setToolTipText(f.name() == null ? "Every endpoint, all features" : Features.ALL.getOrDefault(f.name(), f.name())
                        + (f.now() > 0 ? " • " + f.now() + " test now" : "")
                        + (f.total() > 0 ? " • " + f.done() + " of " + f.total() + " test cases done" : ""));
            } else {
                text = String.valueOf(o);
                font = look.text();
                setToolTipText(null);
            }
            return this;
        }

        private int pillW(FontMetrics fm, String s) { return fm.stringWidth(s) + 12; }

        @Override
        public Dimension getPreferredSize() {
            boolean folder = leaf == null && !count.isEmpty();       // folders turn bold when selected: measure bold
            FontMetrics fm = getFontMetrics(folder ? look.bold() : font == null ? look.text() : font), cm = getFontMetrics(look.caption());
            int w = fm.stringWidth(text) + 16 + pad;
            if (leaf != null) w += pillW(cm, leaf) + 8;
            if (fresh) w += pillW(cm, "NEW") + 8;
            if (!count.isEmpty()) w += fm.stringWidth(count) + 12;
            if (!badge.isEmpty()) w += pillW(cm, badge) + 6;
            if (!prog.isEmpty()) w += pillW(cm, prog) + 6;
            int h = Math.max(fm.getHeight(), cm.getHeight() + 4) + 8;
            return new Dimension(Math.max(w, tree.getWidth() - indent - 4), h);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            if (sel) { g2.setColor(look.selection()); g2.fill(new RoundRectangle2D.Float(pad, 1, w - pad, h - 2, 8, 8)); }
            Font cap = look.caption();
            FontMetrics fm = g2.getFontMetrics(font), cm = g2.getFontMetrics(cap);
            int ph = cm.getHeight() + 2, py = (h - ph) / 2;
            int x = 4 + pad;
            if (leaf != null) x = pill(g2, cap, leaf, leafTone, x, py, ph) + 8;
            // right side first, so the name can be cut short before it runs into the counts
            int right = w - 6;
            if (!count.isEmpty()) {
                right -= fm.stringWidth(count);
                g2.setFont(font);
                g2.setColor(look.muted());
                g2.drawString(count, right, (h - fm.getHeight()) / 2 + fm.getAscent());
                right -= 8;
            }
            if (!badge.isEmpty()) {
                int bw = pillW(cm, badge);
                right -= bw;
                g2.setColor(look.badge());
                g2.fill(new RoundRectangle2D.Float(right, py, bw, ph, ph, ph));
                g2.setColor(Color.WHITE);
                g2.setFont(cap);
                g2.drawString(badge, right + 6, py + (ph - cm.getHeight()) / 2 + cm.getAscent());
                right -= 6;
            }
            if (!prog.isEmpty()) {
                right -= pillW(cm, prog);
                pill(g2, cap, prog, look.progress(), right, py, ph);
                right -= 6;
            }
            int room = right - x - (fresh ? pillW(cm, "NEW") + 8 : 0);
            String shown = text;
            if (fm.stringWidth(shown) > room) {
                while (shown.length() > 1 && fm.stringWidth(shown + "…") > room) shown = shown.substring(0, shown.length() - 1);
                shown += "…";
            }
            g2.setFont(font);
            g2.setColor(dim ? look.muted() : look.text1());
            g2.drawString(shown, x, (h - fm.getHeight()) / 2 + fm.getAscent());
            if (fresh) pill(g2, cap, "NEW", look.progress(), x + fm.stringWidth(shown) + 8, py, ph);
            g2.dispose();
        }

        private int pill(Graphics2D g2, Font f, String s, Look.Tone tone, int x, int y, int h) {
            FontMetrics fm = g2.getFontMetrics(f);
            int w = fm.stringWidth(s) + 12;
            g2.setColor(tone.bg());
            g2.fill(new RoundRectangle2D.Float(x, y, w, h, 8, 8));
            g2.setColor(tone.fg());
            g2.setFont(f);
            g2.drawString(s, x + 6, y + (h - fm.getHeight()) / 2 + fm.getAscent());
            return x + w;
        }
    }

    /** A rounded label with its own colours; the text always names the state. */
    private final class Pill extends JLabel {
        private final boolean progressTone;
        private final String bucket;
        Pill(String text, boolean progressTone) { super(text); this.progressTone = progressTone; this.bucket = null; init(); }
        Pill(String text, String bucket) { super(text); this.progressTone = false; this.bucket = bucket; init(); }
        private void init() { setBorder(new EmptyBorder(1, 6, 1, 6)); setHorizontalAlignment(CENTER); }
        @Override protected void paintComponent(Graphics g) {
            Look.Tone tone = progressTone ? look.progress() : look.priority(bucket == null ? "skip" : bucket);
            setForeground(tone.fg());
            setFont(look.caption());
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(tone.bg());
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 10, 10));
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** The orange "test now" count on a feature. */
    private final class Badge extends JLabel {
        Badge(String t) { super(t); setHorizontalAlignment(CENTER); setBorder(new EmptyBorder(1, 6, 1, 6)); }
        @Override protected void paintComponent(Graphics g) {
            setForeground(Color.WHITE);
            setFont(look.caption());
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(look.badge());
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), getHeight(), getHeight()));
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** A pill drawn as an icon, for table cells and header labels. */
    private final class PillIcon implements Icon {
        private final String text;
        private final Look.Tone tone;
        PillIcon(String text, Look.Tone tone) { this.text = text; this.tone = tone; }
        private Font font() { return look.caption(); }
        public int getIconWidth() { return getFontMetrics(font()).stringWidth(text) + 14; }
        public int getIconHeight() { return getFontMetrics(font()).getHeight() + 4; }
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(tone.bg());
            g2.fill(new RoundRectangle2D.Float(x, y, getIconWidth(), getIconHeight(), 8, 8));
            g2.setColor(tone.fg());
            g2.setFont(font());
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, x + 7, y + (getIconHeight() - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    private final class PillCell extends DefaultTableCellRenderer {
        private final boolean statusPill;
        PillCell(boolean statusPill) { this.statusPill = statusPill; }
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            super.getTableCellRendererComponent(t, "", sel, false, r, c);
            String s = String.valueOf(v);
            setIcon(statusPill ? new PillIcon(Look.shortStatus(s) + " ▾", look.status(s))
                    : new PillIcon(s.toUpperCase(Locale.ROOT), look.priority(s)));
            setToolTipText(statusPill ? s + " — click to change, or press P / F / N" : s);
            setBorder(new EmptyBorder(0, 10, 0, 6));
            return this;
        }
    }

    private final class MethodCell extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            super.getTableCellRendererComponent(t, v, sel, false, r, c);
            setFont(look.caption());
            setForeground(look.method(String.valueOf(v)));
            setBorder(new EmptyBorder(0, 10, 0, 6));
            return this;
        }
    }

    private final class PathCell extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            Agent.Row x = (Agent.Row) v;
            super.getTableCellRendererComponent(t, x.path, sel, false, r, c);
            setFont(look.code());
            setForeground("skip".equals(x.bucket) ? look.muted() : look.text1());
            setIcon(x.fresh ? new PillIcon("NEW", look.progress()) : null);
            setHorizontalTextPosition(RIGHT);
            setIconTextGap(8);
            setToolTipText(x.host + x.path + (x.fresh ? "  (new in the latest ranking)" : ""));
            setBorder(new EmptyBorder(0, 10, 0, 6));
            return this;
        }
    }

    private final class TagsCell extends JComponent implements TableCellRenderer {
        private List<?> tags = List.of();
        private boolean sel;
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            tags = v instanceof List<?> l ? l : List.of();
            this.sel = sel;
            setToolTipText(tags.isEmpty() ? null : String.join(", ", tags.stream().map(String::valueOf).toList()));
            return this;
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (sel) { g2.setColor(look.selection()); g2.fillRect(0, 0, getWidth(), getHeight()); }
            g2.setFont(look.small());
            FontMetrics fm = g2.getFontMetrics();
            int x = 10, h = fm.getHeight() + 4, y = (getHeight() - h) / 2;
            if (tags.isEmpty()) {
                g2.setColor(look.muted());
                g2.drawString("no value to test", x, y + 2 + fm.getAscent());
            }
            for (Object o : tags) {
                String s = String.valueOf(o);
                int w = fm.stringWidth(s) + 12;
                if (x + w > getWidth() - 6) { g2.setColor(look.muted()); g2.drawString("…", x, y + 2 + fm.getAscent()); break; }
                g2.setColor(look.subtle());
                g2.fill(new RoundRectangle2D.Float(x, y, w, h, 6, 6));
                g2.setColor(look.line());
                g2.draw(new RoundRectangle2D.Float(x, y, w, h, 6, 6));
                g2.setColor(look.text1());
                g2.drawString(s, x + 6, y + 2 + fm.getAscent());
                x += w + 5;
            }
            g2.dispose();
        }
    }

    private final class ScoreCell extends JComponent implements TableCellRenderer {
        private double v;
        private boolean sel;
        public Component getTableCellRendererComponent(JTable t, Object val, boolean sel, boolean f, int r, int c) {
            v = val instanceof Number n ? n.doubleValue() : -1;
            this.sel = sel;
            setToolTipText(v < 0 ? null : String.format("Priority score %.2f: a reason to test, not the chance of a bug", v));
            return this;
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (sel) { g2.setColor(look.selection()); g2.fillRect(0, 0, getWidth(), getHeight()); }
            g2.setFont(look.small());
            FontMetrics fm = g2.getFontMetrics();
            int cy = getHeight() / 2;
            if (v < 0) { g2.setColor(look.muted()); g2.drawString("—", 10, cy - fm.getHeight() / 2 + fm.getAscent()); g2.dispose(); return; }
            int w = Math.max(20, Math.min(70, getWidth() - 60));
            g2.setColor(look.track());
            g2.fill(new RoundRectangle2D.Float(10, cy - 3, w, 6, 6, 6));
            g2.setColor(look.accent());
            g2.fill(new RoundRectangle2D.Float(10, cy - 3, (float) (w * Math.min(1, v)), 6, 6, 6));
            g2.setColor(look.text1());
            g2.drawString(String.format("%.2f", v), 18 + w, cy - fm.getHeight() / 2 + fm.getAscent());
            g2.dispose();
        }
    }

    private final class MutedCell extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            super.getTableCellRendererComponent(t, v, sel, false, r, c);
            setForeground("—".equals(v) ? look.muted() : look.text1());
            setFont(look.text());
            setBorder(new EmptyBorder(0, 10, 0, 6));
            setToolTipText(v == null || "—".equals(v) ? null : String.valueOf(v));
            return this;
        }
    }

    private final class CodeCell extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            super.getTableCellRendererComponent(t, v, sel, false, r, c);
            setFont(look.code());
            setForeground(look.text1());
            setBorder(new EmptyBorder(0, 10, 0, 6));
            setToolTipText(v == null ? null : String.valueOf(v));
            return this;
        }
    }

    private final class RiskCell extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
            super.getTableCellRendererComponent(t, String.valueOf(v).toUpperCase(Locale.ROOT), sel, false, r, c);
            setFont(look.caption());
            setForeground(look.risk(String.valueOf(v)));
            setBorder(new EmptyBorder(0, 10, 0, 6));
            return this;
        }
    }

    /** Done / pass / fail / not-applicable as one bar; the counts are written next to it. */
    private final class Segments extends JComponent {
        private int total, pass, fail, na;
        Segments() { setPreferredSize(new Dimension(240, 10)); }
        void set(int total, int pass, int fail, int na) { this.total = total; this.pass = pass; this.fail = fail; this.na = na; repaint(); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int h = 8, y = (getHeight() - h) / 2, w = getWidth();
            g2.setClip(new RoundRectangle2D.Float(0, y, w, h, h, h));
            g2.setColor(look.track());
            g2.fillRect(0, y, w, h);
            if (total > 0) {
                int x = 0;
                for (int[] seg : new int[][]{{pass, 0}, {fail, 1}, {na, 2}}) {
                    int sw = Math.round(w * seg[0] / (float) total);
                    g2.setColor(seg[1] == 0 ? look.pass() : seg[1] == 1 ? look.fail() : look.na());
                    g2.fillRect(x, y, sw, h);
                    x += sw;
                }
            }
            g2.dispose();
        }
    }

    /** The orange primary button. Painted here so Burp's theme can't turn it grey. */
    private final class AccentButton extends JButton {
        AccentButton(String t) {
            super(t, new Glyph('p', 10));
            setIconTextGap(8);
            setContentAreaFilled(false); setFocusPainted(false); setBorder(new EmptyBorder(7, 14, 7, 14));
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color base = running ? look.muted() : look.accent();
            g2.setColor(!isEnabled() ? look.track() : getModel().isPressed() ? base.darker() : base);
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 8, 8));
            if (isFocusOwner()) {
                g2.setColor(look.focus());
                g2.setStroke(new BasicStroke(2));
                g2.draw(new RoundRectangle2D.Float(1, 1, getWidth() - 2, getHeight() - 2, 8, 8));
            }
            g2.dispose();
            setForeground(isEnabled() ? look.onAccent() : look.muted());
            super.paintComponent(g);
        }
    }

    /** Small symbols drawn in the label's own colour: Burp's UI font has no ▶ ■ ⚠ glyphs (they show as boxes).
     *  'p' play triangle, 's' stop square, '!' warning triangle. */
    private static final class Glyph implements Icon {
        private final char kind;
        private final int size;
        Glyph(char kind, int size) { this.kind = kind; this.size = size; }
        @Override public int getIconWidth() { return size; }
        @Override public int getIconHeight() { return size; }
        @Override public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(c.getForeground());
            int s = size;
            switch (kind) {
                case 'p' -> g2.fillPolygon(new int[]{x + 1, x + s, x + 1}, new int[]{y, y + s / 2, y + s}, 3);
                case 's' -> g2.fillRect(x + 1, y + 1, s - 2, s - 2);
                default -> {
                    g2.setStroke(new BasicStroke(1.4f));
                    g2.drawPolygon(new int[]{x + s / 2, x + s - 1, x}, new int[]{y, y + s - 1, y + s - 1}, 3);
                    g2.drawLine(x + s / 2, y + s / 3, x + s / 2, y + s - 5);
                    g2.fillRect(x + s / 2 - 1, y + s - 3, 2, 2);
                }
            }
            g2.dispose();
        }
    }

    /** The privacy note under the header. Can be hidden for this session. */
    private final class Strip extends JPanel {
        private final JLabel text = new JLabel();
        Strip() {
            super(new BorderLayout(8, 0));
            setBorder(new EmptyBorder(5, 14, 5, 14));
            add(text, BorderLayout.CENTER);
            JLabel hide = new JLabel("Hide");
            hide.setName("link");
            hide.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            hide.setToolTipText("Hide until Burp restarts");
            hide.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) { stripHidden = true; setVisible(false); }
            });
            add(hide, BorderLayout.EAST);
        }
        void setText(String t) { text.setIcon(new Glyph('!', 13)); text.setIconTextGap(8); text.setText(t); }
        @Override protected void paintComponent(Graphics g) {
            g.setColor(look.warnBg());
            g.fillRect(0, 0, getWidth(), getHeight());
            for (Component c : getComponents()) {
                Font want = "link".equals(c.getName()) ? look.small().deriveFont(Map.of(TextAttribute.UNDERLINE, TextAttribute.UNDERLINE_ON)) : look.small();
                if (!want.equals(c.getFont())) c.setFont(want);
                if (!look.warnFg().equals(c.getForeground())) c.setForeground(look.warnFg());
            }
        }
    }

    /** The FirstPick logo from the jar's logo-*.png files; Swing picks the sharpest size for the screen's scaling.
     *  If they are missing, an orange square with an F is drawn instead. */
    private static final Image LOGO = loadLogo();

    private static Image loadLogo() {
        List<Image> sizes = new ArrayList<>();
        for (int n : new int[]{24, 32, 48, 64, 128})
            try (java.io.InputStream in = TriagePanel.class.getResourceAsStream("/logo-" + n + ".png")) {
                if (in != null) sizes.add(javax.imageio.ImageIO.read(in));
            } catch (Exception ignored) {
            }
        return sizes.isEmpty() ? null : new java.awt.image.BaseMultiResolutionImage(sizes.toArray(new Image[0]));
    }

    private final class Logo implements Icon {
        private final int size;
        Logo(int size) { this.size = size; }
        public int getIconWidth() { return size; }
        public int getIconHeight() { return size; }
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            if (LOGO != null) {
                g2.drawImage(LOGO, x, y, size, size, null);
            } else {
                g2.setColor(look.accent());
                g2.fill(new RoundRectangle2D.Float(x, y, size, size, size / 3f, size / 3f));
                g2.setColor(Color.WHITE);
                g2.setFont(look.ui.deriveFont(Font.BOLD, size * 0.6f));
                FontMetrics fm = g2.getFontMetrics();
                g2.drawString("F", x + (size - fm.stringWidth("F")) / 2, y + (size - fm.getHeight()) / 2 + fm.getAscent());
            }
            g2.dispose();
        }
    }

    /** A numbered circle for the first-run steps. */
    private final class Step implements Icon {
        private final String n;
        Step(String n) { this.n = n; }
        public int getIconWidth() { return 24; }
        public int getIconHeight() { return 24; }
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(look.accent());
            g2.fillOval(x, y, 24, 24);
            g2.setColor(Color.WHITE);
            g2.setFont(look.bold());
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(n, x + (24 - fm.stringWidth(n)) / 2, y + (24 - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }
    }
}
