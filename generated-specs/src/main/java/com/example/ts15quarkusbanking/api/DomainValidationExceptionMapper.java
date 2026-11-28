package com.example.ts15quarkusbanking.api;

import com.example.ts15quarkusbanking.auth.TenantContext;
import com.example.ts15quarkusbanking.domain.DomainValidationException;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** Domain rule violations are 422 Unprocessable Content (DOMAIN_RULE). */
@Provider
public class DomainValidationExceptionMapper implements ExceptionMapper<DomainValidationException> {
    @Inject
    TenantContext request;

    @Override
    public Response toResponse(DomainValidationException e) {
        return ContractExceptionMappers.problem(request, 422, String.valueOf(e.getMessage()), "DOMAIN_RULE", null);
    }
}
