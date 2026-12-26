package net.mx1d.market.gui

import net.kyori.adventure.text.Component
import net.mx1d.market.Market
import net.mx1d.market.managers.Listing
import net.mx1d.market.utils.ItemBuilder
import org.bukkit.Material
import org.bukkit.entity.Player

enum class Sort(val order: Comparator<Listing>) {
    ENDING(compareBy { it.endsAt }),
    NEWEST(compareByDescending { it.createdAt }),
    CHEAPEST(compareBy { it.price }),
    PRICIEST(compareByDescending { it.price })
}

class BrowseMenu(plugin: Market, player: Player, private var search: String = "") :
    Menu(plugin, player, 6, plugin.messages.get("menu.browse.title")) {

    private var category: String? = null
    private var sort = Sort.ENDING
    private var page = 0

    override fun draw() {
        drawCategories()

        val listings = matching()
        page = drawPage(listings, LISTING_SLOTS, page, ::turn) { slot, listing ->
            set(slot, listingIcon(plugin, listing, line("listing.click"))) {
                ListingMenu(plugin, player, listing.id) { open() }.open()
            }
        }
        if (listings.isEmpty()) set(NOTHING_SLOT, icon(Material.COBWEB, if (search.isEmpty()) "browse.empty" else "browse.nothing_found", "text" to search).build())

        set(46, icon(Material.GOLD_INGOT, "browse.balance", "money" to money(plugin.auctions.payments.balance(player))).build())
        if (search.isEmpty()) {
            set(47, icon(Material.COMPASS, "browse.search").build()) { askSearch() }
        } else {
            set(47, icon(Material.COMPASS, "browse.searching", "text" to search).glint(true).build()) { search("") }
        }
        set(48, ItemBuilder(Material.HOPPER).name(line("browse.sort.name")).lore(sortLore()).build()) {
            sort = Sort.entries[(sort.ordinal + 1) % Sort.entries.size]
            turn(0)
        }
        if (player.hasPermission("market.sell")) {
            set(49, icon(Material.EMERALD, "browse.sell").build()) { openSellMenu(plugin, player) }
        }
        set(50, icon(Material.WRITABLE_BOOK, "browse.own").build()) { OwnMenu(plugin, player).open() }
        set(51, icon(Material.ENDER_CHEST, "browse.box").build()) { plugin.auctions.openBox(player) }
    }

    private fun drawCategories() {
        set(0, icon(Material.NETHER_STAR, "browse.all").glint(category == null).build()) { show(null) }
        plugin.settings.categories.forEachIndexed { index, entry ->
            val count = plugin.auctions.active.count { plugin.settings.category(it.item.type) == entry }
            val item = ItemBuilder(entry.icon)
                .name(plugin.messages.parse(entry.name))
                .lore(listOf(line("browse.category_count", "count" to count)))
                .glint(category == entry.id)
                .build()
            set(index + 1, item) { show(entry.id) }
        }
    }

    private fun matching(): List<Listing> {
        val words = search.lowercase().split(' ').filter { it.isNotEmpty() }
        return plugin.auctions.active
            .filter { category == null || plugin.settings.category(it.item.type)?.id == category }
            .filter { listing -> words.all { it in listing.searchText } }
            .sortedWith(sort.order)
    }

    private fun sortLore(): List<Component> = listOf(Component.empty()) + Sort.entries.map {
        val name = line("browse.sort.${it.name.lowercase()}")
        line(if (it == sort) "browse.sort.selected" else "browse.sort.unselected", "name" to name)
    } + plugin.messages.lines("menu.browse.sort.lore")

    private fun show(id: String?) {
        category = id
        turn(0)
    }

    private fun search(text: String) {
        search = text.trim()
        turn(0)
    }

    private fun turn(to: Int) {
        page = to
        refresh()
    }

    private fun askSearch() = askText(plugin, player, "search", search) { text ->
        if (text != null) search(text)
        open()
    }

    private companion object {
        val LISTING_SLOTS = (9 until 45).toList()
        const val NOTHING_SLOT = 22
    }
}
