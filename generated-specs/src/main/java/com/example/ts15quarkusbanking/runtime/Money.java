package com.example.ts15quarkusbanking.runtime;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.regex.Pattern;

/** Exact money (gherkin-ai K-03): a BigDecimal with the ISO 4217 scale of its currency. Never a double. */
public record Money(BigDecimal amount, String currency) implements Comparable<Money> {
    private static final Map<String, Integer> SCALES = Map.ofEntries(Map.entry("BIF", 0), Map.entry("CLP", 0), Map.entry("DJF", 0), Map.entry("GNF", 0), Map.entry("ISK", 0), Map.entry("JPY", 0), Map.entry("KMF", 0), Map.entry("KRW", 0), Map.entry("PYG", 0), Map.entry("RWF", 0), Map.entry("UGX", 0), Map.entry("UYI", 0), Map.entry("VND", 0), Map.entry("VUV", 0), Map.entry("XAF", 0), Map.entry("XOF", 0), Map.entry("XPF", 0), Map.entry("BHD", 3), Map.entry("IQD", 3), Map.entry("JOD", 3), Map.entry("KWD", 3), Map.entry("LYD", 3), Map.entry("OMR", 3), Map.entry("TND", 3), Map.entry("CLF", 4), Map.entry("UYW", 4));
    private static final Pattern AMOUNT = Pattern.compile("^-?\\d{1,18}(\\.\\d+)?$");
    private static final Pattern CODE = Pattern.compile("^[A-Z]{3}$");

    public Money {
        if (currency == null || !CODE.matcher(currency).matches()) throw new IllegalArgumentException(currency + " is not an ISO 4217 currency code");
        int scale = scaleOf(currency);
        if (amount.stripTrailingZeros().scale() > scale) throw new IllegalArgumentException(currency + " has " + scale + " decimals: " + amount.toPlainString());
        amount = amount.setScale(scale, RoundingMode.UNNECESSARY);
    }

    public static int scaleOf(String currency) {
        return SCALES.getOrDefault(currency.toUpperCase(), 2);
    }

    /** "1250.5" COP → 1250.50 COP. */
    public static Money of(String amount, String currency) {
        if (amount == null || !AMOUNT.matcher(amount.trim()).matches()) throw new IllegalArgumentException(amount + " is not a decimal amount");
        return new Money(new BigDecimal(amount.trim()), currency.toUpperCase());
    }

    public static Money zero(String currency) {
        return new Money(BigDecimal.ZERO, currency.toUpperCase());
    }

    private void same(Money other) {
        if (!currency.equals(other.currency)) throw new IllegalArgumentException("Cannot combine " + currency + " and " + other.currency);
    }

    public Money plus(Money other) {
        same(other);
        return new Money(amount.add(other.amount), currency);
    }

    public Money minus(Money other) {
        same(other);
        return new Money(amount.subtract(other.amount), currency);
    }

    /** Multiplies by a decimal factor ("0.19") and rounds to the currency's decimals, half to even. */
    public Money times(String factor) {
        return new Money(amount.multiply(new BigDecimal(factor)).setScale(scaleOf(currency), RoundingMode.HALF_EVEN), currency);
    }

    @Override
    public int compareTo(Money other) {
        same(other);
        return amount.compareTo(other.amount);
    }

    public boolean isNegative() {
        return amount.signum() < 0;
    }

    @Override
    public String toString() {
        return amount.toPlainString() + " " + currency;
    }
}
