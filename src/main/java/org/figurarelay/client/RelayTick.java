package org.figurarelay.client;

import net.minecraft.client.Minecraft;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.avatar.UserData;
import org.figuramc.figura.avatar.local.CacheAvatarLoader;
import org.figuramc.figura.backend2.NetworkStuff;
import org.figurarelay.util.FiguraAccess;
import org.figurarelay.util.LastHashStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Per-tick relay maintenance. Replaces Figura's backend tick().
 * Invoked from NetworkStuffMixin. Client only.
 */
public class RelayTick {

    private static final List<UUID> SUBSCRIPTIONS = new ArrayList<>();

    public static void tick() {
        RelayUpload.tickRates();
        tickSubscriptions();
        tickPingCounter();
        cacheCheck();
    }

    /** Tracks online players locally (no backend subscribe). */
    private static void tickSubscriptions() {
        var connection = Minecraft.getInstance().getConnection();
        if (connection == null) {
            if (!SUBSCRIPTIONS.isEmpty()) {
                SUBSCRIPTIONS.clear();
            }
            pendingCacheLoad.clear();
            org.figurarelay.client.RelayState.onDisconnect();
            return;
        }

        List<UUID> unsub = new ArrayList<>(SUBSCRIPTIONS);
        for (UUID uuid : connection.getOnlinePlayerIds()) {
            unsub.remove(uuid);
            if (!SUBSCRIPTIONS.contains(uuid)) {
                SUBSCRIPTIONS.add(uuid);
                // Same guard as the old subscribe(): ignore non-v4 UUIDs.
                if (uuid.version() == 4) {
                    FiguraAccess.loadedUsers().computeIfAbsent(uuid, UserData::new);
                }
            }
        }

        for (UUID uuid : unsub) {
            // Player left: drop their avatar fully instead of keeping a ghost
            // that gets re-loaded and ticked forever.
            SUBSCRIPTIONS.remove(uuid);
            org.figuramc.figura.avatar.AvatarManager.clearAvatars(uuid);
            FiguraAccess.fetchedUsers().remove(uuid);
            LastHashStore.remove(uuid);
            pendingCacheLoad.remove(uuid);
            RelayState.clearRequest(uuid);
        }
    }

    private static void tickPingCounter() {
        if (NetworkStuff.lastPing > 0 && FiguraMod.ticks - NetworkStuff.lastPing >= 20)
            NetworkStuff.lastPing = NetworkStuff.pingsSent = NetworkStuff.pingsReceived = 0;
    }

    /**
     * Fallback in case a hash broadcast was missed: load from local cache
     * or re-request avatar data from the server. Runs at most once per
     * second — the original backend only re-fetched on events, a per-tick
     * loop here would re-request avatars that are still loading and keep
     * the client/server busy with a decompress-reparse storm.
     */
    private static final int CACHE_CHECK_INTERVAL = 20;
    private static int cacheCheckTimer = 0;
    // Owners whose cache load has already been scheduled (checkAndLoad appends
    // asynchronously via LocalAvatarLoader + the shared Avatar.tasks queue) —
    // prevents duplicate shells when the queue is drained slower than 1 Hz.
    // Time-based: a scheduled load may silently fail (truncated cache file —
    // CacheAvatarLoader.save is async without an atomic rename), so after a
    // timeout the owner falls through to a server re-request instead of
    // wedging forever.
    private static final Map<UUID, Long> pendingCacheLoad = new HashMap<>();
    private static final long CACHE_LOAD_TIMEOUT_MS = 5000;

    /** Called when a data packet for an owner settled (applied or deduped) — unblocks the cache fallback. */
    public static void cacheLoadSettled(UUID ownerId) {
        pendingCacheLoad.remove(ownerId);
    }

    private static void cacheCheck() {
        if (Minecraft.getInstance().level == null) return;
        if (++cacheCheckTimer < CACHE_CHECK_INTERVAL) return;
        cacheCheckTimer = 0;

        for (Map.Entry<UUID, UserData> entry : FiguraAccess.loadedUsers().entrySet()) {
            UUID ownerId = entry.getKey();
            UserData userData = entry.getValue();

            UUID localId = FiguraMod.getLocalPlayerUUID();
            if (localId != null && ownerId.equals(localId)) continue;

            String lastHash = LastHashStore.get(ownerId);
            if (lastHash == null || lastHash.isEmpty()) continue;

            // Any avatar already in the queue (loaded, still loading, or a
            // bounded broken shell) means this hash was raised before — do not
            // touch the cache. CacheAvatarLoader.checkAndLoad unconditionally
            // appends a NEW Avatar to UserData.avatars, which never gets
            // cleared on this path: for a broken avatar that was +1 shell per
            // second, for a still-loading avatar a duplicate shell per join.
            // Legit reloads go through handleAvatarData -> setAvatar, which
            // clears the queue itself.
            Avatar mainAvatar = userData.getMainAvatar();
            if (mainAvatar != null) {
                pendingCacheLoad.remove(ownerId);
                FiguraAccess.fetchedUsers().add(ownerId);
                continue;
            }

            // Cache load already scheduled — wait for it to land (bounded).
            Long since = pendingCacheLoad.get(ownerId);
            if (since == null) {
                // First attempt: try the local cache. checkAndLoad appends
                // asynchronously; if the file is broken, the load silently
                // fails and produces nothing — the timeout branch handles it.
                pendingCacheLoad.put(ownerId, System.currentTimeMillis());
                if (CacheAvatarLoader.checkAndLoad(lastHash, userData)) {
                    FiguraAccess.fetchedUsers().add(ownerId);
                    continue;
                }
                // No cached file — request immediately.
                pendingCacheLoad.remove(ownerId);
            } else if (System.currentTimeMillis() - since < CACHE_LOAD_TIMEOUT_MS) {
                // Waiting for the scheduled load to land.
                continue;
            } else {
                // Timed out: the scheduled load never produced an avatar, so
                // the cache file is broken — purge it and re-request.
                pendingCacheLoad.remove(ownerId);
                try {
                    java.nio.file.Files.deleteIfExists(
                            org.figuramc.figura.avatar.local.CacheAvatarLoader.getAvatarCacheDirectory()
                                    .resolve(lastHash + ".nbt"));
                    FiguraMod.debug("Deleted broken cache avatar \"{}\"", lastHash);
                } catch (Exception e) {
                    FiguraMod.debug("Failed to delete broken cache avatar \"{}\"", lastHash);
                }
            }
            RelayUpload.getAvatar(userData, ownerId, "", lastHash);
        }
    }
}
