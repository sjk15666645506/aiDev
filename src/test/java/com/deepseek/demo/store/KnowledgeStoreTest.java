package com.deepseek.demo.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class KnowledgeStoreTest {
    @TempDir Path directory;
    KnowledgeStore store() throws Exception { return new KnowledgeStore(new ObjectMapper(), directory.toString()); }

    @Test void stateSurvivesReloadAndKeepsTaskAndDocumentTogether() throws Exception {
        KnowledgeStore original = store();
        original.publish(Map.of("docId", "id", "batchId", "batch", "fileName", "a.md"), Map.of("taskId", "task", "status", "SUCCEEDED"));
        KnowledgeStore reloaded = store();
        assertEquals("batch", reloaded.document("id").get("batchId"));
        assertEquals("SUCCEEDED", reloaded.task("task").get("status"));
    }
    @Test void returnedMapsCannotMutateStoredState() throws Exception {
        KnowledgeStore state = store();
        state.saveTask(Map.of("taskId", "id", "status", "RUNNING"));
        state.task("id").put("status", "SUCCEEDED");
        assertEquals("RUNNING", state.task("id").get("status"));
    }
    @Test void pendingBatchIsExcludedEvenBeforeFirstPublish() throws Exception {
        KnowledgeStore state = store();
        assertNull(state.meiliFilter());
        state.saveTask(Map.of("taskId", "task", "status", "RUNNING", "batchId", "pending"));
        assertEquals("batch_id NOT EXISTS", state.meiliFilter());
        assertFalse(state.vectorFilter().toString().contains("pending"));
    }
    @Test void visibilityContainsOnlyPublishedVersionAndExcludesDeletedLegacyPath() throws Exception {
        KnowledgeStore state = store();
        state.publish(Map.of("docId", "old.md", "batchId", "version2"), Map.of("taskId", "task", "status", "SUCCEEDED"));
        assertTrue(state.vectorFilter().toString().contains("version2"));
        assertTrue(state.meiliFilter().contains("file_path NOT IN"));
        state.publish(Map.of("docId", "old.md", "deleted", true), Map.of("taskId", "del", "status", "SUCCEEDED"));
        assertFalse(state.vectorFilter().toString().contains("version2"));
        assertTrue(state.meiliFilter().contains("old.md"));
    }
    @Test void corruptStateIsNotSilentlyReset() throws Exception {
        Files.writeString(directory.resolve("state.json"), "invalid");
        assertThrows(java.io.IOException.class, this::store);
    }
}
