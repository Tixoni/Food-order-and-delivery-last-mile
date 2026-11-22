package ru.mirea.payment.infra;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringSerializer;
import ru.mirea.payment.app.StructuredLogger;
import ru.mirea.payment.port.MessageBroker;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Реализация порта брокера сообщений на Apache Kafka. */
public final class KafkaMessageBroker implements MessageBroker {
    private final String bootstrapServers;
    private final String clientId;
    private final StructuredLogger logger = new StructuredLogger("kafka");
    private KafkaProducer<String, String> producer;
    private boolean topicReady = false;
    private long nextTopicAttemptMs = 0L;

    public KafkaMessageBroker(String bootstrapServers, String clientId) {
        this.bootstrapServers = bootstrapServers;
        this.clientId = clientId;
    }

    @Override
    public synchronized void ensureTopic(String topic, int partitions) {
        if (topicReady || System.currentTimeMillis() < nextTopicAttemptMs) {
            return;
        }
        nextTopicAttemptMs = System.currentTimeMillis() + 5_000L;
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000);
        try (AdminClient admin = AdminClient.create(props)) {
            admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1)))
                    .all()
                    .get(10, TimeUnit.SECONDS);
            topicReady = true;
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof TopicExistsException) {
                topicReady = true;
            } else {
                logger.warn("топик событий не подготовлен", Map.of("topic", topic, "error", String.valueOf(ex.getCause())));
            }
        } catch (Exception ex) {
            logger.warn("топик событий не подготовлен", Map.of("topic", topic, "error", String.valueOf(ex.getMessage())));
        }
    }

    @Override
    public synchronized void send(String topic, String key, String value, Map<String, String> headers) {
        if (producer == null) {
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ProducerConfig.CLIENT_ID_CONFIG, clientId);
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
            props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 1);
            props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10_000);
            props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000);
            producer = new KafkaProducer<>(props);
        }
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, key, value);
        headers.forEach((k, v) -> {
            if (v != null) {
                record.headers().add(k, v.getBytes(StandardCharsets.UTF_8));
            }
        });
        try {
            producer.send(record).get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
            close();
            throw new IllegalStateException("не удалось отправить событие в Kafka: " + ex.getMessage(), ex);
        }
    }

    @Override
    public synchronized void close() {
        if (producer != null) {
            try {
                producer.close();
            } finally {
                producer = null;
            }
        }
    }
}
