# Market

A Paper plugin for an auction house. Players sell what they hold, others bid on it or buy it right away, and whatever can't be handed over waits in a box.

![The market menu](docs/market.png)

## Features

- Auctions with a start price, an optional buy-now price and a duration from the config.
- Search by item, enchantment or seller, seven categories and four ways to sort.
- The money of a bid is taken right away and comes back when somebody bids more.
- A bid in the last 30 seconds gives everyone 30 seconds again.
- A collection box for items and money that came while a player was offline or had no room.
- A listing fee, a sales tax and a limit of auctions per rank.
- Its own balance, or your economy plugin through Vault.
- Staff can take auctions down and look up what a player listed, bid, sold and bought.
- SQLite or MySQL.

![An auction with its bids](docs/auction.png)

## Requirements

- Paper 26.3 (built against build 278)
- Java 25
- Vault and an economy plugin, only if you want to use their balance

## Install

Put `Market-1.0.0.jar` in the `plugins` folder and restart the server. Everyone starts with 1,000 coins. To use your economy plugin instead, set `economy` to `vault` in the config and restart.

## Commands

`/market`, `/ah` or `/auction`.

| Command | |
| --- | --- |
| `/market` | Opens the market |
| `/market sell [price] [buy now] [duration]` | Opens the sell menu for the item in your hand, `/market sell 1.5k 4000 1d` fills it in. `none` skips the buy-now price |
| `/market search <text>` | Opens the market with a search |
| `/market mine` | What you are selling and bidding on |
| `/market box` | Your collection box |
| `/market balance` | How much money you have |
| `/market admin view <id>` | Log of one auction |
| `/market admin log <player> [page]` | Log of a player |
| `/market admin return <id>` | Takes an auction down, the seller gets the item back |
| `/market admin remove <id>` | Takes an auction down, you get the item |
| `/market admin balance <player> give\|take <amount>` | Changes a balance, not with Vault |
| `/market admin unclear` | Payments where the economy plugin gave no clear answer |
| `/market admin reload` | Reads the config files again |

| Permission | Default | |
| --- | --- | --- |
| `market.use` | everyone | Open the market, bid and buy |
| `market.sell` | everyone | Sell items |
| `market.admin` | operators | Everything under `/market admin`, and the staff buttons in an auction |
| `market.limit.<name>` | operators | The limit with that name from the config |

![Selling an item](docs/sell.png)

## Config

`plugins/Market/config.yml`. All texts are in `messages.yml`, in MiniMessage format.

| Key | Default | |
| --- | --- | --- |
| `storage` | `sqlite` | Or `mysql`, with the login under `mysql` |
| `economy` | `builtin` | Or `vault` |
| `start_balance` | 1000 | Only for the built-in balance |
| `auction.durations` | 1h, 6h, 1d, 3d | What a seller can pick from |
| `auction.max_price` | 1,000,000,000 | |
| `auction.bid_step` | 5%, at least 1 | How much more the next bid has to be |
| `auction.extend_seconds` | 30 | What is left after a late bid, 0 turns it off |
| `auction.listing_fee` | 10 and 1% | Of the start price, not given back |
| `auction.sales_tax_percent` | 5 | Taken from what the seller gets |
| `auction.cancel` | `without_bids` | Or `always` or `never` |
| `limits` | 5, vip 15, staff 50 | Auctions a player can have at once |
| `blocked_items` | bedrock and similar | Also not inside of a shulker box or bundle |
| `categories` | seven | Up to 8, with icon, name and items |

`storage` and `economy` need a restart, for the rest `/market admin reload` is enough.

## Good to know

- Each server needs its own database, two servers can't share one.
- Prices are whole coins.
- If the database fails, the market closes until it is back. Nothing is lost.
- With the built-in balance, money and items are safe when the server crashes. An economy plugin saves on its own, so if the server is killed before it did, its balances can be off.
- Items with a lot of text, like a shulker box full of written books, can't be sold.

## Building

Needs Java 25, which Gradle downloads if it is missing.

```
./gradlew build   # jar in build/libs, runs the tests
```

## License

MIT
