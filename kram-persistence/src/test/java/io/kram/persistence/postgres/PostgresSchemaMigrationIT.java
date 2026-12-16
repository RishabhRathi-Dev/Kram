package io.kram.persistence.postgres;

import io.kram.engine.application.WorkflowService;
import io.kram.engine.domain.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class PostgresSchemaMigrationIT {
    private static final List<Integer> VERSIONS = List.of(1, 2, 3);
    // Original V1 checksum already persisted by existing installations; it must never change.
    private static final String V1_CHECKSUM = "71a3e464ed0342e040fe81e667c718b6c3ae760f4d8107b8407a35d8c3538039";
    private static EmbeddedPostgres postgres;
    @BeforeAll static void start() throws Exception { postgres = EmbeddedPostgres.builder().setPort(0).start(); }
    @AfterAll static void stop() throws Exception { if (postgres != null) postgres.close(); }

    @Test void upgradesOriginalSchemaAndRetainsRuntimeAndAuthoringStateAcrossRestart() throws Exception {
        var source = source();
        installV1(source);
        var repository = new PostgresWorkflowRepository(source);
        var clock = Clock.fixed(Instant.parse("2026-12-12T12:00:00Z"), ZoneOffset.UTC);
        var service = new WorkflowService(repository, clock);
        var task = new TaskDefinition("a", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var workflow = service.submit(new WorkflowDefinition("legacy", List.of(task), 1), new Actor("human", "legacy-author"));
        var history = service.history("legacy");
        var outbox = repository.outboxStats();

        repository.migrateSchema();
        assertEquals(VERSIONS, versions(source));
        assertEquals(V1_CHECKSUM, scalar(source, "SELECT checksum FROM kram_schema_versions WHERE version=1"));
        assertEquals(workflow, service.get(workflow.id()));
        assertEquals(history, service.history("legacy"));
        assertEquals(outbox, repository.outboxStats());
        assertTrue(repository.verifyAudit(workflow.id()));
        var draft = service.createDraft("work in progress", "{\"tasks\":[]}", "{\"viewport\":{\"zoom\":1.25}}", Actor.SYSTEM);
        var updated = service.updateDraft(draft.id(), 0, "renamed", draft.definitionJson(), draft.editorJson(), new Actor("human", "editor"));

        var restarted = new PostgresWorkflowRepository(source);
        restarted.migrateSchema();
        assertEquals(VERSIONS, versions(source));
        assertEquals(updated, restarted.draft(draft.id()).orElseThrow());
        assertEquals(List.of(updated), restarted.drafts(null, 100));
        assertEquals(List.of(workflow.definition()), restarted.definitions(null, 100));
        assertEquals(workflow, restarted.find(workflow.id()).orElseThrow());
        assertEquals(outbox, restarted.outboxStats());
    }

    @Test void upgradingDraftSchemaPreservesDraftsAndSubmissionKeysSurviveRestart() throws Exception {
        var source = source();
        installV1(source);
        try (var input = getClass().getResourceAsStream("/db/V2__workflow_drafts.sql")) {
            assertNotNull(input);
            var sql = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            execute(source, sql);
            var checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8)));
            execute(source, "INSERT INTO kram_schema_versions VALUES(2,'" + checksum + "')");
        }
        var repository = new PostgresWorkflowRepository(source);
        var service = new WorkflowService(repository, Clock.systemUTC());
        var draft = service.createDraft("saved", "{}", "{}", Actor.SYSTEM);
        repository.migrateSchema();
        assertEquals(VERSIONS, versions(source));
        assertEquals(draft, service.draft(draft.id()));
        var task = new TaskDefinition("a", "test", Set.of(), Map.of(), Duration.ofMinutes(1), RetryPolicy.none(), 0);
        var definition = new WorkflowDefinition("orders", List.of(task), 1);
        var first = service.submit(definition, Actor.SYSTEM, "request-1");
        var restarted = new PostgresWorkflowRepository(source);
        restarted.migrateSchema();
        var otherService = new WorkflowService(restarted, Clock.systemUTC());
        assertEquals(new WorkflowSubmission(first.workflow(), false), otherService.submit(definition, Actor.SYSTEM, "request-1"));
        assertTrue(restarted.verifyAudit(first.workflow().id()));
        assertEquals(1, restarted.outboxStats().pending());
    }

    @Test void migrationFailureRollsBackNewDdlAndVersionThenCanBeRetried() throws Exception {
        var source = source();
        installV1(source);
        execute(source, "CREATE FUNCTION reject_second_migration() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN IF NEW.version=2 THEN RAISE EXCEPTION 'injected migration failure'; END IF; RETURN NEW; END $$");
        execute(source, "CREATE TRIGGER reject_second_migration BEFORE INSERT ON kram_schema_versions "
                + "FOR EACH ROW EXECUTE FUNCTION reject_second_migration()");
        var repository = new PostgresWorkflowRepository(source);
        assertThrows(PersistenceException.class, repository::migrateSchema);
        assertEquals(List.of(1), versions(source));
        assertNull(scalar(source, "SELECT to_regclass('kram_drafts')::text"));
        assertNull(scalar(source, "SELECT to_regclass('kram_definitions_catalog')::text"));
        assertEquals(V1_CHECKSUM, scalar(source, "SELECT checksum FROM kram_schema_versions WHERE version=1"));

        execute(source, "DROP TRIGGER reject_second_migration ON kram_schema_versions");
        repository.migrateSchema();
        assertEquals(VERSIONS, versions(source));
        assertNotNull(scalar(source, "SELECT to_regclass('kram_drafts')::text"));
    }

    @Test void everyAppliedChecksumIsVerifiedBeforePendingMigrationsOrWrites() throws Exception {
        for (int corrupted : VERSIONS) {
            var source = source();
            if (corrupted == 1) installV1(source);
            else new PostgresWorkflowRepository(source).migrateSchema();
            execute(source, "UPDATE kram_schema_versions SET checksum='modified' WHERE version=" + corrupted);
            var before = versions(source);
            var error = assertThrows(IllegalStateException.class, () -> new PostgresWorkflowRepository(source).migrateSchema());
            assertTrue(error.getMessage().contains("checksum mismatch at version " + corrupted));
            assertEquals(before, versions(source));
            if (corrupted == 1) assertNull(scalar(source, "SELECT to_regclass('kram_drafts')::text"));
        }
    }

    @Test void futureAndMissingSchemaVersionsAreRejected() throws Exception {
        var future = source();
        new PostgresWorkflowRepository(future).migrateSchema();
        execute(future, "INSERT INTO kram_schema_versions VALUES(4,'future')");
        assertThrows(IllegalStateException.class, () -> new PostgresWorkflowRepository(future).migrateSchema());
        assertEquals(List.of(1, 2, 3, 4), versions(future));
        var missing = source();
        new PostgresWorkflowRepository(missing).migrateSchema();
        execute(missing, "DELETE FROM kram_schema_versions WHERE version=1");
        assertThrows(IllegalStateException.class, () -> new PostgresWorkflowRepository(missing).migrateSchema());
        assertEquals(List.of(2, 3), versions(missing));
    }

    @Test void independentConcurrentStartsApplyEachMigrationOnlyOnce() throws Exception {
        var source = source();
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var runs = new ArrayList<Future<?>>();
            for (int index = 0; index < 4; index++) runs.add(pool.submit(() -> {
                gate.await();
                new PostgresWorkflowRepository(source).migrateSchema();
                return null;
            }));
            gate.countDown();
            for (var run : runs) run.get(15, TimeUnit.SECONDS);
        }
        assertEquals(VERSIONS, versions(source));
        var repository = new PostgresWorkflowRepository(source);
        assertTrue(repository.drafts(null, 100).isEmpty());
        assertTrue(repository.definitions(null, 100).isEmpty());
    }

    private static void installV1(DataSource source) throws Exception {
        String sql;
        try (var input = PostgresSchemaMigrationIT.class.getResourceAsStream("/db/V1__runtime.sql")) {
            assertNotNull(input);
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
        assertEquals(V1_CHECKSUM, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8))));
        try (var c = source.getConnection(); var statement = c.createStatement()) {
            c.setAutoCommit(false);
            statement.execute("CREATE TABLE kram_schema_versions(version integer PRIMARY KEY, checksum text NOT NULL)");
            for (var fragment : sql.split(";")) if (!fragment.isBlank()) statement.execute(fragment);
            try (var version = c.prepareStatement("INSERT INTO kram_schema_versions VALUES(1,?)")) {
                version.setString(1, V1_CHECKSUM); version.executeUpdate();
            }
            c.commit();
        }
    }

    private static List<Integer> versions(DataSource source) throws Exception {
        try (var c = source.getConnection(); var statement = c.createStatement();
             var result = statement.executeQuery("SELECT version FROM kram_schema_versions ORDER BY version")) {
            var versions = new ArrayList<Integer>();
            while (result.next()) versions.add(result.getInt(1));
            return versions;
        }
    }

    private static String scalar(DataSource source, String sql) throws Exception {
        try (var c = source.getConnection(); var statement = c.createStatement(); var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getString(1);
        }
    }

    private static void execute(DataSource source, String sql) throws Exception {
        try (var c = source.getConnection(); var statement = c.createStatement()) { statement.execute(sql); }
    }

    private static PGSimpleDataSource source() throws Exception {
        String schema = "migration_" + UUID.randomUUID().toString().replace("-", "");
        try (var c = postgres.getPostgresDatabase().getConnection(); var statement = c.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        var source = new PGSimpleDataSource();
        source.setURL(postgres.getJdbcUrl("postgres", "postgres"));
        source.setCurrentSchema(schema);
        return source;
    }
}
