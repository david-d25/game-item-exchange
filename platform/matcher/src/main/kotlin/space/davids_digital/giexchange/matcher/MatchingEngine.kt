package space.davids_digital.giexchange.matcher

import space.davids_digital.giexchange.contracts.CancelOrder
import space.davids_digital.giexchange.contracts.CommandId
import space.davids_digital.giexchange.contracts.MarketKey
import space.davids_digital.giexchange.contracts.MatchResult
import space.davids_digital.giexchange.contracts.OrderCommand
import space.davids_digital.giexchange.contracts.PlaceOrder
import space.davids_digital.giexchange.contracts.TakeListing

/**
 * All order books of one partition of `orders`, plus the commands already processed.
 * Knows nothing about Kafka: commands in, results out, so it is fully testable with plain unit tests.
 */
class MatchingEngine {
    private val books = HashMap<MarketKey, OrderBook>()

    // The latest command ids in arrival order, the oldest first. Keeping all of them would make the heap grow
    // with the whole history of `orders`, which is replayed at every start.
    private val recentCommands = LinkedHashSet<CommandId>()

    fun apply(command: OrderCommand): List<MatchResult> {
        if (!recentCommands.add(command.commandId)) {
            return emptyList()
        }
        if (recentCommands.size > DEDUPLICATION_WINDOW) {
            recentCommands.remove(recentCommands.first())
        }
        val book = books.getOrPut(command.marketKey) { OrderBook() }
        val results = Results(command)
        when (command) {
            is PlaceOrder -> book.place(command, results)
            is TakeListing -> book.take(command, results)
            is CancelOrder -> book.cancel(command, results)
        }
        return results.toList()
    }

    internal companion object {
        /**
         * How many distinct commands back a repeated one is still recognized. The relay sends in order and repeats
         * only its last unconfirmed batch, 100 messages at most, so a duplicate is never further back than that,
         * no matter how long the relay was down. The rest is a safety margin.
         *
         * A count and not a time: replay must drop exactly the same commands as the first run did.
         */
        const val DEDUPLICATION_WINDOW = 10_000
    }
}
