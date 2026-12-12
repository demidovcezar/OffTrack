import { useEffect, useState } from "react";

declare global {
    interface Window {
        AndroidBridge?: {
            onAppReady?: () => void;
            /** The city's numbers, so the "Ai terminat?" card can say how long until the next ruin. */
            onCityChanged?: (points: number, buildings: number) => void;
        };
    }
}

export type ReelsSession = {
    start: number;
    end: number | null;
    /** A reel opened on purpose: time spent, but no points. Missing in old payloads = false. */
    onPurpose?: boolean;
};

/** Owns all Kotlin <-> React communication for Reels sessions. */
export default function useReelsSessions() {
    const [sessions, setSessions] = useState<ReelsSession[]>([]);

    useEffect(() => {
        function handleSessions(event: Event) {
            const detail = (event as CustomEvent<ReelsSession[]>).detail;
            setSessions(Array.isArray(detail) ? detail : []);
        }

        window.addEventListener("reels-events", handleSessions);
        // The listener must exist before Kotlin pushes the initial payload.
        window.AndroidBridge?.onAppReady?.();

        return () => window.removeEventListener("reels-events", handleSessions);
    }, []);

    return sessions;
}
