package org.leantavern;

/** Stands in for the real activity, whose platform APIs layoutlib lacks; panels only reference it. */
class MainActivity extends android.app.Activity {
    Documents documents;

    static final String SCREENSHOTS = "security.screenshots";

    void documentSaved() {}

    void allowScreenshots(boolean on) {}

    void restore(java.io.File backup) {}

    Shell redraw() {
        return null;
    }
}
