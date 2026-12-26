package net.mx1d.market.utils

import io.papermc.paper.block.TileStateInventoryHolder
import net.kyori.adventure.text.Component
import net.mx1d.market.Market
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BookMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.CrossbowMeta
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

// a shulker box of enchanted gear has around 10 KB, one of full books several MB
private const val MAX_SIZE = 256 * 1024
private const val MAX_PREVIEW_SIZE = 32 * 1024
private const val MAX_LINES = 5

// stops at the first books that are too much, packing a whole box of them takes a third of a second
fun isTooBig(item: ItemStack): Boolean {
    var left = MAX_SIZE
    for (content in contents(item)) {
        left -= size(content, left)
        if (left < 0) return true
    }
    return size(item, MAX_SIZE) > MAX_SIZE
}

// what is inside of a shulker box or a bundle
fun contents(item: ItemStack): List<ItemStack> {
    val meta = item.itemMeta
    return when {
        meta is BundleMeta -> meta.items
        meta is BlockStateMeta && meta.hasBlockState() -> (meta.blockState as? TileStateInventoryHolder)?.snapshotInventory?.contents?.filterNotNull().orEmpty()
        else -> emptyList()
    }
}

// Everything in a menu is sent to the player at once, and too much of it kicks them.
// So a menu shows the item without what is in it, and lists that below
class ItemPreview(item: ItemStack) {
    private val contents = contents(item)
    private val icon = strip(item)

    // the same item in several slots is one line
    private val names = contents.groupBy { it.asOne() }.map { (one, stacks) -> stacks.sumOf { it.amount } to shortName(one) }

    fun builder(plugin: Market): ItemBuilder {
        val lines = names.take(MAX_LINES).map { (amount, name) -> plugin.messages.get("menu.contents.line", "count" to amount, "item" to name) }
        val more = names.size - lines.size
        val last = if (more > 0) listOf(plugin.messages.get("menu.contents.more", "count" to more)) else emptyList()
        return ItemBuilder(icon.clone()).addLore(lines + last)
    }

    private fun strip(item: ItemStack): ItemStack {
        val copy = item.clone()
        copy.editMeta { meta ->
            when (meta) {
                is BundleMeta -> meta.setItems(null)
                // the pattern on a shield is one of these too
                is BlockStateMeta -> if (contents.isNotEmpty()) meta.clearBlockState()
                is BookMeta -> meta.pages(emptyList())
                is CrossbowMeta -> meta.setChargedProjectiles(null)
            }
        }
        if (size(copy, MAX_PREVIEW_SIZE) <= MAX_PREVIEW_SIZE) return copy
        return ItemBuilder(ItemStack(item.type, item.amount)).name(shortName(item)).build()
    }
}

// without compression, only counted until it is above the limit
private fun size(item: ItemStack, limit: Int): Int {
    val data = item.serializeAsBytes()
    return try {
        GZIPInputStream(data.inputStream()).use { it.readNBytes(limit + 1).size }
    } catch (_: ZipException) {
        data.size
    }
}
