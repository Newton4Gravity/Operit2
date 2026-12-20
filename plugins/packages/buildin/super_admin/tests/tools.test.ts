import { test } from "node:test";
import assert from "node:assert/strict";
import {
    terminal_open,
    terminal,
    close,
    get_screen,
    input,
} from "../src/tools.ts";
import { receiveSessionRequest } from "../src/sessions.ts";

const realGetChatId = globalThis.getChatId;

function installMocks(terminal: Record<string, any>, chatId = "chat-a"): void {
    (globalThis as any).ToolPkg = {
        ipc: {
            call: async (_channel: string, payload: any) => {
                if (_channel === "super_admin.sessions") await receiveSessionRequest(payload);
            },
            on: () => () => {},
        },
    };
    (globalThis as any).Tools = { System: { terminal } };
    (globalThis as any).getChatId = () => chatId;
    (globalThis as any).sendIntermediateResult = () => undefined;
}
function restoreGetChatId(): void {
    (globalThis as any).getChatId = realGetChatId;
}

test("terminal_open tracks the session under the chat and pins it", async () => {
    const opened: string[] = [];
    installMocks({
        open: async () => { opened.push("open"); return { sessionId: "t1-s1", rows: 24, cols: 80 }; },
        info: async () => ({ profiles: [{ id: "p1", available: true }], defaultProfileId: "p1" }),
    });
    try {
        const result = await terminal_open({ profileId: "p1" });
        assert.equal(result.sessionId, "t1-s1");
        assert.equal(result.mode, "interactive");
        // The owning chat can use the session.
        await receiveSessionRequest({ action: "acquire_session", sessionId: "t1-s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "t1-s1", chatId: "chat-a" });
        // Another chat cannot.
        await assert.rejects(
            receiveSessionRequest({ action: "acquire_session", sessionId: "t1-s1", chatId: "chat-b" }),
            /owned by another chat/
        );
    } finally {
        restoreGetChatId();
    }
});

test("close rejects an unknown session id", async () => {
    installMocks({ close: async () => ({ success: true }) });
    try {
        await assert.rejects(close({ sessionId: "no-such-session" }), /not tracked/);
    } finally {
        restoreGetChatId();
    }
});

test("close releases the pin and forgets the session on success", async () => {
    const closeCalls: string[] = [];
    installMocks({
        open: async () => ({ sessionId: "t2-s1" }),
        info: async () => ({ profiles: [{ id: "p1", available: true }], defaultProfileId: "p1" }),
        close: async () => { closeCalls.push("close"); return { success: true }; },
    });
    try {
        await terminal_open({});
        await close({ sessionId: "t2-s1" });
        assert.deepEqual(closeCalls, ["close"]);
        // Session is forgotten and pin released: unknown again.
        await assert.rejects(
            receiveSessionRequest({ action: "acquire_session", sessionId: "t2-s1", chatId: "chat-a" }),
            /not tracked/
        );
    } finally {
        restoreGetChatId();
    }
});

test("terminal returns the command result even when cleanup close reports failure", async () => {
    const closeCalls: string[] = [];
    installMocks({
        runStream: async function* () {
            yield { type: "start", sessionId: "t3-s1" };
            yield { type: "completed", result: { sessionId: "t3-s1", output: "hello", exitCode: 0 } };
        },
        close: async () => { closeCalls.push("close"); return { success: false }; },
        info: async () => ({ profiles: [{ id: "p1", available: true }], defaultProfileId: "p1" }),
    });
    try {
        const result = await terminal({ command: "echo hi" });
        assert.equal(result.sessionId, "t3-s1");
        assert.equal(result.exitCode, 0);
        assert.deepEqual(closeCalls, ["close"]);
    } finally {
        restoreGetChatId();
    }
});

test("terminal preserves the original error even when cleanup close throws", async () => {
    installMocks({
        runStream: async function* () {
            yield { type: "start", sessionId: "t4-s1" };
            throw new Error("stream exploded");
        },
        close: async () => { throw new Error("host close died"); },
        info: async () => ({ profiles: [{ id: "p1", available: true }], defaultProfileId: "p1" }),
    });
    try {
        await assert.rejects(terminal({ command: "x" }), /stream exploded/);
    } finally {
        restoreGetChatId();
    }
});

test("input and get_screen reject cross-chat and unknown sessions", async () => {
    installMocks({
        open: async () => ({ sessionId: "t5-s1" }),
        info: async () => ({ profiles: [{ id: "p1", available: true }], defaultProfileId: "p1" }),
        screen: async () => ({ sessionId: "t5-s1", commandRunning: false }),
        input: async () => ({ ok: true }),
    });
    try {
        await terminal_open({});
        // Cross-chat input is denied.
        await assert.rejects(
            input({ sessionId: "t5-s1", input: "hi" }),
            /owned by another chat/
        );
        // Unknown session is denied.
        await assert.rejects(
            get_screen({ sessionId: "no-such-session" }),
            /not tracked/
        );
        // Owning chat succeeds.
        await get_screen({ sessionId: "t5-s1" });
        await input({ sessionId: "t5-s1", input: "hi" });
    } finally {
        restoreGetChatId();
    }
});
