package org.figurarelay.client;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.avatar.AvatarManager;
import org.figuramc.figura.avatar.UserData;
import org.figurarelay.FiguraRelay;
import org.figurarelay.util.FiguraAccess;
import org.figurarelay.util.LastHashStore;

import java.io.ByteArrayInputStream;
import java.util.UUID;

/**
 * Incoming relay packets. Client only (drives Figura objects).
 * Called from the platform receivers on the client thread.
 */
public class RelayHandlers {

    public static void handleAvatarHash(UUID ownerId, String hash) {
        if (!RelayState.isRelayActive()) return;

        if (hash == null || hash.isEmpty()) {
            AvatarManager.clearAvatars(ownerId);
            LastHashStore.remove(ownerId);
            return;
        }

        UserData userData = FiguraAccess.loadedUsers().computeIfAbsent(ownerId, UserData::new);

        String lastHash = LastHashStore.get(ownerId);
        // Same hash as ours and the avatar is already (being) loaded — nothing to do.
        // This is what breaks the old re-request loop: a hash broadcast for an
        // avatar we already have must never trigger another request.
        if (hash.equals(lastHash) && userData.getMainAvatar() != null) return;
        // Otherwise request (rate-limited); if the cooldown ate it, the
        // cacheCheck fallback (1 Hz) retries later.
        RelayState.requestAvatar(ownerId);
    }

    public static void handleAvatarData(UUID ownerId, byte[] nbtBytes) {
        if (!RelayState.isRelayActive()) return;

        try {
            String hash = FiguraRelay.hash(nbtBytes);
            // Dedup: same hash as the one already applied — skip re-parsing and
            // re-creating the Avatar entirely. Without this, a duplicate Data
            // packet (retry, race with cacheCheck) would re-parse the NBT and
            // restart the whole Lua runtime for nothing.
            //
            // The hash alone is not enough: recovery paths (broken cache file
            // purge, wardrobe reload -> clearAvatars) clear the avatar queue
            // but keep LastHashStore. Deduping there would discard the recovery
            // packet forever — so dedup only applies when the avatar is
            // actually standing in the queue. Safe against duplicate packets:
            // setAvatar appends synchronously on the packet thread, so by the
            // time a second packet arrives mainAvatar != null already holds.
            if (hash.equals(LastHashStore.get(ownerId))) {
                UserData ud = FiguraAccess.loadedUsers().get(ownerId);
                if (ud != null && ud.getMainAvatar() != null) {
                    RelayTick.cacheLoadSettled(ownerId);
                    FiguraAccess.fetchedUsers().add(ownerId);
                    return;
                }
                // Hash known but avatar missing (recovery) — fall through and apply.
            }

            ByteArrayInputStream bais = new ByteArrayInputStream(nbtBytes);
            CompoundTag nbt = NbtIo.readCompressed(bais, NbtAccounter.unlimitedHeap());
            bais.close();

            FiguraAccess.loadedUsers().computeIfAbsent(ownerId, UserData::new);
            LastHashStore.set(ownerId, hash);
            // Same as clean backend getAvatar: seed the local cache so the
            // cacheCheck fallback can hit for others' avatars too.
            org.figuramc.figura.avatar.local.CacheAvatarLoader.save(hash, nbt);

            AvatarManager.setAvatar(ownerId, nbt);
            RelayTick.cacheLoadSettled(ownerId);
            FiguraAccess.fetchedUsers().add(ownerId);
        } catch (Exception e) {
            FiguraRelay.LOGGER.error("Relay: failed to load avatar for " + ownerId, e);
        }
    }

    public static void handlePing(UUID ownerId, int pingId, byte[] data, boolean sync) {
        if (!RelayState.isRelayActive()) return;

        Avatar avatar = AvatarManager.getAvatarForPlayer(ownerId);
        if (avatar == null || avatar.luaRuntime == null || avatar.scriptError || !avatar.loaded) return;
        if (avatar.tick == null) return;

        avatar.runPing(pingId, data);

        org.figuramc.figura.backend2.NetworkStuff.pingsReceived++;
        if (org.figuramc.figura.backend2.NetworkStuff.lastPing == 0)
            org.figuramc.figura.backend2.NetworkStuff.lastPing = FiguraMod.ticks;
    }

    public static void handleRelayOff() {
        RelayState.onRelayOff();
        FiguraMod.LOGGER.info("Relay: relay disabled by server");
    }

    public static void handleServerHello(int maxAvatarSize) {
        RelayState.onServerHello(maxAvatarSize);
    }
}
