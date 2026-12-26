package net.mx1d.market.managers

import net.mx1d.market.utils.ItemPreview
import net.mx1d.market.utils.searchText
import org.bukkit.inventory.ItemStack
import java.util.UUID

data class Bid(val bidder: UUID, val name: String, val amount: Long, val time: Long)

class Listing(
    val id: Long,
    val seller: UUID,
    val sellerName: String,
    val data: ByteArray,
    val itemName: String,
    val startPrice: Long,
    val buyNow: Long?,
    val createdAt: Long,
    val endsAt: Long,
    val bids: List<Bid>
) {
    // only read on the main thread, the database works with the bytes
    val item: ItemStack by lazy { ItemStack.deserializeBytes(data) }

    val preview by lazy { ItemPreview(item) }

    val searchText by lazy { "${searchText(item)} ${sellerName.lowercase()}" }

    val topBid = bids.lastOrNull()
    val price = topBid?.amount ?: startPrice
}

class NewListing(
    val token: UUID,
    val seller: UUID,
    val sellerName: String,
    val data: ByteArray,
    val itemName: String,
    val startPrice: Long,
    val buyNow: Long?,
    val duration: Long
)

enum class Reason { SOLD, WON, BOUGHT, OUTBID, EXPIRED, CANCELLED, REMOVED, REFUND }

// something that belongs to a player but isn't in their inventory or balance yet, either an item or money
class BoxEntry(
    val id: UUID,
    val owner: UUID,
    val data: ByteArray?,
    val money: Long,
    val itemName: String,
    val reason: Reason,
    val listing: Long,
    val createdAt: Long
) {
    // null for money, and for an item this version can't read
    val item: ItemStack? by lazy {
        try {
            data?.let { ItemStack.deserializeBytes(it) }
        } catch (_: RuntimeException) {
            null
        }
    }

    val preview by lazy { item?.let { ItemPreview(it) } }
}

// token is the payment row of money taken through Vault, null when it comes from the built-in balance
class Payment(val player: UUID, val amount: Long, val token: UUID? = null)

// a transfer with the economy plugin that was not finished, before is the balance in cents when it started
class OpenTransfer(val id: UUID, val player: UUID, val amount: Long, val before: Long)

class LogEntry(val time: Long, val name: String, val action: String, val listing: Long, val amount: Long, val itemName: String)

enum class Status { OK, GONE, OWN, LEADING, TOO_LOW, TOO_HIGH, USE_BUY_NOW, HAS_BIDS, NO_MONEY }

// listing is what is still up after the change, null once it is over
class Outcome(val status: Status, val listing: Listing?, val entries: List<BoxEntry> = emptyList())
