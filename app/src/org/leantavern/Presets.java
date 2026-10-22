package org.leantavern;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * AI Response Configuration presets: each a snapshot of every "openai." setting, kept in
 * "openai.presets". A preset pinned to a character takes over while one of its chats is open; on
 * leaving, the settings go back to exactly what they were, unsaved changes included.
 */
final class Presets {
    static final String DEFAULT = "Default";
    private static final String CURRENT = "openai.preset";
    private static final String ALL = "openai.presets";
    /** {character id: preset name}. Outside "openai.", so no preset holds it. */
    private static final String PINS = "preset.pins";
    /** What a pinned preset replaced, {name, values}, until it's put back. */
    private static final String AWAY = "preset.away";

    private final Settings settings;

    Presets(Settings settings) {
        this.settings = settings;
    }

    String current() {
        return settings.string(CURRENT, DEFAULT);
    }

    List<String> names() {
        List<String> names = new ArrayList<>();
        names.add(DEFAULT);
        settings.object(ALL).keys().forEachRemaining(n -> {
            if (!n.equals(DEFAULT)) names.add(n);
        });
        return names;
    }

    boolean exists(String name) {
        return name.equals(DEFAULT) || settings.object(ALL).has(name);
    }

    /** The settings a preset holds: every "openai." one but the preset bookkeeping. */
    private List<String> keys() {
        List<String> keys = new ArrayList<>();
        for (String k : settings.keys()) {
            if (k.startsWith("openai.") && !k.equals(CURRENT) && !k.equals(ALL)) keys.add(k);
        }
        return keys;
    }

    JSONObject snapshot() {
        JSONObject out = new JSONObject();
        for (String k : keys()) put(out, k, settings.get(k));
        return out;
    }

    /** Replaces the "openai." settings with the preset's (none for the built-in Default). */
    void apply(String name) {
        replace(settings.object(ALL).optJSONObject(name));
        settings.put(CURRENT, name);
    }

    private void replace(JSONObject values) {
        for (String k : keys()) settings.remove(k);
        if (values != null) values.keys().forEachRemaining(k -> settings.put(k, values.opt(k)));
    }

    /** Saves {@code values} as the preset {@code name}; null deletes it. */
    void store(String name, JSONObject values) {
        JSONObject all = settings.object(ALL);
        if (values == null) {
            all.remove(name);
        } else {
            put(all, name, values);
        }
        settings.put(ALL, all);
    }

    void rename(String old, String name) {
        store(name, settings.object(ALL).optJSONObject(old));
        store(old, null);
        settings.put(CURRENT, name);
        repin(old, name);
    }

    void delete(String name) {
        store(name, null);
        repin(name, null);
        apply(DEFAULT);
    }

    // --- Pinned to characters ---

    /** The preset pinned to {@code character}, or null. */
    String pinned(long character) {
        String name = settings.object(PINS).optString(String.valueOf(character), "");
        return name.isEmpty() ? null : name;
    }

    /** Pins {@code name} to {@code character}; null unpins. */
    void pin(long character, String name) {
        JSONObject pins = settings.object(PINS);
        if (name == null) {
            pins.remove(String.valueOf(character));
        } else {
            put(pins, String.valueOf(character), name);
        }
        settings.put(PINS, pins);
    }

    /** Points pins at a renamed preset ({@code to} null: a deleted one lets go). */
    private void repin(String from, String to) {
        JSONObject pins = settings.object(PINS);
        for (Iterator<String> it = pins.keys(); it.hasNext(); ) {
            String character = it.next();
            if (!pins.optString(character).equals(from)) continue;
            if (to == null) {
                it.remove();
            } else {
                put(pins, character, to);
            }
        }
        settings.put(PINS, pins);
        JSONObject away = settings.object(AWAY);
        if (to != null && away.optString("name").equals(from)) settings.put(AWAY, put(away, "name", to));
    }

    /**
     * Follows the open character ({@code 0}: none): its pinned preset takes over, or what one replaced
     * comes back. Returns the preset now in use, or null when nothing changed.
     */
    String follow(long character) {
        String pin = character == 0 ? null : pinned(character);
        if (pin != null && !exists(pin)) pin = null;
        JSONObject away = settings.get(AWAY) instanceof JSONObject o ? o : null;
        if (pin == null) {
            if (away == null) return null;
            settings.remove(AWAY);
            String name = away.optString("name", DEFAULT);
            if (!exists(name)) {
                apply(DEFAULT);
                return DEFAULT;
            }
            replace(away.optJSONObject("values"));
            settings.put(CURRENT, name);
            return name;
        }
        if (pin.equals(current())) return null;
        if (away == null) settings.put(AWAY, put(put(new JSONObject(), "name", current()), "values", snapshot()));
        apply(pin);
        return pin;
    }

    private static JSONObject put(JSONObject o, String key, Object value) {
        try {
            return o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
