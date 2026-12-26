package net.mx1d.market.managers

import net.mx1d.market.Market
import net.mx1d.market.database.DatabaseManager
import net.mx1d.market.utils.hasRoomFor
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.util.UUID

/*
 * An inventory and the database can't be changed in one step, but the data on a player is saved in the same file
 * as the inventory. So an item leaving the inventory is noted there, and so is an item that came out of the box.
 * Whenever the server dies in between, that file and the database together say on which side the item is.
 */
class ItemTransfer(plugin: Market, private val database: DatabaseManager, private val onListed: suspend (Long) -> Unit) {
    private val server = plugin.server
    private val tokenKey = NamespacedKey(plugin, "listing_token")
    private val itemKey = NamespacedKey(plugin, "listing_item")
    private val receivedKey = NamespacedKey(plugin, "received")

    fun hasPending(player: Player) = player.persistentDataContainer.has(tokenKey)

    // the listing is only written once the player's file has the note instead of the item
    fun takeFromHand(player: Player, token: UUID, data: ByteArray) {
        player.inventory.setItemInMainHand(null)
        player.persistentDataContainer.set(tokenKey, PersistentDataType.STRING, token.toString())
        player.persistentDataContainer.set(itemKey, PersistentDataType.BYTE_ARRAY, data)
        player.saveData()
    }

    // hands over the items there is room for and returns the others
    suspend fun give(owner: UUID, entries: List<BoxEntry>): List<BoxEntry> {
        val fitting = server.getPlayer(owner)?.takeIf { !it.isDead }?.let { player ->
            entries.filter { entry -> entry.item?.let { player.hasRoomFor(it) } == true }
        }.orEmpty()
        if (fitting.isEmpty()) return entries

        val claimed = database.run { claim(fitting) }
        val player = server.getPlayer(owner)?.takeIf { !it.isDead }
        val given = claimed.filter { player != null && give(player, it) }
        if (given.isNotEmpty()) player?.saveData()

        database.run {
            release(claimed - given.toSet())
            finish(given, player?.name.orEmpty(), System.currentTimeMillis())
        }
        server.getPlayer(owner)?.let { forgetReceived(it, given.map { entry -> entry.id.toString() }) }
        return entries - given.toSet()
    }

    // sorts out what a crash, a quit or a lost database connection left open. False when an item still needs room
    suspend fun settle(owner: UUID): Boolean {
        val handedOver = database.run { loadHandedOver(owner) }
        val token = server.getPlayer(owner)?.persistentDataContainer?.get(tokenKey, PersistentDataType.STRING)
        val listing = token?.let { database.run { findListing(UUID.fromString(it)) } }
        if (listing != null) onListed(listing)

        val player = server.getPlayer(owner) ?: return true
        val received = received(player)
        database.run {
            finish(handedOver.filter { it.id.toString() in received }, player.name, System.currentTimeMillis())
            release(handedOver.filter { it.id.toString() !in received })
        }
        forgetReceived(server.getPlayer(owner) ?: return true, received)

        return token == null || returnPending(owner, token, listing != null)
    }

    private fun returnPending(owner: UUID, token: String, listed: Boolean): Boolean {
        val player = server.getPlayer(owner) ?: return true
        val container = player.persistentDataContainer
        if (container.get(tokenKey, PersistentDataType.STRING) != token) return true

        if (!listed) {
            val item = container.get(itemKey, PersistentDataType.BYTE_ARRAY)?.let { ItemStack.deserializeBytes(it) } ?: return true
            if (player.isDead || !player.hasRoomFor(item)) return false
            player.inventory.addItem(item)
        }
        container.remove(tokenKey)
        container.remove(itemKey)
        return true
    }

    private fun give(player: Player, entry: BoxEntry): Boolean {
        val item = entry.item?.takeIf { player.hasRoomFor(it) } ?: return false
        player.inventory.addItem(item.clone())
        setReceived(player, received(player) + entry.id.toString())
        return true
    }

    private fun received(player: Player): List<String> =
        player.persistentDataContainer.get(receivedKey, PersistentDataType.LIST.strings()).orEmpty()

    private fun forgetReceived(player: Player, ids: List<String>) = setReceived(player, received(player) - ids.toSet())

    private fun setReceived(player: Player, ids: List<String>) {
        if (ids.isEmpty()) {
            player.persistentDataContainer.remove(receivedKey)
        } else {
            player.persistentDataContainer.set(receivedKey, PersistentDataType.LIST.strings(), ids)
        }
    }
}
