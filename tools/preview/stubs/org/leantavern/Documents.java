package org.leantavern;

/** Stands in for the system file picker, which layoutlib lacks ({@code OpenableColumns}). */
final class Documents {
    record Picked(String name, byte[] data) {}

    void open(String[] types, java.util.function.Consumer<Picked> done) {}

    void save(String name, String type, byte[] data) {}

    void saveImage(byte[] png) {}

    void result(int request, int result, android.content.Intent intent) {}

    static String stem(String name) {
        return name;
    }
}
