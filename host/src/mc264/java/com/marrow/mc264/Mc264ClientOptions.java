package com.marrow.mc264;

import com.marrow.hostcore.HostQueryCodec;
import com.marrow.hostcore.PlayerOpsCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.PlayerModelPart;

/**
 * Client-only handler for {@link HostQueryCodec#OP_CLIENT_OPTION} (op 47). Reads and sets an
 * explicit allowlist of player-facing vanilla options by their {@code options.txt} key with zero
 * reflection and zero direct {@link Options} field access.
 *
 * <p>Security, privacy, online/presence, telemetry, fingerprinting, resource-pack, keybind, and
 * graphics-backend options are excluded completely (neither readable nor writable). Changes apply
 * immediately in memory without calling {@code Options.save()} (matching
 * {@code Ui.client_option_int_set}; {@code InputWrite.keybind_save} persists {@code options.txt}).
 */
final class Mc264ClientOptions {
    /** Kinds and wire sizes matching {@code packages/sdk/client_option.blood}. */
    static final int KIND_TOGGLE = 0;
    static final int KIND_CHOICE = 1;
    static final int KIND_SLIDER = 2;
    static final int REQ_HDR_BYTES = 16;
    static final int HDR_BYTES = 20;
    static final int NAME_MAX_BYTES = 64;
    static final int TEXT_MAX_BYTES = 1004;

    private static final String SOUND_PREFIX = "soundCategory_";
    private static final String MODEL_PART_PREFIX = "modelPart_";

    /**
     * Allowlisted read-only options (mirrors {@code client_option_is_read_only} in
     * {@code packages/sdk/client_option.blood}).
     *
     * <ul>
     *   <li>{@code hideLightningFlashes}: photosensitivity protection (matches {@code client_option_int_set}).</li>
     *   <li>{@code chatVisibility}: player's chat-visibility safety setting (already sent in {@code ClientInformation}).</li>
     *   <li>{@code reducedDebugInfo}: debug-info restriction.</li>
     *   <li>{@code narratorHotkey}: protects the {@code Ctrl+B}/{@code Cmd+B} accessibility toggle.</li>
     *   <li>{@code highContrast}: its vanilla listener mutates {@code resourcePacks}, calls {@code save()}, and reloads packs.</li>
     * </ul>
     */
    static final Set<String> READ_ONLY_OPTIONS = Set.of(
        "hideLightningFlashes",
        "chatVisibility",
        "reducedDebugInfo",
        "narratorHotkey",
        "highContrast"
    );

    /**
     * Writable options whose writes are refused when running headless ({@code -Dmarrow.headless=true}
     * or {@code HostCoreRuntime.isHeadless()}) to prevent focus stealing, OS TTS, or audio output.
     */
    static final Set<String> HEADLESS_READ_ONLY_OPTIONS = Set.of(
        "fullscreen",
        "exclusiveFullscreen",
        "macFullscreenMenuVisibility",
        "narrator",
        "directionalAudio",
        "soundCategory_master"
    );

    /**
     * Explicit writable allowlist (mirrors {@code client_option_is_writable} in
     * {@code packages/sdk/client_option.blood}).
     */
    static final Set<String> WRITABLE_OPTIONS = Set.of(
        // Controls and gameplay.
        "autoJump",
        "rotateWithMinecart",
        "autoSuggestions",
        "discrete_mouse_scroll",
        "invertXMouse",
        "invertYMouse",
        "toggleCrouch",
        "toggleSprint",
        "toggleAttack",
        "toggleUse",
        "sprintWindow",
        "mouseSensitivity",
        "mouseWheelSensitivity",
        "ctrlClickEmulatesRightClick",
        "mainHand",
        "attackIndicator",
        // Accessibility, HUD, and chat display.
        "showSubtitles",
        "bobView",
        "darkMojangStudiosBackground",
        "hideSplashTexts",
        "damageTiltStrength",
        "highContrastBlockOutline",
        "chatColors",
        "chatOpacity",
        "chatLineSpacing",
        "textBackgroundOpacity",
        "backgroundForChatOnly",
        "chatHeightFocused",
        "chatDelay",
        "chatHeightUnfocused",
        "chatScale",
        "chatWidth",
        "notificationDisplayTime",
        "showAutosaveIndicator",
        "panoramaScrollSpeed",
        "menuBackgroundBlurriness",
        "fovEffectScale",
        "darknessEffectScale",
        "glintSpeed",
        "glintStrength",
        "screenEffectScale",
        "forceUnicodeFont",
        "japaneseGlyphVariants",
        "narrator",
        // Video and graphics.
        "ao",
        "biomeBlendRadius",
        "chunkSectionFadeInTime",
        "cutoutLeaves",
        "enableVsync",
        "entityDistanceScaling",
        "entityShadows",
        "fov",
        "graphicsPreset",
        "prioritizeChunkUpdates",
        "fullscreen",
        "exclusiveFullscreen",
        "macFullscreenMenuVisibility",
        "gamma",
        "guiScale",
        "maxAnisotropyBit",
        "textureFiltering",
        "maxFps",
        "improvedFog",
        "improvedTransparency",
        "inactivityFpsLimit",
        "mipmapLevels",
        "particles",
        "renderClouds",
        "cloudRange",
        "renderDistance",
        "simulationDistance",
        "vignette",
        "weatherRadius",
        // Audio and sound categories.
        "directionalAudio",
        "musicToast",
        "musicFrequency",
        "soundCategory_master",
        "soundCategory_music",
        "soundCategory_record",
        "soundCategory_weather",
        "soundCategory_block",
        "soundCategory_hostile",
        "soundCategory_neutral",
        "soundCategory_player",
        "soundCategory_ambient",
        "soundCategory_voice",
        "soundCategory_ui",
        // Player skin model parts.
        "modelPart_cape",
        "modelPart_jacket",
        "modelPart_left_sleeve",
        "modelPart_right_sleeve",
        "modelPart_left_pants_leg",
        "modelPart_right_pants_leg",
        "modelPart_hat"
    );

    private Mc264ClientOptions() {}

    static long handle(Minecraft mc, boolean headless, byte[] in, byte[] out) {
        if (mc == null || !mc.isSameThread() || mc.options == null
            || !isRequest(in) || out == null || out.length < HDR_BYTES) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        String name = new String(in, REQ_HDR_BYTES, in.length - REQ_HDR_BYTES, StandardCharsets.US_ASCII);
        if (!isAllowed(name)) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        boolean set = in[0] == 1;
        if (set && !isSettable(name, headless)) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        double position = Double.longBitsToDouble(Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 8))
            | ((long) Mc264ServerMenu.le32(in, 12) << 32));
        if (set && !Double.isFinite(position)) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        if (position == 0.0) {
            position = 0.0;
        }

        if (name.startsWith(MODEL_PART_PREFIX)) {
            PlayerModelPart part = modelPart(name);
            if (part == null) {
                return HostQueryCodec.ERR_NOT_FOUND;
            }
            if (set) {
                if (!mc.isRunning() || !accepts(KIND_TOGGLE, 2, position)) {
                    return HostQueryCodec.ERR_NOT_FOUND;
                }
                boolean next = position == 1.0;
                if (mc.options.isModelPartEnabled(part) != next) {
                    mc.options.setModelPart(part, next);
                    broadcastIfConnected(mc);
                }
            }
            boolean on = mc.options.isModelPartEnabled(part);
            return reply(out, KIND_TOGGLE, 2, on ? 1.0 : 0.0,
                CommonComponents.optionStatus(part.getName(), on).getString());
        }

        if (!canRead(mc, name)) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        OptionInstance<?> option = byName(mc.options, name);
        if (option == null) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        if (set && (!canApplyCallback(mc, name) || !set(mc, option, name, position))) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        return read(mc.options, option, out);
    }

    /**
     * Validates a request of {@code has_set: u8 (0|1), zero: [u8; 7], set: f64 (0 when !has_set),
     * name: ASCII [A-Za-z0-9_]{1,64}}.
     */
    static boolean isRequest(byte[] in) {
        if (in == null || in.length <= REQ_HDR_BYTES || in.length > REQ_HDR_BYTES + NAME_MAX_BYTES) {
            return false;
        }
        int flag = in[0] & 0xFF;
        if (flag > 1) {
            return false;
        }
        int zeroEnd = flag == 1 ? 8 : REQ_HDR_BYTES;
        for (int i = 1; i < zeroEnd; i++) {
            if (in[i] != 0) {
                return false;
            }
        }
        for (int i = REQ_HDR_BYTES; i < in.length; i++) {
            int c = in[i] & 0xFF;
            boolean ok = (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static boolean isAllowed(String name) {
        return name != null && (WRITABLE_OPTIONS.contains(name) || READ_ONLY_OPTIONS.contains(name));
    }

    static boolean isSettable(String name, boolean headless) {
        if (name == null || !WRITABLE_OPTIONS.contains(name)) {
            return false;
        }
        return !(headless && HEADLESS_READ_ONLY_OPTIONS.contains(name));
    }

    static boolean accepts(int kind, int count, double position) {
        if (!Double.isFinite(position) || !(position >= 0.0)) {
            return false;
        }
        return switch (kind) {
            case KIND_SLIDER -> position <= 1.0;
            case KIND_TOGGLE -> count == 2 && (position == 0.0 || position == 1.0);
            case KIND_CHOICE -> count > 0 && position < count && position == Math.rint(position);
            default -> false;
        };
    }

    private static boolean canRead(Minecraft mc, String name) {
        // guiScale uses ClampingLazyMaxIntRange whose maxSupplier returns 2_147_483_646 when
        // !mc.isRunning() (building a CycleButton list would OOM) and dereferences getWindow() when running.
        if ("guiScale".equals(name)) {
            return mc.isRunning() && mc.getWindow() != null;
        }
        // narrator's caption callback calls mc.getNarrator().isActive().
        if ("narrator".equals(name)) {
            return mc.getNarrator() != null;
        }
        return true;
    }

    private static boolean canApplyCallback(Minecraft mc, String name) {
        if (!mc.isRunning()) {
            return false;
        }
        if (name.startsWith(SOUND_PREFIX)) {
            return mc.getSoundManager() != null && mc.getMusicManager() != null;
        }
        return switch (name) {
            case "guiScale", "forceUnicodeFont", "japaneseGlyphVariants" ->
                mc.getWindow() != null && mc.gui != null && mc.mouseHandler != null;
            case "fullscreen", "exclusiveFullscreen" -> mc.getWindow() != null;
            case "chatOpacity", "textBackgroundOpacity", "chatScale", "chatWidth",
                 "chatHeightUnfocused", "chatHeightFocused" ->
                mc.gui != null && mc.gui.hud != null && mc.gui.hud.getChat() != null;
            case "chatDelay" -> mc.gui != null && mc.gui.chatListener() != null;
            case "musicToast" -> mc.gui != null && mc.gui.toastManager() != null;
            case "musicFrequency" -> mc.getMusicManager() != null;
            case "directionalAudio" -> mc.getSoundManager() != null;
            case "narrator" -> mc.getNarrator() != null;
            case "maxFps" -> mc.getFramerateLimitTracker() != null;
            case "graphicsPreset" -> mc.gui != null;
            default -> true;
        };
    }

    private static void broadcastIfConnected(Minecraft mc) {
        if (mc.player != null && mc.player.connection != null) {
            mc.options.broadcastOptions();
        }
    }

    static <T> long read(Options options, OptionInstance<T> option, byte[] out) {
        // The vanilla widget is the only public source of the control type and translated caption.
        AbstractWidget widget = option.createButton(options);
        String text = widget.getMessage().getString();
        T value = option.get();
        if (widget instanceof AbstractSliderButton
            && option.values() instanceof OptionInstance.SliderableValueSet<T> slider) {
            double pos = slider.toSliderValue(value);
            if (!Double.isFinite(pos)) {
                return HostQueryCodec.ERR_NOT_FOUND;
            }
            return reply(out, KIND_SLIDER, 0, Math.clamp(pos, 0.0, 1.0), text);
        }
        if (value instanceof Boolean on) {
            return reply(out, KIND_TOGGLE, 2, on ? 1.0 : 0.0, text);
        }
        List<T> choices = choices(option);
        int idx = choices.indexOf(value);
        if (choices.isEmpty() || idx < 0) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        return reply(out, KIND_CHOICE, choices.size(), idx, text);
    }

    private static <T> List<T> choices(OptionInstance<T> option) {
        return option.values() instanceof OptionInstance.CycleableValueSet<T> cycle
            ? cycle.valueListSupplier().getSelectedList()
            : List.of();
    }

    @SuppressWarnings("unchecked")
    private static <T> boolean set(Minecraft mc, OptionInstance<T> option, String name, double position) {
        T old = option.get();
        T candidate;
        if (option.createButton(mc.options) instanceof AbstractSliderButton
            && option.values() instanceof OptionInstance.SliderableValueSet<T> slider) {
            if (!accepts(KIND_SLIDER, 0, position)) {
                return false;
            }
            candidate = slider.fromSliderValue(position);
        } else if (old instanceof Boolean) {
            if (!accepts(KIND_TOGGLE, 2, position)) {
                return false;
            }
            candidate = (T) Boolean.valueOf(position == 1.0);
        } else {
            List<T> choices = choices(option);
            if (!accepts(KIND_CHOICE, choices.size(), position)) {
                return false;
            }
            candidate = choices.get((int) position);
        }
        // Validate explicitly so illegal values fail closed instead of OptionInstance.set resetting to initialValue.
        Optional<T> validated = option.values().validateValue(candidate);
        if (validated.isEmpty()) {
            return false;
        }
        T value = validated.get();
        if (Objects.equals(value, old)) {
            return true;
        }
        Options o = mc.options;
        int oldMip = o.mipmapLevels().get();
        int oldAniso = o.maxAnisotropyBit().get();
        Object oldFilter = o.textureFiltering().get();
        int oldRd = o.renderDistance().get();
        Object oldParticles = o.particles().get();

        option.set(value);

        // Matches VideoSettingsScreen.removed() (also covers graphicsPreset changes).
        if (o.mipmapLevels().get() != oldMip
            || o.maxAnisotropyBit().get() != oldAniso
            || !Objects.equals(o.textureFiltering().get(), oldFilter)) {
            mc.updateMaxMipLevel(o.mipmapLevels().get());
            mc.delayTextureReload();
        }
        if ("chatColors".equals(name) || "mainHand".equals(name)
            || o.renderDistance().get() != oldRd
            || !Objects.equals(o.particles().get(), oldParticles)) {
            broadcastIfConnected(mc);
        }
        return true;
    }

    static long reply(byte[] out, int kind, int count, double position, String text) {
        byte[] body = (text != null ? text : "").getBytes(StandardCharsets.UTF_8);
        int maxCopy = Math.min(out.length - HDR_BYTES, TEXT_MAX_BYTES);
        int n = Mc264ClientText.utf8FloorBoundary(body, maxCopy);
        double norm = position == 0.0 ? 0.0 : position;
        long bits = Double.doubleToLongBits(norm);
        PlayerOpsCodec.putLe32(out, 0, kind);
        PlayerOpsCodec.putLe32(out, 4, count);
        PlayerOpsCodec.putLe32(out, 8, (int) bits);
        PlayerOpsCodec.putLe32(out, 12, (int) (bits >>> 32));
        PlayerOpsCodec.putLe32(out, 16, body.length);
        if (n > 0) {
            System.arraycopy(body, 0, out, HDR_BYTES, n);
        }
        return (long) HDR_BYTES + n;
    }

    static PlayerModelPart modelPart(String name) {
        if (name == null || !name.startsWith(MODEL_PART_PREFIX)) {
            return null;
        }
        for (PlayerModelPart part : PlayerModelPart.values()) {
            if (name.equals(MODEL_PART_PREFIX + part.getId())) {
                return part;
            }
        }
        return null;
    }

    static SoundSource soundSource(String name) {
        if (name == null || !name.startsWith(SOUND_PREFIX)) {
            return null;
        }
        for (SoundSource source : SoundSource.values()) {
            if (name.equals(SOUND_PREFIX + source.getName())) {
                return source;
            }
        }
        return null;
    }

    /** Direct, zero-reflection lookup for allowlisted {@link OptionInstance} keys only. */
    private static OptionInstance<?> byName(Options o, String name) {
        if (name.startsWith(SOUND_PREFIX)) {
            SoundSource source = soundSource(name);
            return source != null ? o.getSoundSourceOptionInstance(source) : null;
        }
        return switch (name) {
            // Controls and gameplay.
            case "autoJump" -> o.autoJump();
            case "rotateWithMinecart" -> o.rotateWithMinecart();
            case "autoSuggestions" -> o.autoSuggestions();
            case "discrete_mouse_scroll" -> o.discreteMouseScroll();
            case "invertXMouse" -> o.invertMouseX();
            case "invertYMouse" -> o.invertMouseY();
            case "toggleCrouch" -> o.toggleCrouch();
            case "toggleSprint" -> o.toggleSprint();
            case "toggleAttack" -> o.toggleAttack();
            case "toggleUse" -> o.toggleUse();
            case "sprintWindow" -> o.sprintWindow();
            case "mouseSensitivity" -> o.sensitivity();
            case "mouseWheelSensitivity" -> o.mouseWheelSensitivity();
            case "ctrlClickEmulatesRightClick" -> o.ctrlClickEmulatesRightClick();
            case "mainHand" -> o.mainHand();
            case "attackIndicator" -> o.attackIndicator();
            // Accessibility, HUD, and chat display (including read-only keys).
            case "showSubtitles" -> o.showSubtitles();
            case "bobView" -> o.bobView();
            case "darkMojangStudiosBackground" -> o.darkMojangStudiosBackground();
            case "hideLightningFlashes" -> o.hideLightningFlash();
            case "hideSplashTexts" -> o.hideSplashTexts();
            case "damageTiltStrength" -> o.damageTiltStrength();
            case "highContrast" -> o.highContrast();
            case "highContrastBlockOutline" -> o.highContrastBlockOutline();
            case "narratorHotkey" -> o.narratorHotkey();
            case "chatVisibility" -> o.chatVisibility();
            case "chatColors" -> o.chatColors();
            case "chatOpacity" -> o.chatOpacity();
            case "chatLineSpacing" -> o.chatLineSpacing();
            case "textBackgroundOpacity" -> o.textBackgroundOpacity();
            case "backgroundForChatOnly" -> o.backgroundForChatOnly();
            case "chatHeightFocused" -> o.chatHeightFocused();
            case "chatDelay" -> o.chatDelay();
            case "chatHeightUnfocused" -> o.chatHeightUnfocused();
            case "chatScale" -> o.chatScale();
            case "chatWidth" -> o.chatWidth();
            case "notificationDisplayTime" -> o.notificationDisplayTime();
            case "showAutosaveIndicator" -> o.showAutosaveIndicator();
            case "panoramaScrollSpeed" -> o.panoramaSpeed();
            case "menuBackgroundBlurriness" -> o.menuBackgroundBlurriness();
            case "fovEffectScale" -> o.fovEffectScale();
            case "darknessEffectScale" -> o.darknessEffectScale();
            case "glintSpeed" -> o.glintSpeed();
            case "glintStrength" -> o.glintStrength();
            case "screenEffectScale" -> o.screenEffectScale();
            case "forceUnicodeFont" -> o.forceUnicodeFont();
            case "japaneseGlyphVariants" -> o.japaneseGlyphVariants();
            case "narrator" -> o.narrator();
            case "reducedDebugInfo" -> o.reducedDebugInfo();
            // Video and graphics.
            case "ao" -> o.ambientOcclusion();
            case "biomeBlendRadius" -> o.biomeBlendRadius();
            case "chunkSectionFadeInTime" -> o.chunkSectionFadeInTime();
            case "cutoutLeaves" -> o.cutoutLeaves();
            case "enableVsync" -> o.enableVsync();
            case "entityDistanceScaling" -> o.entityDistanceScaling();
            case "entityShadows" -> o.entityShadows();
            case "fov" -> o.fov();
            case "graphicsPreset" -> o.graphicsPreset();
            case "prioritizeChunkUpdates" -> o.prioritizeChunkUpdates();
            case "fullscreen" -> o.fullscreen();
            case "exclusiveFullscreen" -> o.exclusiveFullscreen();
            case "macFullscreenMenuVisibility" -> o.macFullscreenMenuVisibility();
            case "gamma" -> o.gamma();
            case "guiScale" -> o.guiScale();
            case "maxAnisotropyBit" -> o.maxAnisotropyBit();
            case "textureFiltering" -> o.textureFiltering();
            case "maxFps" -> o.framerateLimit();
            case "improvedFog" -> o.improvedFog();
            case "improvedTransparency" -> o.improvedTransparency();
            case "inactivityFpsLimit" -> o.inactivityFpsLimit();
            case "mipmapLevels" -> o.mipmapLevels();
            case "particles" -> o.particles();
            case "renderClouds" -> o.cloudStatus();
            case "cloudRange" -> o.cloudRange();
            case "renderDistance" -> o.renderDistance();
            case "simulationDistance" -> o.simulationDistance();
            case "vignette" -> o.vignette();
            case "weatherRadius" -> o.weatherRadius();
            // Audio.
            case "directionalAudio" -> o.directionalAudio();
            case "musicToast" -> o.musicToast();
            case "musicFrequency" -> o.musicFrequency();
            default -> null;
        };
    }
}
