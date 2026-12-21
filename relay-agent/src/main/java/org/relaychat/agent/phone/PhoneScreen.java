package org.relaychat.agent.phone;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The screen as the agent reads it (docs/relay/AGENT-PHONE.md): the app in front, one line per actionable element
 * ({@code [0]<button>Alarm</button>}), the visible text of the rest. The model never sees the accessibility tree; it
 * refers to elements by the index it saw last (renumbered on every observation), the way it does on a web page.
 */
public final class PhoneScreen {
    /**
     * A button that spends money, sends something to other people (a message, a post, a call) or deletes something:
     * the bot's tap needs the person's yes first. Nothing else asks (rc-4: no friction beyond those): plain "Confirm",
     * "Orders", "Remove from the list" or "Reset" do not. Words and Russian stems start and end at a letter edge,
     * so «Заказы» or «Набор текста» are not matched.
     */
    static final Pattern RISKY = Pattern.compile(
            // word edges written out: Android's regex (ICU) refuses UNICODE_CHARACTER_CLASS, and a plain \\b there
            // does not see Cyrillic letters as word characters on the JVM
            "(?iu)(?<![\\p{L}\\p{N}])(pay|pay now|buy|buy now|purchase|checkout|check out|place order|order now|transfer|send|"
                    + "delete|erase|uninstall|publish|post|call|dial|subscribe|оплат[\\p{L}]*|купить|оформить заказ|заказать|"
                    + "перевести|перевод[\\p{L}]*|отправ[\\p{L}]*|удалить|удали|удаление|стереть|позвонить|набрать|вызвать|"
                    + "опубликова[\\p{L}]*|подписаться)(?![\\p{L}\\p{N}])");

    /** One element the bot may name by its index. */
    public static final class Element {
        public final int index;
        public final String kind;
        public final String label;
        public final String hint;
        public final int left, top, right, bottom;
        public final boolean editable, clickable, checkable, checked, checkedKnown, focused, enabled, longClickable, scrollable, password, selected;
        final String viewId;

        Element(int index, PhoneDevice.Node n) {
            this.index = index;
            this.kind = kindOf(n);
            this.label = n.text;
            this.hint = n.hint;
            this.left = n.left;
            this.top = n.top;
            this.right = n.right;
            this.bottom = n.bottom;
            this.editable = n.editable;
            this.clickable = n.clickable;
            this.checkable = n.checkable;
            this.checked = n.checked;
            this.checkedKnown = n.checkable;
            this.focused = n.focused;
            this.enabled = n.enabled;
            this.longClickable = n.longClickable;
            this.scrollable = n.scrollable;
            this.password = n.password;
            this.selected = n.selected;
            this.viewId = n.viewId;
        }

        public int centerX() {
            return (left + right) / 2;
        }

        public int centerY() {
            return (top + bottom) / 2;
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }

        /** A tap here may spend, send or delete something. */
        public boolean risky() {
            return PhoneScreen.risky(label);
        }

        /** The one line the model reads for this element. */
        public String modelLine() {
            List<String> attrs = new ArrayList<String>();
            if (editable && hint != null && !hint.isEmpty() && !hint.equals(label)) attrs.add("placeholder=\"" + quote(hint) + "\"");
            if (checkable && checkedKnown && checked) attrs.add("checked");
            if (selected) attrs.add("selected");
            if (!enabled) attrs.add("disabled");
            if (focused) attrs.add("focused");
            String open = attrs.isEmpty() ? kind : kind + " " + join(attrs, " ");
            String text = password && editable ? "(hidden)" : label;
            if (text.isEmpty()) text = hint != null ? hint : "";
            return "[" + index + "]<" + open + ">" + quote(text) + "</" + kind + ">";
        }

        /** Short human label for status lines ("Alarm" button). */
        public String humanLabel() {
            String base = label.isEmpty() ? (hint != null ? hint : kind) : label;
            String trimmed = base.length() > 40 ? prefix(base, 39) + "…" : base;
            String noun;
            switch (kind) {
                case "button": noun = "button"; break;
                case "field": noun = "field"; break;
                case "switch": noun = "switch"; break;
                case "checkbox": noun = "checkbox"; break;
                case "radio": noun = "radio"; break;
                case "tab": noun = "tab"; break;
                default: noun = kind; break;
            }
            return "“" + trimmed + "” " + noun;
        }
    }

    public final String packageName;
    public final String appLabel;
    public final String windowTitle;
    public final int width, height;
    public final List<Element> elements;
    public final List<String> textLines;
    public final boolean truncated;

    private final List<PhoneDevice.Node> nodes;
    private static final int MAX_ELEMENTS = 80;
    private static final int MAX_TEXT_CHARS = 1800;

    private PhoneScreen(PhoneDevice.Observation o, List<Element> elements, List<String> textLines, boolean truncated) {
        this.packageName = o.packageName;
        this.appLabel = o.appLabel;
        this.windowTitle = o.windowTitle;
        this.width = o.width;
        this.height = o.height;
        this.nodes = o.nodes;
        this.elements = Collections.unmodifiableList(elements);
        this.textLines = Collections.unmodifiableList(textLines);
        this.truncated = truncated;
    }

    /** Reads {@code o}: actionable nodes become numbered elements, the other text becomes the visible text. */
    public static PhoneScreen of(PhoneDevice.Observation o) {
        List<Element> elements = new ArrayList<Element>();
        List<String> texts = new ArrayList<String>();
        boolean truncated = false;
        if (o != null && o.nodes != null) {
            List<PhoneDevice.Node> actionable = new ArrayList<PhoneDevice.Node>();
            for (PhoneDevice.Node n : o.nodes) {
                if (!n.actionable || n.absorbed) continue;
                if (!usable(n, o)) continue;
                if (n.text.isEmpty() && !n.editable && !n.checkable && n.kind.equals("item")) continue;
                if (isDuplicate(actionable, n)) continue;
                actionable.add(n);
            }
            for (int i = 0; i < actionable.size(); i++) {
                if (i >= MAX_ELEMENTS) {
                    truncated = true;
                    break;
                }
                elements.add(new Element(i, actionable.get(i)));
            }
            int chars = 0;
            for (PhoneDevice.Node n : o.nodes) {
                if (n.actionable) continue;
                String text = clean(n.text);
                if (text.isEmpty() || absorbedBy(actionable, n, text)) continue;
                if (texts.size() > 0 && texts.get(texts.size() - 1).equals(text)) continue;
                int cost = text.length() + 1;
                if (chars + cost > MAX_TEXT_CHARS) {
                    truncated = true;
                    break;
                }
                texts.add(text);
                chars += cost;
            }
        }
        return new PhoneScreen(o != null ? o : new PhoneDevice.Observation("", "", "", 0, 0, new ArrayList<PhoneDevice.Node>()),
                elements, texts, truncated);
    }

    private static boolean usable(PhoneDevice.Node n, PhoneDevice.Observation o) {
        if (!n.enabled) return n.focusable;
        int w = n.width(), h = n.height();
        if (w < 8 || h < 8) return false;
        // Wholly off screen (a scrolled-away row still in the tree): nothing a finger could reach.
        if (o.width > 0 && o.height > 0 && (n.right <= 0 || n.bottom <= 0 || n.left >= o.width || n.top >= o.height)) return false;
        return true;
    }

    /** A clickable container and the one clickable child with the same bounds and label: the child wins. */
    private static boolean isDuplicate(List<PhoneDevice.Node> seen, PhoneDevice.Node n) {
        for (PhoneDevice.Node p : seen) {
            if (p.left == n.left && p.top == n.top && p.right == n.right && p.bottom == n.bottom && p.text.equals(n.text)) {
                return true;
            }
        }
        return false;
    }

    /** A text node whose text is already part of an actionable element's label at the same place. */
    private static boolean absorbedBy(List<PhoneDevice.Node> actionable, PhoneDevice.Node n, String text) {
        for (PhoneDevice.Node a : actionable) {
            if (a.top > n.top || a.bottom < n.bottom || a.left > n.left || a.right < n.right) continue;
            if ((!a.text.isEmpty() && a.text.contains(text)) || (a.left == n.left && a.top == n.top && a.right == n.right && a.bottom == n.bottom)) {
                return true;
            }
        }
        return false;
    }

    static String kindOf(PhoneDevice.Node n) {
        String k = n.kind != null ? n.kind : "";
        if (n.editable) return "field";
        if (n.checkable) {
            if (k.equals("switch") || k.equals("checkbox") || k.equals("radio")) return k;
            return "switch";
        }
        if (!k.isEmpty()) return k;
        return n.actionable ? "button" : "text";
    }

    /** What the model reads instead of the screen: the app in front, its elements, its text. */
    public String modelDescription() {
        return modelDescription(MAX_TEXT_CHARS, MAX_ELEMENTS);
    }

    public String modelDescription(int maxTextChars, int maxElements) {
        List<String> lines = new ArrayList<String>();
        String app = appLabel.isEmpty() ? packageName : appLabel;
        String head = "APP: " + (app.isEmpty() ? "(unknown)" : app) + (packageName.isEmpty() ? "" : " (" + packageName + ")");
        if (!windowTitle.isEmpty() && !windowTitle.equals(appLabel) && !windowTitle.equals(packageName)) head += " — " + windowTitle;
        lines.add(head);
        List<Element> shown = elements.subList(0, Math.min(maxElements, elements.size()));
        if (shown.isEmpty()) {
            lines.add("ELEMENTS: none in this screen. Read VISIBLE TEXT, or go back / open another app.");
        } else {
            boolean more = truncated || elements.size() > maxElements;
            lines.add("ELEMENTS (" + shown.size() + (more ? ", more on this screen than listed" : "") + "):");
            for (Element e : shown) lines.add(e.modelLine());
        }
        if (!textLines.isEmpty() && maxTextChars > 0) {
            lines.add("VISIBLE TEXT:");
            int chars = 0;
            for (String t : textLines) {
                if (chars + t.length() + 1 > maxTextChars) {
                    lines.add(prefix(t, Math.max(0, maxTextChars - chars)) + (t.length() > maxTextChars - chars ? "…" : ""));
                    break;
                }
                lines.add(t);
                chars += t.length() + 1;
            }
        }
        return join(lines, "\n");
    }

    /** A fingerprint of the screen: two observations with the same digest look the same. */
    public String digest() {
        StringBuilder b = new StringBuilder();
        b.append(packageName).append('\u0000').append(windowTitle).append('\u0000');
        for (Element e : elements) b.append(e.modelLine()).append('\u0000');
        b.append(join(textLines, "\n"));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(b.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) hex.append(String.format(Locale.ROOT, "%02x", d[i]));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(b.toString().hashCode());
        }
    }

    static boolean risky(String label) {
        return label != null && !label.isEmpty() && RISKY.matcher(label).find();
    }

    static String clean(String s) {
        if (s == null) return "";
        String t = s.replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
        if (t.length() > 120) t = prefix(t, 119) + "…";
        return t;
    }

    static String quote(String s) {
        return s != null ? s.replace("\"", "'").replace("\n", " ") : "";
    }

    static String prefix(String s, int n) {
        if (s == null || s.length() <= n) return s == null ? "" : s;
        return s.substring(0, Math.max(0, n));
    }

    static String join(List<String> parts, String sep) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) b.append(sep);
            b.append(parts.get(i));
        }
        return b.toString();
    }

    public Element element(int index) {
        if (index < 0 || index >= elements.size()) return null;
        return elements.get(index);
    }
}
