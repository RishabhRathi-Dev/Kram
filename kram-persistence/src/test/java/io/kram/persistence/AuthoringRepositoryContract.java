package io.kram.persistence;

import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.kram.engine.port.out.RuntimeRepository;
import io.kram.engine.port.out.WorkflowRepository;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Catalog and draft behavior must match across durable and development adapters. */
public abstract class AuthoringRepositoryContract {
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");
    private static final Actor AUTHOR = new Actor("human", "designer");
    protected abstract WorkflowRepository repository();

    @Test void catalogPagesCurrentDefinitionsByUnicodeCodepointWithoutWriting() {
        var repository = repository();
        var service = service(repository, NOW);
        // Supplementary characters sort after BMP private-use characters in PostgreSQL C collation.
        var names = List.of("alpha", "zulu", "\uE000", "\uD800\uDC00");
        for (int index : List.of(3, 1, 0, 2)) service.register(definition(names.get(index), 1), AUTHOR);
        service.publish(definition("alpha", 2), new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null),
                PublicationMode.KEEP_EXISTING, AUTHOR);
        var before = ((RuntimeRepository) repository).outboxStats();
        assertEquals(names, service.definitions(null, 100).stream().map(WorkflowDefinition::name).toList());
        assertEquals(2, service.definition("alpha").revision());
        assertEquals(names.subList(0, 2), service.definitions(null, 2).stream().map(WorkflowDefinition::name).toList());
        assertEquals(names.subList(2, 4), service.definitions("zulu", 2).stream().map(WorkflowDefinition::name).toList());
        assertEquals(names.subList(1, 4), service.definitions("beta", 100).stream().map(WorkflowDefinition::name).toList());
        assertTrue(service.definitions(names.getLast(), 100).isEmpty());
        assertThrows(NoSuchElementException.class, () -> service.definition("missing"));
        assertEquals(before, ((RuntimeRepository) repository).outboxStats());
        assertTrue(((RuntimeRepository) repository).scanActive(null, 100).isEmpty());
    }

    @Test void draftsKeepIncompleteContentAndEditorMetadataSeparateFromPublishedDefinitions() {
        var repository = repository();
        var service = service(repository, NOW);
        var released = service.register(definition("draft-label", 1), AUTHOR);
        var history = service.history(released.name());
        String incomplete = "{\"tasks\":[{\"id\":\"unfinished\"}]}";
        String positions = "{\"nodes\":{\"unfinished\":{\"x\":10,\"y\":20}},\"viewport\":{\"zoom\":1.5}}";
        var draft = service.createDraft("draft-label", incomplete, positions, AUTHOR);
        assertEquals(0, draft.version());
        assertEquals(NOW, draft.updatedAt());
        assertEquals(AUTHOR, draft.actor());
        assertEquals(draft, service.draft(draft.id()));
        assertEquals(incomplete, draft.definitionJson());
        assertEquals(positions, draft.editorJson());
        assertEquals(released, service.definition(released.name()));
        assertEquals(history, service.history(released.name()));
        // Labels are not published-family keys; several independent drafts can use the same label.
        var another = service.createDraft("draft-label", "{}", "{}", AUTHOR);
        assertNotEquals(draft.id(), another.id());
        assertEquals(2, service.drafts(null, 100).size());
        var editor = new Actor("human", "second-designer");
        var later = service(repository, NOW.plusSeconds(60));
        var changed = later.updateDraft(draft.id(), 0, "renamed label", "{\"tasks\":[]}", "{}", editor);
        assertEquals(draft.id(), changed.id());
        assertEquals(1, changed.version());
        assertEquals(NOW.plusSeconds(60), changed.updatedAt());
        assertEquals(editor, changed.actor());
        assertEquals(changed, service.draft(draft.id()));
        assertEquals(released, service.definition(released.name()));
        assertEquals(history, service.history(released.name()));
        later.deleteDraft(draft.id(), 1, editor);
        assertThrows(NoSuchElementException.class, () -> service.draft(draft.id()));
        assertEquals(List.of(another), service.drafts(null, 100));
        assertTrue(((RuntimeRepository) repository).scanActive(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
    }

    @Test void draftWritesFenceStaleVersionsAndDistinguishMissingRecords() {
        var repository = repository();
        var service = service(repository, NOW);
        var draft = service.createDraft("draft", "{}", "{}", AUTHOR);
        var updated = service.updateDraft(draft.id(), 0, "changed", "{\"name\":\"changed\"}", "{}", AUTHOR);
        assertThrows(ConcurrentModificationException.class,
                () -> service.updateDraft(draft.id(), 0, "lost update", "{}", "{}", AUTHOR));
        assertThrows(ConcurrentModificationException.class, () -> service.deleteDraft(draft.id(), 0, AUTHOR));
        assertEquals(updated, service.draft(draft.id()));
        var missing = UUID.randomUUID();
        assertThrows(NoSuchElementException.class, () -> service.updateDraft(missing, 0, "missing", "{}", "{}", AUTHOR));
        assertThrows(NoSuchElementException.class, () -> service.deleteDraft(missing, 0, AUTHOR));
        assertFalse(repository.updateDraft(0, new WorkflowDraft(missing, "missing", "{}", "{}", 1, AUTHOR, NOW)));
        assertFalse(repository.deleteDraft(missing, 0));
        service.deleteDraft(draft.id(), 1, AUTHOR);
        assertThrows(NoSuchElementException.class, () -> service.deleteDraft(draft.id(), 1, AUTHOR));
        assertTrue(repository.definitions(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
    }

    @Test void draftInsertNeverOverwritesAndVersionsMustAdvanceExactlyOnce() {
        var repository = repository();
        var draft = new WorkflowDraft(UUID.randomUUID(), "draft", "{}", "{}", 0, AUTHOR, NOW);
        assertTrue(repository.insertDraft(draft));
        assertFalse(repository.insertDraft(new WorkflowDraft(draft.id(), "replacement", "{}", "{}", 0, Actor.SYSTEM, NOW)));
        assertEquals(draft, repository.draft(draft.id()).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> repository.insertDraft(
                new WorkflowDraft(UUID.randomUUID(), "invalid", "{}", "{}", 1, AUTHOR, NOW)));
        assertThrows(IllegalArgumentException.class, () -> repository.updateDraft(0, draft));
        assertThrows(IllegalArgumentException.class, () -> repository.updateDraft(0,
                new WorkflowDraft(draft.id(), "invalid", "{}", "{}", 2, AUTHOR, NOW)));
        assertThrows(IllegalArgumentException.class, () -> repository.deleteDraft(draft.id(), -1));
        var service = service(repository, NOW);
        assertThrows(IllegalArgumentException.class, () -> service.updateDraft(draft.id(), -1, "invalid", "{}", "{}", AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> service.updateDraft(draft.id(), Long.MAX_VALUE, "invalid", "{}", "{}", AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> service.createDraft(" ", "{}", "{}", AUTHOR));
        assertThrows(NullPointerException.class, () -> service.createDraft("invalid", null, "{}", AUTHOR));
        assertThrows(NullPointerException.class, () -> service.deleteDraft(draft.id(), 0, null));
        assertEquals(List.of(draft), service.drafts(null, 100));
    }

    @Test void draftPagesUseExclusiveUnsignedUuidOrderAndRejectInvalidLimits() {
        var repository = repository();
        var ids = List.of(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                UUID.fromString("80000000-0000-0000-0000-000000000000"), UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"));
        for (int index : List.of(2, 0, 1)) {
            assertTrue(repository.insertDraft(new WorkflowDraft(ids.get(index), "draft " + index, "{}", "{}", 0, AUTHOR, NOW)));
        }
        var service = service(repository, NOW);
        assertEquals(ids.subList(0, 2), service.drafts(null, 2).stream().map(WorkflowDraft::id).toList());
        assertEquals(List.of(ids.getLast()), service.drafts(ids.get(1), 2).stream().map(WorkflowDraft::id).toList());
        assertTrue(service.drafts(ids.getLast(), 100).isEmpty());
        for (int limit : List.of(-1, 0, 1001)) {
            assertThrows(IllegalArgumentException.class, () -> service.drafts(null, limit));
            assertThrows(IllegalArgumentException.class, () -> repository.drafts(null, limit));
            assertThrows(IllegalArgumentException.class, () -> service.definitions(null, limit));
            assertThrows(IllegalArgumentException.class, () -> repository.definitions(null, limit));
        }
    }

    @Test void competingDraftEditsCommitOnlyOneAuthorAndSnapshot() throws Exception {
        var repository = repository();
        var service = service(repository, NOW);
        var initial = service.createDraft("draft", "{}", "{}", AUTHOR);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                gate.await();
                try { return service.updateDraft(initial.id(), 0, "first", "{\"first\":true}", "{}", AUTHOR); }
                catch (ConcurrentModificationException stale) { return null; }
            });
            var second = pool.submit(() -> {
                gate.await();
                try { return service.updateDraft(initial.id(), 0, "second", "{\"second\":true}", "{}", Actor.SYSTEM); }
                catch (ConcurrentModificationException stale) { return null; }
            });
            gate.countDown();
            var left = first.get(10, TimeUnit.SECONDS);
            var right = second.get(10, TimeUnit.SECONDS);
            assertNotEquals(left == null, right == null);
            assertEquals(left == null ? right : left, service.draft(initial.id()));
        }
        assertEquals(1, service.draft(initial.id()).version());
        assertTrue(repository.definitions(null, 100).isEmpty());
        assertEquals(0, ((RuntimeRepository) repository).outboxStats().pending());
    }

    protected static WorkflowDefinition definition(String name, int revision) {
        var task = new TaskDefinition("a", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        return new WorkflowDefinition(name, List.of(task), 1, revision, null);
    }

    private static WorkflowService service(WorkflowRepository repository, Instant now) {
        return new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
    }
}
