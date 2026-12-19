package org.leantavern;

/** Stands in for the real activity, whose platform APIs layoutlib lacks; panels only reference it. */
class MainActivity extends android.app.Activity {
    Documents documents;

    static final String SCREENSHOTS = "security.screenshots";
    static final String KEEP_AWAKE = "keep_awake";

    void documentSaved() {}

    void allowScreenshots(boolean on) {}

    void keepAwake(boolean on) {}

    void restore(java.io.File backup) {}

    Shell redraw() {
        return null;
    }
}
