package com.catdark.castleflag.client;

import com.catdark.castleflag.network.GenerationActionPacket;
import com.catdark.castleflag.network.GenerationOpenRequestPacket;
import com.catdark.castleflag.network.GenerationStatePacket;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.team.GenerationCatalog;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Generation management screen for one castle flag, opened from the flag info screen
 * via the server snapshot ({@link GenerationStatePacket}). Three pages: the generation
 * list with resource unlocks, the flag's storage (click a stack to take it), and the
 * four upgrade tracks with their fixed next-level costs. Every button sends a
 * {@link GenerationActionPacket}; the server validates and answers with a fresh
 * snapshot, which refreshes this screen in place. The game does not pause.
 */
public class GenerationScreen extends Screen {
    private static final int PANEL_COLOR = 0xC0101010;
    private static final int PAGE_GENERATION = 0;
    private static final int PAGE_STORAGE = 1;
    private static final int PAGE_UPGRADES = 2;
    private static final int SLOT_SIZE = 20;
    private static final int SLOT_COLS = 9;
    /** Height of one resource row in the generation list (name line + cost line + spacing). */
    private static final int RESOURCE_ROW_HEIGHT = 34;
    /** How often the open screen asks the server for a fresh snapshot (timers/storage stay live). */
    private static final long REFRESH_INTERVAL_MILLIS = 2000L;

    private GenerationStatePacket state;
    private int page = PAGE_GENERATION;
    /** First visible row of the (scrollable) generation list. */
    private int generationScrollRow = 0;
    /** Localized item names by registry id, resolved once (catalog and cost items). */
    private final Map<String, String> itemNames = new HashMap<>();
    /** Render-only icon stacks by resource id, resolved once. */
    private final Map<String, ItemStack> itemIcons = new HashMap<>();
    /** Wall-clock time the current snapshot was received (the cycle countdown extrapolates from it). */
    private long stateReceivedMillis;
    /** Wall-clock time of the last periodic refresh request sent to the server. */
    private long lastRefreshRequestMillis;

    public GenerationScreen(GenerationStatePacket state) {
        super(Component.translatable("screen.castleflag.generation.title"));
        this.state = state;
        this.stateReceivedMillis = Util.getMillis();
        this.lastRefreshRequestMillis = this.stateReceivedMillis;
        for (GenerationCatalog.ResourceDef def : GenerationCatalog.RESOURCES) {
            itemNames.put(def.itemId(), displayNameOf(def.itemId()));
            Item item = TeamService.resolveItem(def.itemId());
            if (item != null) {
                this.itemIcons.put(def.itemId(), new ItemStack(item));
            }
        }
    }

    /** Entry point used by the network handler (client main thread): open or refresh in place. */
    public static void open(GenerationStatePacket packet) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof GenerationScreen screen) {
            screen.updateState(packet);
        } else {
            mc.setScreen(new GenerationScreen(packet));
        }
    }

    private void updateState(GenerationStatePacket packet) {
        // Periodic refreshes arrive every couple of seconds; only rebuild the widgets when
        // something structural changed (levels, storage, unlocks, costs, status). A snapshot
        // that differs only in the countdown just swaps the data - the timer text extrapolates.
        boolean rebuild = !hasSameStructure(packet);
        this.state = packet;
        this.stateReceivedMillis = Util.getMillis();
        if (rebuild) {
            this.clearWidgets();
            this.init();
        }
    }

    /** Structural snapshot comparison (the cycle countdown is intentionally excluded). */
    private boolean hasSameStructure(GenerationStatePacket other) {
        GenerationStatePacket current = this.state;
        for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
            if (current.levelOf(upgrade) != other.levelOf(upgrade)
                    || !current.costOf(upgrade).equals(other.costOf(upgrade))) {
                return false;
            }
        }
        if (current.slotLimit() != other.slotLimit()
                || current.storageSlotsPerLevel() != other.storageSlotsPerLevel()
                || current.status() != other.status()) {
            return false;
        }
        if (!new HashSet<>(current.unlocked()).equals(new HashSet<>(other.unlocked()))
                || !current.selected().equals(other.selected())) {
            return false;
        }
        return storageEquals(current.storage(), other.storage());
    }

    private static boolean storageEquals(List<ItemStack> a, List<ItemStack> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            ItemStack x = a.get(i);
            ItemStack y = b.get(i);
            if (x.isEmpty() || y.isEmpty()) {
                if (x.isEmpty() != y.isEmpty()) {
                    return false;
                }
            } else if (!ItemStack.matches(x, y) || x.getCount() != y.getCount()) {
                return false;
            }
        }
        return true;
    }

    /** Seconds until the next cycle, extrapolated from the snapshot receipt time. */
    private int displayedCycleSeconds() {
        long elapsed = (Util.getMillis() - this.stateReceivedMillis) / 1000L;
        return (int) Math.max(0L, (long) this.state.cycleSecondsLeft() - elapsed);
    }

    /** Informational only: the world keeps running while the screen is open (no singleplayer pause). */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------ layout

    private int panelW() {
        return Math.min(440, Math.max(160, this.width - 16));
    }

    private int panelH() {
        return Math.min(240, Math.max(160, this.height - 16));
    }

    private int panelX() {
        return (this.width - panelW()) / 2;
    }

    private int panelY() {
        return (this.height - panelH()) / 2;
    }

    private int generationContentY() {
        return panelY() + 56;
    }

    /** Resource rows fully visible in the scrollable generation list viewport. */
    private int visibleGenerationRows() {
        int viewportHeight = panelY() + panelH() - 28 - generationContentY();
        return Math.max(1, viewportHeight / RESOURCE_ROW_HEIGHT);
    }

    private int generationTotalRows() {
        return (GenerationCatalog.RESOURCES.size() + 1) / 2;
    }

    private int storageGridX() {
        return panelX() + (panelW() - SLOT_COLS * SLOT_SIZE) / 2;
    }

    private int storageGridY() {
        return panelY() + 62;
    }

    // ------------------------------------------------------------------ widgets

    @Override
    protected void init() {
        buildWidgets();
    }

    private void buildWidgets() {
        int px = panelX();
        int py = panelY();
        int pw = panelW();
        int ph = panelH();

        String[] tabKeys = {
                "screen.castleflag.generation.tab_generation",
                "screen.castleflag.generation.tab_storage",
                "screen.castleflag.generation.tab_upgrades"
        };
        int tabW = (pw - 16 - 8) / 3;
        for (int i = 0; i < tabKeys.length; i++) {
            final int targetPage = i;
            Button tab = Button.builder(Component.translatable(tabKeys[i]), button -> {
                        this.page = targetPage;
                        this.clearWidgets();
                        this.buildWidgets();
                    })
                    .bounds(px + 8 + i * (tabW + 4), py + 16, tabW, 16)
                    .build();
            tab.active = this.page != i;
            addRenderableWidget(tab);
        }

        addRenderableWidget(Button.builder(Component.translatable("gui.done"), button -> this.onClose())
                .bounds(px + pw - 58, py + ph - 22, 50, 18)
                .build());

        switch (this.page) {
            case PAGE_STORAGE -> buildStoragePage();
            case PAGE_UPGRADES -> buildUpgradesPage();
            default -> buildGenerationPage();
        }
    }

    private void buildGenerationPage() {
        int px = panelX();
        int contentY = generationContentY();
        int colW = (panelW() - 16 - 4) / 2;
        int visibleRows = visibleGenerationRows();
        int maxScroll = Math.max(0, generationTotalRows() - visibleRows);
        this.generationScrollRow = Math.max(0, Math.min(this.generationScrollRow, maxScroll));
        int index = 0;
        for (GenerationCatalog.ResourceDef def : GenerationCatalog.RESOURCES) {
            final String itemId = def.itemId();
            int row = index / 2;
            int col = index % 2;
            index++;
            if (row < this.generationScrollRow || row >= this.generationScrollRow + visibleRows) {
                continue; // scrolled out of the viewport
            }
            int x = px + 8 + col * (colW + 4);
            int y = contentY + (row - this.generationScrollRow) * RESOURCE_ROW_HEIGHT;
            boolean qualityLocked = state.levelOf(GenerationCatalog.Upgrade.QUALITY)
                    < GenerationCatalog.requiredQuality(def.category());
            if (qualityLocked) {
                continue; // drawn as text only in render()
            }
            boolean unlocked = state.unlocked().contains(itemId);
            boolean selected = state.selected().contains(itemId);
            if (unlocked) {
                Button toggle = Button.builder(Component.literal(selected ? "-" : "+"), button ->
                                sendAction(GenerationActionPacket.ACTION_TOGGLE_RESOURCE, itemId, 0))
                        .bounds(x + 3, y + 8, 18, 18)
                        .build();
                toggle.active = selected || state.selected().size() < state.slotLimit();
                addRenderableWidget(toggle);
            } else {
                Button unlock = Button.builder(
                                Component.translatable("screen.castleflag.generation.unlock"), button ->
                                sendAction(GenerationActionPacket.ACTION_UNLOCK_RESOURCE, itemId, 0))
                        .bounds(x + colW - 59, y + 8, 56, 18)
                        .build();
                unlock.active = canAfford(def.unlockCost());
                addRenderableWidget(unlock);
            }
        }
    }

    private void buildStoragePage() {
        int px = panelX();
        int py = panelY();
        int pw = panelW();
        int ph = panelH();
        Button takeAll = Button.builder(
                        Component.translatable("screen.castleflag.generation.take_all"), button ->
                        sendAction(GenerationActionPacket.ACTION_TAKE_ALL, "", 0))
                .bounds(px + pw / 2 - 60, py + ph - 22, 120, 18)
                .build();
        takeAll.active = hasStoredItems();
        addRenderableWidget(takeAll);
    }

    private void buildUpgradesPage() {
        int px = panelX();
        int py = panelY();
        int pw = panelW();
        int contentY = py + 40;
        GenerationCatalog.Upgrade[] upgrades = GenerationCatalog.Upgrade.values();
        for (int i = 0; i < upgrades.length; i++) {
            GenerationCatalog.Upgrade upgrade = upgrades[i];
            int level = state.levelOf(upgrade);
            if (level >= upgrade.maxLevel()) {
                continue; // MAX is drawn as text in render()
            }
            final String upgradeKey = upgrade.key();
            Button buy = Button.builder(
                            Component.translatable("screen.castleflag.generation.buy"), button ->
                            sendAction(GenerationActionPacket.ACTION_BUY_UPGRADE, upgradeKey, 0))
                    .bounds(px + pw - 72, contentY + i * 46 + 2, 64, 18)
                    .build();
            buy.active = canAfford(state.costOf(upgrade));
            addRenderableWidget(buy);
        }
    }

    private void sendAction(int action, String stringArg, int intArg) {
        ModNetwork.requestGenerationAction(new GenerationActionPacket(
                state.dimension(), state.pos(), action, stringArg, intArg));
    }

    private boolean hasStoredItems() {
        for (ItemStack stack : state.storage()) {
            if (!stack.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Client-side affordability estimate from the snapshot storage plus the local player
     * inventory. The server re-checks authoritatively before deducting anything.
     */
    private boolean canAfford(List<GenerationCatalog.ItemCost> costs) {
        if (this.state.debugFree()) {
            return true; // debug mode: unlock/buy buttons are always clickable
        }
        Map<String, Integer> available = new HashMap<>();
        for (ItemStack stack : state.storage()) {
            addAvailable(available, stack);
        }
        if (this.minecraft != null && this.minecraft.player != null) {
            var inventory = this.minecraft.player.getInventory();
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                addAvailable(available, inventory.getItem(i));
            }
        }
        for (GenerationCatalog.ItemCost cost : costs) {
            if (available.getOrDefault(cost.itemId(), 0) < cost.count()) {
                return false;
            }
        }
        return true;
    }

    private static void addAvailable(Map<String, Integer> available, ItemStack stack) {
        String id = itemIdOf(stack);
        if (id != null) {
            available.merge(id, stack.getCount(), Integer::sum);
        }
    }

    @Nullable
    private static String itemIdOf(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id == null ? null : id.toString();
    }

    // ------------------------------------------------------------------ generation list scrolling

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (this.page == PAGE_GENERATION && delta != 0.0D && isOverGenerationViewport(mouseX, mouseY)) {
            int maxScroll = Math.max(0, generationTotalRows() - visibleGenerationRows());
            if (maxScroll > 0) {
                int step = delta > 0 ? -1 : 1;
                int next = Math.max(0, Math.min(maxScroll, this.generationScrollRow + step));
                if (next != this.generationScrollRow) {
                    this.generationScrollRow = next;
                    this.clearWidgets();
                    this.buildWidgets();
                }
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    private boolean isOverGenerationViewport(double mouseX, double mouseY) {
        return mouseX >= panelX() && mouseX < panelX() + panelW()
                && mouseY >= generationContentY() && mouseY < panelY() + panelH() - 28;
    }

    // ------------------------------------------------------------------ storage clicks

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (this.page == PAGE_STORAGE && button == 0) {
            int slot = storageSlotAt(mouseX, mouseY);
            if (slot >= 0 && !state.storage().get(slot).isEmpty()) {
                sendAction(GenerationActionPacket.ACTION_TAKE_SLOT, "", slot);
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private int storageSlotAt(double mouseX, double mouseY) {
        int relX = (int) mouseX - storageGridX();
        int relY = (int) mouseY - storageGridY();
        if (relX < 0 || relY < 0) {
            return -1;
        }
        int col = relX / SLOT_SIZE;
        int row = relY / SLOT_SIZE;
        if (col >= SLOT_COLS) {
            return -1;
        }
        int slot = row * SLOT_COLS + col;
        return slot < state.storage().size() ? slot : -1;
    }

    // ------------------------------------------------------------------ render

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Keep the open screen live: the server re-sends a snapshot every couple of
        // seconds (generation cycles, storage filling, purchases by teammates).
        long now = Util.getMillis();
        if (now - this.lastRefreshRequestMillis >= REFRESH_INTERVAL_MILLIS) {
            this.lastRefreshRequestMillis = now;
            ModNetwork.requestGenerationOpen(new GenerationOpenRequestPacket(state.dimension(), state.pos()));
        }

        this.renderBackground(graphics);

        int px = panelX();
        int py = panelY();
        int pw = panelW();
        int ph = panelH();
        graphics.fill(px, py, px + pw, py + ph, PANEL_COLOR);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, py + 6, 0xFFFFFF);

        switch (this.page) {
            case PAGE_STORAGE -> renderStoragePage(graphics, mouseX, mouseY);
            case PAGE_UPGRADES -> renderUpgradesPage(graphics);
            default -> renderGenerationPage(graphics, mouseX, mouseY);
        }

        super.render(graphics, mouseX, mouseY, partialTick);
    }

    private void renderGenerationPage(GuiGraphics graphics, int mouseX, int mouseY) {
        int px = panelX();
        int py = panelY();
        int pw = panelW();

        Component statusText;
        int statusColor;
        switch (state.status()) {
            case RUNNING -> {
                statusText = Component.translatable("screen.castleflag.generation.status_running",
                        displayedCycleSeconds());
                statusColor = 0xFF55FF55;
            }
            case NO_RESOURCES -> {
                statusText = Component.translatable("screen.castleflag.generation.status_no_resources");
                statusColor = 0xFFFF5555;
            }
            case NO_COMMON -> {
                statusText = Component.translatable("screen.castleflag.generation.status_no_common");
                statusColor = 0xFFFF5555;
            }
            case STORAGE_FULL -> {
                statusText = Component.translatable("screen.castleflag.generation.status_storage_full");
                statusColor = 0xFFFFAA00;
            }
            default -> {
                statusText = Component.empty();
                statusColor = 0xFFFFFF;
            }
        }
        graphics.drawString(this.font, statusText.getString(), px + 8, py + 38, statusColor);
        graphics.drawString(this.font, Component.translatable("screen.castleflag.generation.list_slots",
                state.selected().size(), state.slotLimit()).getString(), px + 8, py + 48, 0xFFFFFF);
        if (state.debugFree()) {
            String badge = Component.translatable("screen.castleflag.generation.debug_badge").getString();
            graphics.drawString(this.font, badge, px + pw - 8 - this.font.width(badge), py + 48, 0xFFFFAA00);
        }

        int contentY = generationContentY();
        int colW = (pw - 16 - 4) / 2;
        int quality = state.levelOf(GenerationCatalog.Upgrade.QUALITY);
        int visibleRows = visibleGenerationRows();
        ItemStack hoveredIcon = null;
        int index = 0;
        for (GenerationCatalog.ResourceDef def : GenerationCatalog.RESOURCES) {
            int row = index / 2;
            int col = index % 2;
            index++;
            if (row < this.generationScrollRow || row >= this.generationScrollRow + visibleRows) {
                continue; // scrolled out of the viewport
            }
            int x = px + 8 + col * (colW + 4);
            int y = contentY + (row - this.generationScrollRow) * RESOURCE_ROW_HEIGHT;

            // Row frame behind the icon/text (buttons render on top of it later).
            int cellY = y + 3;
            int cellH = RESOURCE_ROW_HEIGHT - 6;
            graphics.fill(x, cellY, x + colW, cellY + cellH, 0xE61A1A1A);
            graphics.fill(x, cellY, x + colW, cellY + 1, 0xFF6E6E6E);
            graphics.fill(x, cellY + cellH - 1, x + colW, cellY + cellH, 0xFF6E6E6E);
            graphics.fill(x, cellY, x + 1, cellY + cellH, 0xFF6E6E6E);
            graphics.fill(x + colW - 1, cellY, x + colW, cellY + cellH, 0xFF6E6E6E);

            ItemStack icon = this.itemIcons.get(def.itemId());
            if (icon != null) {
                graphics.renderItem(icon, x + 24, y + 9);
                if (mouseX >= x + 24 && mouseX < x + 40 && mouseY >= y + 9 && mouseY < y + 25) {
                    hoveredIcon = icon;
                }
            }

            String name = nameOf(def.itemId()) + " x" + formatMultiplier(def.multiplier());
            int requiredQuality = GenerationCatalog.requiredQuality(def.category());
            if (quality < requiredQuality) {
                // Two-line row: name on line 1, the quality requirement below it.
                graphics.drawString(this.font, name, x + 44, y + 6, 0xFF808080);
                String req = Component.translatable(
                        "screen.castleflag.generation.requires_quality", requiredQuality).getString();
                graphics.drawString(this.font, req, x + 44, y + 18, 0xFF808080);
                continue;
            }
            graphics.drawString(this.font, name, x + 44, y + 6, categoryColor(def.category()));
            if (!state.unlocked().contains(def.itemId())) {
                // The unlock cost goes on the second line so it can never overlap the name.
                String costText = costSummary(def.unlockCost());
                graphics.drawString(this.font, costText, x + 44, y + 18, 0xFFFFAA00);
            }
        }

        if (hoveredIcon != null) {
            graphics.renderTooltip(this.font, hoveredIcon, mouseX, mouseY);
        }

        // Scrollbar for the resource list (only when the list does not fit the viewport).
        int totalRows = generationTotalRows();
        if (totalRows > visibleRows) {
            int viewportTop = contentY;
            int viewportBottom = py + panelH() - 28;
            int viewportHeight = viewportBottom - viewportTop;
            int trackX = px + pw - 6;
            graphics.fill(trackX, viewportTop, trackX + 3, viewportBottom, 0xFF2A2A2A);
            int thumbHeight = Math.max(8, viewportHeight * visibleRows / totalRows);
            int maxScroll = Math.max(1, totalRows - visibleRows);
            int thumbY = viewportTop + (viewportHeight - thumbHeight) * this.generationScrollRow / maxScroll;
            graphics.fill(trackX, thumbY, trackX + 3, thumbY + thumbHeight, 0xFF888888);
        }
    }

    private void renderStoragePage(GuiGraphics graphics, int mouseX, int mouseY) {
        int used = 0;
        for (ItemStack stack : state.storage()) {
            if (!stack.isEmpty()) {
                used++;
            }
        }
        graphics.drawString(this.font, Component.translatable("screen.castleflag.generation.storage_info",
                used, state.storage().size()).getString(), panelX() + 8, panelY() + 38, 0xFFFFFF);

        int gridX = storageGridX();
        int gridY = storageGridY();
        for (int i = 0; i < state.storage().size(); i++) {
            int x = gridX + (i % SLOT_COLS) * SLOT_SIZE;
            int y = gridY + (i / SLOT_COLS) * SLOT_SIZE;
            graphics.fill(x, y, x + SLOT_SIZE, y + SLOT_SIZE, 0xFF3A3A3A);
            graphics.fill(x + 1, y + 1, x + SLOT_SIZE - 1, y + SLOT_SIZE - 1, 0xFF141414);
            ItemStack stack = state.storage().get(i);
            if (!stack.isEmpty()) {
                graphics.renderItem(stack, x + 2, y + 2);
                graphics.renderItemDecorations(this.font, stack, x + 2, y + 2);
            }
        }

        int hovered = storageSlotAt(mouseX, mouseY);
        if (hovered >= 0 && !state.storage().get(hovered).isEmpty()) {
            graphics.renderTooltip(this.font, state.storage().get(hovered), mouseX, mouseY);
        }
    }

    private void renderUpgradesPage(GuiGraphics graphics) {
        int px = panelX();
        int py = panelY();
        int contentY = py + 40;
        GenerationCatalog.Upgrade[] upgrades = GenerationCatalog.Upgrade.values();
        for (int i = 0; i < upgrades.length; i++) {
            GenerationCatalog.Upgrade upgrade = upgrades[i];
            int y = contentY + i * 46;
            int level = state.levelOf(upgrade);
            int max = upgrade.maxLevel();

            String nameKey = switch (upgrade) {
                case SPEED -> "screen.castleflag.generation.upgrade_speed";
                case QUANTITY -> "screen.castleflag.generation.upgrade_quantity";
                case CAPACITY -> "screen.castleflag.generation.upgrade_capacity";
                case QUALITY -> "screen.castleflag.generation.upgrade_quality";
            };
            String title = Component.translatable(nameKey).getString() + " "
                    + Component.translatable("screen.castleflag.generation.level_label", level, max).getString();
            graphics.drawString(this.font, title, px + 8, y, 0xFFFFFF);

            String effect = switch (upgrade) {
                case SPEED -> Component.translatable(
                        "screen.castleflag.generation.upgrade_speed_effect").getString();
                case QUANTITY -> Component.translatable(
                        "screen.castleflag.generation.upgrade_quantity_effect").getString();
                case CAPACITY -> Component.translatable(
                        "screen.castleflag.generation.upgrade_capacity_effect",
                        state.storageSlotsPerLevel()).getString();
                case QUALITY -> level == 0
                        ? Component.translatable(
                                "screen.castleflag.generation.upgrade_quality_effect_advanced").getString()
                        : level == 1
                        ? Component.translatable(
                                "screen.castleflag.generation.upgrade_quality_effect_rare").getString()
                        : "";
            };
            if (!effect.isEmpty()) {
                graphics.drawString(this.font, effect, px + 8, y + 12, 0xFFAAAAAA);
            }

            if (level >= max) {
                graphics.drawString(this.font, Component.translatable(
                        "screen.castleflag.generation.max_level"), px + 8, y + 24, 0xFFFFAA00);
            } else {
                List<GenerationCatalog.ItemCost> cost = state.costOf(upgrade);
                String costText = Component.translatable(
                        "screen.castleflag.generation.cost_label", costSummary(cost)).getString();
                int color = canAfford(cost) ? 0xFFFFFF : 0xFFFF5555;
                graphics.drawString(this.font, costText, px + 8, y + 24, color);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int categoryColor(GenerationCatalog.Category category) {
        return switch (category) {
            case COMMON -> 0xFFFFFF;
            case ADVANCED -> 0xFF55FFFF;
            case RARE -> 0xFFFF55FF;
        };
    }

    private static String formatMultiplier(double multiplier) {
        return multiplier == Math.floor(multiplier)
                ? Long.toString((long) multiplier)
                : Double.toString(multiplier);
    }

    private String nameOf(String itemId) {
        String name = itemNames.get(itemId);
        if (name == null) {
            name = displayNameOf(itemId);
            itemNames.put(itemId, name);
        }
        return name;
    }

    private String costSummary(List<GenerationCatalog.ItemCost> costs) {
        StringBuilder builder = new StringBuilder();
        for (GenerationCatalog.ItemCost cost : costs) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(cost.count()).append("x ").append(nameOf(cost.itemId()));
        }
        return builder.toString();
    }

    private static String displayNameOf(String itemId) {
        // resolveItem never returns the registry default (AIR), so "Air" can never show here.
        @Nullable Item item = TeamService.resolveItem(itemId);
        if (item == null) {
            ResourceLocation id = ResourceLocation.tryParse(itemId);
            return id == null ? itemId : readablePath(id.getPath());
        }
        return Component.translatable(item.getDescriptionId()).getString();
    }

    /** "oak_log" -> "Oak Log" (fallback display name when the registry has no such item). */
    private static String readablePath(String path) {
        StringBuilder builder = new StringBuilder();
        for (String word : path.split("_")) {
            if (builder.length() > 0) {
                builder.append(' ');
            }
            if (!word.isEmpty()) {
                builder.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return builder.toString();
    }
}
