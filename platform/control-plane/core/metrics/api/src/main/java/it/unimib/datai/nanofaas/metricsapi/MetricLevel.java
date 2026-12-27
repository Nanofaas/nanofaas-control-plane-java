package it.unimib.datai.nanofaas.metricsapi;

/**
 * The least detailed metrics profile that shows a metric. Each profile includes the ones before it.
 * No metric of the platform is at {@code SOAK}: the profile shows what {@code ADVANCED} does, and keeps
 * its name for who sets it.
 */
public enum MetricLevel {
    BASIC,
    ADVANCED,
    SOAK
}
