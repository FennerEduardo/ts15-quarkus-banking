package com.example.ts15quarkusbanking.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Error bodies of the service (gherkin-ai.config.json api.errors = "problem").
 * problem: RFC 9457, application/problem+json: { type, title, status, detail, instance, code, traceId?, errors? }.
 * legacy: application/json: { detail, errors? }.
 */
public final class Problems {
    public static final String STYLE = "problem";
    public static final String PROBLEM_CONTENT_TYPE = "application/problem+json";
    private static final String TYPE_BASE = "";
    private static final Map<Integer, String> TITLES = Map.ofEntries(Map.entry(400, "Bad Request"), Map.entry(401, "Unauthorized"), Map.entry(403, "Forbidden"), Map.entry(404, "Not Found"), Map.entry(409, "Conflict"), Map.entry(412, "Precondition Failed"), Map.entry(422, "Unprocessable Content"), Map.entry(428, "Precondition Required"), Map.entry(429, "Too Many Requests"), Map.entry(500, "Internal Server Error"), Map.entry(502, "Bad Gateway"), Map.entry(503, "Service Unavailable"), Map.entry(504, "Gateway Timeout"));
    private static final Map<Integer, String> CODES = Map.ofEntries(Map.entry(400, "BAD_REQUEST"), Map.entry(401, "UNAUTHENTICATED"), Map.entry(403, "FORBIDDEN"), Map.entry(404, "NOT_FOUND"), Map.entry(409, "CONFLICT"), Map.entry(412, "PRECONDITION_FAILED"), Map.entry(422, "DOMAIN_RULE"), Map.entry(428, "PRECONDITION_REQUIRED"), Map.entry(429, "RATE_LIMITED"), Map.entry(500, "INTERNAL"), Map.entry(502, "UPSTREAM_ERROR"), Map.entry(503, "UNAVAILABLE"), Map.entry(504, "UPSTREAM_TIMEOUT"));
    private static final Pattern TRACEPARENT = Pattern.compile("^[0-9a-f]{2}-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}$", Pattern.CASE_INSENSITIVE);

    private Problems() {}

    public static boolean problem() {
        return "problem".equals(STYLE);
    }

    public static String contentType() {
        return problem() ? PROBLEM_CONTENT_TYPE : "application/json";
    }

    /** The body of an error response; code null means the default code of the status. */
    public static Map<String, Object> body(int status, String detail, String code, String instance, String traceparent, Object errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!problem()) {
            body.put("detail", detail);
            if (errors != null) body.put("errors", errors);
            return body;
        }
        String c = code != null ? code : CODES.getOrDefault(status, status >= 500 ? "INTERNAL" : "BAD_REQUEST");
        body.put("type", TYPE_BASE.isEmpty() ? "about:blank" : TYPE_BASE + "/" + c.toLowerCase().replace('_', '-'));
        body.put("title", TITLES.getOrDefault(status, "Error"));
        body.put("status", status);
        body.put("detail", detail);
        if (instance != null) body.put("instance", instance);
        body.put("code", c);
        if (traceparent != null) {
            Matcher m = TRACEPARENT.matcher(traceparent);
            if (m.matches()) body.put("traceId", m.group(1).toLowerCase());
        }
        if (errors != null) body.put("errors", errors);
        return body;
    }

    /** The body as JSON text (for layers that write it themselves: filters, JAX-RS responses, the BFF). No JSON library needed. */
    public static String json(int status, String detail, String code, String instance, String traceparent, Object errors) {
        StringBuilder out = new StringBuilder();
        write(out, body(status, detail, code, instance, traceparent, errors));
        return out.toString();
    }

    private static void write(StringBuilder out, Object value) {
        if (value == null) out.append("null");
        else if (value instanceof Number || value instanceof Boolean) out.append(value);
        else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) out.append(',');
                first = false;
                write(out, String.valueOf(e.getKey()));
                out.append(':');
                write(out, e.getValue());
            }
            out.append('}');
        } else if (value instanceof Record record) {
            // A record (a FieldError): its components as an object.
            Map<String, Object> fields = new LinkedHashMap<>();
            for (java.lang.reflect.RecordComponent c : record.getClass().getRecordComponents()) {
                try {
                    fields.put(c.getName(), c.getAccessor().invoke(record));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
            write(out, fields);
        } else if (value instanceof Iterable<?> items) {
            out.append('[');
            boolean first = true;
            for (Object item : items) {
                if (!first) out.append(',');
                first = false;
                write(out, item);
            }
            out.append(']');
        } else {
            String s = String.valueOf(value);
            out.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                    }
                }
            }
            out.append('"');
        }
    }
}
