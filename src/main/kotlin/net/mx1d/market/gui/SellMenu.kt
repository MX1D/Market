package net.mx1d.market.gui

import net.mx1d.market.Market
import net.mx1d.market.utils.ItemPreview
import net.mx1d.market.utils.formatDuration
import net.mx1d.market.utils.formatNumber
import net.mx1d.market.utils.isTooBig
import net.mx1d.market.utils.parseMoney
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

// what is in the hand right now, it stays there until the listing is confirmed
fun openSellMenu(plugin: Market, player: Player, startPrice: Long? = null, buyNow: Long? = null, duration: Long? = null) {
    val item = player.inventory.itemInMainHand.clone()
    when {
        item.isEmpty -> plugin.messages.send(player, "nothing_in_hand")
        plugin.auctions.isBlocked(item) -> plugin.messages.send(player, "item_blocked")
        isTooBig(item) -> plugin.messages.send(player, "item_too_big")
        else -> SellMenu(plugin, player, item, startPrice, buyNow, duration ?: plugin.settings.durations.first()).open()
    }
}

class SellMenu(
    plugin: Market,
    player: Player,
    private val item: ItemStack,
    private var startPrice: Long?,
    private var buyNow: Long?,
    private var duration: Long
) : Menu(plugin, player, 5, plugin.messages.get("menu.sell.title")) {

    private val preview = ItemPreview(item)
    private var confirmed = false

    override fun draw() {
        set(13, preview.builder(plugin).build())
        set(29, icon(Material.GOLD_NUGGET, "sell.start_price", "money" to amount(startPrice)).build()) {
            ask("start_price", startPrice) { startPrice = it }
        }
        set(31, icon(Material.EMERALD, "sell.buy_now", "money" to amount(buyNow)).build()) {
            ask("buy_now", buyNow) { buyNow = it }
        }
        set(33, icon(Material.CLOCK, "sell.duration", "time" to formatDuration(duration)).build()) {
            val durations = plugin.settings.durations
            duration = durations[(durations.indexOf(duration) + 1) % durations.size]
            refresh()
        }

        set(36, icon(Material.ARROW, "back").build()) { BrowseMenu(plugin, player).open() }
        val price = startPrice
        if (price == null || price !in 1..plugin.settings.maxPrice) {
            set(40, icon(Material.GRAY_DYE, "sell.no_price", "money" to money(plugin.settings.maxPrice)).build())
            return
        }
        val fee = plugin.settings.fee(price)
        val placeholders = arrayOf<Pair<String, Any>>(
            "fee" to money(fee),
            "tax" to plugin.settings.taxText,
            "count" to plugin.auctions.sellingCount(player),
            "limit" to plugin.auctions.sellingLimit(player)
        )
        set(40, icon(Material.LIME_DYE, "sell.confirm", *placeholders).build()) {
            if (confirmed) return@set
            confirmed = true
            close()
            plugin.auctions.sell(player, item, price, buyNow, duration)
        }
    }

    private fun amount(value: Long?) = value?.let { money(it) } ?: line("sell.not_set")

    private fun ask(key: String, current: Long?, change: (Long?) -> Unit) {
        askText(plugin, player, key, current?.let { formatNumber(it) }.orEmpty()) { text ->
            if (text != null) {
                val amount = parseMoney(text)
                if (amount == null && text.isNotBlank()) plugin.messages.send(player, "not_a_number", "text" to text) else change(amount)
            }
            open()
        }
    }
}
