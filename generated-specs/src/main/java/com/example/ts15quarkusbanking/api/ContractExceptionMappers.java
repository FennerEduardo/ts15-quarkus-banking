package com.example.ts15quarkusbanking.api;

import com.example.ts15quarkusbanking.auth.TenantContext;
import com.example.ts15quarkusbanking.runtime.AccountService;
import com.example.ts15quarkusbanking.runtime.Contracts;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/**
 * The features' rules as HTTP, in the service's error style (Problems, api.errors): a missing role is 403, a broken
 * field rule 422 VALIDATION with the fields, a taken email 409.
 */
public final class ContractExceptionMappers {
    private ContractExceptionMappers() {}

    /** An error response in the service's style (RFC 9457 problem, or the 3.x { detail, errors }). */
    public static Response problem(TenantContext request, int status, String detail, String code, Object errors) {
        return Response.status(status).type(Problems.contentType())
            .entity(Problems.json(status, detail, code, request.path(), request.traceparent(), errors)).build();
    }

    @Provider
    public static class Forbidden implements ExceptionMapper<Contracts.ForbiddenException> {
        @Inject
        TenantContext request;

        @Override
        public Response toResponse(Contracts.ForbiddenException e) {
            return problem(request, 403, String.valueOf(e.getMessage()), "FORBIDDEN", null);
        }
    }

    /** Another owner's aggregate (BOLA): not found, so its existence is not revealed. */
    @Provider
    public static class NotFound implements ExceptionMapper<Contracts.NotFoundException> {
        @Inject
        TenantContext request;

        @Override
        public Response toResponse(Contracts.NotFoundException e) {
            return problem(request, 404, String.valueOf(e.getMessage()), "NOT_FOUND", null);
        }
    }

    @Provider
    public static class InvalidFields implements ExceptionMapper<Contracts.FieldValidationException> {
        @Inject
        TenantContext request;

        @Override
        public Response toResponse(Contracts.FieldValidationException e) {
            return problem(request, 422, String.valueOf(e.getMessage()), "VALIDATION", e.errors());
        }
    }

    @Provider
    public static class Conflict implements ExceptionMapper<AccountService.ConflictException> {
        @Inject
        TenantContext request;

        @Override
        public Response toResponse(AccountService.ConflictException e) {
            return problem(request, 409, String.valueOf(e.getMessage()), "CONFLICT", null);
        }
    }

    /** JAX-RS errors (unknown route, wrong method, malformed body...) keep their status, as problems. */
    @Provider
    public static class Http implements ExceptionMapper<jakarta.ws.rs.WebApplicationException> {
        @Inject
        TenantContext request;

        @Override
        public Response toResponse(jakarta.ws.rs.WebApplicationException e) {
            int status = e.getResponse().getStatus();
            return problem(request, status, status == 400 ? "The request body is not valid JSON" : String.valueOf(e.getMessage()), null, null);
        }
    }
}
