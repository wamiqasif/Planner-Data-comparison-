package com.vr.portfolioplanner.altfund;

/**
 * How one API-1/API-2 fund pair was formed. Recorded on every pair so a report reader can tell
 * an exact {@code plan_id} match from a {@code category_name} pairing from an order-based fallback.
 */
public enum PairingStrategy {

    /** Same {@code plan_id} on both sides. */
    DIRECT_MATCH,

    /** Different {@code plan_id}s, uniquely paired by {@code category_name}. */
    CATEGORY_MATCH,

    /** Paired by original response order — only when one-to-one pairing is provable (see {@link AlternateFundValidator}). */
    SERIAL_FALLBACK
}
