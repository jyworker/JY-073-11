package com.az.gitember.dialog;

import com.az.gitember.service.Context;
import com.az.gitember.ui.SyntaxStyleUtil;
import com.az.gitember.ui.misc.Util;
import org.apache.commons.lang3.StringUtils;
import org.kordamp.ikonli.fontawesome5.FontAwesomeSolid;

import javax.swing.*;
import javax.swing.table.*;
import java.awt.*;
import java.awt.datatransfer.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.util.*;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Interactive Rebase dialog.
 *
 * <p>Displays a table of commits that will be rebased, allowing the user to:
 * <ul>
 *   <li>Change the action for each commit (pick / reword / squash / fixup / drop)</li>
 *   <li>Reorder commits via drag-and-drop or the Up / Down buttons</li>
 *   <li>Edit the commit message inline (used when the action is "reword")</li>
 *   <li>Multi-select batch operations via toolbar buttons, keyboard shortcuts, or context menu</li>
 *   <li>Real-time preview of rebased commit history with linkage to source rows</li>
 * </ul>
 *
 * <p>Commits are displayed <em>newest-first</em> (HEAD on top), matching the
 * history panel's natural order.  The caller reverses the list before handing
 * it to JGit, which applies commits oldest-first.
 */
public class InteractiveRebaseDialog extends JDialog {

    // ── Action enum ───────────────────────────────────────────────────────────

    /**
     * The rebase action for a single commit.  Using a project-local enum
     * avoids a hard dependency on JGit's {@code RebaseTodoLine.Action} in the
     * dialog layer, and allows us to define DROP (not available in all JGit
     * versions).
     */
    public enum RebaseAction {
        PICK, REWORD, SQUASH, FIXUP, DROP;

        /** Human-readable label shown in the combo-box and quick-action buttons. */
        public String label() { return name().toLowerCase(); }
    }

    // ── Action display metadata ───────────────────────────────────────────────

    private static final RebaseAction[] ORDERED_ACTIONS = {
            RebaseAction.PICK,
            RebaseAction.REWORD,
            RebaseAction.SQUASH,
            RebaseAction.FIXUP,
            RebaseAction.DROP
    };

    private static final String[] ACTION_LABELS =
            java.util.Arrays.stream(ORDERED_ACTIONS)
                    .map(RebaseAction::label)
                    .toArray(String[]::new);

    /** Background colours that visually distinguish each action row. */
    static final Color[] ACTION_COLORS_LIGHT = {
            new Color(220, 240, 220),
            new Color(210, 230, 255),
            new Color(255, 248, 210),
            new Color(255, 235, 205),
            new Color(255, 215, 215)
    };

    static final Color[] ACTION_COLORS_DARK = {
            new Color(85, 92, 85),
            new Color(96, 105, 117),
            new Color(122, 119, 102),
            new Color(126, 116, 102),
            new Color(120, 102, 102)
    };

    private Color [] getRowColor() {
        return SyntaxStyleUtil.isDarkTheme() ? ACTION_COLORS_DARK : ACTION_COLORS_LIGHT;
    }

    private static Color getTextColor(RebaseAction action, boolean dark) {
        if (dark) {
            return switch (action) {
                case PICK   -> new Color(180, 220, 180);
                case REWORD -> new Color(170, 200, 240);
                case SQUASH -> new Color(240, 220, 150);
                case FIXUP  -> new Color(240, 200, 160);
                case DROP   -> new Color(240, 170, 170);
            };
        } else {
            return switch (action) {
                case PICK   -> new Color(40, 120, 40);
                case REWORD -> new Color(30, 80, 160);
                case SQUASH -> new Color(160, 120, 0);
                case FIXUP  -> new Color(180, 100, 30);
                case DROP   -> new Color(160, 40, 40);
            };
        }
    }

    // ── Data model ───────────────────────────────────────────────────────────

    /**
     * A single entry in the interactive rebase plan.
     */
    public static class RebaseStep {

        private RebaseAction action;
        /** Full 40-char SHA used for matching against JGit's plan entries. */
        private final String fullSha;
        /** Commit message; editable when action == REWORD. */
        private String message;

        public RebaseStep(RebaseAction action, String fullSha, String message) {
            this.action  = action;
            this.fullSha = fullSha;
            this.message = message;
        }

        public RebaseAction getAction()  { return action;  }
        public String       getFullSha() { return fullSha; }
        public String       getMessage() { return message; }

        public void setAction(RebaseAction a)  { this.action  = a; }
        public void setMessage(String m)       { this.message = m; }

        /** Returns the first 7 characters of the SHA for display purposes. */
        public String getDisplaySha() {
            return fullSha.length() >= 7 ? fullSha.substring(0, 7) : fullSha;
        }
    }

    // ── Instance state ────────────────────────────────────────────────────────

    private final List<RebaseStep> steps;
    private boolean confirmed = false;

    private final JTable          table;
    private final RebasePlanModel model;

    /** Rows grabbed at the start of a drag operation. */
    private int[] dragSourceRows = new int[0];

    /** Visual row index for drop location highlighting (insert position). */
    private int dropInsertIndex = -1;

    /** Auto-scroll timer for DnD near table edges. */
    private javax.swing.Timer autoScrollTimer;
    private int autoScrollDirection = 0;

    /** Preview panel for showing rebased commit structure. */
    private final JList<String> previewList = new JList<>();
    private final DefaultListModel<String> previewModel = new DefaultListModel<>();
    /** Maps preview-list row index -> list of source step indices that contributed to it. */
    private final Map<Integer, List<Integer>> previewToSourceRows = new HashMap<>();
    /** Maps preview-list row index -> the dominant RebaseAction for coloring. */
    private final Map<Integer, RebaseAction> previewRowActions = new HashMap<>();

    /** Selection info label. */
    private final JLabel selectionLabel = new JLabel(" ");

    /** Action summary label. */
    private final JLabel summaryLabel = new JLabel(" ");

    // ── Constructor ───────────────────────────────────────────────────────────

    /**
     * @param owner          owning frame
     * @param baseDisplaySha abbreviated SHA shown in the header (for context)
     * @param initialSteps   commits to rebase, <em>newest-first</em>
     */
    public InteractiveRebaseDialog(Frame owner, String baseDisplaySha,
                                   List<RebaseStep> initialSteps) {
        super(owner, "Interactive Rebase", Dialog.ModalityType.DOCUMENT_MODAL);
        this.steps = new ArrayList<>(initialSteps);
        setSize(1200, 700);
        setLocationRelativeTo(owner);
        setResizable(true);
        setMinimumSize(new Dimension(800, 500));

        // ── Warning / info header ─────────────────────────────────────────────
        JLabel warningLabel = new JLabel(
                "<html><b>Warning:</b> Interactive rebase rewrites history. "
                + "Only use on <b>local, unpushed</b> commits.</html>");
        warningLabel.setForeground(new Color(160, 80, 0));
        warningLabel.setBorder(BorderFactory.createEmptyBorder(8, 12, 2, 12));

        String workingBranchName = Context.getWorkingBranch() == null ? "HEAD" : Context.getWorkingBranch().getShortName();

        JLabel baseLabel = new JLabel(
                "<html>Rebasing <b>" + workingBranchName + "</b> commits onto <b>" + baseDisplaySha + "</b><br>"
                + "<b>Tip:</b> Ctrl/Cmd+click to select multiple. Drag rows, use ↑/↓, or Ctrl+↑/↓ to reorder. "
                + "Right-click for menu. Shortcuts: 1=Pick 2=Reword 3=Squash 4=Fixup 5=Drop Del=Drop. "
                + "Double-click a message to edit.</html>");
        baseLabel.setBorder(BorderFactory.createEmptyBorder(2, 12, 8, 12));

        // ── Table ─────────────────────────────────────────────────────────────
        model = new RebasePlanModel();
        table = new JTable(model) {
            @Override
            public String getToolTipText(MouseEvent e) {
                int row = rowAtPoint(e.getPoint());
                if (row >= 0 && row < steps.size()) {
                    RebaseStep s = steps.get(row);
                    return "<html><b>" + s.getAction().label().toUpperCase() + "</b> "
                            + s.getDisplaySha() + " " + s.getMessage() + "</html>";
                }
                return super.getToolTipText(e);
            }

            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                if (dropInsertIndex >= 0 && dropInsertIndex <= steps.size()) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setColor(UIManager.getColor("List.selectionBackground"));
                    g2.setStroke(new BasicStroke(2.5f));
                    int y;
                    if (dropInsertIndex == 0) {
                        y = getCellRect(0, -1, true).y;
                    } else if (dropInsertIndex == steps.size()) {
                        Rectangle last = getCellRect(steps.size() - 1, -1, true);
                        y = last.y + last.height;
                    } else {
                        y = getCellRect(dropInsertIndex, -1, true).y;
                    }
                    int inset = 2;
                    g2.drawLine(inset, y, getWidth() - inset, y);
                    int arrowSize = 8;
                    int x1 = inset;
                    g2.fillPolygon(
                            new int[]{x1, x1 + arrowSize, x1 + arrowSize},
                            new int[]{y, y - arrowSize / 2, y + arrowSize / 2},
                            3);
                    int x2 = getWidth() - inset;
                    g2.fillPolygon(
                            new int[]{x2, x2 - arrowSize, x2 - arrowSize},
                            new int[]{y, y - arrowSize / 2, y + arrowSize / 2},
                            3);
                    g2.dispose();
                }
            }
        };
        table.setRowHeight(28);
        table.setShowVerticalLines(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.getTableHeader().setReorderingAllowed(false);
        table.setToolTipText("");
        table.setRowSelectionAllowed(true);
        table.setColumnSelectionAllowed(false);

        // Action column – combo-box editor
        JComboBox<String> actionCombo = new JComboBox<>(ACTION_LABELS);
        actionCombo.setFont(table.getFont());
        TableColumn actionCol = table.getColumnModel().getColumn(0);
        actionCol.setPreferredWidth(90);
        actionCol.setMaxWidth(110);
        actionCol.setCellEditor(new DefaultCellEditor(actionCombo));
        actionCol.setCellRenderer(new ActionCellRenderer());

        // SHA column – read-only, mono font
        TableColumn shaCol = table.getColumnModel().getColumn(1);
        shaCol.setPreferredWidth(80);
        shaCol.setMaxWidth(90);

        // Message column
        table.getColumnModel().getColumn(2).setPreferredWidth(600);

        // Row-colour renderer for SHA and message columns
        table.setDefaultRenderer(Object.class, new RowColorRenderer());

        // ── Drag-and-drop ─────────────────────────────────────────────────
        table.setDragEnabled(true);
        table.setDropMode(DropMode.INSERT_ROWS);
        table.setTransferHandler(buildTransferHandler());
        installAutoScrollSupport();

        // ── Keyboard shortcuts ────────────────────────────────────────────
        installKeyboardShortcuts();

        // ── Context menu (right-click) ────────────────────────────────────
        installContextMenu();

        // ── Tool-bar ──────────────────────────────────────────────────────────
        JPanel movePanel = new JPanel(new BorderLayout(8, 0));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        JButton upBtn   = Util.createButton("Up", "Move selected commit up (Ctrl+↑)", FontAwesomeSolid.ARROW_UP);
        JButton downBtn = Util.createButton("Down", "Move selected commit down (Ctrl+↓)", FontAwesomeSolid.ARROW_DOWN);
        upBtn  .addActionListener(e -> moveSelectedRow(-1));
        downBtn.addActionListener(e -> moveSelectedRow(+1));
        left.add(upBtn);
        left.add(downBtn);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.add(new JLabel("Set: "));
        for (int i = 0; i < ORDERED_ACTIONS.length; i++) {
            right.add(quickActionButton(ORDERED_ACTIONS[i], getRowColor()[i]));
        }
        movePanel.add(left, BorderLayout.CENTER);
        movePanel.add(right, BorderLayout.EAST);

        // ── Status / selection info panel ─────────────────────────────────
        JPanel infoPanel = new JPanel(new BorderLayout());
        selectionLabel.setBorder(BorderFactory.createEmptyBorder(2, 12, 2, 12));
        summaryLabel.setBorder(BorderFactory.createEmptyBorder(2, 12, 2, 12));
        summaryLabel.setHorizontalAlignment(SwingConstants.RIGHT);
        infoPanel.add(selectionLabel, BorderLayout.WEST);
        infoPanel.add(summaryLabel, BorderLayout.EAST);

        // ── Preview panel ─────────────────────────────────────────────────────
        previewList.setModel(previewModel);
        previewList.setFont(new Font(Font.MONOSPACED, Font.PLAIN, table.getFont().getSize()));
        previewList.setCellRenderer(new PreviewCellRenderer());
        previewList.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        previewList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        previewList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            int idx = previewList.getSelectedIndex();
            if (idx >= 0 && previewToSourceRows.containsKey(idx)) {
                List<Integer> srcRows = previewToSourceRows.get(idx);
                if (!srcRows.isEmpty()) {
                    table.getSelectionModel().setValueIsAdjusting(true);
                    table.clearSelection();
                    for (int r : srcRows) {
                        if (r >= 0 && r < steps.size()) {
                            table.addRowSelectionInterval(r, r);
                        }
                    }
                    table.getSelectionModel().setValueIsAdjusting(false);
                    int first = srcRows.get(0);
                    if (first >= 0 && first < steps.size()) {
                        table.scrollRectToVisible(table.getCellRect(first, 0, true));
                    }
                }
            }
        });
        JLabel previewTitle = new JLabel("<html><b>Rebase Preview</b> (click an entry to highlight source commits)</html>");
        previewTitle.setBorder(BorderFactory.createEmptyBorder(4, 8, 2, 8));
        JPanel previewPanel = new JPanel(new BorderLayout());
        previewPanel.add(previewTitle, BorderLayout.NORTH);
        previewPanel.add(new JScrollPane(previewList), BorderLayout.CENTER);
        previewPanel.setMinimumSize(new Dimension(300, 0));
        previewPanel.setPreferredSize(new Dimension(420, 0));

        // ── OK / Cancel ───────────────────────────────────────────────────────
        JButton startBtn  = new JButton("Start Rebase");
        JButton cancelBtn = new JButton("Cancel");
        startBtn .setToolTipText("Begin the interactive rebase with the current plan");
        cancelBtn.setToolTipText("Abort – no changes will be made");
        startBtn .addActionListener(e -> { confirmed = true; dispose(); });
        cancelBtn.addActionListener(e -> dispose());
        getRootPane().setDefaultButton(startBtn);

        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 4));
        btnPanel.add(startBtn);
        btnPanel.add(cancelBtn);

        // ── Listeners for live preview updates ────────────────────────────────
        table.getSelectionModel().addListSelectionListener(e -> {
            updateSelectionInfo();
            if (!e.getValueIsAdjusting()) updatePreview();
        });
        table.getModel().addTableModelListener(e -> {
            updatePreview();
            updateSelectionInfo();
        });

        // ── Assembly ──────────────────────────────────────────────────────────
        JPanel headerPanel = new JPanel(new BorderLayout());
        headerPanel.add(warningLabel, BorderLayout.NORTH);
        headerPanel.add(baseLabel,    BorderLayout.CENTER);

        JPanel southPanel = new JPanel(new BorderLayout());
        southPanel.add(movePanel, BorderLayout.NORTH);
        southPanel.add(infoPanel, BorderLayout.CENTER);
        southPanel.add(btnPanel,  BorderLayout.SOUTH);

        JSplitPane splitPane = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                new JScrollPane(table),
                previewPanel
        );
        splitPane.setResizeWeight(0.60);
        splitPane.setDividerLocation(760);
        splitPane.setContinuousLayout(true);
        splitPane.setOneTouchExpandable(true);

        getContentPane().setLayout(new BorderLayout(0, 4));
        getContentPane().add(headerPanel,            BorderLayout.NORTH);
        getContentPane().add(splitPane,              BorderLayout.CENTER);
        getContentPane().add(southPanel,              BorderLayout.SOUTH);
        Util.bindEscapeToDispose(this);

        updatePreview();
        updateSelectionInfo();
    }

    // ── Public accessors ─────────────────────────────────────────────────────

    /** Returns {@code true} if the user pressed "Start Rebase". */
    public boolean isConfirmed() { return confirmed; }

    /**
     * Returns the (possibly reordered / edited) plan in <em>newest-first</em>
     * display order.
     */
    public List<RebaseStep> getSteps() { return new ArrayList<>(steps); }

    // ── Private helpers ───────────────────────────────────────────────────────

    private JButton quickActionButton(RebaseAction action, Color bg) {
        String shortcutHint = switch (action) {
            case PICK   -> " [1]";
            case REWORD -> " [2]";
            case SQUASH -> " [3]";
            case FIXUP  -> " [4]";
            case DROP   -> " [5]";
        };
        JButton btn = Util.createButton(StringUtils.capitalize(action.label()) + shortcutHint, actionTooltip(action));
        btn.setBackground(bg);
        btn.addActionListener(e -> setSelectedAction(action));
        return btn;
    }

    private static String actionTooltip(RebaseAction a) {
        return switch (a) {
            case PICK   -> "Keep this commit as-is [1]";
            case REWORD -> "Keep commit but edit its message [2]";
            case SQUASH -> "Combine with previous commit (merge messages) [3]";
            case FIXUP  -> "Combine with previous commit (discard this message) [4]";
            case DROP   -> "Delete this commit entirely [5 / Del]";
        };
    }

    private void updateSelectionInfo() {
        int sel = table.getSelectedRowCount();
        int total = steps.size();
        if (sel == 0) {
            selectionLabel.setText(" ");
        } else if (sel == 1) {
            selectionLabel.setText("<html><b>1</b> of " + total + " commits selected</html>");
        } else {
            selectionLabel.setText("<html><b>" + sel + "</b> of " + total + " commits selected</html>");
        }

        long pickCount   = steps.stream().filter(s -> s.getAction() == RebaseAction.PICK).count();
        long rewordCount = steps.stream().filter(s -> s.getAction() == RebaseAction.REWORD).count();
        long squashCount = steps.stream().filter(s -> s.getAction() == RebaseAction.SQUASH).count();
        long fixupCount  = steps.stream().filter(s -> s.getAction() == RebaseAction.FIXUP).count();
        long dropCount   = steps.stream().filter(s -> s.getAction() == RebaseAction.DROP).count();

        boolean dark = SyntaxStyleUtil.isDarkTheme();
        summaryLabel.setText(String.format(
                "<html>Plan: <span style='color:%s'>pick %d</span> · " +
                        "<span style='color:%s'>reword %d</span> · " +
                        "<span style='color:%s'>squash %d</span> · " +
                        "<span style='color:%s'>fixup %d</span> · " +
                        "<span style='color:%s'>drop %d</span></html>",
                toCss(getTextColor(RebaseAction.PICK, dark)), pickCount,
                toCss(getTextColor(RebaseAction.REWORD, dark)), rewordCount,
                toCss(getTextColor(RebaseAction.SQUASH, dark)), squashCount,
                toCss(getTextColor(RebaseAction.FIXUP, dark)), fixupCount,
                toCss(getTextColor(RebaseAction.DROP, dark)), dropCount
        ));
    }

    private static String toCss(Color c) {
        return String.format("rgb(%d,%d,%d)", c.getRed(), c.getGreen(), c.getBlue());
    }

    private void moveSelectedRow(int delta) {
        stopEditing();
        int[] selectedRows = table.getSelectedRows();
        if (selectedRows.length == 0) return;

        if (delta < 0) {
            int minRow = selectedRows[0];
            int newMin = minRow + delta;
            if (newMin < 0) return;
            for (int i = 0; i < selectedRows.length; i++) {
                int from = selectedRows[i];
                int to = from + delta;
                RebaseStep moved = steps.remove(from);
                steps.add(to, moved);
                selectedRows[i] = to;
            }
            validateSquashFixupPositions(selectedRows);
        } else {
            int maxRow = selectedRows[selectedRows.length - 1];
            int newMax = maxRow + delta;
            if (newMax >= steps.size()) return;
            for (int i = selectedRows.length - 1; i >= 0; i--) {
                int from = selectedRows[i];
                int to = from + delta;
                RebaseStep moved = steps.remove(from);
                steps.add(to, moved);
                selectedRows[i] = to;
            }
            validateSquashFixupPositions(selectedRows);
        }

        model.fireTableDataChanged();
        table.clearSelection();
        for (int r : selectedRows) {
            table.addRowSelectionInterval(r, r);
        }
        table.scrollRectToVisible(table.getCellRect(selectedRows[0], 0, true));
    }

    /**
     * Checks whether any squash/fixup commit has become the last (oldest, display bottom)
     * after a move and warns / fixes. In display order (newest-first), position
     * {@code steps.size()-1} is the oldest (applied first) — squash/fixup need a predecessor.
     */
    private void validateSquashFixupPositions(int[] movedRows) {
        java.util.concurrent.atomic.AtomicInteger autoFixedCount = new java.util.concurrent.atomic.AtomicInteger(0);
        for (int row : movedRows) {
            if (row >= 0 && row < steps.size()) {
                RebaseStep s = steps.get(row);
                if ((s.getAction() == RebaseAction.SQUASH || s.getAction() == RebaseAction.FIXUP)
                        && row == steps.size() - 1) {
                    s.setAction(RebaseAction.PICK);
                    autoFixedCount.incrementAndGet();
                }
            }
        }
        int count = autoFixedCount.get();
        if (count > 0) {
            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                    count + " commit(s) became the oldest and have been reset to <b>pick</b>.<br>"
                            + "Squash/fixup require a preceding commit to combine with.",
                    "Action Auto-Corrected", JOptionPane.WARNING_MESSAGE));
        }
    }

    private void setSelectedAction(RebaseAction action) {
        stopEditing();
        int[] selectedRows = table.getSelectedRows();
        if (selectedRows.length == 0) return;

        boolean updated = false;
        int skippedFirst = 0;
        List<Integer> changedRows = new ArrayList<>();

        for (int row : selectedRows) {
            if (row >= 0 && row < steps.size()) {
                RebaseStep step = steps.get(row);
                if (action == RebaseAction.SQUASH || action == RebaseAction.FIXUP) {
                    if (row == steps.size() - 1) {
                        skippedFirst++;
                        continue;
                    }
                }
                step.setAction(action);
                changedRows.add(row);
                updated = true;
            }
        }
        if (updated) {
            int min = changedRows.stream().min(Integer::compareTo).orElse(0);
            int max = changedRows.stream().max(Integer::compareTo).orElse(0);
            model.fireTableRowsUpdated(min, max);
        }
        if (skippedFirst > 0) {
            JOptionPane.showMessageDialog(this,
                    "Skipped " + skippedFirst + " oldest commit(s).\n"
                            + "Cannot " + action.label() + " the first (oldest) commit — "
                            + "these actions require a preceding commit.",
                    "Invalid Action on First Commit", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void stopEditing() {
        if (table.isEditing()) table.getCellEditor().stopCellEditing();
    }

    private static int actionIndex(RebaseAction action) {
        for (int i = 0; i < ORDERED_ACTIONS.length; i++) {
            if (ORDERED_ACTIONS[i] == action) return i;
        }
        return 0;
    }

    // ── Keyboard shortcuts ───────────────────────────────────────────────────

    private void installKeyboardShortcuts() {
        InputMap inputMap = table.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT);
        ActionMap actionMap = table.getActionMap();

        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_1, 0), "action.pick");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_2, 0), "action.reword");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_3, 0), "action.squash");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_4, 0), "action.fixup");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_5, 0), "action.drop");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "action.drop");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "action.drop");

        int mask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_UP, mask), "action.moveup");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, mask), "action.movedown");

        actionMap.put("action.pick",   new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { setSelectedAction(RebaseAction.PICK); }
        });
        actionMap.put("action.reword", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { setSelectedAction(RebaseAction.REWORD); }
        });
        actionMap.put("action.squash", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { setSelectedAction(RebaseAction.SQUASH); }
        });
        actionMap.put("action.fixup",  new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { setSelectedAction(RebaseAction.FIXUP); }
        });
        actionMap.put("action.drop",   new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { setSelectedAction(RebaseAction.DROP); }
        });
        actionMap.put("action.moveup", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { moveSelectedRow(-1); }
        });
        actionMap.put("action.movedown", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { moveSelectedRow(+1); }
        });
    }

    // ── Context menu (right-click) ───────────────────────────────────────────

    private void installContextMenu() {
        JPopupMenu popup = new JPopupMenu();

        JMenuItem pickItem   = createMenuItem("Pick",   "Keep selected commit(s) as-is [1]",   RebaseAction.PICK,   FontAwesomeSolid.CHECK);
        JMenuItem rewordItem = createMenuItem("Reword", "Edit message of selected commit(s) [2]", RebaseAction.REWORD, FontAwesomeSolid.EDIT);
        JMenuItem squashItem = createMenuItem("Squash", "Combine with previous + merge messages [3]", RebaseAction.SQUASH, FontAwesomeSolid.COMPRESS);
        JMenuItem fixupItem  = createMenuItem("Fixup",  "Combine with previous, discard message [4]", RebaseAction.FIXUP, FontAwesomeSolid.MAGIC);
        JMenuItem dropItem   = createMenuItem("Drop",   "Delete selected commit(s) [5/Del]", RebaseAction.DROP, FontAwesomeSolid.TRASH);

        popup.add(pickItem);
        popup.add(rewordItem);
        popup.addSeparator();
        popup.add(squashItem);
        popup.add(fixupItem);
        popup.addSeparator();
        popup.add(dropItem);
        popup.addSeparator();

        JMenuItem moveUpItem = new JMenuItem("Move Up", FontIcon(FontAwesomeSolid.ARROW_UP));
        moveUpItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_UP, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()));
        moveUpItem.setToolTipText("Move selected commit(s) earlier in the rebase");
        moveUpItem.addActionListener(e -> moveSelectedRow(-1));
        popup.add(moveUpItem);

        JMenuItem moveDownItem = new JMenuItem("Move Down", FontIcon(FontAwesomeSolid.ARROW_DOWN));
        moveDownItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()));
        moveDownItem.setToolTipText("Move selected commit(s) later in the rebase");
        moveDownItem.addActionListener(e -> moveSelectedRow(+1));
        popup.add(moveDownItem);

        popup.addSeparator();
        JMenuItem selectAllItem = new JMenuItem("Select All", FontIcon(FontAwesomeSolid.LIST));
        selectAllItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_A, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()));
        selectAllItem.addActionListener(e -> table.selectAll());
        popup.add(selectAllItem);

        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) { handlePopup(e); }
            @Override
            public void mouseReleased(MouseEvent e) { handlePopup(e); }
            private void handlePopup(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    int row = table.rowAtPoint(e.getPoint());
                    if (row >= 0 && !table.isRowSelected(row)) {
                        table.getSelectionModel().setValueIsAdjusting(true);
                        table.clearSelection();
                        table.addRowSelectionInterval(row, row);
                        table.getSelectionModel().setValueIsAdjusting(false);
                    }
                    if (table.getSelectedRowCount() > 0) {
                        popup.show(e.getComponent(), e.getX(), e.getY());
                    }
                }
            }
        });
    }

    private static Icon FontIcon(org.kordamp.ikonli.Ikon ikon) {
        return org.kordamp.ikonli.swing.FontIcon.of(ikon, 14);
    }

    private JMenuItem createMenuItem(String text, String tooltip, RebaseAction action, org.kordamp.ikonli.Ikon ikon) {
        JMenuItem item = new JMenuItem(text, FontIcon(ikon));
        item.setToolTipText(tooltip);
        int keyCode = switch (action) {
            case PICK   -> KeyEvent.VK_1;
            case REWORD -> KeyEvent.VK_2;
            case SQUASH -> KeyEvent.VK_3;
            case FIXUP  -> KeyEvent.VK_4;
            case DROP   -> KeyEvent.VK_5;
        };
        item.setAccelerator(KeyStroke.getKeyStroke(keyCode, 0));
        item.setBackground(getRowColor()[actionIndex(action)]);
        item.addActionListener(e -> setSelectedAction(action));
        return item;
    }

    // ── Auto-scroll support for DnD ──────────────────────────────────────────

    private void installAutoScrollSupport() {
        autoScrollTimer = new javax.swing.Timer(40, e -> performAutoScroll());
        autoScrollTimer.stop();
    }

    private void startAutoScroll(int direction) {
        autoScrollDirection = direction;
        if (!autoScrollTimer.isRunning()) {
            autoScrollTimer.start();
        }
    }

    private void stopAutoScroll() {
        autoScrollTimer.stop();
        autoScrollDirection = 0;
    }

    private void performAutoScroll() {
        JViewport viewport = (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, table);
        if (viewport == null) return;
        Rectangle viewRect = viewport.getViewRect();
        int scrollAmount = Math.max(table.getRowHeight() / 2, 8) * autoScrollDirection;
        int newY = viewRect.y + scrollAmount;
        int maxY = table.getHeight() - viewRect.height;
        newY = Math.max(0, Math.min(newY, maxY));
        Rectangle target = new Rectangle(viewRect.x, newY, viewRect.width, viewRect.height);
        table.scrollRectToVisible(target);
    }

    // ── Preview panel ─────────────────────────────────────────────────────────

    /** Represents a single entry in the preview (after squashing/fixup/drop). */
    private static class PreviewEntry {
        final RebaseAction action;
        final List<RebaseStep> sourceSteps;
        final List<Integer> sourceIndices;
        final String displaySha;
        String message;

        PreviewEntry(RebaseAction action, List<RebaseStep> sourceSteps,
                     List<Integer> sourceIndices, String displaySha, String message) {
            this.action = action;
            this.sourceSteps = sourceSteps;
            this.sourceIndices = sourceIndices;
            this.displaySha = displaySha;
            this.message = message;
        }
    }

    /**
     * Computes the preview of what the commit history will look like after
     * the rebase plan is applied.  Handles squashing, fixup, and drop.
     * Steps are in <em>newest-first</em> order (display order, HEAD on top).
     * Rebase applies from bottom up, so we iterate steps.size()-1 → 0.
     */
    private List<PreviewEntry> computePreview() {
        List<PreviewEntry> result = new ArrayList<>();
        PreviewEntry current = null;

        for (int i = steps.size() - 1; i >= 0; i--) {
            RebaseStep step = steps.get(i);
            RebaseAction action = step.getAction();

            if (action == RebaseAction.DROP) {
                continue;
            }

            if (action == RebaseAction.SQUASH || action == RebaseAction.FIXUP) {
                if (current != null) {
                    current.sourceSteps.add(step);
                    current.sourceIndices.add(i);
                    if (action == RebaseAction.SQUASH) {
                        current.message = current.message + " + " + step.getMessage();
                    }
                } else {
                    List<Integer> idx = new ArrayList<>();
                    idx.add(i);
                    current = new PreviewEntry(RebaseAction.PICK,
                            new ArrayList<>(List.of(step)),
                            idx,
                            step.getDisplaySha(), step.getMessage());
                }
            } else {
                if (current != null) {
                    result.add(0, current);
                }
                List<Integer> idx = new ArrayList<>();
                idx.add(i);
                current = new PreviewEntry(action,
                        new ArrayList<>(List.of(step)),
                        idx,
                        step.getDisplaySha(), step.getMessage());
            }
        }
        if (current != null) {
            result.add(0, current);
        }

        return result;
    }

    /** Updates the preview panel to reflect the current plan. */
    private void updatePreview() {
        SwingUtilities.invokeLater(() -> {
            previewModel.clear();
            previewToSourceRows.clear();
            previewRowActions.clear();

            List<PreviewEntry> entries = computePreview();

            previewModel.addElement("◀ Base commit  (original: " + steps.size() + " commits)");
            previewRowActions.put(previewModel.size() - 1, null);
            previewToSourceRows.put(previewModel.size() - 1, List.of());
            previewModel.addElement("│");
            previewRowActions.put(previewModel.size() - 1, null);
            previewToSourceRows.put(previewModel.size() - 1, List.of());

            for (int i = 0; i < entries.size(); i++) {
                PreviewEntry e = entries.get(i);
                String connector = (i < entries.size() - 1) ? "├─●" : "└─●";
                String actionTag = "";
                if (e.action == RebaseAction.REWORD) actionTag = " [reword]";
                String countTag = e.sourceSteps.size() > 1
                        ? " [" + e.sourceSteps.size() + " commits]"
                        : "";
                String line = String.format("%s %s%s %s%s",
                        connector, e.displaySha, actionTag, e.message, countTag);
                previewModel.addElement(line);
                previewRowActions.put(previewModel.size() - 1, e.action);
                previewToSourceRows.put(previewModel.size() - 1, new ArrayList<>(e.sourceIndices));

                if (e.sourceSteps.size() > 1) {
                    String subConnector = (i < entries.size() - 1) ? "│  " : "   ";
                    for (int j = 0; j < e.sourceSteps.size(); j++) {
                        RebaseStep s = e.sourceSteps.get(j);
                        int srcIdx = e.sourceIndices.get(j);
                        String subPrefix;
                        if (j == 0) {
                            subPrefix = subConnector + "╭─ ";
                        } else if (j == e.sourceSteps.size() - 1) {
                            subPrefix = subConnector + "╰─ ";
                        } else {
                            subPrefix = subConnector + "├─ ";
                        }
                        previewModel.addElement(subPrefix + s.getAction().label() + "  "
                                + s.getDisplaySha() + "  " + s.getMessage());
                        previewRowActions.put(previewModel.size() - 1, s.getAction());
                        previewToSourceRows.put(previewModel.size() - 1, List.of(srcIdx));
                    }
                    if (i < entries.size() - 1) {
                        previewModel.addElement("│  ");
                        previewRowActions.put(previewModel.size() - 1, null);
                        previewToSourceRows.put(previewModel.size() - 1, List.of());
                    }
                } else if (i < entries.size() - 1) {
                    previewModel.addElement("│");
                    previewRowActions.put(previewModel.size() - 1, null);
                    previewToSourceRows.put(previewModel.size() - 1, List.of());
                }
            }

            previewModel.addElement("│");
            previewRowActions.put(previewModel.size() - 1, null);
            previewToSourceRows.put(previewModel.size() - 1, List.of());
            previewModel.addElement("● HEAD  (final: " + entries.size() + " commits, "
                    + (steps.size() - entries.size()) + " removed)");
            previewRowActions.put(previewModel.size() - 1, null);
            previewToSourceRows.put(previewModel.size() - 1, List.of());

            int[] selected = table.getSelectedRows();
            if (selected.length > 0) {
                BitSet selectedRows = new BitSet();
                for (int r : selected) selectedRows.set(r);
                for (int i = 0; i < previewModel.size(); i++) {
                    List<Integer> srcs = previewToSourceRows.get(i);
                    if (srcs != null && !srcs.isEmpty()) {
                        boolean anyMatch = srcs.stream().anyMatch(selectedRows::get);
                        boolean allMatch = srcs.stream().allMatch(selectedRows::get);
                        if (allMatch) {
                            previewList.addSelectionInterval(i, i);
                        } else if (anyMatch) {
                            // Partial match – add selection but indicate visually via renderer
                            previewList.addSelectionInterval(i, i);
                        }
                    }
                }
            }
        });
    }

    /** Renders preview items with appropriate colours and action-based highlights. */
    private class PreviewCellRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value,
                int index, boolean isSelected, boolean cellHasFocus) {
            Component c = super.getListCellRendererComponent(
                    list, value, index, isSelected, cellHasFocus);
            String text = String.valueOf(value);
            boolean dark = SyntaxStyleUtil.isDarkTheme();

            RebaseAction action = previewRowActions.get(index);

            if (text.contains("Base commit") || text.contains("HEAD")) {
                c.setFont(c.getFont().deriveFont(Font.BOLD));
                c.setForeground(dark ? Color.LIGHT_GRAY : Color.DARK_GRAY);
            } else if (text.trim().startsWith("│") || text.trim().startsWith("├")
                    || text.trim().startsWith("└") || text.trim().startsWith("◀")
                    || text.trim().startsWith("●") || text.trim().startsWith("╭")
                    || text.trim().startsWith("╰") || text.isBlank()) {
                c.setForeground(dark ? new Color(130, 130, 130) : new Color(130, 130, 130));
            } else if (action != null) {
                c.setForeground(getTextColor(action, dark));
                if (action != RebaseAction.PICK) {
                    c.setFont(c.getFont().deriveFont(Font.BOLD));
                }
            }

            if (isSelected && c instanceof JComponent jc) {
                jc.setBorder(BorderFactory.createCompoundBorder(
                        jc.getBorder(),
                        BorderFactory.createEmptyBorder(0, 4, 0, 0)));
            }
            return c;
        }
    }

    // ── Table model ───────────────────────────────────────────────────────────

    private class RebasePlanModel extends AbstractTableModel {

        private static final String[] COLUMNS = {"Action", "SHA", "Commit Message"};

        @Override public int getRowCount()    { return steps.size(); }
        @Override public int getColumnCount() { return 3; }
        @Override public String getColumnName(int c) { return COLUMNS[c]; }

        @Override
        public boolean isCellEditable(int row, int col) {
            return col != 1;
        }

        @Override
        public Object getValueAt(int row, int col) {
            RebaseStep s = steps.get(row);
            return switch (col) {
                case 0  -> s.getAction().label();
                case 1  -> s.getDisplaySha();
                case 2  -> s.getMessage();
                default -> "";
            };
        }

        @Override
        public void setValueAt(Object value, int row, int col) {
            if (row < 0 || row >= steps.size()) return;
            RebaseStep s = steps.get(row);
            if (col == 0 && value instanceof String label) {
                for (RebaseAction a : ORDERED_ACTIONS) {
                    if (a.label().equals(label)) {
                        if ((a == RebaseAction.SQUASH || a == RebaseAction.FIXUP)
                                && row == steps.size() - 1) {
                            JOptionPane.showMessageDialog(InteractiveRebaseDialog.this,
                                    "Cannot " + a.label() + " the first (oldest) commit.\n"
                                            + "These actions require a preceding commit to combine with.",
                                    "Invalid Action", JOptionPane.WARNING_MESSAGE);
                            return;
                        }
                        s.setAction(a);
                        break;
                    }
                }
            } else if (col == 2 && value instanceof String msg) {
                s.setMessage(msg);
            }
            fireTableCellUpdated(row, col);
        }
    }

    // ── Cell renderers ────────────────────────────────────────────────────────

    /** Bold action label with the row's background colour. */
    private class ActionCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value,
                boolean isSelected, boolean hasFocus, int row, int col) {
            Component c = super.getTableCellRendererComponent(
                    t, value, isSelected, hasFocus, row, col);
            if (!isSelected && row < steps.size()) {
                c.setBackground(getRowColor()[actionIndex(steps.get(row).getAction())]);
                c.setFont(c.getFont().deriveFont(Font.BOLD));
                c.setForeground(getTextColor(steps.get(row).getAction(),
                        SyntaxStyleUtil.isDarkTheme()));
            }
            return c;
        }
    }

    /** Colours other columns by the row's current action. */
    private class RowColorRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value,
                boolean isSelected, boolean hasFocus, int row, int col) {
            Component c = super.getTableCellRendererComponent(
                    t, value, isSelected, hasFocus, row, col);
            if (!isSelected && row < steps.size()) {
                c.setBackground(getRowColor()[actionIndex(steps.get(row).getAction())]);
            }
            if (col == 1) {
                c.setFont(new Font(Font.MONOSPACED, Font.PLAIN, t.getFont().getSize()));
            }
            return c;
        }
    }

    // ── Drag-and-drop transfer handler ────────────────────────────────────────

    /**
     * Reorders rows by drag-and-drop within the table.
     * Supports dragging multiple selected rows, with visual drop indicator,
     * auto-scroll on edge, drag ghost image, and squash/fixup validation.
     */
    private TransferHandler buildTransferHandler() {
        return new TransferHandler() {

            private transient BufferedImage dragImage;

            @Override public int getSourceActions(JComponent c) { return MOVE; }

            @Override
            protected Transferable createTransferable(JComponent c) {
                stopEditing();
                dragSourceRows = table.getSelectedRows();
                if (dragSourceRows.length == 0) return null;

                createDragImage(dragSourceRows);

                String data = IntStream.of(dragSourceRows)
                        .mapToObj(String::valueOf)
                        .collect(Collectors.joining(","));
                return new StringSelection(data);
            }

            private void createDragImage(int[] rows) {
                try {
                    int maxRows = Math.min(rows.length, 5);
                    int h = table.getRowHeight() * maxRows + 4;
                    int w = table.getWidth() - 20;
                    dragImage = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D g2 = dragImage.createGraphics();
                    g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.75f));
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                            RenderingHints.VALUE_ANTIALIAS_ON);
                    for (int i = 0; i < maxRows; i++) {
                        int rowIdx = rows[i];
                        g2.translate(2, i * table.getRowHeight() + 2);
                        g2.setColor(getRowColor()[actionIndex(steps.get(rowIdx).getAction())]);
                        g2.fillRoundRect(0, 0, w - 4, table.getRowHeight() - 2, 6, 6);
                        g2.setColor(new Color(0, 0, 0, 100));
                        g2.drawRoundRect(0, 0, w - 4, table.getRowHeight() - 2, 6, 6);
                        g2.setFont(table.getFont());
                        g2.setColor(Color.BLACK);
                        String actionText = steps.get(rowIdx).getAction().label();
                        String shaText = steps.get(rowIdx).getDisplaySha();
                        String msgText = steps.get(rowIdx).getMessage();
                        g2.drawString(actionText, 8, table.getRowHeight() / 2 + 5);
                        g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, table.getFont().getSize()));
                        g2.drawString(shaText, 100, table.getRowHeight() / 2 + 5);
                        g2.setFont(table.getFont());
                        FontMetrics fm = g2.getFontMetrics();
                        int avail = w - 190;
                        String clipped = msgText;
                        if (fm.stringWidth(clipped) > avail) {
                            while (fm.stringWidth(clipped + "\u2026") > avail && clipped.length() > 0) {
                                clipped = clipped.substring(0, clipped.length() - 1);
                            }
                            clipped = clipped + "\u2026";
                        }
                        g2.drawString(clipped, 185, table.getRowHeight() / 2 + 5);
                        g2.translate(-2, -(i * table.getRowHeight() + 2));
                    }
                    if (rows.length > maxRows) {
                        g2.setColor(new Color(0, 0, 0, 180));
                        g2.setFont(g2.getFont().deriveFont(Font.BOLD));
                        g2.drawString("  + " + (rows.length - maxRows) + " more\u2026",
                                8, h - 6);
                    }
                    g2.dispose();
                } catch (Exception ignored) {
                    dragImage = null;
                }
            }

            @Override
            public Icon getVisualRepresentation(Transferable t) {
                if (dragImage != null) {
                    return new ImageIcon(dragImage);
                }
                return null;
            }

            @Override
            public boolean canImport(TransferSupport support) {
                if (!support.isDrop()
                        || !support.isDataFlavorSupported(DataFlavor.stringFlavor)
                        || dragSourceRows.length == 0) {
                    dropInsertIndex = -1;
                    stopAutoScroll();
                    table.repaint();
                    return false;
                }
                JTable.DropLocation dl = (JTable.DropLocation) support.getDropLocation();
                int newDropIdx = dl.getRow();
                if (newDropIdx != dropInsertIndex) {
                    dropInsertIndex = newDropIdx;
                    table.repaint();
                }

                JViewport viewport = (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, table);
                if (viewport != null) {
                    Point p = dl.getDropPoint();
                    if (p != null) {
                        Rectangle viewRect = viewport.getViewRect();
                        int threshold = table.getRowHeight() * 2;
                        if (p.y - viewRect.y < threshold) {
                            startAutoScroll(-1);
                        } else if (viewRect.y + viewRect.height - p.y < threshold) {
                            startAutoScroll(1);
                        } else {
                            stopAutoScroll();
                        }
                    }
                }
                return true;
            }

            @Override
            public boolean importData(TransferSupport support) {
                if (!canImport(support)) return false;
                stopAutoScroll();
                JTable.DropLocation dl = (JTable.DropLocation) support.getDropLocation();
                int to = dl.getRow();
                dropInsertIndex = -1;

                int[] fromRows = dragSourceRows.clone();
                dragSourceRows = new int[0];
                dragImage = null;

                if (fromRows.length == 0) return false;
                if (to < 0 || to > steps.size()) return false;

                boolean allAbove = IntStream.of(fromRows).allMatch(r -> r < to);
                int adjustedTo = to;
                if (allAbove) {
                    adjustedTo = to - fromRows.length;
                }

                BitSet fromSet = new BitSet();
                for (int r : fromRows) fromSet.set(r);
                for (int from : fromRows) {
                    int effTo = adjustedTo;
                    for (int r : fromRows) {
                        if (r < adjustedTo && from > r) effTo--;
                    }
                    if (from == effTo || (effTo > from && effTo < from + 1 + countConsecutive(fromSet, from))) {
                        table.repaint();
                        return false;
                    }
                }

                List<RebaseStep> moved = new ArrayList<>();
                for (int i = fromRows.length - 1; i >= 0; i--) {
                    moved.add(0, steps.remove(fromRows[i]));
                    if (fromRows[i] < adjustedTo) {
                        adjustedTo--;
                    }
                }
                for (int i = 0; i < moved.size(); i++) {
                    steps.add(adjustedTo + i, moved.get(i));
                }

                validateSquashFixupPositions(IntStream.range(adjustedTo, adjustedTo + moved.size()).toArray());

                model.fireTableDataChanged();
                table.clearSelection();
                for (int i = 0; i < moved.size(); i++) {
                    table.addRowSelectionInterval(adjustedTo + i, adjustedTo + i);
                }
                table.scrollRectToVisible(table.getCellRect(adjustedTo, 0, true));
                table.repaint();
                return true;
            }

            private int countConsecutive(BitSet set, int start) {
                int count = 0;
                int cur = start + 1;
                while (set.get(cur)) {
                    count++;
                    cur++;
                }
                return count;
            }

            @Override
            protected void exportDone(JComponent source, Transferable data, int action) {
                dragSourceRows = new int[0];
                dropInsertIndex = -1;
                dragImage = null;
                stopAutoScroll();
                table.repaint();
            }
        };
    }
}
