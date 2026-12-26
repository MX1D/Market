package net.mx1d.market.gui

import net.mx1d.market.Market
import net.mx1d.market.managers.Listing
import net.mx1d.market.managers.Status
import net.mx1d.market.utils.formatDuration
import net.mx1d.market.utils.formatNumber
import net.mx1d.market.utils.parseMoney
import org.bukkit.Material
import org.bukkit.entity.Player

class ListingMenu(plugin: Market, player: Player, private val id: Long, private val back: () -> Unit) :
    Menu(plugin, player, 5, plugin.messages.get("menu.auction.title")) {

    override fun draw() {
        set(36, icon(Material.ARROW, "back").build(), back)

        val listing = plugin.auctions[id]
        if (listing == null) {
            set(ITEM_SLOT, icon(Material.BARRIER, "auction.over").build())
            return
        }

        set(ITEM_SLOT, listingIcon(plugin, listing))
        // the last minute is counted down on the clock itself
        val left = listing.endsAt - System.currentTimeMillis()
        val seconds = ((left + 999) / 1000).toInt()
        val clock = icon(Material.CLOCK, "auction.history", "time" to formatDuration(left))
        // over, but not taken down yet
        if (left <= 0) clock.name(line("listing.ending"))
        set(40, clock
            .addLore(history(listing))
            .amount(if (seconds in 1..60) seconds else 1)
            .build())
        if (listing.seller == player.uniqueId) drawOwn(listing) else drawOffers(listing)

        if (player.hasPermission("market.admin")) {
            set(43, icon(Material.CHEST_MINECART, "auction.return").build()) { confirmRemoval(listing, "return", false) }
            set(44, icon(Material.LAVA_BUCKET, "auction.remove").build()) { confirmRemoval(listing, "remove", true) }
        }
    }

    private fun drawOwn(listing: Listing) {
        val allowed = plugin.settings.checkCancel(listing, player.uniqueId, System.currentTimeMillis()) == Status.OK
        if (!allowed) {
            set(31, icon(Material.GRAY_DYE, "auction.cannot_cancel").build())
            return
        }
        set(31, icon(Material.RED_DYE, "auction.cancel").build()) {
            confirm(listing, "cancel", 0) {
                plugin.auctions.cancel(player, id)
                back()
            }
        }
    }

    private fun drawOffers(listing: Listing) {
        val minimum = plugin.settings.minimumBid(listing)
        val buyNow = listing.buyNow
        when (plugin.settings.checkBid(listing, player.uniqueId, minimum, System.currentTimeMillis())) {
            Status.LEADING -> set(29, icon(Material.LIME_DYE, "auction.leading").glint(true).build())
            Status.OK -> {
                set(29, icon(Material.GOLD_NUGGET, "auction.bid", "money" to money(minimum)).build()) { confirmBid(minimum) }
                set(31, icon(Material.NAME_TAG, "auction.custom_bid", "money" to money(minimum)).build()) { askBid(minimum) }
            }
            Status.GONE -> return
            else -> set(29, icon(Material.GRAY_DYE, "auction.only_buy_now").build())
        }
        if (buyNow != null) {
            set(33, icon(Material.EMERALD, "auction.buy_now", "money" to money(buyNow)).build()) {
                confirm(listing, "buy_now", buyNow) {
                    close()
                    plugin.auctions.buy(player, id, buyNow)
                }
            }
        }
    }

    private fun askBid(minimum: Long) = askText(plugin, player, "bid", formatNumber(minimum)) { text ->
        val amount = text?.let { parseMoney(it) }
        when {
            text == null -> open()
            amount == null -> {
                plugin.messages.send(player, "not_a_number", "text" to text)
                open()
            }
            else -> confirmBid(amount)
        }
    }

    // the price can have changed while the player was typing
    private fun confirmBid(amount: Long) {
        val listing = plugin.auctions[id] ?: return open()
        if (listing.buyNow != null && amount >= listing.buyNow) {
            plugin.messages.send(player, "use_buy_now")
            return open()
        }
        confirm(listing, "bid", amount) {
            plugin.auctions.bid(player, id, amount)
            open()
        }
    }

    private fun confirm(listing: Listing, action: String, cost: Long, confirmed: () -> Unit) =
        ConfirmMenu(plugin, player, { listingIcon(plugin, plugin.auctions[id] ?: listing) }, action, cost, { open() }, confirmed).open()

    private fun confirmRemoval(listing: Listing, action: String, take: Boolean) = confirm(listing, action, 0) {
        if (player.hasPermission("market.admin")) plugin.auctions.remove(id, player, take)
        back()
    }

    private fun history(listing: Listing) = if (listing.bids.isEmpty()) {
        listOf(line("auction.no_bids"))
    } else {
        listing.bids.takeLast(HISTORY).reversed().map {
            val ago = formatDuration(System.currentTimeMillis() - it.time)
            line("auction.history_line", "player" to it.name, "money" to money(it.amount), "time" to ago)
        }
    }

    private companion object {
        const val ITEM_SLOT = 13
        const val HISTORY = 8
    }
}
