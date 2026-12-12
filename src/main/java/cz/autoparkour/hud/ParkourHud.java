package cz.autoparkour.hud;

import cz.autoparkour.config.ParkourConfig;
import cz.autoparkour.parkour.LandingScanner;
import cz.autoparkour.parkour.ParkourController;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.util.Mth;

/**
 * Telemetrický HUD panel vpravo nahoře (AutoParkour AI v4).
 * Současně pohání 240Hz nativní vyhlazování kamery přes Entity#turn().
 */
public final class ParkourHud {

    private final ParkourConfig config;
    private final ParkourController controller;

    public ParkourHud(ParkourConfig config, ParkourController controller) {
        this.config = config;
        this.controller = controller;
    }

    public void render(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();

        // 240Hz plynulý pohon kamery běží každý snímek (i při skrytém HUDu)
        controller.onRenderFrame(mc);

        if (!config.hudEnabled || mc.player == null || mc.gui.hud.isHidden()) {
            return;
        }

        Font font = mc.font;
        ParkourController.State state = controller.getState();
        LandingScanner.JumpTarget target = controller.getActiveTarget();
        LandingScanner.LookaheadPreview next = controller.getLookahead();

        int width = 212;
        int height = 104;
        int x = graphics.guiWidth() - width - config.hudMarginRight;
        int y = config.hudMarginTop;

        int accent = config.enabled ? state.color() : 0xFF525B6C;

        // Tmavé skleněné pozadí + rámeček + horní stavová linka
        graphics.fill(x, y, x + width, y + height, 0xD20B0F17);
        graphics.outline(x, y, width, height, 0x48FFFFFF);
        graphics.fill(x, y, x + width, y + 2, accent);

        // Hlavička
        graphics.text(font, "AutoParkour AI", x + 8, y + 6, 0xFFF1F5F9, true);
        graphics.text(font, "v4", x + 8 + font.width("AutoParkour AI "), y + 6, 0xFF22D3EE, true);

        String badge = config.enabled ? config.mode.displayName() : "OFF";
        int badgeW = font.width(badge) + 8;
        int badgeX = x + width - badgeW - 6;
        int badgeBg = config.enabled ? 0x5522C55E : 0x55EF4444;
        int badgeFg = config.enabled ? 0xFF86EFAC : 0xFFFCA5A5;
        graphics.fill(badgeX, y + 5, badgeX + badgeW, y + 15, badgeBg);
        graphics.text(font, badge, badgeX + 4, y + 6, badgeFg, false);

        graphics.fill(x + 6, y + 18, x + width - 6, y + 19, 0x26FFFFFF);

        // Stav AI + Série / Rekord / Tempo
        graphics.fill(x + 8, y + 24, x + 12, y + 28, accent);
        graphics.text(font, state.label(), x + 16, y + 22, state.color(), true);

        String stats = String.format("#%d  Rek:%d  %.0f/m",
                controller.getJumpStreak(),
                controller.getBestStreak(),
                controller.getJumpsPerMinute());
        graphics.text(font, stats, x + width - font.width(stats) - 7, y + 22, 0xFFCBD5E1, false);

        // Aktivní cíl + Strategie + Rezerva
        if (target != null) {
            String fifoTag = target.newlySpawned() ? " FIFO" : "";
            String jumpInfo = target.shortLabel() + " [" + target.plan().strategy().label() + "]" + fifoTag;
            int jumpColor = target.newlySpawned() ? 0xFF38BDF8 : (target.isHardJump() ? 0xFFFACC15 : 0xFF4ADE80);
            graphics.text(font, jumpInfo, x + 8, y + 34, jumpColor, true);

            double clr = Math.max(0.0, controller.getLastClearance());
            String clrStr = String.format("Rezerva: +%.0f cm", clr * 100.0);
            int clrCol = clr >= 0.20 ? 0xFF4ADE80 : (clr >= 0.06 ? 0xFFFACC15 : 0xFFFB923C);
            graphics.text(font, clrStr, x + 8, y + 45, clrCol, false);
        } else {
            graphics.text(font, "Cíl: čekám na blok...", x + 8, y + 34, 0xFF94A3B8, false);
            String cfgInfo = String.format("Anti-Void záchran: %d", controller.getAntiVoidAborts());
            graphics.text(font, cfgInfo, x + 8, y + 45, 0xFF64748B, false);
        }

        if (next != null) {
            String nextStr = "N+2: " + next.shortLabel();
            graphics.text(font, nextStr, x + width - font.width(nextStr) - 7, y + 45, 0xFF94A3B8, false);
        }

        // Rychlost + CPU čas AI (důkaz 240Hz zero-GC výkonu!)
        double bpt = controller.getLastActualSpeed();
        double mps = bpt * 20.0;
        String spdText = String.format("%.2f m/s (%.3f b/t)", mps, bpt);
        graphics.text(font, spdText, x + 8, y + 57, 0xFFE2E8F0, false);

        String cpuText = String.format("%.2f ms | AV:%d", controller.getLastTickComputeMs(), controller.getAntiVoidAborts());
        graphics.text(font, cpuText, x + width - font.width(cpuText) - 7, y + 57, 0xFF94A3B8, false);

        int barX = x + 8;
        int barY = y + 68;
        int barW = width - 16;
        int barH = 4;
        graphics.fill(barX, barY, barX + barW, barY + barH, 0x881E293B);
        float fillFrac = (float) Mth.clamp(bpt / 0.36, 0.0, 1.0);
        int fillW = Math.round(barW * fillFrac);
        int barColor = bpt >= 0.27 ? 0xFF22D3EE : (bpt >= 0.19 ? 0xFF4ADE80 : 0xFF38BDF8);
        if (fillW > 0) {
            graphics.fill(barX, barY, barX + fillW, barY + barH, barColor);
        }

        graphics.fill(x + 6, y + 77, x + width - 6, y + 78, 0x22FFFFFF);

        // Živá klávesnice AI
        int ky = y + 83;
        int kx = x + 8;
        kx = drawKeyPill(graphics, font, kx, ky, "W", controller.isModUp(), 0xFF22C55E);
        kx = drawKeyPill(graphics, font, kx, ky, "A", controller.isModLeft(), 0xFF22C55E);
        kx = drawKeyPill(graphics, font, kx, ky, "S", controller.isModDown(), 0xFFF43F5E);
        kx = drawKeyPill(graphics, font, kx, ky, "D", controller.isModRight(), 0xFF22C55E);
        kx = drawKeyPill(graphics, font, kx + 4, ky, "SPC", controller.isModJump(), 0xFF38BDF8);
        kx = drawKeyPill(graphics, font, kx, ky, "SHF", controller.isModShift(), 0xFFF59E0B);
        drawKeyPill(graphics, font, kx, ky, "SPR", controller.isModSprint(), 0xFFA855F7);
    }

    private int drawKeyPill(
            GuiGraphicsExtractor graphics,
            Font font,
            int x,
            int y,
            String label,
            boolean active,
            int activeColor
    ) {
        int pw = font.width(label) + 7;
        int ph = 13;
        int bg = active ? (activeColor & 0x00FFFFFF) | 0xCC000000 : 0x99161D2B;
        int border = active ? activeColor : 0x33FFFFFF;
        int fg = active ? 0xFFFFFFFF : 0xFF64748B;
        graphics.fill(x, y, x + pw, y + ph, bg);
        graphics.outline(x, y, pw, ph, border);
        graphics.text(font, label, x + 4, y + 3, fg, false);
        return x + pw + 3;
    }
}
