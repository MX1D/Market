package net.mx1d.market.gui

import net.kyori.adventure.text.Component
import net.mx1d.market.Market
import net.mx1d.market.utils.ItemBuilder
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack

// only shows copies and buttons, a real item never goes into a menu
abstract class Menu(protected val plugin: Market, protected val player: Player, rows: Int, title: Component) : InventoryHolder {
    private val inventory = plugin.server.createInventory(this, rows * 9, title)
    private val items = arrayOfNulls<ItemStack>(rows * 9)
    private val buttons = mutableMapOf<Int, () -> Unit>()

    override fun getInventory(): Inventory = inventory

    protected abstract fun draw()

    // also runs every second, that is what makes the countdowns move
    fun refresh() {
        items.fill(FILLER)
        buttons.clear()
        draw()
        inventory.contents = items
    }

    // not during the click that asked for it
    fun open() {
        refresh()
        plugin.server.scheduler.runTask(plugin, Runnable { player.openInventory(inventory) })
    }

    fun click(slot: Int) {
        val action = buttons[slot] ?: return
        player.playSound(player, Sound.UI_BUTTON_CLICK, 0.4f, 1.2f)
        action()
    }

    protected fun set(slot: Int, item: ItemStack?, action: (() -> Unit)? = null) {
        items[slot] = item
        if (action != null) buttons[slot] = action
    }

    // name and lore are in messages.yml under menu.<key>
    protected fun icon(material: Material, key: String, vararg placeholders: Pair<String, Any>) = ItemBuilder(material)
        .name(plugin.messages.get("menu.$key.name", *placeholders))
        .lore(plugin.messages.lines("menu.$key.lore", *placeholders))

    protected fun line(key: String, vararg placeholders: Pair<String, Any>) = plugin.messages.get("menu.$key", *placeholders)

    protected fun money(amount: Long) = plugin.messages.money(amount)

    protected fun close() {
        plugin.server.scheduler.runTask(plugin, Runnable { player.closeInventory() })
    }

    // draws one page of a list and the arrows it needs, returns the page that is shown
    protected fun <T> drawPage(entries: List<T>, slots: List<Int>, page: Int, turn: (Int) -> Unit, show: (Int, T) -> Unit): Int {
        val lastPage = maxOf(0, (entries.size - 1) / slots.size)
        val current = page.coerceIn(0, lastPage)
        slots.forEach { set(it, null) }
        entries.drop(current * slots.size).zip(slots).forEach { (entry, slot) -> show(slot, entry) }

        val numbers = arrayOf<Pair<String, Any>>("page" to current + 1, "pages" to lastPage + 1)
        if (current > 0) set(inventory.size - 9, icon(Material.ARROW, "previous_page", *numbers).build()) { turn(current - 1) }
        if (current < lastPage) set(inventory.size - 1, icon(Material.ARROW, "next_page", *numbers).build()) { turn(current + 1) }
        return current
    }

    private companion object {
        val FILLER = ItemBuilder(Material.BLACK_STAINED_GLASS_PANE).hideTooltip().build()
    }
}
