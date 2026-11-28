package com.example.ts15quarkusbanking.auth;

import io.vertx.core.http.HttpServerRequest;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

/** Rate limit per caller and per command (RateLimit): 429 RATE_LIMITED with Retry-After. */
@Provider
@Priority(Priorities.AUTHENTICATION + 10)
public class RateLimitFilter implements ContainerRequestFilter {
    @Inject
    TenantContext tenant;

    @Context
    HttpServerRequest http;

    @Override
    public void filter(ContainerRequestContext request) {
        String path = request.getUriInfo().getRequestUri().getPath();
        String subject = tenant.anonymous() ? null : tenant.caller().subject();
        String ip = http == null || http.remoteAddress() == null ? "unknown" : http.remoteAddress().hostAddress();
        long wait = RateLimit.check(request.getMethod(), path, subject, ip);
        if (wait == 0) return;
        request.abortWith(Response.status(429).header("Retry-After", String.valueOf(wait)).type(com.example.ts15quarkusbanking.api.Problems.contentType())
            .entity(com.example.ts15quarkusbanking.api.Problems.json(429, "Too many requests: try again later", "RATE_LIMITED", path, request.getHeaderString("traceparent"), null)).build());
    }
}
