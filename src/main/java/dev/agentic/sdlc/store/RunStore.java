package dev.agentic.sdlc.store;

import dev.agentic.sdlc.graph.StageStatus;
import dev.agentic.sdlc.util.Json;
import dev.agentic.sdlc.util.Hashing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/**
 * Durable state, lineage and audit store (SQLite). Every state transition is
 * written here before the executor acts on it (write-ahead), which is what makes
 * runs resumable after a crash or safe-stop. The schema maps 1:1 to Postgres.
 */
public final class RunStore implements AutoCloseable {

    private final Connection conn;

    /**
     * Opens (or creates) the SQLite database and applies the schema.
     *
     * @param dbFile database file, usually {@code runs/sdlc.db}
     */
    public RunStore(Path dbFile) {
        try {
            Files.createDirectories(dbFile.toAbsolutePath().getParent());
            conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA busy_timeout=5000");
                st.execute("PRAGMA foreign_keys=ON");
            }
            migrate();
        } catch (Exception e) {
            throw new IllegalStateException("cannot open run store " + dbFile, e);
        }
    }

    /**
     * Creates the tables (runs, stage_runs, attempts, artifacts, decisions, approvals, events, llm_calls) if missing.
     *
     * @throws SQLException on a schema error
     */
    private void migrate() throws SQLException {
        String[] ddl = {
            """
            CREATE TABLE IF NOT EXISTS runs(
              id TEXT PRIMARY KEY, scenario TEXT NOT NULL, requirement TEXT NOT NULL,
              requirement_rev INTEGER NOT NULL DEFAULT 0, clarifications TEXT NOT NULL DEFAULT '{}',
              status TEXT NOT NULL, mode TEXT NOT NULL, workspace TEXT NOT NULL, base_commit TEXT,
              auto_approve TEXT NOT NULL DEFAULT 'none', stop_requested INTEGER NOT NULL DEFAULT 0,
              created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, completed_at INTEGER)""",
            """
            CREATE TABLE IF NOT EXISTS stage_runs(
              run_id TEXT NOT NULL REFERENCES runs(id), stage TEXT NOT NULL, status TEXT NOT NULL,
              attempts INTEGER NOT NULL DEFAULT 0, pre_checkpoint TEXT, post_checkpoint TEXT,
              artifact_hash TEXT, risk TEXT, feedback TEXT, last_error TEXT,
              started_at INTEGER, ended_at INTEGER, PRIMARY KEY(run_id, stage))""",
            """
            CREATE TABLE IF NOT EXISTS attempts(
              id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, stage TEXT NOT NULL,
              attempt INTEGER NOT NULL, outcome TEXT NOT NULL, detail TEXT,
              started_at INTEGER NOT NULL, ended_at INTEGER NOT NULL)""",
            """
            CREATE TABLE IF NOT EXISTS artifacts(
              id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, stage TEXT NOT NULL,
              hash TEXT NOT NULL, type TEXT NOT NULL, body TEXT NOT NULL, derived_from TEXT NOT NULL,
              created_at INTEGER NOT NULL)""",
            """
            CREATE TABLE IF NOT EXISTS decisions(
              id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, stage TEXT NOT NULL,
              artifact_hash TEXT NOT NULL, decision_id TEXT, body TEXT NOT NULL)""",
            """
            CREATE TABLE IF NOT EXISTS approvals(
              id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, stage TEXT NOT NULL,
              artifact_hash TEXT, risk TEXT NOT NULL, reasons TEXT NOT NULL, status TEXT NOT NULL,
              requested_at INTEGER NOT NULL, decided_at INTEGER, approver TEXT, note TEXT)""",
            """
            CREATE TABLE IF NOT EXISTS events(
              seq INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, ts INTEGER NOT NULL,
              type TEXT NOT NULL, stage TEXT, payload TEXT NOT NULL, prev_hash TEXT NOT NULL, hash TEXT NOT NULL)""",
            """
            CREATE TABLE IF NOT EXISTS llm_calls(
              id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL, stage TEXT NOT NULL,
              provider TEXT NOT NULL, model TEXT, input_tokens INTEGER, output_tokens INTEGER,
              latency_ms INTEGER, outcome TEXT NOT NULL, ts INTEGER NOT NULL)""",
            "CREATE INDEX IF NOT EXISTS ix_events_run ON events(run_id, seq)",
            "CREATE INDEX IF NOT EXISTS ix_artifacts_run ON artifacts(run_id, stage)"
        };
        try (Statement st = conn.createStatement()) {
            for (String d : ddl) st.execute(d);
        }
    }

    // ------------------------------------------------------------------ runs

    /** One run: its requirement (with revision and clarifications), status, mode, workspace and timestamps. */
    public record RunRow(String id, String scenario, String requirement, int requirementRev,
                         Map<String, String> clarifications, String status, String mode, String workspace,
                         String baseCommit, String autoApprove, boolean stopRequested,
                         long createdAt, long updatedAt, Long completedAt) {}

    /**
     * @param id          run id
     * @param scenario    scenario name
     * @param requirement requirement text
     * @param mode        run mode, e.g. {@code fixture} or {@code openai:gpt-6.2-sol}
     * @param workspace   workspace path
     * @param autoApprove auto-approve ceiling
     * @param stages      stage ids; each starts PENDING
     */
    public synchronized void createRun(String id, String scenario, String requirement, String mode,
                                       String workspace, String autoApprove, List<String> stages) {
        long now = System.currentTimeMillis();
        exec("INSERT INTO runs(id,scenario,requirement,status,mode,workspace,auto_approve,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
                id, scenario, requirement, "RUNNING", mode, workspace, autoApprove, now, now);
        for (String s : stages) {
            exec("INSERT INTO stage_runs(run_id,stage,status) VALUES(?,?,?)", id, s, StageStatus.PENDING.name());
        }
    }

    /**
     * @param id run id
     * @return the run, if it exists
     */
    public synchronized Optional<RunRow> run(String id) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM runs WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(toRun(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param id run id
     * @return the run
     * @throws java.util.NoSuchElementException if it does not exist
     */
    public RunRow requireRun(String id) {
        return run(id).orElseThrow(() -> new IllegalArgumentException("no such run: " + id));
    }

    /** @return all runs, newest first */
    public synchronized List<RunRow> runs() {
        List<RunRow> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM runs ORDER BY created_at")) {
            while (rs.next()) out.add(toRun(rs));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    /**
     * @param rs result set positioned on a runs row
     * @return the mapped row
     * @throws SQLException on a read error
     */
    @SuppressWarnings("unchecked")
    private RunRow toRun(ResultSet rs) throws SQLException {
        long completed = rs.getLong("completed_at");
        Long completedAt = rs.wasNull() ? null : completed;
        return new RunRow(rs.getString("id"), rs.getString("scenario"), rs.getString("requirement"),
                rs.getInt("requirement_rev"), Json.read(rs.getString("clarifications"), Map.class),
                rs.getString("status"), rs.getString("mode"), rs.getString("workspace"),
                rs.getString("base_commit"), rs.getString("auto_approve"), rs.getInt("stop_requested") == 1,
                rs.getLong("created_at"), rs.getLong("updated_at"), completedAt);
    }

    /**
     * @param id     run id
     * @param status new run status, e.g. RUNNING, AWAITING_HUMAN, COMPLETED
     */
    public synchronized void setRunStatus(String id, String status) {
        long now = System.currentTimeMillis();
        boolean terminal = status.equals("COMPLETED") || status.equals("FAILED");
        exec("UPDATE runs SET status=?, updated_at=?, completed_at=CASE WHEN ? THEN ? ELSE completed_at END WHERE id=?",
                status, now, terminal ? 1 : 0, now, id);
    }

    /**
     * @param id     run id
     * @param commit workspace baseline commit
     */
    public synchronized void setBaseCommit(String id, String commit) {
        exec("UPDATE runs SET base_commit=? WHERE id=?", commit, id);
    }

    /**
     * @param id   run id
     * @param stop true to ask the run to safe-stop at its next safe point
     */
    public synchronized void setStopRequested(String id, boolean stop) {
        exec("UPDATE runs SET stop_requested=?, updated_at=? WHERE id=?", stop ? 1 : 0, System.currentTimeMillis(), id);
    }

    /**
     * @param id   run id
     * @param mode new run mode ({@code provider[:model]}); later model calls and resumes use it
     */
    public synchronized void setMode(String id, String mode) {
        exec("UPDATE runs SET mode=?, updated_at=? WHERE id=?", mode, System.currentTimeMillis(), id);
    }

    /**
     * @param id    run id
     * @param level highest risk approved without a human
     */
    public synchronized void setAutoApprove(String id, String level) {
        exec("UPDATE runs SET auto_approve=? WHERE id=?", level, id);
    }

    /**
     * Replaces the requirement text and bumps its revision (dynamic re-planning).
     *
     * @param id          run id
     * @param requirement new requirement text
     */
    public synchronized void amendRequirement(String id, String requirement) {
        exec("UPDATE runs SET requirement=?, requirement_rev=requirement_rev+1, updated_at=? WHERE id=?",
                requirement, System.currentTimeMillis(), id);
    }

    /**
     * Merges human answers into the run and bumps the requirement revision.
     *
     * @param id      run id
     * @param answers answers keyed by question id
     */
    public synchronized void addClarifications(String id, Map<String, String> answers) {
        Map<String, String> merged = new TreeMap<>(requireRun(id).clarifications());
        merged.putAll(answers);
        exec("UPDATE runs SET clarifications=?, requirement_rev=requirement_rev+1, updated_at=? WHERE id=?",
                Json.write(merged), System.currentTimeMillis(), id);
    }

    // ------------------------------------------------------------ stage runs

    /**
     * The current state of one stage in a run: status, attempts, checkpoints, latest artifact, risk, feedback and error.
     */
    public record StageRow(String stage, StageStatus status, int attempts, String preCheckpoint,
                           String postCheckpoint, String artifactHash, String risk, String feedback,
                           String lastError, Long startedAt, Long endedAt) {}

    /**
     * @param runId run id
     * @return every stage's state, keyed by stage id
     */
    public synchronized Map<String, StageRow> stages(String runId) {
        Map<String, StageRow> out = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM stage_runs WHERE run_id=?")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long st = rs.getLong("started_at");
                    Long started = rs.wasNull() ? null : st;
                    long en = rs.getLong("ended_at");
                    Long ended = rs.wasNull() ? null : en;
                    out.put(rs.getString("stage"), new StageRow(rs.getString("stage"),
                            StageStatus.valueOf(rs.getString("status")), rs.getInt("attempts"),
                            rs.getString("pre_checkpoint"), rs.getString("post_checkpoint"),
                            rs.getString("artifact_hash"), rs.getString("risk"), rs.getString("feedback"),
                            rs.getString("last_error"), started, ended));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    /**
     * @param runId run id
     * @param stage stage id
     * @return that stage's state
     */
    public StageRow stage(String runId, String stage) {
        return stages(runId).get(stage);
    }

    /**
     * @param runId  run id
     * @param stage  stage id
     * @param status new status (also stamps start or end time)
     */
    public synchronized void setStageStatus(String runId, String stage, StageStatus status) {
        long now = System.currentTimeMillis();
        String timeCol = status == StageStatus.RUNNING ? "started_at" : "ended_at";
        exec("UPDATE stage_runs SET status=?, " + timeCol + "=? WHERE run_id=? AND stage=?", status.name(), now, runId, stage);
    }

    /**
     * @param runId run id
     * @param stage stage id
     * @param delta change to the attempt counter (negative to refund an attempt)
     */
    public synchronized void addAttempts(String runId, String stage, int delta) {
        exec("UPDATE stage_runs SET attempts=MAX(0, attempts+?) WHERE run_id=? AND stage=?", delta, runId, stage);
    }

    /**
     * @param runId run id
     * @param stage stage id whose retry budget is restored
     */
    public synchronized void resetAttempts(String runId, String stage) {
        exec("UPDATE stage_runs SET attempts=0 WHERE run_id=? AND stage=?", runId, stage);
    }

    /**
     * @param runId run id
     * @param stage stage id
     * @param pre   workspace commit before the stage ran
     * @param post  commit after it succeeded
     */
    public synchronized void setCheckpoints(String runId, String stage, String pre, String post) {
        exec("UPDATE stage_runs SET pre_checkpoint=COALESCE(?, pre_checkpoint), post_checkpoint=? WHERE run_id=? AND stage=?",
                pre, post, runId, stage);
    }

    /**
     * @param runId        run id
     * @param stage        stage id
     * @param artifactHash hash of the stage's latest artifact
     * @param risk         assessed risk
     */
    public synchronized void setStageOutput(String runId, String stage, String artifactHash, String risk) {
        exec("UPDATE stage_runs SET artifact_hash=?, risk=? WHERE run_id=? AND stage=?", artifactHash, risk, runId, stage);
    }

    /**
     * @param runId    run id
     * @param stage    stage id
     * @param feedback text given to the agent on its next attempt, or {@code null}
     */
    public synchronized void setFeedback(String runId, String stage, String feedback) {
        exec("UPDATE stage_runs SET feedback=? WHERE run_id=? AND stage=?", feedback, runId, stage);
    }

    /**
     * @param runId run id
     * @param stage stage id
     * @param error last failure message
     */
    public synchronized void setLastError(String runId, String stage, String error) {
        exec("UPDATE stage_runs SET last_error=? WHERE run_id=? AND stage=?", error, runId, stage);
    }

    /**
     * @param runId     run id
     * @param stage     stage id
     * @param attempt   attempt number
     * @param outcome   e.g. SUCCEEDED, GATE_FAILED, ERROR, NEEDS_INPUT
     * @param detail    reasons or output (JSON)
     * @param startedAt start time (epoch ms)
     * @param endedAt   end time (epoch ms)
     */
    public synchronized void recordAttempt(String runId, String stage, int attempt, String outcome, String detail,
                                           long startedAt, long endedAt) {
        exec("INSERT INTO attempts(run_id,stage,attempt,outcome,detail,started_at,ended_at) VALUES(?,?,?,?,?,?,?)",
                runId, stage, attempt, outcome, detail, startedAt, endedAt);
    }

    /** One stage attempt and its outcome. */
    public record AttemptRow(String stage, int attempt, String outcome, String detail, long startedAt, long endedAt) {}

    /**
     * @param runId run id
     * @return every attempt of every stage, in order
     */
    public synchronized List<AttemptRow> attempts(String runId) {
        List<AttemptRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM attempts WHERE run_id=? ORDER BY id")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new AttemptRow(rs.getString("stage"), rs.getInt("attempt"),
                        rs.getString("outcome"), rs.getString("detail"), rs.getLong("started_at"), rs.getLong("ended_at")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // ------------------------------------------------------------- artifacts

    /**
     * Stores an artifact under the SHA-256 of its canonical JSON. Artifacts are never overwritten; each version is a new row.
     *
     * @param runId       run id
     * @param stage       producing stage
     * @param artifact    the typed artifact
     * @param derivedFrom {@code stage:hash} of the upstream artifacts it was built from
     * @return the content hash
     */
    public synchronized String saveArtifact(String runId, String stage, Object artifact, List<String> derivedFrom) {
        String body = Json.writeCanonical(artifact);
        String hash = Hashing.sha256(body);
        exec("INSERT INTO artifacts(run_id,stage,hash,type,body,derived_from,created_at) VALUES(?,?,?,?,?,?,?)",
                runId, stage, hash, artifact.getClass().getSimpleName(), body, Json.write(derivedFrom), System.currentTimeMillis());
        return hash;
    }

    /**
     * @param runId run id
     * @param hash  content hash, may be {@code null}
     * @param type  artifact record class
     * @param <T>   artifact type
     * @return the artifact, if found
     */
    public synchronized <T> Optional<T> artifact(String runId, String hash, Class<T> type) {
        if (hash == null) return Optional.empty();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT body FROM artifacts WHERE run_id=? AND hash=? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, runId);
            ps.setString(2, hash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(Json.read(rs.getString(1), type)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Raw canonical JSON of an artifact, for the web UI. */
    public synchronized Optional<String> artifactJson(String runId, String hash) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT body FROM artifacts WHERE run_id=? AND hash=? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, runId);
            ps.setString(2, hash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Artifact metadata for lineage views. */
    public record ArtifactRow(String stage, String hash, String type, String derivedFrom, long createdAt) {}

    /**
     * @param runId run id
     * @return every artifact version, oldest first
     */
    public synchronized List<ArtifactRow> artifactHistory(String runId) {
        List<ArtifactRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM artifacts WHERE run_id=? ORDER BY id")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new ArtifactRow(rs.getString("stage"), rs.getString("hash"),
                        rs.getString("type"), rs.getString("derived_from"), rs.getLong("created_at")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    /**
     * @param runId        run id
     * @param stage        stage that made it
     * @param artifactHash artifact it belongs to
     * @param decisionId   decision id
     * @param decision     the decision record
     */
    public synchronized void saveDecision(String runId, String stage, String artifactHash, String decisionId, Object decision) {
        exec("INSERT INTO decisions(run_id,stage,artifact_hash,decision_id,body) VALUES(?,?,?,?,?)",
                runId, stage, artifactHash, decisionId, Json.write(decision));
    }

    /** A stored decision with the artifact it belongs to. */
    public record DecisionRow(String stage, String artifactHash, String decisionId, String body) {}

    /**
     * @param runId run id
     * @return all decisions, in order
     */
    public synchronized List<DecisionRow> decisions(String runId) {
        List<DecisionRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM decisions WHERE run_id=? ORDER BY id")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new DecisionRow(rs.getString("stage"), rs.getString("artifact_hash"),
                        rs.getString("decision_id"), rs.getString("body")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // ------------------------------------------------------------- approvals

    /** One approval request and how it was decided (PENDING, APPROVED, REJECTED, or VOID once its artifact is superseded). */
    public record ApprovalRow(long id, String stage, String artifactHash, String risk, String reasons, String status,
                              long requestedAt, Long decidedAt, String approver, String note) {}

    /**
     * @param runId        run id
     * @param stage        stage waiting for approval
     * @param artifactHash the exact artifact being approved
     * @param risk         assessed risk
     * @param reasons      why approval is needed
     * @return the approval id
     */
    public synchronized long requestApproval(String runId, String stage, String artifactHash, String risk, List<String> reasons) {
        exec("INSERT INTO approvals(run_id,stage,artifact_hash,risk,reasons,status,requested_at) VALUES(?,?,?,?,?,?,?)",
                runId, stage, artifactHash, risk, Json.write(reasons), "PENDING", System.currentTimeMillis());
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Records the decision on the stage's pending approval.
     *
     * @param runId    run id
     * @param stage    stage id
     * @param status   APPROVED or REJECTED
     * @param approver who decided
     * @param note     approver's note
     */
    public synchronized void decideApproval(String runId, String stage, String status, String approver, String note) {
        exec("UPDATE approvals SET status=?, decided_at=?, approver=?, note=? WHERE run_id=? AND stage=? AND status='PENDING'",
                status, System.currentTimeMillis(), approver, note, runId, stage);
    }

    /** Approvals given for artifacts that are now stale are void (governance survives re-planning). */
    public synchronized int voidApprovals(String runId, String stage) {
        return execCount("UPDATE approvals SET status='VOID', decided_at=COALESCE(decided_at, ?) WHERE run_id=? AND stage=? AND status IN ('PENDING','APPROVED')",
                System.currentTimeMillis(), runId, stage);
    }

    /**
     * @param runId run id
     * @return all approvals, in order
     */
    public synchronized List<ApprovalRow> approvals(String runId) {
        List<ApprovalRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM approvals WHERE run_id=? ORDER BY id")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long d = rs.getLong("decided_at");
                    Long decided = rs.wasNull() ? null : d;
                    out.add(new ApprovalRow(rs.getLong("id"), rs.getString("stage"), rs.getString("artifact_hash"),
                            rs.getString("risk"), rs.getString("reasons"), rs.getString("status"),
                            rs.getLong("requested_at"), decided, rs.getString("approver"), rs.getString("note")));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // ---------------------------------------------------------------- events

    /** Append-only, hash-chained audit log. */
    public synchronized void event(String runId, String type, String stage, Map<String, ?> payload) {
        String prev = lastEventHash();
        long ts = System.currentTimeMillis();
        String body = Json.writeCanonical(payload == null ? Map.of() : payload);
        String hash = Hashing.sha256(prev + "|" + runId + "|" + ts + "|" + type + "|" + stage + "|" + body);
        exec("INSERT INTO events(run_id,ts,type,stage,payload,prev_hash,hash) VALUES(?,?,?,?,?,?,?)",
                runId, ts, type, stage, body, prev, hash);
    }

    /** @return the hash of the newest event, or {@code GENESIS} for an empty log */
    private String lastEventHash() {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT hash FROM events ORDER BY seq DESC LIMIT 1")) {
            return rs.next() ? rs.getString(1) : "GENESIS";
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One audit-log entry with its hash-chain links. */
    public record EventRow(long seq, String runId, long ts, String type, String stage, String payload, String prevHash, String hash) {}

    /**
     * @param runId run id
     * @return the run's events in order
     */
    public synchronized List<EventRow> events(String runId) {
        List<EventRow> out = new ArrayList<>();
        String sql = runId == null ? "SELECT * FROM events ORDER BY seq" : "SELECT * FROM events WHERE run_id=? ORDER BY seq";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (runId != null) ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new EventRow(rs.getLong("seq"), rs.getString("run_id"), rs.getLong("ts"),
                        rs.getString("type"), rs.getString("stage"), rs.getString("payload"),
                        rs.getString("prev_hash"), rs.getString("hash")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    /** Re-computes the whole chain; returns the first broken sequence number, or -1 if intact. */
    public synchronized long verifyAuditChain() {
        String prev = "GENESIS";
        for (EventRow e : events(null)) {
            String expect = Hashing.sha256(prev + "|" + e.runId() + "|" + e.ts() + "|" + e.type() + "|" + e.stage() + "|" + e.payload());
            if (!e.prevHash().equals(prev) || !e.hash().equals(expect)) return e.seq();
            prev = e.hash();
        }
        return -1;
    }

    // ------------------------------------------------------------- llm calls

    /**
     * Logs one model call (success or failure).
     *
     * @param runId     run id
     * @param stage     stage id
     * @param provider  provider label
     * @param model     model id, {@code null} on failure
     * @param in        input tokens
     * @param out       output tokens
     * @param latencyMs call duration
     * @param outcome   OK or the failure kind
     */
    public synchronized void llmCall(String runId, String stage, String provider, String model, long in, long out,
                                     long latencyMs, String outcome) {
        exec("INSERT INTO llm_calls(run_id,stage,provider,model,input_tokens,output_tokens,latency_ms,outcome,ts) VALUES(?,?,?,?,?,?,?,?,?)",
                runId, stage, provider, model, in, out, latencyMs, outcome, System.currentTimeMillis());
    }

    /** One logged model call. */
    public record LlmCallRow(String stage, String provider, String model, long inputTokens, long outputTokens,
                             long latencyMs, String outcome) {}

    /**
     * @param runId run id
     * @return the run's model calls, in order
     */
    public synchronized List<LlmCallRow> llmCalls(String runId) {
        List<LlmCallRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM llm_calls WHERE run_id=? ORDER BY id")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new LlmCallRow(rs.getString("stage"), rs.getString("provider"),
                        rs.getString("model"), rs.getLong("input_tokens"), rs.getLong("output_tokens"),
                        rs.getLong("latency_ms"), rs.getString("outcome")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // --------------------------------------------------------------- helpers

    /**
     * @param sql  statement with {@code ?} placeholders
     * @param args bound values
     */
    private void exec(String sql, Object... args) {
        execCount(sql, args);
    }

    /**
     * @param sql  statement with {@code ?} placeholders
     * @param args bound values
     * @return rows affected
     */
    private int execCount(String sql, Object... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("SQL failed: " + sql, e);
        }
    }

    /** Closes the database connection. */
    @Override
    public synchronized void close() {
        try {
            conn.close();
        } catch (SQLException ignored) {
            // closing; nothing actionable
        }
    }
}
