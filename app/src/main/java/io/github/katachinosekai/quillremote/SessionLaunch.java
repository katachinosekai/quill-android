package io.github.katachinosekai.quillremote;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The paired desktop's backend keys and POST /phone/sessions/new request shapes. */
final class SessionLaunch {
    static final String ONLINE = "online";
    static final String DIRECT_LOCAL = "direct-local";
    static final String LEGACY_LOCAL = "local";

    private SessionLaunch() {
    }

    static String localBackend(List<String> directModels, List<String> legacyModels) {
        if (directModels != null) {
            return directModels.isEmpty() ? null : DIRECT_LOCAL;
        }
        return legacyModels.isEmpty() ? null : LEGACY_LOCAL;
    }

    static boolean usesDesktopWorkspace(boolean topicMode, String backend) {
        return topicMode && DIRECT_LOCAL.equals(backend);
    }

    static Map<String, Object> newTopic(String title, String folder, boolean supportsTopicChoices,
                                        String backend, String model, String mode) {
        Map<String, Object> body = new HashMap<>();
        body.put("openTopic", Map.of("new", title));
        if (supportsTopicChoices) {
            body.put("backend", backend);
            body.put("model", model);
            body.put("mode", mode);
        }
        if (folder != null && !(supportsTopicChoices && usesDesktopWorkspace(true, backend))) {
            body.put("folder", folder);
        }
        return body;
    }

    static Map<String, Object> existingTopic(String slug) {
        return Map.of("openTopic", Map.of("topic", slug));
    }
}
