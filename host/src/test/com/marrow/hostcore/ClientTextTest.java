package com.marrow.hostcore;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Chat lines and clipboard writes from the client command ring, and that the {@code 26.4.1} adapter hands them to the
 * game.
 */
public final class ClientTextTest {
    private static int checks;

    private ClientTextTest() {}

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError("FAIL: " + what);
        }
        checks++;
    }

    private static final class Recorder implements ClientText.Game {
        final List<String> calls = new ArrayList<>();
        boolean connected = true;

        @Override
        public boolean connected() {
            return connected;
        }

        @Override
        public void chat(String message) {
            calls.add("chat:" + message);
        }

        @Override
        public void command(String command) {
            calls.add("command:" + command);
        }

        @Override
        public void clipboard(String text) {
            calls.add("clipboard:" + text);
        }
    }

    private static boolean deliver(Recorder game, int opcode, int flags, byte[] payload) {
        return ClientText.deliver(opcode, flags, payload, 0, payload.length, game, new HostDiagRing());
    }

    private static List<String> say(String text) {
        Recorder game = new Recorder();
        check(deliver(game, HostAbi.CMD_CHAT, 0, text.getBytes(StandardCharsets.UTF_8)), "chat handled: " + text);
        return game.calls;
    }

    private static void testChat() {
        check(say("hello").equals(List.of("chat:hello")), "a line is chat");
        check(say("  two   words  ").equals(List.of("chat:two words")), "spaces are collapsed as in the chat box");
        check(say("a\u00a0\u3000b").equals(List.of("chat:a b")), "other spaces too");
        check(say("/time set day").equals(List.of("command:time set day")), "a leading slash is a command");
        check(say("  /help").equals(List.of("command:help")), "after trimming");
        check(say("a /b").equals(List.of("chat:a /b")), "a slash further in is chat");
        check(say("").isEmpty(), "nothing");
        check(say("   ").isEmpty(), "only spaces");
        check(say(" / ").isEmpty(), "a slash alone");
        check(say("\u00a7cred").isEmpty(), "the section sign would disconnect the player");
        check(say("a\u007f").isEmpty(), "so would DEL");

        Recorder offline = new Recorder();
        offline.connected = false;
        HostDiagRing diag = new HostDiagRing();
        byte[] hi = "hi".getBytes(StandardCharsets.UTF_8);
        check(ClientText.deliver(HostAbi.CMD_CHAT, 0, hi, 0, hi.length, offline, diag), "handled without connection");
        check(offline.calls.isEmpty(), "and not sent");
        check(diag.problemsJson(8).contains("CHAT_NOT_CONNECTED"), "but said so");

        Recorder other = new Recorder();
        check(!deliver(other, HostAbi.CMD_CHAT, 1, hi), "a flagged line is not the player's");
        check(other.calls.isEmpty(), "and is not sent");

        byte[] framed = "xxhixx".getBytes(StandardCharsets.UTF_8);
        Recorder slice = new Recorder();
        ClientText.deliver(HostAbi.CMD_CHAT, 0, framed, 2, 2, slice, diag);
        check(slice.calls.equals(List.of("chat:hi")), "offset and length are kept to");
        check(!ClientText.deliver(HostAbi.CMD_CHAT, 0, framed, 4, 4, slice, diag), "a range outside is refused");
    }

    private static void testClipboard() {
        Recorder game = new Recorder();
        check(deliver(game, HostAbi.CMD_CLIPBOARD, 0, new byte[] {1, 0, 0, 0, 'h', 'i'}), "write handled");
        check(deliver(game, HostAbi.CMD_CLIPBOARD, 0, new byte[] {1, 0, 0, 0}), "empty write handled");
        check(game.calls.equals(List.of("clipboard:hi", "clipboard:")), "text reaches the clipboard");
        check(!deliver(game, HostAbi.CMD_CLIPBOARD, 0, new byte[] {2, 0, 0, 0, 'h'}), "typed text is not a write");
        check(!deliver(game, HostAbi.CMD_CLIPBOARD, 0, new byte[] {1, 0}), "too short");
        check(game.calls.size() == 2, "nothing more");
        check(!deliver(game, HostAbi.CMD_INPUT_WRITE, 0, new byte[] {1}), "other opcodes are left alone");
    }

    /** The adapter is only compiled when the game's jars are at hand. */
    private static void testAdapterCallsTheGame() throws IOException {
        Path dir = Path.of("host", "build", "core-classes-agent", "com", "marrow", "mc264");
        if (!Files.isDirectory(dir)) {
            System.out.println("[ClientTextTest] SKIPPED adapter check: com.marrow.mc264 was not compiled");
            return;
        }
        Set<String> calls = new HashSet<>();
        try (DirectoryStream<Path> classes = Files.newDirectoryStream(dir, "Mc264Adapter*.class")) {
            for (Path file : classes) {
                for (MethodModel method : ClassFile.of().parse(Files.readAllBytes(file)).methods()) {
                    method.code().ifPresent(code -> {
                        for (CodeElement element : code) {
                            if (element instanceof InvokeInstruction call) {
                                calls.add(call.owner().asInternalName() + "." + call.name().stringValue());
                            }
                        }
                    });
                }
            }
        }
        for (String needed : List.of(
            "com/marrow/hostcore/ClientText.deliver",
            "net/minecraft/client/multiplayer/ClientPacketListener.sendChat",
            "net/minecraft/client/multiplayer/ClientPacketListener.sendCommand",
            "net/minecraft/client/KeyboardHandler.setClipboard"
        )) {
            check(calls.contains(needed), "Mc264Adapter calls " + needed);
        }
        check(calls.contains("com/marrow/mc264/Mc264ItemComponents.setClientTextHandler"),
            "Mc264Adapter wires Mc264ItemComponents.setClientTextHandler");

        // Security and zero-reflection bytecode audit for Ui.client_text (Mc264ClientText).
        Set<String> ctCalls = new HashSet<>();
        Set<String> ctUserRefs = new HashSet<>();
        int ctClassCount = 0;
        try (DirectoryStream<Path> classes = Files.newDirectoryStream(dir, "Mc264ClientText*.class")) {
            for (Path file : classes) {
                ctClassCount++;
                for (MethodModel method : ClassFile.of().parse(Files.readAllBytes(file)).methods()) {
                    method.code().ifPresent(code -> {
                        for (CodeElement element : code) {
                            if (element instanceof InvokeInstruction call) {
                                String owner = call.owner().asInternalName();
                                String name = call.name().stringValue();
                                ctCalls.add(owner + "." + name);
                                if ("net/minecraft/client/User".equals(owner)) {
                                    ctUserRefs.add(name);
                                }
                            } else if (element instanceof java.lang.classfile.instruction.FieldInstruction fi) {
                                if ("net/minecraft/client/User".equals(fi.owner().asInternalName())) {
                                    ctUserRefs.add("field:" + fi.name().stringValue());
                                }
                            }
                        }
                    });
                }
            }
        }
        check(ctClassCount >= 2, "Mc264ClientText classes compiled");
        check(ctUserRefs.equals(Set.of("getName", "getProfileId")),
            "Mc264ClientText touches strictly User.getName and User.getProfileId, got " + ctUserRefs);
        for (String forbidden : List.of(
            "net/minecraft/client/User.getAccessToken",
            "net/minecraft/client/User.getXuid",
            "net/minecraft/client/User.getClientId",
            "net/minecraft/client/User.getSessionId",
            "net/minecraft/network/chat/Style.getClickEvent",
            "net/minecraft/network/chat/Style.getHoverEvent",
            "net/minecraft/network/chat/Style.getInsertion",
            "net/minecraft/client/gui/components/ChatComponent.deleteMessage",
            "net/minecraft/client/gui/components/ChatComponent.clearMessages"
        )) {
            check(!ctCalls.contains(forbidden), "Mc264ClientText never calls " + forbidden);
        }
        for (String call : ctCalls) {
            check(!call.startsWith("java/lang/reflect/")
                && !call.startsWith("java/lang/invoke/MethodHandles")
                && !call.startsWith("java/lang/Class.getDeclared")
                && !call.equals("java/lang/Class.forName")
                && !call.equals("java/lang/Class.getMethod")
                && !call.equals("java/lang/Class.getField"),
                "Mc264ClientText uses zero reflection: " + call);
            check(!call.startsWith("net/minecraft/client/multiplayer/chat/ChatLog")
                && !call.startsWith("net/minecraft/client/multiplayer/chat/report/"),
                "Mc264ClientText never touches ChatLog or abuse reporting: " + call);
        }
        check(ctCalls.contains("net/minecraft/client/gui/components/ChatComponent.setVisibleMessageFilter"),
            "Mc264ClientText narrows ChatComponent.setVisibleMessageFilter");
        check(ctCalls.contains("com/marrow/mc264/TextDisplayAccess.marrow$getText"),
            "Mc264ClientText reads Display.TextDisplay via TextDisplayAccess.marrow$getText");
        check(ctCalls.contains("com/marrow/mc264/Mc264TooltipBridge.styledHoverNameSuppressed"),
            "Mc264ClientText reads item hover names with tooltip hooks suppressed");

        // Mc264TooltipBridge.resolve must guard against active native dispatch so upcalls never poison nameCache.
        Path tbClass = dir.resolve("Mc264TooltipBridge.class");
        boolean resolveGuardsDispatch = false;
        for (MethodModel method : ClassFile.of().parse(Files.readAllBytes(tbClass)).methods()) {
            if ("resolve".equals(method.methodName().stringValue()) && method.code().isPresent()) {
                for (CodeElement element : method.code().get()) {
                    if (element instanceof InvokeInstruction call
                        && "com/marrow/mc264/Mc264TooltipBridge".equals(call.owner().asInternalName())
                        && "isRuntimeDispatchActive".equals(call.name().stringValue())) {
                        resolveGuardsDispatch = true;
                    }
                }
            }
        }
        check(resolveGuardsDispatch, "Mc264TooltipBridge.resolve checks isRuntimeDispatchActive");

        // Security and zero-reflection bytecode audit for Ui.client_session (Mc264ClientSession).
        Set<String> sessionCalls = new HashSet<>();
        Set<String> sessionFieldReads = new HashSet<>();
        Set<String> sessionFieldWrites = new HashSet<>();
        int sessionClassCount = 0;
        try (DirectoryStream<Path> classes = Files.newDirectoryStream(dir, "Mc264ClientSession*.class")) {
            for (Path file : classes) {
                sessionClassCount++;
                for (MethodModel method : ClassFile.of().parse(Files.readAllBytes(file)).methods()) {
                    method.code().ifPresent(code -> {
                        for (CodeElement element : code) {
                            if (element instanceof InvokeInstruction call) {
                                sessionCalls.add(call.owner().asInternalName() + "." + call.name().stringValue());
                            } else if (element instanceof java.lang.classfile.instruction.FieldInstruction fi) {
                                String ref = fi.owner().asInternalName() + "." + fi.name().stringValue();
                                if (fi.opcode() == java.lang.classfile.Opcode.PUTFIELD
                                    || fi.opcode() == java.lang.classfile.Opcode.PUTSTATIC) {
                                    sessionFieldWrites.add(ref);
                                } else {
                                    sessionFieldReads.add(ref);
                                }
                            }
                        }
                    });
                }
            }
        }
        check(sessionClassCount >= 1, "Mc264ClientSession class compiled");
        for (String required : List.of(
            "net/minecraft/client/gui/screens/ConnectScreen.startConnecting",
            "net/minecraft/client/gui/screens/multiplayer/SafetyScreen.<init>",
            "net/minecraft/client/multiplayer/resolver/ServerAddress.isValidAddress",
            "net/minecraft/client/multiplayer/resolver/ServerAddress.parseString",
            "net/minecraft/client/multiplayer/ServerData.setResourcePackStatus",
            "net/minecraft/client/Minecraft.allowsMultiplayer",
            "net/minecraft/client/Minecraft.isDemo",
            "net/minecraft/client/Minecraft.isNameBanned",
            "net/minecraft/client/Minecraft.isSameThread",
            "net/minecraft/client/Minecraft.schedule",
            "net/minecraft/client/Minecraft.disconnectFromWorld",
            "net/minecraft/client/Minecraft.stop",
            "com/marrow/hostcore/HostCoreRuntime.isInNativeDispatch",
            "com/marrow/mc264/Mc264HudPhases.canSuppressOverlay"
        )) {
            check(sessionCalls.contains(required), "Mc264ClientSession calls " + required);
        }
        check(sessionFieldReads.contains("net/minecraft/client/multiplayer/ServerData$ServerPackStatus.PROMPT"),
            "Mc264ClientSession sets ServerPackStatus.PROMPT");
        check(sessionFieldReads.contains("net/minecraft/client/multiplayer/ServerData$Type.OTHER"),
            "Mc264ClientSession uses ServerData.Type.OTHER");
        check(!sessionFieldReads.contains("net/minecraft/client/multiplayer/ServerData$ServerPackStatus.ENABLED")
            && !sessionFieldWrites.contains("net/minecraft/client/multiplayer/ServerData$ServerPackStatus.ENABLED"),
            "Mc264ClientSession never references ServerPackStatus.ENABLED");
        check(!sessionFieldReads.contains("net/minecraft/client/multiplayer/ServerData$ServerPackStatus.DISABLED"),
            "Mc264ClientSession never references ServerPackStatus.DISABLED");
        check(sessionFieldReads.contains("net/minecraft/client/Options.skipMultiplayerWarning"),
            "Mc264ClientSession checks Options.skipMultiplayerWarning");
        for (String ref : sessionFieldWrites) {
            check(!ref.startsWith("net/minecraft/client/Options."),
                "Mc264ClientSession never mutates Options fields: " + ref);
            check(!ref.startsWith("net/minecraft/client/multiplayer/ServerList."),
                "Mc264ClientSession never mutates ServerList: " + ref);
        }
        for (String ref : sessionFieldReads) {
            check(!ref.startsWith("net/minecraft/client/multiplayer/ServerList."),
                "Mc264ClientSession never reads ServerList: " + ref);
            if (ref.startsWith("net/minecraft/client/Options.")) {
                check(ref.equals("net/minecraft/client/Options.skipMultiplayerWarning")
                    || ref.equals("net/minecraft/client/Options.onboardAccessibility"),
                    "Mc264ClientSession reads only safety/onboarding Options fields: " + ref);
            }
        }
        for (String forbidden : List.of(
            "java/lang/System.exit",
            "java/lang/Runtime.exit",
            "java/lang/Runtime.halt",
            "java/lang/Runtime.getRuntime",
            "net/minecraft/client/Minecraft.exitWorldAndClose",
            "net/minecraft/client/Minecraft.destroy",
            "net/minecraft/client/Minecraft.close",
            "net/minecraft/client/Minecraft.crash",
            "net/minecraft/client/Minecraft.getUser",
            "net/minecraft/client/User.getAccessToken",
            "net/minecraft/client/User.getXuid",
            "net/minecraft/client/User.getClientId",
            "net/minecraft/client/User.getSessionId",
            "net/minecraft/client/Options.save",
            "net/minecraft/client/Options.load"
        )) {
            check(!sessionCalls.contains(forbidden), "Mc264ClientSession never calls " + forbidden);
        }
        for (String call : sessionCalls) {
            check(!call.startsWith("java/lang/reflect/")
                && !call.startsWith("java/lang/invoke/MethodHandles")
                && !call.startsWith("java/lang/ProcessBuilder.")
                && !call.startsWith("java/lang/Class.getDeclared")
                && !call.equals("java/lang/Class.forName")
                && !call.equals("java/lang/Class.getMethod")
                && !call.equals("java/lang/Class.getField")
                && !call.startsWith("net/minecraft/client/multiplayer/ServerList."),
                "Mc264ClientSession uses no reflection, process spawn, or ServerList: " + call);
        }

        boolean hooksResetsSession = false;
        for (MethodModel method : ClassFile.of().parse(Files.readAllBytes(dir.resolve("Mc264ScreenHooks.class"))).methods()) {
            if ("reset".equals(method.methodName().stringValue()) && method.code().isPresent()) {
                for (CodeElement element : method.code().get()) {
                    if (element instanceof InvokeInstruction call
                        && "com/marrow/mc264/Mc264ClientSession".equals(call.owner().asInternalName())
                        && "reset".equals(call.name().stringValue())) {
                        hooksResetsSession = true;
                    }
                }
            }
        }
        check(hooksResetsSession, "Mc264ScreenHooks.reset clears Mc264ClientSession");
        check(calls.contains("com/marrow/mc264/Mc264ClientSession.reset"),
            "Mc264Adapter clears Mc264ClientSession on disconnect");

        // Security, allowlist, and zero-reflection bytecode audit for Ui.client_option (Mc264ClientOptions).
        Set<String> optCalls = new HashSet<>();
        Set<String> optFieldRefs = new HashSet<>();
        int optClassCount = 0;
        try (DirectoryStream<Path> classes = Files.newDirectoryStream(dir, "Mc264ClientOptions*.class")) {
            for (Path file : classes) {
                optClassCount++;
                for (MethodModel method : ClassFile.of().parse(Files.readAllBytes(file)).methods()) {
                    method.code().ifPresent(code -> {
                        for (CodeElement element : code) {
                            if (element instanceof InvokeInstruction call) {
                                optCalls.add(call.owner().asInternalName() + "." + call.name().stringValue());
                            } else if (element instanceof java.lang.classfile.instruction.FieldInstruction fi
                                && "net/minecraft/client/Options".equals(fi.owner().asInternalName())) {
                                optFieldRefs.add(fi.name().stringValue());
                            }
                        }
                    });
                }
            }
        }
        check(optClassCount >= 1, "Mc264ClientOptions class compiled");
        check(optFieldRefs.isEmpty(), "Mc264ClientOptions never accesses raw Options fields, got " + optFieldRefs);
        for (String forbidden : List.of(
            "processOptions", "processDumpedOptions", "save", "load", "updateResourcePacks",
            "chatLinksPrompt", "chatLinks", "onlyShowSecureChat", "allowServerListing",
            "hideMatchedNames", "operatorItemsTab", "realmsNotifications", "allowCursorChanges",
            "soundDevice", "sharePresence", "inGameNotification", "quitShortcuts",
            "preferredGraphicsBackend", "preferDXGIPresent", "saveChatDrafts",
            "telemetryOptInExtra", "debugGuiScale"
        )) {
            check(!optCalls.contains("net/minecraft/client/Options." + forbidden),
                "Mc264ClientOptions never calls Options." + forbidden);
        }
        for (String call : optCalls) {
            check(!call.startsWith("java/lang/reflect/")
                && !call.startsWith("java/lang/invoke/MethodHandles")
                && !call.startsWith("java/lang/Class.getDeclared")
                && !call.equals("java/lang/Class.forName")
                && !call.equals("java/lang/Class.getMethod")
                && !call.equals("java/lang/Class.getField"),
                "Mc264ClientOptions uses zero reflection: " + call);
        }
        check(optCalls.contains("net/minecraft/client/OptionInstance$ValueSet.validateValue"),
            "Mc264ClientOptions validates writes via ValueSet.validateValue");
        check(optCalls.contains("net/minecraft/client/Options.broadcastOptions"),
            "Mc264ClientOptions calls Options.broadcastOptions for synced options");
    }

    private static void testStyledClientTextConstants() {
        check(HostQueryCodec.OP_CLIENT_TEXT == 44, "OP_CLIENT_TEXT == 44");
        check(HostQueryCodec.OP_HIDE_CLIENT_MESSAGE == 45, "OP_HIDE_CLIENT_MESSAGE == 45");
        check(HostQueryCodec.OP_SCOREBOARD == 46, "OP_SCOREBOARD == 46");
        check(HostQueryCodec.OP_CLIENT_OPTION == 47, "OP_CLIENT_OPTION == 47");
        check(HostQueryCodec.CLIENT_TEXT_REQ_BYTES == 16, "CLIENT_TEXT_REQ_BYTES == 16");
        check(HostQueryCodec.CLIENT_TEXT_MAX_BYTES == 65_532, "CLIENT_TEXT_MAX_BYTES == 65532");
        check(4 + HostQueryCodec.CLIENT_TEXT_MAX_BYTES <= HostQueryCodec.MAX_BUFFER_BYTES,
            "4 + CLIENT_TEXT_MAX_BYTES fits inside HostQueryCodec.MAX_BUFFER_BYTES");
    }

    public static void main(String[] args) throws IOException {
        testChat();
        testClipboard();
        testStyledClientTextConstants();
        testAdapterCallsTheGame();
        System.out.println("[ClientTextTest] PASS (" + checks + " checks)");
    }
}
