package io.kram.persistence.postgres;

import io.kram.engine.domain.*;
import io.kram.engine.port.out.RuntimeRepository;
import io.kram.persistence.json.JsonCodec;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** JDBC is confined to this adapter. State, audit, outbox and migrations commit together. */
public final class PostgresWorkflowRepository implements RuntimeRepository {
    private final DataSource source;
    private final JsonCodec json = new JsonCodec();
    @FunctionalInterface private interface SqlWork<T> { T run(Connection connection) throws SQLException; }
    private record SchemaMigration(int version, String sql, String checksum) { }

    public PostgresWorkflowRepository(DataSource source) { this.source = Objects.requireNonNull(source); }

    /** Versioned, checksum-verified schema installation; serialized across server startups. */
    public void migrateSchema() {
        var migrations = List.of(migration(1, "/db/V1__runtime.sql"), migration(2, "/db/V2__workflow_drafts.sql"),
                migration(3, "/db/V3__workflow_submissions.sql"));
        tx(c -> {
            execute(c, "SELECT pg_advisory_xact_lock(12001,1)");
            execute(c, "CREATE TABLE IF NOT EXISTS kram_schema_versions(version integer PRIMARY KEY, checksum text NOT NULL)");
            int applied = 0;
            try (var statement = c.prepareStatement("SELECT version,checksum FROM kram_schema_versions ORDER BY version");
                 var versions = statement.executeQuery()) {
                while (versions.next()) {
                    int version = versions.getInt(1);
                    if (version != applied + 1 || version > migrations.size()) {
                        throw new IllegalStateException("Unsupported or nonconsecutive schema version: " + version);
                    }
                    if (!versions.getString(2).equals(migrations.get(version - 1).checksum())) {
                        throw new IllegalStateException("Schema migration checksum mismatch at version " + version);
                    }
                    applied = version;
                }
            }
            // All applied checksums are verified before any pending DDL; the whole upgrade is atomic.
            for (var migration : migrations.subList(applied, migrations.size())) {
                for (var statement : migration.sql().split(";")) if (!statement.isBlank()) execute(c, statement);
                execute(c, "INSERT INTO kram_schema_versions VALUES(?,?)", migration.version(), migration.checksum());
            }
            return null;
        });
    }

    private SchemaMigration migration(int version, String resource) {
        try (var input = getClass().getResourceAsStream(resource)) {
            if (input == null) throw new IllegalStateException("Missing schema migration: " + resource);
            // Retain the original V1 normalization/checksum contract for existing installations.
            var sql = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            return new SchemaMigration(version, sql, hash(sql));
        } catch (java.io.IOException failure) { throw new PersistenceException("Cannot read migration", failure); }
    }

    private <T> T tx(SqlWork<T> work) {
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        } catch (SQLException failure) { throw new PersistenceException("PostgreSQL operation failed", failure); }
    }
    private static void parameters(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof Instant instant) statement.setTimestamp(i + 1, Timestamp.from(instant));
            else statement.setObject(i + 1, args[i]);
        }
    }
    private static int execute(Connection c, String sql, Object... args) throws SQLException {
        try (var statement = c.prepareStatement(sql)) { parameters(statement, args); statement.execute(); return statement.getUpdateCount(); }
    }
    private static Optional<String> scalar(Connection c, String sql, Object... args) throws SQLException {
        try (var statement = c.prepareStatement(sql)) {
            parameters(statement, args);
            try (var result = statement.executeQuery()) { return result.next() ? Optional.ofNullable(result.getString(1)) : Optional.empty(); }
        }
    }
    private <T> List<T> query(Connection c, Class<T> type, String sql, Object... args) throws SQLException {
        try (var statement = c.prepareStatement(sql)) {
            parameters(statement, args);
            try (var result = statement.executeQuery()) {
                var items = new ArrayList<T>();
                while (result.next()) items.add(json.read(result.getString(1), type));
                return List.copyOf(items);
            }
        }
    }
    private static void familyLock(Connection c, String name) throws SQLException {
        execute(c, "SELECT pg_advisory_xact_lock(hashtextextended(?,0))", name);
    }
    private Optional<WorkflowDefinition> definition(Connection c, String name) throws SQLException {
        return scalar(c, "SELECT data::text FROM kram_definitions WHERE name=?", name).map(s -> json.read(s, WorkflowDefinition.class));
    }
    @Override public Optional<WorkflowDefinition> definition(String name) { return tx(c -> definition(c, name)); }
    @Override public List<WorkflowDefinition> definitions(String after, int limit) {
        pageLimit(limit);
        return tx(c -> after == null
                ? query(c, WorkflowDefinition.class, "SELECT data::text FROM kram_definitions ORDER BY name COLLATE \"C\" LIMIT ?", limit)
                : query(c, WorkflowDefinition.class, "SELECT data::text FROM kram_definitions WHERE name COLLATE \"C\">? ORDER BY name COLLATE \"C\" LIMIT ?", after, limit));
    }
    @Override public List<WorkflowDraft> drafts(UUID after, int limit) {
        pageLimit(limit);
        return tx(c -> after == null
                ? query(c, WorkflowDraft.class, "SELECT data::text FROM kram_drafts ORDER BY id LIMIT ?", limit)
                : query(c, WorkflowDraft.class, "SELECT data::text FROM kram_drafts WHERE id>? ORDER BY id LIMIT ?", after, limit));
    }
    @Override public Optional<WorkflowDraft> draft(UUID id) {
        Objects.requireNonNull(id);
        return tx(c -> scalar(c, "SELECT data::text FROM kram_drafts WHERE id=?", id).map(s -> json.read(s, WorkflowDraft.class)));
    }
    @Override public boolean insertDraft(WorkflowDraft draft) {
        if (draft.version() != 0) throw new IllegalArgumentException("New draft must be version zero");
        return tx(c -> execute(c, "INSERT INTO kram_drafts(id,version,name,data) VALUES(?,?,?,?::jsonb) ON CONFLICT DO NOTHING",
                draft.id(), draft.version(), draft.name(), json.write(draft)) == 1);
    }
    @Override public boolean updateDraft(long expectedVersion, WorkflowDraft replacement) {
        if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE || replacement.version() != expectedVersion + 1) {
            throw new IllegalArgumentException("Draft version must increment");
        }
        return tx(c -> execute(c, "UPDATE kram_drafts SET version=?,name=?,data=?::jsonb WHERE id=? AND version=?",
                replacement.version(), replacement.name(), json.write(replacement), replacement.id(), expectedVersion) == 1);
    }
    @Override public boolean deleteDraft(UUID id, long expectedVersion) {
        Objects.requireNonNull(id);
        if (expectedVersion < 0) throw new IllegalArgumentException("Invalid expected draft version");
        return tx(c -> execute(c, "DELETE FROM kram_drafts WHERE id=? AND version=?", id, expectedVersion) == 1);
    }
    private static void pageLimit(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
    }
    @Override public List<DefinitionRevision> history(String name) {
        return tx(c -> history(c, name));
    }
    private List<DefinitionRevision> history(Connection c, String name) throws SQLException {
        return query(c, DefinitionRevision.class, "SELECT data::text FROM kram_definition_revisions WHERE name=? ORDER BY revision", name);
    }
    @Override public Optional<Workflow> find(UUID id) {
        return tx(c -> scalar(c, "SELECT data::text FROM kram_workflows WHERE id=?", id).map(s -> json.read(s, Workflow.class)));
    }

    @Override public boolean register(WorkflowDefinition definition, Actor actor, Instant now) {
        Objects.requireNonNull(definition);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(now);
        if (definition.revision() != 1) throw new IllegalArgumentException("First definition must be revision 1");
        return tx(c -> {
            familyLock(c, definition.name());
            if (definition(c, definition.name()).isPresent()) return false;
            register(c, definition, actor, now);
            return true;
        });
    }

    /** Caller holds the family lock and has checked that no current definition exists. */
    private void register(Connection c, WorkflowDefinition definition, Actor actor, Instant now) throws SQLException {
        if (definition.revision() != 1) throw new IllegalArgumentException("First definition must be revision 1");
        execute(c, "INSERT INTO kram_definitions VALUES(?,?,?::jsonb)", definition.name(), 1, json.write(definition));
        var revision = new DefinitionRevision(definition, null, actor, now);
        execute(c, "INSERT INTO kram_definition_revisions VALUES(?,?,?::jsonb)", definition.name(), 1, json.write(revision));
    }

    @Override public boolean insert(Workflow workflow) { return tx(c -> insert(c, workflow)); }
    @Override public WorkflowSubmission insertOnce(Workflow workflow, String idempotencyKey) {
        var actor = workflow.auditTrail().getFirst().actor();
        return tx(c -> {
            // Reserve the key before taking the family lock. The deferred FK is checked at commit,
            // so a failed insert frees the key and concurrent requests wait for the winner.
            int reserved = execute(c, """
                    INSERT INTO kram_submissions(actor_kind, actor_id, request_key, workflow_id, submitted_revision)
                    VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, actor.kind(), actor.id(), idempotencyKey, workflow.id(), workflow.definition().revision());
            if (reserved == 1) {
                if (!insert(c, workflow)) throw new IllegalStateException("Workflow id collision");
                return new WorkflowSubmission(workflow, true);
            }
            try (var statement = c.prepareStatement("""
                    SELECT w.data::text, r.data::text FROM kram_submissions s
                    JOIN kram_workflows w ON w.id=s.workflow_id
                    JOIN kram_definition_revisions r ON r.name=w.name AND r.revision=s.submitted_revision
                    WHERE s.actor_kind=? AND s.actor_id=? AND s.request_key=?
                    """)) {
                parameters(statement, actor.kind(), actor.id(), idempotencyKey);
                try (var row = statement.executeQuery()) {
                    if (!row.next()) throw new SQLException("Missing workflow submission");
                    var current = json.read(row.getString(1), Workflow.class);
                    var original = json.read(row.getString(2), DefinitionRevision.class).definition();
                    return WorkflowSubmission.existing(current, original, workflow.definition());
                }
            }
        });
    }

    private boolean insert(Connection c, Workflow workflow) throws SQLException {
        familyLock(c, workflow.definition().name());
        if (scalar(c, "SELECT id::text FROM kram_workflows WHERE id=?", workflow.id()).isPresent()) return false;
        var existing = definition(c, workflow.definition().name());
        if (existing.isEmpty()) {
            register(c, workflow.definition(), workflow.auditTrail().getFirst().actor(), workflow.createdAt());
        } else if (!existing.get().equals(workflow.definition())) throw new IllegalArgumentException("Submission requires the current definition; publish changes with a migration");
        execute(c, "INSERT INTO kram_workflows VALUES(?,?,?,?,?,?::jsonb)", workflow.id(), workflow.definition().name(),
                workflow.definition().revision(), workflow.version(), workflow.status().name(), json.write(workflow));
        append(c, null, workflow);
        return true;
    }

    @Override public boolean compareAndSet(long expected, Workflow next) { return compareAndSet(expected, next, ExecutionLimits.UNLIMITED); }
    @Override public boolean compareAndSet(long expected, Workflow next, ExecutionLimits limits) {
        if (next.version() <= expected) throw new IllegalArgumentException("Version must increase");
        return tx(c -> {
            // All capacity-increasing claims share this lock across definitions and server processes.
            if (!limits.equals(ExecutionLimits.UNLIMITED)) execute(c, "SELECT pg_advisory_xact_lock(12001,2)");
            familyLock(c, next.definition().name());
            var stored = scalar(c, "SELECT data::text FROM kram_workflows WHERE id=? FOR UPDATE", next.id());
            if (stored.isEmpty()) return false;
            var current = json.read(stored.get(), Workflow.class);
            if (current.version() != expected) return false;
            if (!current.definition().equals(next.definition())) throw new IllegalArgumentException("Definition changes require atomic publication");
            if (!limits.equals(ExecutionLimits.UNLIMITED)) {
                limits.requireCapacity(query(c, Workflow.class, "SELECT data::text FROM kram_workflows WHERE status IN ('RUNNING','COMPENSATING')"), next);
            }
            replace(c, current, next);
            return true;
        });
    }
    private void replace(Connection c, Workflow current, Workflow next) throws SQLException {
        if (next.auditTrail().size() < current.auditTrail().size()
                || !next.auditTrail().subList(0, current.auditTrail().size()).equals(current.auditTrail())) throw new IllegalArgumentException("Audit history is append-only");
        execute(c, "UPDATE kram_workflows SET revision=?,version=?,status=?,data=?::jsonb WHERE id=?", next.definition().revision(), next.version(), next.status().name(), json.write(next), next.id());
        append(c, current, next);
    }

    @Override public MigrationPreview preview(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan plan, Actor actor, Instant now) {
        return preview(previous, next, plan, PublicationMode.MIGRATE_ALL, actor, now);
    }
    @Override public MigrationPreview preview(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan plan, PublicationMode mode, Actor actor, Instant now) {
        Objects.requireNonNull(mode);
        return tx(c -> {
            // Inserts, claims, and publications take the same family lock. The preview therefore
            // observes one stable family without changing snapshots, audit, outbox, or catalog.
            familyLock(c, previous.name());
            if (definition(c, previous.name()).filter(previous::equals).isEmpty()) {
                throw new ConcurrentModificationException("Definition changed; refresh and retry preview");
            }
            var instances = mode == PublicationMode.KEEP_EXISTING ? List.<Workflow>of()
                    : query(c, Workflow.class, "SELECT data::text FROM kram_workflows WHERE name=? ORDER BY id", previous.name());
            return MigrationPreview.evaluatePublication(previous, next, plan, actor, now, instances, history(c, previous.name()));
        });
    }

    @Override public boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan plan, Actor actor, Instant now) {
        return publish(previous, next, plan, PublicationMode.MIGRATE_ALL, actor, now);
    }
    @Override public boolean publish(WorkflowDefinition previous, WorkflowDefinition next, MigrationPlan plan, PublicationMode mode, Actor actor, Instant now) {
        Objects.requireNonNull(mode);
        return tx(c -> {
            familyLock(c, previous.name());
            if (definition(c, previous.name()).filter(previous::equals).isEmpty()) return false;
            if (next.revision() != previous.revision() + 1) throw new IllegalArgumentException("Publication must create the next revision");
            plan.validate(previous, next);
            var revisions = new ArrayList<>(history(c, previous.name()));
            revisions.add(new DefinitionRevision(next, plan, actor, now));
            if (mode == PublicationMode.MIGRATE_ALL) {
                var originals = query(c, Workflow.class, "SELECT data::text FROM kram_workflows WHERE name=? ORDER BY id FOR UPDATE", previous.name());
                var migrated = originals.stream().map(w -> MigrationRoute.migrate(w, next, revisions, null, actor, now)).toList();
                for (int i = 0; i < originals.size(); i++) replace(c, originals.get(i), migrated.get(i));
            }
            execute(c, "UPDATE kram_definitions SET revision=?,data=?::jsonb WHERE name=?", next.revision(), json.write(next), next.name());
            execute(c, "INSERT INTO kram_definition_revisions VALUES(?,?,?::jsonb)", next.name(), next.revision(), json.write(new DefinitionRevision(next, plan, actor, now)));
            return true;
        });
    }

    @Override public MigrationPreview previewMigration(UUID id, int targetRevision, MigrationPlan direct, Actor actor, Instant now) {
        return tx(c -> {
            var current = migrationSource(c, id);
            var revisions = history(c, current.definition().name());
            return MigrationPreview.evaluateInstance(current, target(revisions, targetRevision, true), revisions, direct, actor, now);
        });
    }
    @Override public Workflow migrate(UUID id, long expectedVersion, int targetRevision, MigrationPlan direct, Actor actor, Instant now) {
        return tx(c -> {
            var current = migrationSource(c, id);
            if (current.version() != expectedVersion) throw new ConcurrentModificationException("Workflow changed; refresh and retry migration");
            var revisions = history(c, current.definition().name());
            var replacement = MigrationRoute.migrate(current, target(revisions, targetRevision, false), revisions, direct, actor, now);
            if (replacement != current) replace(c, current, replacement);
            return replacement;
        });
    }
    private Workflow migrationSource(Connection c, UUID id) throws SQLException {
        var name = scalar(c, "SELECT name FROM kram_workflows WHERE id=?", id)
                .orElseThrow(() -> new NoSuchElementException("Unknown workflow: " + id));
        familyLock(c, name);
        // Re-read after the lock: a command or publication may have committed while we waited.
        return json.read(scalar(c, "SELECT data::text FROM kram_workflows WHERE id=? FOR UPDATE", id)
                .orElseThrow(() -> new NoSuchElementException("Unknown workflow: " + id)), Workflow.class);
    }
    private static WorkflowDefinition target(List<DefinitionRevision> revisions, int revision, boolean allowLatest) {
        if (revision < 0 || revision == 0 && !allowLatest) throw new IllegalArgumentException("An explicit positive target revision is required");
        if (revision == 0) return revisions.getLast().definition();
        return revisions.stream().map(DefinitionRevision::definition).filter(definition -> definition.revision() == revision).findFirst()
                .orElseThrow(() -> new NoSuchElementException("Unknown target revision: " + revision));
    }

    private void append(Connection c, Workflow previous, Workflow next) throws SQLException {
        var lastHash = scalar(c, "SELECT event_hash FROM kram_workflow_events WHERE workflow_id=? ORDER BY sequence DESC LIMIT 1", next.id()).orElse("");
        int start = previous == null ? 0 : previous.auditTrail().size();
        for (var event : next.auditTrail().subList(start, next.auditTrail().size())) {
            var encoded = json.write(event);
            var digest = hash(lastHash + encoded);
            execute(c, "INSERT INTO kram_workflow_events VALUES(?,?,?,?,?,?::jsonb,?,?,?)", next.id(), event.sequence(), event.at(), event.action(), event.actor().id(), encoded, encoded, lastHash, digest);
            lastHash = digest;
        }
        var id = UUID.nameUUIDFromBytes((next.id() + "/" + next.version()).getBytes(StandardCharsets.UTF_8));
        var at = next.auditTrail().getLast().at();
        var event = new DispatchEvent(id, next.id(), next.version(), at);
        execute(c, "INSERT INTO kram_outbox(id,workflow_id,data,available_at) VALUES(?,?,?::jsonb,?) ON CONFLICT DO NOTHING", id, next.id(), json.write(event), at);
    }
    public boolean verifyAudit(UUID id) {
        return tx(c -> {
            var snapshot = scalar(c, "SELECT data::text FROM kram_workflows WHERE id=? FOR SHARE", id).map(value -> json.read(value, Workflow.class));
            if (snapshot.isEmpty()) return false;
            try (var statement = c.prepareStatement("SELECT canonical_data,previous_hash,event_hash,sequence,data::text FROM kram_workflow_events WHERE workflow_id=? ORDER BY sequence")) {
                parameters(statement, id);
                try (var events = statement.executeQuery()) {
                    String previous = ""; long sequence = 0;
                    while (events.next()) {
                        if (events.getLong(4) != ++sequence || sequence > snapshot.get().auditTrail().size() || !previous.equals(events.getString(2))
                                || !hash(previous + events.getString(1)).equals(events.getString(3))
                                || !json.read(events.getString(1), AuditEvent.class).equals(json.read(events.getString(5), AuditEvent.class))
                                || !json.read(events.getString(1), AuditEvent.class).equals(snapshot.get().auditTrail().get((int) sequence - 1))) return false;
                        previous = events.getString(3);
                    }
                    return sequence == snapshot.get().auditTrail().size();
                }
            }
        });
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override public List<Workflow> scanActive(UUID after, int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return tx(c -> query(c, Workflow.class, "SELECT data::text FROM kram_workflows WHERE status IN ('CREATED','RUNNING','COMPENSATING') AND (?::uuid IS NULL OR id>?::uuid) ORDER BY id LIMIT ?", after, after, limit));
    }

    @Override public List<Workflow> scanWorkflows(UUID after, int limit, String name, WorkflowStatus status) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return tx(c -> query(c, Workflow.class, "SELECT data::text FROM kram_workflows WHERE (?::uuid IS NULL OR id>?::uuid) AND (?::text IS NULL OR name=?) AND (?::text IS NULL OR status=?) ORDER BY id LIMIT ?",
                after, after, name, name, status == null ? null : status.name(), status == null ? null : status.name(), limit));
    }
    @Override public List<WorkflowSchedule> schedules(UUID after, int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return tx(c -> query(c, WorkflowSchedule.class, "SELECT data::text FROM kram_schedules WHERE (?::uuid IS NULL OR id>?::uuid) ORDER BY id LIMIT ?", after, after, limit));
    }

    @Override public List<OutboxDelivery> leaseOutbox(int limit, Duration duration, Instant now) {
        if (limit < 1 || limit > 1000 || duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("Invalid outbox lease");
        return tx(c -> {
            var leased = new ArrayList<OutboxDelivery>();
            try (var statement = c.prepareStatement("SELECT id,data::text,attempts FROM kram_outbox WHERE available_at<=? AND (token IS NULL OR expires_at<=?) ORDER BY available_at,id LIMIT ? FOR UPDATE SKIP LOCKED")) {
                parameters(statement, now, now, limit);
                try (var result = statement.executeQuery()) {
                    while (result.next()) {
                        var id = result.getObject(1, UUID.class); var token = UUID.randomUUID();
                        execute(c, "UPDATE kram_outbox SET token=?,expires_at=?,attempts=attempts+1 WHERE id=?", token, now.plus(duration), id);
                        leased.add(new OutboxDelivery(json.read(result.getString(2), DispatchEvent.class), token, now.plus(duration), result.getInt(3) + 1));
                    }
                }
            }
            return List.copyOf(leased);
        });
    }
    @Override public OutboxStats outboxStats() {
        return tx(c -> {
            try (var statement = c.prepareStatement("SELECT count(*), min((data->>'at')::timestamptz) FROM kram_outbox"); var result = statement.executeQuery()) {
                result.next(); var oldest = result.getTimestamp(2); return new OutboxStats(result.getLong(1), oldest == null ? null : oldest.toInstant());
            }
        });
    }
    @Override public boolean acknowledgeOutbox(UUID id, UUID token, Instant now) {
        return tx(c -> execute(c, "DELETE FROM kram_outbox WHERE id=? AND token=? AND expires_at>?", id, token, now) == 1);
    }
    @Override public boolean retryOutbox(UUID id, UUID token, Instant nextAt, String error, Instant now) {
        return tx(c -> execute(c, "UPDATE kram_outbox SET token=NULL,expires_at=NULL,available_at=?,last_error=? WHERE id=? AND token=? AND expires_at>?", nextAt, error, id, token, now) == 1);
    }
    @Override public boolean saveWorker(WorkerRegistration worker, long expectedGeneration) {
        return tx(c -> expectedGeneration == 0
                ? execute(c, "INSERT INTO kram_workers VALUES(?,?,?,?::jsonb) ON CONFLICT DO NOTHING", worker.id(), worker.generation(), worker.expiresAt(), json.write(worker)) == 1
                : execute(c, "UPDATE kram_workers SET generation=?,expires_at=?,data=?::jsonb WHERE id=? AND generation=?", worker.generation(), worker.expiresAt(), json.write(worker), worker.id(), expectedGeneration) == 1);
    }
    @Override public Optional<WorkerRegistration> worker(String id) { return tx(c -> scalar(c, "SELECT data::text FROM kram_workers WHERE id=?", id).map(s -> json.read(s, WorkerRegistration.class))); }
    @Override public List<WorkerRegistration> workers(Instant now) { return tx(c -> query(c, WorkerRegistration.class, "SELECT data::text FROM kram_workers WHERE expires_at>? ORDER BY id", now)); }
    @Override public boolean saveSchedule(WorkflowSchedule schedule, long expected) {
        if (schedule.version() != expected + 1) throw new IllegalArgumentException("Schedule version must increment");
        return tx(c -> expected == -1
                ? execute(c, "INSERT INTO kram_schedules VALUES(?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING", schedule.id(), schedule.version(), schedule.enabled(), schedule.nextAt(), json.write(schedule)) == 1
                : execute(c, "UPDATE kram_schedules SET version=?,enabled=?,next_at=?,data=?::jsonb WHERE id=? AND version=?", schedule.version(), schedule.enabled(), schedule.nextAt(), json.write(schedule), schedule.id(), expected) == 1);
    }
    @Override public Optional<WorkflowSchedule> schedule(UUID id) { return tx(c -> scalar(c, "SELECT data::text FROM kram_schedules WHERE id=?", id).map(s -> json.read(s, WorkflowSchedule.class))); }
    @Override public List<WorkflowSchedule> dueSchedules(Instant now, int limit) {
        return tx(c -> query(c, WorkflowSchedule.class, "SELECT data::text FROM kram_schedules WHERE enabled AND next_at<=? ORDER BY next_at,id LIMIT ?", now, limit));
    }
    @Override public boolean fireSchedule(WorkflowSchedule expected, WorkflowSchedule next, Workflow instance) {
        return tx(c -> {
            familyLock(c, expected.definitionName());
            var stored = scalar(c, "SELECT data::text FROM kram_schedules WHERE id=? FOR UPDATE", expected.id());
            if (stored.isEmpty() || !json.read(stored.get(), WorkflowSchedule.class).equals(expected)) return false;
            if (!insert(c, instance)) return false;
            execute(c, "UPDATE kram_schedules SET version=?,enabled=?,next_at=?,data=?::jsonb WHERE id=?", next.version(), next.enabled(), next.nextAt(), json.write(next), next.id());
            return true;
        });
    }
    @Override public boolean healthy() { try { return tx(c -> scalar(c, "SELECT 'ok'").isPresent()); } catch (RuntimeException failure) { return false; } }
}
