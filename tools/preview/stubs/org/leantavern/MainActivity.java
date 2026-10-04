package org.leantavern;

/** Stands in for the real activity, whose platform APIs layoutlib lacks; panels only reference it. */
class MainActivity extends android.app.Activity {
    Documents documents;

    void documentSaved() {}
}
