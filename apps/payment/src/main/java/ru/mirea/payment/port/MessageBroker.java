package ru.mirea.payment.port;

import java.util.Map;

/** Порт брокера сообщений (Kafka) для публикации событий из таблицы Outbox. */
public interface MessageBroker extends AutoCloseable {
    void ensureTopic(String topic, int partitions);
    void send(String topic, String key, String value, Map<String, String> headers);
    @Override
    void close();
}
