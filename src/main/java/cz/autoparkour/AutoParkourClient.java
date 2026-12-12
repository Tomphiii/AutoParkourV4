package cz.autoparkour;

import com.mojang.blaze3d.platform.InputConstants;
import cz.autoparkour.config.ParkourConfig;
import cz.autoparkour.hud.ParkourHud;
import cz.autoparkour.parkour.ParkourController;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public class AutoParkourClient implements ClientModInitializer {

    public static final String MOD_ID = "autoparkour";

    private static ParkourConfig config;
    private static ParkourController controller;
    private static ParkourHud hud;

    private static KeyMapping toggleKey;
    private static KeyMapping cycleModeKey;
    private static KeyMapping toggleBrakeKey;
    private static KeyMapping toggleHudKey;

    @Override
    public void onInitializeClient() {
        config = ParkourConfig.load();
        controller = new ParkourController(config);
        hud = new ParkourHud(config, controller);

        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "main")
        );

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autoparkour.toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_P,
                category
        ));

        cycleModeKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autoparkour.cycle_mode",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_O,
                category
        ));

        toggleBrakeKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autoparkour.toggle_brake",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_I,
                category
        ));

        toggleHudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autoparkour.toggle_hud",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_K,
                category
        ));

        ClientTickEvents.START_CLIENT_TICK.register(mc -> controller.onStartClientTick(mc));
        ClientTickEvents.END_CLIENT_TICK.register(this::handleKeybinds);
        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(MOD_ID, "hud"),
                hud::render
        );
    }

    private void handleKeybinds(Minecraft mc) {
        while (toggleKey.consumeClick()) {
            config.enabled = !config.enabled;
            controller.onToggle(mc, config.enabled);
            config.save();
            notifyActionBar(mc, config.enabled
                    ? "§aAutoParkour AI v4: ZAPNUTO §7(" + config.mode.displayName() + ")"
                    : "§cAutoParkour AI v4: VYPNUTO");
        }

        while (cycleModeKey.consumeClick()) {
            config.mode = config.mode.next();
            controller.releaseAllModKeys(mc);
            config.save();
            notifyActionBar(mc, "§bAutoParkour režim: §f" + config.mode.displayName());
        }

        while (toggleBrakeKey.consumeClick()) {
            config.airBrake = !config.airBrake;
            config.save();
            notifyActionBar(mc, config.airBrake
                    ? "§dLanding Air-Brake: §aZAPNUTO"
                    : "§dLanding Air-Brake: §cVYPNUTO");
        }

        while (toggleHudKey.consumeClick()) {
            config.hudEnabled = !config.hudEnabled;
            config.save();
            notifyActionBar(mc, config.hudEnabled
                    ? "§eAutoParkour HUD: §aZOBRAZENO"
                    : "§eAutoParkour HUD: §cSKRYTO");
        }
    }

    private void notifyActionBar(Minecraft mc, String message) {
        if (mc.player != null) {
            mc.player.sendOverlayMessage(Component.literal(message));
        }
    }
}
