package net.mx1d.market

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import net.mx1d.market.commands.AdminCommand
import net.mx1d.market.commands.MarketCommand
import net.mx1d.market.database.DatabaseManager
import net.mx1d.market.gui.Menu
import net.mx1d.market.gui.MenuListener
import net.mx1d.market.listeners.PlayerConnectionListener
import net.mx1d.market.managers.AuctionManager
import net.mx1d.market.utils.Messages
import net.mx1d.market.utils.Settings
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import java.sql.SQLException

// open because MockBukkit loads a subclass in the tests
open class Market : JavaPlugin() {
    lateinit var settings: Settings
        private set
    lateinit var messages: Messages
        private set
    lateinit var database: DatabaseManager
        private set
    lateinit var auctions: AuctionManager
        private set

    override fun onEnable() {
        saveDefaultConfig()
        try {
            val config = readConfig()
            settings = Settings(config, logger)
            messages = Messages(this)
            database = DatabaseManager(config, dataFolder)
        } catch (e: Exception) {
            logger.severe("Could not read config.yml, disabling Market: ${e.message}")
            server.pluginManager.disablePlugin(this)
            return
        }

        try {
            database.connect()
        } catch (e: SQLException) {
            logger.severe("Could not open the database, disabling Market: ${(e.cause ?: e).message}")
            server.pluginManager.disablePlugin(this)
            return
        }

        auctions = AuctionManager(this, database)
        auctions.start()

        server.pluginManager.registerEvents(PlayerConnectionListener(this), this)
        server.pluginManager.registerEvents(MenuListener(), this)
        server.scheduler.runTaskTimer(this, Runnable { auctions.tick() }, 20, 1)

        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            val command = MarketCommand(this).build(AdminCommand(this).build())
            event.registrar().register(command, "Buy and sell items", listOf("ah", "auction"))
        }
    }

    override fun onDisable() {
        // clicks in an open menu are no longer cancelled once the plugin is gone
        server.onlinePlayers.filter { it.openInventory.topInventory.getHolder(false) is Menu }.forEach { it.closeInventory() }
        if (::auctions.isInitialized) auctions.stop()
        if (::database.isInitialized && !database.close()) {
            logger.warning("The database did not answer in time, open changes are checked on the next start")
        }
    }

    // the economy and the database are only read on startup. False when the old settings are kept
    fun reload(): Boolean {
        try {
            settings = Settings(readConfig(), logger)
        } catch (e: Exception) {
            logger.severe("Could not read config.yml, keeping the old settings: ${e.message}")
            return false
        }
        messages = Messages(this)
        return true
    }

    // getConfig() turns a broken file into the defaults, that would open an empty market with other money
    private fun readConfig(): YamlConfiguration {
        val config = YamlConfiguration()
        config.load(dataFolder.resolve("config.yml"))
        val mysql = config.getString("storage").equals("mysql", ignoreCase = true)
        val needed = listOf("storage", "economy") + if (mysql) listOf("mysql.host", "mysql.port", "mysql.database") else emptyList()
        needed.firstOrNull { config.getString(it).isNullOrBlank() }?.let { throw InvalidConfigurationException("$it is missing") }
        if (mysql && !config.isInt("mysql.port")) throw InvalidConfigurationException("mysql.port has to be a number")

        getResource("config.yml")?.reader()?.use { config.setDefaults(YamlConfiguration.loadConfiguration(it)) }
        return config
    }
}
