package net.mx1d.market.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import net.mx1d.market.managers.Bid
import net.mx1d.market.managers.BoxEntry
import net.mx1d.market.managers.Listing
import net.mx1d.market.managers.LogEntry
import net.mx1d.market.managers.NewListing
import net.mx1d.market.managers.OpenTransfer
import net.mx1d.market.managers.Outcome
import net.mx1d.market.managers.Payment
import net.mx1d.market.managers.Reason
import net.mx1d.market.managers.Status
import net.mx1d.market.utils.Settings
import org.bukkit.configuration.ConfigurationSection
import java.io.File
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Every change of owner is one transaction. A row in market_box is something a player still has to get,
// a row in market_payments is money taken through Vault that isn't part of an auction yet.
class DatabaseManager(private val config: ConfigurationSection, private val folder: File) {
    private val storage = config.getString("storage").orEmpty().lowercase()

    // a single thread, so changes happen one after the other and the cache sees them in the same order
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "Market database") }
    private val dispatcher = executor.asCoroutineDispatcher()

    // mysql can still finish a commit we stopped waiting for, a locking read waits for it. sqlite can't do that
    private val lock = if (storage == "mysql") " FOR UPDATE" else ""

    private var dataSource: HikariDataSource? = null

    fun connect() {
        // guessing would start everybody over on an empty database
        if (storage != "mysql" && storage != "sqlite") throw SQLException("storage has to be sqlite or mysql, not '$storage'")

        val hikari = HikariConfig().apply {
            poolName = "Market"
            maximumPoolSize = 2
            connectionTimeout = 5000
            // -1 so the pool doesn't throw its own exception before we try a connection
            initializationFailTimeout = -1
        }

        if (storage == "mysql") {
            val section = config.getConfigurationSection("mysql")
            hikari.driverClassName = "com.mysql.cj.jdbc.Driver"
            hikari.jdbcUrl = "jdbc:mysql://${section?.getString("host")}:${section?.getInt("port")}/${section?.getString("database")}"
            hikari.username = section?.getString("username")
            hikari.password = section?.getString("password")
            hikari.addDataSourceProperty("connectTimeout", "5000")
            hikari.addDataSourceProperty("socketTimeout", "10000")
        } else {
            folder.mkdirs()
            hikari.driverClassName = "org.sqlite.JDBC"
            hikari.jdbcUrl = "jdbc:sqlite:${folder.resolve("market.db")}"
            hikari.addDataSourceProperty("journal_mode", "WAL")
            hikari.addDataSourceProperty("synchronous", "FULL")
            // sqlite only allows one writer
            hikari.maximumPoolSize = 1
        }

        dataSource = HikariDataSource(hikari)
        createTables()
    }

    suspend fun <T> run(block: DatabaseManager.() -> T): T = withContext(dispatcher) { block() }

    fun close(): Boolean {
        executor.shutdown()
        val finished = executor.awaitTermination(15, TimeUnit.SECONDS)
        dataSource?.close()
        return finished
    }

    // auctions

    fun loadListings(): List<Listing> = connection().use { connection ->
        val bids = connection.query("SELECT b.* FROM market_bids b JOIN market_listings l ON l.id = b.listing WHERE l.state = 'ACTIVE' ORDER BY b.amount") {
            it.getLong("listing") to it.toBid()
        }.groupBy({ it.first }, { it.second })
        connection.query("SELECT * FROM market_listings WHERE state = 'ACTIVE'") { it.toListing(bids[it.getLong("id")].orEmpty()) }
    }

    fun loadListing(id: Long): Listing? = transaction { it.active(id) }

    fun findListing(token: UUID): Long? = transaction { connection ->
        connection.query("SELECT id FROM market_listings WHERE token = ?$lock", token) { it.getLong("id") }.firstOrNull()
    }

    fun create(new: NewListing, fee: Payment, now: Long): Outcome = transaction { connection ->
        if (!connection.take(fee)) return@transaction connection.refuse(Status.NO_MONEY, null, fee, new.itemName, 0, now)

        connection.update(
            "INSERT INTO market_listings (token, seller, seller_name, item, item_name, start_price, buy_now, created_at, ends_at, state) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE')",
            new.token, new.seller, new.sellerName, new.data, new.itemName, new.startPrice, new.buyNow, now, now + new.duration
        )
        val listing = connection.query("SELECT * FROM market_listings WHERE token = ?", new.token) { it.toListing(emptyList()) }.first()
        connection.log(now, new.seller, new.sellerName, "LISTED", listing, listing.startPrice)
        if (fee.amount > 0) connection.log(now, new.seller, new.sellerName, "FEE", listing, fee.amount)
        Outcome(Status.OK, listing)
    }

    fun bid(id: Long, name: String, payment: Payment, settings: Settings, now: Long): Outcome = transaction { connection ->
        val listing = connection.active(id) ?: return@transaction connection.refuse(Status.GONE, null, payment, "", id, now)
        val status = settings.checkBid(listing, payment.player, payment.amount, now)
        if (status != Status.OK) return@transaction connection.refuse(status, listing, payment, listing.itemName, id, now)
        if (!connection.take(payment)) return@transaction connection.refuse(Status.NO_MONEY, listing, payment, listing.itemName, id, now)

        // a late bid pushes the end back, so nobody wins by being the last to click
        val endsAt = maxOf(listing.endsAt, now + settings.extendMillis)
        val changed = connection.update(
            "UPDATE market_listings SET bidder = ?, bid = ?, ends_at = ? WHERE id = ? AND state = 'ACTIVE' AND bid = ?",
            payment.player, payment.amount, endsAt, id, listing.topBid?.amount ?: 0
        )
        if (changed != 1) throw SQLException("listing $id was changed by something else")
        connection.update(
            "INSERT INTO market_bids (listing, amount, bidder, name, time) VALUES (?, ?, ?, ?, ?)",
            id, payment.amount, payment.player, name, now
        )
        connection.log(now, payment.player, name, "BID", listing, payment.amount)
        Outcome(Status.OK, connection.active(id), listOfNotNull(connection.refundTopBid(listing, Reason.OUTBID, now)))
    }

    fun buy(id: Long, name: String, payment: Payment, settings: Settings, now: Long): Outcome = transaction { connection ->
        val listing = connection.active(id) ?: return@transaction connection.refuse(Status.GONE, null, payment, "", id, now)
        val status = settings.checkBuy(listing, payment.player, payment.amount, now)
        if (status != Status.OK) return@transaction connection.refuse(status, listing, payment, listing.itemName, id, now)
        if (!connection.take(payment)) return@transaction connection.refuse(Status.NO_MONEY, listing, payment, listing.itemName, id, now)

        // the highest bidder can buy it too, and gets the bid back like everybody else
        val reason = if (listing.topBid?.bidder == payment.player) Reason.REFUND else Reason.OUTBID
        val refund = connection.refundTopBid(listing, reason, now)
        Outcome(Status.OK, null, listOfNotNull(refund) + connection.sell(listing, payment.player, name, payment.amount, Reason.BOUGHT, settings, now))
    }

    // the time is up, the highest bidder gets the item or it goes back to the seller
    fun end(id: Long, settings: Settings, now: Long): Outcome = transaction { connection ->
        val listing = connection.active(id) ?: return@transaction Outcome(Status.GONE, null)
        if (listing.endsAt > now) return@transaction Outcome(Status.GONE, listing)

        val winner = listing.topBid
        if (winner != null) {
            return@transaction Outcome(Status.OK, null, connection.sell(listing, winner.bidder, winner.name, winner.amount, Reason.WON, settings, now))
        }
        connection.close(listing, "EXPIRED")
        connection.log(now, listing.seller, listing.sellerName, "EXPIRED", listing, 0)
        Outcome(Status.OK, null, listOf(connection.box(listing.seller, listing.data, 0, listing.itemName, Reason.EXPIRED, id, now)))
    }

    fun cancel(id: Long, player: UUID, settings: Settings, now: Long): Outcome = transaction { connection ->
        val listing = connection.active(id) ?: return@transaction Outcome(Status.GONE, null)
        val status = settings.checkCancel(listing, player, now)
        if (status != Status.OK) return@transaction Outcome(status, listing)
        connection.takeDown(listing, player, listing.sellerName, "CANCELLED", Reason.CANCELLED, now)
    }

    // done by staff, the item goes back to the seller or into the box of whoever took it
    fun remove(id: Long, staff: UUID, staffName: String, receiver: UUID?, now: Long): Outcome = transaction { connection ->
        val listing = connection.active(id) ?: return@transaction Outcome(Status.GONE, null)
        connection.takeDown(listing, receiver ?: listing.seller, staffName, if (receiver == null) "RETURNED" else "REMOVED", Reason.REMOVED, now, staff)
    }

    // collection box

    fun loadBox(owner: UUID): List<BoxEntry> = connection().use { connection ->
        connection.query("SELECT * FROM market_box WHERE owner = ? AND state = 'WAITING' ORDER BY created_at", owner) { it.toBoxEntry() }
    }

    // items that were on their way into an inventory
    fun loadHandedOver(owner: UUID): List<BoxEntry> = connection().use { connection ->
        connection.query("SELECT * FROM market_box WHERE owner = ? AND state = 'HANDING' AND item IS NOT NULL", owner) { it.toBoxEntry() }
    }

    // a claimed entry can't be claimed a second time, before is only needed for money paid through Vault
    fun claim(entries: List<BoxEntry>, before: Long? = null): List<BoxEntry> = transaction { connection ->
        entries.filter {
            connection.update("UPDATE market_box SET state = 'HANDING', balance_before = ? WHERE id = ? AND state = 'WAITING'", before, it.id) == 1
        }
    }

    fun release(entries: List<BoxEntry>) = transaction { connection ->
        entries.forEach { connection.update("UPDATE market_box SET state = 'WAITING' WHERE id = ? AND state = 'HANDING'", it.id) }
    }

    fun finish(entries: List<BoxEntry>, name: String, now: Long) = transaction { connection ->
        entries.forEach {
            if (connection.update("DELETE FROM market_box WHERE id = ? AND state = 'HANDING'", it.id) == 1) {
                connection.logCollected(it.owner, name, it.listing, it.money, it.itemName, now)
            }
        }
    }

    // built-in balance

    fun openAccount(player: UUID, startBalance: Long) = transaction { it.openAccount(player, startBalance) }

    fun balance(player: UUID): Long = connection().use { connection ->
        connection.query("SELECT balance FROM market_balances WHERE player = ?", player) { it.getLong("balance") }.firstOrNull() ?: 0
    }

    // false when the balance would go below zero or above what a player can have
    fun changeBalance(player: UUID, name: String, change: Long, startBalance: Long, now: Long): Boolean = transaction { connection ->
        connection.openAccount(player, startBalance)
        val changed = connection.changeBalance(player, change)
        if (changed) connection.log(now, player, name, "BALANCE", null, change)
        changed
    }

    // false when it was already collected or the balance is full
    fun payOut(entry: BoxEntry, name: String, now: Long): Boolean = transaction { connection ->
        val waiting = connection.query("SELECT id FROM market_box WHERE id = ? AND state = 'WAITING'", entry.id) { it.getString("id") }
        if (waiting.isEmpty() || !connection.changeBalance(entry.owner, entry.money)) return@transaction false
        if (connection.update("DELETE FROM market_box WHERE id = ? AND state = 'WAITING'", entry.id) != 1) {
            throw SQLException("box entry ${entry.id} was changed by something else")
        }
        connection.logCollected(entry.owner, name, entry.listing, entry.money, entry.itemName, now)
        true
    }

    // transfers with an economy plugin

    fun openPayment(payment: Payment, before: Long) = transaction { connection ->
        connection.update(
            "INSERT INTO market_payments (id, player, amount, balance_before, state) VALUES (?, ?, ?, ?, 'OPEN')",
            payment.token, payment.player, payment.amount, before
        )
    }

    fun dropPayment(id: UUID) = transaction { connection ->
        connection.update("DELETE FROM market_payments WHERE id = ?", id)
    }

    // the money was taken but nothing was bought with it
    fun refundPayment(transfer: OpenTransfer, now: Long): Outcome = transaction { connection ->
        connection.refuse(Status.GONE, null, Payment(transfer.player, transfer.amount, transfer.id), "", 0, now)
    }

    fun openPayments(player: UUID?): List<OpenTransfer> = openTransfers("SELECT id, player, amount, balance_before FROM market_payments WHERE state = 'OPEN'", player)

    fun openPayouts(player: UUID?): List<OpenTransfer> =
        openTransfers("SELECT id, owner AS player, money AS amount, balance_before FROM market_box WHERE state = 'HANDING' AND item IS NULL", player)

    // for payouts that were cut off, see PaymentManager.settle
    fun finishPayout(transfer: OpenTransfer, paid: Boolean, now: Long) = transaction { connection ->
        if (!paid) {
            connection.update("UPDATE market_box SET state = 'WAITING' WHERE id = ? AND state = 'HANDING'", transfer.id)
        } else if (connection.update("DELETE FROM market_box WHERE id = ? AND state = 'HANDING'", transfer.id) == 1) {
            connection.logCollected(transfer.player, "", 0, transfer.amount, "", now)
        }
    }

    // nobody can tell if the economy plugin did its part, staff has to decide
    fun markUnclear(id: UUID, now: Long) = transaction { connection ->
        connection.update("UPDATE market_payments SET state = 'UNCLEAR' WHERE id = ?", id)
        connection.update("UPDATE market_box SET state = 'UNCLEAR' WHERE id = ?", id)
        connection.unclear().filter { it.id == id }.forEach { connection.log(now, it.player, "", "UNCLEAR", null, it.amount) }
    }

    fun loadUnclear(): List<OpenTransfer> = connection().use { it.unclear() }

    // either the player gets the money or it is written off as already paid
    fun settleUnclear(id: UUID, pay: Boolean, staffName: String, now: Long): List<BoxEntry>? = transaction { connection ->
        val transfer = connection.unclear().find { it.id == id } ?: return@transaction null
        val deleted = connection.update("DELETE FROM market_payments WHERE id = ?", id) + connection.update("DELETE FROM market_box WHERE id = ?", id)
        // settled by an earlier try that mysql finished late
        if (deleted == 0) return@transaction null
        connection.log(now, transfer.player, staffName, if (pay) "SETTLED_PAID" else "SETTLED_DROPPED", null, transfer.amount)
        if (pay) listOf(connection.box(transfer.player, null, transfer.amount, "", Reason.REFUND, 0, now)) else emptyList()
    }

    // log

    fun loadLog(name: String, page: Int): List<LogEntry> = loadLog("name = ?", name, page)

    fun loadLog(listing: Long, page: Int): List<LogEntry> = loadLog("listing = ?", listing, page)

    private fun loadLog(condition: String, value: Any, page: Int): List<LogEntry> = connection().use { connection ->
        connection.query("SELECT * FROM market_log WHERE $condition ORDER BY id DESC LIMIT $LOG_PAGE OFFSET ${page.toLong() * LOG_PAGE}", value) {
            LogEntry(it.getLong("time"), it.getString("name"), it.getString("action"), it.getLong("listing"), it.getLong("amount"), it.getString("item_name"))
        }
    }

    private fun Connection.active(id: Long): Listing? {
        val locked = query("SELECT id FROM market_listings WHERE id = ? AND state = 'ACTIVE'$lock", id) { it.getLong("id") }
        if (locked.isEmpty()) return null
        val bids = query("SELECT * FROM market_bids WHERE listing = ? ORDER BY amount", id) { it.toBid() }
        return query("SELECT * FROM market_listings WHERE id = ?", id) { it.toListing(bids) }.firstOrNull()
    }

    private fun Connection.close(listing: Listing, state: String) {
        val changed = update("UPDATE market_listings SET state = ? WHERE id = ? AND state = 'ACTIVE'", state, listing.id)
        if (changed != 1) throw SQLException("listing ${listing.id} was changed by something else")
    }

    private fun Connection.sell(listing: Listing, buyer: UUID, name: String, price: Long, reason: Reason, settings: Settings, now: Long): List<BoxEntry> {
        val tax = settings.tax(price)
        close(listing, "SOLD")
        log(now, buyer, name, reason.name, listing, price)
        log(now, listing.seller, listing.sellerName, "SOLD", listing, price - tax)
        if (tax > 0) log(now, listing.seller, listing.sellerName, "TAX", listing, tax)
        return listOfNotNull(
            box(buyer, listing.data, 0, listing.itemName, reason, listing.id, now),
            if (price > tax) box(listing.seller, null, price - tax, listing.itemName, Reason.SOLD, listing.id, now) else null
        )
    }

    private fun Connection.takeDown(
        listing: Listing, receiver: UUID, name: String, state: String, reason: Reason, now: Long, actor: UUID = receiver
    ): Outcome {
        close(listing, state)
        log(now, actor, name, state, listing, 0)
        return Outcome(
            Status.OK, null,
            listOfNotNull(refundTopBid(listing, Reason.REMOVED, now), box(receiver, listing.data, 0, listing.itemName, reason, listing.id, now))
        )
    }

    private fun Connection.refundTopBid(listing: Listing, reason: Reason, now: Long) =
        listing.topBid?.let { box(it.bidder, null, it.amount, listing.itemName, reason, listing.id, now) }

    private fun Connection.box(owner: UUID, data: ByteArray?, money: Long, itemName: String, reason: Reason, listing: Long, now: Long): BoxEntry {
        val entry = BoxEntry(UUID.randomUUID(), owner, data, money, itemName, reason, listing, now)
        update(
            "INSERT INTO market_box (id, owner, item, money, item_name, reason, listing, created_at, state) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'WAITING')",
            entry.id, owner, data, money, itemName, reason, listing, now
        )
        return entry
    }

    private fun Connection.take(payment: Payment): Boolean = when {
        payment.amount == 0L -> true
        payment.token != null -> update("DELETE FROM market_payments WHERE id = ? AND state = 'OPEN'", payment.token) == 1
        else -> changeBalance(payment.player, -payment.amount)
    }

    // money that already left the economy plugin goes to the box, the built-in balance hasn't been touched yet
    private fun Connection.refuse(status: Status, listing: Listing?, payment: Payment, itemName: String, id: Long, now: Long): Outcome {
        val refunded = payment.token != null && take(payment)
        return Outcome(status, listing, if (refunded) listOf(box(payment.player, null, payment.amount, itemName, Reason.REFUND, id, now)) else emptyList())
    }

    private fun Connection.openAccount(player: UUID, startBalance: Long) {
        val exists = query("SELECT player FROM market_balances WHERE player = ?", player) { it.getString("player") }.isNotEmpty()
        if (!exists) update("INSERT INTO market_balances (player, balance) VALUES (?, ?)", player, startBalance)
    }

    private fun Connection.changeBalance(player: UUID, change: Long): Boolean {
        val balance = query("SELECT balance FROM market_balances WHERE player = ?", player) { it.getLong("balance") }.firstOrNull()
        val next = (balance ?: 0) + change
        if (next !in 0..HIGHEST_BALANCE) return false
        if (balance == null) return update("INSERT INTO market_balances (player, balance) VALUES (?, ?)", player, next) == 1
        // nothing may have come in between
        if (update("UPDATE market_balances SET balance = ? WHERE player = ? AND balance = ?", next, player, balance) != 1) {
            throw SQLException("the balance of $player was changed by something else")
        }
        return true
    }

    private fun Connection.unclear(): List<OpenTransfer> =
        query("SELECT id, player, amount, balance_before FROM market_payments WHERE state = 'UNCLEAR'") { it.toOpenTransfer() } +
            query("SELECT id, owner AS player, money AS amount, balance_before FROM market_box WHERE state = 'UNCLEAR'") { it.toOpenTransfer() }

    private fun openTransfers(sql: String, player: UUID?): List<OpenTransfer> = connection().use { connection ->
        connection.query(sql + lock) { it.toOpenTransfer() }.filter { player == null || it.player == player }
    }

    private fun Connection.logCollected(player: UUID, name: String, listing: Long, amount: Long, itemName: String, now: Long) {
        update(
            "INSERT INTO market_log (time, player, name, action, listing, amount, item_name) VALUES (?, ?, ?, 'COLLECTED', ?, ?, ?)",
            now, player, name, listing, amount, itemName
        )
    }

    private fun Connection.log(now: Long, player: UUID, name: String, action: String, listing: Listing?, amount: Long) {
        update(
            "INSERT INTO market_log (time, player, name, action, listing, amount, item_name) VALUES (?, ?, ?, ?, ?, ?, ?)",
            now, player, name, action, listing?.id ?: 0, amount, listing?.itemName.orEmpty()
        )
    }

    private fun createTables() {
        val mysql = storage == "mysql"
        val id = if (mysql) "BIGINT AUTO_INCREMENT PRIMARY KEY" else "INTEGER PRIMARY KEY AUTOINCREMENT"
        val options = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4" else ""
        listOf(
            // ended auctions stay, a player who comes back after a crash is checked against them
            "market_listings (id $id, token VARCHAR(36) NOT NULL UNIQUE, seller VARCHAR(36) NOT NULL, seller_name VARCHAR(32) NOT NULL, " +
                "item MEDIUMBLOB NOT NULL, item_name VARCHAR(255) NOT NULL, start_price BIGINT NOT NULL, buy_now BIGINT, " +
                "bidder VARCHAR(36), bid BIGINT NOT NULL DEFAULT 0, created_at BIGINT NOT NULL, ends_at BIGINT NOT NULL, " +
                "state VARCHAR(16) NOT NULL, UNIQUE (state, id))",
            "market_bids (listing BIGINT NOT NULL, amount BIGINT NOT NULL, bidder VARCHAR(36) NOT NULL, name VARCHAR(32) NOT NULL, " +
                "time BIGINT NOT NULL, PRIMARY KEY (listing, amount))",
            "market_box (id VARCHAR(36) PRIMARY KEY, owner VARCHAR(36) NOT NULL, item MEDIUMBLOB, money BIGINT NOT NULL, " +
                "item_name VARCHAR(255) NOT NULL, reason VARCHAR(16) NOT NULL, listing BIGINT NOT NULL, created_at BIGINT NOT NULL, " +
                "state VARCHAR(16) NOT NULL, balance_before BIGINT, UNIQUE (owner, id))",
            "market_payments (id VARCHAR(36) PRIMARY KEY, player VARCHAR(36) NOT NULL, amount BIGINT NOT NULL, " +
                "balance_before BIGINT NOT NULL, state VARCHAR(16) NOT NULL)",
            "market_balances (player VARCHAR(36) PRIMARY KEY, balance BIGINT NOT NULL)",
            "market_log (id $id, time BIGINT NOT NULL, player VARCHAR(36) NOT NULL, name VARCHAR(32) NOT NULL, action VARCHAR(16) NOT NULL, " +
                "listing BIGINT NOT NULL, amount BIGINT NOT NULL, item_name VARCHAR(255) NOT NULL, UNIQUE (name, id), UNIQUE (listing, id))"
        ).forEach { table ->
            connection().use { connection -> connection.createStatement().use { it.executeUpdate("CREATE TABLE IF NOT EXISTS $table$options") } }
        }
    }

    private fun connection() = dataSource?.connection ?: throw SQLException("not connected")

    private fun <T> transaction(block: (Connection) -> T): T = connection().use { connection ->
        connection.autoCommit = false
        try {
            val result = block(connection)
            connection.commit()
            result
        } catch (e: Exception) {
            try {
                connection.rollback()
            } catch (rollback: SQLException) {
                e.addSuppressed(rollback)
            }
            throw e
        }
    }

    private fun Connection.update(sql: String, vararg values: Any?): Int = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, toColumn(value)) }
        statement.executeUpdate()
    }

    private fun <T> Connection.query(sql: String, vararg values: Any?, read: (ResultSet) -> T): List<T> = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, toColumn(value)) }
        statement.executeQuery().use { result ->
            buildList { while (result.next()) add(read(result)) }
        }
    }

    private fun toColumn(value: Any?): Any? = when (value) {
        is UUID -> value.toString()
        is Enum<*> -> value.name
        else -> value
    }

    private fun ResultSet.getUuid(column: String): UUID = UUID.fromString(getString(column))

    private fun ResultSet.toBid() = Bid(getUuid("bidder"), getString("name"), getLong("amount"), getLong("time"))

    private fun ResultSet.toListing(bids: List<Bid>) = Listing(
        id = getLong("id"),
        seller = getUuid("seller"),
        sellerName = getString("seller_name"),
        data = getBytes("item"),
        itemName = getString("item_name"),
        startPrice = getLong("start_price"),
        buyNow = getLong("buy_now").takeUnless { wasNull() },
        createdAt = getLong("created_at"),
        endsAt = getLong("ends_at"),
        bids = bids
    )

    private fun ResultSet.toBoxEntry() = BoxEntry(
        id = getUuid("id"),
        owner = getUuid("owner"),
        data = getBytes("item"),
        money = getLong("money"),
        itemName = getString("item_name"),
        reason = Reason.valueOf(getString("reason")),
        listing = getLong("listing"),
        createdAt = getLong("created_at")
    )

    private fun ResultSet.toOpenTransfer() = OpenTransfer(getUuid("id"), getUuid("player"), getLong("amount"), getLong("balance_before"))

    private companion object {
        const val LOG_PAGE = 10
        const val HIGHEST_BALANCE = 1_000_000_000_000_000L
    }
}
