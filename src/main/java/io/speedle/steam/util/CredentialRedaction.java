package io.speedle.steam.util;

import java.util.BitSet;
import java.util.List;

/** Masks echoed credential values without discarding the surrounding diagnostic. */
public final class CredentialRedaction {
    public static final String MARKER = "[credential redacted]";

    private CredentialRedaction() {}

    public static String mask(String text, List<String> secrets) {
        return redact(text, secrets).text();
    }

    public record Result(String text, boolean masked) {}

    public static Result redact(String text, List<String> secrets) {
        if (secrets.isEmpty()) return new Result(text, false);
        BitSet masked = new BitSet();
        for (String secret : secrets) {
            if (secret.isEmpty()) continue;
            for (int i = text.indexOf(secret); i >= 0; i = text.indexOf(secret, i + 1)) {
                masked.set(i, i + secret.length());
            }
        }
        if (masked.isEmpty()) return new Result(text, false);
        StringBuilder safe = new StringBuilder();
        int end = 0;
        for (int start = masked.nextSetBit(0); start >= 0; start = masked.nextSetBit(end)) {
            safe.append(text, end, start).append(MARKER);
            end = masked.nextClearBit(start);
        }
        return new Result(safe.append(text, end, text.length()).toString(), true);
    }
}
