package org.leantavern.preview;

import com.android.ide.common.rendering.api.ActionBarCallback;
import com.android.ide.common.rendering.api.AdapterBinding;
import com.android.ide.common.rendering.api.AssetRepository;
import com.android.ide.common.rendering.api.HardwareConfig;
import com.android.ide.common.rendering.api.ILayoutLog;
import com.android.ide.common.rendering.api.ILayoutPullParser;
import com.android.ide.common.rendering.api.LayoutlibCallback;
import com.android.ide.common.rendering.api.RenderSession;
import com.android.ide.common.rendering.api.ResourceNamespace;
import com.android.ide.common.rendering.api.ResourceReference;
import com.android.ide.common.rendering.api.ResourceValue;
import com.android.ide.common.rendering.api.Result;
import com.android.ide.common.rendering.api.SessionParams;
import com.android.layoutlib.bridge.Bridge;
import com.android.org.kxml2.io.KXmlParser;
import com.android.resources.Density;
import com.android.resources.ResourceType;
import com.android.resources.ScreenOrientation;
import com.android.resources.ScreenRound;
import com.android.resources.ScreenSize;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

/**
 * Renders the app's screens to PNG with layoutlib, on the JVM, without an emulator.
 *
 *   Preview <layoutlib runtime dir> <app res dir> <assets dirs, ':'-separated> <out dir> <screen ...>
 *   Preview --list
 *
 * Run one screen per JVM: later sessions in the same process clip EditText hints.
 */
public final class Preview {
    private static final int WIDTH = 1080, HEIGHT = 2400, DPI = 420;
    private static final String HOST_TAG = "org.leantavern.preview.Host";

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--list")) {
            org.leantavern.PreviewScreens.names().forEach(System.out::println);
            return;
        }
        File runtime = new File(args[0]);
        File appRes = new File(args[1]);
        String assets = args[2];
        File out = new File(args[3]);
        out.mkdirs();
        List<String> screens = List.of(args).subList(4, args.length);

        ILayoutLog log = new ILayoutLog() {
            @Override
            public void warning(String tag, String message, Object cookie, Object data) {
                if (System.getenv("PREVIEW_VERBOSE") != null) System.err.println("warn: " + tag + " " + message);
            }

            @Override
            public void error(String tag, String message, Throwable t, Object cookie, Object data) {
                System.err.println("error: " + tag + " " + message);
                if (t != null) t.printStackTrace();
            }

            @Override
            public void fidelityWarning(String tag, String message, Throwable t, Object cookie, Object data) {}
        };

        File data = new File(runtime, "data");
        Bridge bridge = new Bridge();
        boolean ok = bridge.init(buildProperties(new File(runtime, "build.prop")), new File(data, "fonts"),
                new File(data, "linux/lib64").getPath(), new File(data, "icu/icudt75l.dat").getPath(),
                new File(data, "hyphen-data").getPath(), new String[] {new File(data, "keyboards/Generic.kcm").getPath()},
                FrameworkResources.enumValues(new File(runtime, "res/values/attrs.xml")), log);
        if (!ok) throw new IllegalStateException("layoutlib init failed");

        FrameworkResources resources = new FrameworkResources(new File(runtime, "res"), "Theme.Material.NoActionBar");
        resources.addAppDrawables(new File(appRes, "drawable"));
        HardwareConfig hardware = new HardwareConfig(WIDTH, HEIGHT, new Density(DPI), DPI, DPI,
                ScreenSize.NORMAL, ScreenOrientation.PORTRAIT, ScreenRound.NOTROUND, false);

        for (String screen : screens) {
            Callback callback = new Callback(screen);
            SessionParams params = new SessionParams(new LayoutParser(new StringReader(
                    "<" + HOST_TAG + " xmlns:android=\"http://schemas.android.com/apk/res/android\""
                    + " android:layout_width=\"match_parent\" android:layout_height=\"match_parent\"/>")),
                    SessionParams.RenderingMode.NORMAL, null, hardware, resources, callback, 30, 35, log);
            params.setForceNoDecor();
            params.setAssetRepository(new Assets(assets));
            params.setLocale("en");
            Bridge.prepareThread();
            RenderSession session = bridge.createSession(params);
            try {
                check(session.getResult(), screen);
                // The host tag's XML size attributes don't survive layoutlib's parsing; size it here.
                android.view.View root = (android.view.View) session.getRootViews().get(0).getViewObject();
                session.execute(() -> root.setLayoutParams(new android.widget.FrameLayout.LayoutParams(-1, -1)));
                // As a phone starts out: in touch mode, so no control shows keyboard focus.
                session.render(true);
                session.execute(() -> root.requestFocusFromTouch());
                // Two passes: the first lays out, the second draws what posted callbacks changed.
                session.render(true);
                session.executeCallbacks(System.nanoTime());
                check(session.render(true), screen);
                ImageIO.write(session.getImage(), "png", new File(out, screen + ".png"));
                System.out.println("rendered " + screen);
            } finally {
                session.dispose();
                Bridge.cleanupThread();
            }
        }
        bridge.dispose();
        // layoutlib leaves non-daemon threads behind.
        System.exit(0);
    }

    private static void check(Result result, String screen) {
        if (!result.isSuccess()) {
            if (result.getException() != null) result.getException().printStackTrace();
            throw new IllegalStateException(screen + ": " + result.getErrorMessage());
        }
    }

    private static Map<String, String> buildProperties(File buildProp) throws Exception {
        Map<String, String> props = new HashMap<>();
        for (String line : Files.readAllLines(buildProp.toPath())) {
            int eq = line.indexOf('=');
            if (eq > 0 && !line.startsWith("#")) props.put(line.substring(0, eq), line.substring(eq + 1));
        }
        return props;
    }

    private static final class LayoutParser extends KXmlParser implements ILayoutPullParser {
        LayoutParser(java.io.Reader reader) throws Exception {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            setInput(reader);
        }

        @Override
        public Object getViewCookie() {
            return null;
        }

        @Override
        public ResourceNamespace getLayoutNamespace() {
            return ResourceNamespace.RES_AUTO;
        }
    }

    private static final class Callback extends LayoutlibCallback {
        private final String screen;
        private final AtomicInteger nextId = new AtomicInteger(0x7f000000);
        private final Map<Integer, ResourceReference> ids = new HashMap<>();
        private final Map<ResourceReference, Integer> refs = new HashMap<>();

        Callback(String screen) throws IllegalAccessException {
            this.screen = screen;
            // render.sh's R stub: each id stands for the app drawable its field is named after.
            for (java.lang.reflect.Field f : org.leantavern.R.drawable.class.getFields()) {
                ResourceReference ref = new ResourceReference(ResourceNamespace.RES_AUTO, ResourceType.DRAWABLE, f.getName());
                ids.put(f.getInt(null), ref);
                refs.put(ref, f.getInt(null));
            }
        }

        @Override
        public Object loadView(String name, Class[] signature, Object[] args) throws Exception {
            if (System.getenv("PREVIEW_VERBOSE") != null) System.err.println("loadView " + name);
            if (!name.equals(HOST_TAG)) throw new ClassNotFoundException(name);
            return org.leantavern.PreviewScreens.build(screen, (android.content.Context) args[0]);
        }

        @Override
        public String getApplicationId() {
            return "org.leantavern";
        }

        @Override
        public String getResourcePackage() {
            return "org.leantavern";
        }

        @Override
        public ResourceReference resolveResourceId(int id) {
            return ids.get(id);
        }

        @Override
        public int getOrGenerateResourceId(ResourceReference ref) {
            return refs.computeIfAbsent(ref, r -> {
                int id = nextId.getAndIncrement();
                ids.put(id, r);
                return id;
            });
        }

        @Override
        public ILayoutPullParser getParser(ResourceValue layout) {
            return null;
        }

        @Override
        public AdapterBinding getAdapterBinding(Object viewObject, Map<String, String> attributes) {
            return null;
        }

        @Override
        public ActionBarCallback getActionBarCallback() {
            return new ActionBarCallback();
        }

        @Override
        public XmlPullParser createXmlParserForPsiFile(String path) {
            return createXmlParserForFile(path);
        }

        @Override
        public XmlPullParser createXmlParserForFile(String path) {
            try {
                KXmlParser parser = new KXmlParser();
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
                parser.setInput(new FileReader(path));
                return parser;
            } catch (Exception e) {
                throw new IllegalStateException(path, e);
            }
        }

        @Override
        public XmlPullParser createXmlParser() {
            return new KXmlParser();
        }
    }

    /** Looks up assets in each directory in turn: the app's, then preview-only samples. */
    private static final class Assets extends AssetRepository {
        private final String[] roots;

        Assets(String roots) {
            this.roots = roots.split(":");
        }

        @Override
        public boolean isSupported() {
            return true;
        }

        @Override
        public InputStream openAsset(String path, int mode) throws java.io.IOException {
            for (String root : roots) {
                File f = new File(root, path);
                if (f.isFile()) return new FileInputStream(f);
            }
            throw new java.io.FileNotFoundException(path);
        }

        @Override
        public InputStream openNonAsset(int cookie, String path, int mode) throws java.io.IOException {
            return new FileInputStream(path);
        }

        @Override
        public boolean isFileResource(String path) {
            return new File(path).isFile();
        }
    }

    private Preview() {}
}
