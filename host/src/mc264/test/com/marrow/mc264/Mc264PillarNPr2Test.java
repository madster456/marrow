package com.marrow.mc264;

import com.marrow.hostcore.ClientMediaCodec;
import com.marrow.hostcore.HostQueryCodec;
import com.marrow.hostcore.HudPhaseCodec;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import com.mojang.realmsclient.RealmsMainScreen;
import com.mojang.realmsclient.gui.screens.RealmsBrokenWorldScreen;
import com.mojang.realmsclient.gui.screens.RealmsConfirmScreen;
import com.mojang.realmsclient.gui.screens.RealmsGenericErrorScreen;
import com.mojang.realmsclient.gui.screens.RealmsParentalConsentScreen;
import com.mojang.realmsclient.gui.screens.RealmsPdpScreen;
import com.mojang.realmsclient.gui.screens.RealmsResetWorldScreen;
import com.mojang.realmsclient.gui.screens.RealmsTermsScreen;
import com.mojang.realmsclient.gui.screens.configuration.RealmsPreferredRegionSelectionScreen;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.AttackIndicatorStatus;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.contextualbar.ContextualBar;
import net.minecraft.client.gui.contextualbar.ExperienceBar;
import net.minecraft.client.gui.contextualbar.LocatorBar;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.BackupConfirmScreen;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DatapackLoadFailureScreen;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.ErrorScreen;
import net.minecraft.client.gui.screens.FileFixerAbortedScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.NoticeWithLinkScreen;
import net.minecraft.client.gui.screens.OutOfMemoryScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.PrivacyConfirmLinkScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.RecoverWorldDataScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.WorldOptionsScreen;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.gui.screens.dialog.WaitingForResponseScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.multiplayer.CodeOfConductScreen;
import net.minecraft.client.gui.screens.multiplayer.RestrictionsScreen;
import net.minecraft.client.gui.screens.multiplayer.SafetyScreen;
import net.minecraft.client.gui.screens.options.OnlineOptionsScreen;
import net.minecraft.client.gui.screens.options.UnsupportedGraphicsWarningScreen;
import net.minecraft.client.gui.screens.reporting.ChatReportScreen;
import net.minecraft.client.gui.screens.reporting.ChatSelectionScreen;
import net.minecraft.client.gui.screens.reporting.DiscardReportWarningScreen;
import net.minecraft.client.gui.screens.reporting.NameReportScreen;
import net.minecraft.client.gui.screens.reporting.ReportPlayerScreen;
import net.minecraft.client.gui.screens.reporting.ReportReasonSelectionScreen;
import net.minecraft.client.gui.screens.reporting.SkinReportScreen;
import net.minecraft.client.gui.screens.telemetry.TelemetryInfoScreen;
import net.minecraft.client.gui.screens.worldselection.ConfirmExperimentalFeaturesScreen;
import net.minecraft.client.gui.screens.worldselection.FileFixerProgressScreen;
import net.minecraft.client.gui.screens.worldselection.OptimizeWorldScreen;

/**
 * Unit tests for Pillar N PR 2 (GAP-EXP-01..03): {@link Mc264FrameReadback} crop/downsample/flip,
 * per-slot queue caps, rate limit, chunked poll + probe + consume + slot isolation + auto-reset,
 * per-slot multiplicative look-sensitivity scaling, {@link HudPhaseCodec} {@code SUPPRESS_*} bits
 * and {@code CMD_GPU_TEX} framing, and {@link HostQueryCodec#TT_CMD_BLIT_GPU_TEX} validation.
 */
public final class Mc264PillarNPr2Test {
    private static int checks;

    private Mc264PillarNPr2Test() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("[Mc264PillarNPr2Test] FAIL: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("[Mc264PillarNPr2Test] FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) {
        testCodecAndHudSuppress();
        testCropAndDownsampleFlip();
        testCaptureQueueCapsPollAndIsolation();
        testLookSensitivityComposition();
        testMhp1GpuTexValidation();
        testTooltipGpuTexValidation();
        testClientSessionGuards();
        System.out.println("[Mc264PillarNPr2Test] PASS (" + checks + " checks)");
    }

    private static void testCodecAndHudSuppress() {
        check(ClientMediaCodec.isClientSyncOp(ClientMediaCodec.SYNC_OP_CAPTURE_WORLD_REQUEST), "604 client sync");
        check(ClientMediaCodec.isClientSyncOp(ClientMediaCodec.SYNC_OP_CAPTURE_WORLD_POLL), "605 client sync");
        check(ClientMediaCodec.isClientSyncOp(ClientMediaCodec.SYNC_OP_SET_LOOK_SENSITIVITY), "606 client sync");
        check(!ClientMediaCodec.isClientSyncOp(612), "612 unassigned");

        check(ClientMediaCodec.isValidCaptureRequest(0, 0, 1, 1, 0), "min capture req");
        check(ClientMediaCodec.isValidCaptureRequest(0, 1, 1024, 1024, ClientMediaCodec.CAPTURE_FLAG_MASK), "max capture req");
        check(ClientMediaCodec.isValidCaptureRequest(1, 0, 64, 64, 0), "POST_GUI stage accepted");
        check(!ClientMediaCodec.isValidCaptureRequest(2, 0, 64, 64, 0), "bad stage rejected");
        check(!ClientMediaCodec.isValidCaptureRequest(0, 2, 64, 64, 0), "bad crop rejected");
        check(!ClientMediaCodec.isValidCaptureRequest(0, 0, 0, 64, 0), "zero w rejected");
        check(!ClientMediaCodec.isValidCaptureRequest(0, 0, 1025, 64, 0), "oversized w rejected");
        check(!ClientMediaCodec.isValidCaptureRequest(0, 0, 64, 64, 1 << 4), "unknown flag rejected");

        checkEq(1 << 5, HudPhaseCodec.SUPPRESS_CROSSHAIR, "SUPPRESS_CROSSHAIR bit 5");
        checkEq(1 << 6, HudPhaseCodec.SUPPRESS_HOTBAR, "SUPPRESS_HOTBAR bit 6");
        checkEq(1 << 7, HudPhaseCodec.SUPPRESS_ALL_VANILLA, "SUPPRESS_ALL_VANILLA bit 7");
        int newBits = HudPhaseCodec.SUPPRESS_CROSSHAIR | HudPhaseCodec.SUPPRESS_HOTBAR | HudPhaseCodec.SUPPRESS_ALL_VANILLA;
        checkEq(newBits, HudPhaseCodec.SUPPRESS_VALID_MASK & newBits, "new suppress bits in valid mask");
        checkEq(0, newBits & HudPhaseCodec.SUPPRESS_TEXTURE_OVERLAY, "disjoint from TEXTURE_OVERLAY");

        // Per-bar HUD suppress bits 9..15 (#1068).
        checkEq(1 << 9, HudPhaseCodec.SUPPRESS_HEALTH, "SUPPRESS_HEALTH bit 9");
        checkEq(1 << 10, HudPhaseCodec.SUPPRESS_ARMOR, "SUPPRESS_ARMOR bit 10");
        checkEq(1 << 11, HudPhaseCodec.SUPPRESS_FOOD, "SUPPRESS_FOOD bit 11");
        checkEq(1 << 12, HudPhaseCodec.SUPPRESS_AIR, "SUPPRESS_AIR bit 12");
        checkEq(1 << 13, HudPhaseCodec.SUPPRESS_VEHICLE_HEALTH, "SUPPRESS_VEHICLE_HEALTH bit 13");
        checkEq(1 << 14, HudPhaseCodec.SUPPRESS_XP, "SUPPRESS_XP bit 14");
        checkEq(1 << 15, HudPhaseCodec.SUPPRESS_ATTACK_INDICATOR, "SUPPRESS_ATTACK_INDICATOR bit 15");
        int barBits = HudPhaseCodec.SUPPRESS_HEALTH | HudPhaseCodec.SUPPRESS_ARMOR
            | HudPhaseCodec.SUPPRESS_FOOD | HudPhaseCodec.SUPPRESS_AIR
            | HudPhaseCodec.SUPPRESS_VEHICLE_HEALTH | HudPhaseCodec.SUPPRESS_XP
            | HudPhaseCodec.SUPPRESS_ATTACK_INDICATOR;
        checkEq(0, barBits & 0x1FF, "per-bar bits disjoint from bits 0..8");
        checkEq(barBits, HudPhaseCodec.SUPPRESS_VALID_MASK & barBits, "per-bar bits in valid mask");
        checkEq(1 << 17, HudPhaseCodec.SUPPRESS_SCREEN, "SUPPRESS_SCREEN bit 17");
        checkEq(0, HudPhaseCodec.SUPPRESS_ALL_VANILLA & HudPhaseCodec.SUPPRESS_SCREEN,
            "SUPPRESS_ALL_VANILLA disjoint from SUPPRESS_SCREEN");
        checkEq(0x3FFFF, HudPhaseCodec.SUPPRESS_VALID_MASK, "SUPPRESS_VALID_MASK == 0x3FFFF");
        checkEq(0, HudPhaseCodec.SUPPRESS_VALID_MASK & (1 << 18), "bit 18 not in valid mask");

        // No active adapter: all per-bar suppress checks and HEAD_VETO hooks fail open to vanilla (false).
        check(!Mc264HudPhases.shouldSuppressHealth(), "no adapter: health not suppressed");
        check(!Mc264HudPhases.shouldSuppressTitles(), "no adapter: titles not suppressed");
        check(!Mc264HudPhases.shouldSuppressScreens(), "no adapter: screens not suppressed");
        check(!Mc264HudPhases.shouldSuppressOverlay(), "no adapter: overlay not suppressed");
        check(!Mc264HudPhases.shouldSuppressScreen(null), "no adapter: null screen not suppressed");
        check(!Mc264HudPhases.blocksHud2dForProtectedScreen(null), "null gui does not block hud2d");
        check(!Mc264HudPhases.replacesOpenScreen(null, true), "null gui does not replace screen");
        check(!Mc264HudPhases.isHideableScreen((Screen) null), "null Screen not hideable");
        check(!Mc264HudPhases.isHideableScreen((Class<?>) null), "null Class not hideable");
        check(!Mc264HudPhases.isHideableScreen(String.class), "non-Screen Class not hideable");
        check(!Mc264HudPhases.isAlwaysDrawnPrompt(null), "null Class not prompt");
        check(!Mc264HudPhases.isAlwaysDrawnPrompt(String.class), "non-Screen Class not prompt");

        // Hideable gameplay/menu/loading screens (#1183).
        for (Class<?> hideable : List.of(
            TitleScreen.class, PauseScreen.class, LevelLoadingScreen.class, ConnectScreen.class,
            ChatScreen.class, DeathScreen.class, InventoryScreen.class
        )) {
            check(Mc264HudPhases.isHideableScreen(hideable), hideable.getSimpleName() + " is hideable");
            check(!Mc264HudPhases.isAlwaysDrawnPrompt(hideable), hideable.getSimpleName() + " is not a prompt");
            check(Mc264HudPhases.canSuppressOverlay(hideable, false),
                "overlay hideable over " + hideable.getSimpleName());
        }
        check(Mc264HudPhases.canSuppressOverlay(null, false), "overlay hideable with no screen");

        // MarrowScreen is never hidden, still draws via HOOK_HUD_2D, and keeps LoadingOverlay visible
        // when a built-in 0xFF00..=0xFFFF screen is active.
        check(!Mc264HudPhases.isHideableScreen(MarrowScreen.class), "MarrowScreen is always drawn");
        check(!Mc264HudPhases.isAlwaysDrawnPrompt(MarrowScreen.class), "MarrowScreen keeps HOOK_HUD_2D");
        check(Mc264HudPhases.canSuppressOverlay(MarrowScreen.class, false),
            "overlay hideable over mod MarrowScreen");
        check(!Mc264HudPhases.canSuppressOverlay(MarrowScreen.class, true),
            "overlay stays visible over built-in MarrowScreen");

        // Exempt consent, confirmation, warning, error, disconnect, reporting, privacy, destructive,
        // Realms, and self-closing screens must stay drawn and block post-GUI HOOK_HUD_2D overlays.
        List<Class<?>> exemptPrompts = List.of(
            MarrowPackConsentScreen.class,
            ConfirmScreen.class, ConfirmLinkScreen.class, PrivacyConfirmLinkScreen.class,
            BackupConfirmScreen.class, PopupScreen.class, ConfirmExperimentalFeaturesScreen.class,
            DialogScreen.class, WaitingForResponseScreen.class, AlertScreen.class, NoticeWithLinkScreen.class,
            SafetyScreen.class, CodeOfConductScreen.class, UnsupportedGraphicsWarningScreen.class,
            RestrictionsScreen.class, TelemetryInfoScreen.class, OnlineOptionsScreen.class,
            AccessibilityOnboardingScreen.class,
            ChatReportScreen.class, NameReportScreen.class, SkinReportScreen.class,
            ReportPlayerScreen.class, ReportReasonSelectionScreen.class, ChatSelectionScreen.class,
            DiscardReportWarningScreen.class,
            ErrorScreen.class, OutOfMemoryScreen.class, DisconnectedScreen.class,
            DatapackLoadFailureScreen.class, RecoverWorldDataScreen.class,
            FileFixerAbortedScreen.class, FileFixerProgressScreen.class,
            OptimizeWorldScreen.class, WorldOptionsScreen.class,
            RealmsMainScreen.class, RealmsConfirmScreen.class, RealmsTermsScreen.class,
            RealmsParentalConsentScreen.class, RealmsGenericErrorScreen.class,
            RealmsBrokenWorldScreen.class, RealmsResetWorldScreen.class, RealmsPdpScreen.class,
            RealmsPreferredRegionSelectionScreen.class,
            ProgressScreen.class
        );
        for (Class<?> prompt : exemptPrompts) {
            check(!Mc264HudPhases.isHideableScreen(prompt), prompt.getSimpleName() + " is always drawn");
            check(Mc264HudPhases.isAlwaysDrawnPrompt(prompt), prompt.getSimpleName() + " blocks HOOK_HUD_2D");
            check(!Mc264HudPhases.canSuppressOverlay(prompt, false),
                "overlay stays visible over " + prompt.getSimpleName());
        }
        // Package-private nested confirmation screens (loaded without running <clinit>).
        for (String nestedName : List.of(
            "net.minecraft.client.gui.screens.worldselection.ConfirmExperimentalFeaturesScreen$DetailsScreen",
            "net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl$PackConfirmScreen",
            "net.minecraft.client.gui.screens.DeathScreen$TitleConfirmScreen"
        )) {
            try {
                Class<?> nested = Class.forName(nestedName, false, Mc264PillarNPr2Test.class.getClassLoader());
                check(!Mc264HudPhases.isHideableScreen(nested), nestedName + " is always drawn");
                check(Mc264HudPhases.isAlwaysDrawnPrompt(nested), nestedName + " blocks HOOK_HUD_2D");
            } catch (ClassNotFoundException ex) {
                throw new AssertionError("Missing expected 26.4.1 screen class: " + nestedName, ex);
            }
        }
        check(!Mc264HudPhases.shouldSuppressArmor(), "no adapter: armor not suppressed");
        check(!Mc264HudPhases.shouldSuppressFood(), "no adapter: food not suppressed");
        check(!Mc264HudPhases.shouldSuppressAir(), "no adapter: air not suppressed");
        check(!Mc264HudPhases.shouldSuppressVehicleHealth(), "no adapter: vehicle health not suppressed");
        check(!Mc264HudPhases.shouldSuppressXp(), "no adapter: xp not suppressed");
        check(!Mc264HudPhases.shouldSuppressAttackIndicator(), "no adapter: attack indicator not suppressed");
        check(!Mc264HudPhases.onArmorHead(null, null, 0, 1, 10, 0), "no adapter: onArmorHead false");
        check(!Mc264HudPhases.onHeartsHead(null, null, null, 0, 0, 10, -1, 20.0f, 20, 20, 0, false),
            "no adapter: onHeartsHead false");
        check(!Mc264HudPhases.onFoodHead(null, null, null, 0, 0), "no adapter: onFoodHead false");
        check(!Mc264HudPhases.onAirHead(null, null, null, 0, 0, 0), "no adapter: onAirHead false");

        // ContextualBar filtering: non-ExperienceBar bars stay visible even with SUPPRESS_XP set.
        int[] calls = new int[2];
        ContextualBar otherBar = new ContextualBar() {
            @Override
            public void extractBackground(GuiGraphicsExtractor g) {
                calls[0]++;
            }

            @Override
            public void extractRenderState(GuiGraphicsExtractor g) {
                calls[1]++;
            }
        };
        check(!Mc264HudPhases.shouldSuppressContextualBar(null, HudPhaseCodec.SUPPRESS_XP),
            "null contextual bar not suppressed");
        check(!Mc264HudPhases.shouldSuppressContextualBar(ContextualBar.EMPTY, HudPhaseCodec.SUPPRESS_XP),
            "EMPTY contextual bar not suppressed");
        check(!Mc264HudPhases.shouldSuppressContextualBar(otherBar, HudPhaseCodec.SUPPRESS_XP),
            "non-XP contextual bar not suppressed");
        Mc264HudPhases.extractContextualBarBackground(otherBar, null);
        Mc264HudPhases.extractContextualBarRenderState(otherBar, null);
        checkEq(1, calls[0], "otherBar.extractBackground forwarded");
        checkEq(1, calls[1], "otherBar.extractRenderState forwarded");

        // AttackIndicatorStatus.<clinit> needs commons-lang3 and ExperienceBar/LocatorBar.<clinit>
        // call Identifier.withDefaultNamespace (needs netty-codec), absent on compile-only CP.
        boolean hasRuntimeLibs = false;
        try {
            Class.forName("io.netty.handler.codec.DecoderException");
            Class.forName("org.apache.commons.lang3.StringEscapeUtils");
            hasRuntimeLibs = true;
        } catch (ClassNotFoundException ignored) {
            // compile-only MARROW_MC264_CP
        }
        if (hasRuntimeLibs) {
            HudSuppressRuntimeChecks.run();
        }
    }

    /**
     * Isolated so compile-only {@code MARROW_MC264_CP} never triggers {@code Identifier.<clinit>}
     * or {@code AttackIndicatorStatus.<clinit>}.
     */
    private static final class HudSuppressRuntimeChecks {
        static void run() {
            checkEq(AttackIndicatorStatus.OFF,
                Mc264HudPhases.resolveHudAttackIndicator(null, HudPhaseCodec.SUPPRESS_ATTACK_INDICATOR),
                "SUPPRESS_ATTACK_INDICATOR resolves to OFF");
            ExperienceBar xpBar = new ExperienceBar(null);
            LocatorBar locatorBar = new LocatorBar(null);
            check(Mc264HudPhases.shouldSuppressContextualBar(xpBar, HudPhaseCodec.SUPPRESS_XP),
                "ExperienceBar suppressed when SUPPRESS_XP set");
            check(!Mc264HudPhases.shouldSuppressContextualBar(
                    xpBar, HudPhaseCodec.SUPPRESS_VALID_MASK & ~HudPhaseCodec.SUPPRESS_XP),
                "ExperienceBar kept when SUPPRESS_XP clear");
            check(!Mc264HudPhases.shouldSuppressContextualBar(locatorBar, HudPhaseCodec.SUPPRESS_XP),
                "LocatorBar kept when SUPPRESS_XP set");
        }
    }

    private static void testCropAndDownsampleFlip() {
        check(Arrays.equals(new int[] { 0, 0, 1280, 720 }, Mc264FrameReadback.computeCropRect(1280, 720, 0)), "full crop");
        check(Arrays.equals(new int[] { 280, 0, 720, 720 }, Mc264FrameReadback.computeCropRect(1280, 720, 1)), "center square wide");
        check(Arrays.equals(new int[] { 0, 100, 400, 400 }, Mc264FrameReadback.computeCropRect(400, 600, 1)), "center square tall");
        check(Arrays.equals(new int[] { 256, 144 }, Mc264FrameReadback.computeOutputDims(1280, 720, 256, 256)), "aspect fit");
        check(Arrays.equals(new int[] { 64, 32 }, Mc264FrameReadback.computeOutputDims(64, 32, 256, 256)), "no upscale");

        // 2x2 bottom-up: row 0 (bottom) = green, row 1 (top) = red.
        byte[] src2x2 = new byte[] {
            0, (byte) 255, 0, (byte) 255,   0, (byte) 255, 0, (byte) 255,
            (byte) 255, 0, 0, (byte) 255,   (byte) 255, 0, 0, (byte) 255,
        };
        byte[] flipped = Mc264FrameReadback.convertBottomUpRgba8(ByteBuffer.wrap(src2x2), 2, 2, 4, 4);
        check(flipped != null && flipped.length == 8 + 16, "flipped 2x2 len");
        ByteBuffer fb = ByteBuffer.wrap(flipped).order(ByteOrder.LITTLE_ENDIAN);
        checkEq(2, fb.getInt(0), "hdr w=2");
        checkEq(2, fb.getInt(4), "hdr h=2");
        checkEq(255, flipped[8] & 0xFF, "top-left is red after flip");
        checkEq(0, flipped[9] & 0xFF, "top-left g=0");
        checkEq(255, flipped[8 + 8 + 1] & 0xFF, "bottom-left is green after flip");

        // 2x2 -> 1x1 box average of red and green = (128, 128, 0, 255).
        byte[] down = Mc264FrameReadback.convertBottomUpRgba8(ByteBuffer.wrap(src2x2), 2, 2, 1, 1);
        check(down != null && down.length == 12, "downsampled 1x1 len");
        checkEq(128, down[8] & 0xFF, "avg r=128");
        checkEq(128, down[9] & 0xFF, "avg g=128");
        checkEq(0, down[10] & 0xFF, "avg b=0");
        checkEq(255, down[11] & 0xFF, "avg a=255");
    }

    private static byte[] pollReq(int slot, int flags, long reqId, int offset, int maxChunk) {
        byte[] b = new byte[ClientMediaCodec.CAPTURE_POLL_SYNC_REQ_BYTES];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(slot).putInt(flags).putLong(reqId).putInt(offset).putInt(maxChunk);
        return b;
    }

    private static void testCaptureQueueCapsPollAndIsolation() {
        Mc264FrameReadback.reset();
        long t0 = System.nanoTime();
        long id1 = Mc264FrameReadback.enqueueRequest(1, 0, 64, 64, ClientMediaCodec.CAPTURE_FLAG_HIDE_OUTLINE, t0);
        long id2 = Mc264FrameReadback.enqueueRequest(1, 1, 64, 64, 0, t0);
        long id3 = Mc264FrameReadback.enqueueRequest(1, 0, 64, 64, 0, t0);
        check(id1 != 0L && id2 != 0L && id1 != id2, "2 in-flight allowed");
        checkEq(0L, id3, "3rd in-flight per slot rejected");
        check(Mc264FrameReadback.shouldHideBlockOutline(), "HIDE_OUTLINE active while queued");

        byte[] out = new byte[64];
        // Pending poll returns 0.
        int rc = Mc264FrameReadback.handleSyncCapturePoll(pollReq(1, 0, id1, 0, 0), 24, out, out.length);
        checkEq(12, rc, "pending hdr len");
        checkEq(0L, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getLong(0), "pending status 0");

        // Wrong slot gets NOT_FOUND.
        Mc264FrameReadback.handleSyncCapturePoll(pollReq(2, 0, id1, 0, 0), 24, out, out.length);
        checkEq(ClientMediaCodec.CAPTURE_ERR_NOT_FOUND, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getLong(0), "cross-slot denied");

        // Complete id1 with 20-byte payload; probe does not consume; chunked read consumes on final chunk.
        byte[] payload = new byte[20];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i + 10);
        check(Mc264FrameReadback.completeForTest(id1, payload), "complete id1");
        check(!Mc264FrameReadback.shouldHideBlockOutline(), "HIDE_OUTLINE cleared once id1 no longer queued");

        rc = Mc264FrameReadback.handleSyncCapturePoll(pollReq(1, 0, id1, 0, 0), 24, out, out.length);
        checkEq(12, rc, "probe len");
        checkEq(20L, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getLong(0), "probe total 20");

        byte[] got = new byte[20];
        rc = Mc264FrameReadback.handleSyncCapturePoll(pollReq(1, 0, id1, 0, 12), 24, out, out.length);
        checkEq(24, rc, "chunk 1 len");
        System.arraycopy(out, 12, got, 0, 12);

        rc = Mc264FrameReadback.handleSyncCapturePoll(
            pollReq(1, ClientMediaCodec.CAPTURE_POLL_FLAG_CONSUME, id1, 12, 12), 24, out, out.length);
        checkEq(20, rc, "chunk 2 len");
        System.arraycopy(out, 12, got, 12, 8);
        check(Arrays.equals(payload, got), "chunked payload exact");

        // Subsequent poll returns NOT_FOUND (consumed).
        Mc264FrameReadback.handleSyncCapturePoll(pollReq(1, 0, id1, 0, 0), 24, out, out.length);
        checkEq(ClientMediaCodec.CAPTURE_ERR_NOT_FOUND, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getLong(0), "consumed");

        // clearSlot(1) cancels id2.
        Mc264FrameReadback.clearSlot(1);
        checkEq(0, Mc264FrameReadback.entryCount(), "clearSlot cancels remaining");

        // Rate limit: 16/sec allowed, 17th rejected, after 1s allowed again.
        for (int i = 0; i < 16; i++) {
            long rid = Mc264FrameReadback.enqueueRequest(4, 0, 16, 16, 0, t0);
            check(rid != 0L, "rate req " + i);
            Mc264FrameReadback.completeForTest(rid, new byte[8]);
            Mc264FrameReadback.handleSyncCapturePoll(
                pollReq(4, ClientMediaCodec.CAPTURE_POLL_FLAG_CONSUME, rid, 0, 8), 24, out, out.length);
        }
        checkEq(0L, Mc264FrameReadback.enqueueRequest(4, 0, 16, 16, 0, t0), "17th in 1s rate-limited");
        check(Mc264FrameReadback.enqueueRequest(4, 0, 16, 16, 0, t0 + 1_000_000_001L) != 0L, "allowed after 1s");
        Mc264FrameReadback.reset();
        checkEq(0, Mc264FrameReadback.entryCount(), "reset clears all");
    }

    private static void testLookSensitivityComposition() {
        Mc264FrameReadback.reset();
        checkEq(1.0f, Mc264FrameReadback.lookSensitivityScale(), "default 1.0");
        check(!Mc264FrameReadback.setLookSensitivity(1, 0.0f), "0.0 rejected");
        check(!Mc264FrameReadback.setLookSensitivity(1, 5.0f), "5.0 rejected");
        check(!Mc264FrameReadback.setLookSensitivity(1, Float.NaN), "NaN rejected");
        check(Mc264FrameReadback.setLookSensitivity(1, 0.5f), "slot 1 = 0.5");
        check(Mc264FrameReadback.setLookSensitivity(2, 0.5f), "slot 2 = 0.5");
        check(Math.abs(Mc264FrameReadback.lookSensitivityScale() - 0.25f) < 1e-6f, "composed 0.25");
        check(Mc264FrameReadback.setLookSensitivity(3, 0.01f), "slot 3 = 0.01");
        checkEq(0.01f, Mc264FrameReadback.lookSensitivityScale(), "clamped to min 0.01");
        Mc264FrameReadback.clearSlot(3);
        Mc264FrameReadback.clearSlot(1);
        check(Math.abs(Mc264FrameReadback.lookSensitivityScale() - 0.5f) < 1e-6f, "after clear 0.5");
        check(Mc264FrameReadback.setLookSensitivity(2, 1.0f), "1.0 clears slot 2");
        checkEq(1.0f, Mc264FrameReadback.lookSensitivityScale(), "restored 1.0");
    }

    private static void testMhp1GpuTexValidation() {
        byte[] buf = new byte[HudPhaseCodec.CMD_GPU_TEX_BYTES];
        buf[0] = (byte) HudPhaseCodec.CMD_GPU_TEX;
        buf[1] = (byte) HudPhaseCodec.GPU_TEX_FLAG_LINEAR;
        ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).putInt(4, HudPhaseCodec.CMD_GPU_TEX_BYTES);
        checkEq(1, HudPhaseCodec.validateStream(buf, buf.length, 1), "valid MHP1 CMD_GPU_TEX");
        buf[1] = 2;
        checkEq(-1, HudPhaseCodec.validateStream(buf, buf.length, 1), "bad flag rejected");
    }

    private static void testTooltipGpuTexValidation() {
        byte[] ok = new byte[HostQueryCodec.TT_CMD_BLIT_GPU_TEX_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(ok).order(ByteOrder.LITTLE_ENDIAN);
        bb.put((byte) HostQueryCodec.TT_CMD_BLIT_GPU_TEX)
            .put((byte) 0)
            .putShort((short) 0).putShort((short) 0)
            .putShort((short) 64).putShort((short) 64)
            .putInt(1)
            .putFloat(0.0f).putFloat(0.0f).putFloat(1.0f).putFloat(1.0f)
            .putInt(0xFFFF_FFFF);
        check(Mc264TooltipBridge.validateTooltipCmds(ok, 0, ok.length), "valid TT_CMD_BLIT_GPU_TEX");

        // Bad UV > 1.0 rejected.
        bb.putFloat(22, 1.5f);
        check(!Mc264TooltipBridge.validateTooltipCmds(ok, 0, ok.length), "uv > 1 rejected");
        bb.putFloat(22, 1.0f);

        // tex_id == 0 rejected.
        bb.putInt(10, 0);
        check(!Mc264TooltipBridge.validateTooltipCmds(ok, 0, ok.length), "tex_id 0 rejected");
        bb.putInt(10, 1);

        // Bad flag rejected.
        ok[1] = 2;
        check(!Mc264TooltipBridge.validateTooltipCmds(ok, 0, ok.length), "bad tt gpu tex flag rejected");
    }

    private static void testClientSessionGuards() {
        // Protected / consent screen gate: allows null, Title/Pause/Connect, and mod-owned MarrowScreen;
        // refuses built-in MarrowScreen and every non-hideable prompt/consent/warning/error screen.
        check(!Mc264ClientSession.isProtectedScreen((Screen) null, false), "null screen allowed");
        check(!Mc264ClientSession.isProtectedScreen(TitleScreen.class, false), "TitleScreen allowed");
        check(!Mc264ClientSession.isProtectedScreen(PauseScreen.class, false), "PauseScreen allowed");
        check(!Mc264ClientSession.isProtectedScreen(ConnectScreen.class, false), "ConnectScreen allowed for cancel");
        check(!Mc264ClientSession.isProtectedScreen(MarrowScreen.class, false), "mod MarrowScreen allowed");
        check(Mc264ClientSession.isProtectedScreen(MarrowScreen.class, true), "built-in MarrowScreen protected");
        for (Class<?> cls : List.of(
            MarrowPackConsentScreen.class,
            ConfirmScreen.class,
            ConfirmLinkScreen.class,
            PrivacyConfirmLinkScreen.class,
            PopupScreen.class,
            SafetyScreen.class,
            CodeOfConductScreen.class,
            AccessibilityOnboardingScreen.class,
            DiscardReportWarningScreen.class,
            ChatReportScreen.class,
            DisconnectedScreen.class,
            ErrorScreen.class,
            RealmsMainScreen.class,
            ProgressScreen.class
        )) {
            check(Mc264ClientSession.isProtectedScreen(cls, false), cls.getSimpleName() + " blocks client_session");
        }

        // Pure connect precondition matrix: every single disqualifying condition refuses.
        check(Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, false, false, false, false, false, false), "connect clean state ok");
        check(!Mc264ClientSession.canConnectState(
            true, true, false, true, false, false, false, false, false, false, false, false), "demo refused");
        check(!Mc264ClientSession.canConnectState(
            false, false, false, true, false, false, false, false, false, false, false, false), "mp disabled refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, true, true, false, false, false, false, false, false, false, false), "name banned refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, false, false, false, false, false, false, false, false, false), "null options refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, true, false, false, false, false, false, false, false), "onboardAccessibility refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, true, false, false, false, false, false, false), "active level refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, true, false, false, false, false, false), "active connection refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, false, true, false, false, false, false), "singleplayer server refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, false, false, true, false, false, false), "local server refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, false, false, false, true, false, false), "current server refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, false, false, false, false, true, false), "overlay refused");
        check(!Mc264ClientSession.canConnectState(
            false, true, false, true, false, false, false, false, false, false, false, true), "connecting screen refused");

        // QUERY_MOD_LIST_JSON slot-active parser fails closed.
        byte[] mods = ("["
            + "{\"slot\":1,\"id\":\"ok\",\"enabled\":true,\"quarantined\":false},"
            + "{\"slot\":2,\"id\":\"off\",\"enabled\":false,\"quarantined\":false},"
            + "{\"slot\":3,\"id\":\"bad\",\"enabled\":true,\"quarantined\":true},"
            + "{\"slot\":4,\"id\":\"\",\"enabled\":true,\"quarantined\":false},"
            + "{\"slot\":5,\"id\":\"dup\",\"enabled\":true,\"quarantined\":false},"
            + "{\"slot\":5,\"id\":\"dup\",\"enabled\":true,\"quarantined\":true}"
            + "]").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        check(Mc264ClientSession.isSlotActiveInModListJson(mods, 1), "active slot allowed");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, 2), "disabled slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, 3), "quarantined slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, 4), "empty-id slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, 5), "duplicate quarantined slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, 9), "unregistered slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, -1), "negative slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(mods, ClientMediaCodec.MAX_MOD_SLOTS), "OOB slot refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(null, 1), "null json refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson(new byte[0], 1), "empty json refused");
        check(!Mc264ClientSession.isSlotActiveInModListJson("{".getBytes(java.nio.charset.StandardCharsets.UTF_8), 1),
            "malformed json refused");

        // Single-pending-slot reservation, cancelSlot, and reset (uninstall/disconnect) invalidation.
        Mc264ClientSession.reset();
        check(!Mc264ClientSession.hasPending(), "initially empty");
        Object tok = new Object();
        Mc264ClientSession.PendingRequest r1 = Mc264ClientSession.reserve(
            2, com.marrow.hostcore.ScreenMetaCodec.SESSION_DISCONNECT, "", tok, null, null);
        check(r1 != null && Mc264ClientSession.hasPending(), "first request reserved");
        check(Mc264ClientSession.reserve(
            3, com.marrow.hostcore.ScreenMetaCodec.SESSION_QUIT, "", null, null, null) == null,
            "second request refused even when session token differs");
        Mc264ClientSession.cancelSlot(3);
        check(Mc264ClientSession.hasPending(), "cancelSlot ignores other slot");
        Mc264ClientSession.cancelSlot(2);
        check(!Mc264ClientSession.hasPending() && !Mc264ClientSession.claim(r1), "cancelSlot invalidates owner request");
        Mc264ClientSession.PendingRequest r2 = Mc264ClientSession.reserve(
            2, com.marrow.hostcore.ScreenMetaCodec.SESSION_QUIT, "", null, null, null);
        check(r2 != null, "can reserve after cancel");
        Mc264ClientSession.reset();
        check(!Mc264ClientSession.hasPending() && !Mc264ClientSession.claim(r2), "reset clears pending");
        Mc264ClientSession.PendingRequest r3 = Mc264ClientSession.reserve(
            2, com.marrow.hostcore.ScreenMetaCodec.SESSION_CONNECT, "localhost", null, null, null);
        check(Mc264ClientSession.claim(r3) && !Mc264ClientSession.claim(r3) && !Mc264ClientSession.hasPending(),
            "claim is single-use");
        Mc264ClientSession.reset();

        // Mc264ScreenHooks.<clinit> touches Identifier (netty-codec) and ServerAddress.<clinit> needs slf4j,
        // both absent on CI's 18-JAR compile-only CP; run those checks when the full runtime CP is present.
        boolean hasFullRuntime;
        try {
            ClassLoader cl = Mc264PillarNPr2Test.class.getClassLoader();
            Class.forName("org.slf4j.Logger", false, cl);
            Class.forName("io.netty.handler.codec.DecoderException", false, cl);
            hasFullRuntime = true;
        } catch (ClassNotFoundException ex) {
            hasFullRuntime = false;
        }
        if (hasFullRuntime) {
            Mc264ClientSession.PendingRequest r4 = Mc264ClientSession.reserve(
                2, com.marrow.hostcore.ScreenMetaCodec.SESSION_QUIT, "", null, null, null);
            Mc264ScreenHooks.reset();
            check(!Mc264ClientSession.hasPending() && !Mc264ClientSession.claim(r4),
                "Mc264ScreenHooks.reset clears pending");
            var a1 = Mc264ClientSession.parseValidAddress("play.example.com:25566");
            check(a1 != null && "play.example.com".equals(a1.getHost()) && a1.getPort() == 25566
                && a1.getProperties().isEmpty(), "valid host:port parsed");
            var a2 = Mc264ClientSession.parseValidAddress("[::1]:25565");
            check(a2 != null && a2.getPort() == 25565, "valid ipv6 parsed");
            for (String bad : List.of(
                "", " ", "user@example.com", "http://example.com", "example.com?a=b",
                "example.com/x", "example.com\\x", "example.com#f", "localhost:0",
                "localhost:65536", "localhost:abc", ":25565", "[]"
            )) {
                check(Mc264ClientSession.parseValidAddress(bad) == null, "parseValidAddress rejects " + bad);
            }
            net.minecraft.SharedConstants.tryDetectVersion();
            var sd = Mc264ClientSession.freshServerData("play.example.com");
            check(sd.type() == net.minecraft.client.multiplayer.ServerData.Type.OTHER, "fresh ServerData is OTHER");
            check(sd.getResourcePackStatus() == net.minecraft.client.multiplayer.ServerData.ServerPackStatus.PROMPT,
                "fresh ServerData uses PROMPT");
        }
    }
}
