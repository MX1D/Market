package net.mx1d.market.gui

import net.mx1d.market.Market
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

// the last step before money or an item moves, action is the text under menu.confirm
class ConfirmMenu(
    plugin: Market,
    player: Player,
    private val item: () -> ItemStack,
    private val action: String,
    private val cost: Long,
    private val back: () -> Unit,
    private val confirmed: () -> Unit
) : Menu(plugin, player, 3, plugin.messages.get("menu.confirm.title")) {

    private var answered = false

    override fun draw() {
        set(13, item())

        val balance = plugin.auctions.payments.balance(player)
        val placeholders = arrayOf<Pair<String, Any>>(
            "money" to money(cost),
            "balance" to money(balance),
            "after" to money(balance - cost)
        )
        if (balance < cost) {
            YES_SLOTS.forEach { set(it, icon(Material.GRAY_STAINED_GLASS_PANE, "confirm.too_expensive", *placeholders).build()) }
        } else {
            YES_SLOTS.forEach { slot -> set(slot, icon(Material.LIME_STAINED_GLASS_PANE, "confirm.$action", *placeholders).build()) { answer(confirmed) } }
        }
        NO_SLOTS.forEach { slot -> set(slot, icon(Material.RED_STAINED_GLASS_PANE, "confirm.no").build()) { answer(back) } }
    }

    // a second click in the same moment does nothing
    private fun answer(next: () -> Unit) {
        if (answered) return
        answered = true
        next()
    }

    private companion object {
        val YES_SLOTS = listOf(0, 1, 2, 9, 10, 11, 18, 19, 20)
        val NO_SLOTS = listOf(6, 7, 8, 15, 16, 17, 24, 25, 26)
    }
}
