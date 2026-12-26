package net.mx1d.market.utils

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.EnchantmentStorageMeta

private const val MAX_LENGTH = 100

// the name in the player's own language, hovering it shows the item
fun itemText(item: ItemStack): Component = named(item).hoverEvent(item.asHoverEvent())

fun plainItemText(item: ItemStack): String = plain(named(item)).take(MAX_LENGTH)

// what a search looks through
fun searchText(item: ItemStack): String {
    // the ones in a book are stored, not on it
    val stored = (item.itemMeta as? EnchantmentStorageMeta)?.storedEnchants.orEmpty()
    val enchantments = (item.enchantments.keys + stored.keys).map { it.key.key }
    return (listOf(plain(item.effectiveName()), item.type.key.key) + enchantments).joinToString(" ").replace('_', ' ').lowercase()
}

// a translated name stays one in the player's language, any other is cut
fun shortName(item: ItemStack): Component {
    val name = item.effectiveName()
    return if (name is TranslatableComponent && name.arguments().isEmpty() && name.children().isEmpty()) withoutActions(name) else Component.text(plain(name).take(MAX_LENGTH))
}

private fun named(item: ItemStack): Component {
    val name = withoutActions(item.effectiveName())
    return if (item.amount == 1) name else Component.text("${item.amount}x ").append(name)
}

// a click event in a name would run as whoever clicks the message
private fun withoutActions(text: Component): Component {
    val own = if (text is TranslatableComponent) text.arguments(text.arguments().map { withoutActions(it.asComponent()) }) else text
    return own.clickEvent(null).insertion(null).children(text.children().map { withoutActions(it) })
}

private fun plain(text: Component) = PlainTextComponentSerializer.plainText().serialize(text)
