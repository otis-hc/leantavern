package org.leantavern.preview;

import com.android.ide.common.rendering.api.RenderResources;
import com.android.ide.common.rendering.api.ResourceNamespace;
import com.android.ide.common.rendering.api.ResourceReference;
import com.android.ide.common.rendering.api.ResourceValue;
import com.android.ide.common.rendering.api.ResourceValueImpl;
import com.android.ide.common.rendering.api.StyleItemResourceValueImpl;
import com.android.ide.common.rendering.api.StyleResourceValue;
import com.android.ide.common.rendering.api.StyleResourceValueImpl;
import com.android.resources.ResourceType;
import com.android.resources.ResourceUrl;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Resolves the framework's own resources (layoutlib ships them as plain XML) for one theme.
 * The app's UI is built in code from assets, so only {@code android:} resources ever get here.
 */
final class FrameworkResources extends RenderResources {
    private static final ResourceNamespace NS = ResourceNamespace.ANDROID;
    private static final Pattern DENSITY = Pattern.compile("^(ldpi|mdpi|hdpi|xhdpi|xxhdpi|xxxhdpi|nodpi|anydpi)$");
    private static final Map<String, Integer> DPI = Map.of(
            "ldpi", 120, "mdpi", 160, "hdpi", 240, "xhdpi", 320, "xxhdpi", 480, "xxxhdpi", 640,
            "nodpi", 10_000, "anydpi", 0);

    private final Map<ResourceType, Map<String, ResourceValue>> values = new HashMap<>();
    /** The app's own drawables by name, which its code reaches through the R stub render.sh writes. */
    private final Map<String, ResourceValue> appDrawables = new HashMap<>();
    private final Map<ResourceType, Map<String, Integer>> fileRank = new HashMap<>();
    private final List<StyleResourceValue> themes = new ArrayList<>();
    private final StyleResourceValue defaultTheme;

    FrameworkResources(File res, String theme) throws Exception {
        for (File dir : res.listFiles()) {
            String name = dir.getName();
            if (name.equals("values")) {
                for (File f : dir.listFiles()) {
                    if (f.getName().endsWith(".xml")) readValues(f);
                }
            } else {
                readFiles(dir);
            }
        }
        defaultTheme = getStyle(ResourceReference.style(NS, theme));
        themes.add(defaultTheme);
    }

    void addAppDrawables(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName().replaceAll("\\..*$", "");
            appDrawables.put(name, new ResourceValueImpl(ResourceNamespace.RES_AUTO, ResourceType.DRAWABLE, name,
                    f.getAbsolutePath()));
        }
    }

    private void readValues(File file) throws Exception {
        Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getDocumentElement();
        NodeList nodes = root.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (!(nodes.item(i) instanceof Element e)) continue;
            String tag = e.getTagName();
            String name = e.getAttribute("name");
            if (name.isEmpty()) continue;
            ResourceType type = tag.equals("item") ? ResourceType.fromXmlValue(e.getAttribute("type"))
                    : tag.endsWith("-array") ? ResourceType.ARRAY : ResourceType.fromXmlTagName(tag);
            if (type == null) continue;
            if (type == ResourceType.STYLE) {
                String parent = e.hasAttribute("parent") ? e.getAttribute("parent")
                        : name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : null;
                if (parent != null && parent.startsWith("@android:style/")) parent = parent.substring(15);
                if (parent != null && parent.startsWith("@style/")) parent = parent.substring(7);
                if (parent != null && parent.startsWith("android:")) parent = parent.substring(8);
                StyleResourceValueImpl style = new StyleResourceValueImpl(NS, name, parent, null);
                NodeList items = e.getElementsByTagName("item");
                for (int j = 0; j < items.getLength(); j++) {
                    Element item = (Element) items.item(j);
                    String attr = item.getAttribute("name");
                    if (!attr.contains(":")) attr = "android:" + attr;
                    style.addItem(new StyleItemResourceValueImpl(NS, attr, text(item), null));
                }
                put(type, name, style);
            } else {
                put(type, name, new ResourceValueImpl(NS, type, name, text(e)));
            }
        }
    }

    /** Keeps, per name, the file from the folder that best matches a 420 dpi, API 35 device. */
    private void readFiles(File dir) {
        String[] parts = dir.getName().split("-");
        ResourceType type = ResourceType.fromFolderName(parts[0]);
        if (type == null) return;
        int dpi = 160;
        for (int i = 1; i < parts.length; i++) {
            String q = parts[i];
            if (DENSITY.matcher(q).matches()) dpi = DPI.get(q);
            else if (!q.matches("v\\d+")) return;
        }
        int rank = dpi == 10_000 ? 1 : dpi == 0 ? 2_000 : 1_000 - Math.abs(480 - dpi);
        Map<String, Integer> ranks = fileRank.computeIfAbsent(type, t -> new HashMap<>());
        for (File f : dir.listFiles()) {
            String name = f.getName().replaceAll("\\..*$", "");
            if (ranks.getOrDefault(name, Integer.MIN_VALUE) >= rank) continue;
            ranks.put(name, rank);
            put(type, name, new ResourceValueImpl(NS, type, name, f.getAbsolutePath()));
        }
    }

    private void put(ResourceType type, String name, ResourceValue value) {
        values.computeIfAbsent(type, t -> new HashMap<>()).put(name, value);
    }

    private static String text(Element e) {
        StringBuilder sb = new StringBuilder();
        NodeList kids = e.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE) {
                sb.append(n.getNodeValue());
            }
        }
        String s = sb.toString().trim();
        return s.length() > 1 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    @Override
    public StyleResourceValue getDefaultTheme() {
        return defaultTheme;
    }

    @Override
    public List<StyleResourceValue> getAllThemes() {
        return themes;
    }

    @Override
    public void applyStyle(StyleResourceValue style, boolean useAsPrimary) {
        if (useAsPrimary) themes.add(0, style);
        else themes.add(style);
    }

    @Override
    public void clearStyles() {
        themes.clear();
        themes.add(defaultTheme);
    }

    @Override
    public void clearAllThemes() {
        themes.clear();
    }

    @Override
    public ResourceValue findItemInTheme(ResourceReference attr) {
        for (StyleResourceValue theme : themes) {
            ResourceValue v = findItemInStyle(theme, attr);
            if (v != null) return v;
        }
        return null;
    }

    @Override
    public ResourceValue findItemInStyle(StyleResourceValue style, ResourceReference attr) {
        for (int depth = 0; style != null && depth < 64; depth++) {
            ResourceValue v = style.getItem(attr);
            if (v != null) return v;
            style = getParent(style);
        }
        return null;
    }

    @Override
    public StyleResourceValue getParent(StyleResourceValue style) {
        String parent = style.getParentStyleName();
        return parent == null || parent.isEmpty() ? null : getStyle(ResourceReference.style(NS, parent));
    }

    @Override
    public StyleResourceValue getStyle(ResourceReference ref) {
        return getUnresolvedResource(ref) instanceof StyleResourceValue s ? s : null;
    }

    @Override
    public ResourceValue getUnresolvedResource(ResourceReference ref) {
        if (ResourceNamespace.RES_AUTO.equals(ref.getNamespace())) {
            return ref.getResourceType() == ResourceType.DRAWABLE ? appDrawables.get(ref.getName()) : null;
        }
        if (!NS.equals(ref.getNamespace())) return null;
        Map<String, ResourceValue> byName = values.get(ref.getResourceType());
        return byName == null ? null : byName.get(ref.getName());
    }

    @Override
    public ResourceValue getResolvedResource(ResourceReference ref) {
        return resolveResValue(getUnresolvedResource(ref));
    }

    @Override
    public ResourceValue findResValue(String reference, boolean forceFramework) {
        ResourceUrl url = reference == null ? null : ResourceUrl.parse(reference);
        if (url == null) return null;
        ResourceReference ref = new ResourceReference(NS, url.type, url.name);
        return url.isTheme() ? findItemInTheme(ResourceReference.attr(NS, url.name)) : getUnresolvedResource(ref);
    }

    @Override
    public ResourceValue dereference(ResourceValue value) {
        String v = value == null ? null : value.getValue();
        if (v == null || !(v.startsWith("@") || v.startsWith("?")) || v.equals("@null") || v.equals("@empty")) {
            return null;
        }
        return findResValue(v, true);
    }

    @Override
    public ResourceValue resolveResValue(ResourceValue value) {
        for (int depth = 0; value != null && depth < 32; depth++) {
            ResourceValue next = dereference(value);
            if (next == null) return value;
            value = next;
        }
        return value;
    }

    /** {@code attr name -> enum or flag name -> value}, which layoutlib needs to parse XML attributes. */
    static Map<String, Map<String, Integer>> enumValues(File attrsXml) throws Exception {
        Map<String, Map<String, Integer>> out = new HashMap<>();
        Matcher m = Pattern.compile("<attr name=\"(\\w+)\"[^>]*>(.*?)</attr>", Pattern.DOTALL)
                .matcher(java.nio.file.Files.readString(attrsXml.toPath()));
        Pattern item = Pattern.compile("<(?:enum|flag) name=\"(\\w+)\" value=\"([^\"]+)\"");
        while (m.find()) {
            Matcher i = item.matcher(m.group(2));
            Map<String, Integer> map = new HashMap<>();
            while (i.find()) map.put(i.group(1), Long.decode(i.group(2)).intValue());
            if (!map.isEmpty()) out.put(m.group(1), map);
        }
        return out;
    }
}
