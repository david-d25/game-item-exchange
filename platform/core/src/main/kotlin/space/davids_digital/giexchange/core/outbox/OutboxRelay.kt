package space.davids_digital.giexchange.core.outbox

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PreDestroy
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.ProducerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Publishes outbox messages to Kafka in outbox_id order and marks them as sent.
 *
 * A batch is one Kafka transaction: readers see all of it or none of it, so a batch that partly failed
 * cannot leave later messages ahead of earlier ones.
 *
 * Delivery is still at least once: if the process dies after Kafka committed a batch but before the batch
 * is marked as sent, the batch is sent again, and readers drop the duplicates.
 *
 * Must run as a single instance, otherwise messages of one market may be reordered.
 * Deployment guarantees that; the advisory lock below is a safety net for when it does not.
 */
@Component
@ConditionalOnProperty("giexchange.relay.enabled", havingValue = "true")
class OutboxRelay(
    private val jdbc: JdbcClient,
    private val producerFactory: ProducerFactory<*, *>,
    transactionManager: PlatformTransactionManager,
    registry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    // Programmatic transactions: @Transactional on a method called from this same class
    // would be silently ignored, because the call does not go through the Spring proxy.
    private val transactions = TransactionTemplate(transactionManager)

    // Created on first use and replaced after any failure. Only the scheduler thread of poll() touches it.
    private var producer: KafkaProducer<String, String>? = null

    private val sent = Counter.builder("outbox.sent")
        .description("Outbox messages published to Kafka")
        .register(registry)

    init {
        Gauge.builder("outbox.pending", this) { it.pendingCount().toDouble() }
            .description("Outbox messages not published yet")
            .register(registry)
        Gauge.builder("outbox.oldest.pending.age", this) { it.oldestPendingAgeSeconds() }
            .baseUnit("seconds")
            .description("How long the oldest unpublished message has been waiting")
            .register(registry)
    }

    @Scheduled(fixedDelayString = $$"${giexchange.relay.poll-interval:200ms}")
    fun poll() {
        try {
            // A full batch means there may be more: drain the backlog without waiting for the next tick
            while (relayBatch() == BATCH_SIZE) {
                continue
            }
        } catch (e: Exception) {
            log.warn("Outbox relay failed, the batch will be retried: {}", e.message)
        }
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    fun deleteSentMessages() {
        val deleted = jdbc.sql("delete from outbox where sent_at < now() - interval '1 day'").update()
        if (deleted > 0) {
            log.info("Deleted {} sent outbox messages", deleted)
        }
    }

    /** Sends one batch inside one database transaction. Returns the number of messages sent. */
    private fun relayBatch(): Int = transactions.execute {
        // Held until the transaction ends: two relays never send batches at the same time
        val locked = jdbc.sql("select pg_try_advisory_xact_lock(:key)")
            .param("key", LOCK_KEY)
            .query(Boolean::class.javaObjectType)
            .single()
        if (!locked) {
            return@execute 0
        }

        val batch = jdbc.sql(
            """
            select outbox_id, topic, message_key, payload from outbox
            where sent_at is null
            order by outbox_id
            limit :limit
            """
        )
            .param("limit", BATCH_SIZE)
            .query { rs, _ ->
                OutboxMessage(
                    rs.getLong("outbox_id"),
                    rs.getString("topic"),
                    rs.getString("message_key"),
                    rs.getString("payload")
                )
            }
            .list()
        if (batch.isEmpty()) {
            return@execute 0
        }

        publish(batch)

        jdbc.sql("update outbox set sent_at = now() where outbox_id in (:ids)")
            .param("ids", batch.map { it.id })
            .update()
        sent.increment(batch.size.toDouble())
        batch.size
    }

    /** Sends the batch in outbox_id order, as one Kafka transaction. */
    private fun publish(batch: List<OutboxMessage>) {
        val current = producer ?: newProducer().also { producer = it }
        try {
            current.beginTransaction()
            batch.forEach { current.send(ProducerRecord(it.topic, it.key, it.payload)) }
            // Throws if any of the sends failed
            current.commitTransaction()
        } catch (e: Exception) {
            // The next producer has the same transactional id: starting it aborts what this one left unfinished
            close()
            throw e
        }
    }

    private fun newProducer(): KafkaProducer<String, String> {
        val properties = producerFactory.configurationProperties + mapOf<String, Any>(
            // Differs between the two pods of a rolling update, so they do not fence each other
            ProducerConfig.TRANSACTIONAL_ID_CONFIG to "core-relay-${System.getenv("HOSTNAME") ?: "local"}",
            ProducerConfig.ACKS_CONFIG to "all",
            ProducerConfig.MAX_BLOCK_MS_CONFIG to MAX_BLOCK_MS,
        )
        val created = KafkaProducer(properties, StringSerializer(), StringSerializer())
        try {
            created.initTransactions()
        } catch (e: Exception) {
            created.close(Duration.ZERO)
            throw e
        }
        return created
    }

    @PreDestroy
    fun close() {
        producer?.close(Duration.ofSeconds(1))
        producer = null
    }

    private fun pendingCount(): Long =
        jdbc.sql("select count(*) from outbox where sent_at is null")
            .query(Long::class.javaObjectType)
            .single()

    private fun oldestPendingAgeSeconds(): Double =
        jdbc.sql("select coalesce(extract(epoch from now() - min(created_at)), 0) from outbox where sent_at is null")
            .query(Double::class.javaObjectType)
            .single()

    private data class OutboxMessage(val id: Long, val topic: String, val key: String, val payload: String)

    private companion object {
        const val BATCH_SIZE = 100
        const val MAX_BLOCK_MS = 10_000
        // Any number unique among the application's advisory locks
        const val LOCK_KEY = 4_101_001L
    }
}
