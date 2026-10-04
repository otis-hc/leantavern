package org.leantavern;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The user's settings as one flat JSON object, keyed like SillyTavern's ({@code openai.temp},
 * {@code power_user.chat_display}). Every change is handed to {@code onChange} to be saved.
 */
final class Settings {
    private final JSONObject values;
    private Runnable onChange;

    Settings(JSONObject values, Runnable onChange) {
        this.values = values;
        this.onChange = onChange;
    }

    double number(String key, double def) {
        return values.optDouble(key, def);
    }

    boolean flag(String key, boolean def) {
        return values.optBoolean(key, def);
    }

    String string(String key, String def) {
        return values.optString(key, def);
    }

    void put(String key, Object value) {
        try {
            values.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(key, e);
        }
        if (onChange != null) onChange.run();
    }

    void remove(String key) {
        values.remove(key);
        if (onChange != null) onChange.run();
    }

    java.util.List<String> keys() {
        java.util.List<String> out = new java.util.ArrayList<>();
        values.keys().forEachRemaining(out::add);
        return out;
    }

    Object get(String key) {
        return values.opt(key);
    }

    JSONObject object(String key) {
        JSONObject o = values.optJSONObject(key);
        return o == null ? new JSONObject() : o;
    }

    org.json.JSONArray array(String key) {
        org.json.JSONArray a = values.optJSONArray(key);
        return a == null ? new org.json.JSONArray() : a;
    }

    void setOnChange(Runnable onChange) {
        this.onChange = onChange;
    }

    /** A copy of the values, safe to hand to another thread. */
    JSONObject copy() {
        try {
            return new JSONObject(values.toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    String json() {
        return values.toString();
    }
}
