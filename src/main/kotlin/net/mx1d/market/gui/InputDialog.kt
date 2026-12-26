package net.mx1d.market.gui

import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.input.DialogInput
import io.papermc.paper.registry.data.dialog.type.DialogType
import net.kyori.adventure.text.event.ClickCallback
import net.mx1d.market.Market
import org.bukkit.entity.Player

private const val MAX_INPUT = 32

// asks for one line of text, the answer is null when the player backs out
fun askText(plugin: Market, player: Player, key: String, initial: String, answer: (String?) -> Unit) {
    fun button(name: String, read: Boolean) = ActionButton.builder(plugin.messages.get("dialog.$name"))
        .action(
            DialogAction.customClick(
                { response, _ ->
                    val text = if (read) response.getText("text").orEmpty().take(MAX_INPUT) else null
                    plugin.server.scheduler.runTask(plugin, Runnable { if (player.isOnline) answer(text) })
                },
                ClickCallback.Options.builder().build()
            )
        )
        .build()

    val dialog = Dialog.create { factory ->
        factory.empty()
            .base(
                DialogBase.builder(plugin.messages.get("dialog.$key.title"))
                    .inputs(
                        listOf(
                            DialogInput.text("text", plugin.messages.get("dialog.$key.label")).initial(initial).maxLength(MAX_INPUT).build()
                        )
                    )
                    .build()
            )
            .type(DialogType.confirmation(button("done", true), button("back", false)))
    }

    plugin.server.scheduler.runTask(plugin, Runnable {
        player.closeInventory()
        player.showDialog(dialog)
    })
}
