import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.MinecraftServer;

/**
 * Beta 1.7.3 SERVER redstone refresh.
 *
 * Pending block ticks are not saved with a chunk, so torches/repeaters that were
 * mid-transition when the world was saved never finish, and dust next to them can
 * stay stuck. Whenever a chunk becomes loaded, this re-triggers updates for the blocks
 * selected in the config. By default:
 *   - redstone dust, id 55, metadata 1-15 (powered)
 *   - redstone torch, id 75 (unlit) and 76 (lit)
 *   - redstone repeater (on), id 94
 * Optional switches: unpowered dust (55:0), powered rail 27, detector rail 28, sticky
 * piston 29, piston 33, plus a custom_blocks list of any block ids (55 or 55:0, 55:1-15).
 *
 * Runs as a ModLoader(Mp) server mod: put the jar containing mod_RedstoneRefresh.class in
 * "mods" next to server.jar. Called once per server tick through ModLoader.OnTick.
 *
 * HeightsBeta (build height 256) is supported when it is installed and active: in a
 * 256-high world the blocks above y=127 are refreshed too. Without HeightsBeta nothing
 * changes. All HeightsBeta access is by reflection, so this mod has no dependency on it.
 *
 * Settings live in "redstonerefresh.config", in the "config" folder next to server.jar. It is
 * created with the defaults on first start. Edit it and restart the server.
 *   scan_radius    0 = every loaded chunk (default); 1-64 = only chunks within that many
 *                  chunks of a player (other chunks are refreshed once a player is close)
 *   scan_interval  server ticks between scans (20 ticks = 1 second)
 *   schedule_delay ticks passed to the block-update schedule (0-100, default 0)
 *   <block switches> and custom_blocks: which blocks are refreshed
 *
 * Obfuscated names (b1.7.3 server):
 *   dj = World, he = ChunkProviderServer, hi = Chunk, na = Block, dp = WorldServer,
 *   lq = Entity, em = EntityPlayer
 *   dj.a(x,y,z) getBlockId, dj.c(x,y,z) getBlockMetadata,
 *   dj.c(x,y,z,id,delay) scheduleBlockUpdate, dj.h(x,y,z,id) notifyBlocksOfNeighborChange,
 *   dj.o() getChunkProvider, dj.d player list, lq.aP / lq.aR posX / posZ,
 *   na.m Block.blocksList, na.c(dj,x,y,z) onBlockAdded,
 *   he.a(cx,cz) chunkExists, he.f loaded-chunk map, hi.b block array, hi.j/k chunk x/z
 */
public class mod_RedstoneRefresh extends BaseModMp {

    private static final int WIRE = 55;
    private static final int TORCH_OFF = 75;
    private static final int TORCH_ON = 76;
    private static final int REPEATER_ON = 94;

    static final String CONFIG_NAME = "redstonerefresh.config";
    static final int DEFAULT_SCAN_RADIUS = 0;
    static final int DEFAULT_SCAN_INTERVAL = 5;
    static final int DEFAULT_SCHEDULE_DELAY = 0;

    /** Metadata bit mask meaning "every metadata value" (bit m = metadata m). */
    private static final int ALL = 0xFFFF;
    /** Built-in switches: config key, block id, metadata values covered, default. */
    private static final String[] PRESET_KEY = { "dust_powered", "dust_unpowered", "torch_unlit", "torch_lit",
            "repeater_powered", "powered_rail", "detector_rail", "sticky_piston", "piston" };
    private static final int[] PRESET_ID = { 55, 55, 75, 76, 94, 27, 28, 29, 33 };
    private static final int[] PRESET_MASK = { 0xFFFE, 0x0001, ALL, ALL, ALL, ALL, ALL, ALL, ALL };
    private static final boolean[] PRESET_DEFAULT = { true, false, true, true, true, false, false, false, false };
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 0 = every loaded chunk, otherwise only chunks within this many chunks of a player. */
    static int scanRadius = DEFAULT_SCAN_RADIUS;
    /** Server ticks between scans of the loaded-chunk map. */
    static int scanInterval = DEFAULT_SCAN_INTERVAL;
    /** Delay passed to scheduleBlockUpdate for torches / repeaters. */
    static int scheduleDelay = DEFAULT_SCHEDULE_DELAY;

    private static final boolean[] presetOn = PRESET_DEFAULT.clone();
    /** Metadata values added by custom_blocks, per block id. */
    private static final int[] customMask = new int[256];
    /** Final result: for each block id, the metadata values that are refreshed (0 = none). */
    private static final int[] metaMask = new int[256];

    /** Per world: chunks already refreshed, and the tick counter. No nested classes: ModLoader would load them as mods. */
    private static final Map<dj, Set<Long>> PROCESSED = new IdentityHashMap<dj, Set<Long>>();
    private static final Map<dj, int[]> TICKS = new IdentityHashMap<dj, int[]>();
    private static Field chunkMapField;

    // HeightsBeta (optional). Looked up on the first tick, after every mod has loaded.
    private static boolean hbLookedUp;
    private static Method hbHeight;       // HB.height(World): 256 when the world is a tall one
    private static Field hbChunkUpper;    // Chunk.hbU: the upper half (y 128-255) of a chunk, or null
    private static Field hbUpperBlocks;   // HBUpper.blocks: its block ids, index = x << 11 | z << 7 | (y - 128)
    /** Marks a hit that lies in the upper half (the lower half has indexes below 32768). */
    private static final int UPPER = 1 << 20;
    private static boolean reflectionFailed;
    private static boolean running;

    public mod_RedstoneRefresh() {
        loadConfig();
        // once per server tick
        ModLoader.SetInGameHook(this, true, true);
    }

    /**
     * ModLoaderMp casts EVERY loaded server mod to BaseModMp when a player joins (to compare the
     * player's mod list), so a plain BaseMod makes every login fail. This mod has no client part,
     * so tell ModLoaderMp that players do not need it.
     */
    @Override
    public boolean hasClientSide() {
        return false;
    }

    @Override
    public String Version() {
        return "1.2 (Beta 1.7.3)";
    }

    @Override
    public void OnTickInGame(MinecraftServer server) {
        if (!hbLookedUp) {
            lookUpHeightsBeta();
        }
        for (dp world : server.e) {
            if (world != null) {
                tick(world);
            }
        }
    }

    // ---------------------------------------------------------------- config

    /**
     * &lt;server.jar folder&gt;/config, the same base folder ModLoader uses for its own /mods and
     * /config (taken from the location ModLoader.class was loaded from). Created if missing.
     */
    static File configFolder() {
        File dir = null;
        try {
            URL where = ModLoader.class.getProtectionDomain().getCodeSource().getLocation();
            File location = new File(where.toURI());
            File base = location.isDirectory() ? location : location.getParentFile();
            if (base != null && base.isDirectory()) {
                dir = new File(base, "config");
            }
        } catch (Throwable t) {
            // fall through to the default
        }
        if (dir == null) {
            dir = new File(System.getProperty("user.dir", "."), "config");
        }
        dir.mkdirs();
        return dir;
    }

    private static void loadConfig() {
        File file = new File(configFolder(), CONFIG_NAME);
        if (!file.isFile()) {
            writeDefaultConfig(file);
        } else {
            try {
                parseConfig(Files.readAllLines(file.toPath(), UTF8), file.getName());
            } catch (IOException e) {
                System.out.println("[RedstoneRefresh] could not read " + file + ", using defaults: " + e);
            }
        }
        buildMetaMask();
        System.out.println("[RedstoneRefresh] config " + file.getPath() + ": scan_radius=" + scanRadius
                + (scanRadius == 0 ? " (all loaded chunks)" : "")
                + " scan_interval=" + scanInterval + " schedule_delay=" + scheduleDelay
                + " blocks=" + describeBlocks());
    }

    static void parseConfig(List<String> lines, String name) {
        for (int n = 0; n < lines.size(); n++) {
            String line = lines.get(n);
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash);
            }
            line = line.trim();
            if (line.length() == 0) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0) {
                warn(name, n + 1, "expected key=value, ignored: " + line);
                continue;
            }
            String key = line.substring(0, eq).trim().toLowerCase();
            String text = line.substring(eq + 1).trim();

            if (key.equals("custom_blocks")) {
                parseCustomBlocks(text, name, n + 1);
                continue;
            }
            int preset = presetIndex(key);
            if (preset >= 0) {
                int on = parseSwitch(text);
                if (on < 0) {
                    warn(name, n + 1, "'" + text + "' is not on/off, keeping the default for " + key);
                } else {
                    presetOn[preset] = on == 1;
                }
                continue;
            }
            if (!key.equals("scan_radius") && !key.equals("scan_interval") && !key.equals("schedule_delay")) {
                warn(name, n + 1, "unknown setting '" + key + "' ignored");
                continue;
            }
            int value;
            try {
                value = Integer.parseInt(text);
            } catch (NumberFormatException e) {
                warn(name, n + 1, "'" + text + "' is not a whole number, keeping the default for " + key);
                continue;
            }
            if (key.equals("scan_radius")) {
                scanRadius = clamp(name, n + 1, key, value, 0, 64);
            } else if (key.equals("scan_interval")) {
                scanInterval = clamp(name, n + 1, key, value, 1, 1200);
            } else {
                scheduleDelay = clamp(name, n + 1, key, value, 0, 100);
            }
        }
    }

    private static int clamp(String name, int line, String key, int value, int min, int max) {
        if (value < min || value > max) {
            int fixed = Math.max(min, Math.min(max, value));
            warn(name, line, key + "=" + value + " is outside " + min + "-" + max + ", using " + fixed);
            return fixed;
        }
        return value;
    }

    private static void warn(String name, int line, String message) {
        System.out.println("[RedstoneRefresh] " + name + " line " + line + ": " + message);
    }

    private static int presetIndex(String key) {
        for (int i = 0; i < PRESET_KEY.length; i++) {
            if (PRESET_KEY[i].equals(key)) {
                return i;
            }
        }
        return -1;
    }

    /** 1 = on, 0 = off, -1 = not understood. */
    private static int parseSwitch(String text) {
        String s = text.trim().toLowerCase();
        if (s.equals("on") || s.equals("true") || s.equals("yes") || s.equals("1") || s.equals("enabled")) {
            return 1;
        }
        if (s.equals("off") || s.equals("false") || s.equals("no") || s.equals("0") || s.equals("disabled")) {
            return 0;
        }
        return -1;
    }

    /** custom_blocks=55, 27:0, 29:8-15 : "55" = every metadata value, "55:0" / "55:1-15" = only those. */
    private static void parseCustomBlocks(String text, String name, int line) {
        Arrays.fill(customMask, 0);
        for (String part : text.split(",")) {
            String entry = part.trim();
            if (entry.length() == 0) {
                continue;
            }
            try {
                int colon = entry.indexOf(':');
                int id = Integer.parseInt((colon < 0 ? entry : entry.substring(0, colon)).trim());
                if (id < 1 || id > 255) {
                    warn(name, line, "block id " + id + " is outside 1-255, ignored");
                    continue;
                }
                int mask = ALL;
                if (colon >= 0) {
                    String m = entry.substring(colon + 1).trim();
                    int dash = m.indexOf('-');
                    int lo = Integer.parseInt((dash < 0 ? m : m.substring(0, dash)).trim());
                    int hi = dash < 0 ? lo : Integer.parseInt(m.substring(dash + 1).trim());
                    if (lo < 0 || hi > 15 || lo > hi) {
                        warn(name, line, "'" + entry + "': metadata must be within 0-15 (low-high), ignored");
                        continue;
                    }
                    mask = ((1 << (hi + 1)) - 1) & ~((1 << lo) - 1);
                }
                customMask[id] |= mask;
            } catch (NumberFormatException e) {
                warn(name, line, "'" + entry + "' is not a block id like 55, 55:0 or 55:1-15, ignored");
            }
        }
    }

    /** Built-in toggles that are on, plus the custom list (which only adds blocks whose toggle is off). */
    private static void buildMetaMask() {
        Arrays.fill(metaMask, 0);
        for (int i = 0; i < PRESET_KEY.length; i++) {
            if (presetOn[i]) {
                metaMask[PRESET_ID[i]] |= PRESET_MASK[i];
            }
        }
        for (int id = 1; id < 256; id++) {
            metaMask[id] |= customMask[id];
        }
    }

    private static String describeBlocks() {
        StringBuilder sb = new StringBuilder();
        for (int id = 1; id < 256; id++) {
            int mask = metaMask[id];
            if (mask == 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(id);
            if (mask != ALL) {
                sb.append(':');
                boolean first = true;
                for (int m = 0; m < 16; m++) {
                    if ((mask >> m & 1) == 0) {
                        continue;
                    }
                    int end = m;
                    while (end < 15 && (mask >> (end + 1) & 1) != 0) {
                        end++;
                    }
                    sb.append(first ? "" : ",").append(m);
                    if (end > m) {
                        sb.append('-').append(end);
                    }
                    first = false;
                    m = end;
                }
            }
        }
        return sb.length() == 0 ? "(none)" : sb.toString();
    }

    private static void writeDefaultConfig(File file) {
        String nl = System.getProperty("line.separator");
        String text = "# RedstoneRefresh settings (Beta 1.7.3 server)." + nl
                + "# Lines starting with # are comments. Restart the server after editing." + nl
                + "# A setting that is missing, not understood, or out of range falls back to its" + nl
                + "# default / the nearest allowed value (a warning is printed to the console)." + nl
                + nl
                + "# scan_radius (0-64): 0 = refresh every loaded chunk (default)." + nl
                + "# 1-64 = only refresh chunks within this many chunks of a player. Other loaded" + nl
                + "# chunks (spawn area, etc.) are refreshed once a player gets that close." + nl
                + "scan_radius=" + DEFAULT_SCAN_RADIUS + nl
                + nl
                + "# scan_interval (1-1200): server ticks between scans (20 ticks = 1 second)." + nl
                + "# Lower = a new chunk is refreshed sooner but the check runs more often." + nl
                + "# Higher = less work, but a new chunk waits up to this many ticks." + nl
                + "scan_interval=" + DEFAULT_SCAN_INTERVAL + nl
                + nl
                + "# schedule_delay (0-100): ticks before the scheduled update of a refreshed block" + nl
                + "# (torch, repeater, rail, piston...) runs. 0 = as soon as possible, 1 = next tick." + nl
                + "# Blocks re-check their own input when it runs, so small values are fine." + nl
                + "schedule_delay=" + DEFAULT_SCHEDULE_DELAY + nl
                + nl
                + "# ---- Which blocks are updated ----" + nl
                + "# Each line switches one block type on or off (on/off, true/false, yes/no, 1/0)." + nl
                + nl
                + "# Redstone dust that is powered (55, metadata 1-15)." + nl
                + "dust_powered=on" + nl
                + "# Redstone dust that is NOT powered (55, metadata 0). Updates every unpowered wire." + nl
                + "dust_unpowered=off" + nl
                + "# Redstone torch, unlit (75)." + nl
                + "torch_unlit=on" + nl
                + "# Redstone torch, lit (76)." + nl
                + "torch_lit=on" + nl
                + "# Redstone repeater, powered (94)." + nl
                + "repeater_powered=on" + nl
                + "# Powered rail (27)." + nl
                + "powered_rail=off" + nl
                + "# Detector rail (28)." + nl
                + "detector_rail=off" + nl
                + "# Sticky piston (29)." + nl
                + "sticky_piston=off" + nl
                + "# Piston (33)." + nl
                + "piston=off" + nl
                + nl
                + "# custom_blocks: extra blocks to update, as block IDs separated by commas." + nl
                + "#   55          every variation (all metadata values) of block 55" + nl
                + "#   55:0, 55:1  only those metadata values; the block's other values are left alone" + nl
                + "#   55:1-15     a range of metadata values" + nl
                + "# The list only matters for blocks whose switch above is off (or that have no switch):" + nl
                + "# a switch that is on already covers its block, and the list adds to it, never removes." + nl
                + "# Each listed block gets a neighbour update and a scheduled update (see schedule_delay)," + nl
                + "# so only list blocks that react to those. Example: custom_blocks=23, 29:8-15" + nl
                + "custom_blocks=" + nl;
        try {
            Files.write(file.toPath(), text.getBytes(UTF8));
        } catch (IOException e) {
            System.out.println("[RedstoneRefresh] could not create " + file + ", using defaults: " + e);
        }
    }

    // ---------------------------------------------------------------- hook

    /** Hook: called once per world per server tick. */
    private static void tick(dj world) {
        if (running || reflectionFailed) {
            return;
        }
        Set<Long> processed = PROCESSED.get(world);
        int[] ticks = TICKS.get(world);
        if (processed == null) {
            processed = new HashSet<Long>();
            ticks = new int[1];
            PROCESSED.put(world, processed);
            TICKS.put(world, ticks);
        }
        if (++ticks[0] % scanInterval != 0) {
            return;
        }
        running = true;
        try {
            scan(world, processed);
        } catch (Throwable t) {
            System.out.println("[RedstoneRefresh] error, disabling: " + t);
            t.printStackTrace();
            reflectionFailed = true;
        } finally {
            running = false;
        }
    }

    @SuppressWarnings("unchecked")
    private static void scan(dj world, Set<Long> processed) throws Exception {
        bl provider = world.o();
        if (!(provider instanceof he)) {
            return;
        }
        he server = (he) provider;
        if (chunkMapField == null) {
            chunkMapField = he.class.getDeclaredField("f");
            chunkMapField.setAccessible(true);
        }
        // Snapshot: refreshing can load more chunks and change the live map.
        List<hi> loaded = new ArrayList<hi>(((Map<Object, hi>) chunkMapField.get(server)).values());

        // forget chunks that have unloaded so they are refreshed again on return
        Set<Long> stillLoaded = new HashSet<Long>();
        for (hi chunk : loaded) {
            stillLoaded.add(pack(chunk.j, chunk.k));
        }
        processed.retainAll(stillLoaded);

        // with a radius, only chunks near a player count
        List<int[]> players = null;
        if (scanRadius > 0) {
            players = new ArrayList<int[]>();
            for (Object o : new ArrayList<Object>(world.d)) {
                lq player = (lq) o;
                players.add(new int[] { ((int) Math.floor(player.aP)) >> 4, ((int) Math.floor(player.aR)) >> 4 });
            }
        }

        for (hi chunk : loaded) {
            long key = pack(chunk.j, chunk.k);
            if (processed.contains(key)) {
                continue;
            }
            if (players != null && !nearAnyPlayer(players, chunk.j, chunk.k, scanRadius)) {
                continue;
            }
            // Only refresh once all 8 neighbours are loaded, so updates do not
            // spill into unloaded chunks and force them to load/generate.
            if (!neighboursLoaded(server, chunk.j, chunk.k)) {
                continue;
            }
            processed.add(key);
            refreshChunk(world, chunk);
        }
    }

    /** True if the chunk is within 'radius' chunks (square area) of any player chunk. */
    static boolean nearAnyPlayer(List<int[]> playerChunks, int cx, int cz, int radius) {
        for (int[] p : playerChunks) {
            if (Math.abs(p[0] - cx) <= radius && Math.abs(p[1] - cz) <= radius) {
                return true;
            }
        }
        return false;
    }

    private static boolean neighboursLoaded(he provider, int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if ((dx != 0 || dz != 0) && !provider.a(cx + dx, cz + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Finds HeightsBeta, if it is installed and compatible. Any problem leaves it switched off. */
    private static void lookUpHeightsBeta() {
        hbLookedUp = true;
        try {
            ClassLoader loader = mod_RedstoneRefresh.class.getClassLoader();
            Class<?> hb = Class.forName("HB", false, loader);
            Class<?> upper = Class.forName("HBUpper", false, loader);
            Method height = hb.getMethod("height", dj.class);
            Field chunkUpper = hi.class.getDeclaredField("hbU");
            Field upperBlocks = upper.getField("blocks");
            if (height.getReturnType() != int.class || chunkUpper.getType() != upper || upperBlocks.getType() != byte[].class) {
                return;
            }
            chunkUpper.setAccessible(true);
            hbHeight = height;
            hbChunkUpper = chunkUpper;
            hbUpperBlocks = upperBlocks;
            System.out.println("[RedstoneRefresh] HeightsBeta found: blocks above y=127 are refreshed in tall worlds");
        } catch (Throwable t) {
            // HeightsBeta is not installed (or not the version this expects): vanilla behaviour
        }
    }

    /** The block ids of a chunk's upper half (y 128-255), or null if the world is not tall or the chunk has none. */
    private static byte[] upperBlocks(dj world, hi chunk) {
        if (hbHeight == null) {
            return null;
        }
        try {
            if (((Integer) hbHeight.invoke(null, world)).intValue() != 256) {
                return null;
            }
            Object upper = hbChunkUpper.get(chunk);
            return upper == null ? null : (byte[]) hbUpperBlocks.get(upper);
        } catch (Throwable t) {
            hbHeight = null; // something is off: stop using HeightsBeta rather than fail every chunk
            return null;
        }
    }

    private static void refreshChunk(dj world, hi chunk) {
        byte[] blocks = chunk.b;
        byte[] upper = upperBlocks(world, chunk);
        int baseX = chunk.j << 4;
        int baseZ = chunk.k << 4;

        // Collect first, update after: updates can change the chunk while scanning.
        int[] hits = new int[64];
        int n = 0;
        for (int i = 0; i < blocks.length; i++) {
            int id = blocks[i] & 0xFF;
            if (metaMask[id] != 0) {
                if (n == hits.length) {
                    hits = Arrays.copyOf(hits, hits.length * 2);
                }
                hits[n++] = i;
            }
        }
        if (upper != null) {
            for (int i = 0; i < upper.length; i++) {
                int id = upper[i] & 0xFF;
                if (metaMask[id] != 0) {
                    if (n == hits.length) {
                        hits = Arrays.copyOf(hits, hits.length * 2);
                    }
                    hits[n++] = i | UPPER;
                }
            }
        }

        int dust = 0, torches = 0, repeaters = 0, other = 0;
        for (int h = 0; h < n; h++) {
            int i = hits[h];
            // chunk layout: index = x << 11 | z << 7 | y   (y - 128 in the upper half)
            int x = baseX + ((i >> 11) & 15);
            int z = baseZ + ((i >> 7) & 15);
            int y = (i & 127) + ((i & UPPER) != 0 ? 128 : 0);

            int id = world.a(x, y, z);
            if (metaMask[id] == 0 || na.m[id] == null) {
                continue;
            }
            if ((metaMask[id] >> world.c(x, y, z) & 1) == 0) {
                continue; // this metadata value is not selected in the config
            }
            if (id == WIRE) {
                // onBlockAdded recalculates the wire's power from its neighbours
                // and notifies everything around it, as when dust is placed.
                na.m[WIRE].c(world, x, y, z);
                world.h(x, y, z, WIRE); // notify this block's own neighbours
                dust++;
            } else if (id == TORCH_OFF) {
                // Schedule FIRST: the block schedules its own tick when it is notified below,
                // and the game ignores a second tick for the same block, so scheduling
                // after would silently discard schedule_delay.
                world.c(x, y, z, TORCH_OFF, scheduleDelay);
                na.m[TORCH_OFF].c(world, x, y, z);
                world.h(x, y, z, TORCH_OFF);
                torches++;
            } else if (id == TORCH_ON) {
                world.c(x, y, z, TORCH_ON, scheduleDelay);
                na.m[TORCH_ON].c(world, x, y, z);
                world.h(x, y, z, TORCH_ON); // adjacent dust/repeaters re-check their input
                torches++;
            } else if (id == REPEATER_ON) {
                world.c(x, y, z, REPEATER_ON, scheduleDelay);
                na.m[REPEATER_ON].c(world, x, y, z);
                world.h(x, y, z, REPEATER_ON);
                repeaters++;
            } else {
                // Rails, pistons and custom blocks: scheduled tick (detector rails need one),
                // the block's own neighbour check (power state of rails / pistons), and a
                // notification of everything around it.
                world.c(x, y, z, id, scheduleDelay);
                na.m[id].b(world, x, y, z, id);
                world.h(x, y, z, id);
                other++;
            }
        }
        if (dust + torches + repeaters + other > 0) {
            System.out.println("[RedstoneRefresh] chunk " + chunk.j + "," + chunk.k + ": refreshed "
                    + dust + " dust, " + torches + " torches, " + repeaters + " repeaters"
                    + (other > 0 ? ", " + other + " other" : ""));
        }
    }

    private static long pack(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }
}
