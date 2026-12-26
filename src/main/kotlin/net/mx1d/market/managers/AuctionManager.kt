package net.mx1d.market.managers

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.mx1d.market.Market
import net.mx1d.market.database.DatabaseManager
import net.mx1d.market.gui.BoxMenu
import net.mx1d.market.gui.Menu
import net.mx1d.market.utils.contents
import net.mx1d.market.utils.isTooBig
import net.mx1d.market.utils.itemText
import net.mx1d.market.utils.plainItemText
import org.bukkit.Sound
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.IllegalPluginAccessException
import java.sql.SQLException
import java.util.UUID
import java.util.logging.Level
import kotlin.coroutines.CoroutineContext

private const val RETRY_MILLIS = 5000L
private const val SECOND = 20

class AuctionManager(private val plugin: Market, private val database: DatabaseManager) {
    val payments = PaymentManager(plugin, database)
    private val items = ItemTransfer(plugin, database, ::addListed)

    // the listings that are up, changed on the main thread after the database has them
    private val listings = linkedMapOf<Long, Listing>()
    private val ending = mutableSetOf<Long>()

    // one thing at a time per player, a second purchase waits until the first one is paid and handed over
    private val tasks = mutableMapOf<UUID, ArrayDeque<suspend () -> Unit>>()

    // the box entries everybody who is online has heard of
    private val told = mutableMapOf<UUID, MutableSet<UUID>>()

    private var ticks = 0

    var ready = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            try {
                plugin.server.scheduler.runTask(plugin, block)
            } catch (_: IllegalPluginAccessException) {
                // shutting down, whatever is left open is sorted out on the next start
            }
        }
    })

    val active: Collection<Listing>
        get() = listings.values

    // the economy plugin has to be enabled, so this runs with the first tick
    fun start() {
        scope.launch {
            while (!ready) {
                try {
                    if (!payments.start()) {
                        plugin.logger.severe("economy is set to vault but there is no economy plugin, the market stays closed")
                        return@launch
                    }
                    reload()
                    ready = true
                } catch (e: SQLException) {
                    logFailure(e)
                    delay(RETRY_MILLIS)
                }
            }
            plugin.server.onlinePlayers.forEach { join(it) }
        }
    }

    operator fun get(id: Long): Listing? = listings[id]

    fun sellingLimit(player: Player) = plugin.settings.limit { player.hasPermission(it) }

    fun sellingCount(player: Player) = listings.values.count { it.seller == player.uniqueId }

    fun isBlocked(item: ItemStack): Boolean = item.type in plugin.settings.blockedItems || contents(item).any { isBlocked(it) }

    fun join(player: Player) {
        val uuid = player.uniqueId
        enqueue(uuid) {
            while (!ready && plugin.server.getPlayer(uuid) != null) delay(1000)
            // left again while the market was closed, the next join takes care of it
            if (!ready) return@enqueue
            try {
                settle(uuid)
                payments.join(uuid)
                showBox(uuid)
            } catch (e: SQLException) {
                pause(e)
                if (!ready) plugin.server.getPlayer(uuid)?.let { join(it) }
            }
        }
    }

    fun quit(player: Player) {
        payments.quit(player.uniqueId)
        told -= player.uniqueId
    }

    fun stop() = payments.stop()

    fun tick() {
        ticks++
        // drawing a menu takes a few milliseconds, so everybody has their own tick of the second for it
        plugin.server.onlinePlayers.filter { Math.floorMod(it.uniqueId.hashCode() + ticks, SECOND) == 0 }.forEach { refreshMenu(it) }

        if (!ready || ticks % SECOND != 0) return
        val now = System.currentTimeMillis()
        listings.values.filter { it.endsAt <= now && it.id !in ending }.forEach { end(it.id) }
    }

    fun sell(player: Player, item: ItemStack, startPrice: Long, buyNow: Long?, duration: Long) {
        val hand = player.inventory.itemInMainHand
        val refusal = when {
            // the note about the last item is still needed
            items.hasPending(player) -> "make_room"
            player.isDead || hand.isEmpty || hand != item -> "item_changed"
            !player.hasPermission("market.sell") -> "no_permission"
            isBlocked(item) -> "item_blocked"
            isTooBig(item) -> "item_too_big"
            sellingCount(player) >= sellingLimit(player) -> plugin.messages.counted("limit_reached", sellingLimit(player).toLong())
            startPrice !in 1..plugin.settings.maxPrice -> "price_invalid"
            buyNow != null && buyNow !in startPrice + 1..plugin.settings.maxPrice -> "buy_now_invalid"
            else -> null
        }
        if (refusal != null) return fail(player, refusal, "limit" to sellingLimit(player), "money" to plugin.messages.money(plugin.settings.maxPrice))

        act(player) { uuid ->
            val new = NewListing(
                UUID.randomUUID(), uuid, player.name, item.serializeAsBytes(), plainItemText(item), startPrice, buyNow, duration
            )
            items.takeFromHand(player, new.token, new.data)

            val fee = payments.charge(uuid, plugin.settings.fee(startPrice))
            val outcome = fee?.let { database.run { create(new, it, System.currentTimeMillis()) } }
            if (fee != null) payments.done(fee)
            val listing = outcome?.listing
            if (listing != null) listings[listing.id] = listing
            // takes the note off the player, or gives the item back when it wasn't listed
            settle(uuid)

            if (listing == null) {
                fail(player, "no_money")
            } else {
                succeed(player, "listed", "item" to itemText(item), "money" to plugin.messages.money(startPrice))
            }
        }
    }

    fun bid(player: Player, id: Long, amount: Long) {
        val listing = listings[id] ?: return fail(player, "gone")
        val status = plugin.settings.checkBid(listing, player.uniqueId, amount, System.currentTimeMillis())
        if (status != Status.OK) return refuse(player, status, listing)

        act(player) { uuid ->
            val payment = payments.charge(uuid, amount) ?: return@act fail(player, "no_money")
            val outcome = database.run { bid(id, player.name, payment, plugin.settings, System.currentTimeMillis()) }
            payments.done(payment)
            apply(id, outcome)
            if (outcome.status != Status.OK) return@act refuse(player, outcome.status, outcome.listing)

            succeed(player, "bid_placed", "item" to itemText(listing.item), "money" to plugin.messages.money(amount))
            plugin.server.getPlayer(listing.seller)?.let {
                plugin.messages.send(it, "bid_received", "player" to player.name, "item" to itemText(listing.item), "money" to plugin.messages.money(amount))
            }
        }
    }

    fun buy(player: Player, id: Long, price: Long) {
        val listing = listings[id] ?: return fail(player, "gone")
        val status = plugin.settings.checkBuy(listing, player.uniqueId, price, System.currentTimeMillis())
        if (status != Status.OK) return refuse(player, status, listing)

        act(player) { uuid ->
            val payment = payments.charge(uuid, price) ?: return@act fail(player, "no_money")
            val outcome = database.run { buy(id, player.name, payment, plugin.settings, System.currentTimeMillis()) }
            payments.done(payment)
            apply(id, outcome)
            if (outcome.status != Status.OK) refuse(player, outcome.status, outcome.listing)
        }
    }

    fun cancel(player: Player, id: Long) = act(player) { uuid ->
        val outcome = database.run { cancel(id, uuid, plugin.settings, System.currentTimeMillis()) }
        apply(id, outcome)
        if (outcome.status != Status.OK) refuse(player, outcome.status, outcome.listing)
    }

    // for staff, without a receiver the item goes back to the seller
    fun remove(id: Long, staff: CommandSender, take: Boolean) = launch(staff) {
        val uuid = (staff as? Player)?.uniqueId
        val listing = listings[id]
        val outcome = database.run { remove(id, uuid ?: CONSOLE, staff.name, uuid.takeIf { take }, System.currentTimeMillis()) }
        apply(id, outcome)
        plugin.messages.send(staff, if (outcome.status == Status.OK) "admin.removed" else "gone", "id" to id)
        if (take && outcome.status == Status.OK && listing != null) {
            plugin.server.getPlayer(listing.seller)?.let { plugin.messages.send(it, "confiscated", "item" to listing.itemName) }
        }
    }

    fun openBox(player: Player) = act(player, null) { uuid ->
        settle(uuid)
        val entries = database.run { loadBox(uuid) }
        plugin.server.getPlayer(uuid)?.let { BoxMenu(plugin, it, entries).open() }
    }

    fun collect(player: Player, menu: BoxMenu, entries: List<BoxEntry>) = act(player, null) { uuid ->
        val left = handOver(uuid, entries)
        menu.update(database.run { loadBox(uuid) })
        if (left.isNotEmpty()) fail(player, "no_room") else player.playSound(player, Sound.ENTITY_ITEM_PICKUP, 0.6f, 1f)
    }

    // only for the built-in balance
    fun changeBalance(player: UUID, name: String, change: Long, staff: CommandSender) = launch(staff) {
        val done = database.run { changeBalance(player, name, change, plugin.settings.startBalance, System.currentTimeMillis()) }
        val key = if (done) "admin.balance_changed" else "admin.balance_failed"
        plugin.messages.send(staff, key, "name" to name, "money" to plugin.messages.money(change))
        payments.refresh(player)
    }

    fun settleUnclear(id: UUID, pay: Boolean, staff: CommandSender) = launch(staff) {
        val entries = database.run { settleUnclear(id, pay, staff.name, System.currentTimeMillis()) }
        plugin.messages.send(staff, if (entries != null) "admin.unclear_settled" else "admin.unclear_empty")
        deliver(entries.orEmpty())
    }

    // for staff, one transaction that doesn't have to wait for a player
    fun launch(staff: CommandSender, block: suspend () -> Unit) {
        if (!ready) return plugin.messages.send(staff, "unavailable")
        scope.launch {
            try {
                block()
            } catch (e: SQLException) {
                plugin.messages.send(staff, "unavailable")
                pause(e)
            }
        }
    }

    private fun end(id: Long) {
        ending += id
        scope.launch {
            try {
                apply(id, database.run { end(id, plugin.settings, System.currentTimeMillis()) })
                ending -= id
            } catch (e: SQLException) {
                pause(e)
                // one the database refuses waits for the next start
                if (!ready) ending -= id
            }
        }
    }

    // something a player asked for, turned down while something else of theirs is still running
    // the box needs no permission, what is in there belongs to the player already
    private fun act(player: Player, permission: String? = "market.use", block: suspend (UUID) -> Unit) {
        val uuid = player.uniqueId
        if (permission != null && !player.hasPermission(permission)) return fail(player, "no_permission")
        if (!ready) return fail(player, "unavailable")
        if (uuid in tasks) return fail(player, "busy")
        enqueue(uuid) { block(uuid) }
    }

    private fun enqueue(player: UUID, task: suspend () -> Unit) {
        tasks[player]?.let {
            it += task
            return
        }
        val queue = ArrayDeque(listOf(task))
        tasks[player] = queue
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (queue.isNotEmpty()) {
                    try {
                        queue.first()()
                        payments.refresh(player)
                        plugin.server.getPlayer(player)?.let { refreshMenu(it) }
                    } catch (e: Exception) {
                        recover(player, e)
                    }
                    queue.removeFirst()
                }
            } finally {
                tasks -= player
            }
        }
    }

    // nobody knows how far the database got, so nothing is given back before it can be asked again
    private suspend fun recover(player: UUID, failure: Exception) {
        if (failure is SQLException) pause(failure) else plugin.logger.log(Level.SEVERE, "A market task failed, checking what it left open", failure)
        plugin.server.getPlayer(player)?.let { fail(it, if (ready) "failed" else "unavailable") }
        while (true) {
            delay(RETRY_MILLIS)
            if (!ready) continue
            try {
                settle(player)
                catchUp()
                return
            } catch (e: SQLException) {
                pause(e)
                if (ready) return
            } catch (e: Exception) {
                plugin.logger.log(Level.SEVERE, "Could not check what $player has left open, their next login tries again", e)
                return
            }
        }
    }

    // closed until the database answers again, but not because of one value it didn't take
    private fun pause(failure: SQLException) {
        if (failure.sqlState?.startsWith("22") == true || failure.sqlState == PACKET_TOO_BIG) {
            plugin.logger.log(Level.SEVERE, "The database refused a value, nothing was changed", failure)
            return
        }
        logFailure(failure)
        if (!ready) return
        ready = false
        scope.launch {
            while (!ready) {
                delay(RETRY_MILLIS)
                try {
                    reload()
                    ready = true
                } catch (e: SQLException) {
                    logFailure(e)
                }
            }
            catchUp()
        }
    }

    // a change can have gone through although its answer got lost, then nobody was told about it
    private fun catchUp() = told.keys.toList().forEach { uuid ->
        scope.launch {
            try {
                payments.refresh(uuid)
                showBox(uuid, true)
            } catch (e: SQLException) {
                pause(e)
            }
        }
    }

    private fun logFailure(e: SQLException) =
        plugin.logger.severe("The database failed, the market is closed until it is back: ${e.message}")

    private suspend fun reload() {
        val loaded = database.run { loadListings() }
        listings.clear()
        loaded.filter { isReadable(it) }.forEach { listings[it.id] = it }
    }

    // mysql can finish a listing we stopped waiting for after the others were loaded
    private suspend fun addListed(id: Long) {
        if (id in listings) return
        database.run { loadListing(id) }?.takeIf { isReadable(it) }?.let { listings[id] = it }
    }

    private fun isReadable(listing: Listing) = try {
        !listing.item.isEmpty
    } catch (e: RuntimeException) {
        plugin.logger.warning("Skipping auction ${listing.id}, its item can't be read: ${e.message}")
        false
    }

    // what happened while the player was away is in their box
    private suspend fun showBox(uuid: UUID, onlyNew: Boolean = false) {
        val box = database.run { loadBox(uuid) }
        val player = plugin.server.getPlayer(uuid) ?: return
        val known = told.getOrPut(uuid) { mutableSetOf() }
        val news = if (onlyNew) box.filter { it.id !in known } else box
        if (news.isEmpty()) return
        news.takeLast(MAX_NOTICES).forEach { notify(player, it) }
        known += news.map { it.id }
        plugin.messages.send(player, plugin.messages.counted("box_waiting", box.size.toLong()), "count" to box.size)
    }

    private suspend fun settle(player: UUID) {
        deliver(payments.settle(player))
        if (!items.settle(player)) plugin.server.getPlayer(player)?.let { fail(it, "make_room") }
    }

    private fun apply(id: Long, outcome: Outcome) {
        if (outcome.listing == null) listings -= id else listings[id] = outcome.listing
        deliver(outcome.entries)
    }

    // everything new is in a box already, players who are online get it right away
    private fun deliver(entries: List<BoxEntry>) {
        entries.groupBy { it.owner }.forEach { (owner, own) ->
            val player = plugin.server.getPlayer(owner) ?: return@forEach
            own.forEach { notify(player, it) }
            told.getOrPut(owner) { mutableSetOf() } += own.map { it.id }
            enqueue(owner) {
                if (handOver(owner, own).isNotEmpty()) plugin.server.getPlayer(owner)?.let { plugin.messages.send(it, "in_box") }
            }
        }
    }

    // returns what has to stay in the box
    private suspend fun handOver(owner: UUID, entries: List<BoxEntry>): List<BoxEntry> {
        val (money, stacks) = entries.partition { it.data == null }
        if (plugin.server.getPlayer(owner) == null) return entries
        return money.filterNot { payments.payOut(it) } + items.give(owner, stacks)
    }

    private fun notify(player: Player, entry: BoxEntry) {
        val key = if (entry.reason == Reason.REMOVED && entry.data == null) "refund" else entry.reason.name.lowercase()
        plugin.messages.send(player, "notice.$key", "item" to entry.itemName, "money" to plugin.messages.money(entry.money))
        val sound = when (entry.reason) {
            Reason.SOLD, Reason.WON, Reason.BOUGHT -> Sound.ENTITY_PLAYER_LEVELUP
            else -> Sound.BLOCK_NOTE_BLOCK_BASS
        }
        player.playSound(player, sound, 0.6f, 1.2f)
    }

    private fun refuse(player: Player, status: Status, listing: Listing?) {
        val money = plugin.messages.money(listing?.let { plugin.settings.minimumBid(it) } ?: 0)
        fail(player, status.name.lowercase(), "money" to money, "limit" to plugin.messages.money(plugin.settings.maxPrice))
    }

    private fun succeed(player: Player, key: String, vararg placeholders: Pair<String, Any>) {
        plugin.messages.send(player, key, *placeholders)
        player.playSound(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1.6f)
    }

    private fun fail(player: Player, key: String, vararg placeholders: Pair<String, Any>) {
        plugin.messages.send(player, key, *placeholders)
        player.playSound(player, Sound.ENTITY_VILLAGER_NO, 0.6f, 1f)
    }

    private fun refreshMenu(player: Player) {
        val menu = player.openInventory.topInventory.getHolder(false) as? Menu ?: return
        try {
            menu.refresh()
        } catch (e: RuntimeException) {
            // the others still need theirs, and their auctions have to end
            plugin.logger.log(Level.SEVERE, "Closing a menu of ${player.name}, it can't be drawn", e)
            player.closeInventory()
        }
    }

    private companion object {
        val CONSOLE = UUID(0, 0)
        const val MAX_NOTICES = 5

        // what the mysql driver says when a query is above max_allowed_packet
        const val PACKET_TOO_BIG = "S1000"
    }
}
