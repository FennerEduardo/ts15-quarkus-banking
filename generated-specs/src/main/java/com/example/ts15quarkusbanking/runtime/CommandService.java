package com.example.ts15quarkusbanking.runtime;

import com.example.ts15quarkusbanking.domain.PaymentExecutionAggregate;
import com.example.ts15quarkusbanking.domain.PaymentExecutionCommand;
import com.example.ts15quarkusbanking.domain.PaymentExecutionDomainEvent;
import com.example.ts15quarkusbanking.domain.PaymentExecutionState;
import com.example.ts15quarkusbanking.domain.DomainValidationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Executes a command in one transaction: idempotency claim, aggregate load (FOR UPDATE), domain
 * logic, aggregate save and outbox insert. A domain error rolls back everything.
 */
public class CommandService {
    /** Aggregate type used when a request does not name one. */
    public static final String DEFAULT_AGGREGATE = "PaymentExecution";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private static final ObjectMapper CANONICAL = new ObjectMapper().findAndRegisterModules()
        .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /**
     * 3.8.0 PD-02: the fingerprint of a command's body (keys sorted), kept with its Idempotency-Key. The same key with
     * another body is refused (key-reused, 422) instead of answering the first request's result.
     */
    static String bodyFingerprint(Map<String, Object> payload) {
        try {
            byte[] canonical = CANONICAL.writeValueAsBytes(payload == null ? Map.of() : payload);
            byte[] sum = java.security.MessageDigest.getInstance("SHA-256").digest(canonical);
            return java.util.HexFormat.of().formatHex(sum).substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The fields an aggregate's commands wrote (its data column), as a map: empty when there are none or they do not parse. */
    static Map<String, Object> parseData(String json) {
        try {
            return json == null || json.isBlank() ? new LinkedHashMap<>() : JSON.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * aggregateType: the feature's aggregate (e.g. "PaymentExecution"); null means DEFAULT_AGGREGATE. caller: the roles and
     * permissions of the token, checked against the command's contract when given.
     */
    public record Request(String tenantId, String aggregateId, String command, Map<String, Object> payload, String idempotencyKey, String traceparent, String aggregateType, Contracts.Caller caller) {
        public Request(String tenantId, String aggregateId, String command, Map<String, Object> payload, String idempotencyKey, String traceparent, String aggregateType) {
            this(tenantId, aggregateId, command, payload, idempotencyKey, traceparent, aggregateType, null);
        }

        public Request(String tenantId, String aggregateId, String command, Map<String, Object> payload, String idempotencyKey, String traceparent) {
            this(tenantId, aggregateId, command, payload, idempotencyKey, traceparent, null, null);
        }

        public Request(String tenantId, String aggregateId, String command, Map<String, Object> payload) {
            this(tenantId, aggregateId, command, payload, null, null, null, null);
        }

        public Request(String tenantId, String aggregateId, String command) {
            this(tenantId, aggregateId, command, Map.of(), null, null, null, null);
        }

        String type() {
            return aggregateType == null || aggregateType.isBlank() ? DEFAULT_AGGREGATE : aggregateType;
        }
    }

    /** The result of running a command on an aggregate: its new state and the recorded event. */
    private record Applied(String state, long version, String eventType, long eventVersion, Object event) {}

    public record Result(String status, String aggregateId, String eventType, Long version) {}

    public record Snapshot(String state, long version) {}

    /** A page of the reads: each item has id, state, version and the fields its commands wrote. */
    public record ListResult(List<Map<String, Object>> items, int page, int size, long total) {}

    private static final java.util.regex.Pattern FIELD = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final ConnectionFactory connections;
    private final String s;

    public CommandService(ConnectionFactory connections, String schema) {
        this.connections = connections;
        this.s = Schema.name(schema);
    }

    /**
     * Runs a command and records its RED metrics (K-11): ghk.commands (count, by aggregate.type, command and outcome:
     * created, replayed, in_progress, rejected, forbidden, not_found, error) and ghk.command.duration (seconds).
     */
    /** 3.8.0 S-07: an Idempotency-Key replays only the same command on the same aggregate. */
    private static Request scoped(Request r) {
        if (r.idempotencyKey() == null || r.idempotencyKey().isBlank()) return r;
        return new Request(r.tenantId(), r.aggregateId(), r.command(), r.payload(), r.type() + "|" + r.aggregateId() + "|" + r.command() + "|" + r.idempotencyKey(), r.traceparent(), r.aggregateType(), r.caller());
    }

    public Result handle(Request request) throws SQLException {
        long started = System.nanoTime();
        String outcome = "error";
        try {
            Result result = run(scoped(request));
            outcome = result.status().replace('-', '_');
            return result;
        } catch (Contracts.ForbiddenException e) {
            outcome = "forbidden";
            throw e;
        } catch (Contracts.NotFoundException e) {
            outcome = "not_found";
            throw e;
        } catch (DomainValidationException | Contracts.FieldValidationException e) {
            outcome = "rejected";
            throw e;
        } finally {
            io.opentelemetry.api.common.Attributes attributes = io.opentelemetry.api.common.Attributes.builder()
                .put("aggregate.type", request.type()).put("command", request.command()).put("outcome", outcome).build();
            io.opentelemetry.api.metrics.Meter meter = io.opentelemetry.api.GlobalOpenTelemetry.getMeter("ghk.runtime");
            meter.counterBuilder("ghk.commands").setUnit("{command}").setDescription("Commands handled, by aggregate type, command and outcome").build().add(1, attributes);
            meter.histogramBuilder("ghk.command.duration").setUnit("s").setDescription("Time to handle a command")
                .setExplicitBucketBoundariesAdvice(List.of(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0)).build().record((System.nanoTime() - started) / 1e9, attributes);
        }
    }

    private Result run(Request request) throws SQLException {
        if (request.tenantId() == null || request.tenantId().isBlank()) throw new DomainValidationException("tenantId is required");
        Contracts.OperationContract op = Contracts.command(request.type(), request.command());
        Contracts.authorize(op, request.caller(), request.type() + "." + request.command());
        // Fields starting with _ belong to the service (the identity's password hash): a command never writes them.
        Map<String, Object> payload = new LinkedHashMap<>();
        if (request.payload() != null) request.payload().forEach((k, v) -> { if (!k.startsWith("_")) payload.put(k, v); });
        Contracts.validate(op, payload);
        Contracts.normalizeMoney(op, payload);
        Request req = new Request(request.tenantId(), request.aggregateId(), request.command(), payload, request.idempotencyKey(), request.traceparent(), request.aggregateType(), request.caller());
        Context parent = Telemetry.contextFrom(req.traceparent());
        Span span = Telemetry.tracer().spanBuilder("PaymentExecution." + req.command()).setParent(parent).setSpanKind(SpanKind.INTERNAL)
            .setAttribute("tenant.id", req.tenantId()).setAttribute("aggregate.id", req.aggregateId()).startSpan();
        try (Connection conn = connections.open()) {
            conn.setAutoCommit(false);
            try {
                Result result = execute(conn, req, Telemetry.traceparentOf(parent, span));
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException | RuntimeException e) {
            span.recordException(e);
            span.setStatus(StatusCode.ERROR, e.getMessage());
            throw e;
        } finally {
            span.end();
        }
    }

    private Result execute(Connection conn, Request req, String traceparent) throws SQLException {
        String key = req.idempotencyKey();
        if (key != null) {
            // 3.8.0 PD-02: the body's fingerprint goes in a row of its own (<key>#body); the response keeps its shape.
            String body = bodyFingerprint(req.payload());
            if (update(conn, "INSERT INTO " + s + ".ghk_idempotency (tenant_id, key, status) VALUES (?, ?, 'PROCESSING') ON CONFLICT DO NOTHING", req.tenantId(), key) == 0) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT status, response FROM " + s + ".ghk_idempotency WHERE tenant_id = ? AND key = ?")) {
                    ps.setString(1, req.tenantId());
                    ps.setString(2, key + "#body");
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && !body.equals(rs.getString(1))) return new Result("key-reused", req.aggregateId(), null, null);
                    }
                    ps.setString(2, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && "COMPLETED".equals(rs.getString(1))) {
                            Result stored = readJson(rs.getString(2));
                            return new Result("replayed", stored.aggregateId(), stored.eventType(), stored.version());
                        }
                    }
                }
                return new Result("in-progress", req.aggregateId(), null, null);
            }
            update(conn, "INSERT INTO " + s + ".ghk_idempotency (tenant_id, key, status) VALUES (?, ?, ?)", req.tenantId(), key + "#body", body);
        }
        String type = req.type();
        String state = null;
        long version = 0;
        String dataJson = "{}";
        String ownerId = null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT state, version, data, owner_id FROM " + s + ".ghk_aggregates WHERE tenant_id = ? AND aggregate_type = ? AND id = ? FOR UPDATE")) {
            ps.setString(1, req.tenantId());
            ps.setString(2, type);
            ps.setString(3, req.aggregateId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    state = rs.getString(1);
                    version = rs.getLong(2);
                    dataJson = rs.getString(3);
                    ownerId = rs.getString(4);
                }
            }
        }
        // BOLA: another owner's aggregate does not exist for this caller (404, not 403: its existence is not revealed).
        String scope = Contracts.ownerScope(type, req.caller());
        boolean limited = !Contracts.ANY_OWNER.equals(scope);
        if (state != null && limited && (scope == null || !scope.equals(ownerId))) throw new Contracts.NotFoundException(type + " " + req.aggregateId() + " was not found");
        if (state == null && limited && scope == null) throw new Contracts.ForbiddenException(type + " needs a token with a subject (sub) to own what it creates");
        // Secrets (a password, a reset token) are validated, never stored: not in the read model, not in the event.
        Map<String, Object> payload = new LinkedHashMap<>();
        if (req.payload() != null) req.payload().forEach((k, v) -> { if (!Contracts.SECRET.matcher(k).matches() && !Contracts.isSensitive(type, k)) payload.put(k, v); });
        Applied applied = switch (type) {
            case "PaymentExecution" -> applyPaymentExecution(req.aggregateId(), state, version, req.command(), payload);
            default -> throw new DomainValidationException("Unknown aggregate type " + type);
        };
        // The read model: the fields the commands wrote, the last value of each.
        Map<String, Object> data = parseData(dataJson);
        data.putAll(payload);
        // The owner is set once, when the aggregate is created: the caller, or the payload's owner field when a bypass
        // role (a teller) creates it for a customer. Its field in the read model always names it.
        Contracts.AggregateContract contract = Contracts.ALL.get(type);
        String ownerField = contract == null ? null : contract.owner();
        String owner = ownerId;
        if (state == null && ownerField != null) {
            Object given = payload.get(ownerField);
            owner = limited ? scope : given != null && !"".equals(given) ? String.valueOf(given) : req.caller() == null ? null : req.caller().subject();
        }
        if (ownerField != null && owner != null) data.put(ownerField, owner);
        Contracts.OperationContract op = Contracts.command(type, req.command());
        update(conn, "INSERT INTO " + s + ".ghk_aggregates (tenant_id, aggregate_type, id, state, version, data, deleted, owner_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT (tenant_id, aggregate_type, id) DO UPDATE SET state = EXCLUDED.state, version = EXCLUDED.version, data = EXCLUDED.data, deleted = EXCLUDED.deleted, updated_at = now()",
            req.tenantId(), type, req.aggregateId(), applied.state(), applied.version(), writeJson(data), op != null && op.deletes(), owner);
        // A command of a role aggregate (assign_docente) gives its role to the user it names, or to the caller.
        Contracts.AggregateContract grantsOf = Contracts.ALL.get(type);
        String role = grantsOf == null ? null : grantsOf.grants().get(req.command());
        Object user = payload.containsKey("user_id") ? payload.get("user_id") : req.caller() == null ? null : req.caller().subject();
        if (role != null && user != null) update(conn, "UPDATE __SCHEMA__.ghk_aggregates SET data = jsonb_set(data::jsonb, '{roles}', (SELECT COALESCE(jsonb_agg(DISTINCT r), '[]'::jsonb) FROM jsonb_array_elements_text(COALESCE(data::jsonb -> 'roles', '[]'::jsonb) || jsonb_build_array(?::text)) AS r))::text, version = version + 1, updated_at = now() WHERE tenant_id = ? AND aggregate_type = 'User' AND NOT deleted AND (id = ? OR data::jsonb ->> 'legacy_id' = ?)".replace("__SCHEMA__", s), role, req.tenantId(), String.valueOf(user), String.valueOf(user));
        update(conn, "INSERT INTO " + s + ".ghk_outbox (id, tenant_id, aggregate_id, event_type, payload, traceparent) VALUES (?, ?, ?, ?, ?, ?)",
            UUID.randomUUID().toString(), req.tenantId(), req.aggregateId(), applied.eventType(), writeJson(applied.event()), traceparent);
        Result result = new Result("created", req.aggregateId(), applied.eventType(), applied.eventVersion());
        if (key != null) {
            update(conn, "UPDATE " + s + ".ghk_idempotency SET status = 'COMPLETED', response = ? WHERE tenant_id = ? AND key = ?", writeJson(result), req.tenantId(), key);
        }
        return result;
    }

    private static Applied applyPaymentExecution(String id, String state, long version, String command, Map<String, Object> payload) {
        PaymentExecutionAggregate aggregate = state == null ? new PaymentExecutionAggregate(id) : PaymentExecutionAggregate.restore(id, PaymentExecutionState.valueOf(state), version);
        PaymentExecutionCommand cmd = new PaymentExecutionCommand(id, payload);
        PaymentExecutionDomainEvent event = switch (command) {
            case "execute_payment" -> aggregate.executePayment(cmd);
            default -> throw new Contracts.NotFoundException("Unknown command " + command);
        };
        return new Applied(aggregate.getState().name(), aggregate.getVersion(), event.type().name(), event.version(), event);
    }

    /** The aggregate as tenantId sees it (empty for other tenants' aggregates). */
    public Optional<Snapshot> load(String tenantId, String aggregateId) throws SQLException {
        return load(tenantId, aggregateId, DEFAULT_AGGREGATE);
    }

    public Optional<Snapshot> load(String tenantId, String aggregateId, String aggregateType) throws SQLException {
        try (Connection conn = connections.open();
             PreparedStatement ps = conn.prepareStatement("SELECT state, version FROM " + s + ".ghk_aggregates WHERE tenant_id = ? AND aggregate_type = ? AND id = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, aggregateType);
            ps.setString(3, aggregateId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Snapshot(rs.getString(1), rs.getLong(2))) : Optional.empty();
            }
        }
    }

    /** An aggregate as the reads return it: the fields its commands wrote (none starting with _), id, state and version. */
    private static Map<String, Object> item(String type, String id, String state, long version, String data) {
        Map<String, Object> item = new LinkedHashMap<>();
        parseData(data).forEach((k, v) -> { if (!k.startsWith("_")) item.put(k, Contracts.masked(type, k, v)); });
        item.put("id", id);
        item.put("state", state);
        item.put("version", version);
        return item;
    }

    public ListResult list(String tenantId, String aggregateType, Map<String, String> filters, int page, int size) throws SQLException {
        return list(tenantId, aggregateType, filters, page, size, null);
    }

    /**
     * The tenant's aggregates of a type that no command deleted, newest first. Filters keep those whose field equals
     * the value (?editorial_id=7: the ListXByEditorial reads of the features).
     */
    public ListResult list(String tenantId, String aggregateType, Map<String, String> filters, int page, int size, Contracts.Caller caller) throws SQLException {
        Contracts.AggregateContract contract = Contracts.ALL.get(aggregateType);
        if (contract != null) Contracts.authorize(contract.list(), caller, aggregateType + ".list");
        return items(tenantId, aggregateType, filters, page, size, caller);
    }

    /**
     * A named query of the features (3.8.0 PD-05), GET <route>/queries/<name>: the list with the query's own roles. A
     * By<Field> query requires that filter (422). An unknown name is not found.
     */
    public ListResult query(String tenantId, String aggregateType, String name, Map<String, String> filters, int page, int size, Contracts.Caller caller) throws SQLException {
        String key = name.replace('-', '_');
        Contracts.AggregateContract contract = Contracts.ALL.get(aggregateType);
        Contracts.QueryContract query = contract == null ? null : contract.queries().get(key);
        if (query == null) throw new Contracts.NotFoundException(aggregateType + " has no query " + name);
        Contracts.authorize(query.operation(), caller, aggregateType + "." + key);
        if (query.by() != null && (filters == null || filters.get(query.by()) == null || filters.get(query.by()).isEmpty())) {
            throw new Contracts.FieldValidationException(List.of(new Contracts.FieldError(query.by(), "required", query.by() + " is required")));
        }
        return items(tenantId, aggregateType, filters, page, size, caller);
    }

    /** Every live aggregate of a type, in every tenant: what a scheduled command runs on (Scheduler). */
    public List<String[]> scheduledTargets(String aggregateType) throws SQLException {
        List<String[]> out = new java.util.ArrayList<>();
        try (Connection conn = connections.open();
             PreparedStatement ps = conn.prepareStatement("SELECT tenant_id, id FROM " + s + ".ghk_aggregates WHERE aggregate_type = ? AND NOT deleted ORDER BY tenant_id, id")) {
            ps.setString(1, aggregateType);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new String[] { rs.getString(1), rs.getString(2) });
            }
        }
        return out;
    }

    private ListResult items(String tenantId, String aggregateType, Map<String, String> filters, int page, int size, Contracts.Caller caller) throws SQLException {
        int p = Math.max(1, page);
        int n = Math.min(200, Math.max(1, size));
        StringBuilder where = new StringBuilder("tenant_id = ? AND aggregate_type = ? AND NOT deleted");
        List<Object> args = new java.util.ArrayList<>(List.of(tenantId, aggregateType));
        // BOLA: a caller limited to its own aggregates lists only those.
        String scope = Contracts.ownerScope(aggregateType, caller);
        if (scope == null) return new ListResult(List.of(), p, n, 0);
        if (!Contracts.ANY_OWNER.equals(scope)) {
            where.append(" AND owner_id = ?");
            args.add(scope);
        }
        if (filters != null) filters.forEach((k, v) -> {
            if (!FIELD.matcher(k).matches() || k.startsWith("_")) return;
            where.append(" AND (data::jsonb ->> ?) = ?");
            args.add(k);
            args.add(v);
        });
        String from = " FROM " + s + ".ghk_aggregates WHERE " + where;
        try (Connection conn = connections.open()) {
            long total;
            try (PreparedStatement ps = conn.prepareStatement("SELECT count(*)" + from)) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    total = rs.getLong(1);
                }
            }
            List<Map<String, Object>> items = new java.util.ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("SELECT id, state, version, data" + from + " ORDER BY updated_at DESC, id LIMIT " + n + " OFFSET " + ((p - 1) * n))) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) items.add(item(aggregateType, rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)));
                }
            }
            return new ListResult(items, p, n, total);
        }
    }

    public Optional<Map<String, Object>> get(String tenantId, String aggregateType, String aggregateId) throws SQLException {
        return get(tenantId, aggregateType, aggregateId, null);
    }

    /** One aggregate of the tenant (empty when it does not exist, belongs to another tenant or was deleted). */
    public Optional<Map<String, Object>> get(String tenantId, String aggregateType, String aggregateId, Contracts.Caller caller) throws SQLException {
        Contracts.AggregateContract contract = Contracts.ALL.get(aggregateType);
        if (contract != null) Contracts.authorize(contract.get(), caller, aggregateType + ".get");
        // BOLA: another owner's aggregate is not found.
        String scope = Contracts.ownerScope(aggregateType, caller);
        if (scope == null) return Optional.empty();
        boolean limited = !Contracts.ANY_OWNER.equals(scope);
        try (Connection conn = connections.open();
             PreparedStatement ps = conn.prepareStatement("SELECT id, state, version, data FROM " + s + ".ghk_aggregates WHERE tenant_id = ? AND aggregate_type = ? AND id = ? AND NOT deleted" + (limited ? " AND owner_id = ?" : ""))) {
            ps.setString(1, tenantId);
            ps.setString(2, aggregateType);
            ps.setString(3, aggregateId);
            if (limited) ps.setString(4, scope);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(item(aggregateType, rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4))) : Optional.empty();
            }
        }
    }

    static int update(Connection conn, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps.executeUpdate();
        }
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Result readJson(String value) {
        try {
            return JSON.readValue(value, Result.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
