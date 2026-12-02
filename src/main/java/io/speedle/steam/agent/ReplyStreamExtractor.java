package io.speedle.steam.agent;

/**
 * Incrementally extracts the decoded text of the top-level {@code "reply"} string from an intake JSON object that
 * arrives in arbitrary fragments. Every character is examined once, so total cost is linear in the output size.
 *
 * <p>Only the first top-level {@code reply} string is exposed. Other properties ({@code action}, {@code planGoal},
 * reasoning or unknown fields) and all JSON syntax are skipped. Escapes and surrogate pairs are decoded, including
 * when they are split across fragments. Malformed input stops extraction without throwing; the caller still relies
 * on a full parse of the final content.
 */
final class ReplyStreamExtractor {
    private enum State {
        BEFORE_OBJECT, EXPECT_KEY, KEY, AFTER_KEY, BEFORE_VALUE, REPLY,
        SKIP_STRING, SKIP_NESTED, SKIP_SCALAR, AFTER_VALUE, DONE, FAILED
    }

    private static final int MAX_KEY_LENGTH = 16;

    private State state = State.BEFORE_OBJECT;
    private boolean fenced;
    private final StringBuilder key = new StringBuilder();
    private boolean keyMatchable;
    private boolean keyEscape;
    private boolean streamThisValue;
    private boolean replySeen;
    private boolean escape;
    private int hexRemaining;
    private int hexValue;
    private char pendingHigh;
    private int depth;
    private boolean inString;

    /** Returns the newly decoded reply text contained in this fragment, or an empty string. */
    String accept(CharSequence fragment) {
        if (fragment == null || fragment.isEmpty() || state == State.DONE || state == State.FAILED) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < fragment.length() && state != State.DONE && state != State.FAILED; i++) {
            step(fragment.charAt(i), out);
        }
        return out.toString();
    }

    boolean finished() {
        return state == State.DONE;
    }

    private void step(char c, StringBuilder out) {
        switch (state) {
            case BEFORE_OBJECT -> {
                if (c == '{') {
                    state = State.EXPECT_KEY;
                } else if (c == '`') {
                    fenced = true;
                } else if (!fenced && !Character.isWhitespace(c)) {
                    state = State.FAILED;
                }
            }
            case EXPECT_KEY -> {
                if (c == '"') {
                    key.setLength(0);
                    keyMatchable = true;
                    keyEscape = false;
                    state = State.KEY;
                } else if (c == '}') {
                    state = State.DONE;
                } else if (!Character.isWhitespace(c)) {
                    state = State.FAILED;
                }
            }
            case KEY -> {
                if (keyEscape) {
                    keyEscape = false;
                } else if (c == '\\') {
                    keyEscape = true;
                    keyMatchable = false;
                } else if (c == '"') {
                    streamThisValue = keyMatchable && !replySeen && key.toString().equals("reply");
                    replySeen |= keyMatchable && key.toString().equals("reply");
                    state = State.AFTER_KEY;
                } else if (key.length() < MAX_KEY_LENGTH) {
                    key.append(c);
                } else {
                    keyMatchable = false;
                }
            }
            case AFTER_KEY -> {
                if (c == ':') {
                    state = State.BEFORE_VALUE;
                } else if (!Character.isWhitespace(c)) {
                    state = State.FAILED;
                }
            }
            case BEFORE_VALUE -> beforeValue(c);
            case REPLY -> replyChar(c, out);
            case SKIP_STRING -> {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    state = State.AFTER_VALUE;
                }
            }
            case SKIP_NESTED -> skipNested(c);
            case SKIP_SCALAR -> {
                if (c == ',') {
                    state = State.EXPECT_KEY;
                } else if (c == '}') {
                    state = State.DONE;
                } else if (Character.isWhitespace(c)) {
                    state = State.AFTER_VALUE;
                }
            }
            case AFTER_VALUE -> {
                if (c == ',') {
                    state = State.EXPECT_KEY;
                } else if (c == '}') {
                    state = State.DONE;
                } else if (!Character.isWhitespace(c)) {
                    state = State.FAILED;
                }
            }
            default -> { }
        }
    }

    private void beforeValue(char c) {
        if (Character.isWhitespace(c)) {
            return;
        }
        escape = false;
        if (c == '"') {
            state = streamThisValue ? State.REPLY : State.SKIP_STRING;
        } else if (c == '{' || c == '[') {
            depth = 1;
            inString = false;
            state = State.SKIP_NESTED;
        } else if (c == ',' || c == '}' || c == ']' || c == ':') {
            state = State.FAILED;
        } else {
            state = State.SKIP_SCALAR;
        }
    }

    private void skipNested(char c) {
        if (inString) {
            if (escape) {
                escape = false;
            } else if (c == '\\') {
                escape = true;
            } else if (c == '"') {
                inString = false;
            }
        } else if (c == '"') {
            inString = true;
        } else if (c == '{' || c == '[') {
            depth++;
        } else if (c == '}' || c == ']') {
            if (--depth == 0) {
                state = State.AFTER_VALUE;
            }
        }
    }

    private void replyChar(char c, StringBuilder out) {
        if (hexRemaining > 0) {
            int digit = Character.digit(c, 16);
            if (digit < 0) {
                state = State.FAILED;
                return;
            }
            hexValue = hexValue * 16 + digit;
            if (--hexRemaining == 0) {
                emit((char) hexValue, out);
            }
        } else if (escape) {
            escape = false;
            switch (c) {
                case '"', '\\', '/' -> emit(c, out);
                case 'n' -> emit('\n', out);
                case 't' -> emit('\t', out);
                case 'r' -> emit('\r', out);
                case 'b' -> emit('\b', out);
                case 'f' -> emit('\f', out);
                case 'u' -> {
                    hexRemaining = 4;
                    hexValue = 0;
                }
                default -> state = State.FAILED;
            }
        } else if (c == '\\') {
            escape = true;
        } else if (c == '"') {
            state = State.DONE;
        } else if (c < 0x20) {
            state = State.FAILED;
        } else {
            emit(c, out);
        }
    }

    /** Emits only complete code points. A lone surrogate is dropped. */
    private void emit(char c, StringBuilder out) {
        if (pendingHigh != 0) {
            char high = pendingHigh;
            pendingHigh = 0;
            if (Character.isLowSurrogate(c)) {
                out.append(high).append(c);
                return;
            }
        }
        if (Character.isHighSurrogate(c)) {
            pendingHigh = c;
        } else if (!Character.isLowSurrogate(c)) {
            out.append(TerminalText.render(c));
        }
    }
}
