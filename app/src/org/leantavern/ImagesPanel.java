package org.leantavern;

import android.content.Context;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The top bar's image drawer: generate images through one of the
 * connections, and the gallery of what was made.
 */
final class ImagesPanel implements Shell.Panel {
    private static final List<String> SIZES =
            List.of("", "1024x1024", "1024x1536", "1536x1024", "512x512", "768x1024", "1024x768");
    private static final List<String> SIZE_LABELS = List.of("Default", "1024×1024", "1024×1536 (portrait)",
            "1536×1024 (landscape)", "512×512", "768×1024 (portrait)", "1024×768 (landscape)");
    private static final List<String> QUALITIES = List.of("", "low", "medium", "high", "standard", "hd");
    private static final List<String> QUALITY_LABELS =
            List.of("Default", "Low", "Medium", "High", "Standard", "HD");
    private static final List<String> COUNTS = List.of("1", "2", "3", "4");
    /** What "From chat" can describe: the core's subject and its button. */
    private static final String[][] SUBJECTS = {
        {"character", "Character"}, {"persona", "You"}, {"last", "Last message"}, {"scene", "Scene"}
    };
    private static final int COLUMNS = 3;
    private static final long LARGE_GALLERY = 1L << 30;

    private final Shell shell;
    private final App app;
    private final Context c;
    private final LinearLayout view;
    private final TextView generateTab, galleryTab;
    private final FrameLayout body;
    private final View generate;
    private final View gallery;

    private EditText prompt;
    private Select profile;
    private List<String> profileIds = new ArrayList<>();
    private LinearLayout fromChat;
    private LinearLayout action;
    private LinearLayout results;
    private TextView elapsed;
    private final Runnable tick = this::tick;
    private final Runnable searchLater = this::reload;

    private final List<Model.Image> images = new ArrayList<>();
    private final Set<Long> selected = new LinkedHashSet<>();
    private ScrollView galleryScroll;
    private LinearLayout grid;
    private TextView usage;
    private TextView favFilter;
    private LinearLayout selectionBar;
    private TextView selectionLabel;
    private String query = "";
    private boolean favOnly;
    private boolean more;
    private boolean paging;
    /** Counts gallery reloads, so a slow page from an earlier search is dropped. */
    private int listing;

    ImagesPanel(Shell shell) {
        this.shell = shell;
        this.app = shell.app;
        this.c = shell.c;
        view = Ui.column(c);
        view.addView(Ui.h3(c, "Image Generation"), Ui.fill());
        LinearLayout tabs = Ui.row(c);
        generateTab = Ui.menuButton(c, Icon.PANORAMA, "Create", () -> tab(true));
        galleryTab = Ui.menuButton(c, Icon.IMAGES, "Gallery", () -> tab(false));
        tabs.addView(generateTab, Ui.buttonMargins(c));
        tabs.addView(galleryTab, Ui.buttonMargins(c));
        view.addView(tabs, Ui.fill());
        body = new FrameLayout(c);
        view.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        generate = generateForm();
        gallery = galleryView();
        tab(true);
        // The shell calls shown() only when a panel opens again.
        shown();
    }

    @Override
    public View view() {
        return view;
    }

    @Override
    public void shown() {
        app.images.onChange = this::changed;
        fillProfiles();
        fromChat.setVisibility(app.chatId != 0 ? View.VISIBLE : View.GONE);
        changed();
    }

    @Override
    public boolean fullHeight() {
        return true;
    }

    private void tab(boolean generating) {
        generateTab.setBackground(Ui.box(c, generating ? Fluff.GREY30 : Fluff.BLUR_TINT, 5));
        galleryTab.setBackground(Ui.box(c, generating ? Fluff.BLUR_TINT : Fluff.GREY30, 5));
        body.removeAllViews();
        body.addView(generating ? generate : gallery, new FrameLayout.LayoutParams(-1, -1));
        if (!generating) reload();
    }

    // --- Generate ---

    private View generateForm() {
        Form f = new Form(c, app.settings);
        LinearLayout connection = Ui.row(c);
        connection.addView(Ui.body(c, "Connection"), Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
        profile = new Select(c, List.of(), 0);
        profile.setListener(i -> app.settings.put("images.profile", profileIds.get(i)));
        connection.addView(profile, Ui.weight(1));
        f.add(connection, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
        fillProfiles();

        LinearLayout model = Ui.row(c);
        EditText modelName = f.bind(Ui.textPole(c, "Model (e.g. gpt-image-1, dall-e-3)", 1), "images.model");
        model.addView(modelName, Ui.weight(1));
        model.addView(Ui.toolButton(c, Icon.LIST_UL, "Pick a model", () -> pickModel(modelName)),
                Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        f.add(model, Ui.poleMargins(c));

        prompt = f.textarea("images.prompt", "Describe the image", 4);
        fromChat = Ui.row(c);
        Flow subjects = new Flow(c);
        for (String[] subject : SUBJECTS) {
            subjects.addView(Ui.menuButton(c, (char) 0, subject[1], () -> describe(subject[0])), Ui.buttonMargins(c));
        }
        subjects.addView(Ui.toolButton(c, Icon.PENCIL, "Edit instructions", this::editInstructions),
                Ui.buttonMargins(c));
        LinearLayout chatRow = Ui.column(c);
        chatRow.addView(Ui.small(c, "Write the prompt from the chat:"), Ui.fill());
        chatRow.addView(subjects, Ui.fill());
        fromChat.addView(chatRow, Ui.weight(1));
        f.add(fromChat);

        Select size = f.choice("images.size", SIZES, "");
        size.setBrief(SIZE_LABELS);
        Select quality = f.choice("images.quality", QUALITIES, "");
        quality.setBrief(QUALITY_LABELS);
        Select count = f.choice("images.count", COUNTS, "1");
        f.cells(new String[] {"Size", "Quality", "Count"}, size, quality, count);
        Form extra = f.drawer("Extra parameters", false, false, d -> {});
        extra.note("One key: value per line, added to the request, e.g. style: vivid or a size the list "
                + "doesn't have (size: 832x1216). Images always come in the reply: links aren't taken.");
        extra.textarea("images.extra", "key: value", 3);

        action = Ui.column(c);
        f.add(action, Ui.margins(c, Ui.fill(), 0, 8, 0, 4));
        results = Ui.row(c);
        f.add(results, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
        return f.scroll();
    }

    private void fillProfiles() {
        if (profile == null) return;
        JSONArray all = app.profiles();
        List<String> names = new ArrayList<>(List.of("Same as chat"));
        profileIds = new ArrayList<>(List.of(""));
        for (int i = 0; i < all.length(); i++) {
            JSONObject p = all.optJSONObject(i);
            names.add(p.optString("name"));
            profileIds.add(p.optString("id"));
        }
        profile.setOptions(names, Math.max(0, profileIds.indexOf(app.settings.string("images.profile", ""))));
    }

    private void pickModel(EditText field) {
        app.images.models(profileIds.get(Math.max(0, profile.selected())), models -> {
            if (models.isEmpty()) {
                shell.warning("The server lists no image models: type the model's name.");
                return;
            }
            LinearLayout list = Ui.column(c);
            for (String m : models) {
                list.addView(Ui.menuButton(c, (char) 0, m, () -> {
                    shell.root.dismiss();
                    field.setText(m);
                }), Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
            }
            shell.root.show(Popups.frame(shell, "Models", list), true);
        });
    }

    private void describe(String subject) {
        if (app.chatId == 0) {
            shell.error("Open a chat first.");
            return;
        }
        shell.info("Writing the prompt...");
        app.images.describe(subject, text -> {
            if (text.isEmpty()) {
                shell.warning("The model wrote nothing.");
            } else {
                prompt.setText(text);
            }
        });
    }

    private void editInstructions() {
        app.images.instructions(defaults -> {
            List<Popups.Item> items = new ArrayList<>();
            for (String[] subject : SUBJECTS) {
                String key = "images.instruct." + subject[0];
                items.add(new Popups.Item(Icon.PENCIL, subject[1], () -> Popups.text(shell,
                        "Instruction: " + subject[1], app.settings.string(key, defaults.optString(subject[0])), 8,
                        text -> {
                            // Left as the default, or emptied: the default stays in charge.
                            if (text.isBlank() || text.equals(defaults.optString(subject[0]))) {
                                app.settings.remove(key);
                            } else {
                                app.settings.put(key, text);
                            }
                        })));
            }
            Popups.menu(shell, fromChat, items);
        });
    }

    private void start() {
        String text = prompt.getText().toString().trim();
        if (text.isEmpty()) {
            shell.error("Write a prompt first.");
            return;
        }
        app.images.start(App.args("profile", app.settings.string("images.profile", ""),
                "model", app.settings.string("images.model", ""), "prompt", text,
                "size", app.settings.string("images.size", ""), "quality", app.settings.string("images.quality", ""),
                "n", Integer.parseInt(app.settings.string("images.count", "1")),
                "extra", app.settings.string("images.extra", "")));
    }

    /** A generation started or ended, or the gallery changed. */
    private void changed() {
        action.removeAllViews();
        action.removeCallbacks(tick);
        if (app.images.running) {
            LinearLayout card = Ui.row(c);
            card.setBackground(Ui.box(c, Fluff.BLACK30, 10));
            card.setPadding(Ui.dp(c, 10), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6));
            card.addView(Ui.icon(c, Icon.HOURGLASS, 16, Fluff.BODY), Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
            elapsed = Ui.body(c, "");
            card.addView(elapsed, Ui.weight(1));
            card.addView(Ui.menuButton(c, Icon.CIRCLE_STOP, "Cancel", app.images::stop));
            action.addView(card, Ui.fill());
            tick();
        } else {
            action.addView(Ui.menuButton(c, Icon.SPARKLES, "Generate", this::start), Ui.wrap());
        }
        showResults();
        if (gallery.getParent() != null) reload();
    }

    private void tick() {
        if (!app.images.running || elapsed == null) return;
        long s = (SystemClock.elapsedRealtime() - app.images.since) / 1000;
        elapsed.setText(String.format(Locale.ROOT, "Generating... %d:%02d", s / 60, s % 60));
        action.postDelayed(tick, 1000);
    }

    /** The last generation's images, as tiles that open the viewer. */
    private void showResults() {
        results.removeAllViews();
        List<Long> made = app.images.made;
        if (made.isEmpty()) return;
        app.images.list(0, "", false, latest -> {
            results.removeAllViews();
            for (int i = 0; i < latest.size(); i++) {
                if (!made.contains(latest.get(i).id())) continue;
                int index = i;
                View tile = tile(latest.get(i), () -> ImageViewer.open(shell, latest, index, () -> {
                    reload();
                    showResults();
                }, prompt::setText), null);
                results.addView(tile, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 96), -2), 0, 0, 6, 0));
            }
        });
    }

    // --- Gallery ---

    private View galleryView() {
        LinearLayout col = Ui.column(c);
        LinearLayout bar = Ui.row(c);
        EditText search = Ui.textPole(c, "Search prompts", 1);
        search.addTextChangedListener(Ui.onText(text -> {
            query = text.trim();
            search.removeCallbacks(searchLater);
            search.postDelayed(searchLater, 300);
        }));
        bar.addView(search, Ui.weight(1));
        favFilter = Ui.toolButton(c, Icon.STAR, "Favorites only", () -> {
            favOnly = !favOnly;
            favFilter.setTextColor(favOnly ? Fluff.GOLDEN : Fluff.BODY);
            reload();
        });
        bar.addView(favFilter, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        col.addView(bar, Ui.poleMargins(c));
        usage = Ui.small(c, "");
        usage.setTextColor(Fluff.EM);
        col.addView(usage, Ui.fill());

        selectionBar = Ui.row(c);
        selectionLabel = Ui.body(c, "");
        selectionBar.addView(selectionLabel, Ui.weight(1));
        TextView delete = Ui.menuButton(c, Icon.TRASH, "Delete", this::deleteSelected);
        delete.setBackground(Ui.box(c, Fluff.CRIMSON70, 5));
        selectionBar.addView(delete, Ui.buttonMargins(c));
        selectionBar.addView(Ui.menuButton(c, (char) 0, "Done", () -> {
            selected.clear();
            render();
        }), Ui.buttonMargins(c));
        selectionBar.setVisibility(View.GONE);
        col.addView(selectionBar, Ui.fill());

        grid = Ui.column(c);
        galleryScroll = new ScrollView(c);
        galleryScroll.setVerticalScrollBarEnabled(false);
        galleryScroll.addView(grid);
        galleryScroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
            // A screen ahead, so the next page and its thumbnails are in before they scroll into view.
            if (more && !paging && y + 2 * v.getHeight() >= grid.getHeight()) page();
        });
        col.addView(galleryScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return col;
    }

    private void reload() {
        listing++;
        images.clear();
        selected.clear();
        more = true;
        paging = false;
        page();
        app.images.usage(u -> {
            long count = u.optLong("count"), bytes = u.optLong("bytes");
            String text = count + (count == 1 ? " image · " : " images · ") + size(bytes);
            if (bytes > LARGE_GALLERY) text += ". That's a lot of space: deleting old images frees it.";
            usage.setText(text);
        });
    }

    private void page() {
        int list = listing;
        paging = true;
        long before = images.isEmpty() ? 0 : images.get(images.size() - 1).id();
        app.images.list(before, query, favOnly, found -> app.images.prefetchThumbs(found, () -> {
            if (list != listing) return;
            paging = false;
            more = !found.isEmpty();
            int from = images.size();
            images.addAll(found);
            render(from);
            // A first page shorter than the screen leaves nothing to scroll: the next one is fetched now.
            galleryScroll.post(() -> {
                if (list == listing && more && !paging && 2 * galleryScroll.getHeight() >= grid.getHeight()) page();
            });
        }));
    }

    private void render() {
        render(0);
    }

    /**
     * The tiles from {@code from} on (from the start of its row); the rows before stay, so a page
     * scrolled in adds its own tiles instead of building the whole gallery again.
     */
    private void render(int from) {
        selectionBar.setVisibility(selected.isEmpty() ? View.GONE : View.VISIBLE);
        selectionLabel.setText(selected.size() + " selected");
        int start = from - from % COLUMNS;
        int keep = start / COLUMNS;
        if (keep > grid.getChildCount()) keep = start = 0;
        grid.removeViews(keep, grid.getChildCount() - keep);
        if (images.isEmpty()) {
            TextView empty = Ui.text(c, query.isEmpty() && !favOnly
                    ? "No images yet. Make one on the Generate tab." : "No images match.", Fluff.FONT, Fluff.EM);
            empty.setGravity(Gravity.CENTER);
            grid.addView(empty, Ui.margins(c, Ui.fill(), 0, 24, 0, 0));
            return;
        }
        LinearLayout row = null;
        for (int i = start; i < images.size(); i++) {
            if (i % COLUMNS == 0) {
                row = Ui.row(c);
                grid.addView(row, Ui.fill());
            }
            Model.Image image = images.get(i);
            int index = i;
            Runnable open = () -> {
                if (selected.isEmpty()) {
                    ImageViewer.open(shell, images, index, () -> {
                        render();
                        showResults();
                    }, this::reuse);
                } else {
                    toggle(image.id());
                }
            };
            row.addView(tile(image, open, () -> toggle(image.id())), Ui.margins(c, Ui.weight(1), 2, 2, 2, 2));
        }
        for (int i = images.size() % COLUMNS; i > 0 && i < COLUMNS; i++) row.addView(new View(c), Ui.weight(1));
    }

    private void toggle(long id) {
        if (!selected.remove(id)) selected.add(id);
        render();
    }

    private void deleteSelected() {
        List<Long> ids = new ArrayList<>(selected);
        Popups.confirm(shell, "Delete " + ids.size() + (ids.size() == 1 ? " image?" : " images?"), "Delete",
                () -> app.images.delete(ids, () -> {
                    reload();
                    showResults();
                }));
    }

    /** From the viewer: the prompt goes back to the Generate tab. */
    private void reuse(String text) {
        prompt.setText(text);
        tab(true);
    }

    /** A square thumbnail; a star when it's a favorite, a check when it's selected. */
    private View tile(Model.Image image, Runnable open, Runnable select) {
        FrameLayout tile = new Square(c);
        tile.setBackground(Ui.box(c, Fluff.BLACK30, 6));
        ImageView picture = new ImageView(c);
        picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
        picture.setClipToOutline(true);
        picture.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        picture.setBackground(Ui.box(c, Fluff.BLACK30, 6));
        tile.addView(picture, new FrameLayout.LayoutParams(-1, -1));
        app.images.thumb(image.id(), picture::setImageBitmap);
        if (image.fav()) {
            TextView star = Ui.icon(c, Icon.STAR, 12, Fluff.GOLDEN);
            star.setShadowLayer(Ui.dp(c, 2), 0, 0, Fluff.SHADOW);
            tile.addView(star, Ui.margins(c, Ui.frame(-2, -2, Gravity.TOP | Gravity.END), 0, 5, 5, 0));
        }
        if (selected.contains(image.id())) {
            tile.setForeground(Ui.box(c, 0x5532A0DC, 6));
            TextView check = Ui.icon(c, Icon.SQUARE_CHECK, 18, Fluff.BODY);
            tile.addView(check, Ui.margins(c, Ui.frame(-2, -2, Gravity.TOP | Gravity.START), 5, 5, 0, 0));
        }
        Ui.clickable(tile, open);
        if (select != null) {
            tile.setOnLongClickListener(v -> {
                select.run();
                return true;
            });
        }
        return tile;
    }

    static String size(long bytes) {
        if (bytes < 1 << 20) return Math.max(1, bytes >> 10) + " KB";
        if (bytes < 1L << 30) return (bytes >> 20) + " MB";
        return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30));
    }

    /** As tall as it's wide. */
    private static final class Square extends FrameLayout {
        Square(Context c) {
            super(c);
        }

        @Override
        protected void onMeasure(int w, int h) {
            super.onMeasure(w, w);
        }
    }
}
