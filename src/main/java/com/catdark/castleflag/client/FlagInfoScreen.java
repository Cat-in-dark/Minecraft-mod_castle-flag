package com.catdark.castleflag.client;

import com.catdark.castleflag.network.GenerationOpenRequestPacket;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.network.TransferRequestPacket;
import com.catdark.castleflag.team.FlagTeam;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.ChatFormatting;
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
 * Info screen for one castle flag, opened by right-clicking a flag currently held by the
 * player's own team (the server checks the team and sends {@code FlagInfoPacket}). Shows
 * the flag's tier, current team, founding team (when it changed hands) and whether it was
 * sealed by its kingdom's fall, plus the Relocate button that starts the transfer timer
 * ({@code TransferRequestPacket}) and the boundaries button that toggles the boundary
 * visuals ({@link BoundaryVisuals}) for this flag. Informational only: the game does not pause.
 */
public class FlagInfoScreen extends Screen {
    private static final int PANEL_WIDTH = 240;
    private static final int PANEL_HEIGHT = 182;
    private static final int PANEL_COLOR = 0xC0101010;

    private final int tier;
    private final FlagTeam currentTeam;
    private final FlagTeam ownerTeam;
    private final boolean sealed;
    private final ResourceLocation dimension;
    private final BlockPos pos;
    private final int transferSecondsLeft;
    private final double captureRadius;
    private final double flagAreaRadius;
    private final int maxDistance;
    private final int centerX;
    private final int centerZ;
    /** Info lines, built once on first render (render runs per frame while the screen is open). */
    private List<Component> lines;

    public FlagInfoScreen(int tier, FlagTeam currentTeam, FlagTeam ownerTeam, boolean sealed,
                          ResourceLocation dimension, BlockPos pos, int transferSecondsLeft,
                          double captureRadius, double flagAreaRadius,
                          int maxDistance, int centerX, int centerZ) {
        super(Component.translatable("screen.castleflag.flag_info.title"));
        this.tier = tier;
        this.currentTeam = currentTeam;
        this.ownerTeam = ownerTeam;
        this.sealed = sealed;
        this.dimension = dimension;
        this.pos = pos;
        this.transferSecondsLeft = transferSecondsLeft;
        this.captureRadius = captureRadius;
        this.flagAreaRadius = flagAreaRadius;
        this.maxDistance = maxDistance;
        this.centerX = centerX;
        this.centerZ = centerZ;
    }

    /** Informational only: the world keeps running while the screen is open (no singleplayer pause). */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /** Entry point used by the network handler (client main thread). */
    public static void open(int tier, FlagTeam currentTeam, FlagTeam ownerTeam, boolean sealed,
                            ResourceLocation dimension, BlockPos pos, int transferSecondsLeft,
                            double captureRadius, double flagAreaRadius,
                            int maxDistance, int centerX, int centerZ) {
        Minecraft.getInstance().setScreen(new FlagInfoScreen(
                tier, currentTeam, ownerTeam, sealed, dimension, pos, transferSecondsLeft,
                captureRadius, flagAreaRadius, maxDistance, centerX, centerZ));
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int panelY = this.height / 2 - PANEL_HEIGHT / 2;

        boolean transferring = this.transferSecondsLeft >= 0;
        Component transferLabel = transferring
                ? Component.translatable("screen.castleflag.flag_info.transfer_in_progress",
                        TeamService.formatTransferTime(this.transferSecondsLeft))
                : Component.translatable("screen.castleflag.flag_info.transfer");
        Button transferButton = Button.builder(transferLabel, button -> {
                    ModNetwork.requestTransfer(new TransferRequestPacket(this.dimension, this.pos));
                    this.onClose();
                })
                .bounds(centerX - 100, panelY + PANEL_HEIGHT - 48, 200, 20)
                .build();
        transferButton.active = !transferring; // 1.20.1 widgets expose `active` as a field, not a builder option
        addRenderableWidget(transferButton);

        boolean showingBoundaries = BoundaryVisuals.isShowing(this.dimension, this.pos);
        Component boundariesLabel = Component.translatable(showingBoundaries
                ? "screen.castleflag.flag_info.boundaries_hide"
                : "screen.castleflag.flag_info.boundaries_show");
        addRenderableWidget(Button.builder(boundariesLabel, button -> {
                    if (showingBoundaries) {
                        BoundaryVisuals.hide();
                    } else {
                        BoundaryVisuals.show(this.dimension, this.pos, this.captureRadius, this.flagAreaRadius,
                                this.maxDistance, this.centerX, this.centerZ);
                    }
                    this.onClose(); // back to the world to look at the boundaries
                })
                .bounds(centerX - 100, panelY + PANEL_HEIGHT - 72, 200, 20)
                .build());

        addRenderableWidget(Button.builder(
                Component.translatable("screen.castleflag.flag_info.generation"), button -> {
                    // The server validates ownership and answers with a generation
                    // snapshot, which opens the generation screen on this client.
                    ModNetwork.requestGenerationOpen(new GenerationOpenRequestPacket(this.dimension, this.pos));
                })
                .bounds(centerX - 100, panelY + PANEL_HEIGHT - 96, 200, 20)
                .build());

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

        if (lines == null) {
            lines = new ArrayList<>();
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
        }

        int lineY = panelY + 30;
        for (Component line : lines) {
            graphics.drawCenteredString(this.font, line, centerX, lineY, 0xFFFFFF);
            lineY += this.font.lineHeight + 2;
        }

        super.render(graphics, mouseX, mouseY, partialTick);
    }
}
