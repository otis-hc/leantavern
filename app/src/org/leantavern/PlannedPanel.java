package org.leantavern;

import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

/** A top-bar drawer whose feature isn't built yet: says so, and what it will be. */
final class PlannedPanel implements Shell.Panel {
    private final View view;

    PlannedPanel(Shell shell, String title, String plan) {
        Form f = new Form(shell.c, shell.app.settings);
        f.h3(title);
        f.standout("Not supported yet");
        TextView note = f.note(plan);
        note.setGravity(Gravity.START);
        view = f.scroll();
    }

    @Override
    public View view() {
        return view;
    }
}
