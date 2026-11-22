package ru.mirea.payment.http;

import java.util.Map;

/** Конфигурация сервиса платежей из переменных окружения. */
public record AppConfig(
        int port,
        String nodeEnv,
        String logLevel,
        String dbHost,
        int dbPort,
        String dbUser,
        String dbPassword,
        String dbName,
        String kafkaBrokers,
        String kafkaClientId,
        long outboxPollIntervalMs,
        int outboxBatchSize,
        String internalToken,
        String providerUrl,
        String providerShopId,
        String providerSecretKey,
        long providerTimeoutMs,
        int providerRetryAttempts,
        long providerRetryBaseMs,
        long providerRetryMaxMs,
        int breakerThreshold,
        long breakerOpenMs,
        long reconcileIntervalMs,
        long reconcileAfterMs,
        long reconcileWindowMs,
        int reconcileBatchSize,
        long inFlightMs
) {
    private static final String DEV_INTERNAL_TOKEN = "payment-internal-dev-token";
    private static final String DEV_PROVIDER_SECRET = "test_provider_dev_secret";

    public static AppConfig fromEnv() {
        return fromMap(System.getenv());
    }

    public static AppConfig fromMap(Map<String, String> env) {
        String level = opt(env, "LOG_LEVEL", "info");
        if (!"debug".equals(level) && !"info".equals(level) && !"warn".equals(level) && !"error".equals(level)) {
            throw new IllegalArgumentException("недопустимое значение LOG_LEVEL: " + level);
        }
        String nodeEnv = opt(env, "NODE_ENV", "development");
        String internalToken = opt(env, "PAYMENT_INTERNAL_TOKEN", DEV_INTERNAL_TOKEN);
        String secretKey = opt(env, "PROVIDER_SECRET_KEY", DEV_PROVIDER_SECRET);
        if ("production".equals(nodeEnv) && !"true".equals(env.get("ALLOW_DEV_SECRETS"))) {
            if (DEV_INTERNAL_TOKEN.equals(internalToken) || DEV_PROVIDER_SECRET.equals(secretKey)) {
                throw new IllegalStateException(
                        "в production нужны собственные PAYMENT_INTERNAL_TOKEN и PROVIDER_SECRET_KEY "
                                + "(для учебного стенда — ALLOW_DEV_SECRETS=true)"
                );
            }
        }

        return new AppConfig(
                posInt(env, "PAYMENT_PORT", 3003),
                nodeEnv,
                level,
                opt(env, "POSTGRES_HOST", "localhost"),
                posInt(env, "POSTGRES_PORT", 15432),
                opt(env, "POSTGRES_USER", "app"),
                opt(env, "POSTGRES_PASSWORD", "app"),
                opt(env, "PAYMENT_DB", "payment_db"),
                opt(env, "KAFKA_BROKERS", "localhost:19092"),
                opt(env, "KAFKA_CLIENT_ID", "payment"),
                posLong(env, "OUTBOX_POLL_INTERVAL_MS", 500),
                posInt(env, "OUTBOX_BATCH_SIZE", 100),
                internalToken,
                opt(env, "PROVIDER_URL", "http://localhost:13010"),
                opt(env, "PROVIDER_SHOP_ID", "food-delivery-shop"),
                secretKey,
                posLong(env, "PROVIDER_TIMEOUT_MS", 800),
                posInt(env, "PROVIDER_RETRY_ATTEMPTS", 2),
                posLong(env, "PROVIDER_RETRY_BASE_MS", 100),
                posLong(env, "PROVIDER_RETRY_MAX_MS", 300),
                posInt(env, "CIRCUIT_FAILURE_THRESHOLD", 5),
                posLong(env, "CIRCUIT_OPEN_MS", 10_000),
                posLong(env, "RECONCILE_INTERVAL_MS", 10_000),
                posLong(env, "RECONCILE_AFTER_MS", 30_000),
                posLong(env, "RECONCILE_WINDOW_MS", 3_600_000),
                posInt(env, "RECONCILE_BATCH_SIZE", 20),
                posLong(env, "PAYMENT_IN_FLIGHT_MS", 5_000)
        );
    }

    private static String opt(Map<String, String> env, String name, String fallback) {
        String v = env.get(name);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static int posInt(Map<String, String> env, String name, int fallback) {
        String raw = env.get(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        int val = Integer.parseInt(raw.trim());
        if (val <= 0) {
            throw new IllegalArgumentException(name + " должна быть положительным целым");
        }
        return val;
    }

    private static long posLong(Map<String, String> env, String name, long fallback) {
        String raw = env.get(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        long val = Long.parseLong(raw.trim());
        if (val <= 0) {
            throw new IllegalArgumentException(name + " должна быть положительным целым");
        }
        return val;
    }
}
