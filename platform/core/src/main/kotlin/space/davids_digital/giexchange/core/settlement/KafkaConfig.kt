package space.davids_digital.giexchange.core.settlement

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.listener.RetryListener
import org.springframework.util.backoff.FixedBackOff

@Configuration
class KafkaConfig {
    /**
     * By default, Spring Kafka retries a failed record a few times and then skips it with a log line.
     * For match results that means silently losing money or items. Here a failed result is retried
     * every five seconds forever: the partition stops, which is loud and visible as growing consumer lag,
     * and it resumes by itself once the cause is fixed.
     */
    @Bean
    fun kafkaErrorHandler(registry: MeterRegistry): CommonErrorHandler {
        val failures = Counter.builder("exchange.settlement.failures")
            .description("Failed attempts to apply a match result")
            .register(registry)
        val handler = DefaultErrorHandler(FixedBackOff(5_000L, FixedBackOff.UNLIMITED_ATTEMPTS))
        // Spring Kafka says next to nothing about retries, so a stalled partition would go unnoticed
        handler.setRetryListeners(RetryListener { record, error, attempt ->
            failures.increment()
            // The first failures, then about once a minute
            if (attempt <= 3 || attempt % 12 == 0) {
                log.error(
                    "Settlement is stuck at {}-{} offset {}, attempt {}: {}",
                    record.topic(), record.partition(), record.offset(), attempt, record.value(), error,
                )
            }
        })
        return handler
    }

    private val log = LoggerFactory.getLogger(KafkaConfig::class.java)
}
