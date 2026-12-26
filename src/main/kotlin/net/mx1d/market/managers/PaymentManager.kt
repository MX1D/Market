package net.mx1d.market.managers

import net.mx1d.market.Market
import net.mx1d.market.database.DatabaseManager
import org.bukkit.OfflinePlayer
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import java.util.UUID

/*
 * The built-in balance is in our own database, so paying is part of the transaction that needs the money.
 *
 * Vault can't take part in one. Before the economy plugin is asked for anything, the transfer and the balance
 * at that moment are written down. If the server dies before the transfer is finished, comparing the balance on
 * the next start tells if the money moved. When even that doesn't tell, the transfer is kept for staff to decide.
 */
class PaymentManager(private val plugin: Market, private val database: DatabaseManager) {
    private var vault: VaultEconomy? = null

    // built-in balances of online players, only for showing them
    private val balances = mutableMapOf<UUID, Long>()

    // how far the transfers of this session got, true once the economy plugin did its part, null when nobody can tell
    private val moved = mutableMapOf<UUID, Boolean?>()

    // the same, from a session that was stopped before the database was back
    private val movedFile = plugin.dataFolder.resolve("open-transfers.yml")

    val usesVault get() = vault != null

    suspend fun start(): Boolean {
        if (plugin.settings.useVault) vault = VaultEconomy.find(plugin) ?: return false
        val saved = YamlConfiguration.loadConfiguration(movedFile)
        saved.getKeys(false).forEach { moved[UUID.fromString(it)] = saved.get(it) as? Boolean }
        settle()
        movedFile.delete()
        return true
    }

    fun stop() {
        if (moved.isEmpty()) return
        val saved = YamlConfiguration()
        moved.forEach { (id, done) -> saved.set(id.toString(), done ?: "unclear") }
        saved.save(movedFile)
    }

    fun balance(player: Player): Long {
        val vault = vault ?: return balances[player.uniqueId] ?: 0
        return Math.floorDiv(vault.cents(player) ?: 0, 100)
    }

    suspend fun join(player: UUID) {
        if (vault != null) return
        database.run { openAccount(player, plugin.settings.startBalance) }
        refresh(player)
    }

    fun quit(player: UUID) {
        balances -= player
    }

    suspend fun refresh(player: UUID) {
        if (vault != null || plugin.server.getPlayer(player) == null) return
        val balance = database.run { balance(player) }
        if (plugin.server.getPlayer(player) != null) balances[player] = balance
    }

    // null when the player can't pay, the returned payment has to go into the transaction it is for
    suspend fun charge(player: UUID, amount: Long): Payment? {
        val vault = vault ?: return Payment(player, amount)
        if (amount == 0L) return Payment(player, amount)

        repeat(ATTEMPTS) {
            val target = plugin.server.getPlayer(player) ?: return null
            val before = vault.cents(target) ?: return null
            if (before < amount * 100) return null

            val payment = Payment(player, amount, UUID.randomUUID())
            val id = payment.token ?: return null
            moved[id] = false
            database.run { openPayment(payment, before) }

            // the note is worthless if the balance changed while it was written
            if (plugin.server.getPlayer(player) != null && vault.cents(target) == before) {
                when (vault.withdraw(target, amount)) {
                    true -> {
                        moved[id] = true
                        return payment
                    }
                    null -> {
                        giveUp(id, target, amount)
                        return null
                    }
                    false -> {
                        database.run { dropPayment(id) }
                        moved -= id
                        return null
                    }
                }
            }
            database.run { dropPayment(id) }
            moved -= id
        }
        return null
    }

    // the transaction the payment was for has gone through
    fun done(payment: Payment) {
        moved -= payment.token ?: return
    }

    // money from the box to the player, false when it stays there
    suspend fun payOut(entry: BoxEntry): Boolean {
        val target = plugin.server.getOfflinePlayer(entry.owner)
        val name = target.name.orEmpty()
        val now = System.currentTimeMillis()
        val vault = vault ?: return database.run { payOut(entry, name, now) }

        repeat(ATTEMPTS) {
            val before = vault.cents(target) ?: return false
            // an earlier try that mysql finished late has a note already, it says more than the balance
            val known = entry.id in moved
            if (!known) moved[entry.id] = false
            if (database.run { claim(listOf(entry), before) }.isEmpty()) {
                if (!known) moved -= entry.id
                return false
            }
            moved[entry.id] = false
            if (vault.cents(target) == before) {
                when (vault.deposit(target, entry.money)) {
                    true -> {
                        moved[entry.id] = true
                        database.run { finish(listOf(entry), name, now) }
                        moved -= entry.id
                        return true
                    }
                    null -> {
                        giveUp(entry.id, target, entry.money)
                        return true
                    }
                    false -> {
                        database.run { release(listOf(entry)) }
                        moved -= entry.id
                        return false
                    }
                }
            }
            database.run { release(listOf(entry)) }
            moved -= entry.id
        }
        return false
    }

    // finishes what a crash or a lost database connection left open, for everybody when there is no player
    suspend fun settle(player: UUID? = null): List<BoxEntry> {
        val now = System.currentTimeMillis()
        val refunds = mutableListOf<BoxEntry>()
        database.run { openPayments(player) }.forEach { transfer ->
            when (hasMoved(transfer, -transfer.amount)) {
                true -> refunds += database.run { refundPayment(transfer, now) }.entries
                false -> database.run { dropPayment(transfer.id) }
                null -> giveUp(transfer.id, plugin.server.getOfflinePlayer(transfer.player), transfer.amount)
            }
            moved -= transfer.id
        }
        database.run { openPayouts(player) }.forEach { transfer ->
            val paid = hasMoved(transfer, transfer.amount)
            if (paid == null) {
                giveUp(transfer.id, plugin.server.getOfflinePlayer(transfer.player), transfer.amount)
            } else {
                database.run { finishPayout(transfer, paid, now) }
            }
            moved -= transfer.id
        }
        return refunds
    }

    private fun hasMoved(transfer: OpenTransfer, change: Long): Boolean? =
        if (transfer.id in moved) moved[transfer.id]
        else vault?.hasMoved(plugin.server.getOfflinePlayer(transfer.player), transfer.before, change)

    private suspend fun giveUp(id: UUID, player: OfflinePlayer, amount: Long) {
        moved[id] = null
        plugin.logger.severe("Nobody can tell if $amount coins of ${player.name} moved, see /market admin unclear")
        plugin.server.getPlayer(player.uniqueId)?.let { plugin.messages.send(it, "payment_unclear", "money" to plugin.messages.money(amount)) }
        database.run { markUnclear(id, System.currentTimeMillis()) }
        moved -= id
    }

    private companion object {
        const val ATTEMPTS = 3
    }
}
