package net.mx1d.market.utils

import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

// a plain addItem would split an item that only fits in part
fun Player.hasRoomFor(item: ItemStack): Boolean = inventory.storageContents.sumOf { slot ->
    when {
        slot == null || slot.isEmpty -> item.maxStackSize
        slot.isSimilar(item) -> maxOf(0, slot.maxStackSize - slot.amount)
        else -> 0
    }
} >= item.amount
