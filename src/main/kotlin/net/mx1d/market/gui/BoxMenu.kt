package net.mx1d.market.gui

import net.kyori.adventure.text.Component
import net.mx1d.market.Market
import net.mx1d.market.managers.BoxEntry
import net.mx1d.market.utils.ItemBuilder
import net.mx1d.market.utils.formatDuration
import org.bukkit.Material
import org.bukkit.entity.Player

class BoxMenu(plugin: Market, player: Player, private var entries: List<BoxEntry>) :
    Menu(plugin, player, 6, plugin.messages.get("menu.box.title")) {

    private var page = 0

    override fun draw() {
        set(4, icon(Material.ENDER_CHEST, "box.info", "count" to entries.size).build())
        set(48, icon(Material.ARROW, "back").build()) { BrowseMenu(plugin, player).open() }
        if (entries.isNotEmpty()) set(50, icon(Material.HOPPER, "box.collect_all").build()) { plugin.auctions.collect(player, this, entries) }

        page = drawPage(entries, ENTRY_SLOTS, page, ::turn) { slot, entry ->
            set(slot, display(entry)) { plugin.auctions.collect(player, this, listOf(entry)) }
        }
    }

    fun update(left: List<BoxEntry>) {
        entries = left
        refresh()
    }

    private fun display(entry: BoxEntry) = when {
        entry.data == null -> ItemBuilder(Material.GOLD_INGOT).name(money(entry.money))
        else -> entry.preview?.builder(plugin) ?: ItemBuilder(Material.BARRIER).name(Component.text(entry.itemName))
    }.addLore(
        listOf(
            Component.empty(),
            line("box.reason.${entry.reason.name.lowercase()}", "item" to entry.itemName),
            line("box.age", "time" to formatDuration(System.currentTimeMillis() - entry.createdAt)),
            Component.empty(),
            line("box.click")
        )
    ).build()

    private fun turn(to: Int) {
        page = to
        refresh()
    }

    private companion object {
        val ENTRY_SLOTS = (9 until 45).toList()
    }
}
