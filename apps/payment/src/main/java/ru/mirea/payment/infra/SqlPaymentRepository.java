package ru.mirea.payment.infra;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import ru.mirea.payment.app.IsoDates;
import ru.mirea.payment.app.JsonCodec;
import ru.mirea.payment.domain.OperationType;
import ru.mirea.payment.domain.Payment;
import ru.mirea.payment.domain.PaymentStatus;
import ru.mirea.payment.domain.TransactionStatus;
import ru.mirea.payment.error.ConflictException;
import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.DomainEvent;
import ru.mirea.payment.port.OpenOperations;
import ru.mirea.payment.port.OperationPlan;
import ru.mirea.payment.port.PaymentHistory;
import ru.mirea.payment.port.PaymentRepository;
import ru.mirea.payment.port.StartedOperation;
import ru.mirea.payment.port.TransactionRecord;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Хранилище платежей на ручном JDBC + HikariCP (payment_db). */
public final class SqlPaymentRepository implements PaymentRepository, AutoCloseable {
    private static final String UNIQUE_VIOLATION = "23505";

    private final HikariDataSource dataSource;

    public SqlPaymentRepository(String host, int port, String dbName, String user, String password) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + dbName);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(16);
        cfg.setMinimumIdle(1);
        this.dataSource = new HikariDataSource(cfg);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    @Override
    public void close() {
        dataSource.close();
    }

    @Override
    public StartedOperation startAuthorization(
            String orderId, String customerId, long amount, String idempotencyKey, String correlationId
    ) {
        return inTransaction(conn -> {
            StartedOperation known = byKey(conn, idempotencyKey);
            if (known != null) {
                return known;
            }
            Payment inserted = null;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO payments (order_id, customer_id, amount, idempotency_key)
                    VALUES (?::uuid, ?::uuid, ?, ?)
                    ON CONFLICT (idempotency_key) DO NOTHING
                    RETURNING *
                    """)) {
                ps.setString(1, orderId);
                ps.setString(2, customerId);
                ps.setLong(3, amount);
                ps.setString(4, idempotencyKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        inserted = mapPayment(rs);
                    }
                }
            } catch (SQLException ex) {
                if (UNIQUE_VIOLATION.equals(ex.getSQLState())) {
                    throw new ConflictException("по заказу уже есть действующий платёж", Map.of("orderId", orderId));
                }
                throw ex;
            }

            if (inserted == null) {
                StartedOperation raced = byKey(conn, idempotencyKey);
                if (raced != null) {
                    return raced;
                }
                throw new ConflictException(
                        "операция с этим ключом ещё создаётся — повторите",
                        Map.of("idempotencyKey", idempotencyKey)
                );
            }
            TransactionRecord tx = insertTransaction(conn, inserted.id(), OperationType.AUTHORIZE, amount, idempotencyKey, correlationId);
            return new StartedOperation(inserted, tx);
        });
    }

    @Override
    public StartedOperation startOperation(
            String orderId, String idempotencyKey, String correlationId, Function<Payment, OperationPlan> planner
    ) {
        return inTransaction(conn -> {
            StartedOperation known = byKey(conn, idempotencyKey);
            if (known != null) {
                return known;
            }
            Payment payment = null;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT * FROM payments WHERE order_id = ?::uuid
                    ORDER BY created_at DESC LIMIT 1 FOR UPDATE
                    """)) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        payment = mapPayment(rs);
                    }
                }
            }
            if (payment == null) {
                return new StartedOperation(null, null);
            }
            OperationPlan plan = planner.apply(payment);
            if (plan == null) {
                return new StartedOperation(payment, null);
            }
            TransactionRecord tx = insertTransaction(conn, payment.id(), plan.type(), plan.amount(), idempotencyKey, correlationId);
            return new StartedOperation(payment, tx);
        });
    }

    @Override
    public TransactionRecord finish(String transactionId, BiFunction<Payment, TransactionRecord, Completion> completer) {
        return inTransaction(conn -> {
            TransactionRecord current;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM payment_transactions WHERE id = ?::uuid FOR UPDATE")) {
                ps.setString(1, transactionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("транзакция не найдена: " + transactionId);
                    }
                    current = mapTransaction(rs);
                }
            }
            if (current.status() != TransactionStatus.PENDING) {
                return current;
            }

            Payment payment;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM payments WHERE id = ?::uuid FOR UPDATE")) {
                ps.setString(1, current.paymentId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("платёж не найден: " + current.paymentId());
                    }
                    payment = mapPayment(rs);
                }
            }
            int expectedVersion = payment.version();
            Completion completion = completer.apply(payment, current);

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE payments
                       SET status = ?, refunded_amount = ?, provider_payment_id = ?,
                           authorized_at = ?, captured_at = ?, updated_at = now(), version = version + 1
                     WHERE id = ?::uuid AND version = ?
                    """)) {
                ps.setString(1, payment.status().name());
                ps.setLong(2, payment.refundedAmount());
                ps.setString(3, payment.providerPaymentId());
                ps.setTimestamp(4, toTimestamp(payment.authorizedAt()));
                ps.setTimestamp(5, toTimestamp(payment.capturedAt()));
                ps.setString(6, payment.id());
                ps.setInt(7, expectedVersion);
                if (ps.executeUpdate() == 0) {
                    throw new ConflictException("платёж изменён другой операцией — повторите", Map.of("paymentId", payment.id()));
                }
            }

            TransactionRecord finished;
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE payment_transactions
                       SET status = ?, response = ?::jsonb, provider_ref = ?, error_code = ?, finished_at = now()
                     WHERE id = ?::uuid
                    RETURNING *
                    """)) {
                ps.setString(1, completion.status().name());
                ps.setString(2, JsonCodec.stringify(completion.outcome()));
                ps.setString(3, completion.providerRef());
                ps.setString(4, completion.errorCode());
                ps.setString(5, transactionId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    finished = mapTransaction(rs);
                }
            }

            enqueue(conn, completion.events(), payment.orderId());
            return finished;
        });
    }

    @Override
    public OpenOperations openOperations(String orderId) {
        return withConnection(conn -> {
            Payment payment = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM payments WHERE order_id = ?::uuid ORDER BY created_at DESC LIMIT 1")) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        payment = mapPayment(rs);
                    }
                }
            }
            if (payment == null) {
                return null;
            }
            List<TransactionRecord> pending = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT * FROM payment_transactions
                     WHERE payment_id = ?::uuid AND status = 'PENDING'
                     ORDER BY created_at
                    """)) {
                ps.setString(1, payment.id());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        pending.add(mapTransaction(rs));
                    }
                }
            }
            return new OpenOperations(payment, pending);
        });
    }

    @Override
    public List<StartedOperation> pending(long olderThanMs, long youngerThanMs, int limit) {
        return withConnection(conn -> {
            List<StartedOperation> list = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT t.*, to_jsonb(p) AS payment_json
                      FROM payment_transactions t
                      JOIN payments p ON p.id = t.payment_id
                     WHERE t.status = 'PENDING'
                       AND t.created_at <= now() - make_interval(secs => ?::double precision / 1000)
                       AND t.created_at >= now() - make_interval(secs => ?::double precision / 1000)
                     ORDER BY t.created_at
                     LIMIT ?
                    """)) {
                ps.setLong(1, olderThanMs);
                ps.setLong(2, youngerThanMs);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Payment pay = mapPaymentJson(rs.getString("payment_json"));
                        list.add(new StartedOperation(pay, mapTransaction(rs)));
                    }
                }
            }
            return list;
        });
    }

    @Override
    public PaymentHistory history(String orderId) {
        return withConnection(conn -> {
            List<Payment> pays = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM payments WHERE order_id = ?::uuid ORDER BY created_at")) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        pays.add(mapPayment(rs));
                    }
                }
            }
            List<TransactionRecord> txs = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT t.* FROM payment_transactions t
                      JOIN payments p ON p.id = t.payment_id
                     WHERE p.order_id = ?::uuid
                     ORDER BY t.created_at
                    """)) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        txs.add(mapTransaction(rs));
                    }
                }
            }
            return new PaymentHistory(pays, txs);
        });
    }

    @Override
    public Map<String, Object> readiness() {
        long started = System.nanoTime();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
            ps.executeQuery();
            return Map.of("status", "ok", "ms", (System.nanoTime() - started) / 1_000_000L);
        } catch (Exception ex) {
            return Map.of("status", "fail", "error", ex.getMessage() == null ? "db error" : ex.getMessage());
        }
    }

    private StartedOperation byKey(Connection conn, String key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT t.*, to_jsonb(p) AS payment_json
                  FROM payment_transactions t
                  JOIN payments p ON p.id = t.payment_id
                 WHERE t.idempotency_key = ?
                """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new StartedOperation(mapPaymentJson(rs.getString("payment_json")), mapTransaction(rs));
            }
        }
    }

    private TransactionRecord insertTransaction(
            Connection conn, String paymentId, OperationType type, long amount, String key, String corrId
    ) throws SQLException {
        String reqJson = JsonCodec.stringify(Map.of("amount", amount, "correlationId", corrId == null ? "" : corrId));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payment_transactions (payment_id, type, amount, idempotency_key, request)
                VALUES (?::uuid, ?, ?, ?, ?::jsonb)
                ON CONFLICT (idempotency_key) DO NOTHING
                RETURNING *
                """)) {
            ps.setString(1, paymentId);
            ps.setString(2, type.name());
            ps.setLong(3, amount);
            ps.setString(4, key);
            ps.setString(5, reqJson);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapTransaction(rs);
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM payment_transactions WHERE idempotency_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapTransaction(rs);
            }
        }
    }

    private void enqueue(Connection conn, List<DomainEvent> events, String orderId) throws SQLException {
        if (events == null || events.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO outbox_messages
                    (aggregate_type, aggregate_id, event_type, event_version, payload, headers)
                VALUES (?, ?::uuid, ?, ?, ?::jsonb, ?::jsonb)
                """)) {
            for (DomainEvent ev : events) {
                Map<String, Object> headers = new LinkedHashMap<>();
                headers.put("partitionKey", orderId);
                headers.put("correlationId", ev.correlationId());
                ps.setString(1, ev.aggregateType());
                ps.setString(2, ev.aggregateId());
                ps.setString(3, ev.eventType());
                ps.setInt(4, ev.eventVersion());
                ps.setString(5, JsonCodec.stringify(ev));
                ps.setString(6, JsonCodec.stringify(headers));
                ps.executeUpdate();
            }
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    private <T> T withConnection(SqlWork<T> work) {
        try (Connection conn = dataSource.getConnection()) {
            return work.run(conn);
        } catch (SQLException ex) {
            throw new IllegalStateException("ошибка SQL: " + ex.getMessage(), ex);
        }
    }

    private <T> T inTransaction(SqlWork<T> work) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prev = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                T res = work.run(conn);
                conn.commit();
                return res;
            } catch (RuntimeException | SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prev);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("ошибка транзакции SQL: " + ex.getMessage(), ex);
        }
    }

    private static Payment mapPayment(ResultSet rs) throws SQLException {
        return Payment.restore(
                rs.getObject("id", UUID.class).toString(),
                rs.getObject("order_id", UUID.class).toString(),
                rs.getObject("customer_id", UUID.class).toString(),
                rs.getLong("amount"),
                rs.getLong("refunded_amount"),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("provider_payment_id"),
                fromTimestamp(rs.getTimestamp("authorized_at")),
                fromTimestamp(rs.getTimestamp("captured_at")),
                rs.getInt("version")
        );
    }

    private static Payment mapPaymentJson(String json) {
        Map<String, Object> m = JsonCodec.parseMap(json);
        return Payment.restore(
                String.valueOf(m.get("id")),
                String.valueOf(m.get("order_id")),
                String.valueOf(m.get("customer_id")),
                ((Number) m.get("amount")).longValue(),
                ((Number) m.get("refunded_amount")).longValue(),
                PaymentStatus.valueOf(String.valueOf(m.get("status"))),
                m.get("provider_payment_id") != null ? String.valueOf(m.get("provider_payment_id")) : null,
                m.get("authorized_at") != null ? IsoDates.parse(String.valueOf(m.get("authorized_at"))) : null,
                m.get("captured_at") != null ? IsoDates.parse(String.valueOf(m.get("captured_at"))) : null,
                ((Number) m.get("version")).intValue()
        );
    }

    private static TransactionRecord mapTransaction(ResultSet rs) throws SQLException {
        String reqRaw = rs.getString("request");
        Map<String, Object> req = reqRaw != null ? JsonCodec.parseMap(reqRaw) : Map.of();
        String corr = req.get("correlationId") != null ? String.valueOf(req.get("correlationId")) : "";
        String respRaw = rs.getString("response");
        Map<String, Object> outcome = respRaw != null ? JsonCodec.parseMap(respRaw) : null;
        return new TransactionRecord(
                rs.getObject("id", UUID.class).toString(),
                rs.getObject("payment_id", UUID.class).toString(),
                OperationType.valueOf(rs.getString("type")),
                rs.getLong("amount"),
                TransactionStatus.valueOf(rs.getString("status")),
                rs.getString("idempotency_key"),
                corr,
                outcome,
                rs.getString("provider_ref"),
                rs.getString("error_code"),
                fromTimestamp(rs.getTimestamp("created_at")),
                fromTimestamp(rs.getTimestamp("finished_at"))
        );
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant fromTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
