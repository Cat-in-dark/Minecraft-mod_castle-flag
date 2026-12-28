package com.catdark.castleflag.client;

import com.catdark.castleflag.network.JoinTeamRequestPacket;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Confirmation popup for a neutral player who right-clicked a tier 1 (main) flag:
 * "Join team X?" with Join / Cancel buttons. Confirming sends
 * {@link JoinTeamRequestPacket}; the server re-validates neutrality, tier and holder
 * before assigning the team. Like the flag info screen, the game does not pause.
 */
public class JoinConfirmScreen extends Screen {
    private static final int PANEL_WIDTH = 240;
    private static final int PANEL_HEIGHT = 104;
    private static final int PANEL_COLOR = 0xC0101010;

    private final ResourceLocation dimension;
    private final BlockPos pos;
    private final FlagTeam team;
    private final FlagTeam ownerTeam;
    /** Prompt lines, built once on first render (render runs per frame while the screen is open). */
    private List<Component> lines;

    public JoinConfirmScreen(ResourceLocation dimension, BlockPos pos, FlagTeam team, FlagTeam ownerTeam) {
        super(Component.translatable("screen.castleflag.join.title"));
        this.dimension = dimension;
        this.pos = pos;
        this.team = team;
        this.ownerTeam = ownerTeam;
    }

    /** Informational only: the world keeps running while the screen is open (no singleplayer pause). */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /** Entry point used by the network handler (client main thread). */
    public static void open(ResourceLocation dimension, BlockPos pos, FlagTeam team, FlagTeam ownerTeam) {
        Minecraft.getInstance().setScreen(new JoinConfirmScreen(dimension, pos, team, ownerTeam));
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int panelY = this.height / 2 - PANEL_HEIGHT / 2;

        addRenderableWidget(Button.builder(Component.translatable("screen.castleflag.join.confirm"), button -> {
                    ModNetwork.requestJoinTeam(new JoinTeamRequestPacket(this.dimension, this.pos));
                    this.onClose();
                })
                .bounds(centerX - 104, panelY + PANEL_HEIGHT - 24, 100, 20)
                .build());

        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), button -> this.onClose())
                .bounds(centerX + 4, panelY + PANEL_HEIGHT - 24, 100, 20)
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

        if (lines == null) {
            lines = new ArrayList<>();
            lines.add(Component.translatable("screen.castleflag.join.question", this.team.displayName()));
            if (this.ownerTeam != this.team) {
                lines.add(Component.translatable("screen.castleflag.flag_info.owner", this.ownerTeam.displayName()));
            }
        }

        int lineY = panelY + 32;
        for (Component line : lines) {
            graphics.drawCenteredString(this.font, line, centerX, lineY, 0xFFFFFF);
            lineY += this.font.lineHeight + 2;
        }

        super.render(graphics, mouseX, mouseY, partialTick);
    }
}
