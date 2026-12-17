package com.example.ts15quarkusbanking.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SchedulerTest {
    private static ZonedDateTime at(String iso) {
        return ZonedDateTime.parse(iso);
    }

    @Test
    void evaluatesFiveFieldCronsInUtc() {
        assertTrue(Scheduler.cronMatches("0 0 * * *", at("2026-03-02T00:00:00Z")));
        assertFalse(Scheduler.cronMatches("0 0 * * *", at("2026-03-02T00:01:00Z")));
        assertTrue(Scheduler.cronMatches("*/15 9-17 * * 1-5", at("2026-03-02T09:45:00Z")));
        assertFalse(Scheduler.cronMatches("*/15 9-17 * * 1-5", at("2026-03-01T09:45:00Z")));
        assertTrue(Scheduler.cronMatches("30 2 1 1,7 *", at("2026-07-01T02:30:00Z")));
        // Sunday is 0 or 7; day of month or day of week when both are set.
        assertTrue(Scheduler.cronMatches("0 12 * * 7", at("2026-03-01T12:00:00Z")));
        assertTrue(Scheduler.cronMatches("0 12 15 * 1", at("2026-03-02T12:00:00Z")));
        assertFalse(Scheduler.cronMatches("0 12 15 * 1", at("2026-03-03T12:00:00Z")));
    }

    @Test
    void runsTheCommandOnEveryLiveAggregateSkippingTheOnesTheDomainRejects() throws Exception {
        List<String> calls = new ArrayList<>();
        Scheduler.Port port = new Scheduler.Port() {
            @Override
            public List<String[]> targets(String aggregateType) {
                return List.of(new String[] { "t1", "a" }, new String[] { "t2", "b" });
            }

            @Override
            public void run(String tenantId, String aggregateType, String aggregateId, String command, String idempotencyKey) {
                calls.add(tenantId + "/" + aggregateId + "/" + command + "/" + idempotencyKey);
                if (aggregateId.equals("b")) throw new Contracts.FieldValidationException(List.of(new Contracts.FieldError("state", "state", "not in that state")));
            }
        };
        assertArrayEquals(new int[] { 1, 1 }, Scheduler.runScheduled(port, "Order", "expire_order", "cron-1"));
        assertEquals(List.of("t1/a/expire_order/ghk-schedule:cron-1", "t2/b/expire_order/ghk-schedule:cron-1"), calls);
    }
}
