package io.github.katachinosekai.quillremote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class SessionLaunchTest {
    private static final String LOCAL_MODEL = "direct-local:ollama:fixture-model";

    @Test
    public void localPickerUsesDesktopBackendKey() {
        assertEquals("direct-local", SessionLaunch.localBackend(List.of(LOCAL_MODEL), List.of()));
        assertEquals("direct-local", SessionLaunch.localBackend(List.of(LOCAL_MODEL), List.of("old-model")));
        assertEquals("local", SessionLaunch.localBackend(null, List.of("old-model")));
        assertNull(SessionLaunch.localBackend(List.of(), List.of("old-model")));
        assertNull(SessionLaunch.localBackend(null, List.of()));
    }

    @Test
    public void newDirectLocalTopicUsesDesktopWorkspaceAndSelectedModelAndMode() {
        Map<String, Object> body = SessionLaunch.newTopic("Garden Planner", "/fixtures/selected", true,
                "direct-local", LOCAL_MODEL, "plan");
        assertTrue(SessionLaunch.usesDesktopWorkspace(true, "direct-local"));
        assertEquals(Map.of("openTopic", Map.of("new", "Garden Planner"), "backend", "direct-local",
                "model", LOCAL_MODEL, "mode", "plan"), body);
    }

    @Test
    public void onlineTopicKeepsSelectedFolderAndCanUseDesktopDefault() {
        Map<String, Object> body = SessionLaunch.newTopic("Garden Planner", "/fixtures/selected", true,
                "online", "fixture-model", "default");
        assertEquals(Map.of("openTopic", Map.of("new", "Garden Planner"), "backend", "online",
                "model", "fixture-model", "mode", "default", "folder", "/fixtures/selected"), body);
        assertFalse(SessionLaunch.newTopic("Garden Planner", null, true, "online", "fixture-model", "default").containsKey("folder"));
    }

    @Test
    public void legacyTopicUsesDesktopDefaultsEvenIfLocalOptionsWereProvided() {
        assertEquals(Map.of("openTopic", Map.of("new", "Garden Planner"), "folder", "/fixtures/selected"),
                SessionLaunch.newTopic("Garden Planner", "/fixtures/selected", false,
                        "local", "old-model", "plan"));
        assertEquals(Map.of("openTopic", Map.of("new", "Garden Planner")),
                SessionLaunch.newTopic("Garden Planner", null, false, "online", "fixture-model", "default"));
    }

    @Test
    public void existingTopicUsesSlugAndKeepsDesktopSettings() {
        assertEquals(Map.of("openTopic", Map.of("topic", "garden-planner")),
                SessionLaunch.existingTopic("garden-planner"));
    }

    @Test
    public void standaloneSessionsRetainFolderPicker() {
        assertFalse(SessionLaunch.usesDesktopWorkspace(false, "direct-local"));
        assertFalse(SessionLaunch.usesDesktopWorkspace(false, "local"));
        assertFalse(SessionLaunch.usesDesktopWorkspace(false, "online"));
    }
}
