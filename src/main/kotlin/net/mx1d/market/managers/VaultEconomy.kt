package net.mx1d.market.managers

import net.milkbowl.vault.economy.Economy
import net.milkbowl.vault.economy.EconomyResponse
import net.mx1d.market.Market
import org.bukkit.OfflinePlayer
import kotlin.math.abs
import kotlin.math.roundToLong

// Vault itself only knows doubles, the market moves whole coins and compares balances in cents
class VaultEconomy(private val plugin: Market, private val economy: Economy) {

    // null when the economy plugin fails
    fun cents(player: OfflinePlayer): Long? = attempt { (economy.getBalance(player) * 100).roundToLong() }

    fun withdraw(player: OfflinePlayer, amount: Long) = move(player, -amount) { economy.withdrawPlayer(player, amount.toDouble()) }

    fun deposit(player: OfflinePlayer, amount: Long) = move(player, amount) { economy.depositPlayer(player, amount.toDouble()) }

    // did the balance change by this much since then, null when it changed by something else
    fun hasMoved(player: OfflinePlayer, before: Long, change: Long): Boolean? {
        val moved = (cents(player) ?: return null) - before
        return when {
            abs(moved - change * 100) <= 1 -> true
            abs(moved) <= 1 -> false
            else -> null
        }
    }

    // null when nobody can tell. After an exception only a changed balance is an answer, the plugin may still be working on it
    private fun move(player: OfflinePlayer, change: Long, call: () -> EconomyResponse): Boolean? {
        val before = cents(player) ?: return false
        return attempt { call().transactionSuccess() } ?: hasMoved(player, before, change)?.takeIf { it }
    }

    private fun <T> attempt(call: () -> T): T? = try {
        call()
    } catch (e: Throwable) {
        // anything that slips through would be taken for a transfer that never started
        plugin.logger.warning("The economy plugin failed: $e")
        null
    }

    companion object {
        fun find(plugin: Market): VaultEconomy? =
            plugin.server.servicesManager.getRegistration(Economy::class.java)?.provider?.let { VaultEconomy(plugin, it) }
    }
}
