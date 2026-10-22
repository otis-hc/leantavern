package org.leantavern;

/** Stands in for the process-wide session (alarms, the foreground service): no data is open. */
final class Session {
    private Session() {}

    static App app() {
        return null;
    }
}
