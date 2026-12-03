package io.speedle.steam.agent;

/** Terminal safety for untrusted model or rules text. Newline and tab are the only allowed control characters. */
public final class TerminalText {
    private TerminalText() {
    }

    public static boolean isUnsafe(int cp) {
        if (cp == '\n' || cp == '\t') {
            return false;
        }
        return cp < 0x20 || (cp >= 0x7F && cp <= 0x9F)
                || cp == 0x061C || cp == 0x200E || cp == 0x200F
                || cp == 0x2028 || cp == 0x2029
                || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069);
    }

    public static boolean containsUnsafe(String text) {
        return text != null && text.codePoints().anyMatch(TerminalText::isUnsafe);
    }

    /** Renders one code point as itself, or as a visible {@code \\u{HEX}} marker when it is unsafe. */
    public static String render(int cp) {
        return isUnsafe(cp) ? "\\u{" + Integer.toHexString(cp).toUpperCase(java.util.Locale.ROOT) + "}"
                : new String(Character.toChars(cp));
    }

    /** Per-code-point display-safe form. Concatenating the rendering of any split equals rendering the whole. */
    public static String sanitize(String text) {
        if (text == null || !containsUnsafe(text)) {
            return text == null ? "" : text;
        }
        StringBuilder out = new StringBuilder(text.length() + 8);
        text.codePoints().forEach(cp -> out.append(render(cp)));
        return out.toString();
    }
}
