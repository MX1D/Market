package net.mx1d.market.commands

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.mx1d.market.Market
import net.mx1d.market.managers.LogEntry
import net.mx1d.market.utils.HIGHEST_PRICE
import net.mx1d.market.utils.formatDuration
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.UUID

class AdminCommand(private val plugin: Market) {

    fun build(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("admin")
        .requires { it.sender.hasPermission("market.admin") }
        .then(Commands.literal("view").then(listing().executes(::view)))
        .then(Commands.literal("return").then(listing().executes { remove(it, false) }))
        .then(Commands.literal("remove").then(listing().executes { remove(it, true) }))
        .then(
            Commands.literal("log").then(
                player().executes { log(it, 1) }.then(
                    Commands.argument("page", IntegerArgumentType.integer(1)).executes { log(it, IntegerArgumentType.getInteger(it, "page")) }
                )
            )
        )
        .then(
            Commands.literal("balance").then(
                player()
                    .then(Commands.literal("give").then(amount().executes { changeBalance(it, 1) }))
                    .then(Commands.literal("take").then(amount().executes { changeBalance(it, -1) }))
            )
        )
        .then(
            Commands.literal("unclear").executes(::unclear).then(
                Commands.argument("id", StringArgumentType.word())
                    .then(Commands.literal("pay").executes { settle(it, true) })
                    .then(Commands.literal("drop").executes { settle(it, false) })
            )
        )
        .then(Commands.literal("reload").executes {
            val done = plugin.reload()
            plugin.messages.send(it.source.sender, if (done) "admin.reloaded" else "admin.reload_failed")
            Command.SINGLE_SUCCESS
        })

    private fun listing() = Commands.argument("id", LongArgumentType.longArg(1)).suggests { _, builder ->
        plugin.auctions.active.map { it.id.toString() }.filter { it.startsWith(builder.remaining) }.forEach { builder.suggest(it) }
        builder.buildFuture()
    }

    private fun player() = Commands.argument("player", StringArgumentType.word()).suggests { _, builder ->
        plugin.server.onlinePlayers.map { it.name }.filter { it.startsWith(builder.remaining, ignoreCase = true) }.forEach { builder.suggest(it) }
        builder.buildFuture()
    }

    private fun amount() = Commands.argument("amount", LongArgumentType.longArg(1, HIGHEST_PRICE))

    // ended auctions are only in the log
    private fun view(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        val id = LongArgumentType.getLong(context, "id")
        plugin.auctions.launch(sender) {
            showLog(sender, "#$id", plugin.database.run { loadLog(id, 0) })
        }
        return Command.SINGLE_SUCCESS
    }

    private fun remove(context: CommandContext<CommandSourceStack>, take: Boolean): Int {
        val sender = context.source.sender
        if (take && sender !is Player) {
            plugin.messages.send(sender, "players_only")
            return 0
        }
        val id = LongArgumentType.getLong(context, "id")
        plugin.auctions.remove(id, sender, take)
        return Command.SINGLE_SUCCESS
    }

    private fun log(context: CommandContext<CommandSourceStack>, page: Int): Int {
        val sender = context.source.sender
        val name = StringArgumentType.getString(context, "player")
        plugin.auctions.launch(sender) {
            showLog(sender, name, plugin.database.run { loadLog(name, page - 1) })
        }
        return Command.SINGLE_SUCCESS
    }

    private fun showLog(sender: CommandSender, name: String, entries: List<LogEntry>) {
        plugin.messages.send(sender, if (entries.isEmpty()) "admin.log_empty" else "admin.log_title", "name" to name)
        entries.forEach {
            plugin.messages.send(
                sender, "admin.log_line",
                "time" to formatDuration(System.currentTimeMillis() - it.time),
                "player" to it.name,
                "action" to it.action.lowercase().replace('_', ' '),
                "id" to it.listing,
                "item" to it.itemName,
                "money" to plugin.messages.money(it.amount)
            )
        }
    }

    private fun changeBalance(context: CommandContext<CommandSourceStack>, sign: Int): Int {
        val sender = context.source.sender
        val name = StringArgumentType.getString(context, "player")
        val target = plugin.server.getOfflinePlayerIfCached(name)
        if (target == null || plugin.auctions.payments.usesVault) {
            plugin.messages.send(sender, if (target == null) "admin.unknown_player" else "admin.vault_balance", "name" to name)
            return 0
        }
        val change = sign * LongArgumentType.getLong(context, "amount")
        plugin.auctions.changeBalance(target.uniqueId, target.name ?: name, change, sender)
        return Command.SINGLE_SUCCESS
    }

    // transfers the economy plugin gave no clear answer about
    private fun unclear(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        plugin.auctions.launch(sender) {
            val transfers = plugin.database.run { loadUnclear() }
            if (transfers.isEmpty()) plugin.messages.send(sender, "admin.unclear_empty")
            transfers.forEach {
                val name = plugin.server.getOfflinePlayer(it.player).name ?: it.player.toString()
                plugin.messages.send(sender, "admin.unclear_line", "id" to it.id, "name" to name, "money" to plugin.messages.money(it.amount))
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun settle(context: CommandContext<CommandSourceStack>, pay: Boolean): Int {
        val sender = context.source.sender
        val id = try {
            UUID.fromString(StringArgumentType.getString(context, "id"))
        } catch (_: IllegalArgumentException) {
            plugin.messages.send(sender, "admin.unclear_empty")
            return 0
        }
        plugin.auctions.settleUnclear(id, pay, sender)
        return Command.SINGLE_SUCCESS
    }
}
