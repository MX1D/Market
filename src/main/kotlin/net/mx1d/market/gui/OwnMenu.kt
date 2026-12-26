package net.mx1d.market.gui

import net.mx1d.market.Market
import org.bukkit.Material
import org.bukkit.entity.Player

class OwnMenu(plugin: Market, player: Player) : Menu(plugin, player, 6, plugin.messages.get("menu.own.title")) {
    private var showBids = false
    private var page = 0

    override fun draw() {
        val own = plugin.auctions.active.filter { it.seller == player.uniqueId }
        val bids = plugin.auctions.active.filter { listing -> listing.bids.any { it.bidder == player.uniqueId } }

        val limit = plugin.auctions.sellingLimit(player)
        set(3, icon(Material.EMERALD, "own.selling", "count" to own.size, "limit" to limit).glint(!showBids).build()) { show(false) }
        set(5, icon(Material.GOLD_NUGGET, "own.bids", "count" to bids.size).glint(showBids).build()) { show(true) }
        set(49, icon(Material.ARROW, "back").build()) { BrowseMenu(plugin, player).open() }

        page = drawPage((if (showBids) bids else own).sortedBy { it.endsAt }, LISTING_SLOTS, page, ::turn) { slot, listing ->
            val state = when {
                !showBids -> line("listing.click")
                listing.topBid?.bidder == player.uniqueId -> line("own.leading")
                else -> line("own.outbid")
            }
            set(slot, listingIcon(plugin, listing, state)) { ListingMenu(plugin, player, listing.id) { open() }.open() }
        }
    }

    private fun show(bids: Boolean) {
        showBids = bids
        turn(0)
    }

    private fun turn(to: Int) {
        page = to
        refresh()
    }

    private companion object {
        val LISTING_SLOTS = (9 until 45).toList()
    }
}
