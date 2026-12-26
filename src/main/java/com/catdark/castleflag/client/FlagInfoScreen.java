package com.catdark.castleflag.client;

import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Read-only info screen for one castle flag, opened by right-clicking a flag that is
 * currently held by the player's own team (the server checks the team and sends
 * {@code FlagInfoPacket}). Shows the flag's tier, its current team, its founding team
 * (when it changed hands) and whether it was sealed by its kingdom's fall.
 * Purely informational for now; ESC or the Done button closes it.
 */
public class FlagInfoScreen extends Screen {
    private static final int PANEL_WIDTH = 240;
    private static final int PANEL_HEIGHT = 110;
    private static final int PANEL_COLOR = 0xC0101010;

    private final int tier;
    private final FlagTeam currentTeam;
    private final FlagTeam ownerTeam;
    private final boolean sealed;

    public FlagInfoScreen(int tier, FlagTeam currentTeam, FlagTeam ownerTeam, boolean sealed) {
        super(Component.translatable("screen.castleflag.flag_info.title"));
        this.tier = tier;
        this.currentTeam = currentTeam;
        this.ownerTeam = ownerTeam;
        this.sealed = sealed;
    }

    /** Informational only: the world keeps running while the screen is open (no singleplayer pause). */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /** Entry point used by the network handler (client main thread). */
    public static void open(int tier, FlagTeam currentTeam, FlagTeam ownerTeam, boolean sealed) {
        Minecraft.getInstance().setScreen(new FlagInfoScreen(tier, currentTeam, ownerTeam, sealed));
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int panelY = this.height / 2 - PANEL_HEIGHT / 2;
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), button -> this.onClose())
                .bounds(centerX - 100, panelY + PANEL_HEIGHT - 24, 200, 20)
                .build());
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics);

        int centerX = this.width / 2;
        int panelX = centerX - PANEL_WIDTH / 2;
        int panelY = this.height / 2 - PANEL_HEIGHT / 2;
        graphics.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + PANEL_HEIGHT, PANEL_COLOR);

        graphics.drawCenteredString(this.font, this.title, centerX, panelY + 10, 0xFFFFFF);

        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("screen.castleflag.flag_info.tier",
                this.tier > 0 ? Integer.toString(this.tier) : "?"));
        lines.add(Component.translatable("screen.castleflag.flag_info.team", this.currentTeam.displayName()));
        if (this.ownerTeam != this.currentTeam) {
            lines.add(Component.translatable("screen.castleflag.flag_info.owner", this.ownerTeam.displayName()));
        }
        if (this.sealed) {
            lines.add(Component.translatable("screen.castleflag.flag_info.sealed")
                    .withStyle(ChatFormatting.RED));
        }

        int lineY = panelY + 30;
        for (Component line : lines) {
            graphics.drawCenteredString(this.font, line, centerX, lineY, 0xFFFFFF);
            lineY += this.font.lineHeight + 2;
        }

        super.render(graphics, mouseX, mouseY, partialTick);
    }
}
