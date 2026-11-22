package ru.mirea.payment.infra;

import ru.mirea.payment.app.JsonCodec;
import ru.mirea.payment.app.PaymentEvents;
import ru.mirea.payment.port.MessageBroker;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Фоновый публикатор Outbox в Kafka с выборкой FOR UPDATE SKIP LOCKED. */
public final class OutboxRelay {
    private static final int PARTITIONS = 3;

    private final DataSource dataSource;
    private final MessageBroker broker;
    private final int batchSize;

    public OutboxRelay(DataSource dataSource, MessageBroker broker, int batchSize) {
        this.dataSource = dataSource;
        this.broker = broker;
        this.batchSize = batchSize;
    }

    public int publishBatch() {
        broker.ensureTopic(PaymentEvents.TOPIC, PARTITIONS);
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                List<Long> ids = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, aggregate_id, payload, headers
                          FROM outbox_messages
                         WHERE published_at IS NULL
                         ORDER BY id
                         LIMIT ?
                           FOR UPDATE SKIP LOCKED
                        """)) {
                    ps.setInt(1, batchSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long id = rs.getLong("id");
                            String aggId = rs.getString("aggregate_id");
                            String payload = rs.getString("payload");
                            String headersRaw = rs.getString("headers");
                            Map<String, Object> rawHeaders = headersRaw != null ? JsonCodec.parseMap(headersRaw) : Map.of();
                            Map<String, String> headers = new LinkedHashMap<>();
                            rawHeaders.forEach((k, v) -> {
                                if (v != null) {
                                    headers.put(k, String.valueOf(v));
                                }
                            });
                            String key = headers.getOrDefault("partitionKey", aggId);
                            broker.send(PaymentEvents.TOPIC, key, payload, headers);
                            ids.add(id);
                        }
                    }
                }
                if (!ids.isEmpty()) {
                    Array sqlIds = conn.createArrayOf("bigint", ids.toArray(Long[]::new));
                    try (PreparedStatement upd = conn.prepareStatement(
                            "UPDATE outbox_messages SET published_at = now() WHERE id = ANY(?)")) {
                        upd.setArray(1, sqlIds);
                        upd.executeUpdate();
                    }
                }
                conn.commit();
                return ids.size();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (Exception ex) {
            throw new IllegalStateException("сбой публикации outbox: " + ex.getMessage(), ex);
        }
    }
}
