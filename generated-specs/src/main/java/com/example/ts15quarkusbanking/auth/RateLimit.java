package com.example.ts15quarkusbanking.auth;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rate limit (gherkin-ai.config.json security.rateLimit, OWASP API4): a token bucket per instance, by the token's
 * subject (else the client IP) for every /api route and by command. GHK_RATE_LIMIT (or -Dghk.rate-limit), "<n>/<s|m|h>",
 * replaces every limit at run time. With N replicas the effective limit is N times this one.
 */
public final class RateLimit {
    private static final String DEFAULT = "120/m";
    private static final Map<String, String> PER_COMMAND = Map.ofEntries(Map.entry("execute_payment", "30/m"));
    private static final boolean BY_SUBJECT = true;
    private static final Pattern RULE = Pattern.compile("^(\\d+)/([smh])$");
    private static final Pattern COMMAND = Pattern.compile("^/api/v1/[^/]+/[^/]+/([^/]+)$");
    private static final ConcurrentHashMap<String, double[]> BUCKETS = new ConcurrentHashMap<>();

    private record Rule(int limit, long windowMs, String text) {}

    private RateLimit() {}

    private static Rule rule(String text) {
        if (text == null) return null;
        Matcher m = RULE.matcher(text.replaceAll("\\s+", ""));
        if (!m.matches() || Integer.parseInt(m.group(1)) <= 0) return null;
        long unit = switch (m.group(2)) { case "s" -> 1000L; case "m" -> 60_000L; default -> 3_600_000L; };
        return new Rule(Integer.parseInt(m.group(1)), unit, m.group(1) + "/" + m.group(2));
    }

    /** 0 when the request may go on, else the seconds until the caller's next token (Retry-After). */
    public static long check(String method, String path, String subject, String ip) {
        if (path == null || !path.startsWith("/api/")) return 0;
        String text = System.getProperty("ghk.rate-limit");
        if (text == null || text.isBlank()) text = System.getenv("GHK_RATE_LIMIT");
        Rule override = rule(text);
        Matcher c = COMMAND.matcher(path);
        String command = "POST".equalsIgnoreCase(method) && c.matches() ? c.group(1) : null;
        Rule perCommand = command == null ? null : rule(PER_COMMAND.get(command));
        Rule r = override != null ? override : perCommand != null ? perCommand : rule(DEFAULT);
        if (r == null) return 0;
        String who = BY_SUBJECT && subject != null && !subject.isBlank() ? "sub:" + subject : "ip:" + ip;
        String scope = override == null && perCommand != null ? command : "*";
        return take(who + "|" + scope + "|" + r.text(), r, System.currentTimeMillis());
    }

    private static long take(String key, Rule r, long now) {
        double rate = (double) r.limit() / r.windowMs();
        double[] b = BUCKETS.computeIfAbsent(key, k -> new double[] {r.limit(), now});
        synchronized (b) {
            b[0] = Math.min(r.limit(), b[0] + (now - b[1]) * rate);
            b[1] = now;
            if (b[0] >= 1) {
                b[0] -= 1;
                return 0;
            }
            return Math.max(1, (long) Math.ceil((1 - b[0]) / rate / 1000));
        }
    }
}
