package org.telegram.messenger;

/** Optional chunk tuning inside the upstream byte budget, not a server-limit override. */
public final class RovegramDownloadPolicy {
    public static final int NORMAL = 0;
    public static final int FAST = 1;
    public static final int EXTREME = 2;
    private static final int MIB = 1024 * 1024;

    private RovegramDownloadPolicy() {}

    public static int chunkSize(int mode, long fileSize, int upstreamChunk, boolean resuming) {
        // Retain old range alignment on disk. Never retune an existing partial file.
        if (resuming || fileSize < 10L * MIB || mode < FAST || mode > EXTREME) {
            return upstreamChunk;
        }
        return Math.max(upstreamChunk, mode == FAST ? MIB / 2 : MIB);
    }
}
