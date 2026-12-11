/*
 * TickScope - a Prometheus exporter for Paper servers.
 * Copyright (C) 2026 Gabe Zimbric
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package cc.zimbri.tickscope;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.UnixOperatingSystemMXBean;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Gathers a {@link Snapshot}. Bukkit reads happen on the owning platform scheduler: Paper's main
 * thread or Folia's global region. Player-owned Folia reads are supplied by
 * {@link FoliaPlayerSampler}; an HTTP thread never calls this class.
 */
final class MetricsCollector {

    private static final double NANOS_PER_SEC = 1_000_000_000d;
    private static final double MILLIS_PER_SECOND = 1_000d;

    private final String serverId;
    private final String tickScopeVersion;
    private final String paperVersion;
    private final String javaVersion;
    private final String platform;
    private final boolean perWorld;
    private final boolean byType;
    private final EventCounters events;
    private final TickHistogram histogram;
    private final Set<String> excludedWorlds;
    private final Set<String> allowedTypes;
    private final CollectionHealth health;
    /** Whether the slow world scan runs at all: never on Folia, nor with both of its outputs off. */
    private final boolean scans;

    CollectionHealth health() { return health; }

    private final OperatingSystemMXBean os =
            (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    private final ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
    private final RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
    private final List<GarbageCollectorMXBean> gcBeans =
            ManagementFactory.getGarbageCollectorMXBeans();
    private final List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans();
    private final List<BufferPoolMXBean> buffers =
            ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);

    /**
     * Everything that needs to walk the world rather than read a counter, kept on its own
     * slower cadence. It is carried across a reload so that reconfiguring does not blank the
     * series until the next scan.
     */
    private volatile HeavyWorldData heavy;
    private WorldScan activeScan;
    private long scanCooldown;
    /** The accepted Folia player sample together with the batch generation that produced it. */
    record GeneratedPlayers(long generation, PlayerSample sample) {}
    private final AtomicReference<GeneratedPlayers> foliaPlayers =
            new AtomicReference<>(new GeneratedPlayers(0, PlayerSample.EMPTY));

    MetricsCollector(String serverId, boolean perWorld, boolean byType, EventCounters events,
                     String tickScopeVersion, String paperVersion, String javaVersion,
                     String platform, HeavyWorldData carried) {
        this(serverId, perWorld, byType, events, tickScopeVersion, paperVersion, javaVersion,
                platform, carried, Set.of(), Set.of());
    }

    MetricsCollector(String serverId, boolean perWorld, boolean byType, EventCounters events,
                     String tickScopeVersion, String paperVersion, String javaVersion,
                     String platform, HeavyWorldData carried, Set<String> excludedWorlds,
                     Set<String> allowedTypes) {
        this(serverId, perWorld, byType, events, null, tickScopeVersion, paperVersion,
                javaVersion, platform, carried, excludedWorlds, allowedTypes);
    }

    MetricsCollector(String serverId, boolean perWorld, boolean byType, EventCounters events,
                     TickHistogram histogram, String tickScopeVersion, String paperVersion,
                     String javaVersion, String platform, HeavyWorldData carried,
                     Set<String> excludedWorlds, Set<String> allowedTypes) {
        this.excludedWorlds = Set.copyOf(excludedWorlds);
        this.allowedTypes = Set.copyOf(allowedTypes);
        this.scans = !platform.equals("folia") && (perWorld || byType);
        this.health = new CollectionHealth(scans, platform.equals("folia"));
        this.serverId = serverId;
        this.perWorld = perWorld;
        this.byType = byType;
        this.events = events;
        this.histogram = histogram;
        this.tickScopeVersion = tickScopeVersion;
        this.paperVersion = paperVersion;
        this.javaVersion = javaVersion;
        this.platform = platform;
        HeavyWorldData cache = carried == null ? HeavyWorldData.EMPTY : carried;
        this.heavy = new HeavyWorldData(
                perWorld ? cache.totals().stream()
                        .filter(w -> includedWorld(w.name())).toList() : List.of(),
                byType ? cache.types().stream()
                        .filter(t -> includedWorld(t.world()) && includedType(t.type())).toList() : List.of(),
                perWorld || byType ? cache.seconds() : 0d);
    }

    Snapshot collectPaper() {
        return monitoredCollect(false, 0);
    }

    /**
     * @param onlinePlayers read on the global region, because the per-player sample that
     *                      supplies ping only completes after this snapshot is published.
     */
    Snapshot collectFolia(int onlinePlayers) {
        return monitoredCollect(true, onlinePlayers);
    }

    /**
     * What can be published before the platform has been asked anything. JVM, process and
     * event readings need no Bukkit and are real from the start; only the values a region or the
     * main thread owns are left unknown until the first scheduled collection.
     */
    Snapshot initialSnapshot() {
        return new Snapshot(serverId, tickScopeVersion, paperVersion, javaVersion, platform,
                0d, scanSeconds(), Snapshot.Ticks.EMPTY, Snapshot.TickHistogram.EMPTY, new double[0],
                0, 0, 0, 0d, 0d, 0, null,
                List.of(), List.of(), List.of(),
                perWorld ? events.chunkEvents(this::includedWorld) : List.of(),
                List.of(), List.of(),
                jvm(), proc(), events.snapshot());
    }

    boolean updateFoliaPlayers(long generation, PlayerSample players) {
        GeneratedPlayers current;
        do {
            current = foliaPlayers.get();
            if (current.generation() >= generation) return false;
        } while (!foliaPlayers.compareAndSet(current, new GeneratedPlayers(generation, players)));
        // Publication and health belong to the same accepted generation.
        synchronized (health) {
            if (foliaPlayers.get().generation() == generation) {
                health.players(players.pingSamples(), players.online());
            }
        }
        return true;
    }

    PlayerSample foliaPlayerSample() {
        return foliaPlayers.get().sample();
    }

    GeneratedPlayers foliaPlayersState() {
        return foliaPlayers.get();
    }

    /**
     * Starts this collector from a predecessor's accepted sample. Health is deliberately not
     * touched: the sample is real, but nothing has been collected under this configuration yet.
     */
    void carryFoliaPlayers(GeneratedPlayers carried) {
        GeneratedPlayers current;
        do {
            current = foliaPlayers.get();
            if (current.generation() >= carried.generation()) return;
        } while (!foliaPlayers.compareAndSet(current, carried));
    }

    /** The cached scan results, so a replacement collector can start where this one left off. */
    HeavyWorldData heavyWorldData() {
        return heavy;
    }

    private Snapshot monitoredCollect(boolean folia, int online) {
        try {
            Snapshot sample = collect(folia, online);
            health.success("main");
            return sample;
        } catch (RuntimeException | LinkageError | AssertionError e) {
            // Errors are counted too: a server API that has gone missing surfaces as a
            // LinkageError, and CraftBukkit reports an entity it cannot map with an
            // AssertionError. Either would otherwise fail every collection uncounted.
            health.failure("main");
            throw e;
        }
    }

    /** The world scan's duration, or NaN where no scan runs so the series is absent, not zero. */
    private double scanSeconds() {
        return scans ? heavy.seconds() : Double.NaN;
    }

    boolean includedWorld(String world) { return !excludedWorlds.contains(world); }
    boolean includedType(String type) { return allowedTypes.isEmpty() || allowedTypes.contains(type); }

    private Snapshot collect(boolean folia, int foliaOnlinePlayers) {
        long started = System.nanoTime();

        // Folia has no single server tick. Publishing its global-region tick history as server
        // MSPT would be technically valid data with a misleading meaning, so those Paper-only
        // series are deliberately absent. Region TPS and MSPT are sampled separately at player
        // locations when the server exposes the corresponding regional APIs.
        Snapshot.Ticks ticks = folia ? Snapshot.Ticks.EMPTY : summarise(Bukkit.getTickTimes());
        Snapshot.TickHistogram tickHistogram = folia || histogram == null
                ? Snapshot.TickHistogram.EMPTY : histogram.snapshot();
        double[] tps = folia ? new double[0] : Bukkit.getTPS();

        List<Snapshot.WorldStat> worlds = new ArrayList<>();
        Set<String> loadedWorlds = new HashSet<>();
        for (World w : Bukkit.getWorlds()) {
            String name = w.getName();
            loadedWorlds.add(name);
            if (!perWorld || !includedWorld(name)) continue;
            // Only cheap reads belong here. Current Paper answers all four from a counter or a
            // setting; older releases count loaded chunks with one pass over the chunk map,
            // which is still far cheaper than the entity and tile-entity walks on the slower
            // scan.
            worlds.add(new Snapshot.WorldStat(name, w.getChunkCount(), w.getPlayerCount(),
                    w.getViewDistance(), w.getSimulationDistance()));
        }

        PlayerSample playerSample = folia ? foliaPlayerSample() : paperPlayers();
        HeavyWorldData scan = heavy;

        Snapshot.ServerInfo server = new Snapshot.ServerInfo(Bukkit.getViewDistance(),
                Bukkit.getSimulationDistance(), Bukkit.getOnlineMode(), Bukkit.hasWhitelist(),
                Bukkit.isWhitelistEnforced());
        Snapshot.Jvm jvm = jvm();
        Snapshot.Proc proc = proc();
        Map<String, Long> eventCounts = events.snapshot();
        // Asked with every loaded world even when per-world series are off, so the counters of
        // unloaded worlds are still forgotten.
        List<Snapshot.WorldChunkEvents> chunkEvents = events.chunkEvents(loadedWorlds,
                world -> perWorld && includedWorld(world));
        double collectionSeconds = (System.nanoTime() - started) / NANOS_PER_SEC;
        return new Snapshot(serverId, tickScopeVersion, paperVersion, javaVersion, platform,
                collectionSeconds, scanSeconds(), ticks, tickHistogram, tps,
                folia ? foliaOnlinePlayers : playerSample.online(), Bukkit.getMaxPlayers(),
                Bukkit.getPluginManager().getPlugins().length,
                playerSample.pingAverageSeconds(), playerSample.pingMaximumSeconds(),
                playerSample.pingSamples(), server,
                List.copyOf(worlds), perWorld ? scan.totals() : List.of(),
                byType ? scan.types() : List.of(), chunkEvents,
                playerSample.regionTps(), playerSample.regionTickDurations(),
                jvm, proc, eventCounts);
    }

    private PlayerSample paperPlayers() {
        int online = 0;
        long pingSum = 0;
        int pingMax = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            online++;
            int ping = Math.max(0, player.getPing());
            pingSum += ping;
            pingMax = Math.max(pingMax, ping);
        }
        return new PlayerSample(online,
                online == 0 ? 0d : (double) pingSum / online / MILLIS_PER_SECOND,
                pingMax / MILLIS_PER_SECOND, online, List.of(), List.of());
    }

    /**
     * The readings that cost more than a counter read, on their own cadence.
     *
     * <p>Paper's {@code getTileEntityCount()} iterates every visible chunk holder, and before
     * 26.x {@code getEntityCount()} walked every entity in the world, so neither is the O(1)
     * counter this once assumed. The entity-type breakdown is O(entities) by nature. All three
     * are gathered here, well away from the collection interval.
     */
    void collectHeavyWorldData() {
        scanCooldown = 0;
        do {
            collectHeavyWorldDataStep(Integer.MAX_VALUE, 0);
        } while (activeScan != null);
    }

    /**
     * Process at most the configured number of loaded chunks on one Paper tick. The interval is
     * the idle gap between two scans: the cooldown only counts down while no scan is active, so
     * the period between two complete samples is the interval plus the scan's own duration.
     */
    void collectHeavyWorldDataStep(int chunksPerTick, long intervalTicks) {
        if (activeScan == null && scanCooldown-- > 0) return;
        long started = System.nanoTime();
        try {
            if (activeScan == null) activeScan = new WorldScan();
            int remaining = chunksPerTick;
            while (remaining > 0 && activeScan.worldIndex < activeScan.worlds.size()) {
                WorldEntry entry = activeScan.worlds.get(activeScan.worldIndex);
                // Each world's chunk list is taken when the scan reaches it, not when the scan
                // starts: a list captured hundreds of ticks earlier would be stale, and holding
                // every world's list for the whole scan retains all of them at once.
                if (entry.chunks == null) {
                    entry.chunks = stillLoaded(entry) ? entry.world.getLoadedChunks() : new Chunk[0];
                }
                if (activeScan.chunkIndex == entry.chunks.length) {
                    // A scan of a large server spans many ticks. A world unloaded in the
                    // meantime is left out rather than published as if it were still there.
                    if (stillLoaded(entry)) activeScan.finishWorld(entry);
                    entry.chunks = null;
                    activeScan.worldIndex++;
                    activeScan.chunkIndex = 0;
                    continue;
                }
                Chunk chunk = entry.chunks[activeScan.chunkIndex++];
                remaining--;
                // A chunk can unload between the initial list and this tick. Never load it
                // again just for metrics; the next scan will reflect the new world state.
                if (!chunk.isLoaded()) continue;
                for (Entity entity : chunk.getEntities()) {
                    if (perWorld) entry.entities++;
                    if (byType) {
                        String type = typeName(entity.getType());
                        if (includedType(type)) entry.types.merge(type, 1, Integer::sum);
                    }
                }
            }
            activeScan.nanos += System.nanoTime() - started;
            if (activeScan.worldIndex == activeScan.worlds.size()) {
                heavy = new HeavyWorldData(List.copyOf(activeScan.totals),
                        List.copyOf(activeScan.types), activeScan.nanos / NANOS_PER_SEC);
                activeScan = null;
                scanCooldown = intervalTicks;
                health.success("world");
            }
        } catch (RuntimeException | LinkageError | AssertionError e) {
            // Abandoned on errors as well: this task runs every tick, so a scan left in place
            // would hit the same failure, and log it, twenty times a second.
            activeScan = null;
            scanCooldown = intervalTicks;
            health.failure("world");
            throw e;
        }
    }

    private static boolean stillLoaded(WorldEntry entry) {
        for (World world : Bukkit.getWorlds()) {
            if (world == entry.world) return true;
        }
        return false;
    }

    /**
     * Drops a scan in progress, which holds worlds and chunk arrays. Called when the plugin is
     * disabled, so a disabled plugin does not pin them until it is enabled again.
     */
    void abandonScan() {
        activeScan = null;
    }

    private final class WorldScan {
        private final List<WorldEntry> worlds = new ArrayList<>();
        private final List<Snapshot.WorldTotals> totals = new ArrayList<>();
        private final List<Snapshot.TypeCount> types = new ArrayList<>();
        private int worldIndex;
        private int chunkIndex;
        private long nanos;

        private WorldScan() {
            for (World world : Bukkit.getWorlds()) {
                if (includedWorld(world.getName())) {
                    worlds.add(new WorldEntry(world));
                }
            }
        }

        private void finishWorld(WorldEntry entry) {
            // One pass over the world's chunk holders, once per scan. Counting tile entities
            // chunk by chunk through Chunk.getTileEntities allocated a block and a state wrapper
            // for every block entity just to take an array length, which in a redstone-heavy
            // base cost more main-thread time than the single walk it was meant to spread out.
            if (perWorld) totals.add(new Snapshot.WorldTotals(
                    entry.name, entry.entities, entry.world.getTileEntityCount()));
            if (byType) entry.types.forEach((type, count) ->
                    types.add(new Snapshot.TypeCount(entry.name, type, count)));
        }
    }

    private static final class WorldEntry {
        private final World world;
        private final String name;
        private final Map<String, Integer> types = new HashMap<>();
        private Chunk[] chunks;
        private int entities;

        private WorldEntry(World world) {
            this.world = world;
            this.name = world.getName();
        }
    }

    private Snapshot.Jvm jvm() {
        MemoryUsage heapUsage = memory.getHeapMemoryUsage();
        MemoryUsage non = memory.getNonHeapMemoryUsage();
        List<Snapshot.Gc> gcs = new ArrayList<>(gcBeans.size());
        for (GarbageCollectorMXBean gc : gcBeans) {
            long count = gc.getCollectionCount();
            long millis = gc.getCollectionTime();
            // -1 means this collector does not report the value. A counter that is missing
            // must not be published as a real counter sitting at zero.
            if (count < 0L) continue;
            gcs.add(new Snapshot.Gc(gc.getName(), count,
                    millis < 0L ? Double.NaN : millis / 1000d));
        }
        List<Snapshot.MemoryPool> poolReadings = new ArrayList<>(pools.size());
        for (MemoryPoolMXBean pool : pools) {
            if (!pool.isValid()) continue;
            MemoryUsage usage = pool.getUsage();
            if (usage == null) continue;
            // Usage right after the last collection is the honest occupancy of a generational
            // pool; the live figure oscillates with every allocation. Not every pool has it.
            MemoryUsage collected = pool.getCollectionUsage();
            poolReadings.add(new Snapshot.MemoryPool(pool.getName(),
                    pool.getType() == MemoryType.HEAP ? "heap" : "nonheap",
                    usage.getUsed(), usage.getCommitted(), usage.getMax(),
                    collected == null ? Double.NaN : collected.getUsed()));
        }
        List<Snapshot.BufferPool> bufferReadings = new ArrayList<>(buffers.size());
        for (BufferPoolMXBean buffer : buffers) {
            bufferReadings.add(new Snapshot.BufferPool(buffer.getName(), buffer.getCount(),
                    buffer.getTotalCapacity(), buffer.getMemoryUsed()));
        }
        return new Snapshot.Jvm(
                heapUsage.getUsed(), heapUsage.getCommitted(), heapUsage.getMax(), heapUsage.getInit(),
                non.getUsed(), non.getCommitted(), non.getMax(), non.getInit(),
                threads.getThreadCount(), threads.getDaemonThreadCount(),
                threads.getPeakThreadCount(), threads.getTotalStartedThreadCount(),
                classes.getLoadedClassCount(), List.copyOf(gcs), poolReadings, bufferReadings);
    }

    private Snapshot.Proc proc() {
        return new Snapshot.Proc(ratio(os.getProcessCpuLoad()), ratio(os.getCpuLoad()),
                cpuSeconds(os.getProcessCpuTime()),
                runtime.getStartTime() / 1000d, runtime.getUptime() / 1000d);
    }

    /**
     * Counting open descriptors walks {@code /proc/self/fd} on Linux, a few hundred
     * microseconds on a busy server, which is more than the rest of a collection put together.
     * It is therefore read where the body is rendered, on an HTTP worker, never on a tick thread.
     * Unavailable (NaN) outside Unix-like JVMs.
     */
    static Snapshot.Descriptors descriptors() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof UnixOperatingSystemMXBean unix) {
            try {
                return new Snapshot.Descriptors(unix.getOpenFileDescriptorCount(),
                        unix.getMaxFileDescriptorCount());
            } catch (RuntimeException unsupported) {
                return Snapshot.Descriptors.UNAVAILABLE;
            }
        }
        return Snapshot.Descriptors.UNAVAILABLE;
    }

    /**
     * These beans report a negative value, and OpenJ9 reports -1 on the first call, when a
     * reading is unavailable. Clamping that to zero made an unsupported platform look like a
     * completely idle one; NaN keeps the series out of the exposition instead.
     */
    static double ratio(double value) {
        return Double.isNaN(value) || value < 0d ? Double.NaN : value;
    }

    static double cpuSeconds(long nanos) {
        return nanos < 0L ? Double.NaN : nanos / NANOS_PER_SEC;
    }

    /**
     * Paper hands back the raw per-tick durations in nanoseconds, so the percentiles are
     * computed here rather than approximated — no histogram library needed. Unfilled
     * slots read as zero for the first few seconds and are dropped.
     */
    static Snapshot.Ticks summarise(long[] raw) {
        if (raw == null || raw.length == 0) return Snapshot.Ticks.EMPTY;
        long[] v = new long[raw.length];
        int n = 0;
        for (long x : raw) {
            if (x > 0) v[n++] = x;
        }
        if (n == 0) return Snapshot.Ticks.EMPTY;
        v = Arrays.copyOf(v, n);
        Arrays.sort(v);
        double sum = 0;
        for (long x : v) sum += x;
        return new Snapshot.Ticks(
                sum / n / NANOS_PER_SEC,
                v[0] / NANOS_PER_SEC,
                v[n - 1] / NANOS_PER_SEC,
                quantile(v, 0.50) / NANOS_PER_SEC,
                quantile(v, 0.95) / NANOS_PER_SEC,
                quantile(v, 0.99) / NANOS_PER_SEC,
                n);
    }

    private static double quantile(long[] sorted, double p) {
        int i = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
    }

    Map<String, String> describe() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("server-id", serverId);
        m.put("platform", platform);
        m.put("per-world", String.valueOf(perWorld));
        m.put("entity-type-series", String.valueOf(heavy.types().size()));
        return m;
    }

    /** Results of the slow world scan, kept together so they can survive a reload as a unit. */
    record HeavyWorldData(List<Snapshot.WorldTotals> totals, List<Snapshot.TypeCount> types,
                          double seconds) {
        static final HeavyWorldData EMPTY = new HeavyWorldData(List.of(), List.of(), 0d);

        HeavyWorldData {
            totals = List.copyOf(totals);
            types = List.copyOf(types);
        }
    }

    record PlayerSample(int online, double pingAverageSeconds, double pingMaximumSeconds,
                        int pingSamples, List<Snapshot.RegionTps> regionTps,
                        List<Snapshot.RegionTickDuration> regionTickDurations) {
        static final PlayerSample EMPTY = new PlayerSample(
                0, 0d, 0d, 0, List.of(), List.of());

        PlayerSample {
            regionTps = List.copyOf(regionTps);
            regionTickDurations = List.copyOf(regionTickDurations);
        }
    }

    /**
     * The Minecraft registry name rather than the Bukkit enum name. Bukkit realigned the
     * EntityType enum with the registry in 1.20.5, renaming several constants — ENDER_CRYSTAL
     * became END_CRYSTAL — so enum names label the same entity differently depending on the
     * server version, and a dashboard query silently stops matching. The registry key is stable
     * across every supported version. EntityType.UNKNOWN has no key, hence the fallback.
     */
    private static String typeName(EntityType t) {
        try {
            return t.getKey().getKey();
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            return t.name().toLowerCase(Locale.ROOT);
        }
    }
}
