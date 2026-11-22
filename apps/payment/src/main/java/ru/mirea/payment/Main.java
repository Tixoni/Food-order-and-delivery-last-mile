package ru.mirea.payment;

import ru.mirea.payment.app.PaymentOperationsService;
import ru.mirea.payment.app.StructuredLogger;
import ru.mirea.payment.http.AppConfig;
import ru.mirea.payment.http.PaymentHttpServer;
import ru.mirea.payment.infra.KafkaMessageBroker;
import ru.mirea.payment.infra.OutboxRelay;
import ru.mirea.payment.infra.PaymentReconciler;
import ru.mirea.payment.infra.SqlPaymentRepository;
import ru.mirea.payment.infra.YooKassaProvider;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** Точка входа сервиса платежей (ООП-реализация на Java 21). */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        AppConfig cfg = AppConfig.fromEnv();
        StructuredLogger.configure(cfg.logLevel());
        StructuredLogger logger = new StructuredLogger("main");

        SqlPaymentRepository repository = new SqlPaymentRepository(
                cfg.dbHost(), cfg.dbPort(), cfg.dbName(), cfg.dbUser(), cfg.dbPassword()
        );
        YooKassaProvider provider = new YooKassaProvider(
                cfg.providerUrl(), cfg.providerShopId(), cfg.providerSecretKey(),
                cfg.providerTimeoutMs(), cfg.providerRetryAttempts(),
                cfg.providerRetryBaseMs(), cfg.providerRetryMaxMs(),
                cfg.breakerThreshold(), cfg.breakerOpenMs()
        );
        PaymentOperationsService service = new PaymentOperationsService(
                repository, provider, cfg.inFlightMs(), Clock.systemUTC()
        );
        KafkaMessageBroker broker = new KafkaMessageBroker(cfg.kafkaBrokers(), cfg.kafkaClientId());
        OutboxRelay outboxRelay = new OutboxRelay(repository.dataSource(), broker, cfg.outboxBatchSize());
        PaymentReconciler reconciler = new PaymentReconciler(
                repository, service, outboxRelay,
                cfg.outboxPollIntervalMs(), cfg.reconcileIntervalMs(),
                cfg.reconcileAfterMs(), cfg.reconcileWindowMs(), cfg.reconcileBatchSize()
        );
        PaymentHttpServer httpServer = new PaymentHttpServer(
                cfg.port(), service, cfg.internalToken(), repository::readiness
        );

        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("остановка сервиса платежей", Map.of());
            httpServer.close();
            reconciler.close();
            broker.close();
            repository.close();
            shutdown.countDown();
        }));

        reconciler.start();
        httpServer.start();
        logger.info("сервис платежей запущен (Java)", Map.of("port", cfg.port()));
        shutdown.await();
    }
}
