package jp.tonekeep.app.studio.model;

import java.util.ArrayDeque;

public final class EditHistory {
    private static final int LIMIT = 80;
    private final ArrayDeque<StudioSettings> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
    private StudioSettings current;

    public EditHistory(StudioSettings initial) { current = initial; }
    public StudioSettings current() { return current; }
    public boolean canUndo() { return !undo.isEmpty(); }
    public boolean canRedo() { return !redo.isEmpty(); }

    public void change(StudioSettings next) {
        if (current.equals(next)) return;
        undo.addLast(current);
        if (undo.size() > LIMIT) undo.removeFirst();
        redo.clear();
        current = next;
    }

    public void undo() {
        if (!canUndo()) return;
        redo.addLast(current);
        current = undo.removeLast();
    }

    public void redo() {
        if (!canRedo()) return;
        undo.addLast(current);
        current = redo.removeLast();
    }
}
