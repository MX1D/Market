package net.mx1d.market

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.mx1d.market.database.DatabaseManager
import net.mx1d.market.managers.BoxEntry
import net.mx1d.market.managers.NewListing
import net.mx1d.market.managers.Outcome
import net.mx1d.market.managers.Payment
import net.mx1d.market.managers.Reason
import net.mx1d.market.managers.Status
import net.mx1d.market.utils.Settings
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

private const val START_MONEY = 5000L
private const val HOUR = 3_600_000L

class DatabaseTest {
    @TempDir
    lateinit var folder: File

    private lateinit var database: DatabaseManager
    private lateinit var inspector: Connection

    private val settings = Settings(
        YamlConfiguration().apply {
            set("economy", "builtin")
            set("auction.max_price", 1_000_000)
            set("auction.bid_step.percent", 5)
            set("auction.bid_step.minimum", 1)
            set("auction.extend_seconds", 30)
            set("auction.listing_fee.flat", 10)
            set("auction.listing_fee.percent", 1)
            set("auction.sales_tax_percent", "2.5")
            set("auction.cancel", "without_bids")
        },
        Logger.getLogger("test")
    )

    private val alex = UUID.randomUUID()
    private val steve = UUID.randomUUID()
    private val carl = UUID.randomUUID()

    @BeforeTest
    fun setUp() {
        database = DatabaseManager(YamlConfiguration().apply { set("storage", "sqlite") }, folder).apply { connect() }
        inspector = DriverManager.getConnection("jdbc:sqlite:${folder.resolve("market.db")}")
        listOf(alex, steve, carl).forEach { database.openAccount(it, START_MONEY) }
    }

    @AfterTest
    fun tearDown() {
        inspector.close()
        database.close()
    }

    private fun list(seller: UUID, item: String, price: Long = 100, buyNow: Long? = null): Outcome {
        val new = NewListing(UUID.randomUUID(), seller, "seller", item.toByteArray(), item, price, buyNow, HOUR)
        return database.create(new, Payment(seller, settings.fee(price)), 0)
    }

    private fun Outcome.id() = listing?.id ?: fail("nothing is listed: $status")

    private fun bid(player: UUID, id: Long, amount: Long, now: Long = 1) = database.bid(id, "bidder", Payment(player, amount), settings, now)

    private fun number(sql: String): Long = inspector.createStatement().use { statement ->
        statement.executeQuery(sql).use { if (it.next()) it.getLong(1) else 0 }
    }

    @Test
    fun `an outbid player is refunded and the winner pays once`() {
        val id = list(alex, "sword").id()
        assertEquals(Status.TOO_LOW, bid(steve, id, 99).status)
        assertEquals(Status.OK, bid(steve, id, 100).status)
        assertEquals(Status.LEADING, bid(steve, id, 500).status)
        assertEquals(Status.TOO_LOW, bid(carl, id, 104).status)

        val refund = bid(carl, id, 105).entries.single()
        assertEquals(listOf(steve, 100L, Reason.OUTBID), listOf(refund.owner, refund.money, refund.reason))
        assertTrue(database.payOut(refund, "steve", 2))
        assertFalse(database.payOut(refund, "steve", 2), "a refund was paid twice")
        assertEquals(START_MONEY, database.balance(steve))

        val entries = database.end(id, settings, HOUR).entries.associateBy { it.reason }
        assertEquals("sword", entries.getValue(Reason.WON).data?.decodeToString())
        // 2.5% of 105 rounded down
        assertEquals(103, entries.getValue(Reason.SOLD).money)
        assertEquals(START_MONEY - 105, database.balance(carl))
        assertEquals(Status.GONE, database.end(id, settings, HOUR).status)
    }

    @Test
    fun `a bid in the last seconds pushes the end back`() {
        val id = list(alex, "sword").id()
        assertEquals(HOUR, bid(steve, id, 100, HOUR - 30_000).listing?.endsAt)
        assertEquals(HOUR + 20_000, bid(carl, id, 200, HOUR - 10_000).listing?.endsAt)
        // and one that arrives after the end is too late, no matter who ends it first
        assertEquals(Status.GONE, bid(steve, id, 300, HOUR + 20_000).status)
        assertEquals(START_MONEY - 100, database.balance(steve))
    }

    @Test
    fun `only one of many buyers gets the item`() {
        val id = list(alex, "sword", buyNow = 300).id()
        val buyers = List(20) { UUID.randomUUID() }.onEach { database.openAccount(it, 300) }

        val outcomes = runBlocking {
            buyers.map { buyer -> async(Dispatchers.Default) { database.run { buy(id, "buyer", Payment(buyer, 300), settings, 1) } } }.awaitAll()
        }

        assertEquals(1, outcomes.count { it.status == Status.OK })
        assertEquals(1, buyers.count { database.balance(it) == 0L })
        assertEquals(1, number("SELECT COUNT(*) FROM market_box WHERE item IS NOT NULL"))
    }

    @Test
    fun `an auction with bids can't be cancelled, staff can still return it`() {
        val id = list(alex, "sword").id()
        assertEquals(Status.GONE, database.cancel(id, steve, settings, 1).status)
        bid(steve, id, 100)
        assertEquals(Status.HAS_BIDS, database.cancel(id, alex, settings, 1).status)

        val entries = database.remove(id, carl, "carl", null, 1).entries
        assertEquals(setOf(alex, steve), entries.map { it.owner }.toSet())
        assertEquals(100, entries.first { it.owner == steve }.money)
    }

    @Test
    fun `an entry can only be claimed once`() {
        val entry = database.end(list(alex, "sword").id(), settings, HOUR).entries.single()
        assertEquals(1, database.claim(listOf(entry, entry)).size)
        assertTrue(database.claim(listOf(entry)).isEmpty())
        database.release(listOf(entry))
        assertEquals(1, database.loadBox(alex).size)
    }

    @Test
    fun `nothing is lost or doubled with the built-in balance`() = repeat(15) { Simulation(it, builtIn = true).run() }

    @Test
    fun `nothing is lost or doubled with an economy plugin`() = repeat(15) { Simulation(it, builtIn = false).run() }

    // Random players doing random things while the database breaks at random points.
    // Every item has its own name, so it is easy to see if one is missing or in two places.
    private inner class Simulation(private val seed: Int, private val builtIn: Boolean) {
        private val random = Random(seed)
        private val players = List(6) { UUID.randomUUID() }
        private val items = players.associateWith { mutableSetOf<String>() }
        private val wallets = players.associateWith { START_MONEY }.toMutableMap()
        private val listings = mutableListOf<Long>()
        private var now = 0L
        private var broken = 0
        private var sold = 0

        fun run() {
            inspector.createStatement().use { statement ->
                listOf("listings", "bids", "box", "payments", "balances", "log").forEach { statement.executeUpdate("DELETE FROM market_$it") }
            }
            players.forEachIndexed { index, player ->
                repeat(5) { items.getValue(player) += "item-$index-$it" }
                if (builtIn) database.openAccount(player, START_MONEY)
            }

            repeat(400) { step ->
                now += random.nextLong(HOUR / 20)
                val failing = random.nextInt(8) == 0
                if (failing) breakSomething()
                try {
                    act(players.random(random))
                } catch (_: SQLException) {
                    broken++
                } finally {
                    if (failing) inspector.createStatement().use { it.executeUpdate("DROP TRIGGER broken") }
                }
                recover()
                check(step)
            }
            assertTrue(broken > 0 && sold > 0, "seed $seed didn't test much: $broken failures, $sold sales")
        }

        private fun act(player: UUID) {
            when (random.nextInt(10)) {
                0, 1 -> create(player)
                2, 3, 4 -> bid(player)
                5 -> buy(player)
                6 -> listings.toList().forEach { id -> if (database.end(id, settings, now).listing == null) listings -= id }
                7 -> listings.randomOrNull(random)?.let { database.cancel(it, player, settings, now) }
                8 -> collect(player)
                else -> listings.randomOrNull(random)?.let { database.remove(it, player, "staff", player.takeIf { random.nextBoolean() }, now) }
            }
        }

        private fun create(player: UUID) {
            val item = items.getValue(player).randomOrNull(random) ?: return
            val price = random.nextLong(1, 800)
            val new = NewListing(
                UUID.randomUUID(), player, "player", item.toByteArray(), item, price,
                (price * 3).takeIf { random.nextBoolean() }, HOUR
            )
            items.getValue(player) -= item
            try {
                val fee = pay(player, settings.fee(price)) ?: return
                database.create(new, fee, now).listing?.let { listings += it.id }
            } finally {
                // what ItemTransfer does with the note on the player
                if (database.findListing(new.token) == null) items.getValue(player) += item
            }
        }

        private fun bid(player: UUID) {
            val listing = database.loadListings().randomOrNull(random) ?: return
            val payment = pay(player, settings.minimumBid(listing) + random.nextLong(-1, 50)) ?: return
            database.bid(listing.id, "player", payment, settings, now)
        }

        private fun buy(player: UUID) {
            val listing = database.loadListings().filter { it.buyNow != null }.randomOrNull(random) ?: return
            val payment = pay(player, listing.buyNow ?: 0) ?: return
            if (database.buy(listing.id, "player", payment, settings, now).status == Status.OK) sold++
        }

        private fun pay(player: UUID, amount: Long): Payment? {
            if (builtIn) return Payment(player, amount)
            val before = wallets.getValue(player)
            if (before < amount) return null
            val payment = Payment(player, amount, UUID.randomUUID())
            database.openPayment(payment, before * 100)
            // a crash right here, nothing has moved yet
            if (random.nextInt(10) == 0) throw SQLException("gone before the money moved")
            wallets[player] = before - amount
            if (random.nextInt(10) == 0) throw SQLException("gone after the money moved")
            return payment
        }

        private fun collect(player: UUID) = database.loadBox(player).forEach { entry ->
            if (entry.data == null) payOut(entry) else {
                database.claim(listOf(entry))
                val received = random.nextInt(4) != 0
                if (received) items.getValue(player) += entry.data.decodeToString()
                // the item tells on which side it is, like the note next to the inventory
                try {
                    if (received) database.finish(listOf(entry), "player", now) else database.release(listOf(entry))
                } catch (e: SQLException) {
                    inspector.createStatement().use { it.executeUpdate("DROP TRIGGER IF EXISTS broken") }
                    if (received) database.finish(listOf(entry), "player", now) else database.release(listOf(entry))
                    inspector.createStatement().use { it.executeUpdate("CREATE TRIGGER broken BEFORE INSERT ON market_bids BEGIN SELECT 1; END") }
                    throw e
                }
            }
        }

        private fun payOut(entry: BoxEntry) {
            if (builtIn) {
                database.payOut(entry, "player", now)
                return
            }
            val before = wallets.getValue(entry.owner)
            database.claim(listOf(entry), before * 100)
            if (random.nextInt(10) == 0) throw SQLException("gone before the money moved")
            wallets[entry.owner] = before + entry.money
            database.finish(listOf(entry), "player", now)
        }

        // the same comparison PaymentManager makes after a crash
        private fun recover() {
            database.openPayments(null).forEach {
                if (wallets.getValue(it.player) * 100 == it.before) database.dropPayment(it.id) else database.refundPayment(it, now)
            }
            database.openPayouts(null).forEach { database.finishPayout(it, wallets.getValue(it.player) * 100 != it.before, now) }
            listings.clear()
            listings += database.loadListings().map { it.id }
        }

        private fun breakSomething() {
            val table = listOf("listings", "bids", "box", "payments", "balances", "log").random(random)
            val event = listOf("INSERT", "UPDATE", "DELETE").random(random)
            inspector.createStatement().use {
                it.executeUpdate("CREATE TRIGGER broken BEFORE $event ON market_$table BEGIN SELECT RAISE(ABORT, 'broken'); END")
            }
        }

        private fun check(step: Int) {
            val stored = inspector.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT item_name FROM market_listings WHERE state = 'ACTIVE' UNION ALL SELECT item_name FROM market_box WHERE item IS NOT NULL"
                ).use { buildList { while (it.next()) add(it.getString(1)) } }
            }
            val everywhere = (items.values.flatten() + stored).sorted()
            val expected = players.indices.flatMap { index -> List(5) { "item-$index-$it" } }.sorted()
            assertEquals(expected, everywhere, "items, seed $seed step $step")

            val money = (if (builtIn) number("SELECT SUM(balance) FROM market_balances") else wallets.values.sum()) +
                number("SELECT SUM(money) FROM market_box") +
                number("SELECT SUM(amount) FROM market_payments") +
                number("SELECT SUM(bid) FROM market_listings WHERE state = 'ACTIVE'") +
                number("SELECT SUM(amount) FROM market_log WHERE action IN ('FEE', 'TAX')")
            assertEquals(players.size * START_MONEY, money, "money, seed $seed step $step")
        }
    }
}
