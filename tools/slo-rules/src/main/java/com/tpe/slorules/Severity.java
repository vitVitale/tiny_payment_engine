package com.tpe.slorules;

import com.tpe.slorules.RuleWriter.Burn;

/**
 * The {@code severity} and {@code sev} labels of a burn-rate alert: 25 §9.1 decides page or ticket from tier and
 * window, 25 §10 the incident severity (SEV-1 = tier-0 fast burn, SEV-2 = tier-0 slow burn or tier-1 fast burn,
 * SEV-3 = tickets).
 */
record Severity(String severity, String sev) {

    private static final Severity TICKET = new Severity("ticket", "SEV-3");

    static Severity of(int tier, Burn burn) {
        return switch (burn) {
            case FAST -> switch (tier) {
                case 0 -> new Severity("page", "SEV-1");
                case 1 -> new Severity("page", "SEV-2");
                // 25 §9.1 pages tier 2 on a fast burn for SLO-NTF-01 only; that exception arrives with its SLO file
                default -> TICKET;
            };
            case MEDIUM -> tier == 0 ? new Severity("page", "SEV-2") : TICKET;
            case SLOW -> TICKET;
        };
    }
}
