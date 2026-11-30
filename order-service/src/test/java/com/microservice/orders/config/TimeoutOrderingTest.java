package com.microservice.orders.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.DurationStyle;

/**
 * Guards an ordering between two settings in different services.
 *
 * <p>When an online payment times out, the order keeps its stock reservations and the client
 * retries with the same Idempotency-Key. The order service accepts that retry only once the failed
 * attempt's idempotency record has expired ({@code idempotency.record-ttl}); before that it answers
 * 409. Meanwhile product-service returns the stock of reservations older than
 * {@code inventory.reservation.duration}. If the record outlives the reservation, every such retry
 * finds its stock already released: recovery captures the payment, cannot commit the stock,
 * refunds, and the order fails. So the record must expire first.
 *
 * <p>The values live in {@code config-repo}, next to this module. The test is skipped when the
 * module is built on its own without that folder.
 */
class TimeoutOrderingTest {

    private static final Path CONFIG_REPO = Path.of("..", "config-repo");

    @Test
    void idempotencyRecordExpiresBeforeTheStockReservation() throws IOException {
        assumeTrue(Files.isDirectory(CONFIG_REPO), "config-repo not found next to order-service");

        List<Duration> recordTtls = values("order-service", "idempotency.record-ttl");
        List<Duration> reservationDurations = values("product-service", "inventory.reservation.duration");
        assertThat(recordTtls).as("idempotency.record-ttl in config-repo").isNotEmpty();
        assertThat(reservationDurations).as("inventory.reservation.duration in config-repo").isNotEmpty();

        Duration longestRecordTtl = recordTtls.stream().max(Duration::compareTo).orElseThrow();
        Duration shortestReservation = reservationDurations.stream().min(Duration::compareTo).orElseThrow();
        assertThat(longestRecordTtl)
                .as("order-service idempotency.record-ttl (%s) must be shorter than product-service "
                        + "inventory.reservation.duration (%s), or a retry after a payment timeout "
                        + "always finds its stock released", longestRecordTtl, shortestReservation)
                .isLessThan(shortestReservation);
    }

    /** The property's value in the service's base file and in every profile file that sets it. */
    private static List<Duration> values(String service, String key) throws IOException {
        List<Duration> values = new ArrayList<>();
        try (Stream<Path> files = Files.list(CONFIG_REPO)) {
            for (Path file : files.filter(f -> isFileOf(f, service)).toList()) {
                Properties properties = new Properties();
                try (Reader reader = Files.newBufferedReader(file)) {
                    properties.load(reader);
                }
                String value = properties.getProperty(key);
                if (value != null) {
                    values.add(DurationStyle.detectAndParse(value.trim()));
                }
            }
        }
        return values;
    }

    private static boolean isFileOf(Path file, String service) {
        String name = file.getFileName().toString();
        return name.equals(service + ".properties")
                || (name.startsWith(service + "-") && name.endsWith(".properties"));
    }
}
