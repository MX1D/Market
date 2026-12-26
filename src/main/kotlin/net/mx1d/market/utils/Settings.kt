package net.mx1d.market.utils

import net.mx1d.market.managers.Listing
import net.mx1d.market.managers.Status
import org.bukkit.Material
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.InvalidConfigurationException
import java.util.UUID
import java.util.logging.Logger

// far below where a double stops being exact, Vault only knows doubles
const val HIGHEST_PRICE = 1_000_000_000_000L

class Category(val id: String, val icon: Material, val name: String, private val patterns: List<Regex>) {
    fun matches(material: Material) = patterns.any { it.matches(material.name) }
}

class Settings(private val config: ConfigurationSection, private val logger: Logger) {
    val useVault = when (val economy = config.getString("economy").orEmpty().lowercase()) {
        "vault" -> true
        "builtin" -> false
        // guessing would give everybody other money
        else -> throw InvalidConfigurationException("economy has to be builtin or vault, not '$economy'")
    }
    val startBalance = config.getLong("start_balance").coerceAtLeast(0)

    val durations = config.getStringList("auction.durations").mapNotNull { text ->
        parseDuration(text).also { if (it == null) logger.warning("auction.durations: '$text' is not a duration") }
    }.sorted().ifEmpty { listOf(24 * 60 * 60 * 1000L) }

    val maxPrice = config.getLong("auction.max_price").coerceIn(1, HIGHEST_PRICE)
    val extendMillis = config.getLong("auction.extend_seconds").coerceAtLeast(0) * 1000
    val cancel = config.getString("auction.cancel").orEmpty().lowercase()
    private val taxPoints = points("auction.sales_tax_percent")
    val taxText: String = taxPoints.toBigDecimal().movePointLeft(2).stripTrailingZeros().toPlainString()

    val blockedItems = config.getStringList("blocked_items").mapNotNull { name ->
        Material.matchMaterial(name).also { if (it == null) logger.warning("blocked_items: there is no item called '$name'") }
    }.toSet()

    val categories = config.getConfigurationSection("categories")?.let { section ->
        section.getKeys(false).take(MAX_CATEGORIES).mapNotNull { id -> section.getConfigurationSection(id)?.let(::readCategory) }
    }.orEmpty()

    private val categoryOf = mutableMapOf<Material, Category?>()
    private val stepPoints = points("auction.bid_step.percent")
    private val stepMinimum = config.getLong("auction.bid_step.minimum").coerceAtLeast(1)
    private val feePoints = points("auction.listing_fee.percent")
    private val feeFlat = config.getLong("auction.listing_fee.flat").coerceIn(0, HIGHEST_PRICE)
    private val limits = config.getConfigurationSection("limits")?.let { section ->
        section.getKeys(false).associateWith { section.getInt(it) }
    }.orEmpty()

    init {
        if (cancel !in listOf("always", "without_bids", "never")) {
            logger.warning("auction.cancel has to be always, without_bids or never, not '$cancel'")
        }
    }

    // the menu asks for every listing, every second
    fun category(material: Material): Category? {
        if (material !in categoryOf) categoryOf[material] = categories.firstOrNull { it.matches(material) }
        return categoryOf[material]
    }

    fun fee(startPrice: Long) = feeFlat + share(startPrice, feePoints)

    fun tax(price: Long) = share(price, taxPoints)

    fun minimumBid(listing: Listing): Long {
        val top = listing.topBid ?: return listing.startPrice
        return top.amount + maxOf(stepMinimum, share(top.amount, stepPoints))
    }

    // checked before the money is touched and again inside the transaction
    fun checkBid(listing: Listing, bidder: UUID, amount: Long, now: Long) = when {
        listing.endsAt <= now -> Status.GONE
        listing.seller == bidder -> Status.OWN
        listing.topBid?.bidder == bidder -> Status.LEADING
        amount < minimumBid(listing) -> Status.TOO_LOW
        amount > maxPrice -> Status.TOO_HIGH
        listing.buyNow != null && amount >= listing.buyNow -> Status.USE_BUY_NOW
        else -> Status.OK
    }

    fun checkBuy(listing: Listing, buyer: UUID, amount: Long, now: Long) = when {
        listing.endsAt <= now || listing.buyNow != amount || amount <= (listing.topBid?.amount ?: 0) -> Status.GONE
        listing.seller == buyer -> Status.OWN
        else -> Status.OK
    }

    fun checkCancel(listing: Listing, player: UUID, now: Long) = when {
        listing.endsAt <= now || listing.seller != player -> Status.GONE
        cancel == "always" || cancel == "without_bids" && listing.bids.isEmpty() -> Status.OK
        else -> Status.HAS_BIDS
    }

    fun limit(hasPermission: (String) -> Boolean) =
        limits.filterKeys { it == "default" || hasPermission("market.limit.$it") }.values.maxOrNull() ?: 0

    private fun share(amount: Long, points: Int) = amount * points / 10_000

    // percentages are kept in hundredths, so no price ever goes through a double
    private fun points(key: String): Int {
        val points = config.getString(key)?.toBigDecimalOrNull()?.movePointRight(2)?.toInt()
        if (points == null || points !in 0..10_000) logger.warning("$key has to be between 0 and 100")
        return points?.coerceIn(0, 10_000) ?: 0
    }

    private fun readCategory(section: ConfigurationSection): Category {
        val icon = Material.matchMaterial(section.getString("icon").orEmpty())?.takeIf { it.isItem && !it.isAir }
        if (icon == null) logger.warning("categories.${section.name}.icon: there is no item called '${section.getString("icon")}'")
        val patterns = section.getStringList("items").map { Regex(it.uppercase().split("*").joinToString(".*") { part -> Regex.escape(part) }) }
        return Category(section.name, icon ?: Material.CHEST, section.getString("name") ?: section.name, patterns)
    }

    private companion object {
        // the first slot of the row is for everything
        const val MAX_CATEGORIES = 8
    }
}
