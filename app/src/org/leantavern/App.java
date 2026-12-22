package org.leantavern;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * What the screen shows: settings, characters, personas, lorebooks and the open chat. Everything
 * goes through the core in the background; the UI listens through the callbacks. Without a core
 * (previews) it only keeps state.
 */
final class App {
    /** Device-side key protection, implemented by the activity; null in previews. */
    interface Security {
        /** What opening the data takes. */
        enum Protection { NONE, ANY_UNLOCK, BIOMETRIC_ONLY }

        Protection protection();

        /** Where the keys live: "StrongBox", "TEE" or "Software". */
        String level();

        /** {@code failed} gets null when the user cancelled. */
        void protect(Protection protection, Runnable done, Consumer<String> failed);
    }

    private static final long SAVE_DELAY_MS = 400;
    /** The least time from one poll's start to the next's: what arrives meanwhile comes as one piece. */
    private static final long POLL_MS = 40;
    /** How long a poll waits in the core for news; it still answers each second for the thinking timer. */
    private static final long POLL_WAIT_MS = 1000;
    /** The unsent message's setting: one for all chats. */
    private static final String DRAFT = "draft";
    /** Nobody watches a reply streaming out of sight: polls only notice when it's done. */
    private static final long BACKGROUND_POLL_MS = 1000;
    /** After a stop, taps on the send button meant for the stop one don't ask for a new reply. */
    private static final long STOP_COOLDOWN_MS = 800;
    /** Messages loaded at a time. */
    private static final int PAGE = 100;

    final Core core;
    final Settings settings;
    final Images images = new Images(this);
    final Presets presets;
    /** Follows the activity, which can be recreated while the data stays open. */
    Security security;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable flushSettings = this::flushSettings;
    private final Runnable flushDraft = this::flushDraft;
    /** The message being typed, kept until it's sent; {@code draftChanged}: not saved yet. */
    String draft = "";
    private boolean draftChanged;

    List<Model.Summary> characters = new ArrayList<>();
    Model.Character character;
    long chatId;
    List<Model.Message> chat = new ArrayList<>();
    /** How many of the latest messages are loaded, and whether there are older ones. */
    private int loaded = PAGE;
    boolean olderMessages;
    List<Model.Persona> personas = new ArrayList<>();
    List<Model.Lorebook> lorebooks = new ArrayList<>();
    /** The welcome page's recent chats as last loaded; null until then. */
    List<Model.Chat> recent;
    /** The persona locked to the open chat, 0 for none. */
    long chatPersona;
    /** The chat the open one was branched from, 0 for none. */
    long parentChat;
    List<String> models = new ArrayList<>();
    boolean connected;
    boolean connecting;
    /** Counts connection checks, so a stale one's answer is dropped. */
    private int connection;
    private boolean closed;
    /** Counts chat opens so a rapid second choice discards the first one's result. */
    private int opening;

    /** The replies on their way, by chat: at most one each. */
    private final Map<Long, Reply> replies = new HashMap<>();
    /** The message the chat view brings into view next time it's built (0: none); it clears it. */
    long focusMessage;
    private long stoppedAt = Long.MIN_VALUE / 2;
    /** Formats the open chat's reply being written for the screen; called on the polling thread. */
    volatile Render render = Render.PLAIN;
    /** Whether the reasoning of the open chat's reply being written is open: closed, it isn't rendered. */
    volatile boolean liveThoughtsOpen;
    /** No screen shows the chat: polls slow down. */
    private boolean background;
    /** Counts requests that change messages: a reply that finished meanwhile reloads the chat. */
    private int chatEdits;

    Runnable onChat = () -> {};
    Runnable onCharacters = () -> {};
    Runnable onPersonas = () -> {};
    Runnable onLorebooks = () -> {};
    Runnable onStream = () -> {};
    /** A reply started or finished in the open chat: only the end of the chat changed. */
    Runnable onTail = () -> {};
    /** One message of the open chat changed in place, by its index in {@link #chat}. */
    java.util.function.IntConsumer onMessage = i -> {};
    Runnable onConnection = () -> {};
    /** A generation ended, in any chat. */
    Runnable onIdle = () -> {};
    /** A reply started or ended, in any chat. */
    Runnable onReplies = () -> {};
    /** A preset pinned to a character switched in or out. */
    Runnable onPreset = () -> {};
    Consumer<String> onError = m -> {};
    Consumer<String> onInfo = m -> {};
    Consumer<String> onWarning = m -> {};
    /** Several personas are locked to the character: the UI asks which. */
    java.util.function.BiConsumer<List<Model.Persona>, Consumer<Long>> onChoosePersona = (list, pick) -> {};

    App(Core core, JSONObject settings, Security security) {
        this.core = core;
        this.security = security;
        this.settings = new Settings(settings, () -> {
            main.removeCallbacks(flushSettings);
            main.postDelayed(flushSettings, SAVE_DELAY_MS);
        });
        presets = new Presets(this.settings);
        // Starts without a chat: a pinned preset left in use when the app last stopped steps back.
        presets.follow(0);
        if (profiles().length() == 0) addProfile("Main");
    }

    /** Lets go of the screen: nothing calls back into it anymore. */
    void detach() {
        onChat = onCharacters = onPersonas = onLorebooks = onStream = onTail = onConnection = onPreset = onReplies
                = () -> {};
        onMessage = i -> {};
        render = Render.PLAIN;
        onError = onInfo = onWarning = m -> {};
        onChoosePersona = (list, pick) -> {};
        images.onChange = () -> {};
        security = null;
    }

    /** Stops UI polling and destroys the core, saving a partial generation first. */
    void close() {
        closed = true;
        connection++;
        main.removeCallbacksAndMessages(null);
        Pixels.clear();
        core.close();
    }

    /** An avatar was set or taken away: the lists and the open chat show the new one. */
    void avatarChanged(String owner, long id, boolean has) {
        String key = "db:" + owner + ":" + id;
        Pixels.forget(key);
        if (owner.equals("character")) {
            if (character != null && character.id() == id) {
                character = new Model.Character(id, has ? key : Model.DEFAULT_AVATAR, character.data());
            }
            loadCharacters();
        } else {
            loadPersonas();
        }
        onChat.run();
    }

    /** The current persona's avatar, for the user's messages. */
    String userAvatar() {
        Model.Persona p = persona();
        return p == null ? Avatar.USER : p.avatar();
    }

    // --- Plumbing ---

    <T> void run(Callable<T> work, Consumer<T> done) {
        run(work, done, null);
    }

    /** {@code failed} runs before the error is shown. */
    <T> void run(Callable<T> work, Consumer<T> done, Runnable failed) {
        if (core == null) return;
        Async.run(work, done, e -> {
            if (failed != null) failed.run();
            onError.accept(e.getMessage());
        });
    }

    private void call(String method, JSONObject args, Consumer<String> done) {
        call(method, args, done, null);
    }

    private void call(String method, JSONObject args, Consumer<String> done, Runnable failed) {
        if (method.startsWith("messages.") && !method.equals("messages.list")) chatEdits++;
        run(() -> core.call(method, args == null ? "" : args.toString()), done, failed);
    }

    void importData(String method, byte[] data, Consumer<Long> done) {
        run(() -> Long.parseLong(core.importData(method, "{}", data)), done);
    }

    void exportData(String method, long id, String format, Consumer<byte[]> done) {
        run(() -> core.exportData(method, args("id", id, "format", format).toString()), done);
    }

    void importJson(String method, String name, byte[] data, Consumer<String> done) {
        run(() -> {
            JSONObject value = new JSONObject(new String(data, java.nio.charset.StandardCharsets.UTF_8));
            return core.call(method, args("name", name, "data", value).toString());
        }, done);
    }

    void exportJson(String method, JSONObject args, Consumer<byte[]> done) {
        run(() -> core.call(method, args.toString()).getBytes(java.nio.charset.StandardCharsets.UTF_8), done);
    }

    static JSONObject args(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return o;
    }

    /** Saves pending setting changes now (also called when the app goes to the background). */
    void flushSettings() {
        main.removeCallbacks(flushSettings);
        JSONObject snapshot;
        try {
            snapshot = new JSONObject(settings.json());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        call("settings.set", args("key", "settings", "value", snapshot), null);
    }

    void setDraft(String text) {
        if (text.equals(draft)) return;
        draft = text;
        draftChanged = true;
        main.removeCallbacks(flushDraft);
        main.postDelayed(flushDraft, SAVE_DELAY_MS);
    }

    /** Saves the unsent message now, if it changed (also called when the app goes to the background). */
    void flushDraft() {
        main.removeCallbacks(flushDraft);
        if (!draftChanged) return;
        draftChanged = false;
        call("settings.set", args("key", DRAFT, "value", draft), null);
    }

    // --- Characters ---

    /**
     * Reads everything the first screen shows (the small lists used throughout the UI, the recent
     * chats and their avatars), so it draws once, complete. Blocks: call it off the UI thread,
     * before a screen is attached.
     */
    void preload() throws JSONException {
        JSONObject found = new JSONObject(core.call("app.bootstrap", ""));
        characters = Model.list(found.getJSONArray("characters"), Model.Summary::of);
        personas = Model.list(found.getJSONArray("personas"), Model.Persona::of);
        lorebooks = Model.list(found.getJSONArray("lorebooks"), Model.Lorebook::of);
        Object saved = new JSONTokener(core.call("settings.get", args("key", DRAFT).toString())).nextValue();
        draft = saved instanceof String text ? text : "";
        if (characters.isEmpty()) return;
        recent = Model.list(core.call("chats.recent", recentArgs().toString()), Model.Chat::of);
        for (Model.Chat chat : recent) {
            for (Model.Summary s : characters) {
                if (s.id() == chat.characterId() && s.avatar().startsWith("db:")) images.cacheAvatar(s.avatar());
            }
        }
    }

    /** There's always a persona to speak as, and a current one. */
    void ensurePersona() {
        if (personas.isEmpty()) {
            savePersona(Model.Persona.of(0, "User", ""), true);
        } else if (persona() == null) {
            settings.put("persona.current", personas.get(0).id());
        }
    }

    void loadCharacters() {
        loadCharacters(null);
    }

    void loadCharacters(Runnable done) {
        run(() -> Model.list(core.call("characters.list", ""), Model.Summary::of), list -> {
            characters = list;
            onCharacters.run();
            if (done != null) done.run();
        });
    }

    /** Opens the character's latest chat (a new one with its greeting if it has none). */
    void open(long characterId) {
        loadChat(args("character_id", characterId, "limit", PAGE));
    }

    /** Creates ({@code id} 0) or updates a card; reopens it when it's the open one. */
    void saveCharacter(JSONObject card, Consumer<Long> done) {
        call("characters.save", card, id -> {
            long saved = Long.parseLong(id);
            loadCharacters();
            if (character != null && character.id() == saved) {
                Model.Character before = character;
                try {
                    // The avatar is the open one's: an editor's card may predate an upload or removal.
                    character = new Model.Character(saved, before.avatar(),
                            new JSONObject(card.toString()).put("id", saved));
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
                boolean renamed = !character.name().equals(before.name());
                // The core gives an untouched chat (its greeting alone) the card's new greetings; other
                // edits leave the chat as it is, so typing in the editor doesn't reload it each pause.
                boolean untouched = chat.isEmpty() || onlyGreeting();
                if (untouched && (renamed || greetingsChanged(before.data(), character.data()))) {
                    reloadChat();
                } else if (renamed) {
                    onChat.run();
                }
            }
            if (done != null) done.accept(saved);
        });
    }

    private static boolean greetingsChanged(JSONObject a, JSONObject b) {
        return !a.optString("first_mes").equals(b.optString("first_mes"))
                || !Model.strings(a.optJSONArray("alternate_greetings"))
                        .equals(Model.strings(b.optJSONArray("alternate_greetings")));
    }

    void deleteCharacter(long id) {
        call("characters.delete", args("id", id), r -> {
            presets.pin(id, null);
            if (character != null && character.id() == id) closeChat();
            loadCharacters();
        });
    }

    // --- Chats ---

    void openChat(long id) {
        loadChat(args("chat_id", id, "limit", PAGE));
    }

    /**
     * Opens a chat with {@code messageId} (0: none) brought into view; {@code after} messages
     * follow it, and enough pages load to hold it.
     */
    void openChatAt(long chatId, long messageId, int after) {
        loadChat(args("chat_id", chatId, "limit", (after / PAGE + 1) * PAGE), messageId);
    }

    /** The chats of {@code characterId} (0: everyone's) {@code query} finds, most recently used first. */
    void searchChats(String query, long characterId, Consumer<List<Model.Found>> done) {
        String request = args("query", query, "character_id", characterId).toString();
        run(() -> Model.list(core.call("chats.search", request), Model.Found::of), done);
    }

    /** Loads the open chat's messages again. */
    void reloadChat() {
        if (chatId == 0) return;
        long id = chatId;
        int limit = loaded;
        call("messages.list", args("chat_id", id, "limit", limit), json -> {
            try {
                chat = Model.list(json, Model.Message::of);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            olderMessages = chat.size() >= limit;
            onChat.run();
        });
    }

    /** Loads another page of older messages. */
    void loadOlder() {
        loaded += PAGE;
        reloadChat();
    }

    void newChat() {
        if (character == null) return;
        call("chats.create", args("id", character.id()), id -> openChat(Long.parseLong(id)));
    }

    void chats(Consumer<List<Model.Chat>> done) {
        if (character == null) return;
        run(() -> Model.list(core.call("chats.list", args("id", character.id()).toString()), Model.Chat::of), done);
    }

    /** The latest chats of any character, plus the pinned ones, most recently used first. */
    void recentChats(Consumer<List<Model.Chat>> done) {
        List<Long> asked = pinnedChats();
        String request = recentArgs().toString();
        run(() -> Model.list(core.call("chats.recent", request), Model.Chat::of), chats -> {
            forgetGonePins(asked, chats);
            done.accept(chats);
        });
    }

    /** Pinned chats {@code asked} for and missing from {@code recent} were deleted: unpins them. */
    private void forgetGonePins(List<Long> asked, List<Model.Chat> recent) {
        Set<Long> there = new HashSet<>();
        for (Model.Chat chat : recent) there.add(chat.id());
        List<Long> pinned = pinnedChats();
        if (!pinned.removeIf(id -> asked.contains(id) && !there.contains(id))) return;
        JSONArray kept = new JSONArray();
        for (long id : pinned) kept.put(id);
        settings.put(RECENT + "pinned", kept);
    }

    static final String RECENT = "recent_chats.";
    static final int RECENT_MAX = 15;

    /** A positive whole recent-chats setting. */
    int recentSetting(String name, int def) {
        return Math.max(1, (int) settings.number(RECENT + name, def));
    }

    List<Long> pinnedChats() {
        List<Long> out = new ArrayList<>();
        JSONArray a = settings.array(RECENT + "pinned");
        for (int i = 0; i < a.length(); i++) out.add(a.optLong(i));
        return out;
    }

    private JSONObject recentArgs() {
        JSONArray ids = new JSONArray();
        for (long id : pinnedChats()) ids.put(id);
        return args("max", recentSetting("max", RECENT_MAX), "pinned", ids);
    }

    void renameChat(long id, String name, Runnable done) {
        call("chats.rename", args("id", id, "name", name), r -> done.run());
    }

    /** Opens one chat of a character. */
    void openChat(long characterId, long chatId) {
        loadChat(args("chat_id", chatId, "limit", PAGE));
    }

    private void loadChat(JSONObject request) {
        loadChat(request, 0);
    }

    /**
     * Loads everything needed for the first frame of a chat in one core/database round trip, and
     * has {@code focus} (0: none) brought into view.
     */
    private void loadChat(JSONObject request, long focus) {
        int requested = ++opening;
        run(() -> new JSONObject(core.call("chats.load", request.toString())), found -> {
            if (requested != opening) return;
            try {
                character = Model.Character.of(found.getJSONObject("character"));
                chatId = found.getLong("chat_id");
                loaded = request.optInt("limit", PAGE);
                chat = Model.list(found.getJSONArray("messages"), Model.Message::of);
                olderMessages = chat.size() >= loaded;
                parentChat = found.isNull("parent") ? 0 : found.getLong("parent");
                selectPersonaForChat(chatId, found.getJSONObject("persona"));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            followPreset();
            focusMessage = focus;
            onChat.run();
            hurry();
        });
    }

    void deleteChat(long id, Runnable done) {
        call("chats.delete", args("id", id), r -> {
            // The character stays open, in its latest chat (a new one when this was the last).
            if (id == chatId && character != null) open(character.id());
            done.run();
        });
    }

    void closeChat() {
        opening++;
        character = null;
        chatId = 0;
        chatPersona = 0;
        parentChat = 0;
        chat = new ArrayList<>();
        followPreset();
        onChat.run();
    }

    /** The open character's pinned preset while its chats are open; on leaving, what was in use. */
    private void followPreset() {
        String now = presets.follow(character == null ? 0 : character.id());
        if (now == null) return;
        onPreset.run();
        onInfo.accept(character != null && now.equals(presets.pinned(character.id()))
                ? "Preset \"" + now + "\", pinned to " + character.name() + "."
                : "Back to the preset \"" + now + "\".");
    }

    // --- Messages ---

    /** Sends {@code text} (if any) and asks for a reply. */
    void send(String text) {
        if (character == null) {
            onError.accept("Select a character first.");
            return;
        }
        if (writingHere()) return;
        if (text.isEmpty()) {
            generate("new");
            return;
        }
        long to = chatId;
        String name = character.name();
        // Saved empty before the message is: a crash between them can't bring back what was sent.
        flushDraft();
        call("messages.send", args("chat_id", to, "text", text), m -> {
            // The reply is asked for even if the chat was left meanwhile.
            if (chatId == to && character != null) {
                List<Model.Message> out = new ArrayList<>(chat);
                try {
                    out.add(Model.Message.of(new JSONObject(m)));
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
                chat = out;
            }
            start(new Reply(to, "new", null, name, chatEdits));
        });
    }

    /**
     * Shows another swipe of the last reply; past the last one, generates a new one. {@code failed}
     * runs when the chat stays as it was.
     */
    void swipe(int delta, Runnable failed) {
        Model.Message last = lastIsReply() && !writingHere() ? chat.get(chat.size() - 1) : null;
        int next = last == null ? -1 : last.swipeId() + delta;
        if (next < 0) {
            failed.run();
            return;
        }
        if (next >= last.swipes().size()) {
            // A greeting alone cycles through the card's greetings.
            if (onlyGreeting()) {
                next = 0;
            } else {
                generate("swipe");
                return;
            }
        }
        long in = chatId;
        call("messages.swipe", args("id", last.id(), "swipe_id", next), m -> changed(in, m), failed);
    }

    void regenerate() {
        generate(lastIsReply() ? "swipe" : "new");
    }

    void continueReply() {
        generate(lastIsReply() ? "continue" : "new");
    }

    /** The chat holds just the character's greeting. */
    boolean onlyGreeting() {
        return chat.size() == 1 && lastIsReply();
    }

    /** The last message is a reply that can be swiped or continued: not the user's, not hidden. */
    boolean lastIsReply() {
        if (chat.isEmpty()) return false;
        Model.Message last = chat.get(chat.size() - 1);
        return !last.isUser() && !last.isSystem();
    }

    void editMessage(long id, String text) {
        long in = chatId;
        call("messages.edit", args("id", id, "text", text), m -> changed(in, m));
    }

    /** Moves a message one place; {@code moved} gets the id it now has, before the chat reloads. */
    void moveMessage(long id, boolean up, java.util.function.LongConsumer moved) {
        call("messages.move", args("id", id, "up", up), to -> {
            if (!to.equals("null")) moved.accept(Long.parseLong(to));
            reloadChat();
        });
    }

    void deleteMessage(long id) {
        call("messages.delete", args("id", id), m -> reloadChat());
    }

    void deleteSwipe(long id, int swipeId) {
        long in = chatId;
        call("messages.delete_swipe", args("id", id, "swipe_id", swipeId), m -> changed(in, m));
    }

    /** Hidden messages stay in the chat but are left out of the prompt. */
    void hideMessage(long id, boolean hidden) {
        long in = chatId;
        call("messages.hide", args("id", id, "hidden", hidden), m -> changed(in, m));
    }

    /**
     * Puts a message the core changed and sent back in place of the loaded one, so only its row is
     * built again instead of the whole chat; {@code in}: the chat it was changed in.
     */
    private void changed(long in, String json) {
        if (in != chatId) return;
        Model.Message m;
        try {
            m = Model.Message.of(new JSONObject(json));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        for (int i = 0; i < chat.size(); i++) {
            if (chat.get(i).id() != m.id()) continue;
            List<Model.Message> out = new ArrayList<>(chat);
            out.set(i, m);
            chat = out;
            onMessage.accept(i);
            return;
        }
        reloadChat();
    }

    /** Opens a new chat holding a copy of this one up to the message. */
    void branchChat(long messageId) {
        call("chats.branch", args("id", messageId), id -> openChat(Long.parseLong(id)));
    }


    // --- Generation ---

    /** A reply on its way to a chat, until its end is seen. */
    private static final class Reply {
        final long chatId;
        /** "new", "swipe" or "continue". */
        final String mode;
        /** The reply being swiped or continued as it was; null for a new one. */
        final Model.Message base;
        final String name;
        /** {@link #chatEdits} when it started: any since, and the finished reply reloads the chat. */
        final int editsAtStart;
        /** The id it's saved under; 0 until a new one first is. */
        long id;
        /** The user stopped it: what arrived shows at once, no easing in. */
        boolean stopping;
        /** As last polled while on screen; null out of sight, and started over on coming back. */
        Live live;
        /** The next poll shows at once all that came while out of sight. */
        boolean catchUp;
        /** The core's byte lengths of the text and reasoning, as last polled. */
        long textEnd, reasoningEnd;
        /** Its next poll, while it waits to run. */
        Runnable next;

        Reply(long chatId, String mode, Model.Message base, String name, int editsAtStart) {
            this.chatId = chatId;
            this.mode = mode;
            this.base = base;
            this.name = name;
            this.editsAtStart = editsAtStart;
        }

        boolean continuing() {
            return base != null && mode.equals("continue");
        }

        /** The reasoning of the reply being continued, which the new reasoning goes after. */
        String continued() {
            return continuing() ? base.thoughts() : "";
        }

        /** The text of the reply being continued, which the new text goes after. */
        String continuedText() {
            return continuing() ? base.text() : "";
        }

        long savedId() {
            return base != null ? base.id() : id;
        }
    }

    /** Asks for a reply in the open chat. */
    private void generate(String mode) {
        if (character == null || writingHere()) return;
        Model.Message base = mode.equals("new") || chat.isEmpty() ? null : chat.get(chat.size() - 1);
        start(new Reply(chatId, mode, base, character.name(), chatEdits));
    }

    private void start(Reply r) {
        if (core == null || replies.containsKey(r.chatId)) return;
        replies.put(r.chatId, r);
        if (isOpen(r)) onTail.run();
        onReplies.run();
        flushSettings();
        call("generate.start", args("chat_id", r.chatId, "mode", r.mode), ok -> poll(r), () -> {
            ended(r);
            if (isOpen(r)) onTail.run();
            onIdle.run();
        });
    }

    /** The open chat's reply on its way, or null. */
    private Reply here() {
        return character == null ? null : replies.get(chatId);
    }

    private boolean isOpen(Reply r) {
        return character != null && chatId == r.chatId;
    }

    /** The reply is on screen: it's polled at pace and rendered. */
    private boolean shows(Reply r) {
        return !background && isOpen(r);
    }

    /** A reply's news, naming its chat when it isn't the open one. */
    private String about(Reply r, String message) {
        return isOpen(r) ? message : "In the chat with " + r.name + ": " + message;
    }

    /** A reply is on its way to the open chat. */
    boolean writingHere() {
        return here() != null;
    }

    /** A reply is on its way to any chat. */
    boolean replying() {
        return !replies.isEmpty();
    }

    boolean replyingIn(long chatId) {
        return replies.containsKey(chatId);
    }

    /** Stops the open chat's reply. */
    void stop() {
        Reply r = here();
        if (r == null || r.stopping) return;
        r.stopping = true;
        call("generate.stop", args("chat_id", r.chatId), null);
    }

    /** Just stopped: the send button isn't taken as a new request yet. */
    boolean coolingDown() {
        return SystemClock.uptimeMillis() - stoppedAt < STOP_COOLDOWN_MS;
    }

    private void ended(Reply r) {
        replies.remove(r.chatId);
        if (r.stopping) stoppedAt = SystemClock.uptimeMillis();
        onReplies.run();
    }

    /** The reply's state on screen, started over when it was out of sight. */
    private Live liveOf(Reply r) {
        if (r.live == null) {
            r.live = new Live("", "", 0, "", "", 0, Thoughts.tidy(r.continued()), "",
                    render.render(r.continuedText(), false, List.of()), null, false, 0);
            r.catchUp = r.textEnd > 0 || r.reasoningEnd > 0;
        }
        return r.live;
    }

    /**
     * Each reply polls on its own. The one on screen polls back to back, each from {@link #POLL_MS}
     * after the last one started, so it's never more than one poll behind: the polling thread joins
     * the new pieces and formats and measures what changed, the UI thread only puts it on screen.
     * The others never wait in the core, which would hold up the one on screen, and only look for
     * their end.
     */
    private void poll(Reply r) {
        r.next = null;
        if (closed) return;
        long started = SystemClock.uptimeMillis();
        boolean shown = shows(r);
        if (!shown) r.live = null;
        Live last = shown ? liveOf(r) : null;
        boolean all = r.catchUp;
        Render rd = render;
        boolean thoughtsOpen = liveThoughtsOpen;
        String text = r.continuedText(), thoughts = r.continued();
        // Text still to reveal keeps the polls coming at pace instead of waiting for news.
        long wait = shown && last.caughtUp() ? POLL_WAIT_MS : 0;
        String seen = args("chat_id", r.chatId, "text", shown ? last.textEnd() : r.textEnd,
                "reasoning", shown ? last.reasoningEnd() : r.reasoningEnd, "wait_ms", wait).toString();
        Async.stream(() -> {
            JSONObject state = new JSONObject(core.call("generate.poll", seen));
            Live next = last == null ? null : last.next(state, rd, text, thoughts, thoughtsOpen, all);
            if (state.optBoolean("running")) return new Polled(state, next, null);
            JSONObject saved = state.optJSONObject("message");
            Model.Message reply = saved == null ? null : Model.Message.of(saved);
            // Ready before the UI thread swaps it in for the streamed copy.
            if (reply != null && next != null) rd.prepare(reply, next);
            return new Polled(state, next, reply);
        }, p -> {
            JSONObject state = p.state();
            // Sent once, by whichever poll comes first after it's raised.
            if (!state.isNull("warning")) onWarning.accept(about(r, state.optString("warning")));
            r.textEnd = state.optLong("text_end");
            r.reasoningEnd = state.optLong("reasoning_end");
            Live next = p.live();
            if (next != null) {
                r.live = next;
                r.catchUp = false;
            }
            // As things are now: a chat opened during an out-of-sight poll catches up at once.
            long nextAt = started + (shows(r) ? POLL_MS : BACKGROUND_POLL_MS);
            if (state.optBoolean("running")) {
                r.id = state.optLong("id");
                if (next != null) onStream.run();
                r.next = () -> poll(r);
                main.postAtTime(r.next, nextAt);
            } else if (p.reply() != null && next != null && shows(r) && !r.stopping && !next.caughtUp()) {
                onStream.run();
                main.postAtTime(() -> reveal(r, p), nextAt);
            } else {
                finish(r, p);
            }
        }, e -> {
            ended(r);
            if (isOpen(r)) {
                onTail.run();
                // What arrived was saved as it came.
                reloadChat();
            }
            onIdle.run();
            onError.accept(about(r, e.getMessage()));
        });
    }

    /** The open chat's reply, polled out of sight at a slower pace, is polled now. */
    private void hurry() {
        Reply r = here();
        if (r == null || r.next == null) return;
        main.removeCallbacks(r.next);
        main.post(r.next);
    }

    /** Whether no screen shows the chat; on coming back, its reply catches up at once. */
    void setBackground(boolean away) {
        background = away;
        if (!away) hurry();
    }

    /** The reply is done in the core: shows the rest of it at the same pace, then puts it in place. */
    private void reveal(Reply r, Polled done) {
        if (closed) return;
        Live last = r.live;
        if (r.stopping || last == null || !shows(r)) {
            finish(r, done);
            return;
        }
        long started = SystemClock.uptimeMillis();
        Render rd = render;
        String text = r.continuedText(), thoughts = r.continued();
        boolean thoughtsOpen = liveThoughtsOpen;
        Async.stream(() -> last.revealed(rd, text, thoughts, thoughtsOpen), next -> {
            r.live = next;
            onStream.run();
            if (next.caughtUp() || !shows(r) || r.stopping) finish(r, done);
            else main.postAtTime(() -> reveal(r, done), started + POLL_MS);
        }, e -> finish(r, done));
    }

    private void finish(Reply r, Polled p) {
        JSONObject state = p.state();
        ended(r);
        if (!state.isNull("error")) onError.accept(about(r, state.optString("error")));
        if (isOpen(r) && !placed(r, p.reply())) reloadChat();
        onIdle.run();
    }

    /** {@code live}: null for a reply out of sight. */
    private record Polled(JSONObject state, Live live, Model.Message reply) {}

    /** Turns text into what the screen shows; {@code thoughts}: tidied reasoning, not the reply. */
    interface Render {
        Render PLAIN = (text, thoughts, before) -> Pieces.render(text, true, before, s -> s);

        /** Text still arriving; pieces in {@code before} that it still has are kept. */
        List<Pieces.Piece> render(String text, boolean thoughts, List<Pieces.Piece> before);

        /** Renders a finished reply ahead of showing it, off the UI thread, from its last streamed state. */
        default void prepare(Model.Message reply, Live last) {}
    }

    /**
     * The reply being written, as last polled: the text and reasoning revealed so far out of all
     * received, with the core's byte lengths of them (a poll brings only what follows), the revealed
     * reasoning tidied and the title of its section being written, and the revealed reply and
     * reasoning as rendered for the screen (the reasoning only while it's open, else null).
     */
    record Live(String text, String received, long textEnd, String reasoning, String reasoningReceived,
            long reasoningEnd, String tidy, String heading, List<Pieces.Piece> shownText,
            List<Pieces.Piece> shownThoughts, boolean thinking, long thoughtMs) {
        static final Live NONE = new Live("", "", 0, "", "", 0, "", "", List.of(), List.of(), false, 0);
        /**
         * Each poll reveals this share of the text not yet shown: bursts from the provider ease in
         * over a few polls instead of landing at once.
         */
        private static final int REVEAL_SHARE = 4;

        /**
         * With a poll's answer; only what changed is rendered again. {@code before*}: a continued
         * reply's. {@code all}: shows all that came at once, no easing in.
         */
        Live next(JSONObject state, Render r, String beforeText, String beforeThoughts, boolean thoughtsOpen,
                boolean all) {
            String got = joined(received, state, "text"), reGot = joined(reasoningReceived, state, "reasoning");
            int textFrom = state.optLong("text_at") == 0 ? 0 : text.length();
            int reasoningFrom = state.optLong("reasoning_at") == 0 ? 0 : reasoning.length();
            return step(got, textFrom, reGot, reasoningFrom, state.optLong("text_end"), state.optLong("reasoning_end"),
                    state.optBoolean("thinking"), state.optLong("thought_ms"), r, beforeText, beforeThoughts,
                    thoughtsOpen, all ? 1 : REVEAL_SHARE);
        }

        /** More of what's already received, with no poll. */
        Live revealed(Render r, String beforeText, String beforeThoughts, boolean thoughtsOpen) {
            return step(received, text.length(), reasoningReceived, reasoning.length(), textEnd, reasoningEnd,
                    thinking, thoughtMs, r, beforeText, beforeThoughts, thoughtsOpen, REVEAL_SHARE);
        }

        /**
         * Reveals {@code 1/share} of what's not shown yet. The reply waits for its reasoning to be all
         * shown, so the two never ease in at once.
         */
        private Live step(String got, int textFrom, String reGot, int reasoningFrom, long textEnd, long reasoningEnd,
                boolean thinking, long thoughtMs, Render r, String beforeText, String beforeThoughts,
                boolean thoughtsOpen, int share) {
            String re = reGot.substring(0, revealEnd(reGot, reasoningFrom, share));
            String t = got.substring(0, re.length() < reGot.length() ? textFrom : revealEnd(got, textFrom, share));
            List<Pieces.Piece> shown = t.equals(text) ? shownText : r.render(beforeText + t, false, shownText);
            String tidied = tidy, head = heading;
            boolean newThoughts = !re.equals(reasoning);
            if (newThoughts) {
                tidied = Thoughts.tidy(beforeThoughts + re);
                head = Thoughts.heading(tidied);
            }
            // Closed, the reasoning isn't rendered, and what was is out of date.
            List<Pieces.Piece> thoughts = newThoughts && !thoughtsOpen ? null : shownThoughts;
            if (thoughtsOpen && !tidied.isEmpty() && (newThoughts || thoughts == null)) {
                thoughts = r.render(tidied, true, thoughts == null ? List.of() : thoughts);
            }
            return new Live(t, got, textEnd, re, reGot, reasoningEnd, tidied, head, shown, thoughts, thinking,
                    thoughtMs);
        }

        boolean caughtUp() {
            return text.length() == received.length() && reasoning.length() == reasoningReceived.length();
        }

        private static int revealEnd(String s, int from, int share) {
            if (from >= s.length()) return s.length();
            int end = Math.min(s.length(), from + Math.max(1, (s.length() - from + share - 1) / share));
            return end < s.length() && Character.isHighSurrogate(s.charAt(end - 1)) ? end + 1 : end;
        }
    }

    /**
     * Puts the finished reply in the open chat in place of its streamed copy, without loading the
     * chat again; false when the chat may have changed meanwhile.
     */
    private boolean placed(Reply r, Model.Message reply) {
        if (reply == null || chatEdits != r.editsAtStart || !isOpen(r)) return false;
        List<Model.Message> out = new ArrayList<>(chat);
        if (!out.isEmpty() && out.get(out.size() - 1).id() == reply.id()) out.remove(out.size() - 1);
        out.add(reply);
        chat = out;
        onTail.run();
        return true;
    }

    /** {@code before} with the poll's new piece of {@code key}, or the piece alone when it starts over. */
    private static String joined(String before, JSONObject state, String key) {
        String piece = state.optString(key);
        return state.optLong(key + "_at") == 0 ? piece : before + piece;
    }

    /**
     * The open chat as shown: while a reply is written to it, the reply is part of it. The core saves
     * it as it streams, so a reload meanwhile brings back a copy, which the live one replaces.
     */
    List<Model.Message> visible() {
        Reply r = here();
        if (r == null) return chat;
        List<Model.Message> out = new ArrayList<>(chat);
        long saved = r.savedId();
        if (!out.isEmpty() && saved != 0 && out.get(out.size() - 1).id() == saved) out.remove(out.size() - 1);
        out.add(liveMessage(r));
        return out;
    }

    /** The reply being written to the open chat, as {@link #visible} ends with it. */
    Model.Message liveMessage() {
        return liveMessage(here());
    }

    private Model.Message liveMessage(Reply r) {
        Live live = liveOf(r);
        String text = r.continuedText() + live.text();
        String thoughts = r.continued() + live.reasoning();
        long thoughtMs = (r.continuing() ? r.base.thoughtTime() : 0) + live.thoughtMs();
        // A new reply keeps id 0 while it's written, so its open reasoning stays open.
        return new Model.Message(r.base != null ? r.base.id() : 0, r.name, false, false,
                List.of(text), 0, List.of(thoughts), List.of(thoughtMs));
    }

    /** The reply being written to the open chat, as last polled. */
    Live live() {
        Reply r = here();
        return r == null ? Live.NONE : liveOf(r);
    }

    /** The id the open chat's reply being written is saved under (0 until it first is). */
    long liveId() {
        Reply r = here();
        return r == null ? 0 : r.savedId();
    }

    /** Tokens the prompts take in the open chat before any of its messages: card, persona, lore, prompts. */
    void promptTokens(Consumer<Long> done) {
        flushSettings();
        run(() -> Long.parseLong(core.call("prompt.tokens", args("chat_id", chatId).toString())), done);
    }

    /**
     * Tokens by prompt ({@code ids}, plus "chatHistory") and in total for the open chat's next
     * request: {@code {prompts: {id: n}, total}}, or {@code {error}} when it couldn't be built.
     */
    void promptBreakdown(List<String> ids, Consumer<JSONObject> done) {
        flushSettings();
        long chat = chatId;
        run(() -> {
            try {
                return new JSONObject(core.call("prompt.breakdown", args("chat_id", chat, "ids", new JSONArray(ids))
                        .toString()));
            } catch (Exception e) {
                return args("error", e.getMessage());
            }
        }, done);
    }

    /** Estimated token counts of {@code texts}, worked out on the device by the core. */
    void countTokens(List<String> texts, Consumer<List<Integer>> done) {
        run(() -> {
            JSONArray counts = new JSONArray(core.call("tokens.count", args("texts", new JSONArray(texts)).toString()));
            List<Integer> out = new ArrayList<>();
            for (int i = 0; i < counts.length(); i++) out.add(counts.getInt(i));
            return out;
        }, done);
    }

    // --- Debug log ---

    /** The core's in-memory debug log: {@code {on, dropped, entries: [{n, ms, kind, text}]}}. */
    void debugLog(Consumer<JSONObject> done) {
        run(() -> new JSONObject(core.call("log.get", "")), done);
    }

    void clearDebugLog(Runnable done) {
        call("log.clear", null, r -> done.run());
    }

    // --- Personas ---

    void loadPersonas() {
        loadPersonas(null);
    }

    void loadPersonas(Runnable done) {
        run(() -> Model.list(core.call("personas.list", ""), Model.Persona::of), list -> {
            personas = list;
            // There's always a persona to speak as.
            if (list.isEmpty()) {
                savePersona(Model.Persona.of(0, "User", ""), true);
                return;
            }
            if (persona() == null) settings.put("persona.current", list.get(0).id());
            onPersonas.run();
            if (done != null) done.run();
        });
    }

    /** The selected persona, or null. */
    Model.Persona persona() {
        return persona((long) settings.number("persona.current", 0));
    }

    Model.Persona persona(long id) {
        for (Model.Persona p : personas) if (p.id() == id) return p;
        return null;
    }

    String userName() {
        Model.Persona p = persona();
        return p == null || p.name().isEmpty() ? "User" : p.name();
    }

    void savePersona(Model.Persona p, boolean select) {
        call("personas.save", p.json(), id -> {
            if (select) selectPersona(Long.parseLong(id));
            loadPersonas();
        });
    }

    /** Saves a persona's edits without reloading the list (the editor keeps its state). */
    void updatePersona(Model.Persona p) {
        for (int i = 0; i < personas.size(); i++) if (personas.get(i).id() == p.id()) personas.set(i, p);
        call("personas.save", p.json(), null);
    }

    void deletePersona(long id) {
        call("personas.delete", args("id", id), r -> {
            if (settings.number("persona.default", 0) == id) settings.remove("persona.default");
            if (chatPersona == id) chatPersona = 0;
            loadPersonas();
        });
    }

    /** Makes {@code id} the current persona; with "Auto-lock" on, also locks it to the open chat. */
    void selectPersona(long id) {
        settings.put("persona.current", id);
        if (chatId != 0 && settings.flag("persona.auto_lock", false)) lockPersonaToChat(id);
        onPersonas.run();
    }

    /**
     * Locks a persona to a character (or unlocks it). Without "multiple connections", a character
     * keeps one persona: the others let go of it.
     */
    void connectPersona(long personaId, long character, boolean lock) {
        for (Model.Persona p : new ArrayList<>(personas)) {
            boolean target = p.id() == personaId;
            boolean has = p.characters().contains(character);
            boolean want = target ? lock : has && (!lock || settings.flag("persona.allow_multi", false));
            if (want == has) continue;
            List<Long> next = new ArrayList<>(p.characters());
            next.remove(character);
            if (want) next.add(character);
            updatePersona(p.with("characters", new JSONArray(next)));
        }
        onPersonas.run();
    }

    /** Renames a tag on every character ({@code to} null: takes it off them). */
    void retag(String from, String to, Runnable done) {
        call("characters.retag", args("from", from, "to", to == null ? JSONObject.NULL : to), r -> {
            loadCharacters();
            done.run();
        });
    }

    /** Every tag on any character, for "Search / Create tags". */
    void tags(Consumer<List<String>> done) {
        run(() -> Model.strings(new JSONArray(core.call("characters.tags", ""))), done);
    }

    /** Locks {@code personaId} to the open chat (0 unlocks). */
    void lockPersonaToChat(long personaId) {
        if (chatId == 0) return;
        chatPersona = personaId;
        call("chats.lock_persona", args("chat_id", chatId, "persona_id", personaId), r -> onPersonas.run());
    }

    /** Names every user message in the open chat after the current persona. */
    void syncUserNames() {
        if (chatId == 0) return;
        call("messages.rename_user", args("id", chatId), n -> {
            onInfo.accept(n + " message(s) now sent as " + userName() + ".");
            reloadChat();
        });
    }

    /** Selects a chat's locked persona, else the character's, else the default. */
    private void selectPersonaForChat(long chat, JSONObject found) {
        if (chat != chatId) return;
        String source = found.optString("source");
        List<Long> ids = new ArrayList<>();
        JSONArray a = found.optJSONArray("personas");
        for (int i = 0; a != null && i < a.length(); i++) ids.add(a.optLong(i));
        chatPersona = source.equals("chat") && !ids.isEmpty() ? ids.get(0) : 0;
        if (ids.isEmpty()) {
            onPersonas.run();
            return;
        }
        if (ids.size() > 1 && settings.flag("persona.allow_multi", false)) {
            List<Model.Persona> options = new ArrayList<>();
            for (long id : ids) if (persona(id) != null) options.add(persona(id));
            onChoosePersona.accept(options, this::switchTo);
        } else {
            switchTo(ids.get(0));
        }
    }

    private void switchTo(long id) {
        boolean changed = settings.number("persona.current", 0) != id;
        settings.put("persona.current", id);
        if (changed && settings.flag("persona.show_notifications", true)) {
            onInfo.accept("You're now chatting as " + userName() + ".");
        }
        onPersonas.run();
    }

    // --- Lorebooks ---

    void loadLorebooks() {
        loadLorebooks(null);
    }

    void loadLorebooks(Runnable done) {
        run(() -> Model.list(core.call("lorebooks.list", ""), Model.Lorebook::of), list -> {
            lorebooks = list;
            onLorebooks.run();
            if (done != null) done.run();
        });
    }

    void saveLorebook(long id, String name, Consumer<Long> done) {
        call("lorebooks.save", args("id", id, "name", name), saved -> {
            loadLorebooks();
            if (done != null) done.accept(Long.parseLong(saved));
        });
    }

    void duplicateLorebook(long id, String name, Consumer<Long> done) {
        call("lorebooks.duplicate", args("id", id, "name", name), copy -> {
            loadLorebooks();
            done.accept(Long.parseLong(copy));
        });
    }

    void deleteLorebook(long id) {
        call("lorebooks.delete", args("id", id), r -> loadLorebooks());
    }

    void entries(long bookId, Consumer<List<JSONObject>> done) {
        run(() -> Model.list(core.call("lore.entries", args("id", bookId).toString()), o -> o), done);
    }

    void saveEntry(JSONObject entry, Consumer<Long> done) {
        call("lore.save", entry, id -> {
            if (done != null) done.accept(Long.parseLong(id));
        });
    }

    void deleteEntry(long id, Runnable done) {
        call("lore.delete", args("id", id), r -> done.run());
    }

    /** Lorebooks active in every chat ("world_info.active"). */
    List<Long> activeBooks() {
        List<Long> out = new ArrayList<>();
        JSONArray a = settings.array("world_info.active");
        for (int i = 0; i < a.length(); i++) out.add(a.optLong(i));
        return out;
    }

    void setBookActive(long id, boolean active) {
        JSONArray next = new JSONArray();
        for (long b : activeBooks()) if (b != id) next.put(b);
        if (active) next.put(id);
        settings.put("world_info.active", next);
    }

    // --- API connections ---

    /**
     * Connection profiles: {@code [{id, name, url, model, saved_models, include_body, exclude_body,
     * include_headers, keys: [{id, label}], key}]}. Each key's value lives in the core as the secret "api.key.<id>". AI
     * Response Configuration presets don't touch them, so either can change without the other.
     */
    static final String PROFILES = "api.profiles";
    private static final String PROFILE = "api.profile";
    /** A profile's models kept to switch between with a tap. */
    static final String SAVED_MODELS = "saved_models";

    JSONArray profiles() {
        return settings.array(PROFILES);
    }

    /** The selected profile, else the first; null only before one exists. */
    JSONObject profile() {
        JSONArray all = profiles();
        String id = settings.string(PROFILE, "");
        for (int i = 0; i < all.length(); i++) {
            if (all.optJSONObject(i).optString("id").equals(id)) return all.optJSONObject(i);
        }
        return all.optJSONObject(0);
    }

    boolean hasApi() {
        JSONObject p = profile();
        return p != null && !p.optString("url").isBlank();
    }

    /** Saves changes made to the profiles in place. */
    void saveProfiles() {
        settings.put(PROFILES, profiles());
    }

    /** Adds a profile (a copy of {@code from}'s server, without its keys, when given) and selects it. */
    void addProfile(String name, JSONObject from) {
        JSONObject p = new JSONObject();
        try {
            if (from != null) {
                for (String k : new String[] {"url", "model", SAVED_MODELS, "include_body", "exclude_body", "include_headers"}) {
                    p.put(k, from.opt(k));
                }
            }
            p.put("id", newId()).put("name", name).put("keys", new JSONArray()).put("key", "");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        JSONArray all = profiles();
        all.put(p);
        settings.put(PROFILES, all);
        selectProfile(p.optString("id"));
    }

    void addProfile(String name) {
        addProfile(name, null);
    }

    /** Switches to another profile and checks its server, as connecting by hand would. */
    void selectProfile(String id) {
        settings.put(PROFILE, id);
        disconnect();
        onConnection.run();
        if (hasApi()) connect();
    }

    static List<String> savedModels(JSONObject profile) {
        return Model.strings(profile.optJSONArray(SAVED_MODELS));
    }

    /** Sets a profile's model, switching to the profile when it isn't the selected one. */
    void useModel(JSONObject profile, String model) {
        try {
            profile.put("model", model);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        saveProfiles();
        if (profile == profile()) {
            onConnection.run();
        } else {
            selectProfile(profile.optString("id"));
        }
    }

    /** Deletes a profile and its keys; the last one gives way to an empty one. */
    void deleteProfile(String id) {
        JSONArray all = profiles();
        JSONArray kept = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject p = all.optJSONObject(i);
            if (!p.optString("id").equals(id)) {
                kept.put(p);
                continue;
            }
            JSONArray keys = p.optJSONArray("keys");
            for (int k = 0; keys != null && k < keys.length(); k++) {
                setSecret(keySecret(keys.optJSONObject(k).optString("id")), "", null);
            }
        }
        settings.put(PROFILES, kept);
        if (kept.length() == 0) {
            addProfile("Main");
        } else {
            selectProfile(kept.optJSONObject(0).optString("id"));
        }
    }

    static String keySecret(String keyId) {
        return "api.key." + keyId;
    }

    /**
     * A short random id for a profile or a key (the core accepts 1 to 32 letters and digits). 32
     * symbols, so each byte's low 5 bits pick one without bias.
     */
    static String newId() {
        String digits = "0123456789abcdefghijklmnopqrstuv";
        StringBuilder id = new StringBuilder();
        for (byte b : Core.random(12)) id.append(digits.charAt(b & 31));
        return id.toString();
    }

    // --- API ---

    /** Stores an API key in the core; it never comes back to the app. */
    void setSecret(String key, String value, Runnable done) {
        call("secrets.set", args("key", key, "value", value), r -> {
            if (done != null) done.run();
        });
    }

    void hasSecret(String key, Consumer<Boolean> done) {
        call("secrets.has", args("key", key), r -> done.accept(Boolean.parseBoolean(r)));
    }

    /** How the core reads a proxy address: {@code kind}, {@code url} and {@code guessed}, or {@code error}. */
    void describeProxy(String address, Consumer<JSONObject> done) {
        run(() -> new JSONObject(core.call("proxy.describe", args("address", address).toString())), done);
    }

    /** Checks the server (listing its models); again to re-check. Ignored while a check is running. */
    void connect() {
        if (connecting || core == null) return;
        connecting = true;
        int attempt = ++connection;
        onConnection.run();
        flushSettings();
        Async.network(() -> Model.strings(new JSONArray(core.call("api.models", ""))), list -> {
            if (closed || attempt != connection) return;
            connecting = false;
            models = list;
            connected = true;
            onConnection.run();
        }, e -> {
            if (closed || attempt != connection) return;
            connecting = false;
            connected = false;
            onConnection.run();
            onError.accept(e.getMessage());
        });
    }

    /** Forgets the connection (the server changed); a check still running is ignored. */
    void disconnect() {
        if (!connected && !connecting) return;
        connection++;
        connecting = false;
        connected = false;
        models = new ArrayList<>();
        onConnection.run();
    }
}
