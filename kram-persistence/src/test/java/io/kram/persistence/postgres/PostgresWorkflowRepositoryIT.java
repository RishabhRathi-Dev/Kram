package io.kram.persistence.postgres;

import io.kram.persistence.WorkflowRepositoryContract;
import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.kram.engine.port.out.WorkflowRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.postgresql.ds.PGSimpleDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Runs real native PostgreSQL on a random local port; no H2 emulation or Docker prerequisite. */
class PostgresWorkflowRepositoryIT extends WorkflowRepositoryContract {
    private static EmbeddedPostgres postgres;
    @BeforeAll static void start() throws Exception { postgres = EmbeddedPostgres.builder().setPort(0).start(); }
    @AfterAll static void stop() throws Exception { if (postgres != null) postgres.close(); }

    private PGSimpleDataSource source() {
        try {
            var schema = "test_" + UUID.randomUUID().toString().replace("-", "");
            try (var c = postgres.getPostgresDatabase().getConnection(); var s = c.createStatement()) { s.execute("CREATE SCHEMA " + schema); }
            var source = new PGSimpleDataSource();
            source.setURL(postgres.getJdbcUrl("postgres", "postgres")); source.setCurrentSchema(schema);
            return source;
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    private PostgresWorkflowRepository repository(PGSimpleDataSource source) {
        var repository = new PostgresWorkflowRepository(source); repository.migrateSchema(); return repository;
    }
    @Override protected WorkflowRepository repository() { return repository(source()); }

    @Test void definitionOnlyRegistrationSurvivesAdapterRecreationWithoutWorkflowOrAuditRows() throws Exception {
        var source = source();
        var first = repository(source);
        var now = Instant.parse("2026-12-12T10:00:00Z");
        var author = new Actor("human", "designer");
        assertTrue(first.register(definition(1), author, now));
        var restarted = repository(source);
        assertEquals(definition(1), restarted.definition("db").orElseThrow());
        assertEquals(List.of(new DefinitionRevision(definition(1), null, author, now)), restarted.history("db"));
        assertFalse(restarted.register(definition(1), Actor.SYSTEM, now.plusSeconds(1)));
        try (var c = source.getConnection(); var s = c.createStatement(); var rows = s.executeQuery(
                "SELECT (SELECT count(*) FROM kram_definitions), (SELECT count(*) FROM kram_definition_revisions), "
                        + "(SELECT count(*) FROM kram_workflows), (SELECT count(*) FROM kram_workflow_events), "
                        + "(SELECT count(*) FROM kram_outbox)")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
            assertEquals(1, rows.getInt(2));
            assertEquals(0, rows.getInt(3));
            assertEquals(0, rows.getInt(4));
            assertEquals(0, rows.getInt(5));
        }
    }

    @Test void durableStateAuditOutboxAndHistorySurviveAdapterRecreation() {
        var source = source();
        var first = repository(source);
        var clock = Clock.fixed(Instant.parse("2026-10-25T00:00:00Z"), ZoneOffset.UTC);
        var service = new WorkflowService(first, clock);
        var workflow = service.submit(definition(1));
        var claim = service.claim(workflow.id(), "worker", Duration.ofMinutes(1)).orElseThrow();
        service.start(workflow.id(), "a", claim.lease().token());
        var second = repository(source);
        assertEquals(service.get(workflow.id()), second.find(workflow.id()).orElseThrow());
        assertTrue(second.verifyAudit(workflow.id()));
        assertFalse(second.leaseOutbox(10, Duration.ofSeconds(30), clock.instant()).isEmpty());
        var restarted = new WorkflowService(second, clock);
        restarted.complete(workflow.id(), "a", claim.lease().token(), Map.of("result", "persisted"));
        restarted.publish(definition(2), new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null), new Actor("human", "author"));
        assertEquals(2, first.find(workflow.id()).orElseThrow().definition().revision());
        assertEquals(2, first.history("db").size());
        assertTrue(first.verifyAudit(workflow.id()));
    }

    @Test void independentDatabaseSessionsCannotClaimTheSameAttempt() throws Exception {
        var source = source();
        var first = new WorkflowService(repository(source), Clock.systemUTC());
        var second = new WorkflowService(repository(source), Clock.systemUTC());
        var workflow = first.submit(definition(1));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 8; i++) {
                var engine = i % 2 == 0 ? first : second; String worker = "worker-" + i;
                results.add(pool.submit(() -> { start.await(); return engine.claim(workflow.id(), worker, Duration.ofMinutes(1)).isPresent(); }));
            }
            start.countDown(); int claims = 0;
            for (var result : results) if (result.get(10, TimeUnit.SECONDS)) claims++;
            assertEquals(1, claims);
        }
    }

    @Test void onlyOneConcurrentMigrationCommitsAndItsRouteSurvivesAdapterRecreation() throws Exception {
        var source = source();
        var first = repository(source);
        var now = Instant.now();
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var service = new WorkflowService(first, clock);
        var original = service.submit(definition(1));
        var oldClaim = service.claim(original.id(), "old-worker", Duration.ofMinutes(1)).orElseThrow();
        var plan = new MigrationPlan(Map.of("a", MigrationPlan.Node.keep("a")), null);
        assertTrue(first.publish(definition(1), definition(2), plan, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));
        assertTrue(first.publish(definition(2), definition(3), plan, PublicationMode.KEEP_EXISTING, Actor.SYSTEM, now));

        var second = repository(source);
        var preview = second.previewMigration(original.id(), 0, null, Actor.SYSTEM, now);
        assertTrue(preview.migratable());
        assertEquals(3, preview.toRevision());
        assertEquals(List.of(2, 3), preview.instances().getFirst().appliedRevisions());
        long version = preview.instances().getFirst().version();
        var outboxBefore = second.outboxStats();
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = new ArrayList<Future<Boolean>>();
            for (var repository : List.of(first, second)) {
                results.add(pool.submit(() -> {
                    gate.await();
                    try {
                        repository.migrate(original.id(), version, preview.toRevision(), null, Actor.SYSTEM, now);
                        return true;
                    } catch (ConcurrentModificationException stale) { return false; }
                }));
            }
            gate.countDown();
            assertNotEquals(results.getFirst().get(10, TimeUnit.SECONDS), results.getLast().get(10, TimeUnit.SECONDS));
        }
        var restarted = repository(source);
        var migrated = restarted.find(original.id()).orElseThrow();
        assertEquals(3, migrated.definition().revision());
        assertEquals(oldClaim.executionKey(), migrated.tasks().get("a").executionKey());
        assertNull(migrated.tasks().get("a").lease());
        assertEquals(2, migrated.auditTrail().stream().filter(event -> event.action().equals("MIGRATED")).count());
        assertEquals(outboxBefore.pending() + 1, restarted.outboxStats().pending());
        assertTrue(restarted.verifyAudit(original.id()));
        var worker = new WorkflowService(restarted, clock);
        assertThrows(LeaseRejectedException.class, () -> worker.complete(original.id(), "a", oldClaim.lease().token(), Map.of()));
        complete(worker, original.id(), "a", "default");
        assertEquals(WorkflowStatus.COMPLETED, worker.get(original.id()).status());
        assertTrue(restarted.verifyAudit(original.id()));
    }

    @Test void outboxLeaseRecoveryAndAcknowledgmentAreFenced() {
        var repo = repository(source()); var now = Instant.now();
        repo.insert(Workflow.create(UUID.randomUUID(), definition(1), now));
        var first = repo.leaseOutbox(1, Duration.ofSeconds(2), now).getFirst();
        assertTrue(repo.leaseOutbox(1, Duration.ofSeconds(2), now.plusSeconds(1)).isEmpty());
        var second = repo.leaseOutbox(1, Duration.ofSeconds(2), now.plusSeconds(2)).getFirst();
        assertNotEquals(first.token(), second.token());
        assertFalse(repo.acknowledgeOutbox(first.event().id(), first.token(), now.plusSeconds(2)));
        assertTrue(repo.acknowledgeOutbox(second.event().id(), second.token(), now.plusSeconds(2)));
    }

    @Test void postgresProcessRestartRetainsLeasesAndRecoversExpiredWork(@TempDir Path tempDirectory) throws Exception {
        // Use the platform temp directory, like the default embedded PostgreSQL fixture.
        // Keep the same cluster across both starts, leaving cleanup to JUnit.
        var directory = tempDirectory.resolve("data");
        var processLog = tempDirectory.resolve("postgres.log");
        var now = Instant.parse("2026-10-25T00:00:00Z"); UUID id; UUID oldToken; String key;
        var task = new TaskDefinition("a", "echo", Set.of(), Map.of(), Duration.ofMinutes(1), new RetryPolicy(2, Duration.ofSeconds(1), 2, Duration.ofSeconds(2)), 0);
        var definition = new WorkflowDefinition("restart", List.of(task), 1);
        try (var first = startPersistentPostgres(directory, processLog)) {
            var repository = new PostgresWorkflowRepository(first.getPostgresDatabase()); repository.migrateSchema();
            var engine = new WorkflowService(repository, Clock.fixed(now, ZoneOffset.UTC));
            id = engine.submit(definition).id(); var claim = engine.claim(id, "lost", Duration.ofSeconds(2)).orElseThrow();
            oldToken = claim.lease().token(); key = claim.executionKey(); engine.start(id, "a", oldToken);
        }
        try (var restarted = startPersistentPostgres(directory, processLog)) {
            var repository = new PostgresWorkflowRepository(restarted.getPostgresDatabase()); repository.migrateSchema();
            var recovery = new WorkflowService(repository, Clock.fixed(now.plusSeconds(2), ZoneOffset.UTC));
            assertEquals(TaskStatus.RETRYING, recovery.tick(id).tasks().get("a").status());
            var worker = new WorkflowService(repository, Clock.fixed(now.plusSeconds(3), ZoneOffset.UTC));
            var claim = worker.claim(id, "replacement", Duration.ofMinutes(1)).orElseThrow();
            assertEquals(key, claim.executionKey()); assertEquals(2, claim.attempt());
            assertThrows(LeaseRejectedException.class, () -> worker.complete(id, "a", oldToken, Map.of()));
            worker.start(id, "a", claim.lease().token()); worker.complete(id, "a", claim.lease().token(), Map.of("result", "recovered"));
            assertEquals(WorkflowStatus.COMPLETED, worker.get(id).status()); assertTrue(repository.verifyAudit(id));
        }
    }

    private static EmbeddedPostgres startPersistentPostgres(Path directory, Path processLog) throws IOException {
        try {
            return EmbeddedPostgres.builder().setDataDirectory(directory).setCleanDataDirectory(false).setPort(0)
                    .setOutputRedirector(ProcessBuilder.Redirect.appendTo(processLog.toFile())).start();
        } catch (IOException | RuntimeException failure) {
            try {
                if (Files.isRegularFile(processLog)) {
                    var output = new String(Files.readAllBytes(processLog), StandardCharsets.UTF_8);
                    failure.addSuppressed(new IOException("PostgreSQL process output:\n" + output));
                }
            } catch (IOException logFailure) {
                failure.addSuppressed(logFailure);
            }
            throw failure;
        }
    }

    @Test void capacityIsAtomicAcrossDefinitionsAndIndependentSessions() throws Exception {
        var source = source(); var repository = repository(source);
        var limits = new ExecutionLimits(1, Map.of("echo", 1));
        var first = new WorkflowService(repository, Clock.systemUTC(), limits, io.kram.engine.port.out.WorkflowObserver.NONE);
        var second = new WorkflowService(repository(source), Clock.systemUTC(), limits, io.kram.engine.port.out.WorkflowObserver.NONE);
        var a = first.submit(definition(1));
        var b = second.submit(new WorkflowDefinition("other", definition(1).tasks(), 1));
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> { gate.await(); return first.claim(a.id(), "one", Duration.ofMinutes(1)).isPresent(); });
            var right = pool.submit(() -> { gate.await(); return second.claim(b.id(), "two", Duration.ofMinutes(1)).isPresent(); });
            gate.countDown(); assertNotEquals(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        }
    }

    @Test void auditVerificationDetectsChangedRowsAndMissingTail() throws Exception {
        var source = source(); var repository = repository(source);
        var service = new WorkflowService(repository, Clock.systemUTC()); var workflow = service.submit(definition(1)); service.tick(workflow.id());
        assertTrue(repository.verifyAudit(workflow.id()));
        try (var c = source.getConnection(); var statement = c.prepareStatement("DELETE FROM kram_workflow_events WHERE workflow_id=? AND sequence=(SELECT max(sequence) FROM kram_workflow_events WHERE workflow_id=?)")) {
            statement.setObject(1, workflow.id()); statement.setObject(2, workflow.id()); statement.executeUpdate();
        }
        assertFalse(repository.verifyAudit(workflow.id()));
    }

    @Test void partiallySatisfiedForkJoinSurvivesRevisionMigrationAndAdapterRecreation() {
        var source = source(); var repository = repository(source); var engine = new WorkflowService(repository, Clock.systemUTC());
        var tasks = List.of("fork", "a", "b", "join", "end").stream().map(id ->
                new TaskDefinition(id, "echo", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0)).toList();
        var graph = new WorkflowGraph("fork", "end", List.of(new WorkflowGraph.Edge("fork", "default", "a"), new WorkflowGraph.Edge("fork", "default", "b"),
                new WorkflowGraph.Edge("a", "default", "join"), new WorkflowGraph.Edge("b", "default", "join"),
                new WorkflowGraph.Edge("join", "again", "fork"), new WorkflowGraph.Edge("join", "done", "end")), Map.of("fork", "join"));
        var first = engine.submit(new WorkflowDefinition("fork-db", tasks, 2, 1, graph));
        var other = engine.submit(first.definition());
        complete(engine, first.id(), "fork", "default"); complete(engine, first.id(), "a", "default");
        assertEquals(1, engine.get(first.id()).graphRuntime().waiting().size());
        var mapping = new MigrationPlan(tasks.stream().collect(java.util.stream.Collectors.toMap(TaskDefinition::id, t -> MigrationPlan.Node.keep(t.id()))), null);
        engine.publish(new WorkflowDefinition("fork-db", tasks, 2, 2, graph), mapping, new Actor("human", "author"));
        assertEquals(2, engine.get(other.id()).definition().revision());
        var restarted = new WorkflowService(repository(source), Clock.systemUTC());
        complete(restarted, first.id(), "b", "default"); complete(restarted, first.id(), "join", "again");
        complete(restarted, first.id(), "fork", "default"); complete(restarted, first.id(), "a", "default");
        complete(restarted, first.id(), "b", "default"); complete(restarted, first.id(), "join", "done");
        complete(restarted, first.id(), "end", "default");
        assertEquals(WorkflowStatus.COMPLETED, restarted.get(first.id()).status()); assertTrue(repository.verifyAudit(first.id()));
    }

    private static void complete(WorkflowService service, UUID id, String task, String outcome) {
        var claim = service.claim(id, "worker", Duration.ofMinutes(1)).orElseThrow(); assertEquals(task, claim.task().id());
        service.start(id, task, claim.lease().token()); service.complete(id, task, claim.lease().token(), Map.of(), outcome);
    }

    private static WorkflowDefinition definition(int revision) {
        var task = new TaskDefinition("a", "echo", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        return new WorkflowDefinition("db", List.of(task), 1, revision, null);
    }
}
