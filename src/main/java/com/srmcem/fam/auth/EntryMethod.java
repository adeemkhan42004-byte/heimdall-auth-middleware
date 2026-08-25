package com.srmcem.fam.auth;

/**
 * How the customer's code reached the input box.
 *
 * <p>The target is at least 90% of deliveries auto-filled with zero keystrokes, so the
 * three routes have to be told apart rather than lumped together. Reported by the checkout
 * page; absent from API traffic such as the load test, which is why recording is optional.
 */
public enum EntryMethod {

    /** WebOTP API on Android/Chrome: the browser handed the code over programmatically. */
    WEBOTP,

    /**
     * The browser's own suggestion from {@code autocomplete="one-time-code"}. This is the
     * iOS Safari route, which has no WebOTP API at all - documented behaviour, not a defect.
     */
    AUTOCOMPLETE,

    /** The customer typed it. Counts against the auto-fill rate. */
    TYPED
}
