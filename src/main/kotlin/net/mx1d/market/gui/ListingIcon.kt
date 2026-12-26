package net.mx1d.market.gui

import net.kyori.adventure.text.Component
import net.mx1d.market.Market
import net.mx1d.market.managers.Listing
import net.mx1d.market.utils.formatDuration
import org.bukkit.inventory.ItemStack

private const val LAST_MINUTE = 60_000

// the item for sale with the state of its auction below its own lore
fun listingIcon(plugin: Market, listing: Listing, vararg extra: Component): ItemStack {
    val messages = plugin.messages
    val left = listing.endsAt - System.currentTimeMillis()

    val lore = buildList {
        add(Component.empty())
        add(messages.get("menu.listing.seller", "player" to listing.sellerName))
        val top = listing.topBid
        if (top == null) {
            add(messages.get("menu.listing.start_price", "money" to messages.money(listing.startPrice)))
        } else {
            add(messages.get("menu.listing.current_bid", "money" to messages.money(top.amount), "player" to top.name))
        }
        if (listing.buyNow != null) add(messages.get("menu.listing.buy_now", "money" to messages.money(listing.buyNow)))
        val time = when {
            left <= 0 -> "ending"
            left < LAST_MINUTE -> "last_minute"
            else -> "time_left"
        }
        add(messages.get("menu.listing.$time", "time" to formatDuration(left)))
        if (extra.isNotEmpty()) {
            add(Component.empty())
            addAll(extra)
        }
    }
    return listing.preview.builder(plugin).addLore(lore).build()
}
