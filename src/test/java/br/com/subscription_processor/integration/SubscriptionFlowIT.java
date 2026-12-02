package br.com.subscription_processor.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import br.com.subscription_processor.TestcontainersConfiguration;
import br.com.subscription_processor.config.RabbitMQConfig;
import io.github.highsamz.kareca.rabbitmq.Kareca;
import io.github.highsamz.kareca.rabbitmq.Observation;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.testcontainers.containers.RabbitMQContainer;

/**
 * End-to-end tests of the event flow, with the real application, PostgreSQL and RabbitMQ.
 *
 * <p>KarecaMQ observes RabbitMQ (through its Firehose tracer) and proves what happened at the
 * broker: the event was published and delivered to the consumer, and how many times. Whether the
 * subscription was processed is checked separately, through the application's REST API.
 *
 * <p>Requires Docker, and KarecaMQ installed in the local Maven repository (see README).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class SubscriptionFlowIT {

    private static final String QUEUE = RabbitMQConfig.SUBSCRIPTION_QUEUE;

    /**
     * The consumer has no retry policy: a successfully handled event is never redelivered. Two
     * seconds without new deliveries is therefore enough to trust an exact count.
     */
    private static final Duration QUIET_PERIOD = Duration.ofSeconds(2);

    @Autowired
    private RabbitMQContainer rabbit;

    @Autowired
    private TestRestTemplate rest;

    private Kareca kareca;

    @BeforeEach
    void connectKareca() throws Exception {
        // The test owns this broker, so it may switch tracing on. KarecaMQ never does it by itself.
        rabbit.execInContainer("rabbitmqctl", "trace_on");
        kareca = Kareca.connect(rabbit.getAmqpUrl());
    }

    @AfterEach
    void closeKareca() throws Exception {
        kareca.close();
    }

    private static String event(String subscriptionId, String eventType) {
        return "{\"subscriptionId\":\"" + subscriptionId + "\",\"eventType\":\"" + eventType + "\"}";
    }

    @Test
    void aPurchaseIsDeliveredOnceAndActivatesTheSubscription() throws Exception {
        String id = UUID.randomUUID().toString();
        String subscriptionId = "sub_" + id;

        try (Observation observation = kareca.observe().correlationId(id).start()) {
            kareca.publishJson("", QUEUE, event(subscriptionId, "SUBSCRIPTION_PURCHASED"), id);

            observation.assertThat()
                    .within(Duration.ofSeconds(15))
                    .withQuietPeriod(QUIET_PERIOD)
                    .wasPublishedTo("amq.default")
                    .wasDeliveredTo(QUEUE)
                    .deliveryCount(QUEUE, 1);
        }

        // Delivery does not prove processing: check the business result through the API.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ResponseEntity<Map> response = rest.getForEntity("/subscriptions/" + subscriptionId, Map.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsEntry("status", "ACTIVE");
        });
    }

    @Test
    void aCancellationOfAnUnknownSubscriptionIsDeliveredOnceAndNotRetried() throws Exception {
        String id = UUID.randomUUID().toString();
        String unknown = "sub_never_purchased_" + id;

        try (Observation observation = kareca.observe().correlationId(id).start()) {
            kareca.publishJson("", QUEUE, event(unknown, "SUBSCRIPTION_CANCELED"), id);

            // A business error is handled in the consumer: one delivery, no redelivery loop.
            observation.assertThat()
                    .within(Duration.ofSeconds(15))
                    .withQuietPeriod(QUIET_PERIOD)
                    .deliveryCount(QUEUE, 1);
        }

        assertThat(rest.getForEntity("/subscriptions/" + unknown, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void anInvalidEventTypeIsDeliveredOnceAndNotRetried() throws Exception {
        String id = UUID.randomUUID().toString();

        try (Observation observation = kareca.observe().correlationId(id).start()) {
            kareca.publishJson("", QUEUE, event("sub_" + id, "SUBSCRIPTION_UNKNOWN"), id);

            observation.assertThat()
                    .within(Duration.ofSeconds(15))
                    .withQuietPeriod(QUIET_PERIOD)
                    .deliveryCount(QUEUE, 1);
        }
    }
}
