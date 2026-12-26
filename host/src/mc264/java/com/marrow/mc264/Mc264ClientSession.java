package com.marrow.mc264;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.marrow.hostcore.ClientMediaCodec;
import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.ScreenMetaCodec;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.SafetyScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.chat.report.Report;
import net.minecraft.client.multiplayer.chat.report.ReportingContext;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.CommonComponents;

/**
 * Executes {@code Ui.client_session} requests through vanilla Minecraft's own connect,
 * disconnect, and stop paths on the client thread after native dispatch returns.
 */
final class Mc264ClientSession {
    private static final long REQUIRED_CAPS = HostAbi.CAP_HUD | HostAbi.CAP_INPUT_WRITE;

    private static long nextGen;
    private static PendingRequest pending;

    private Mc264ClientSession() {}

    record PendingRequest(
        long gen,
        int ownerSlot,
        int action,
        String address,
        WeakReference<Object> sessionRef,
        boolean hadSession,
        Mc264Adapter adapter,
        HostCoreRuntime runtime
    ) {}

    /** Clears any queued session request so stale scheduled tasks become no-ops. */
    static synchronized void reset() {
        nextGen++;
        pending = null;
    }

    /** Cancels a queued session request owned by {@code ownerSlot} on unload or quarantine. */
    static synchronized void cancelSlot(int ownerSlot) {
        if (pending != null && pending.ownerSlot() == ownerSlot) {
            nextGen++;
            pending = null;
        }
    }

    static synchronized boolean hasPending() {
        return pending != null;
    }

    static synchronized PendingRequest reserve(
        int ownerSlot,
        int action,
        String address,
        Object requestedIn,
        Mc264Adapter adapter,
        HostCoreRuntime runtime
    ) {
        if (pending != null) {
            return null;
        }
        PendingRequest req = new PendingRequest(
            ++nextGen,
            ownerSlot,
            action,
            address,
            requestedIn != null ? new WeakReference<>(requestedIn) : null,
            requestedIn != null,
            adapter,
            runtime
        );
        pending = req;
        return req;
    }

    static synchronized boolean claim(PendingRequest req) {
        if (req == null || pending != req || req.gen() != nextGen) {
            return false;
        }
        pending = null;
        return true;
    }

    /**
     * Validates and schedules at most one deferred session request onto the client thread.
     * {@link Minecraft#schedule} always appends to the event loop queue rather than running inline,
     * so teardown never runs mid-dispatch, mid-render, or while native locks are held.
     */
    static void handle(Minecraft mc, Mc264Adapter ad, HostCoreRuntime rt, int ownerSlot, int action, String address) {
        if (mc == null || ad == null || rt == null || !mc.isSameThread()
            || rt.isDedicatedServer() || !rt.isInitialized() || rt.isShutdown()
            || Mc264Adapter.active() != ad || mc.gui == null || mc.getWindow() == null) {
            return;
        }
        if (ownerSlot < 0 || ownerSlot >= ClientMediaCodec.MAX_MOD_SLOTS
            || !ScreenMetaCodec.isValidClientSession(action, address)) {
            refuse(rt, "Invalid session request");
            return;
        }
        if ((rt.activeCapsMask() & REQUIRED_CAPS) != REQUIRED_CAPS) {
            refuse(rt, "Required capabilities are not active");
            return;
        }
        if (isProtectedScreen(mc.gui.screen(), ad.isBuiltinMarrowScreenOpen())) {
            refuse(rt, "A protected screen is open");
            return;
        }
        Object requestedIn = session(mc);
        if (action == ScreenMetaCodec.SESSION_DISCONNECT && requestedIn == null) {
            refuse(rt, "No active session to disconnect");
            return;
        }
        PendingRequest req = reserve(ownerSlot, action, address, requestedIn, ad, rt);
        if (req == null) {
            refuse(rt, "Another session request is still queued");
            return;
        }
        mc.schedule(() -> runPending(mc, req));
    }

    private static void runPending(Minecraft mc, PendingRequest req) {
        if (mc == null || !mc.isSameThread() || !claim(req)) {
            return;
        }
        Mc264Adapter ad = req.adapter();
        HostCoreRuntime rt = req.runtime();
        if (ad == null || rt == null || Mc264Adapter.active() != ad
            || rt.isDedicatedServer() || !rt.isInitialized() || rt.isShutdown()) {
            return;
        }
        if (rt.isInNativeDispatch()) {
            refuse(rt, "Cannot run session request during native dispatch");
            return;
        }
        if (mc.gui == null || mc.getWindow() == null || !mc.isRunning()) {
            return;
        }
        if ((rt.activeCapsMask() & REQUIRED_CAPS) != REQUIRED_CAPS) {
            refuse(rt, "Required capabilities are no longer active");
            return;
        }
        if (!isSlotActiveInModListJson(rt.queryBytes(HostAbi.QUERY_MOD_LIST_JSON, 0L), req.ownerSlot())) {
            refuse(rt, "Calling mod slot is disabled, quarantined, or unavailable");
            return;
        }
        if (!ScreenMetaCodec.isValidClientSession(req.action(), req.address())) {
            refuse(rt, "Invalid session request");
            return;
        }
        if (isProtectedScreen(mc.gui.screen(), ad.isBuiltinMarrowScreenOpen())) {
            refuse(rt, "A protected screen is open");
            return;
        }
        switch (req.action()) {
            case ScreenMetaCodec.SESSION_CONNECT -> connect(mc, rt, req.address());
            case ScreenMetaCodec.SESSION_DISCONNECT -> {
                Object expected = req.hadSession() && req.sessionRef() != null ? req.sessionRef().get() : null;
                Object current = session(mc);
                // Never leave a session or connection attempt that started after the request was queued.
                if (expected != null && current == expected) {
                    disconnect(mc);
                }
            }
            case ScreenMetaCodec.SESSION_QUIT -> quit(mc, rt);
            default -> { }
        }
    }

    /**
     * Returns {@code true} when {@code screen} is a protected consent, confirmation, warning,
     * error, reporting, Realms, or built-in Marrow screen. Mod-owned {@link MarrowScreen}s are allowed.
     */
    static boolean isProtectedScreen(Screen screen, boolean builtinMarrowOpen) {
        return screen != null && isProtectedScreen(screen.getClass(), builtinMarrowOpen);
    }

    static boolean isProtectedScreen(Class<?> screen, boolean builtinMarrowOpen) {
        return screen != null && !Mc264HudPhases.canSuppressOverlay(screen, builtinMarrowOpen);
    }

    /**
     * Parses a {@link HostAbi#QUERY_MOD_LIST_JSON} snapshot and returns {@code true} only when
     * {@code ownerSlot} is registered with a non-empty ID, {@code enabled == true}, and
     * {@code quarantined == false}. Fails closed on missing, malformed, or duplicate-inactive entries.
     */
    static boolean isSlotActiveInModListJson(byte[] raw, int ownerSlot) {
        if (ownerSlot < 0 || ownerSlot >= ClientMediaCodec.MAX_MOD_SLOTS || raw == null || raw.length == 0) {
            return false;
        }
        try {
            JsonElement root = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
            if (!root.isJsonArray()) {
                return false;
            }
            boolean found = false;
            for (JsonElement item : root.getAsJsonArray()) {
                if (!item.isJsonObject()) {
                    continue;
                }
                JsonObject obj = item.getAsJsonObject();
                JsonElement slotEl = obj.get("slot");
                if (slotEl == null || !slotEl.isJsonPrimitive() || !slotEl.getAsJsonPrimitive().isNumber()) {
                    continue;
                }
                if (slotEl.getAsInt() != ownerSlot) {
                    continue;
                }
                JsonElement idEl = obj.get("id");
                JsonElement enEl = obj.get("enabled");
                JsonElement qEl = obj.get("quarantined");
                if (idEl == null || !idEl.isJsonPrimitive() || !idEl.getAsJsonPrimitive().isString()
                    || idEl.getAsString().isEmpty()
                    || enEl == null || !enEl.isJsonPrimitive() || !enEl.getAsJsonPrimitive().isBoolean()
                    || qEl == null || !qEl.isJsonPrimitive() || !qEl.getAsJsonPrimitive().isBoolean()) {
                    return false;
                }
                if (!enEl.getAsBoolean() || qEl.getAsBoolean()) {
                    return false;
                }
                found = true;
            }
            return found;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Pure precondition gate for {@link ScreenMetaCodec#SESSION_CONNECT}. */
    static boolean canConnectState(
        boolean isDemo,
        boolean allowsMultiplayer,
        boolean isNameBanned,
        boolean hasOptions,
        boolean onboardAccessibility,
        boolean hasLevel,
        boolean hasConnection,
        boolean hasSingleplayerServer,
        boolean isLocalServer,
        boolean hasCurrentServer,
        boolean hasOverlay,
        boolean isConnectingScreen
    ) {
        return !isDemo
            && allowsMultiplayer
            && !isNameBanned
            && hasOptions
            && !onboardAccessibility
            && !hasLevel
            && !hasConnection
            && !hasSingleplayerServer
            && !isLocalServer
            && !hasCurrentServer
            && !hasOverlay
            && !isConnectingScreen;
    }

    /**
     * Strictly validates {@code address} as a plain ASCII {@code host} or {@code host:port}
     * (no userinfo, scheme, path, fragment, or 26.4.1 {@code QueryProperties}) and parses it via
     * vanilla's {@link ServerAddress}.
     */
    static ServerAddress parseValidAddress(String address) {
        if (!ScreenMetaCodec.isValidSessionAddress(address) || !ServerAddress.isValidAddress(address)) {
            return null;
        }
        ServerAddress parsed = ServerAddress.parseString(address);
        if (parsed == null || parsed.getHost().isEmpty() || !parsed.getProperties().isEmpty()) {
            return null;
        }
        int port = parsed.getPort();
        if (port < 1 || port > 65_535) {
            return null;
        }
        return parsed;
    }

    /**
     * Builds a fresh, non-persisted {@link ServerData} with {@link ServerData.Type#OTHER} and
     * {@link ServerData.ServerPackStatus#PROMPT}. Never reads or mutates {@code servers.dat}, so a
     * mod-initiated connect can never inherit {@code ENABLED} resource packs or saved consent.
     */
    static ServerData freshServerData(String address) {
        ServerData data = new ServerData(address, address, ServerData.Type.OTHER);
        data.setResourcePackStatus(ServerData.ServerPackStatus.PROMPT);
        return data;
    }

    /** Identifies the active session: its network connection, client level, or active {@link ConnectScreen}. */
    private static Object session(Minecraft mc) {
        if (mc.getConnection() != null) {
            return mc.getConnection().getConnection();
        }
        if (mc.level != null) {
            return mc.level;
        }
        return mc.gui.screen() instanceof ConnectScreen connecting ? connecting : null;
    }

    private static void connect(Minecraft mc, HostCoreRuntime rt, String address) {
        Screen current = mc.gui.screen();
        boolean hasOverlay = mc.gui.overlay() != null;
        // Minecraft.allowsMultiplayer() in 26.4.1 also checks SERVERS_ALLOWED, multiplayerBan() == null,
        // and !isNameBanned(). isDemo() and onboardAccessibility are checked separately like TitleScreen.
        boolean stateOk = canConnectState(
            mc.isDemo(),
            mc.allowsMultiplayer(),
            mc.isNameBanned(),
            mc.options != null,
            mc.options != null && mc.options.onboardAccessibility,
            mc.level != null,
            mc.getConnection() != null,
            mc.hasSingleplayerServer(),
            mc.isLocalServer(),
            mc.getCurrentServer() != null,
            hasOverlay,
            Mc264PackSyncClient.isActiveConnectingScreen(current, hasOverlay)
        );
        if (!stateOk) {
            refuse(rt, "Cannot connect: multiplayer is unavailable or a session is already active");
            return;
        }
        ServerAddress parsed = parseValidAddress(address);
        if (parsed == null) {
            refuse(rt, "Cannot connect: invalid server address");
            return;
        }
        if (Mc264ScreenHooks.isHeadless(rt)) {
            rt.diagnostics().info("HOST_ACTION_HEADLESS", "client_session=connect address=" + address);
            return;
        }
        if (!mc.options.skipMultiplayerWarning) {
            mc.gui.setScreen(new SafetyScreen(new TitleScreen()));
            refuse(rt, "Cannot connect: multiplayer safety warning has not been accepted");
            return;
        }
        // Always use a fresh TitleScreen parent, non-persisted PROMPT ServerData, and null TransferState.
        ConnectScreen.startConnecting(new TitleScreen(), mc, parsed, freshServerData(address), false, null);
    }

    private static void disconnect(Minecraft mc) {
        Screen current = mc.gui.screen();
        if (current instanceof ConnectScreen) {
            for (GuiEventListener child : current.children()) {
                if (child instanceof Button button
                    && button.active
                    && CommonComponents.GUI_CANCEL.equals(button.getMessage())) {
                    button.onPress(new KeyEvent(0, 0, 0, false));
                    return;
                }
            }
            return;
        }
        if (mc.level != null || mc.getConnection() != null) {
            ReportingContext reporting = mc.getReportingContext();
            Runnable leave = () -> mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
            if (reporting != null) {
                reporting.draftReportHandled(mc, current, leave, true, Report::isUnreportableLater);
            } else {
                leave.run();
            }
        }
    }

    private static void quit(Minecraft mc, HostCoreRuntime rt) {
        if (Mc264ScreenHooks.isHeadless(rt)) {
            rt.diagnostics().info("HOST_ACTION_HEADLESS", "client_session=quit");
            return;
        }
        // Minecraft.stop() ends Minecraft.run(); Main then calls exitWorldAndClose(), which disconnects
        // and waits for any active IntegratedServer to halt and save before closing.
        mc.stop();
    }

    private static void refuse(HostCoreRuntime rt, String reason) {
        rt.diagnostics().warn("CLIENT_SESSION_REFUSED", reason);
    }
}
