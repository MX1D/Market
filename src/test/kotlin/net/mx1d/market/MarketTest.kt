package net.mx1d.market

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.milkbowl.vault.economy.Economy
import net.milkbowl.vault.economy.EconomyResponse
import net.mx1d.market.gui.BoxMenu
import net.mx1d.market.gui.BrowseMenu
import net.mx1d.market.gui.ConfirmMenu
import net.mx1d.market.gui.ListingMenu
import net.mx1d.market.gui.Menu
import net.mx1d.market.gui.SellMenu
import net.mx1d.market.managers.BoxEntry
import net.mx1d.market.managers.Listing
import net.mx1d.market.managers.NewListing
import net.mx1d.market.managers.Payment
import net.mx1d.market.utils.contents
import net.mx1d.market.utils.itemText
import net.mx1d.market.utils.searchText
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.OfflinePlayer
import org.bukkit.block.ShulkerBox
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.ServicePriority
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mockbukkit.mockbukkit.inventory.ItemFactoryMock
import org.mockbukkit.mockbukkit.simulate.entity.PlayerSimulation
import java.lang.reflect.Proxy
import java.sql.DriverManager
import java.util.UUID
import java.util.function.UnaryOperator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

private const val HOUR = 3_600_000L

class MarketTest {
    private lateinit var server: ServerMock
    private lateinit var plugin: Market

    // the mock doesn't know how to show an item in chat
    private class TestServer : ServerMock() {
        private val factory = object : ItemFactoryMock() {
            override fun asHoverEvent(item: ItemStack, op: UnaryOperator<HoverEvent.ShowItem>): HoverEvent<HoverEvent.ShowItem> =
                HoverEvent.showItem(op.apply(HoverEvent.ShowItem.showItem(item.type.key, item.amount)))
        }

        override fun getItemFactory() = factory
    }

    // or how to save a player, and has no view for somebody without an open menu
    private class TestPlayer(private val mock: ServerMock, name: String) : PlayerMock(mock, name) {
        override fun saveData() = Unit

        override fun getOpenInventory(): InventoryView {
            val top: Inventory? = super.getOpenInventory().topInventory
            if (top == null) openInventory(mock.createInventory(null, 9))
            return super.getOpenInventory()
        }
    }

    // an economy plugin that can be told to misbehave
    private class TestEconomy {
        val balances = mutableMapOf<UUID, Double>()
        var onMove: (UUID, Double) -> Boolean? = { player, change ->
            balances.merge(player, change, Double::plus)
            true
        }

        val economy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Economy::class.java)) { _, method, arguments ->
            val player = (arguments?.firstOrNull() as? OfflinePlayer)?.uniqueId ?: UUID(0, 0)
            when (method.name) {
                "getBalance" -> balances[player] ?: 0.0
                "withdrawPlayer" -> respond(onMove(player, -(arguments[1] as Double)))
                "depositPlayer" -> respond(onMove(player, arguments[1] as Double))
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Economy

        // null is an answer without a result
        private fun respond(success: Boolean?): EconomyResponse {
            val type = success?.let { if (it) EconomyResponse.ResponseType.SUCCESS else EconomyResponse.ResponseType.FAILURE }
            return EconomyResponse(0.0, 0.0, type, "")
        }
    }

    @BeforeTest
    fun setUp() {
        server = MockBukkit.mock(TestServer())
    }

    @AfterTest
    fun tearDown() {
        // a mocked view without a top inventory breaks onDisable
        server.onlinePlayers.toList().forEach { (it as PlayerMock).disconnect() }
        MockBukkit.unmock()
    }

    // the plugin reads the file itself, MockBukkit.loadWithConfig never writes one
    private fun enable(change: (String) -> String) {
        plugin = server.pluginManager.loadPlugin(Market::class.java, emptyArray()) as Market
        plugin.pluginMeta.permissions.forEach { server.pluginManager.addPermission(it) }
        val config = javaClass.getResourceAsStream("/config.yml")!!.reader().readText()
        configFile().writeText(change(config))
        server.pluginManager.enablePlugin(plugin)
    }

    private fun configFile() = plugin.dataFolder.apply { mkdirs() }.resolve("config.yml")

    private fun load(economy: TestEconomy? = null) {
        enable { if (economy == null) it else it.replace("economy: builtin", "economy: vault") }
        if (economy != null) server.servicesManager.register(Economy::class.java, economy.economy, plugin, ServicePriority.Normal)
        until("the market is open") { plugin.auctions.ready }
    }

    // the database answers from its own thread, so ticks have to pass
    private fun until(what: String, seconds: Int = 10, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!condition()) {
            if (System.currentTimeMillis() > end) fail("timed out: $what")
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
    }

    private fun settle() = repeat(60) {
        server.scheduler.performOneTick()
        Thread.sleep(2)
    }

    private fun join(name: String): PlayerMock {
        val player = TestPlayer(server, name)
        server.addPlayer(player)
        settle()
        return player
    }

    private fun balance(player: Player) = plugin.auctions.payments.balance(player)

    private fun count(player: Player, material: Material) =
        player.inventory.storageContents.filterNotNull().filter { it.type == material }.sumOf { it.amount }

    // everything they got since the last time
    private fun messages(player: PlayerMock) =
        generateSequence { player.nextComponentMessage() }.map { PlainTextComponentSerializer.plainText().serialize(it) }.toList()

    private fun box(player: Player): List<BoxEntry> = plugin.database.loadBox(player.uniqueId)

    private fun list(seller: PlayerMock, item: ItemStack = ItemStack(Material.DIAMOND, 3), price: Long = 100, buyNow: Long? = 500): Listing {
        val before = plugin.auctions.active.map { it.id }.toSet()
        seller.inventory.setItemInMainHand(item)
        plugin.auctions.sell(seller, item.clone(), price, buyNow, HOUR)
        until("the item is listed") { plugin.auctions.active.any { it.id !in before } }
        settle()
        return plugin.auctions.active.first { it.id !in before }
    }

    // the block runs while every write of that kind fails
    private fun <T> failing(write: String, block: () -> T): T =
        DriverManager.getConnection("jdbc:sqlite:${plugin.dataFolder.resolve("market.db")}").use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TRIGGER broken BEFORE $write BEGIN SELECT RAISE(ABORT, 'broken'); END") }
            block().also { connection.createStatement().use { it.executeUpdate("DROP TRIGGER broken") } }
        }

    private fun click(player: PlayerMock, slot: Int, type: ClickType = ClickType.LEFT) =
        PlayerSimulation(player).simulateInventoryClick(player.openInventory, type, slot)

    private inline fun <reified T : Menu> menu(player: Player): T {
        settle()
        return assertIs<T>(player.openInventory.topInventory.getHolder(false))
    }

    @Test
    fun `selling and buying through the menus`() {
        load()
        val alex = join("Alex")
        val steve = join("Steve")
        alex.inventory.setItemInMainHand(ItemStack(Material.DIAMOND, 3))
        alex.performCommand("market sell 100 500 6h")
        menu<SellMenu>(alex)
        assertEquals(3, count(alex, Material.DIAMOND), "the item has to stay with the player until it is confirmed")

        click(alex, 40)
        click(alex, 40)
        until("the item is listed") { plugin.auctions.active.isNotEmpty() }
        settle()
        assertEquals(1, plugin.auctions.active.size)
        assertEquals(0, count(alex, Material.DIAMOND))
        assertEquals(1000 - 11, balance(alex))

        BrowseMenu(plugin, steve, "diam").open()
        menu<BrowseMenu>(steve)
        click(steve, 9)
        menu<ListingMenu>(steve)
        click(steve, 33)
        menu<ConfirmMenu>(steve)
        repeat(3) { click(steve, 10) }
        settle()

        assertEquals(3, count(steve, Material.DIAMOND))
        assertEquals(500, balance(steve))
        assertEquals(1000 - 11 + 475, balance(alex))
        assertTrue(plugin.auctions.active.isEmpty())
    }

    @Test
    fun `two players buying in the same tick`() {
        load()
        val listing = list(join("Alex"))
        val buyers = listOf(join("Steve"), join("Carl"))

        buyers.forEach { plugin.auctions.buy(it, listing.id, 500) }
        settle()

        assertEquals(3, buyers.sumOf { count(it, Material.DIAMOND) })
        assertEquals(listOf(500L, 1000L), buyers.map { balance(it) }.sorted())
    }

    @Test
    fun `what doesn't fit or belongs to somebody offline waits in the box`() {
        load()
        val alex = join("Alex")
        val steve = join("Steve")
        val listing = list(alex)
        alex.disconnect()
        for (slot in 0 until 36) steve.inventory.setItem(slot, ItemStack(Material.DIRT, 64))

        plugin.auctions.buy(steve, listing.id, 500)
        settle()
        assertEquals(475, box(alex).single().money)
        assertEquals(1, box(steve).size)

        plugin.auctions.openBox(steve)
        val menu = menu<BoxMenu>(steve)
        plugin.auctions.collect(steve, menu, box(steve))
        settle()
        assertEquals(1, box(steve).size, "a full inventory has to leave it in the box")

        steve.inventory.setItem(5, null)
        val entries = box(steve)
        repeat(3) { plugin.auctions.collect(steve, menu, entries) }
        settle()
        plugin.auctions.collect(steve, menu, entries)
        settle()
        assertEquals(3, count(steve, Material.DIAMOND))
        assertTrue(box(steve).isEmpty())
    }

    @Test
    fun `items can't be moved in or out of a menu`() {
        load()
        val steve = join("Steve")
        list(join("Alex"))
        steve.inventory.setItem(9, ItemStack(Material.DIRT, 5))
        BrowseMenu(plugin, steve).open()
        menu<BrowseMenu>(steve)

        for (click in listOf(ClickType.SHIFT_LEFT, ClickType.NUMBER_KEY, ClickType.DOUBLE_CLICK, ClickType.DROP, ClickType.SWAP_OFFHAND)) {
            for (slot in listOf(9, 48, 54)) assertTrue(click(steve, slot, click).isCancelled, "$click $slot")
        }
    }

    @Test
    fun `messages have their own text for one`() {
        load()
        val messages = plugin.messages
        fun plain(text: Component) = PlainTextComponentSerializer.plainText().serialize(text)
        fun counted(key: String, name: String, count: Long) = plain(messages.get(messages.counted(key, count), name to count))

        assertEquals("1 coin", plain(messages.money(1)))
        assertEquals("2 coins", plain(messages.money(2)))
        assertEquals("0 coins", plain(messages.money(0)))
        assertTrue(counted("box_waiting", "count", 1).startsWith("There is 1 thing waiting"))
        assertTrue(counted("box_waiting", "count", 2).startsWith("There are 2 things waiting"))
        assertEquals("You can't have more than 1 auction at once.", counted("limit_reached", "limit", 1))
        assertEquals("You can't have more than 5 auctions at once.", counted("limit_reached", "limit", 5))
    }

    @Test
    fun `limits and blocked items`() {
        load()
        val alex = join("Alex")
        repeat(5) { list(alex, ItemStack(Material.DIRT, it + 1), 1, null) }
        alex.inventory.setItemInMainHand(ItemStack(Material.STONE))
        plugin.auctions.sell(alex, ItemStack(Material.STONE), 1, null, HOUR)
        settle()
        assertEquals(5, plugin.auctions.active.size)

        alex.addAttachment(plugin, "market.limit.vip", true)
        list(alex, ItemStack(Material.STONE), 1, null)

        val shulker = ItemStack(Material.SHULKER_BOX)
        shulker.editMeta(BlockStateMeta::class.java) { meta ->
            meta.blockState = (meta.blockState as ShulkerBox).apply { inventory.addItem(ItemStack(Material.BEDROCK)) }
        }
        assertTrue(plugin.auctions.isBlocked(shulker))
    }

    @Test
    fun `an item is given back when the database fails`() {
        load()
        val alex = join("Alex")
        val item = ItemStack(Material.DIAMOND, 3)
        alex.inventory.setItemInMainHand(item)
        failing("INSERT ON market_log") {
            plugin.auctions.sell(alex, item.clone(), 100, null, HOUR)
            settle()
            assertEquals(0, count(alex, Material.DIAMOND))
        }

        until("the item is back", 20) { count(alex, Material.DIAMOND) == 3 }
        assertTrue(plugin.auctions.active.isEmpty())
        assertEquals(1000, balance(alex))
        until("the market is open again", 20) { plugin.auctions.ready }
    }

    @Test
    fun `an economy plugin that says no`() {
        val economy = TestEconomy()
        load(economy)
        val steve = join("Steve")
        val alex = join("Alex")
        economy.balances += mapOf(alex.uniqueId to 100.5, steve.uniqueId to 600.25)
        val listing = list(alex)
        assertEquals(89.5, economy.balances[alex.uniqueId])

        val move = economy.onMove
        economy.onMove = { _, _ -> false }
        plugin.auctions.buy(steve, listing.id, 500)
        settle()
        assertEquals(listing.id, plugin.auctions.active.single().id)

        // a seller who can't be paid finds the money in the box
        economy.onMove = { player, change -> if (change > 0) false else move(player, change) }
        plugin.auctions.buy(steve, listing.id, 500)
        settle()
        assertEquals(100.25, economy.balances[steve.uniqueId])
        assertEquals(3, count(steve, Material.DIAMOND))
        assertEquals(475, box(alex).single().money)
    }

    @Test
    fun `an economy plugin that throws`() {
        val economy = TestEconomy()
        load(economy)
        val steve = join("Steve")
        val alex = join("Alex")
        economy.balances += mapOf(alex.uniqueId to 100.0, steve.uniqueId to 2000.0)
        val listing = list(alex)
        val move = economy.onMove

        // after the money moved, the balance shows it was paid
        economy.onMove = { player, change ->
            economy.balances.merge(player, change, Double::plus)
            error("broken")
        }
        plugin.auctions.bid(steve, listing.id, 100)
        settle()
        assertEquals(100, plugin.auctions[listing.id]?.topBid?.amount)
        assertEquals(1900.0, economy.balances[steve.uniqueId])

        // the same without an exception
        economy.onMove = { player, change ->
            economy.balances.merge(player, change, Double::plus)
            null
        }
        val dave = join("Dave")
        economy.balances[dave.uniqueId] = 105.0
        plugin.auctions.bid(dave, listing.id, 105)
        settle()
        assertEquals(105, plugin.auctions[listing.id]?.topBid?.amount)
        assertEquals(2000.0, economy.balances[steve.uniqueId], "the refund was paid once")

        // even when it is broken in a worse way
        economy.onMove = { player, change ->
            economy.balances.merge(player, change, Double::plus)
            throw NoSuchMethodError("wrong version")
        }
        val carl = join("Carl")
        economy.balances[carl.uniqueId] = 111.0
        plugin.auctions.bid(carl, listing.id, 111)
        settle()
        assertEquals(111, plugin.auctions[listing.id]?.topBid?.amount)
        assertEquals(0.0, economy.balances[carl.uniqueId])
        assertEquals(105.0, economy.balances[dave.uniqueId])
        assertTrue(box(steve).isEmpty() && box(dave).isEmpty())

        // took something else, only staff can say what happened
        economy.onMove = { player, change ->
            economy.balances.merge(player, change / 2, Double::plus)
            error("broken")
        }
        plugin.auctions.buy(steve, listing.id, 500)
        settle()
        assertEquals(listing.id, plugin.auctions.active.single().id)
        val unclear = plugin.database.loadUnclear().single()
        assertEquals(500, unclear.amount)

        economy.onMove = move
        plugin.auctions.settleUnclear(unclear.id, true, server.consoleSender)
        settle()
        assertEquals(2000.0 - 250 + 500, economy.balances[steve.uniqueId])
        assertTrue(plugin.database.loadUnclear().isEmpty())
    }

    @Test
    fun `an economy plugin that throws and pays later`() {
        val economy = TestEconomy()
        load(economy)
        val steve = join("Steve")
        val alex = join("Alex")
        economy.balances += mapOf(alex.uniqueId to 111.0, steve.uniqueId to 2000.0)
        val listing = list(alex)
        val move = economy.onMove
        val late: (UUID, Double) -> Boolean? = { player, change ->
            server.scheduler.runTaskLater(plugin, Runnable { economy.balances.merge(player, change, Double::plus) }, 20)
            error("timeout")
        }

        economy.onMove = late
        plugin.auctions.bid(steve, listing.id, 100)
        settle()
        assertNull(plugin.auctions[listing.id]?.topBid)
        assertEquals(1900.0, economy.balances[steve.uniqueId])
        val payment = plugin.database.loadUnclear().single()
        assertEquals(100, payment.amount)

        economy.onMove = move
        plugin.auctions.settleUnclear(payment.id, true, server.consoleSender)
        settle()
        assertEquals(2000.0, economy.balances[steve.uniqueId])

        economy.onMove = { player, change -> if (change > 0) late(player, change) else move(player, change) }
        plugin.auctions.buy(steve, listing.id, 500)
        settle()
        assertEquals(575.0, economy.balances[alex.uniqueId])
        assertEquals(475, plugin.database.loadUnclear().single().amount)
        assertTrue(box(alex).isEmpty(), "it would be paid a second time")
    }

    @Test
    fun `an unclear payment stays unclear when the database fails too`() {
        val economy = TestEconomy()
        load(economy)
        val steve = join("Steve")
        val alex = join("Alex")
        economy.balances += mapOf(alex.uniqueId to 100.0, steve.uniqueId to 2000.0)
        val listing = list(alex)

        economy.onMove = { _, _ -> error("broken") }
        failing("UPDATE ON market_payments") {
            plugin.auctions.bid(steve, listing.id, 100)
            settle()
            assertTrue(plugin.database.loadUnclear().isEmpty())
        }
        until("staff can see it", 20) { plugin.database.loadUnclear().size == 1 }
        assertNull(plugin.auctions[listing.id]?.topBid)
    }

    @Test
    fun `a broken config never opens another market`() {
        val broken = listOf<(String) -> String>(
            { "$it\n\t- broken" },
            { it.replace("storage: sqlite", "") },
            { it.replace("economy: builtin", "") },
            { it.replace("economy: builtin", "economy: valut") },
            { it.replace("storage: sqlite", "storage: mysql").replace("  database: \"market\"", "") },
            { it.replace("storage: sqlite", "storage: mysql").replace("port: 3306", "port: \"33o6\"") }
        )
        broken.forEachIndexed { index, change ->
            enable(change)
            assertFalse(plugin.isEnabled, "config $index")
            assertFalse(plugin.dataFolder.resolve("market.db").exists(), "config $index")
            MockBukkit.unmock()
            server = MockBukkit.mock(TestServer())
        }

        load()
        val settings = plugin.settings
        val config = configFile().readText()
        broken.forEachIndexed { index, change ->
            configFile().writeText(change(config))
            assertFalse(plugin.reload(), "config $index")
            assertSame(settings, plugin.settings)
        }
        configFile().writeText(config.replace("max_price: 1000000000", "max_price: 50"))
        assertTrue(plugin.reload())
        assertEquals(50, plugin.settings.maxPrice)
    }

    @Test
    fun `an item with as much lore as possible can still be shown`() {
        load()
        val item = ItemStack(Material.DIAMOND)
        item.editMeta { meta -> meta.lore(List(256) { Component.text("line $it") }) }
        list(join("Alex"), item)

        val steve = join("Steve")
        BrowseMenu(plugin, steve).open()
        val lore = menu<BrowseMenu>(steve).inventory.getItem(9)?.lore().orEmpty()
        assertEquals(256, lore.size)
        assertEquals("line 0", PlainTextComponentSerializer.plainText().serialize(lore.first()))
        assertFalse(PlainTextComponentSerializer.plainText().serialize(lore.last()).startsWith("line"))
    }

    @Test
    fun `a menu that can't be drawn is closed`() {
        load()
        val steve = join("Steve")
        var broken = false
        object : Menu(plugin, steve, 1, Component.empty()) {
            override fun draw() = check(!broken)
        }.open()
        menu<Menu>(steve)

        broken = true
        settle()
        assertFalse(steve.openInventory.topInventory.getHolder(false) is Menu)
    }

    @Test
    fun `an open menu is worth nothing without the permission`() {
        load()
        val steve = join("Steve")
        val listing = list(join("Alex"))
        BrowseMenu(plugin, steve).open()
        menu<BrowseMenu>(steve)
        click(steve, 9)
        menu<ListingMenu>(steve)
        click(steve, 33)
        menu<ConfirmMenu>(steve)

        steve.addAttachment(plugin, "market.use", false)
        click(steve, 10)
        settle()
        assertEquals(0, count(steve, Material.DIAMOND))
        assertEquals(listing.id, plugin.auctions.active.single().id)
    }

    @Test
    fun `nothing in an item's name can be clicked`() {
        val evil = Component.text("free").clickEvent(ClickEvent.runCommand("/op Evil")).insertion("/op Evil")
        for (name in listOf(evil, Component.text("a ").append(evil), Component.translatable("item.minecraft.diamond", evil))) {
            val item = ItemStack(Material.DIAMOND, 2)
            item.editMeta { it.displayName(name) }
            assertTrue("free" in itemText(item).toString())
            assertFalse("/op" in itemText(item).toString())
        }
    }

    // mysql can finish it after the plugin stopped waiting and loaded the others
    @Test
    fun `an auction the database finished late is put up`() {
        load()
        val alex = join("Alex")
        val item = ItemStack(Material.DIAMOND)
        val new = NewListing(UUID.randomUUID(), alex.uniqueId, "Alex", item.serializeAsBytes(), "Diamond", 100, null, HOUR)
        alex.persistentDataContainer.set(NamespacedKey(plugin, "listing_token"), PersistentDataType.STRING, new.token.toString())
        val id = plugin.database.create(new, Payment(alex.uniqueId, 0), System.currentTimeMillis()).listing?.id
        assertTrue(plugin.auctions.active.isEmpty())

        plugin.auctions.openBox(alex)
        settle()
        assertEquals(id, plugin.auctions.active.single().id)
        assertEquals(0, count(alex, Material.DIAMOND))
        assertTrue(alex.persistentDataContainer.isEmpty)
    }

    @Test
    fun `an item that is too big stays in the hand`() {
        load()
        val alex = join("Alex")
        val item = ItemStack(Material.DIAMOND)
        item.editMeta { it.persistentDataContainer.set(NamespacedKey(plugin, "big"), PersistentDataType.STRING, "x".repeat(300_000)) }
        alex.inventory.setItemInMainHand(item)
        plugin.auctions.sell(alex, item.clone(), 100, null, HOUR)
        settle()
        assertEquals(1, count(alex, Material.DIAMOND))
        assertTrue(plugin.auctions.active.isEmpty())
    }

    @Test
    fun `a menu lists what is in a shulker box instead of sending it`() {
        load()
        val shulker = ItemStack(Material.SHULKER_BOX)
        shulker.editMeta(BlockStateMeta::class.java) { meta ->
            meta.blockState = (meta.blockState as ShulkerBox).apply {
                inventory.addItem(ItemStack(Material.DIAMOND, 64), ItemStack(Material.DIAMOND, 6))
                listOf(Material.DIRT, Material.STONE, Material.OAK_LOG, Material.COAL, Material.APPLE).forEach { inventory.addItem(ItemStack(it)) }
            }
        }
        val listing = list(join("Alex"), shulker)

        val steve = join("Steve")
        BrowseMenu(plugin, steve).open()
        val shown = assertNotNull(menu<BrowseMenu>(steve).inventory.getItem(9))
        assertTrue(contents(shown).isEmpty())
        val lore = shown.lore().orEmpty().map { PlainTextComponentSerializer.plainText().serialize(it) }
        assertEquals("70x", lore.first().substringBefore(' '))
        assertEquals("and 1 more", lore[5])

        plugin.auctions.buy(steve, listing.id, 500)
        settle()
        assertEquals(7, contents(steve.inventory.storageContents.filterNotNull().single()).size)
    }

    @Test
    fun `everybody hears about a purchase whose answer got lost`() {
        load()
        val alex = join("Alex")
        val steve = join("Steve")
        val carl = join("Carl")
        val listing = list(alex)
        plugin.auctions.bid(carl, listing.id, 100)
        settle()

        // the plugin knows nothing about this one, only that the next answer is an error
        plugin.database.buy(listing.id, "Steve", Payment(steve.uniqueId, 500), plugin.settings, System.currentTimeMillis())
        listOf(alex, steve, carl).forEach { messages(it) }
        failing("INSERT ON market_log") {
            steve.inventory.setItemInMainHand(ItemStack(Material.DIRT))
            plugin.auctions.sell(steve, ItemStack(Material.DIRT), 100, null, HOUR)
            settle()
        }
        until("the market is open again", 20) { plugin.auctions.ready }
        // the player's own check comes a little later
        repeat(40) { settle() }

        assertEquals(1, messages(alex).count { "was sold" in it })
        assertEquals(1, messages(steve).count { "You bought" in it })
        assertEquals(1, messages(carl).count { "are refunded" in it })
        assertEquals(500, balance(steve))
        assertTrue(plugin.auctions.active.isEmpty())
    }

    @Test
    fun `an enchanted book is found by what is in it`() {
        val book = ItemStack(Material.ENCHANTED_BOOK)
        book.editMeta(EnchantmentStorageMeta::class.java) { it.addStoredEnchant(Enchantment.MENDING, 1, false) }
        assertTrue("mending" in searchText(book))
    }

    @Test
    fun `an auction that is over never shows 0s`() {
        load()
        val steve = join("Steve")
        val alex = join("Alex")
        val item = ItemStack(Material.DIAMOND_SWORD)
        alex.inventory.setItemInMainHand(item)
        plugin.auctions.sell(alex, item.clone(), 100, null, 1000)
        until("the item is listed") { plugin.auctions.active.isNotEmpty() }
        val listing = plugin.auctions.active.single()
        val menu = ListingMenu(plugin, steve, listing.id) {}

        Thread.sleep(maxOf(0, listing.endsAt - System.currentTimeMillis() + 5))
        menu.refresh()
        val shown = listOf(13, 40).mapNotNull { menu.inventory.getItem(it) }
        assertFalse(shown.any { icon -> (icon.lore().orEmpty() + icon.effectiveName()).any { "0s" in PlainTextComponentSerializer.plainText().serialize(it) } })
        assertTrue(shown.first().hasItemFlag(ItemFlag.HIDE_ATTRIBUTES))
        assertFalse(listing.item.hasItemFlag(ItemFlag.HIDE_ATTRIBUTES))
    }
}
