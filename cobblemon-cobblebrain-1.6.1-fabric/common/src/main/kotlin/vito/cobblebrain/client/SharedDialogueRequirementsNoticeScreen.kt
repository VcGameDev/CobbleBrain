package vito.cobblebrain.client

import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

class SharedDialogueRequirementsNoticeScreen(
    private val parentScreen: Screen?,
    private val isMonolithOff: Boolean,
    private val isCustomPromptOff: Boolean,
    private val isPersonalityEditOff: Boolean
) : Screen(Component.translatable("cobblebrain.screen.shared_dialogue_notice.title")) {

    override fun init() {
        val cx = width / 2
        val cy = height / 2

        addRenderableWidget(
            Button.builder(Component.translatable("cobblebrain.button.back")) {
                minecraft?.setScreen(parentScreen)
            }.bounds(cx - 50, cy + 44, 100, 20).build()
        )
    }

    override fun renderBackground(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.renderBackground(guiGraphics, mouseX, mouseY, partialTick)
        val cx = width / 2
        val cy = height / 2

        // Draw background box behind widgets
        guiGraphics.fill(cx - 190, cy - 66, cx + 190, cy + 72, 0xCC000000.toInt())
        guiGraphics.fill(cx - 189, cy - 65, cx + 189, cy + 71, 0xFF1A1A1A.toInt())
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.render(guiGraphics, mouseX, mouseY, partialTick)

        val cx = width / 2
        val cy = height / 2

        // Title
        guiGraphics.drawCenteredString(
            font,
            Component.translatable("cobblebrain.screen.shared_dialogue_notice.title"),
            cx,
            cy - 54,
            0xFFFFCC00.toInt()
        )

        // Subtitle
        guiGraphics.drawCenteredString(
            font,
            Component.translatable("cobblebrain.screen.shared_dialogue_notice.desc"),
            cx,
            cy - 34,
            0xFFCCCCCC.toInt()
        )

        // Requirements checklist
        fun drawReq(ok: Boolean, key: String, y: Int) {
            val prefix = if (ok) "✔ " else "✖ "
            val color = if (ok) 0xFF55FF55.toInt() else 0xFFFF5555.toInt()
            val text = Component.literal(prefix).append(Component.translatable(key))
            guiGraphics.drawCenteredString(font, text, cx, y, color)
        }

        drawReq(isMonolithOff, "cobblebrain.screen.shared_dialogue_notice.req_optimized", cy - 12)
        drawReq(isCustomPromptOff, "cobblebrain.screen.shared_dialogue_notice.req_prompt", cy + 4)
        drawReq(isPersonalityEditOff, "cobblebrain.screen.shared_dialogue_notice.req_personality", cy + 20)
    }
}
