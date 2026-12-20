import { test } from "node:test";
import assert from "node:assert/strict";
import {
    receiveSessionRequest,
    sweepIdleSessions,
    releasePinsForChat,
} from "../src/sessions.ts";

const IDLE_TIMEOUT_MS = 10 * 60 * 1000;
const realDateNow = Date.now;

function setNow(ms: number): void {
    (globalThis as any).Date.now = () => ms;
}
function restoreNow(): void {
    (globalThis as any).Date.now = realDateNow;
}

/** Installs a mock Tools.System.terminal and returns the closeIfIdle/close call logs. */
function stubTerminal(closeIfIdleCalls: string[], closeCalls: string[] = []): void {
    (globalThis as any).Tools = {
        System: {
            terminal: {
                screen: async () => ({ commandRunning: false }),
                closeIfIdle: async (_sessionId: string, _sessionName: string) => {
                    closeIfIdleCalls.push(_sessionId);
                    return { success: true };
                },
                close: async (sessionId: string) => {
                    closeCalls.push(sessionId);
                    return { sessionId, success: true };
                },
            },
        },
    };
}

test("unknown session id errors instead of silently passing through", async () => {
    await assert.rejects(
        receiveSessionRequest({ action: "acquire_session", sessionId: "never-tracked", chatId: "chat-a" }),
        /not tracked/
    );
    await assert.rejects(
        receiveSessionRequest({ action: "release_session", sessionId: "never-tracked", chatId: "chat-a" }),
        /not tracked/
    );
});

test("cross-chat access is denied while same-chat access succeeds", async () => {
    await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
    await assert.rejects(
        receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-b" }),
        /owned by another chat/
    );
    await receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" });
    await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
    await receiveSessionRequest({ action: "forget", sessionId: "s1", chatId: "chat-a" });
    await assert.rejects(
        receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" }),
        /not tracked/
    );
});

test("release_pin removes only the requesting chat's pin", async () => {
    await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
    await receiveSessionRequest({ action: "acquire_pin", sessionId: "s1", chatId: "chat-a" });
    await receiveSessionRequest({ action: "track", sessionId: "s2", sessionName: "fam", chatId: "chat-b" });
    await receiveSessionRequest({ action: "acquire_pin", sessionId: "s2", chatId: "chat-b" });
    await receiveSessionRequest({ action: "release_pin", sessionId: "s1", chatId: "chat-a" });

    // chat-b's pin remains; a third chat cannot use s2.
    await assert.rejects(
        receiveSessionRequest({ action: "acquire_session", sessionId: "s2", chatId: "chat-c" }),
        /owned by another chat/
    );
});

test("releasePinsForChat closes and releases only that chat's pins", async () => {
    const closeCalls: string[] = [];
    stubTerminal([], closeCalls);
    await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
    await receiveSessionRequest({ action: "acquire_pin", sessionId: "s1", chatId: "chat-a" });
    await receiveSessionRequest({ action: "track", sessionId: "s2", sessionName: "fam", chatId: "chat-b" });
    await receiveSessionRequest({ action: "acquire_pin", sessionId: "s2", chatId: "chat-b" });

    await releasePinsForChat("chat-a");

    assert.deepEqual(closeCalls, ["s1"]);
    await assert.rejects(
        receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" }),
        /not tracked/
    );
    await receiveSessionRequest({ action: "acquire_session", sessionId: "s2", chatId: "chat-b" });
    await receiveSessionRequest({ action: "release_session", sessionId: "s2", chatId: "chat-b" });
});

test("a pinned interactive session is not swept as idle", async () => {
    const closeIfIdleCalls: string[] = [];
    stubTerminal(closeIfIdleCalls);
    const now = 1000000000000;
    try {
        setNow(now);
        await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
        await receiveSessionRequest({ action: "acquire_pin", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" }); // users -> 0
        setNow(now + IDLE_TIMEOUT_MS + 60000);
        await sweepIdleSessions();
        assert.deepEqual(closeIfIdleCalls, []);
        await receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
    } finally {
        restoreNow();
    }
});

test("the safety reaper closes and releases stale pins", async () => {
    const closeIfIdleCalls: string[] = [];
    const closeCalls: string[] = [];
    stubTerminal(closeIfIdleCalls, closeCalls);
    const now = 1000000000000;
    try {
        setNow(now);
        await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
        await receiveSessionRequest({ action: "acquire_pin", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" }); // users -> 0
        setNow(now + 25 * 60 * 60 * 1000);
        await sweepIdleSessions();
        assert.deepEqual(closeCalls, ["s1"]);
        await assert.rejects(
            receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" }),
            /not tracked/
        );
    } finally {
        restoreNow();
    }
});

test("the reaper retries a failed host close before dropping a pin", async () => {
    const closeCalls: string[] = [];
    let failClose = true;
    (globalThis as any).Tools = {
        System: {
            terminal: {
                screen: async () => ({ commandRunning: false }),
                closeIfIdle: async () => ({ success: true }),
                close: async (sessionId: string) => {
                    closeCalls.push(sessionId);
                    if (failClose) throw new Error("host busy");
                    return { sessionId, success: true };
                },
            },
        },
    };
    const now = 1000000000000;
    try {
        setNow(now);
        await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
        await receiveSessionRequest({ action: "acquire_pin", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
        setNow(now + 25 * 60 * 60 * 1000);
        await sweepIdleSessions();
        assert.deepEqual(closeCalls, ["s1"]);
        // Still tracked and pinned after a failed close; it must not vanish silently.
        await receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });

        failClose = false;
        setNow(now + 25 * 60 * 60 * 1000 + 10 * 60 * 1000);
        await sweepIdleSessions();
        assert.deepEqual(closeCalls, ["s1", "s1"]);
        await assert.rejects(
            receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" }),
            /not tracked/
        );
    } finally {
        restoreNow();
    }
});

test("activity refreshes a pin so the reaper does not close an active session", async () => {
    const closeCalls: string[] = [];
    stubTerminal([], closeCalls);
    const now = 1000000000000;
    try {
        setNow(now);
        await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
        await receiveSessionRequest({ action: "acquire_pin", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
        // Use the session near the end of the 24h pin TTL; the lease refresh must move lastUsed.
        setNow(now + 25 * 60 * 60 * 1000 - 60 * 1000);
        await receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
        setNow(now + 25 * 60 * 60 * 1000 + 60 * 1000);
        await sweepIdleSessions();
        assert.deepEqual(closeCalls, []);
        await receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
    } finally {
        restoreNow();
    }
});

test("inspectIdleSession keeps running-command sessions open", async () => {
    const closeIfIdleCalls: string[] = [];
    stubTerminal(closeIfIdleCalls);
    const now = 1000000000000;
    try {
        setNow(now);
        await receiveSessionRequest({ action: "track", sessionId: "s1", sessionName: "fam", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" }); // users -> 0
        (globalThis as any).Tools.System.terminal.screen = async () => ({ commandRunning: true });
        setNow(now + IDLE_TIMEOUT_MS + 60000);
        await sweepIdleSessions();
        assert.deepEqual(closeIfIdleCalls, []);
        await receiveSessionRequest({ action: "acquire_session", sessionId: "s1", chatId: "chat-a" });
        await receiveSessionRequest({ action: "release_session", sessionId: "s1", chatId: "chat-a" });
    } finally {
        restoreNow();
    }
});

test("families stay balanced across acquire/release", async () => {
    await receiveSessionRequest({ action: "acquire_family", sessionName: "fam" });
    await receiveSessionRequest({ action: "acquire_family", sessionName: "fam" });
    await receiveSessionRequest({ action: "release_family", sessionName: "fam" });
    await receiveSessionRequest({ action: "release_family", sessionName: "fam" });
    await assert.rejects(
        receiveSessionRequest({ action: "release_family", sessionName: "fam" }),
        /unbalanced/
    );
});
