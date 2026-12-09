package com.onlyblur;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class OnlyBlurClient implements ClientModInitializer {
    private static boolean openSettingsPending = false;

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "onlyblur-timer");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean active = false;
    private static boolean waitRelease = false;
    private static boolean triggerPrev = false, triggerHeld = false, triggerPending = false, menuPrev = false;
    private static final java.util.Map<String, InputUtil.Key> KEY_CACHE = new java.util.HashMap<>();
    private static long blockUntil = 0;
    private static KeyBinding[] keys;
    private static boolean[] saved;

    @Override
    @SuppressWarnings("deprecation")
    public void onInitializeClient() {
        SwapConfig.load();
        // .onlyblur — меню настроек, .onlyblur 80 — сразу поставить задержку свапа
        ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
            String m = message.trim();
            if (m.equalsIgnoreCase(".onlyblur")) {
                openSettingsPending = true;
                return false;
            }
            if (m.toLowerCase().startsWith(".onlyblur ")) {
                try {
                    SwapConfig.delayMs = SwapConfig.clamp(Integer.parseInt(m.substring(10).trim()));
                    SwapConfig.save();
                    MinecraftClient c = MinecraftClient.getInstance();
                    if (c.player != null)
                        c.player.sendMessage(Text.literal("[OnlyBlur] Задержка: " + SwapConfig.delayMs + " мс"), false);
                } catch (NumberFormatException e) {
                    openSettingsPending = true;
                }
                return false;
            }
            return true;
        });

        HudRenderCallback.EVENT.register((g, t) -> {
            poll(MinecraftClient.getInstance());
            ArmorHud.render(g, t);
        });

        // возвращаем зажатые клавиши в начале тика, чтобы бег не сбрасывался
        ClientTickEvents.START_CLIENT_TICK.register(c -> {
            if (active && keys != null) applySaved();
        });

        ClientTickEvents.END_CLIENT_TICK.register(c -> {
            poll(c);
            if (openSettingsPending && c.currentScreen == null) {
                openSettingsPending = false;
                c.setScreen(new SwapSettingsScreen());
                return;
            }
            if (active && (c.player == null || !(c.currentScreen instanceof InventoryScreen))) {
                abort(c);
            }
            boolean fired = triggerPending;
            triggerPending = false;
            if (active) return;
            if (waitRelease) {
                if (!triggerHeld && System.currentTimeMillis() >= blockUntil) waitRelease = false;
                return;
            }
            if (fired && System.currentTimeMillis() >= blockUntil) start(c);
        });
    }

    private static void start(MinecraftClient c) {
        if (c.player == null || c.currentScreen != null) return;
        keys = c.options.allKeys;
        saved = new boolean[keys.length];
        for (int i = 0; i < keys.length; i++) saved[i] = keys[i].isPressed();

        active = true;
        c.setScreen(new InventoryScreen(c.player)); // E
        applySaved();
        long d = SwapConfig.delayMs;
        TIMER.schedule(() -> c.execute(() -> swap(c)), d, TimeUnit.MILLISECONDS);
    }

    private static void swap(MinecraftClient c) {
        if (!active) return;
        if (c.player == null || !(c.currentScreen instanceof HandledScreen<?> hs)) { abort(c); return; }
        if (c.interactionManager != null) {
            // F: обмен фиксированного слота с левой рукой, курсор не важен
            c.interactionManager.clickSlot(hs.getScreenHandler().syncId, SwapConfig.swapSlot, 40, SlotActionType.SWAP, c.player);
        }
        applySaved();
        long d = SwapConfig.delayMs;
        TIMER.schedule(() -> c.execute(() -> close(c)), d, TimeUnit.MILLISECONDS);
    }

    private static void close(MinecraftClient c) {
        if (!active) return;
        if (c.player != null && c.currentScreen instanceof InventoryScreen) {
            c.player.closeHandledScreen(); // E
        }
        applySaved();
        finish();
    }

    private static void abort(MinecraftClient c) {
        if (c.player != null && c.currentScreen instanceof InventoryScreen) c.player.closeHandledScreen();
        applySaved();
        finish();
    }

    private static void finish() {
        active = false;
        keys = null;
        waitRelease = SwapConfig.requireRelease;
        blockUntil = System.currentTimeMillis() + SwapConfig.retriggerPauseMs;
    }

    private static InputUtil.Key parseKey(String n) {
        if (n == null || n.isEmpty()) return null;
        if (KEY_CACHE.containsKey(n)) return KEY_CACHE.get(n);
        InputUtil.Key k = null;
        try {
            k = InputUtil.fromTranslationKey(n);
        } catch (IllegalArgumentException ignored) { }
        KEY_CACHE.put(n, k);
        return k;
    }

    private static boolean isDown(long handle, InputUtil.Key k) {
        if (k.getCategory() == InputUtil.Type.MOUSE)
            return GLFW.glfwGetMouseButton(handle, k.getCode()) == GLFW.GLFW_PRESS;
        if (k.getCategory() == InputUtil.Type.KEYSYM)
            return InputUtil.isKeyPressed(handle, k.getCode());
        return false;
    }

    // опрос клавиш напрямую (в «Управлении» у мода нет пунктов): кнопка меню (если включена) и кнопка свапа
    private static void poll(MinecraftClient c) {
        if (c == null || c.getWindow() == null) return;
        long h = c.getWindow().getHandle();

        InputUtil.Key mk = SwapConfig.menuKeyEnabled ? parseKey(SwapConfig.menuKey) : null;
        boolean mdown = mk != null && isDown(h, mk);
        if (mdown && !menuPrev && c.currentScreen == null) openSettingsPending = true;
        menuPrev = mdown;

        InputUtil.Key k = parseKey(SwapConfig.swapKey);
        boolean down = k != null && isDown(h, k);
        if (down && !triggerPrev && c.currentScreen == null) triggerPending = true;
        triggerPrev = down;
        triggerHeld = down;
    }

    private static void applySaved() {
        if (!SwapConfig.keepSprint || keys == null || saved == null) return;
        for (int i = 0; i < keys.length; i++) keys[i].setPressed(saved[i]);
    }
}
