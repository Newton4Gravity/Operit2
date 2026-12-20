type SessionRequest =
    | { action: "acquire_family" | "release_family"; sessionName: string; chatId?: string | null }
    | { action: "track"; sessionId: string; sessionName: string; chatId?: string | null }
    | { action: "acquire_session" | "release_session" | "forget"; sessionId: string; chatId?: string | null }
    | { action: "acquire_pin" | "release_pin"; sessionId: string; chatId: string | null };

interface ManagedSession {
    sessionName: string;
    lastUsed: number;
    users: number;
    wasRunning: boolean;
    reportedError: boolean;
    revision: number;
    ownerChatId?: string | null;
    probe?: Promise<void>;
    closing?: Promise<void>;
}

interface PinEntry {
    sessionId: string;
    chatId: string;
    lastUsed: number;
    acquiredAt: number;
    /** Retry deadline for a pin whose host close failed; the reaper retries before the full TTL. */
    nextCleanupAt?: number;
}

const IDLE_TIMEOUT_MS = 10 * 60 * 1000;
/** Bounded TTL for orphaned pins left behind by crashes; the reaper releases them so idle sessions can be reclaimed. */
const PIN_TTL_MS = 24 * 60 * 60 * 1000;
const sessions = new Map<string, ManagedSession>();
const families = new Map<string, number>();
/** Interactive pins keyed by (chatId, sessionId); pins protect terminal_open sessions from the idle sweeper. */
const pins = new Map<string, PinEntry>();

function pinKey(chatId: string, sessionId: string): string {
    return `${chatId}::${sessionId}`;
}

/** Routes all tool runtimes to the container's single session owner. */
export async function manageSessions(request: SessionRequest): Promise<void> {
    await ToolPkg.ipc.call("super_admin.sessions", request, { targetRuntime: "main" });
}

/** Records only sessions actually acquired by this plugin and activity directed at those sessions. */
export async function receiveSessionRequest(request: SessionRequest): Promise<void> {
    const now = Date.now();
    switch (request.action) {
        case "acquire_family":
        case "release_family": {
            const change = request.action === "acquire_family" ? 1 : -1;
            const count = (families.get(request.sessionName) ?? 0) + change;
            if (count < 0) throw new Error("Terminal family lease is unbalanced");
            if (count === 0) families.delete(request.sessionName);
            else families.set(request.sessionName, count);
            if (request.action === "acquire_family") {
                // Hold the family before yielding so no new close can overtake this acquisition.
                await Promise.all([...sessions.values()]
                    .filter(session => session.sessionName === request.sessionName && session.closing)
                    .map(session => session.closing));
            }
            return;
        }
        case "track": {
            const existing = sessions.get(request.sessionId);
            if (existing) {
                if (request.chatId && existing.ownerChatId && existing.ownerChatId !== request.chatId) {
                    throw new Error(`Terminal session ${request.sessionId} is owned by another chat`);
                }
                if (!existing.ownerChatId && request.chatId) existing.ownerChatId = request.chatId;
            } else {
                sessions.set(request.sessionId, {
                    sessionName: request.sessionName, lastUsed: now, users: 0,
                    wasRunning: false, reportedError: false, revision: 0,
                    ownerChatId: request.chatId || undefined,
                });
            }
            const session = sessions.get(request.sessionId)!;
            session.users++;
            session.lastUsed = now;
            session.revision++;
            return;
        }
        case "forget":
            sessions.delete(request.sessionId);
            return;
        case "acquire_session":
        case "release_session": {
            const session = sessions.get(request.sessionId);
            if (session === undefined) throw new Error(`Terminal session is not tracked: ${request.sessionId}`);
            if (request.chatId && session.ownerChatId && session.ownerChatId !== request.chatId) {
                throw new Error(`Terminal session ${request.sessionId} is owned by another chat`);
            }
            // Any lease activity (input, screen, close) refreshes the pin so an active
            // interactive session is not reaped by the 24h safety TTL.
            const pin = request.chatId ? pins.get(pinKey(request.chatId, request.sessionId)) : undefined;
            if (pin) pin.lastUsed = now;
            session.users += request.action === "acquire_session" ? 1 : -1;
            if (session.users < 0) throw new Error("Terminal session lease is unbalanced");
            session.lastUsed = now;
            session.revision++;
            if (request.action === "acquire_session") await session.closing;
            return;
        }
        case "acquire_pin": {
            if (!request.chatId) return;
            pins.set(pinKey(request.chatId, request.sessionId), {
                sessionId: request.sessionId, chatId: request.chatId, lastUsed: now, acquiredAt: now,
            });
            return;
        }
        case "release_pin": {
            if (!request.chatId) return;
            pins.delete(pinKey(request.chatId, request.sessionId));
            return;
        }
    }
}

/** Closes a pinned host session and reports whether the host confirmed cleanup. */
async function closePinnedSession(pin: PinEntry): Promise<boolean> {
    try {
        const result = await Tools.System.terminal.close(pin.sessionId);
        if (result && result.success === false) return false;
        return true;
    } catch (error) {
        console.error(`[super_admin] Failed to close pinned terminal ${pin.sessionId}: ${String(error)}`);
        return false;
    }
}

/** Releases every pin held by one chat, closing each host session before dropping local state. */
export async function releasePinsForChat(chatId: string): Promise<void> {
    for (const [key, pin] of [...pins]) {
        if (pin.chatId !== chatId) continue;
        if (await closePinnedSession(pin)) {
            pins.delete(key);
            sessions.delete(pin.sessionId);
            console.log(`[super_admin] Released terminal pin for chat ${chatId}: ${pin.sessionId}`);
        } else {
            pin.nextCleanupAt = Date.now() + 5 * 60 * 1000;
            console.warn(`[super_admin] Keeping pin for chat ${chatId} (${pin.sessionId}) pending close retry`);
        }
    }
}

/** Checks current ownership and leases without holding any asynchronous Host operation. */
function isIdle(sessionId: string, session: ManagedSession): boolean {
    const now = Date.now();
    if (session.lastUsed > now) session.lastUsed = now;
    // A pinned interactive session is held for the chat lifetime and must not be reclaimed as idle.
    if (session.ownerChatId && pins.has(pinKey(session.ownerChatId, sessionId))) return false;
    return sessions.get(sessionId) === session && session.users === 0
        && !families.has(session.sessionName) && now - session.lastUsed >= IDLE_TIMEOUT_MS;
}

/** Revalidates an idle observation and reserves only its own session during atomic Host close. */
async function inspectIdleSession(sessionId: string, session: ManagedSession): Promise<void> {
    try {
        if (!isIdle(sessionId, session)) return;
        const revision = session.revision;
        const screen = await Tools.System.terminal.screen(sessionId);
        if (revision !== session.revision || !isIdle(sessionId, session)) return;
        if (screen.commandRunning || session.wasRunning) {
            session.lastUsed = Date.now();
            session.wasRunning = screen.commandRunning;
            return;
        }
        let release!: () => void;
        session.closing = new Promise<void>(resolve => { release = resolve; });
        try {
            const result = await Tools.System.terminal.closeIfIdle(sessionId, session.sessionName);
            if (!result.success) throw new Error(result.message);
            if (sessions.get(sessionId) === session) sessions.delete(sessionId);
            console.log(`[super_admin] Closed idle terminal: ${sessionId}`);
        } finally {
            session.closing = undefined;
            release();
        }
    } catch (error) {
        if (!session.reportedError) console.error(`[super_admin] Idle terminal cleanup failed for ${sessionId}: ${String(error)}`);
        session.reportedError = true;
    }
}

/** Probes sessions independently so a suspended Host read cannot block other profiles or leases. */
export async function sweepIdleSessions(): Promise<void> {
    const probes: Promise<void>[] = [];
    for (const [sessionId, session] of sessions) {
        if (!session.probe && isIdle(sessionId, session)) {
            session.probe = inspectIdleSession(sessionId, session).finally(() => { session.probe = undefined; });
        }
        if (session.probe) probes.push(session.probe);
    }
    // Safety reaper: close orphaned pins past their activity TTL, or retry a failed close.
    const now = Date.now();
    for (const [key, pin] of [...pins]) {
        const stale = now - pin.lastUsed >= PIN_TTL_MS;
        const retryDue = pin.nextCleanupAt !== undefined && now >= pin.nextCleanupAt;
        if (!stale && !retryDue) continue;
        if (await closePinnedSession(pin)) {
            pins.delete(key);
            sessions.delete(pin.sessionId);
            console.log(`[super_admin] Reaped terminal pin: ${pin.sessionId} (chat ${pin.chatId})`);
        } else {
            pin.nextCleanupAt = now + 5 * 60 * 1000;
        }
    }
    await Promise.all(probes);
}
