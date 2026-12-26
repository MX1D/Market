package net.mx1d.market.commands

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.mx1d.market.Market
import net.mx1d.market.gui.BrowseMenu
import net.mx1d.market.gui.OwnMenu
import net.mx1d.market.gui.openSellMenu
import net.mx1d.market.utils.formatDuration
import net.mx1d.market.utils.parseDuration
import net.mx1d.market.utils.parseMoney
import org.bukkit.entity.Player

class MarketCommand(private val plugin: Market) {

    fun build(admin: LiteralArgumentBuilder<CommandSourceStack>): LiteralCommandNode<CommandSourceStack> = Commands.literal("market")
        .requires { it.sender.hasPermission("market.use") }
        .executes { run(it) { player -> BrowseMenu(plugin, player).open() } }
        .then(
            Commands.literal("sell")
                .requires { it.sender.hasPermission("market.sell") }
                .executes { run(it) { player -> openSellMenu(plugin, player) } }
                .then(
                    Commands.argument("price", StringArgumentType.word()).executes(::sell).then(
                        Commands.argument("buy_now", StringArgumentType.word())
                            .suggests { _, builder -> builder.suggest("none").buildFuture() }
                            .executes(::sell)
                            .then(
                                Commands.argument("duration", StringArgumentType.word())
                                    .suggests { _, builder ->
                                        plugin.settings.durations.forEach { builder.suggest(formatDuration(it).replace(" ", "")) }
                                        builder.buildFuture()
                                    }
                                    .executes(::sell)
                            )
                    )
                )
        )
        .then(
            Commands.literal("search").then(
                Commands.argument("text", StringArgumentType.greedyString()).executes {
                    run(it) { player -> BrowseMenu(plugin, player, StringArgumentType.getString(it, "text")).open() }
                }
            )
        )
        .then(Commands.literal("mine").executes { run(it) { player -> OwnMenu(plugin, player).open() } })
        .then(Commands.literal("box").executes { run(it) { player -> plugin.auctions.openBox(player) } })
        .then(
            Commands.literal("balance").executes {
                run(it) { player ->
                    plugin.messages.send(player, "balance", "money" to plugin.messages.money(plugin.auctions.payments.balance(player)))
                }
            }
        )
        .then(admin)
        .build()

    private fun run(context: CommandContext<CommandSourceStack>, action: (Player) -> Unit): Int {
        val player = context.source.executor as? Player
        if (player == null) {
            plugin.messages.send(context.source.sender, "players_only")
            return 0
        }
        action(player)
        return Command.SINGLE_SUCCESS
    }

    // fills in the sell menu, nothing is listed before it is confirmed there
    private fun sell(context: CommandContext<CommandSourceStack>): Int = run(context) { player ->
        val arguments = context.nodes.filter { it.node.name in listOf("price", "buy_now", "duration") }.associate { it.node.name to it.range.get(context.input) }
        val price = arguments.getValue("price")
        val buyNow = arguments["buy_now"].takeUnless { it == "none" }
        val duration = arguments["duration"]

        val startPrice = parseMoney(price)
        val buyNowPrice = buyNow?.let { parseMoney(it) }
        val time = duration?.let { parseDuration(it) }
        when {
            startPrice == null -> plugin.messages.send(player, "not_a_number", "text" to price)
            buyNow != null && buyNowPrice == null -> plugin.messages.send(player, "not_a_number", "text" to buyNow)
            duration != null && time !in plugin.settings.durations -> plugin.messages.send(player, "wrong_duration", "text" to duration)
            else -> openSellMenu(plugin, player, startPrice, buyNowPrice, time)
        }
    }
}
