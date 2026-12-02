package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@JsonIgnoreProperties(ignoreUnknown = true)
public record FindingDisposition(
        String findingId,
        Status status,
        FindingPriority priority,
        String reason,
        String commitSha,
        String recordedBy,
        String commentId
) {
    public enum Status { FIXED, INAPPLICABLE }

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern MARKER = Pattern.compile("<!--\\s*steam-disposition:\\s*(.*?)\\s*-->", Pattern.DOTALL);

    public static String formatMarker(FindingDisposition disposition) {
        try {
            String json = JSON.writeValueAsString(disposition).replace("<", "\\u003c").replace(">", "\\u003e");
            return "<!-- steam-disposition: " + json + " -->";
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not encode the Steam disposition", e);
        }
    }

    public static Optional<FindingDisposition> parseMarker(String body) {
        return parseMarkers(body).stream().findFirst();
    }

    public static List<FindingDisposition> parseMarkers(String body) {
        if (body == null) {
            return List.of();
        }
        List<FindingDisposition> dispositions = new ArrayList<>();
        var matcher = MARKER.matcher(body);
        while (matcher.find()) {
            try {
                FindingDisposition disposition = JSON.readValue(matcher.group(1), FindingDisposition.class);
                if (disposition != null && disposition.findingId() != null && !disposition.findingId().isBlank()
                        && disposition.status() != null) {
                    dispositions.add(disposition);
                }
            } catch (JsonProcessingException ignored) {
                // Keep scanning for valid disposition markers.
            }
        }
        return List.copyOf(dispositions);
    }
}
