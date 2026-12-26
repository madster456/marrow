package com.marrow.mc264;

import com.marrow.hostcore.HostQueryCodec;
import com.marrow.hostcore.PlayerOpsCodec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.multiplayer.chat.ChatAbilities;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.StringDecomposer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.Scoreboard;

/**
 * Client-only {@link HostQueryCodec.Handler} for {@link HostQueryCodec#OP_CLIENT_TEXT} (op 44),
 * returning styled client text as packed little-endian {@code TextRunSpan} records and signed-in
 * account name/UUID (never tokens or session credentials), and
 * {@link HostQueryCodec#OP_HIDE_CLIENT_MESSAGE} (op 45) for selective chat-box hiding, and
 * {@link HostQueryCodec#OP_SCOREBOARD} (op 46) for the scores of one display slot, and
 * {@link HostQueryCodec#OP_CLIENT_OPTION} (op 47) for allowlisted vanilla options (see {@link Mc264ClientOptions}).
 */
final class Mc264ClientText implements HostQueryCodec.Handler {
    /** Source IDs matching {@code packages/sdk/client_text.blood}. */
    static final int SOURCE_MESSAGE = 0;
    static final int SOURCE_SIDEBAR = 1;
    static final int SOURCE_TAB_ENTRY = 2;
    static final int SOURCE_TAB_TEXT = 3;
    static final int SOURCE_SCREEN_TITLE = 4;
    static final int SOURCE_MENU_SLOT = 5;
    static final int SOURCE_INVENTORY_SLOT = 6;
    static final int SOURCE_ENTITY = 7;
    static final int SOURCE_ACCOUNT = 8;
    static final int SOURCE_COUNT = 9;
    /** Vanilla display slots; a constant so request checks do not initialize {@code DisplaySlot}. */
    static final int SCOREBOARD_SLOT_COUNT = 19;

    static final int REQ_BYTES = HostQueryCodec.CLIENT_TEXT_REQ_BYTES;
    static final int MAX_BYTES = HostQueryCodec.CLIENT_TEXT_MAX_BYTES;
    static final int TEXT_RUN_HDR_BYTES = 12;
    static final int MAX_FONT_BYTES = 0xFFFF;
    /** Hard cap on visited code points per call so oversized components cannot stall the render thread. */
    static final int MAX_VISITED_CODEPOINTS = 262_144;
    /** Matches {@code CLIENT_MESSAGE_RING_CAP} in {@code packages/sdk/services_v2.blood}. */
    static final int MESSAGE_CAP = 256;
    /** Matches {@code ChatComponent.MAX_CHAT_HISTORY} in Minecraft 26.4.1. */
    static final int CHAT_CAP = 100;

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final byte[] NEW_LINE_BYTES = new byte[] { '\n' };
    static final EncodedRuns EMPTY_ENCODED = new EncodedRuns(0, EMPTY_BYTES);

    /**
     * Encoded run payload capped to complete, valid-UTF-8 records within {@link #MAX_BYTES}, plus
     * the full untruncated encoded byte length (up to {@link #MAX_VISITED_CODEPOINTS}).
     */
    record EncodedRuns(int totalBytes, byte[] bytes) {}

    private record Message(long seq, Component text, GuiMessage chat, long order) {}

    private final Mc264Adapter adapter;
    private final Mc264PlayerTab playerTab;
    private final ArrayDeque<Message> messages = new ArrayDeque<>();
    private final ArrayDeque<Message> hidden = new ArrayDeque<>();
    private long chatCount;
    private long clearedThroughOrder;
    private Predicate<GuiMessage> baseFilter;
    private List<Component> sidebar = List.of();

    Mc264ClientText(Mc264Adapter adapter, Mc264PlayerTab playerTab) {
        this.adapter = adapter;
        this.playerTab = playerTab;
    }

    /** Retains the unflattened {@link Component} of the displayed message published as {@code seq}. */
    synchronized void retainMessage(long seq, Component text, GuiMessage chat) {
        if (seq == 0L || text == null) {
            return;
        }
        if (messages.size() >= MESSAGE_CAP) {
            messages.removeFirst();
        }
        long order = 0L;
        if (chat != null) {
            chatCount++;
            order = chatCount;
            if (!hidden.isEmpty()) {
                hidden.removeIf(h -> !isInChatBox(h));
            }
        }
        messages.addLast(new Message(seq, text, chat, order));
    }

    /** Retains the unflattened title and entry components matching the published sidebar snapshot. */
    synchronized void retainSidebar(List<Component> lines) {
        sidebar = lines != null ? lines : List.of();
    }

    /** Drops all retained messages and sidebar components (for example on disconnect or uninstall). */
    synchronized void clearMessages() {
        messages.clear();
        sidebar = List.of();
    }

    synchronized Component message(long seq) {
        Message m = retainedMessage(seq);
        return m != null ? m.text : null;
    }

    private Message retainedMessage(long seq) {
        for (Message m : messages) {
            if (m.seq == seq) {
                return m;
            }
        }
        return null;
    }

    synchronized Component sidebarLine(long index) {
        return index >= 0L && index < sidebar.size() ? sidebar.get((int) index) : null;
    }

    /** Narrows vanilla's chat visibility filter without modifying {@code allMessages}, logs, or settings. */
    private boolean hide(Minecraft mc, long seq) {
        if (seq == 0L || mc.player == null || mc.gui == null || mc.gui.hud == null
            || mc.gui.hud.getChat() == null) {
            return false;
        }
        ChatAbilities abilities = mc.player.chatAbilities();
        if (abilities == null || abilities.visibleMessagesFilter() == null || !markHidden(seq)) {
            return false;
        }
        applyHidden(mc, mc.player);
        return true;
    }

    synchronized boolean markHidden(long seq) {
        if (seq == 0L) {
            return false;
        }
        Message m = retainedMessage(seq);
        if (m == null || !isInChatBox(m) || isHidden(m.chat)) {
            return false;
        }
        hidden.removeIf(h -> !isInChatBox(h));
        hidden.addLast(m);
        return true;
    }

    /** Vanilla keeps at most {@link #CHAT_CAP} messages in {@code ChatComponent.allMessages}. */
    private boolean isInChatBox(Message m) {
        return m.chat != null && m.order > clearedThroughOrder && chatCount - m.order < CHAT_CAP;
    }

    /**
     * Clears hidden chat entries (on {@code ChatComponent.clearMessages}, disconnect, close, or
     * uninstall) and restores vanilla's unwrapped visibility filter. Runs synchronously on the
     * client thread so {@code ReentrantBlockableEventLoop.execute} cannot defer past
     * {@code Minecraft.disconnect}'s {@code this.player = null}.
     */
    void clearHidden(Minecraft mc) {
        final Predicate<GuiMessage> saved;
        synchronized (this) {
            clearedThroughOrder = chatCount;
            if (hidden.isEmpty() && baseFilter == null) {
                return;
            }
            hidden.clear();
            saved = baseFilter;
            baseFilter = null;
        }
        if (mc == null) {
            return;
        }
        if (mc.isSameThread()) {
            restoreVanillaFilter(mc, saved);
        } else {
            mc.execute(() -> restoreVanillaFilter(mc, saved));
        }
    }

    private void restoreVanillaFilter(Minecraft mc, Predicate<GuiMessage> saved) {
        synchronized (this) {
            if (!hidden.isEmpty()) {
                return;
            }
        }
        if (mc.gui == null || mc.gui.hud == null) {
            return;
        }
        ChatComponent chat = mc.gui.hud.getChat();
        if (chat == null) {
            return;
        }
        Predicate<GuiMessage> active = null;
        if (mc.player != null) {
            ChatAbilities abilities = mc.player.chatAbilities();
            if (abilities != null) {
                active = abilities.visibleMessagesFilter();
            }
        }
        chat.setVisibleMessageFilter(selectRestoreFilter(active, saved));
    }

    static Predicate<GuiMessage> selectRestoreFilter(
        Predicate<GuiMessage> activePlayerFilter,
        Predicate<GuiMessage> savedBaseFilter
    ) {
        if (activePlayerFilter != null) {
            return activePlayerFilter;
        }
        return savedBaseFilter != null ? savedBaseFilter : msg -> true;
    }

    /** Reapplies the hidden-message filter after hiding a message or {@code LocalPlayer.refreshChatAbilities}. */
    void applyHidden(Minecraft mc, LocalPlayer player) {
        if (mc == null || !mc.isSameThread() || mc.gui == null || mc.gui.hud == null || player == null) {
            return;
        }
        ChatComponent chat = mc.gui.hud.getChat();
        ChatAbilities abilities = player.chatAbilities();
        if (chat == null || abilities == null) {
            return;
        }
        Predicate<GuiMessage> vanilla = abilities.visibleMessagesFilter();
        if (vanilla == null) {
            return;
        }
        synchronized (this) {
            if (hidden.isEmpty()) {
                baseFilter = null;
                return;
            }
            baseFilter = vanilla;
        }
        chat.setVisibleMessageFilter(vanilla.and(msg -> !isHidden(msg)));
    }

    synchronized boolean isHidden(GuiMessage chat) {
        if (chat == null) {
            return false;
        }
        for (Message h : hidden) {
            if (h.chat == chat) {
                return true;
            }
        }
        return false;
    }

    synchronized int hiddenCount() {
        return hidden.size();
    }

    @Override
    public long handle(int op, byte[] in, byte[] out) {
        if (op == HostQueryCodec.OP_HIDE_CLIENT_MESSAGE) {
            if (in == null || out == null || in.length != Long.BYTES || out.length < 1) {
                return HostQueryCodec.ERR_NOT_FOUND;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || !mc.isSameThread()) {
                return HostQueryCodec.ERR_NOT_FOUND;
            }
            long seq = Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 0))
                | ((long) Mc264ServerMenu.le32(in, 4) << 32);
            out[0] = (byte) (hide(mc, seq) ? 1 : 0);
            return 1L;
        }
        if (op == HostQueryCodec.OP_SCOREBOARD) {
            return readScores(in, out);
        }
        if (op == HostQueryCodec.OP_CLIENT_OPTION) {
            if (!Mc264ClientOptions.isRequest(in) || out == null || out.length < Mc264ClientOptions.HDR_BYTES) {
                return HostQueryCodec.ERR_NOT_FOUND;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || !mc.isSameThread()) {
                return HostQueryCodec.ERR_NOT_FOUND;
            }
            boolean headless = Boolean.getBoolean("marrow.headless")
                || (adapter != null && adapter.hostRuntime().isHeadless());
            return Mc264ClientOptions.handle(mc, headless, in, out);
        }
        if (op != HostQueryCodec.OP_CLIENT_TEXT
            || in == null || out == null
            || in.length != REQ_BYTES || out.length < 4
            || in[1] != 0 || in[2] != 0 || in[3] != 0) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        int source = in[0] & 0xFF;
        if (source >= SOURCE_COUNT) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        long wantRaw = Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 4));
        int maxCopy = (int) Math.min(Math.min(wantRaw, (long) (out.length - 4)), (long) MAX_BYTES);
        long index = Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 8))
            | ((long) Mc264ServerMenu.le32(in, 12) << 32);
        EncodedRuns encoded = source == SOURCE_ACCOUNT
            ? encodeAccount(mc.getUser(), index)
            : encodeRuns(lines(mc, source, index));
        int n = Math.min(encoded.bytes().length, maxCopy);
        PlayerOpsCodec.putLe32(out, 0, encoded.totalBytes());
        if (n > 0) {
            System.arraycopy(encoded.bytes(), 0, out, 4, n);
        }
        return 4L + n;
    }

    private static long readScores(byte[] in, byte[] out) {
        if (in == null || out == null || in.length != REQ_BYTES || out.length < 4
            || (in[0] & 0xFF) >= SCOREBOARD_SLOT_COUNT
            || in[1] != 0 || in[2] != 0 || in[3] != 0
            || Mc264ServerMenu.le32(in, 8) != 0 || Mc264ServerMenu.le32(in, 12) != 0) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        byte[] records = mc.level != null && mc.player != null
            ? encodeScores(mc.level.getScoreboard(), DisplaySlot.BY_ID.apply(in[0]))
            : EMPTY_BYTES;
        long wantRaw = Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 4));
        int n = (int) Math.min(Math.min(wantRaw, records.length), Math.min(out.length - 4, MAX_BYTES));
        PlayerOpsCodec.putLe32(out, 0, records.length);
        System.arraycopy(records, 0, out, 4, n);
        return 4L + n;
    }

    /** Encodes the objective name with its entry count, then every owner with its score. */
    static byte[] encodeScores(Scoreboard scoreboard, DisplaySlot slot) {
        Objective objective = scoreboard != null && slot != null ? scoreboard.getDisplayObjective(slot) : null;
        if (objective == null) {
            return EMPTY_BYTES;
        }
        List<PlayerScoreEntry> entries = new ArrayList<>(scoreboard.listPlayerScores(objective));
        entries.sort(Mc264Adapter.SIDEBAR_SCORE_ORDER);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeScore(out, objective.getName(), entries.size());
        for (PlayerScoreEntry entry : entries) {
            writeScore(out, entry.owner(), entry.value());
        }
        return out.toByteArray();
    }

    private static void writeScore(ByteArrayOutputStream out, String name, int score) {
        byte[] body = name.getBytes(StandardCharsets.UTF_8);
        byte[] hdr = new byte[8];
        PlayerOpsCodec.putLe32(hdr, 0, score);
        PlayerOpsCodec.putLe32(hdr, 4, body.length);
        out.writeBytes(hdr);
        out.writeBytes(body);
    }

    private List<Component> lines(Minecraft mc, int source, long index) {
        return switch (source) {
            case SOURCE_MESSAGE -> one(message(index));
            case SOURCE_SIDEBAR -> one(sidebarLine(index));
            case SOURCE_TAB_ENTRY -> one(playerTab != null ? playerTab.entryName(index) : null);
            case SOURCE_TAB_TEXT -> one(playerTab != null ? playerTab.text(index) : null);
            case SOURCE_SCREEN_TITLE ->
                one(index == 0L && mc.gui != null && mc.gui.screen() != null ? mc.gui.screen().getTitle() : null);
            case SOURCE_MENU_SLOT -> stackLines(Mc264Adapter.openClientMenu(mc), index);
            case SOURCE_INVENTORY_SLOT ->
                stackLines(mc.player != null ? mc.player.inventoryMenu : null, index);
            case SOURCE_ENTITY ->
                one(adapter != null ? entityText(adapter.resolveClientEntityForGlow(index)) : null);
            default -> List.of();
        };
    }

    /**
     * Encodes strictly the signed-in account name ({@code index == 0}) or dashed profile UUID
     * ({@code index == 1}) as a single literal unstyled run. Never accesses tokens, xuid,
     * clientId, or sessionId.
     */
    static EncodedRuns encodeAccount(User user, long index) {
        if (user == null) {
            return EMPTY_ENCODED;
        }
        if (index == 0L) {
            return encodeLiteral(user.getName());
        }
        if (index == 1L) {
            UUID id = user.getProfileId();
            return id != null ? encodeLiteral(id.toString()) : EMPTY_ENCODED;
        }
        return EMPTY_ENCODED;
    }

    /** Encodes {@code raw} as one literal unstyled run without interpreting legacy section codes. */
    static EncodedRuns encodeLiteral(String raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY_ENCODED;
        }
        RunWriter w = new RunWriter(MAX_BYTES);
        w.writeRun(0, false, 0, EMPTY_BYTES, raw.getBytes(StandardCharsets.UTF_8));
        return w.finish();
    }

    static Component entityText(Entity entity) {
        if (entity == null || entity.isRemoved()) {
            return null;
        }
        if (entity instanceof Display.TextDisplay) {
            return entity instanceof TextDisplayAccess acc ? acc.marrow$getText() : null;
        }
        return entity.getCustomName();
    }

    static List<Component> stackLines(AbstractContainerMenu menu, long index) {
        if (menu == null) {
            return List.of();
        }
        if (index == Integer.toUnsignedLong(HostQueryCodec.MENU_SLOT_CARRIED)) {
            return stackLines(menu.getCarried());
        }
        if (index < 0L || index >= menu.slots.size()) {
            return List.of();
        }
        Slot slot = menu.slots.get((int) index);
        return slot != null ? stackLines(slot.getItem()) : List.of();
    }

    /** Returns the tooltip-styled hover name and lore lines of {@code stack} with tooltip hooks suppressed. */
    static List<Component> stackLines(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return List.of();
        }
        List<Component> lines = new ArrayList<>();
        lines.add(Mc264TooltipBridge.styledHoverNameSuppressed(stack));
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null) {
            lines.addAll(lore.styledLines());
        }
        return lines;
    }

    private static List<Component> one(Component text) {
        return text != null ? List.of(text) : List.of();
    }

    /** Encodes {@code lines} as {@code TextRunSpan} records separated by unstyled {@code \n} runs. */
    static EncodedRuns encodeRuns(List<Component> lines) {
        return encodeRuns(lines, MAX_BYTES);
    }

    static EncodedRuns encodeRuns(List<Component> lines, int maxBytes) {
        if (lines == null || lines.isEmpty()) {
            return EMPTY_ENCODED;
        }
        RunWriter w = new RunWriter(maxBytes);
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                w.writeRun(0, false, 0, EMPTY_BYTES, NEW_LINE_BYTES);
            }
            w.append(lines.get(i));
            if (w.visited >= MAX_VISITED_CODEPOINTS) {
                break;
            }
        }
        return w.finish();
    }

    /** Returns the largest index {@code <= limit} that does not split a valid UTF-8 code point. */
    static int utf8FloorBoundary(byte[] utf8, int limit) {
        if (limit <= 0) {
            return 0;
        }
        if (limit >= utf8.length) {
            return utf8.length;
        }
        int i = limit;
        while (i > 0 && (utf8[i] & 0xC0) == 0x80) {
            i--;
        }
        return i;
    }

    static final class RunWriter {
        private final int maxBytes;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final StringBuilder text = new StringBuilder();
        private final byte[] hdr = new byte[TEXT_RUN_HDR_BYTES];
        private Style style;
        private int totalBytes;
        private boolean bufFull;
        int visited;

        RunWriter(int maxBytes) {
            this.maxBytes = Math.max(0, maxBytes);
        }

        void append(Component line) {
            if (line == null || visited >= MAX_VISITED_CODEPOINTS) {
                return;
            }
            style = Style.EMPTY;
            StringDecomposer.iterateFormatted(line, Style.EMPTY, (pos, next, codePoint) -> {
                if (visited >= MAX_VISITED_CODEPOINTS) {
                    return false;
                }
                visited++;
                if (!sameLook(style, next)) {
                    flush();
                    style = next;
                }
                text.appendCodePoint(codePoint);
                return true;
            });
            flush();
        }

        private static boolean sameLook(Style a, Style b) {
            return Objects.equals(a.getColor(), b.getColor())
                && flags(a) == flags(b)
                && a.getFont().equals(b.getFont());
        }

        private static int flags(Style s) {
            return (s.isBold() ? HostQueryCodec.TT_STYLE_BOLD : 0)
                | (s.isItalic() ? HostQueryCodec.TT_STYLE_ITALIC : 0)
                | (s.isUnderlined() ? HostQueryCodec.TT_STYLE_UNDERLINE : 0)
                | (s.isStrikethrough() ? HostQueryCodec.TT_STYLE_STRIKETHROUGH : 0)
                | (s.isObfuscated() ? HostQueryCodec.TT_STYLE_OBFUSCATED : 0);
        }

        private void flush() {
            if (text.isEmpty()) {
                return;
            }
            TextColor color = style.getColor();
            FontDescription desc = style.getFont();
            byte[] font = desc instanceof FontDescription.Resource res && !FontDescription.DEFAULT.equals(desc)
                ? res.id().toString().getBytes(StandardCharsets.UTF_8)
                : EMPTY_BYTES;
            byte[] body = text.toString().getBytes(StandardCharsets.UTF_8);
            text.setLength(0);
            writeRun(color != null ? color.getValue() : 0, color != null, flags(style), font, body);
        }

        void writeRun(int rgb, boolean hasColor, int styleFlags, byte[] fontRaw, byte[] body) {
            if (body == null || body.length == 0) {
                return;
            }
            byte[] font = (fontRaw != null && fontRaw.length <= MAX_FONT_BYTES) ? fontRaw : EMPTY_BYTES;
            long recLen = (long) TEXT_RUN_HDR_BYTES + font.length + body.length;
            totalBytes = (int) Math.min((long) Integer.MAX_VALUE, (long) totalBytes + recLen);
            if (bufFull) {
                return;
            }
            int rem = maxBytes - out.size();
            if (recLen <= rem) {
                emitRecord(rgb, hasColor, styleFlags, font, body, body.length);
                return;
            }
            int bodyBudget = rem - TEXT_RUN_HDR_BYTES - font.length;
            if (bodyBudget > 0) {
                int cut = utf8FloorBoundary(body, bodyBudget);
                if (cut > 0) {
                    emitRecord(rgb, hasColor, styleFlags, font, body, cut);
                }
            }
            bufFull = true;
        }

        private void emitRecord(int rgb, boolean hasColor, int styleFlags, byte[] font, byte[] body, int bodyLen) {
            PlayerOpsCodec.putLe32(hdr, 0, hasColor ? (rgb & 0x00FF_FFFF) : 0);
            hdr[4] = (byte) (styleFlags & HostQueryCodec.TT_STYLE_MASK);
            hdr[5] = (byte) (hasColor ? 1 : 0);
            Mc264ServerMenu.putLe16(hdr, 6, font.length);
            PlayerOpsCodec.putLe32(hdr, 8, bodyLen);
            out.writeBytes(hdr);
            if (font.length > 0) {
                out.writeBytes(font);
            }
            out.write(body, 0, bodyLen);
        }

        EncodedRuns finish() {
            return totalBytes == 0 ? EMPTY_ENCODED : new EncodedRuns(totalBytes, out.toByteArray());
        }
    }
}
