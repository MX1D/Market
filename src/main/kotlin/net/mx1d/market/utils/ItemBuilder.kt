package net.mx1d.market.utils

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack

class ItemBuilder(private val itemStack: ItemStack) {
    private val itemMeta = itemStack.itemMeta

    constructor(material: Material) : this(ItemStack(material))

    fun name(name: Component): ItemBuilder {
        itemMeta.displayName(upright(name))
        return this
    }

    fun lore(lore: List<Component>): ItemBuilder {
        itemMeta.lore(lore.map { upright(it) })
        return this
    }

    // below the lore the item already has, as much of it as fits
    fun addLore(lore: List<Component>): ItemBuilder = lore(itemMeta.lore().orEmpty().take(MAX_LORE - lore.size) + lore)

    fun amount(amount: Int): ItemBuilder {
        itemStack.amount = amount
        return this
    }

    fun hideTooltip(): ItemBuilder {
        itemMeta.isHideTooltip = true
        return this
    }

    fun glint(glint: Boolean): ItemBuilder {
        itemMeta.setEnchantmentGlintOverride(if (glint) true else null)
        return this
    }

    fun build(): ItemStack {
        // the damage of a sword would stand below everything else
        itemMeta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES)
        itemStack.itemMeta = itemMeta
        return itemStack
    }

    // names and lore are italic unless told otherwise
    private fun upright(text: Component) = text.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE)

    private companion object {
        // an item with more lines is refused by the server
        const val MAX_LORE = 256
    }
}
