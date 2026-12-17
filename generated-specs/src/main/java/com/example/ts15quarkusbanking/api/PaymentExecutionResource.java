package com.example.ts15quarkusbanking.api;

import com.example.ts15quarkusbanking.auth.TenantContext;
import com.example.ts15quarkusbanking.runtime.CommandService;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

/** POST /api/v1/payment-execution/{id}/{command} (execute_payment); GET /api/v1/payment-execution[/{id}]. Runs on a worker thread (blocking JDBC). */
// ghk:implements PaymentExecution
@Path("/api/v1/payment-execution")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class PaymentExecutionResource {
    private static final Map<String, Integer> STATUS = Map.of("created", 202, "replayed", 200, "in-progress", 409, "key-reused", 422);

    @Inject
    CommandService commands;

    @Inject
    TenantContext tenant;

    @POST
    @Path("/{id}/{command}")
    public Response handle(
        @PathParam("id") String id,
        @PathParam("command") String command,
        @HeaderParam("Idempotency-Key") String idempotencyKey,
        @HeaderParam("traceparent") String traceparent,
        Map<String, Object> payload
    ) throws SQLException {
        CommandService.Result result = commands.handle(new CommandService.Request(tenant.tenantId(), id, command, payload == null ? Map.of() : payload, idempotencyKey, traceparent, "PaymentExecution", tenant.caller()));
        // RFC 9457: a request still in progress is a problem, not a command result.
        if ("in-progress".equals(result.status()) && Problems.problem()) {
            return ContractExceptionMappers.problem(tenant, 409, "A request with this Idempotency-Key is still in progress", "IDEMPOTENCY_IN_PROGRESS", null);
        }
        // 3.8.0 PD-02: the same Idempotency-Key with another body.
        if ("key-reused".equals(result.status()) && Problems.problem()) {
            return ContractExceptionMappers.problem(tenant, 422, "This Idempotency-Key was used with another request body", "IDEMPOTENCY_KEY_REUSED", null);
        }
        return Response.status(STATUS.getOrDefault(result.status(), 200)).entity(result).build();
    }

    /** The tenant's Ejecución de pagos entre cuentas (BIAN Payment Execution) aggregates (?field=value&page=&size=: the List queries of the feature). */
    @GET
    public Object list(@Context UriInfo uri) throws SQLException {
        if (tenant.anonymous()) return unauthorized();
        Map<String, String> filters = new HashMap<>();
        uri.getQueryParameters().forEach((k, v) -> { if (!k.equals("page") && !k.equals("size") && !v.isEmpty()) filters.put(k, v.get(0)); });
        int page = parse(uri.getQueryParameters().getFirst("page"), 1);
        int size = parse(uri.getQueryParameters().getFirst("size"), 20);
        return commands.list(tenant.tenantId(), "PaymentExecution", filters, page, size, tenant.caller());
    }

    /** One Ejecución de pagos entre cuentas (BIAN Payment Execution) (the Get query of the feature). */
    @GET
    @Path("/{id}")
    public Response get(@PathParam("id") String id) throws SQLException {
        if (tenant.anonymous()) return unauthorized();
        return commands.get(tenant.tenantId(), "PaymentExecution", id, tenant.caller())
            .map(item -> Response.ok(item).build())
            .orElseGet(() -> ContractExceptionMappers.problem(tenant, 404, "PaymentExecution " + id + " was not found", "NOT_FOUND", null));
    }

    /** A named query of the feature (3.8.0 PD-05): none. */
    @GET
    @Path("/queries/{name}")
    public Object query(@PathParam("name") String name, @Context UriInfo uri) throws SQLException {
        if (tenant.anonymous() && !java.util.Set.of().contains(name)) return unauthorized();
        Map<String, String> filters = new HashMap<>();
        uri.getQueryParameters().forEach((k, v) -> { if (!k.equals("page") && !k.equals("size") && !v.isEmpty()) filters.put(k, v.get(0)); });
        int page = parse(uri.getQueryParameters().getFirst("page"), 1);
        int size = parse(uri.getQueryParameters().getFirst("size"), 20);
        return commands.query(tenant.tenantId(), "PaymentExecution", name, filters, page, size, tenant.caller());
    }

    private Response unauthorized() {
        return ContractExceptionMappers.problem(tenant, 401, "A valid bearer token with a tenant is required", "UNAUTHENTICATED", null);
    }

    private static int parse(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
