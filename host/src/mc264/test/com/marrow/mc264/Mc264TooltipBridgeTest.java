package com.marrow.mc264;

import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.HostDiagRing;
import com.marrow.hostcore.HostQueryCodec;
import com.marrow.hostcore.ItemDef88;
import com.marrow.hostcore.NativeBackend;
import com.marrow.hostcore.OffHeapRegion;
import com.marrow.hostcore.Xxh64;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongToIntFunction;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.client.multiplayer.chat.GuiMessageSource;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

/**
 * Direct-typed Minecraft {@code 26.4.1} unit tests for {@link Mc264TooltipBridge}
 * (rich-text parsing, tooltip-line encoding, replay-command validation, RGBA/ARGB conversion),
 * {@link Mc264ItemComponents#isBlockedFromContainer}, and server-authoritative bundle-style
 * slot-stacking query/result validation.
 */
public final class Mc264TooltipBridgeTest {
    private static final String[] REQUIRED_RUNTIME_RESOURCES = {
        "org/slf4j/LoggerFactory.class",
        "com/mojang/logging/LogUtils.class",
        "org/apache/logging/log4j/LogManager.class",
        "org/apache/commons/lang3/StringUtils.class",
        "com/mojang/authlib/GameProfile.class",
        "io/netty/handler/codec/DecoderException.class"
    };

    private Mc264TooltipBridgeTest() {}

    private static boolean hasBootstrapRuntimeDeps() {
        ClassLoader cl = Mc264TooltipBridgeTest.class.getClassLoader();
        for (String res : REQUIRED_RUNTIME_RESOURCES) {
            if (cl.getResource(res) == null) {
                return false;
            }
        }
        return true;
    }

    public static void main(String[] args) throws Exception {
        int pure = PureClientTextChecks.run();
        if (!hasBootstrapRuntimeDeps()) {
            System.out.println("[Mc264TooltipBridgeTest] PASS (" + pure + " pure checks; bootstrap skipped on compile-only MARROW_MC264_CP)");
            return;
        }
        int passed = pure + Runner.runAll();
        System.out.println("[Mc264TooltipBridgeTest] PASS (" + passed + " checks)");
    }

    private record DecodedRun(int rgb, boolean hasColor, int flags, String font, String text) {}

    private static List<DecodedRun> decodeTextRuns(byte[] runs) {
        ByteBuffer b = ByteBuffer.wrap(runs).order(ByteOrder.LITTLE_ENDIAN);
        List<DecodedRun> out = new ArrayList<>();
        while (b.hasRemaining()) {
            if (b.remaining() < Mc264ClientText.TEXT_RUN_HDR_BYTES) {
                throw new AssertionError("FAIL: truncated TextRunSpan header, rem=" + b.remaining());
            }
            int rgb = b.getInt();
            int flags = b.get() & 0xFF;
            int hasColorRaw = b.get() & 0xFF;
            if (hasColorRaw > 1) {
                throw new AssertionError("FAIL: invalid hasColor byte " + hasColorRaw);
            }
            int fontLen = b.getShort() & 0xFFFF;
            int textLen = b.getInt();
            if (textLen <= 0 || fontLen + textLen > b.remaining()) {
                throw new AssertionError("FAIL: invalid run lengths font=" + fontLen + " text=" + textLen + " rem=" + b.remaining());
            }
            byte[] font = new byte[fontLen];
            byte[] text = new byte[textLen];
            b.get(font).get(text);
            out.add(new DecodedRun(rgb, hasColorRaw == 1, flags,
                new String(font, StandardCharsets.UTF_8), new String(text, StandardCharsets.UTF_8)));
        }
        return out;
    }

    /** Pure {@link Mc264ClientText} checks safe on the 18-JAR compile-only {@code MARROW_MC264_CP}. */
    private static final class PureClientTextChecks {
        private static int checks;

        private static void check(boolean cond, String msg) {
            checks++;
            if (!cond) {
                throw new AssertionError("FAIL: " + msg);
            }
        }

        private static void checkEq(Object expected, Object actual, String msg) {
            checks++;
            if (!Objects.equals(expected, actual)) {
                throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
            }
        }

        static int run() {
            // 1. Account info: strictly name (0) and dashed UUID (1), never secrets, literal section signs.
            java.util.UUID id = new java.util.UUID(1L, 2L);
            net.minecraft.client.User user = new net.minecraft.client.User(
                "Alex", id, "secret-access-token-xyz", Optional.of("secret-xuid-999"), Optional.of("secret-cid-888"));
            Mc264ClientText.EncodedRuns accName = Mc264ClientText.encodeAccount(user, 0L);
            checkEq(List.of(new DecodedRun(0, false, 0, "", "Alex")), decodeTextRuns(accName.bytes()), "account 0 name");
            checkEq(accName.bytes().length, accName.totalBytes(), "account 0 total");
            Mc264ClientText.EncodedRuns accId = Mc264ClientText.encodeAccount(user, 1L);
            checkEq(List.of(new DecodedRun(0, false, 0, "", "00000000-0000-0001-0000-000000000002")),
                decodeTextRuns(accId.bytes()), "account 1 dashed UUID");
            for (long badIdx : new long[] { 2L, 3L, 4L, -1L, Long.MIN_VALUE, Long.MAX_VALUE }) {
                checkEq(0, Mc264ClientText.encodeAccount(user, badIdx).totalBytes(), "account rejects index " + badIdx);
            }
            checkEq(0, Mc264ClientText.encodeAccount(null, 0L).totalBytes(), "null user -> empty");
            net.minecraft.client.User nullFields = new net.minecraft.client.User(null, null, "tok", Optional.empty(), Optional.empty());
            checkEq(0, Mc264ClientText.encodeAccount(nullFields, 0L).totalBytes(), "null name -> empty");
            checkEq(0, Mc264ClientText.encodeAccount(nullFields, 1L).totalBytes(), "null uuid -> empty");
            net.minecraft.client.User secName = new net.minecraft.client.User("\u00a7cOffline", id, "tok", Optional.empty(), Optional.empty());
            checkEq(List.of(new DecodedRun(0, false, 0, "", "\u00a7cOffline")),
                decodeTextRuns(Mc264ClientText.encodeAccount(secName, 0L).bytes()), "account name preserves literal section sign");
            String raw0 = new String(accName.bytes(), StandardCharsets.ISO_8859_1);
            String raw1 = new String(accId.bytes(), StandardCharsets.ISO_8859_1);
            check(!raw0.contains("secret") && !raw1.contains("secret"), "no credential substring in account output");

            // 2. UTF-8 floor boundary across 1-, 2-, 3-, and 4-byte code points.
            byte[] u = "a\u00e9\uE001\uD83D\uDE00".getBytes(StandardCharsets.UTF_8); // 1 + 2 + 3 + 4 = 10 B
            checkEq(10, u.length, "utf8 sample len");
            checkEq(0, Mc264ClientText.utf8FloorBoundary(u, 0), "utf8 floor 0");
            checkEq(1, Mc264ClientText.utf8FloorBoundary(u, 1), "utf8 floor 1");
            checkEq(1, Mc264ClientText.utf8FloorBoundary(u, 2), "utf8 floor 2 (mid 2B)");
            checkEq(3, Mc264ClientText.utf8FloorBoundary(u, 3), "utf8 floor 3");
            checkEq(3, Mc264ClientText.utf8FloorBoundary(u, 4), "utf8 floor 4 (mid 3B)");
            checkEq(3, Mc264ClientText.utf8FloorBoundary(u, 5), "utf8 floor 5 (mid 3B)");
            checkEq(6, Mc264ClientText.utf8FloorBoundary(u, 6), "utf8 floor 6");
            checkEq(6, Mc264ClientText.utf8FloorBoundary(u, 9), "utf8 floor 9 (mid 4B)");
            checkEq(10, Mc264ClientText.utf8FloorBoundary(u, 10), "utf8 floor 10");

            // 3. RunWriter: oversized font (> 65535 B) dropped cleanly, UTF-8 & record-boundary truncation.
            byte[] hugeFont = new byte[65_536];
            java.util.Arrays.fill(hugeFont, (byte) 'a');
            Mc264ClientText.RunWriter wf = new Mc264ClientText.RunWriter(128);
            wf.writeRun(0xFF112233, true, 0xFF, hugeFont, "ok".getBytes(StandardCharsets.UTF_8));
            Mc264ClientText.EncodedRuns ef = wf.finish();
            checkEq(14, ef.totalBytes(), "oversized font dropped from total");
            checkEq(List.of(new DecodedRun(0x112233, true, HostQueryCodec.TT_STYLE_MASK, "", "ok")),
                decodeTextRuns(ef.bytes()), "oversized font does not wrap u16 and masks rgb/flags");

            // Budget 17 B = 12 B header + 5 B body -> cuts "a\u00e9\uE001" (6 B) cleanly to "a\u00e9" (3 B).
            Mc264ClientText.RunWriter wt = new Mc264ClientText.RunWriter(17);
            wt.writeRun(0x55FF55, true, 1, new byte[0], u);
            wt.writeRun(0, false, 0, new byte[0], "tail".getBytes(StandardCharsets.UTF_8));
            Mc264ClientText.EncodedRuns et = wt.finish();
            checkEq(22 + 16, et.totalBytes(), "truncated RunWriter keeps full totalBytes");
            checkEq(15, et.bytes().length, "truncated RunWriter stops on UTF-8 boundary");
            checkEq(List.of(new DecodedRun(0x55FF55, true, 1, "", "a\u00e9")),
                decodeTextRuns(et.bytes()), "truncated run remains a valid complete record");

            // Budget 20 B: first run (14 B) fits; second run header (12 B) does not fit in remaining 6 B.
            Mc264ClientText.RunWriter wr = new Mc264ClientText.RunWriter(20);
            wr.writeRun(0, false, 0, new byte[0], "hi".getBytes(StandardCharsets.UTF_8));
            wr.writeRun(0, false, 0, new byte[0], "world".getBytes(StandardCharsets.UTF_8));
            Mc264ClientText.EncodedRuns er = wr.finish();
            checkEq(14 + 17, er.totalBytes(), "record-boundary totalBytes");
            checkEq(14, er.bytes().length, "partial second record omitted");
            checkEq(List.of(new DecodedRun(0, false, 0, "", "hi")), decodeTextRuns(er.bytes()), "first record intact");

            // 4. Bounded 256-message ring, sidebar retention, disconnect clear, and request validation.
            Mc264PlayerTab tab = new Mc264PlayerTab();
            tab.setText(Component.literal("hdr"), Component.literal("ftr"));
            checkEq("hdr", tab.text(0L).getString(), "tab header");
            checkEq("ftr", tab.text(1L).getString(), "tab footer");
            check(tab.text(2L) == null && tab.text(-1L) == null, "tab text invalid kind");
            check(tab.entryName(0L) == null && tab.entryName(-1L) == null, "tab entry empty");
            tab.clear();
            check(tab.text(0L) == null && tab.text(1L) == null, "tab clear drops header/footer");

            Mc264ClientText ct = new Mc264ClientText(null, tab);
            ct.retainMessage(0L, Component.literal("ignored"), null);
            ct.retainMessage(1L, null, null);
            check(ct.message(0L) == null && ct.message(1L) == null, "seq 0 and null text ignored");
            for (long seq = 1L; seq <= Mc264ClientText.MESSAGE_CAP + 1L; seq++) {
                ct.retainMessage(seq, Component.literal("m" + seq), null);
            }
            check(ct.message(1L) == null, "oldest message evicted past 256");
            checkEq("m2", ct.message(2L).getString(), "seq 2 retained");
            checkEq("m257", ct.message(257L).getString(), "seq 257 retained");
            ct.retainSidebar(List.of(Component.literal("Title"), Component.literal("Line1")));
            checkEq("Title", ct.sidebarLine(0L).getString(), "sidebar 0");
            checkEq("Line1", ct.sidebarLine(1L).getString(), "sidebar 1");
            check(ct.sidebarLine(2L) == null && ct.sidebarLine(-1L) == null, "sidebar bounds");
            ct.clearMessages();
            check(ct.message(257L) == null && ct.sidebarLine(0L) == null, "clearMessages drops ring and sidebar");

            byte[] req = new byte[Mc264ClientText.REQ_BYTES];
            byte[] out = new byte[64];
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(999, req, out), "reject wrong op");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, null, out), "reject null in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, req, null), "reject null out");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, new byte[15], out), "reject short in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, req, new byte[3]), "reject short out");
            for (int r = 1; r <= 3; r++) {
                byte[] bad = new byte[Mc264ClientText.REQ_BYTES];
                bad[r] = 1;
                checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, bad, out), "reject reserved " + r);
            }
            req[0] = (byte) Mc264ClientText.SOURCE_COUNT;
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, req, out), "reject source 9");
            req[0] = (byte) 0xFF;
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(HostQueryCodec.OP_CLIENT_TEXT, req, out), "reject source 255");
            checkEq(0, Mc264ClientText.encodeRuns(List.of()).totalBytes(), "empty lines -> 0");
            runHiddenMessageChecks();
            runScoreboardChecks(ct);
            runClientOptionChecks(ct);
            return checks;
        }

        private static void runClientOptionChecks(Mc264ClientText ct) {
            int op = HostQueryCodec.OP_CLIENT_OPTION;
            byte[] req = new byte[Mc264ClientOptions.REQ_HDR_BYTES + 3];
            req[16] = 'f';
            req[17] = 'o';
            req[18] = 'v';
            byte[] out = new byte[64];
            check(Mc264ClientOptions.isRequest(req), "opt: valid read request");
            byte[] nulName = new byte[Mc264ClientOptions.REQ_HDR_BYTES + 3];
            check(!Mc264ClientOptions.isRequest(nulName), "opt: reject NUL bytes in name");
            for (byte badChar : new byte[] { '\n', '\r', ':', '.', '/', ' ', (byte) 0x80 }) {
                byte[] bad = req.clone();
                bad[17] = badChar;
                check(!Mc264ClientOptions.isRequest(bad), "opt: reject invalid name byte " + (badChar & 0xFF));
            }
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, null, out), "opt: reject null in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, req, null), "opt: reject null out");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, req, new byte[19]), "opt: reject short out");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, new byte[Mc264ClientOptions.REQ_HDR_BYTES], out),
                "opt: reject empty name");
            byte[] tooLong = new byte[Mc264ClientOptions.REQ_HDR_BYTES + Mc264ClientOptions.NAME_MAX_BYTES + 1];
            java.util.Arrays.fill(tooLong, Mc264ClientOptions.REQ_HDR_BYTES, tooLong.length, (byte) 'a');
            check(!Mc264ClientOptions.isRequest(tooLong), "opt: reject name > 64 B");
            for (int r = 0; r < 16; r++) {
                byte[] bad = req.clone();
                bad[r] = 2;
                checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, bad, out), "opt: reject read header byte " + r);
            }
            byte[] writeReq = req.clone();
            writeReq[0] = 1;
            writeReq[8] = 1;
            check(Mc264ClientOptions.isRequest(writeReq), "opt: write request allows payload in bytes 8..15");

            // Position validation.
            check(Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, 0.0), "opt: slider 0");
            check(Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, 0.5), "opt: slider 0.5");
            check(Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, 1.0), "opt: slider 1");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, Double.NaN), "opt: slider NaN");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, Double.POSITIVE_INFINITY), "opt: slider +Inf");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, Double.NEGATIVE_INFINITY), "opt: slider -Inf");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, -0.01), "opt: slider < 0");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_SLIDER, 0, 1.01), "opt: slider > 1");
            check(Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_CHOICE, 3, 2.0), "opt: choice last");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_CHOICE, 3, 3.0), "opt: choice oob");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_CHOICE, 0, 0.0), "opt: choice empty");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_TOGGLE, 2, 0.5), "opt: toggle frac");
            check(!Mc264ClientOptions.accepts(Mc264ClientOptions.KIND_TOGGLE, 3, 1.0), "opt: toggle bad count");
            check(!Mc264ClientOptions.accepts(99, 2, 0.0), "opt: unknown kind");

            // Excluded security/privacy/telemetry/fingerprinting/backend keys.
            for (String blocked : List.of(
                "chatLinksPrompt", "chatLinks", "onlyShowSecureChat", "skipMultiplayerWarning",
                "telemetryOptInExtra", "allowServerListing", "hideMatchedNames", "operatorItemsTab",
                "realmsNotifications", "lastServer", "soundDevice", "resourcePacks",
                "incompatibleResourcePacks", "key_key.jump", "syncChunkWrites", "useNativeTransport",
                "glDebugVerbosity", "version", "joinedFirstServer", "onboardAccessibility",
                "logIps", "allowCursorChanges", "fullscreenResolution", "overrideWidth",
                "overrideHeight", "hideServerAddress", "sharePresence", "inGameNotification",
                "quitShortcuts", "preferredGraphicsBackend", "preferDXGIPresent", "saveChatDrafts",
                "lang", "tutorialStep", "startedCleanly", "debugGuiScale"
            )) {
                check(!Mc264ClientOptions.isAllowed(blocked), "opt: excluded not readable: " + blocked);
                check(!Mc264ClientOptions.isSettable(blocked, false), "opt: excluded not writable: " + blocked);
            }
            // Read-only keys.
            for (String ro : List.of("hideLightningFlashes", "chatVisibility", "reducedDebugInfo", "narratorHotkey", "highContrast")) {
                check(Mc264ClientOptions.isAllowed(ro), "opt: read-only readable: " + ro);
                check(!Mc264ClientOptions.isSettable(ro, false), "opt: read-only not writable: " + ro);
            }
            // Headless-blocked writes.
            for (String hl : Mc264ClientOptions.HEADLESS_READ_ONLY_OPTIONS) {
                check(Mc264ClientOptions.isSettable(hl, false), "opt: writable non-headless: " + hl);
                check(!Mc264ClientOptions.isSettable(hl, true), "opt: refused headless: " + hl);
            }
            check(Mc264ClientOptions.isSettable("fov", true), "opt: fov writable headless");
            check(java.util.Collections.disjoint(Mc264ClientOptions.WRITABLE_OPTIONS, Mc264ClientOptions.READ_ONLY_OPTIONS),
                "opt: writable and read-only sets are disjoint");

            // Exact Java <-> Blood allowlist parity against packages/sdk/client_option.blood.
            Path bloodFile = Path.of("packages", "sdk", "client_option.blood");
            if (Files.isRegularFile(bloodFile)) {
                try {
                    String src = Files.readString(bloodFile, StandardCharsets.UTF_8);
                    checkEq(Mc264ClientOptions.READ_ONLY_OPTIONS, extractBloodMatchKeys(src, "client_option_is_read_only"),
                        "opt: Java/Blood READ_ONLY_OPTIONS parity");
                    checkEq(Mc264ClientOptions.WRITABLE_OPTIONS, extractBloodMatchKeys(src, "client_option_is_writable"),
                        "opt: Java/Blood WRITABLE_OPTIONS parity");
                } catch (java.io.IOException ioe) {
                    throw new AssertionError("FAIL: reading client_option.blood", ioe);
                }
            }

            // Reply encoding, UTF-8 truncation, and -0.0 normalization.
            byte[] reply = new byte[22];
            checkEq(22L, Mc264ClientOptions.reply(reply, Mc264ClientOptions.KIND_CHOICE, 3, -0.0, "caption"),
                "opt: caption cut to buffer");
            ByteBuffer b = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
            checkEq(Mc264ClientOptions.KIND_CHOICE, b.getInt(), "opt: reply kind");
            checkEq(3, b.getInt(), "opt: reply count");
            checkEq(0L, b.getLong(), "opt: -0.0 normalized to +0.0 bits");
            checkEq(7, b.getInt(), "opt: reply full text_len");
            checkEq("ca", new String(reply, 20, 2, StandardCharsets.UTF_8), "opt: caption prefix");
            checkEq(21L, Mc264ClientOptions.reply(new byte[22], Mc264ClientOptions.KIND_TOGGLE, 2, 1.0, "a\u00e9"),
                "opt: caption cut on UTF-8 boundary");
        }

        private static java.util.Set<String> extractBloodMatchKeys(String src, String fnName) {
            int start = src.indexOf("pub fn " + fnName + "(");
            if (start < 0) {
                throw new AssertionError("FAIL: missing " + fnName);
            }
            int end = src.indexOf("_ => false,", start);
            if (end < 0) {
                throw new AssertionError("FAIL: missing wildcard in " + fnName);
            }
            java.util.Set<String> keys = new java.util.HashSet<>();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([A-Za-z0-9_]+)\"\\s*=>\\s*true").matcher(src.substring(start, end));
            while (m.find()) {
                keys.add(m.group(1));
            }
            return keys;
        }

        private static void runScoreboardChecks(Mc264ClientText ct) {
            byte[] out = new byte[64];
            byte[] req = new byte[Mc264ClientText.REQ_BYTES];
            int op = HostQueryCodec.OP_SCOREBOARD;
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, null, out), "scores reject null in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, req, null), "scores reject null out");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, new byte[15], out), "scores reject short in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, req, new byte[3]), "scores reject short out");
            for (int r : new int[] { 1, 2, 3, 8, 15 }) {
                byte[] bad = new byte[Mc264ClientText.REQ_BYTES];
                bad[r] = 1;
                checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, bad, out), "scores reject nonzero byte " + r);
            }
            req[0] = (byte) Mc264ClientText.SCOREBOARD_SLOT_COUNT;
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ct.handle(op, req, out), "scores reject slot 19");
        }

        private static void runHiddenMessageChecks() {
            Mc264ClientText text = new Mc264ClientText(null, null);
            GuiMessage first = chatMsg("first");
            GuiMessage second = chatMsg("second");
            GuiMessage secondDup = chatMsg("second");
            text.retainMessage(1L, first.content(), first);
            text.retainMessage(2L, Component.literal("title"), null);
            text.retainMessage(3L, second.content(), second);
            checkEq(false, text.markHidden(0L), "hide: seq 0 rejected");
            checkEq(false, text.markHidden(2L), "hide: non-chat (title/actionbar) rejected");
            checkEq(false, text.markHidden(9L), "hide: unknown seq rejected");
            checkEq(true, text.markHidden(3L), "hide: chat message hidden");
            checkEq(false, text.markHidden(3L), "hide: already-hidden returns false");
            check(text.isHidden(second) && !text.isHidden(first) && !text.isHidden(secondDup),
                "hide: matches strictly by GuiMessage identity");
            checkEq("second", text.message(3L).getString(), "hide: retained text stays readable for Ui.client_text");

            // Push 99 more chat messages -> first (order 1) drops out of 100-msg window; second (order 2) stays.
            for (int i = 0; i < Mc264ClientText.CHAT_CAP - 1; i++) {
                GuiMessage more = chatMsg("more");
                text.retainMessage(10L + i, more.content(), more);
            }
            checkEq(false, text.markHidden(1L), "hide: oldest message past 100-cap rejected");
            checkEq(true, text.isHidden(second), "hide: 100th-newest message stays hidden");
            // One more chat message eagerly prunes `second` from `hidden` without another markHidden call.
            GuiMessage tip = chatMsg("tip");
            text.retainMessage(200L, tip.content(), tip);
            checkEq(false, text.isHidden(second), "hide: expired entry eagerly pruned on retainMessage");
            checkEq(0, text.hiddenCount(), "hide: hiddenCount drops to 0 after eviction");

            // clearMessages (HUD mirror pause) preserves hidden; clearHidden (F3+D / disconnect) invalidates old seqs.
            GuiMessage kept = chatMsg("kept");
            GuiMessage unhidden = chatMsg("unhidden");
            text.retainMessage(201L, kept.content(), kept);
            text.retainMessage(202L, unhidden.content(), unhidden);
            checkEq(true, text.markHidden(201L), "hide: kept hidden");
            text.clearHidden(null);
            checkEq(false, text.isHidden(kept), "hide: clearHidden drops hidden entries");
            checkEq(false, text.markHidden(202L), "hide: pre-clear message returns false after F3+D");
            checkEq("unhidden", text.message(202L).getString(), "hide: F3+D keeps Ui.client_text entry");

            GuiMessage afterClear = chatMsg("after");
            text.retainMessage(203L, afterClear.content(), afterClear);
            checkEq(true, text.markHidden(203L), "hide: post-clear message can be hidden");
            text.clearMessages();
            checkEq(true, text.isHidden(afterClear), "hide: stays hidden across clearMessages until clearHidden");
            text.clearHidden(null);
            checkEq(0, text.hiddenCount(), "hide: disconnect/uninstall clears hidden");

            // Filter restoration preserves saved vanilla filter when mc.player is already null.
            java.util.function.Predicate<GuiMessage> active = m -> false;
            java.util.function.Predicate<GuiMessage> saved = m -> m.source() == GuiMessageSource.SYSTEM_CLIENT;
            check(Mc264ClientText.selectRestoreFilter(active, saved) == active, "hide: prefers active player filter");
            check(Mc264ClientText.selectRestoreFilter(null, saved) == saved, "hide: preserves saved filter when player is null");
            check(Mc264ClientText.selectRestoreFilter(null, null).test(first), "hide: defaults to allow-all only when both null");

            // Request validation (before touching Minecraft.getInstance()).
            checkEq(HostQueryCodec.ERR_NOT_FOUND, text.handle(HostQueryCodec.OP_HIDE_CLIENT_MESSAGE, null, new byte[1]),
                "hide: reject null in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, text.handle(HostQueryCodec.OP_HIDE_CLIENT_MESSAGE, new byte[8], null),
                "hide: reject null out");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, text.handle(HostQueryCodec.OP_HIDE_CLIENT_MESSAGE, new byte[7], new byte[1]),
                "hide: reject short in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, text.handle(HostQueryCodec.OP_HIDE_CLIENT_MESSAGE, new byte[9], new byte[1]),
                "hide: reject long in");
            checkEq(HostQueryCodec.ERR_NOT_FOUND, text.handle(HostQueryCodec.OP_HIDE_CLIENT_MESSAGE, new byte[8], new byte[0]),
                "hide: reject empty out");
        }

        private static GuiMessage chatMsg(String text) {
            return new GuiMessage(0, Component.literal(text), null, GuiMessageSource.SYSTEM_SERVER, null);
        }
    }

    private static final class Runner {
        private static int checks;

        private static void check(boolean cond, String msg) {
            checks++;
            if (!cond) {
                throw new AssertionError("FAIL: " + msg);
            }
        }

        private static void checkEq(Object expected, Object actual, String msg) {
            checks++;
            if (!Objects.equals(expected, actual)) {
                throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
            }
        }

        private static void runScoreboardBoardChecks() {
            checkEq(0, Mc264ClientText.encodeScores(null, DisplaySlot.LIST).length, "no scoreboard -> empty");

            Scoreboard board = new Scoreboard();
            Objective kills = board.addObjective("kills", ObjectiveCriteria.DUMMY, Component.literal("Kills"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
            board.getOrCreatePlayerScore(ScoreHolder.forNameOnly("Alex"), kills).set(3);
            board.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#hidden"), kills).set(9);
            checkEq(0, Mc264ClientText.encodeScores(board, DisplaySlot.BELOW_NAME).length, "nothing shown -> empty");
            board.setDisplayObjective(DisplaySlot.BELOW_NAME, kills);
            ByteBuffer b = ByteBuffer.wrap(Mc264ClientText.encodeScores(board, DisplaySlot.BELOW_NAME))
                .order(ByteOrder.LITTLE_ENDIAN);
            checkEq(List.of("kills=2", "#hidden=9", "Alex=3"), List.of(score(b), score(b), score(b)),
                "objective name with entry count, then all owners by score");
            checkEq(0, b.remaining(), "no trailing score bytes");
        }

        private static String score(ByteBuffer b) {
            int value = b.getInt();
            byte[] name = new byte[b.getInt()];
            b.get(name);
            return new String(name, StandardCharsets.UTF_8) + "=" + value;
        }

        static int runAll() throws Exception {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            HolderLookup.Provider worldLookup = VanillaRegistries.createWorldLookup();
            HolderLookup.Provider regs = VanillaRegistries.createReloadableLookup(worldLookup);
            for (DataComponentInitializers.PendingComponents<?> p
                : BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(regs)) {
                p.apply();
            }

            runScoreboardBoardChecks();
            // Issue #1184: verify all PlayerModelPart and SoundSource keys match the explicit allowlist.
            for (net.minecraft.world.entity.player.PlayerModelPart part : net.minecraft.world.entity.player.PlayerModelPart.values()) {
                String k = "modelPart_" + part.getId();
                checkEq(part, Mc264ClientOptions.modelPart(k), "opt: modelPart " + k);
                check(Mc264ClientOptions.WRITABLE_OPTIONS.contains(k), "opt: allowlist contains " + k);
            }
            check(Mc264ClientOptions.modelPart("cape") == null, "opt: modelPart requires prefix");
            for (net.minecraft.sounds.SoundSource ss : net.minecraft.sounds.SoundSource.values()) {
                String k = "soundCategory_" + ss.getName();
                checkEq(ss, Mc264ClientOptions.soundSource(k), "opt: soundSource " + k);
                check(Mc264ClientOptions.WRITABLE_OPTIONS.contains(k), "opt: allowlist contains " + k);
            }
            check(Mc264ClientOptions.soundSource("soundCategory_unknown") == null, "opt: unknown soundSource");

            // 1. RGBA (0xRRGGBBAA) -> ARGB (0xAARRGGBB).
            checkEq(0xCC112233, Mc264TooltipBridge.rgbaToArgb(0x112233CC), "rgbaToArgb");
            checkEq(0xFFFFAA00, Mc264TooltipBridge.rgbaToArgb(0xFFAA00FF), "rgbaToArgb gold");
            checkEq(0xFF000000, Mc264TooltipBridge.rgbaToArgb(0x000000FF), "rgbaToArgb black");

            // 2. Rich-text parsing: legacy § codes, §#RRGGBB, base color/style, translatable.
            Component plain = Mc264TooltipBridge.parseRichComponent("Max. 9 blocks", 0xAAAAAAFF, HostQueryCodec.TT_STYLE_ITALIC);
            checkEq("Max. 9 blocks", plain.getString(), "plain text");
            checkEq(0xAAAAAA, plain.getStyle().getColor().getValue(), "plain base rgb");
            check(plain.getStyle().isItalic(), "plain italic");

            Component inherit = Mc264TooltipBridge.parseRichComponent("Empty Scroll", 0, 0);
            check(inherit.getStyle().getColor() == null, "rgba=0 inherits default color");
            check(!inherit.getStyle().isItalic(), "not italic by default");

            Component mixed = Mc264TooltipBridge.parseRichComponent("\u00A76Left Shift: \u00A7fview \u00A7#12AB34\u00A7lcontents\u00A7r!", 0x55FFFFFF, 0);
            checkEq("Left Shift: view contents!", mixed.getString(), "mixed stripped string");
            checkEq(4, mixed.getSiblings().size(), "mixed sibling count");
            checkEq(0xFFAA00, mixed.getSiblings().get(0).getStyle().getColor().getValue(), "gold span");
            checkEq(0xFFFFFF, mixed.getSiblings().get(1).getStyle().getColor().getValue(), "white span");
            checkEq(0x12AB34, mixed.getSiblings().get(2).getStyle().getColor().getValue(), "hex span");
            check(mixed.getSiblings().get(2).getStyle().isBold(), "hex bold");
            checkEq(0x55FFFF, mixed.getSiblings().get(3).getStyle().getColor().getValue(), "reset restores base");

            Component tr = Mc264TooltipBridge.parseRichComponent("item.minecraft.apple", 0, HostQueryCodec.TT_LINE_TRANSLATABLE);
            checkEq("Apple", tr.getString(), "translatable key resolves");

            // 3. encodeTooltipLinesResponse: full, probe, truncated prefix, multi-span, 64-line cap.
            Component l0 = Component.literal("Shulker Box").withStyle(Style.EMPTY.withColor(0xFFFF55));
            Component l1 = mixed;
            byte[] out = new byte[256];
            long written = Mc264TooltipBridge.encodeTooltipLinesResponse(List.of(l0, l1), out, 252);
            ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
            int fullLen = bb.getInt(0);
            checkEq(4L + fullLen, written, "full response length");
            checkEq(2, bb.getShort(4) & 0xFFFF, "line count 2");
            checkEq(0, bb.getShort(6) & 0xFFFF, "not truncated");
            checkEq(0xFFFF55FF, bb.getInt(8), "line 0 rgba");
            int l0Len = bb.getShort(14) & 0xFFFF;
            checkEq("Shulker Box", new String(out, 16, l0Len, StandardCharsets.UTF_8), "line 0 text");
            int l1Off = 16 + l0Len;
            checkEq(0xFFAA00FF, bb.getInt(l1Off), "line 1 primary gold rgba");
            int l1Len = bb.getShort(l1Off + 6) & 0xFFFF;
            String l1Str = new String(out, l1Off + 8, l1Len, StandardCharsets.UTF_8);
            check(l1Str.contains("\u00A7fview ") && l1Str.contains("\u00A7#12AB34\u00A7lcontents"), "line 1 preserves spans: " + l1Str);

            // Sizing probe (maxOut = 0).
            byte[] probe = new byte[4];
            checkEq(4L, Mc264TooltipBridge.encodeTooltipLinesResponse(List.of(l0, l1), probe, 0), "probe writes 4B");
            checkEq(fullLen, ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN).getInt(0), "probe returns fullLen");

            // Truncated prefix keeps only line 0 and sets TT_LINES_TRUNCATED.
            byte[] small = new byte[32];
            long sw = Mc264TooltipBridge.encodeTooltipLinesResponse(List.of(l0, l1), small, 24);
            ByteBuffer sbb = ByteBuffer.wrap(small).order(ByteOrder.LITTLE_ENDIAN);
            checkEq(fullLen, sbb.getInt(0), "truncated still reports fullLen");
            checkEq(1, sbb.getShort(4) & 0xFFFF, "truncated keeps 1 complete line");
            checkEq(HostQueryCodec.TT_LINES_TRUNCATED, sbb.getShort(6) & 0xFFFF, "truncated flag set");
            checkEq(4L + 4L + 8L + l0Len, sw, "truncated exact byte count");

            // 70 lines capped at 64 with TT_LINES_TRUNCATED.
            List<Component> many = new ArrayList<>();
            for (int i = 0; i < 70; i++) {
                many.add(Component.literal("L" + i));
            }
            byte[] big = new byte[4 + HostQueryCodec.TOOLTIP_MAX_QUERY_BYTES];
            Mc264TooltipBridge.encodeTooltipLinesResponse(many, big, HostQueryCodec.TOOLTIP_MAX_QUERY_BYTES);
            ByteBuffer bbb = ByteBuffer.wrap(big).order(ByteOrder.LITTLE_ENDIAN);
            checkEq(64, bbb.getShort(4) & 0xFFFF, "capped at 64 lines");
            checkEq(HostQueryCodec.TT_LINES_TRUNCATED, bbb.getShort(6) & 0xFFFF, "64-line cap sets truncated");

            // 4. validateTooltipCmds: all 5 ops + malformed rejection.
            ByteBuffer cb = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
            cb.put((byte) HostQueryCodec.TT_CMD_FILL).putShort((short) -1).putShort((short) 0)
                .putShort((short) 64).putShort((short) 20).putInt(0x101018CC);
            byte[] texId = "minecraft:textures/gui/sprites/hud/food_full.png".getBytes(StandardCharsets.UTF_8);
            cb.put((byte) HostQueryCodec.TT_CMD_BLIT_TEX).putShort((short) 0).putShort((short) 0)
                .putShort((short) 9).putShort((short) 9).putFloat(0f).putFloat(0f)
                .putShort((short) 9).putShort((short) 9).putShort((short) 9).putShort((short) 9)
                .putInt(0xFFFFFFFF).putShort((short) texId.length).put(texId);
            byte[] sprId = "minecraft:hud/food_half".getBytes(StandardCharsets.UTF_8);
            cb.put((byte) HostQueryCodec.TT_CMD_BLIT_SPRITE).putShort((short) 10).putShort((short) 0)
                .putShort((short) 9).putShort((short) 9).putInt(0xFFFFFFFF)
                .putShort((short) sprId.length).put(sprId);
            byte[] lbl = "x4".getBytes(StandardCharsets.UTF_8);
            cb.put((byte) HostQueryCodec.TT_CMD_ITEM).put((byte) HostQueryCodec.TT_ITEM_DECORATIONS)
                .putShort((short) 20).putShort((short) 0).putLong(Xxh64.hash("minecraft:apple"))
                .putInt(0).putInt(4).putShort((short) lbl.length).put(lbl);
            byte[] txt = "x3".getBytes(StandardCharsets.UTF_8);
            cb.put((byte) HostQueryCodec.TT_CMD_TEXT).put((byte) HostQueryCodec.TT_TEXT_SHADOW)
                .putShort((short) 38).putShort((short) 4).putFloat(0.75f).putInt(0xFFFFFFFF)
                .putShort((short) txt.length).put(txt);
            int clen = cb.position();
            check(Mc264TooltipBridge.validateTooltipCmds(cb.array(), 0, clen), "valid 5-op cmd buffer");
            check(Mc264TooltipBridge.validateTooltipCmds(cb.array(), 0, 0), "empty cmd buffer valid");
            check(!Mc264TooltipBridge.validateTooltipCmds(cb.array(), 0, clen - 1), "truncated rejected");

            // Bad Identifier (uppercase) rejected.
            byte[] badId = "BAD:UPPER".getBytes(StandardCharsets.UTF_8);
            ByteBuffer badSpr = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
            badSpr.put((byte) HostQueryCodec.TT_CMD_BLIT_SPRITE).putShort((short) 0).putShort((short) 0)
                .putShort((short) 9).putShort((short) 9).putInt(-1).putShort((short) badId.length).put(badId);
            check(!Mc264TooltipBridge.validateTooltipCmds(badSpr.array(), 0, badSpr.position()), "bad sprite id rejected");

            // NaN text scale rejected.
            ByteBuffer badTxt = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
            badTxt.put((byte) HostQueryCodec.TT_CMD_TEXT).put((byte) 0).putShort((short) 0).putShort((short) 0)
                .putFloat(Float.NaN).putInt(-1).putShort((short) 0);
            check(!Mc264TooltipBridge.validateTooltipCmds(badTxt.array(), 0, badTxt.position()), "NaN scale rejected");

            // 5. isBlockedFromContainer: vanilla, ITEM_NO_CONTAINER_NEST, MITX canFit=false, ITEM_NO_CONTAINER_WHEN_META.
            check(!Mc264ItemComponents.isBlockedFromContainer(ItemStack.EMPTY), "empty allowed");
            check(!Mc264ItemComponents.isBlockedFromContainer(new ItemStack(Items.APPLE)), "apple allowed");
            ItemStack namedApple = new ItemStack(Items.APPLE);
            namedApple.set(DataComponents.CUSTOM_NAME, Component.literal("Named"));
            check(!Mc264ItemComponents.isBlockedFromContainer(namedApple), "named vanilla apple allowed");
            check(!Mc264ItemComponents.isBlockedFromContainerFlags(0, true, false), "plain marrow item allowed");
            check(!Mc264ItemComponents.isBlockedFromContainerFlags(0, true, true), "plain patched marrow item allowed");
            check(Mc264ItemComponents.isBlockedFromContainerFlags(ItemDef88.ITEM_NO_CONTAINER_NEST, true, false), "ITEM_NO_CONTAINER_NEST blocked");
            check(Mc264ItemComponents.isBlockedFromContainerFlags(0, false, false), "MITX canFit=false blocked");
            check(!Mc264ItemComponents.isBlockedFromContainerFlags(ItemDef88.ITEM_NO_CONTAINER_WHEN_META, true, false), "empty ITEM_NO_CONTAINER_WHEN_META allowed");
            check(Mc264ItemComponents.isBlockedFromContainerFlags(ItemDef88.ITEM_NO_CONTAINER_WHEN_META, true, true), "patched ITEM_NO_CONTAINER_WHEN_META blocked");

            // 6. Bundle-style slot-stacking session (OP_ITEM_STACK_CLICK_CONTEXT / SET_RESULT).
            Path tmp = Files.createTempDirectory("marrow-tt-test-");
            HostCoreRuntime rt = new HostCoreRuntime(NativeBackend.create(), tmp, HostAbi.MC_26_4_1, true, false, false);
            HostDiagRing diag = rt.diagnostics();
            java.util.function.LongFunction<Item> resolver = h -> {
                for (Item it : BuiltInRegistries.ITEM) {
                    Identifier id = BuiltInRegistries.ITEM.getKey(it);
                    if (id != null && Xxh64.hash(id.toString()) == h) {
                        return it;
                    }
                }
                return null;
            };
            Mc264StackSerializer ser = new Mc264StackSerializer(() -> regs, resolver, diag);
            Mc264ItemComponents ic = new Mc264ItemComponents(
                rt, ser, () -> regs, resolver,
                st -> rt.componentBridge().internStack(st, ser),
                id -> null, null, null
            );

            long appleH = Xxh64.hash("minecraft:apple");
            long stickH = Xxh64.hash("minecraft:stick");
            long swordH = Xxh64.hash("minecraft:diamond_sword");
            SimpleContainer cont = new SimpleContainer(1);
            Slot normalSlot = new Slot(cont, 0, 0, 0, Slot.Section.INVENTORY);
            normalSlot.index = 5;
            Slot rejectSlot = new Slot(cont, 0, 0, 0, Slot.Section.RESULT) {
                @Override
                public boolean mayPlace(ItemStack s) {
                    return false;
                }
            };

            // Outside session returns ERR_NOT_FOUND / 0.
            byte[] ctxOut = new byte[48];
            byte[] boolOut = new byte[1];
            checkEq(HostQueryCodec.ERR_NOT_FOUND, ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_CONTEXT, new byte[0], ctxOut), "no active ctx");
            checkEq(1L, ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, new byte[32], boolOut), "set_result outside len");
            checkEq((byte) 0, boolOut[0], "set_result outside false");

            // Valid ON_ME swap + invalid meta / over-max-stack / mismatched empty rejected.
            ItemStack[] res = ic.withTestStackClickSession(
                new ItemStack(Items.APPLE, 1), new ItemStack(Items.STICK, 2),
                normalSlot, HostQueryCodec.STACK_CLICK_ON_ME, HostQueryCodec.CLICK_ACTION_SECONDARY, true,
                () -> {
                    checkEq(48L, ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_CONTEXT, new byte[0], ctxOut), "ctx len");
                    ByteBuffer cbb = ByteBuffer.wrap(ctxOut).order(ByteOrder.LITTLE_ENDIAN);
                    checkEq(appleH, cbb.getLong(0), "ctx self hash");
                    checkEq(stickH, cbb.getLong(16), "ctx other hash");
                    checkEq(2, cbb.getInt(28), "ctx other count");
                    checkEq(5, cbb.getInt(40), "ctx slot index");
                    checkEq(HostQueryCodec.STACK_CLICK_ON_ME, cbb.get(44), "ctx kind");
                    checkEq(HostQueryCodec.CLICK_ACTION_SECONDARY, cbb.get(45), "ctx action");

                    // Reject unknown meta_id, over-max-stack (2 swords), and mismatched empty.
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(appleH, 99999, 1, 0L, 0, 0), boolOut);
                    checkEq((byte) 0, boolOut[0], "unknown meta rejected");
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(swordH, 0, 2, 0L, 0, 0), boolOut);
                    checkEq((byte) 0, boolOut[0], "over max stack rejected");
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(appleH, 0, 0, 0L, 0, 0), boolOut);
                    checkEq((byte) 0, boolOut[0], "mismatched empty rejected");

                    // Accept valid swap (sword x1 in slot, empty cursor).
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(swordH, 0, 1, 0L, 0, 0), boolOut);
                    checkEq((byte) 1, boolOut[0], "valid result accepted");
                }
            );
            check(res != null && res[0].is(Items.DIAMOND_SWORD) && res[1].isEmpty(), "staged result applied");

            // Clear-on-trap (0-byte payload) discards staged result.
            ItemStack[] cleared = ic.withTestStackClickSession(
                new ItemStack(Items.APPLE, 1), ItemStack.EMPTY,
                normalSlot, HostQueryCodec.STACK_CLICK_ON_ME, HostQueryCodec.CLICK_ACTION_SECONDARY, true,
                () -> {
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(stickH, 0, 1, 0L, 0, 0), boolOut);
                    checkEq((byte) 1, boolOut[0], "staged before trap");
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, new byte[0], boolOut);
                    checkEq((byte) 1, boolOut[0], "cleared on trap");
                }
            );
            check(cleared == null, "trap clear discards result");

            // slot.mayPlace == false and allowMod == false both reject.
            ItemStack[] blockedSlot = ic.withTestStackClickSession(
                new ItemStack(Items.APPLE, 1), ItemStack.EMPTY,
                rejectSlot, HostQueryCodec.STACK_CLICK_ON_ME, HostQueryCodec.CLICK_ACTION_SECONDARY, true,
                () -> {
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(stickH, 0, 1, 0L, 0, 0), boolOut);
                    checkEq((byte) 0, boolOut[0], "slot.mayPlace=false rejected");
                }
            );
            check(blockedSlot == null, "rejectSlot has no result");

            ItemStack[] noMod = ic.withTestStackClickSession(
                new ItemStack(Items.APPLE, 1), ItemStack.EMPTY,
                normalSlot, HostQueryCodec.STACK_CLICK_ON_ME, HostQueryCodec.CLICK_ACTION_SECONDARY, false,
                () -> {
                    ic.handle(HostQueryCodec.OP_ITEM_STACK_CLICK_SET_RESULT, packResult(stickH, 0, 1, 0L, 0, 0), boolOut);
                    checkEq((byte) 0, boolOut[0], "allowMod=false rejected");
                }
            );
            check(noMod == null, "noMod has no result");

            rt.shutdown();

            // 7. Issue #807: post-GUI Ui.tooltip_show_item dispatches HOOK_ITEM_TOOLTIP with
            // TT_FLAG_SHOW_ITEM when screenExtractDepth is 0, skips during active native dispatch,
            // restores depth/flags on throw, and blocks recursive Ui.tooltip_show_item loops.
            runPostGuiShowItemChecks(tmp.resolve("post-gui"), regs, resolver);

            // 8. Issue #1179: Ui.client_text styled run encoding, truncation, and item/menu reads.
            runStyledClientTextChecks();

            return checks;
        }

        private static void runStyledClientTextChecks() {
            Style icons = Style.EMPTY.withFont(
                new net.minecraft.network.chat.FontDescription.Resource(Identifier.parse("example:icons")));
            Style defFont = Style.EMPTY.withFont(net.minecraft.network.chat.FontDescription.DEFAULT);
            Component line = Component.literal("a")
                .append(Component.literal("b").withStyle(net.minecraft.ChatFormatting.GOLD, net.minecraft.ChatFormatting.BOLD))
                .append(Component.literal("c").withStyle(s -> s
                    .withColor(0x000000)
                    .withItalic(true)
                    .withUnderlined(true)
                    .withStrikethrough(true)
                    .withObfuscated(true)))
                .append(Component.literal("\uE001").withStyle(icons))
                .append(Component.literal("d").withStyle(defFont));
            Mc264ClientText.EncodedRuns enc = Mc264ClientText.encodeRuns(List.of(line));
            checkEq(enc.bytes().length, enc.totalBytes(), "ct: exact total for styled line");
            checkEq(List.of(
                new DecodedRun(0, false, 0, "", "a"),
                new DecodedRun(0xFFAA00, true, HostQueryCodec.TT_STYLE_BOLD, "", "b"),
                new DecodedRun(0x000000, true,
                    HostQueryCodec.TT_STYLE_ITALIC | HostQueryCodec.TT_STYLE_UNDERLINE
                        | HostQueryCodec.TT_STYLE_STRIKETHROUGH | HostQueryCodec.TT_STYLE_OBFUSCATED,
                    "", "c"),
                new DecodedRun(0, false, 0, "example:icons", "\uE001"),
                new DecodedRun(0, false, 0, "", "d")
            ), decodeTextRuns(enc.bytes()), "ct: colors, black, all 5 flags, custom and default fonts");

            // Legacy section codes and unstyled newline run separating lines.
            Mc264ClientText.EncodedRuns legacy = Mc264ClientText.encodeRuns(List.of(
                Component.literal("x\u00a7ay\u00a7oz\u00a7rw"),
                Component.literal("next")
            ));
            checkEq(List.of(
                new DecodedRun(0, false, 0, "", "x"),
                new DecodedRun(0x55FF55, true, 0, "", "y"),
                new DecodedRun(0x55FF55, true, HostQueryCodec.TT_STYLE_ITALIC, "", "z"),
                new DecodedRun(0, false, 0, "", "w"),
                new DecodedRun(0, false, 0, "", "\n"),
                new DecodedRun(0, false, 0, "", "next")
            ), decodeTextRuns(legacy.bytes()), "ct: legacy section codes and newline separator");

            // Translations resolve; click, hover, and insertion are omitted and coalesced.
            Component stripped = Component.literal("one")
                .append(Component.literal("Two").withStyle(s -> s
                    .withInsertion("SECRET_INSERT")
                    .withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/op SECRET_CMD"))
                    .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(Component.literal("SECRET_HOVER")))));
            Mc264ClientText.EncodedRuns strippedEnc = Mc264ClientText.encodeRuns(List.of(stripped));
            checkEq(List.of(new DecodedRun(0, false, 0, "", "oneTwo")),
                decodeTextRuns(strippedEnc.bytes()), "ct: click/hover/insertion omitted and merged");
            String strippedRaw = new String(strippedEnc.bytes(), StandardCharsets.ISO_8859_1);
            check(!strippedRaw.contains("SECRET_"), "ct: zero click/hover/insertion bytes leaked");

            Mc264ClientText.EncodedRuns tr = Mc264ClientText.encodeRuns(List.of(
                Component.translatableWithFallback("marrow.test.missing_key", "Hello %s", "World")
            ));
            checkEq(List.of(new DecodedRun(0, false, 0, "", "Hello World")),
                decodeTextRuns(tr.bytes()), "ct: translatable fallback resolved");
            checkEq(0, Mc264ClientText.encodeRuns(List.of(Component.empty())).totalBytes(), "ct: empty component -> 0");

            // > CLIENT_TEXT_MAX_BYTES with 3-byte UTF-8 chars truncates cleanly without splitting UTF-8 or records.
            String bigGlyphs = "\uE001".repeat(25_000); // 75,000 UTF-8 bytes
            Mc264ClientText.EncodedRuns big = Mc264ClientText.encodeRuns(List.of(Component.literal(bigGlyphs)));
            checkEq(12 + 75_000, big.totalBytes(), "ct: big totalBytes reports full encoded length");
            check(big.bytes().length <= Mc264ClientText.MAX_BYTES, "ct: big bytes capped at CLIENT_TEXT_MAX_BYTES");
            List<DecodedRun> bigRuns = decodeTextRuns(big.bytes());
            checkEq(1, bigRuns.size(), "ct: big truncated to 1 valid complete run");
            int expectedChars = (Mc264ClientText.MAX_BYTES - 12) / 3;
            checkEq(expectedChars, bigRuns.getFirst().text().length(), "ct: big keeps exact whole 3-byte glyphs");
            check(bigRuns.getFirst().text().indexOf('\uFFFD') < 0, "ct: no replacement char on truncation");

            // ItemStack name + lore + menu slot + MENU_SLOT_CARRIED.
            check(Mc264ClientText.stackLines(ItemStack.EMPTY).isEmpty(), "ct: empty stack -> empty");
            ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
            sword.set(DataComponents.CUSTOM_NAME, Component.literal("Blade").withStyle(net.minecraft.ChatFormatting.AQUA));
            sword.set(DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(List.of(
                Component.literal("Sharp")
            )));
            List<Component> swordLines = Mc264ClientText.stackLines(sword);
            checkEq(2, swordLines.size(), "ct: sword name + 1 lore line");
            List<DecodedRun> swordRuns = decodeTextRuns(Mc264ClientText.encodeRuns(swordLines).bytes());
            checkEq(new DecodedRun(0x55FFFF, true, HostQueryCodec.TT_STYLE_ITALIC, "", "Blade"),
                swordRuns.get(0), "ct: custom name styled aqua + italic");
            checkEq(new DecodedRun(0, false, 0, "", "\n"), swordRuns.get(1), "ct: newline between name and lore");
            checkEq(new DecodedRun(0xAA00AA, true, HostQueryCodec.TT_STYLE_ITALIC, "", "Sharp"),
                swordRuns.get(2), "ct: lore uses vanilla dark_purple + italic");

            SimpleContainer inv = new SimpleContainer(2);
            inv.setItem(0, sword);
            net.minecraft.world.inventory.AbstractContainerMenu menu =
                new net.minecraft.world.inventory.AbstractContainerMenu(null, 1) {
                    {
                        addSlot(new Slot(inv, 0, 0, 0, Slot.Section.INVENTORY));
                        addSlot(new Slot(inv, 1, 18, 0, Slot.Section.INVENTORY));
                    }
                    @Override
                    public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player p, int idx) {
                        return ItemStack.EMPTY;
                    }
                    @Override
                    public boolean stillValid(net.minecraft.world.entity.player.Player p) {
                        return true;
                    }
                };
            ItemStack carried = new ItemStack(Items.APPLE);
            carried.set(DataComponents.CUSTOM_NAME, Component.literal("Carried"));
            menu.setCarried(carried);
            checkEq(2, Mc264ClientText.stackLines(menu, 0L).size(), "ct: menu slot 0");
            check(Mc264ClientText.stackLines(menu, 1L).isEmpty(), "ct: menu empty slot 1");
            check(Mc264ClientText.stackLines(menu, 2L).isEmpty(), "ct: menu oob slot 2");
            check(Mc264ClientText.stackLines(menu, -1L).isEmpty(), "ct: menu negative slot");
            checkEq("Carried", Mc264ClientText.stackLines(menu, Integer.toUnsignedLong(HostQueryCodec.MENU_SLOT_CARRIED))
                .getFirst().getString(), "ct: MENU_SLOT_CARRIED");
            check(Mc264ClientText.stackLines((net.minecraft.world.inventory.AbstractContainerMenu) null, 0L).isEmpty(),
                "ct: null menu");
            check(Mc264ClientText.entityText(null) == null, "ct: null entity -> null");
        }

        private static void runPostGuiShowItemChecks(
            Path dir,
            HolderLookup.Provider regs,
            java.util.function.LongFunction<Item> resolver
        ) throws Exception {
            Files.createDirectories(dir);
            StubTooltipBackend be = new StubTooltipBackend(NativeBackend.create());
            HostCoreRuntime rt = new HostCoreRuntime(be, dir, HostAbi.MC_26_4_1, true, false, false);
            check(rt.init(0L), "i807: runtime init");
            try {
                OffHeapRegion fr = rt.hostFrame();
                fr.putLong(HostAbi.HF_ACTIVE_HOOKS_MASK, HostAbi.HOOK_ITEM_TOOLTIP | HostAbi.HOOK_HUD_2D);
                rt.syncHooksMask();

                Mc264StackSerializer ser = new Mc264StackSerializer(() -> regs, resolver, rt.diagnostics());
                java.util.function.ToIntFunction<ItemStack> interner = st -> rt.componentBridge().internStack(st, ser);
                Mc264ItemComponents ic = new Mc264ItemComponents(
                    rt, ser, () -> regs, resolver, interner, id -> null, null, null
                );
                Mc264TooltipBridge bridge = new Mc264TooltipBridge(interner, rt, ic);
                bridge.install();

                Item.TooltipContext ttCtx = Item.TooltipContext.EMPTY;
                long paperH = Xxh64.hash("minecraft:paper");
                long appleH = Xxh64.hash("minecraft:apple");
                long swordH = Xxh64.hash("minecraft:diamond_sword");
                ItemStack template = new ItemStack(Items.PAPER, 1);
                template.set(DataComponents.CUSTOM_NAME, Component.literal("Template"));
                int templateMeta = interner.applyAsInt(template);
                check(templateMeta > 0, "i807: template meta interned");

                byte[] boolOut = new byte[1];
                int[] tooltipCalls = new int[1];

                // 7a. Outside screen extraction (depth 0), HOOK_ITEM_TOOLTIP stays inactive.
                checkEq(0, bridge.screenExtractDepth(), "i807: initial depth 0");
                check(!bridge.canDispatchTooltipLines(), "i807: inactive at depth 0");
                check(bridge.dispatchTooltipLines(template, ttCtx, null, TooltipFlag.Default.NORMAL, 0) == null,
                    "i807: dispatchTooltipLines skipped at depth 0");
                check(Mc264TooltipBridge.onGetTooltipLines(template, ttCtx, null, TooltipFlag.Default.NORMAL) == null,
                    "i807: onGetTooltipLines skipped at depth 0");
                checkEq(0, tooltipCalls[0], "i807: zero dispatches at depth 0");

                // 7b. Post-GUI flush elevates screenExtractDepth (0 -> 1 -> 0), dispatches
                // HOOK_ITEM_TOOLTIP with TT_FLAG_SHOW_ITEM and request coords, and keeps added lines.
                checkEq(1L, ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                    packShowItem(paperH, templateMeta, 1, 120, 80), boolOut), "i807: queue len");
                checkEq((byte) 1, boolOut[0], "i807: queue accepted");
                check(bridge.canFlushPostGuiShowItem(), "i807: pending flush ready");
                check(!Mc264TooltipBridge.hasPendingPostGuiShowItem(null), "i807: null mc hasPending false");
                Mc264TooltipBridge.flushPostGuiShowItem(null);
                check(bridge.canFlushPostGuiShowItem(), "i807: null mc flush preserves request");

                int expectedFlags = HostQueryCodec.TT_FLAG_SHOW_ITEM | HostQueryCodec.TT_FLAG_SHIFT;
                be.onDispatch = hookBit -> {
                    if (hookBit != HostAbi.HOOK_ITEM_TOOLTIP) {
                        return 0;
                    }
                    tooltipCalls[0]++;
                    check(rt.isInNativeDispatch(), "i807: in native dispatch during hook");
                    checkEq(paperH, fr.getLong(HostAbi.HF_HELD_STACK), "i807: frame item hash");
                    checkEq(1, fr.getInt(HostAbi.HF_HELD_STACK + 8L), "i807: frame count");
                    checkEq(templateMeta, fr.getInt(HostAbi.HF_HELD_STACK + 12L), "i807: frame meta");
                    checkEq(expectedFlags, fr.getInt(HostAbi.HF_INTERACT_FLAGS), "i807: frame flags");

                    byte[] ctxBuf = new byte[HostQueryCodec.TOOLTIP_CONTEXT_BYTES];
                    checkEq((long) HostQueryCodec.TOOLTIP_CONTEXT_BYTES,
                        ic.handle(HostQueryCodec.OP_TOOLTIP_CONTEXT, new byte[0], ctxBuf), "i807: ctx len");
                    ByteBuffer cb = ByteBuffer.wrap(ctxBuf).order(ByteOrder.LITTLE_ENDIAN);
                    checkEq(paperH, cb.getLong(0), "i807: ctx hash");
                    checkEq(templateMeta, cb.getInt(8), "i807: ctx meta");
                    checkEq(1, cb.getInt(12), "i807: ctx count");
                    checkEq(expectedFlags, cb.getInt(16), "i807: ctx flags");
                    checkEq(-1, cb.getInt(20), "i807: ctx containerId");
                    checkEq(-1, cb.getInt(24), "i807: ctx slotIndex");
                    checkEq(120, cb.getInt(44), "i807: ctx mouseX");
                    checkEq(80, cb.getInt(48), "i807: ctx mouseY");
                    checkEq(HostQueryCodec.TT_KIND_LINES, cb.get(52), "i807: ctx kind");

                    byte[] addOut = new byte[1];
                    checkEq(1L, ic.handle(HostQueryCodec.OP_TOOLTIP_ADD_LINE,
                        packAddLine("Name: MiniHouse", 0xAAAAAAFF, 0), addOut), "i807: add_line len");
                    checkEq((byte) 1, addOut[0], "i807: add_line accepted");

                    byte[] supOut = new byte[1];
                    ByteBuffer supIn = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(HostQueryCodec.TT_SUPPRESS_IMAGE);
                    checkEq(1L, ic.handle(HostQueryCodec.OP_TOOLTIP_SUPPRESS, supIn.array(), supOut),
                        "i807: suppress len");
                    checkEq((byte) 1, supOut[0], "i807: suppress accepted");
                    return 1;
                };

                List<List<Component>> captured = new ArrayList<>();
                ItemStack[] emittedStack = new ItemStack[1];
                boolean flushed = bridge.flushPendingPostGuiShowItem((stack, x, y) -> {
                    emittedStack[0] = stack;
                    checkEq(120, x, "i807: emit x");
                    checkEq(80, y, "i807: emit y");
                    checkEq(1, stack.getCount(), "i807: emit count");
                    checkEq(1, bridge.screenExtractDepth(), "i807: depth elevated to 1");
                    check(bridge.canDispatchTooltipLines(), "i807: active during post-GUI flush");
                    List<Component> lines = bridge.dispatchTooltipLines(
                        stack, ttCtx, null, TooltipFlag.Default.NORMAL, HostQueryCodec.TT_FLAG_SHIFT);
                    captured.add(lines);
                    checkEq(Optional.empty(), Mc264TooltipBridge.onGetTooltipImage(stack),
                        "i807: pendingSession active for image suppression");
                });
                check(flushed, "i807: flush ran");
                checkEq(1, tooltipCalls[0], "i807: HOOK_ITEM_TOOLTIP dispatched once");
                checkEq(1, captured.size(), "i807: captured 1 tooltip");
                List<Component> lines = captured.get(0);
                check(lines != null && lines.size() == 2, "i807: title + mod line returned");
                checkEq("Template", lines.get(0).getString(), "i807: line 0 title");
                checkEq("Name: MiniHouse", lines.get(1).getString(), "i807: line 1 mod line");
                checkEq(0, bridge.screenExtractDepth(), "i807: depth restored to 0");
                check(!bridge.canDispatchTooltipLines(), "i807: inactive after flush");
                check(!bridge.canFlushPostGuiShowItem(), "i807: one-shot consumed");
                check(Mc264TooltipBridge.onGetTooltipImage(emittedStack[0]) == null,
                    "i807: pendingSession cleared after flush");
                check(!bridge.flushPendingPostGuiShowItem((s, x, y) -> {
                    throw new AssertionError("should not re-emit consumed request");
                }), "i807: second flush is no-op");

                // 7c. Flush must NOT run (or drop pendingShowItem) while a native dispatch is active.
                int[] hudEmits = new int[1];
                int[] nestedTooltipCalls = new int[1];
                be.onDispatch = hookBit -> {
                    if (hookBit == HostAbi.HOOK_HUD_2D) {
                        check(rt.isInNativeDispatch(), "i807: inside HOOK_HUD_2D dispatch");
                        byte[] qOut = new byte[1];
                        ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                            packShowItem(swordH, 0, 99, 15, 25), qOut);
                        checkEq((byte) 1, qOut[0], "i807: queue allowed during on_hud_2d");
                        check(!bridge.canFlushPostGuiShowItem(), "i807: flush blocked in native dispatch");
                        check(!bridge.flushPendingPostGuiShowItem((s, x, y) -> hudEmits[0]++),
                            "i807: flushPending returns false in native dispatch");
                        checkEq(0, rt.dispatchItemTooltip(paperH, 1, templateMeta, 0),
                            "i807: dispatchItemTooltip blocked in native dispatch");
                        return 0;
                    }
                    if (hookBit == HostAbi.HOOK_ITEM_TOOLTIP) {
                        nestedTooltipCalls[0]++;
                        return 1;
                    }
                    return 0;
                };
                rt.onHud2d(0.5f);
                check(!rt.isInNativeDispatch(), "i807: exited HOOK_HUD_2D");
                checkEq(0, hudEmits[0], "i807: emitter not invoked during native dispatch");
                checkEq(0, nestedTooltipCalls[0], "i807: no nested tooltip dispatch during on_hud_2d");
                check(bridge.canFlushPostGuiShowItem(), "i807: queued request preserved until after dispatch");
                check(bridge.flushPendingPostGuiShowItem((stack, x, y) -> {
                    checkEq(1, stack.getCount(), "i807: count clamped to max stack size");
                    checkEq(15, x, "i807: preserved x");
                    checkEq(25, y, "i807: preserved y");
                    bridge.dispatchTooltipLines(stack, ttCtx, null, TooltipFlag.Default.NORMAL, 0);
                }), "i807: deferred flush succeeds after native dispatch");
                checkEq(1, nestedTooltipCalls[0], "i807: deferred tooltip dispatched once");
                checkEq(0, bridge.screenExtractDepth(), "i807: depth 0 after deferred flush");

                // 7d. Recursive Ui.tooltip_show_item inside HOOK_ITEM_TOOLTIP (and inside post-GUI
                // flush) is rejected so it cannot loop synchronously or across frames.
                int[] recCalls = new int[1];
                int[] recEmits = new int[1];
                ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                    packShowItem(paperH, templateMeta, 1, 40, 50), boolOut);
                checkEq((byte) 1, boolOut[0], "i807: rec initial queue accepted");
                be.onDispatch = hookBit -> {
                    if (hookBit != HostAbi.HOOK_ITEM_TOOLTIP) {
                        return 0;
                    }
                    recCalls[0]++;
                    byte[] rOut = new byte[1];
                    checkEq(1L, ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                        packShowItem(appleH, 0, 1, 60, 70), rOut), "i807: rec show_item len");
                    checkEq((byte) 0, rOut[0], "i807: rec show_item rejected inside HOOK_ITEM_TOOLTIP");
                    check(!bridge.canFlushPostGuiShowItem(), "i807: rec canFlush false inside hook");
                    check(!bridge.flushPendingPostGuiShowItem((s, x, y) -> recEmits[0]++),
                        "i807: rec flush blocked inside hook");
                    check(bridge.dispatchTooltipLines(template, ttCtx, null, TooltipFlag.Default.NORMAL, 0) == null,
                        "i807: nested dispatchTooltipLines blocked inside hook");
                    return 1;
                };
                check(bridge.flushPendingPostGuiShowItem((stack, x, y) -> {
                    bridge.dispatchTooltipLines(stack, ttCtx, null, TooltipFlag.Default.NORMAL, 0);
                    byte[] rOut = new byte[1];
                    ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                        packShowItem(appleH, 0, 1, 60, 70), rOut);
                    checkEq((byte) 0, rOut[0], "i807: show_item rejected during post-GUI flush");
                    check(!bridge.flushPendingPostGuiShowItem((s, rx, ry) -> recEmits[0]++),
                        "i807: re-entrant flush blocked during post-GUI flush");
                }), "i807: rec outer flush ran");
                checkEq(1, recCalls[0], "i807: rec hook ran exactly once");
                checkEq(0, recEmits[0], "i807: rec nested emitter never ran");
                check(!bridge.canFlushPostGuiShowItem(), "i807: no cross-frame requeue left behind");
                check(!bridge.flushPendingPostGuiShowItem((s, x, y) -> recEmits[0]++),
                    "i807: next-frame flush is no-op");
                checkEq(0, bridge.screenExtractDepth(), "i807: depth 0 after rec flush");

                // 7e. Exception inside emitter or HOOK_ITEM_TOOLTIP restores depth and clears flags.
                ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                    packShowItem(appleH, 0, 1, 10, 20), boolOut);
                checkEq((byte) 1, boolOut[0], "i807: fresh queue accepted after rec flush");
                be.onDispatch = hookBit -> {
                    throw new IllegalStateException("i807-hook-boom");
                };
                boolean threw = false;
                try {
                    bridge.flushPendingPostGuiShowItem((stack, x, y) ->
                        bridge.dispatchTooltipLines(stack, ttCtx, null, TooltipFlag.Default.NORMAL, 0));
                } catch (IllegalStateException expected) {
                    threw = true;
                }
                check(threw, "i807: hook exception propagated");
                checkEq(0, bridge.screenExtractDepth(), "i807: depth restored after throw");
                check(!bridge.canDispatchTooltipLines(), "i807: inactive after throw");
                check(!bridge.canFlushPostGuiShowItem(), "i807: no pending after throw");
                check(!rt.isInNativeDispatch(), "i807: native dispatch cleared after throw");

                // Verify emittingShowItem / inPostGuiFlush were cleared and next request succeeds.
                ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                    packShowItem(appleH, 0, 1, 30, 35), boolOut);
                checkEq((byte) 1, boolOut[0], "i807: queue accepted after throw");
                int[] afterThrow = new int[1];
                be.onDispatch = hookBit -> {
                    if (hookBit == HostAbi.HOOK_ITEM_TOOLTIP) {
                        afterThrow[0]++;
                    }
                    return 0;
                };
                check(bridge.flushPendingPostGuiShowItem((stack, x, y) ->
                    bridge.dispatchTooltipLines(stack, ttCtx, null, TooltipFlag.Default.NORMAL, 0)),
                    "i807: flush succeeds after throw");
                checkEq(1, afterThrow[0], "i807: hook dispatched after throw recovery");
                checkEq(0, bridge.screenExtractDepth(), "i807: depth 0 after recovery");

                // 7f. Nested depth restore (1 -> 2 -> 1) when an outer screen extract is active.
                Mc264TooltipBridge.onScreenExtractHead(null, null);
                try {
                    checkEq(1, bridge.screenExtractDepth(), "i807: outer depth 1");
                    ic.handle(HostQueryCodec.OP_TOOLTIP_SHOW_ITEM,
                        packShowItem(appleH, 0, 1, 5, 6), boolOut);
                    checkEq((byte) 1, boolOut[0], "i807: nested queue accepted");
                    boolean nestedThrew = false;
                    try {
                        bridge.flushPendingPostGuiShowItem((stack, x, y) -> {
                            checkEq(2, bridge.screenExtractDepth(), "i807: nested depth 2");
                            throw new IllegalStateException("i807-nested-boom");
                        });
                    } catch (IllegalStateException expected) {
                        nestedThrew = true;
                    }
                    check(nestedThrew, "i807: nested throw propagated");
                    checkEq(1, bridge.screenExtractDepth(), "i807: outer depth 1 restored");
                } finally {
                    Mc264TooltipBridge.onScreenExtractExit();
                }
                checkEq(0, bridge.screenExtractDepth(), "i807: depth 0 after outer exit");
                bridge.reset();
            } finally {
                rt.shutdown();
            }
        }

        private static byte[] packShowItem(long itemHash, int metaId, int count, int x, int y) {
            ByteBuffer b = ByteBuffer.allocate(HostQueryCodec.TOOLTIP_SHOW_REQ_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            b.putLong(itemHash).putInt(metaId).putInt(count).putInt(x).putInt(y);
            return b.array();
        }

        private static byte[] packAddLine(String text, int rgba, int flags) {
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            ByteBuffer b = ByteBuffer.allocate(8 + utf8.length).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(rgba).put((byte) flags).put((byte) 0).putShort((short) utf8.length).put(utf8);
            return b.array();
        }

        private static byte[] packResult(long sh, int sm, int sc, long oh, int om, int oc) {
            ByteBuffer b = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
            b.putLong(sh).putInt(sm).putInt(sc).putLong(oh).putInt(om).putInt(oc);
            return b.array();
        }

        private static final class StubTooltipBackend implements NativeBackend {
            private final NativeBackend delegate;
            LongToIntFunction onDispatch = hookBit -> 0;

            StubTooltipBackend(NativeBackend delegate) {
                this.delegate = delegate;
            }

            @Override public String backendName() { return delegate.backendName(); }
            @Override public long hostCapBit() { return delegate.hostCapBit(); }
            @Override public boolean bind(String absDllPath) { return true; }
            @Override public boolean isBound() { return true; }
            @Override public OffHeapRegion allocAligned(long bytes, long align) {
                return delegate.allocAligned(bytes, align);
            }
            @Override public int abiVersion() { return HostAbi.ABI_VERSION; }
            @Override public int init(long frameAddr, long glLoaderAddr) { return 0; }
            @Override public void shutdown() {}
            @Override public int dispatch(long frameAddr, long hookBit) {
                return onDispatch.applyAsInt(hookBit);
            }
            @Override public int pollControl(long frameAddr) { return 0; }
            @Override public void onResize(long frameAddr, int width, int height) {}
            @Override public long mmapClot(long slot, String clotPath) { return 0L; }
            @Override public int reloadMod(long slot, String dllPath, String shadowDir) { return 0; }
            @Override public int setConfig(long flags, String key, String val) { return 0; }
            @Override public long query(long kind, long arg, long outAddr, long outCap) {
                if (kind == HostCoreRuntime.QUERY_ABI_SCHEMA_HASH && outAddr != 0L && outCap >= 8L) {
                    delegate.storeLongRelease(outAddr, HostAbi.ABI_SCHEMA_HASH);
                    return 8L;
                }
                return -1L;
            }
            @Override public int threadEnter() { return 0; }
            @Override public void threadLeave() {}
            @Override public int lastTrap() { return 0; }
            @Override public void releaseFence() { delegate.releaseFence(); }
            @Override public void acquireFence() { delegate.acquireFence(); }
            @Override public long loadLongAcquire(long addr) { return delegate.loadLongAcquire(addr); }
            @Override public void storeLongRelease(long addr, long value) { delegate.storeLongRelease(addr, value); }
        }
    }
}
