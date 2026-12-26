package net.mx1d.market.gui

import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.Inventory

class MenuListener : Listener {

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onInventoryClick(event: InventoryClickEvent) {
        val menu = getMenu(event.view.topInventory) ?: return
        event.isCancelled = true
        if (event.clickedInventory == menu.inventory && (event.isLeftClick || event.isRightClick)) menu.click(event.slot)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onInventoryDrag(event: InventoryDragEvent) {
        if (getMenu(event.view.topInventory) != null) event.isCancelled = true
    }

    private fun getMenu(inventory: Inventory) = inventory.getHolder(false) as? Menu
}
