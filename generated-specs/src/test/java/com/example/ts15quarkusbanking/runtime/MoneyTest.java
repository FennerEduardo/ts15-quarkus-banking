package com.example.ts15quarkusbanking.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class MoneyTest {
    @Test
    void keepsExactDecimalsWithTheCurrencyScale() {
        assertEquals("1250.50", Money.of("1250.5", "COP").amount().toPlainString());
        assertEquals("1250", Money.of("1250", "JPY").amount().toPlainString());
        assertEquals("0.30", Money.of("0.1", "USD").plus(Money.of("0.2", "USD")).amount().toPlainString());
    }

    @Test
    void refusesMoreDecimalsThanTheCurrencyHasAndMixedCurrencies() {
        assertThrows(IllegalArgumentException.class, () -> Money.of("10.5", "JPY"));
        assertThrows(IllegalArgumentException.class, () -> Money.of("1e3", "USD"));
        assertThrows(IllegalArgumentException.class, () -> Money.of("1", "USD").plus(Money.of("1", "EUR")));
    }

    @Test
    void roundsHalfToEven() {
        assertEquals("0.12", Money.of("0.25", "USD").times("0.5").amount().toPlainString());
        assertEquals("0.18", Money.of("0.35", "USD").times("0.5").amount().toPlainString());
        assertEquals("19.00", Money.of("100.00", "COP").times("0.19").amount().toPlainString());
    }
}
