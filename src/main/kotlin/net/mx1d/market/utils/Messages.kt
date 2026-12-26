package net.mx1d.market.utils

import net.kyori.adventure.audience.Audience
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.ParsingException
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.mx1d.market.Market
import org.bukkit.configuration.file.YamlConfiguration
import java.util.UUID

class Messages(private val plugin: Market) {
    private val config: YamlConfiguration

    init {
        val file = plugin.dataFolder.resolve("messages.yml")
        if (!file.exists()) plugin.saveResource("messages.yml", false)
        config = YamlConfiguration.loadConfiguration(file)
        // messages that are new in an update come from the jar
        plugin.getResource("messages.yml")?.reader()?.use { config.setDefaults(YamlConfiguration.loadConfiguration(it)) }
    }

    fun get(key: String, vararg placeholders: Pair<String, Any>): Component =
        parse(config.getString(key).orEmpty(), resolver(placeholders))

    fun lines(key: String, vararg placeholders: Pair<String, Any>): List<Component> =
        config.getStringList(key).map { parse(it, resolver(placeholders)) }

    // the key of the message for a single one, unless the message is turned off
    fun counted(key: String, count: Long) =
        if (count == 1L && !config.getString(key).isNullOrEmpty() && config.contains("${key}_one")) "${key}_one" else key

    fun money(amount: Long): Component = get(counted("money", amount), "amount" to formatNumber(amount))

    fun parse(text: String, placeholders: TagResolver = TagResolver.empty()): Component = try {
        MiniMessage.miniMessage().deserialize(text, placeholders)
    } catch (e: ParsingException) {
        plugin.logger.warning("'$text' is not valid MiniMessage: ${e.message}")
        Component.text(text)
    }

    fun send(audience: Audience, key: String, vararg placeholders: Pair<String, Any>) {
        val message = get(key, *placeholders)
        if (message != Component.empty()) audience.sendMessage(message)
    }

    private fun resolver(placeholders: Array<out Pair<String, Any>>) = TagResolver.resolver(
        placeholders.map { (name, value) ->
            when (value) {
                is Component -> Placeholder.component(name, value)
                // only a parsed one also works inside of a click event
                is Number, is UUID -> Placeholder.parsed(name, value.toString())
                else -> Placeholder.unparsed(name, value.toString())
            }
        }
    )
}
