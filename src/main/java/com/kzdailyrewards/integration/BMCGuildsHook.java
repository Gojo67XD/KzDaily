package com.kzdailyrewards.integration;

import com.bendersmc.guild.BMCGuildsPlugin;
import com.bendersmc.guild.model.Guild;
import com.bendersmc.guild.model.GuildMember;
import com.bendersmc.guild.service.GuildService;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Async bridge to BMCGuilds MySQL-backed repositories, keyed strictly by unique guild_id.
 */
public final class BMCGuildsHook {

    private static final long CACHE_TTL_MILLIS = 10_000L;

    private final JavaPlugin plugin;
    private final Map<UUID, CachedEntry<PlayerGuildSnapshot>> playerCache = new ConcurrentHashMap<>();
    private final Map<Long, CachedEntry<GuildSnapshot>> guildCache = new ConcurrentHashMap<>();
    private final Set<UUID> refreshingPlayers = ConcurrentHashMap.newKeySet();

    public BMCGuildsHook(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public boolean isIntegrationEnabled() {
        return plugin.getConfig().getBoolean("integrations.guilds.enabled", true);
    }

    public boolean isAvailable() {
        if (!isIntegrationEnabled()) {
            return false;
        }
        Plugin guildsPlugin = plugin.getServer().getPluginManager().getPlugin("BMCGuilds");
        return guildsPlugin != null && guildsPlugin.isEnabled() && BMCGuildsPlugin.get() != null;
    }

    public CompletableFuture<Optional<PlayerGuildSnapshot>> fetchPlayerGuild(UUID playerUuid) {
        if (playerUuid == null || !isAvailable()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        GuildService service = BMCGuildsPlugin.get().guilds();
        return service.members().find(playerUuid).<Optional<PlayerGuildSnapshot>>thenCompose(optMember -> {
            if (optMember.isEmpty()) {
                playerCache.put(playerUuid, new CachedEntry<>(Optional.empty(), System.currentTimeMillis()));
                return CompletableFuture.completedFuture(Optional.empty());
            }

            GuildMember member = optMember.get();
            long guildId = member.guildId();
            if (guildId <= 0L) {
                playerCache.put(playerUuid, new CachedEntry<>(Optional.empty(), System.currentTimeMillis()));
                return CompletableFuture.completedFuture(Optional.empty());
            }

            return fetchGuildSnapshot(guildId).thenApply(optGuild -> {
                if (optGuild.isEmpty()) {
                    playerCache.put(playerUuid, new CachedEntry<>(Optional.empty(), System.currentTimeMillis()));
                    return Optional.empty();
                }

                GuildSnapshot guild = optGuild.get();
                PlayerGuildSnapshot snapshot = new PlayerGuildSnapshot(guild, member.role(), member.joinedAt());
                playerCache.put(playerUuid, new CachedEntry<>(Optional.of(snapshot), System.currentTimeMillis()));
                return Optional.of(snapshot);
            });
        }).exceptionally(error -> {
            plugin.getLogger().log(Level.WARNING, "Failed querying BMCGuilds MySQL for player " + playerUuid, error);
            return Optional.<PlayerGuildSnapshot>empty();
        });
    }

    public CompletableFuture<Optional<GuildSnapshot>> fetchGuildSnapshot(long guildId) {
        if (guildId <= 0L || !isAvailable()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        GuildService service = BMCGuildsPlugin.get().guilds();
        return service.guilds().findById(guildId).<Optional<GuildSnapshot>>thenCompose(optGuild -> {
            if (optGuild.isEmpty()) {
                guildCache.put(guildId, new CachedEntry<>(Optional.empty(), System.currentTimeMillis()));
                return CompletableFuture.completedFuture(Optional.empty());
            }

            Guild guild = optGuild.get();
            return service.members().listMembers(guild.id()).thenApply(members -> {
                GuildSnapshot snapshot = toSnapshot(guild, members);
                long now = System.currentTimeMillis();
                guildCache.put(guild.id(), new CachedEntry<>(Optional.of(snapshot), now));
                return Optional.of(snapshot);
            });
        }).exceptionally(error -> {
            plugin.getLogger().log(Level.WARNING, "Failed querying BMCGuilds MySQL for guild #" + guildId, error);
            return Optional.<GuildSnapshot>empty();
        });
    }

    public CompletableFuture<List<GuildSnapshot>> fetchAllActiveOrReviewGuilds() {
        if (!isAvailable()) {
            return CompletableFuture.completedFuture(List.of());
        }

        GuildService service = BMCGuildsPlugin.get().guilds();
        return service.guilds().findAll().thenCompose(guilds -> {
            List<CompletableFuture<Optional<GuildSnapshot>>> futures = new ArrayList<>();
            for (Guild guild : guilds) {
                if (guild.status() == Guild.Status.DISBANDED) {
                    continue;
                }
                futures.add(service.members().listMembers(guild.id())
                        .thenApply(members -> Optional.of(toSnapshot(guild, members))));
            }
            if (futures.isEmpty()) {
                return CompletableFuture.completedFuture(List.<GuildSnapshot>of());
            }
            return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .thenApply(ignored -> {
                        List<GuildSnapshot> result = new ArrayList<>(futures.size());
                        long now = System.currentTimeMillis();
                        for (CompletableFuture<Optional<GuildSnapshot>> future : futures) {
                            Optional<GuildSnapshot> opt = future.join();
                            if (opt.isPresent()) {
                                GuildSnapshot snap = opt.get();
                                result.add(snap);
                                guildCache.put(snap.guildId(), new CachedEntry<>(Optional.of(snap), now));
                                for (GuildMember m : snap.members()) {
                                    playerCache.put(
                                            m.uuid(),
                                            new CachedEntry<>(
                                                    Optional.of(new PlayerGuildSnapshot(snap, m.role(), m.joinedAt())),
                                                    now
                                            )
                                    );
                                }
                            }
                        }
                        return result;
                    });
        }).exceptionally(error -> {
            plugin.getLogger().log(Level.WARNING, "Failed querying all guilds from BMCGuilds MySQL.", error);
            return List.of();
        });
    }

    public CompletableFuture<List<GuildSnapshot>> findGuildsByName(String name) {
        if (name == null || name.isBlank() || !isAvailable()) {
            return CompletableFuture.completedFuture(List.of());
        }

        GuildService service = BMCGuildsPlugin.get().guilds();
        return service.guilds().findAll().thenCompose(guilds -> {
            List<CompletableFuture<Optional<GuildSnapshot>>> matches = new ArrayList<>();
            for (Guild guild : guilds) {
                if (guild.status() != Guild.Status.DISBANDED
                        && guild.displayName() != null
                        && guild.displayName().equalsIgnoreCase(name)) {
                    matches.add(service.members().listMembers(guild.id())
                            .thenApply(members -> Optional.of(toSnapshot(guild, members))));
                }
            }
            if (matches.isEmpty()) {
                return CompletableFuture.completedFuture(List.<GuildSnapshot>of());
            }
            return CompletableFuture.allOf(matches.toArray(CompletableFuture[]::new))
                    .thenApply(ignored -> matches.stream()
                            .map(CompletableFuture::join)
                            .flatMap(Optional::stream)
                            .toList());
        });
    }

    /**
     * Non-blocking cache read for synchronous callers (PlaceholderAPI / LuckPerms).
     * Triggers an async MySQL refresh in the background when absent or stale.
     */
    public Optional<PlayerGuildSnapshot> getCachedPlayerGuild(UUID playerUuid) {
        if (playerUuid == null || !isAvailable()) {
            return Optional.empty();
        }

        long now = System.currentTimeMillis();
        CachedEntry<PlayerGuildSnapshot> cached = playerCache.get(playerUuid);
        if (cached != null && (now - cached.loadedAtMillis()) <= CACHE_TTL_MILLIS) {
            return cached.value();
        }

        if (refreshingPlayers.add(playerUuid)) {
            fetchPlayerGuild(playerUuid).whenComplete((res, err) -> refreshingPlayers.remove(playerUuid));
        }

        return cached != null ? cached.value() : Optional.empty();
    }

    public void warmPlayer(UUID playerUuid) {
        if (playerUuid != null && isAvailable()) {
            fetchPlayerGuild(playerUuid);
        }
    }

    public void invalidateCache() {
        playerCache.clear();
        guildCache.clear();
    }

    public static boolean meetsMembershipAge(Instant joinedAt, int minHours, Instant referenceTime) {
        if (minHours <= 0) {
            return true;
        }
        if (joinedAt == null) {
            return false;
        }
        Instant checkAt = referenceTime == null ? Instant.now() : referenceTime;
        return Duration.between(joinedAt, checkAt).toHours() >= minHours;
    }

    private GuildSnapshot toSnapshot(Guild guild, List<GuildMember> members) {
        List<GuildMember> safeMembers = members == null ? List.of() : List.copyOf(members);
        return new GuildSnapshot(
                guild.id(),
                guild.displayName() == null ? ("Guild#" + guild.id()) : guild.displayName(),
                guild.ownerUuid(),
                guild.status(),
                guild.taxStatus(),
                guild.maxMembers(),
                safeMembers,
                plugin.getServer()
        );
    }

    private record CachedEntry<T>(Optional<T> value, long loadedAtMillis) {
    }

    public record GuildSnapshot(
            long guildId,
            String name,
            UUID ownerUuid,
            Guild.Status status,
            Guild.TaxStatus taxStatus,
            int maxMembers,
            List<GuildMember> members,
            Server server
    ) {

        public GuildSnapshot(
                long guildId,
                String name,
                UUID ownerUuid,
                Guild.Status status,
                Guild.TaxStatus taxStatus,
                int maxMembers,
                List<GuildMember> members
        ) {
            this(guildId, name, ownerUuid, status, taxStatus, maxMembers, members, null);
        }

        public int memberCount() {
            return members.size();
        }

        public int onlineMemberCount() {
            if (server == null) {
                return 0;
            }
            int count = 0;
            for (GuildMember m : members) {
                Player online = server.getPlayer(m.uuid());
                if (online != null && online.isOnline()) {
                    count++;
                }
            }
            return count;
        }

        public boolean isEligible(boolean requireActive, boolean requireTaxNotDue) {
            if (requireActive && status != Guild.Status.ACTIVE) {
                return false;
            }
            if (status == Guild.Status.DISBANDED) {
                return false;
            }
            if (requireTaxNotDue && taxStatus == Guild.TaxStatus.DUE) {
                return false;
            }
            return true;
        }
    }

    public record PlayerGuildSnapshot(
            GuildSnapshot guild,
            GuildMember.Role role,
            Instant joinedAt
    ) {
    }
}
