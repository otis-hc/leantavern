package org.leantavern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** What the core stores, as the UI sees it. JSON field names match the Rust side. */
final class Model {
    private Model() {}

    static final String DEFAULT_AVATAR = Avatar.CHARACTER;

    /** A character list row: just enough to show it (the card loads when it's opened). */
    record Summary(long id, String name, boolean fav, String version, String excerpt, String avatar,
            List<String> tags, long chats, long recent, long size) {
        static Summary of(JSONObject o) {
            return new Summary(o.optLong("id"), o.optString("name"), o.optBoolean("fav"),
                    o.optString("character_version"), o.optString("excerpt"), o.optString("avatar", DEFAULT_AVATAR),
                    strings(o.optJSONArray("tags")), o.optLong("chats"), o.optLong("recent"), o.optLong("size"));
        }
    }

    /** A whole card; {@code data} is its JSON, edited in place by the character editor. */
    record Character(long id, String avatar, JSONObject data) {
        static Character of(JSONObject o) {
            return new Character(o.optLong("id"), o.optString("avatar", DEFAULT_AVATAR), o);
        }

        String name() {
            return data.optString("name");
        }

        String firstMes() {
            return data.optString("first_mes");
        }

        String creatorNotes() {
            return data.optString("creator_notes");
        }
    }

    /**
     * One message (no timestamp); {@code swipes} are its alternative replies and {@code swipeId} the
     * one shown. {@code reasoning} is each swipe's, {@code thoughtMs} how long it took (0 or missing:
     * unknown) and {@code notes} its changes to the private notes, all by the same index.
     */
    record Message(long id, String name, boolean isUser, boolean isSystem, List<String> swipes, int swipeId,
            List<String> reasoning, List<Long> thoughtMs, List<List<NoteChange>> notes) {
        String text() {
            return swipeId < swipes.size() ? swipes.get(swipeId) : "";
        }

        String thoughts() {
            return swipeId < reasoning.size() ? reasoning.get(swipeId) : "";
        }

        long thoughtTime() {
            return swipeId < thoughtMs.size() ? thoughtMs.get(swipeId) : 0;
        }

        List<NoteChange> noteChanges() {
            return swipeId < notes.size() ? notes.get(swipeId) : List.of();
        }

        /** The same message showing another swipe. */
        Message withSwipe(int id) {
            return new Message(this.id, name, isUser, isSystem, swipes, id, reasoning, thoughtMs, notes);
        }

        static Message of(JSONObject o) {
            JSONArray thought = o.optJSONArray("thought_ms");
            List<Long> ms = new ArrayList<>();
            for (int i = 0; thought != null && i < thought.length(); i++) ms.add(thought.optLong(i));
            JSONArray marks = o.optJSONArray("marks");
            List<List<NoteChange>> notes = new ArrayList<>();
            for (int i = 0; marks != null && i < marks.length(); i++) {
                JSONObject mark = marks.optJSONObject(i);
                notes.add(NoteChange.list(mark == null ? null : mark.optJSONArray("changes")));
            }
            return new Message(o.optLong("id"), o.optString("name"), o.optBoolean("is_user"),
                    o.optBoolean("is_system"), strings(o.optJSONArray("swipes")), o.optInt("swipe_id"),
                    strings(o.optJSONArray("reasoning")), ms, notes);
        }
    }

    /**
     * A change to the chat's private notes: {@code action} add, update or remove; {@code text}
     * empty when it kept the old one; {@code turns} 0 when none was given; {@code by} reply, curator
     * or user.
     */
    record NoteChange(String action, long id, String text, long turns, String by) {
        static List<NoteChange> list(JSONArray a) {
            List<NoteChange> out = new ArrayList<>();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject c = a.optJSONObject(i);
                if (c == null) continue;
                out.add(new NoteChange(c.optString("action"), c.optLong("id"), c.optString("text"),
                        c.optLong("turns"), c.optString("by", "reply")));
            }
            return out;
        }
    }

    /** A generated image in the gallery, without its pixels; {@code width} and {@code height} are the stored image's. */
    record Image(long id, boolean fav, String prompt, String revisedPrompt, String model, int width, int height) {
        static Image of(JSONObject o) {
            return new Image(o.optLong("id"), o.optBoolean("fav"), o.optString("prompt"), o.optString("revised_prompt"),
                    o.optString("model"), o.optInt("width"), o.optInt("height"));
        }

        Image withFav(boolean on) {
            return new Image(id, on, prompt, revisedPrompt, model, width, height);
        }
    }

    /** A chat in the history list: most recently used first, numbered in the order they were started. */
    record Chat(long id, long characterId, String name, long number, long messages, long size, String last) {
        static Chat of(JSONObject o) {
            return new Chat(o.optLong("id"), o.optLong("character_id"), o.optString("name"), o.optLong("number"),
                    o.optLong("messages"), o.optLong("size"), o.optString("last"));
        }

        String title() {
            return name.isEmpty() ? "Chat #" + number : name;
        }
    }

    /**
     * A persona; {@code data} is its whole JSON: name, description, where the description goes
     * ("position": "none", "prompt" or "at_depth", with "depth" and "role"), its "lorebook" and the
     * "characters" it's locked to.
     */
    record Persona(long id, JSONObject data) {
        static Persona of(JSONObject o) {
            return new Persona(o.optLong("id"), o);
        }

        String avatar() {
            return data.optString("avatar", Avatar.USER);
        }

        static Persona of(long id, String name, String description) {
            try {
                return of(new JSONObject().put("id", id).put("name", name).put("description", description));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        String name() {
            return data.optString("name");
        }

        String description() {
            return data.optString("description");
        }

        String title() {
            return data.optString("title");
        }

        String position() {
            return data.optString("position", "prompt");
        }

        long lorebook() {
            return data.optLong("lorebook");
        }

        List<Long> characters() {
            List<Long> out = new ArrayList<>();
            JSONArray a = data.optJSONArray("characters");
            for (int i = 0; a != null && i < a.length(); i++) out.add(a.optLong(i));
            return out;
        }

        /** A copy with {@code key} set (id 0 and a new name make a duplicate). */
        Persona with(String key, Object value) {
            try {
                JSONObject copy = new JSONObject(data.toString()).put(key, value);
                return of(copy);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        JSONObject json() {
            return data;
        }
    }

    record Lorebook(long id, String name, long entries) {
        static Lorebook of(JSONObject o) {
            return new Lorebook(o.optLong("id"), o.optString("name"), o.optLong("entries"));
        }
    }

    static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    static <T> List<T> list(String json, java.util.function.Function<JSONObject, T> parse) throws JSONException {
        return list(new JSONArray(json), parse);
    }

    static <T> List<T> list(JSONArray a, java.util.function.Function<JSONObject, T> parse) throws JSONException {
        List<T> out = new ArrayList<>(a.length());
        for (int i = 0; i < a.length(); i++) out.add(parse.apply(a.getJSONObject(i)));
        return out;
    }
}
