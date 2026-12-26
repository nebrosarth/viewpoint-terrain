package viewpoint.terrain;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Supplies map-local elevation and ground classes to Viewpoint's relief fitter. */
public final class Bridge {
    public static final String FILE = "viewpoint-heights.bin";
    public static final String BAKED = "viewpoint-relief.bin";
    private static final String DECKS = "viewpoint-bridges.bin";
    private static final ThreadLocal<List<Path>> DECK_FILES = new ThreadLocal<>();
    private static volatile Map<Long, BitSet> crossings = Map.of();
    private static final ThreadLocal<Path> PACKAGED = new ThreadLocal<>();
    private static final int GRID_STEP = 4;
    private static final int MAX_NODES = 64_000_000;
    private static final ThreadLocal<List<Terrain>> FITTING = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> READING_ROADS = new ThreadLocal<>();
    private static Integer originalHillsMode;
    private static volatile Object heightSetting;
    private static volatile Thread reliefThread;

    public static void enterFrame() {
        if (heightSetting != null) reliefThread = Thread.currentThread();
    }

    public static void leaveFrame() {
        reliefThread = null;
    }

    public static float displayHeight(Object setting, float value) {
        return setting == heightSetting && Thread.currentThread() == reliefThread ? value * 2f : value;
    }

    private Bridge() {}

    private record Terrain(Path file, int x, int y, int width, int height, int step,
                           int nx, int ny, int gx, int gy, float[] heights, byte[] ground) {
        static Terrain read(Path path) throws IOException {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                if (in.readInt() != 0x4b4d4831) throw new IOException("invalid KMH1 header");
                int x = in.readInt(), y = in.readInt(), w = in.readInt(), h = in.readInt(), step = in.readInt();
                int nx = in.readInt(), ny = in.readInt(), gx = in.readInt(), gy = in.readInt();
                long nodes = (long)nx * ny, groundSize = (long)gx * gy;
                if (x < 0 || y < 0 || w <= 0 || h <= 0 || step <= 0 || x % GRID_STEP != 0 || y % GRID_STEP != 0
                        || (long)x + w >= 16384L * GRID_STEP || (long)y + h >= 16384L * GRID_STEP
                        || nx != ((long)w + step - 1) / step + 1 || ny != ((long)h + step - 1) / step + 1
                        || gx != ((long)w + GRID_STEP - 1) / GRID_STEP || gy != ((long)h + GRID_STEP - 1) / GRID_STEP
                        || nodes > MAX_NODES || groundSize > MAX_NODES
                        || Files.size(path) != 40L + nodes * 4 + groundSize) {
                    throw new IOException("invalid elevation dimensions");
                }
                float[] heights = new float[(int)nodes];
                for (int i = 0; i < heights.length; i++) {
                    heights[i] = in.readFloat();
                    if (!Float.isFinite(heights[i])) throw new IOException("non-finite height");
                    // Viewpoint stores ground height as unsigned centimetres.
                    heights[i] = Math.max(0, heights[i]);
                }
                byte[] ground = in.readNBytes((int)groundSize);
                if (ground.length != groundSize || in.read() != -1) throw new IOException("truncated terrain");
                for (byte kind : ground) if (kind < 0 || kind > 5) throw new IOException("invalid ground class");
                return new Terrain(path, x, y, w, h, step, nx, ny, gx, gy, heights, ground);
            }
        }

        float at(int worldX, int worldY) {
            double px = (worldX - x) / (double)step, py = (worldY - y) / (double)step;
            int ix = Math.min(nx - 2, (int)px), iy = Math.min(ny - 2, (int)py);
            float fx = (float)(px - ix), fy = (float)(py - iy);
            int i = iy * nx + ix;
            return (heights[i] * (1-fx) + heights[i+1] * fx) * (1-fy)
                 + (heights[i+nx] * (1-fx) + heights[i+nx+1] * fx) * fy;
        }
    }

    public static boolean hasTerrain(String directory) {
        return directory != null && Files.isRegularFile(Path.of(directory).resolve(FILE));
    }

    private static List<Path> files(List<?> headers) {
        SortedSet<Path> paths = new TreeSet<>();
        for (Object header : headers) {
            if (header instanceof File file && file.getParentFile() != null) {
                Path path = file.getParentFile().toPath().resolve(FILE).toAbsolutePath().normalize();
                if (Files.isRegularFile(path)) paths.add(path);
            }
        }
        return List.copyOf(paths);
    }

    /** Invalidate Viewpoint's own baked relief when our per-map input changes. */
    public static long digest(long original, List<?> headers) {
        PACKAGED.remove();
        try {
            List<Path> paths = files(headers);
            // Viewpoint also fingerprints vanilla directories during play.
            // Only a terrain source can replace the active set of spans.
            if (paths.isEmpty()) return original;
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update("Viewpoint terrain fitter v4".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Map<Long, BitSet> blocks = new HashMap<>();
            Set<Path> directories = new HashSet<>();
            for (Path path : paths) {
                directories.add(path.getParent());
                hashFile(hash, path);
                Path decks = path.resolveSibling(DECKS);
                if (Files.isRegularFile(decks)) {
                    hashFile(hash, decks);
                    indexDecks(decks, blocks);
                }
                Path roads = path.resolveSibling("streets.xml");
                if (Files.isRegularFile(roads)) hashFile(hash, roads);
            }
            // The original Viewpoint digest only considers headers within its
            // shipped Kentucky grid. Include our active headers regardless of
            // placement so rebuilding a building invalidates its old pad.
            SortedSet<Path> customHeaders = new TreeSet<>();
            for (Object item : headers) {
                if (item instanceof File file) {
                    Path path = file.toPath().toAbsolutePath().normalize();
                    if (directories.contains(path.getParent())) customHeaders.add(path);
                }
            }
            for (Path path : customHeaders) {
                hash.update(path.getFileName().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                hashFile(hash, path);
            }
            crossings = blocks;
            DistantBridges.load(paths);
            long value = java.nio.ByteBuffer.wrap(hash.digest()).getLong();
            if (paths.size() == 1) {
                Path baked = paths.get(0).resolveSibling(BAKED);
                if (Files.isRegularFile(baked)) {
                    PACKAGED.set(baked);
                    return value;
                }
            }
            return original ^ value;
        } catch (Exception ex) {
            log("Cannot fingerprint map elevation: " + ex);
            return original;
        }
    }

    private static long blockKey(int x, int y) {
        return ((long)x << 32) | (y & 0xffffffffL);
    }

    // Shell pages are 64 squares wide. Index only the neighbourhood of
    // generated bridge decks, including the last row of interpolated cells.
    private static void indexDecks(Path path, Map<Long, BitSet> blocks) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            if (in.readInt() != 0x4b4d4231) throw new IOException("Invalid KMB1 header");
            while (in.available() > 0) {
                in.skipNBytes(28);
                int count = in.readInt();
                if (count < 0 || count > MAX_NODES) throw new IOException("Invalid deck size");
                for (int i = 0; i < count; i++) {
                    int gx = in.readInt(), gy = in.readInt();
                    in.skipNBytes(8);
                    if (gx < 0 || gy < 0 || gx >= 16384 || gy >= 16384)
                        throw new IOException("Invalid deck coordinate");
                    for (int y = gy * GRID_STEP - GRID_STEP; y < gy * GRID_STEP + GRID_STEP; y++) {
                        for (int x = gx * GRID_STEP - GRID_STEP; x < gx * GRID_STEP + GRID_STEP; x++) {
                            long key = blockKey(x >> 6, y >> 6);
                            blocks.computeIfAbsent(key, k -> new BitSet(4096)).set((y & 63) * 64 + (x & 63));
                        }
                    }
                }
            }
        }
    }

    // DeckWater supplies the near mesh. Extend the same water plane into
    // shell pages, where the asphalt hides the river in the ground bitmap.
    public static void riverSurface(Object recipe, int blockX, int blockY, int originX, int originY) {
        BitSet cells = crossings.get(blockKey(blockX, blockY));
        if (cells == null) return;
        try {
            ClassLoader loader = recipe.getClass().getClassLoader();
            Class<?> relief = loader.loadClass("viewpoint.render.FarRelief");
            Object grid = relief.getMethod("walls").invoke(null);
            if (grid == null) return;
            Class<?> tiles = loader.loadClass("viewpoint.far.FarTiles");
            Method lookup = tiles.getDeclaredMethod("byName");
            lookup.setAccessible(true);
            Object water = ((Map<?, ?>)lookup.invoke(null)).get("blends_natural_02_0");
            if (water == null) return;
            Object page = field(water, "page").get(water);
            Object uv = field(water, "map").get(water);
            if (page == null || uv == null) return;
            Method floor = loader.loadClass("viewpoint.world.TileMeshes").getDeclaredMethod("floorMesh");
            floor.setAccessible(true);
            Object mesh = floor.invoke(null);
            Class<?> type = grid.getClass();
            Method wet = type.getMethod("wet", double.class, double.class);
            Method ground = type.getMethod("metresAt", double.class, double.class);
            Method surface = type.getMethod("waterAt", double.class, double.class);
            Method place = recipe.getClass().getMethod("place", recipe.getClass(),
                    loader.loadClass("zombie.core.textures.TextureID"), loader.loadClass("viewpoint.world.TileMesh"),
                    float[].class, float.class, float.class, float.class, int.class);
            for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) {
                float x = blockX * 64 + (i & 63) + .5f, y = blockY * 64 + (i >> 6) + .5f;
                if (!(boolean)wet.invoke(grid, (double)x, (double)y)) continue;
                float deck = (float)ground.invoke(grid, (double)x, (double)y);
                float river = (float)surface.invoke(grid, (double)x, (double)y);
                if (deck - river >= .25f)
                    place.invoke(null, recipe, page, mesh, uv, x - originX, y - originY, 0f, 2052);
            }
        } catch (ReflectiveOperationException ex) {
            log("Cannot draw river under distant deck: " + ex);
        }
    }

    public static Object packaged(Object original, Class<?> reliefFile) {
        Path path = PACKAGED.get();
        PACKAGED.remove();
        if (path == null) return original;
        try {
            Method read = reliefFile.getDeclaredMethod("read", File.class);
            read.setAccessible(true);
            Object fitted = read.invoke(null, path.toFile());
            if (fitted != null) {
                log("Opened packaged relief " + path);
                return fitted;
            }
        } catch (Exception ex) {
            log("Cannot read packaged relief: " + ex);
        }
        return original;
    }

    private static void hashFile(MessageDigest hash, Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) != -1) hash.update(buffer, 0, n);
        }
    }

    private static int number(Object obj, String name) throws ReflectiveOperationException {
        return ((Number)obj.getClass().getMethod(name).invoke(obj)).intValue();
    }

    private static Field field(Object obj, String name) throws ReflectiveOperationException {
        Field f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static boolean vanilla(List<?> headers) {
        for (Object item : headers) {
            if (item instanceof File f && f.getParentFile() != null && f.getParentFile().getName().equals("Muldraugh, KY")) return true;
        }
        return false;
    }

    public static Object[] begin(Object grid, String directory, List<?> headers) {
        DECK_FILES.remove();
        FITTING.remove();
        Object[] originalArgs = {grid, directory, headers};
        try {
            List<Path> paths = files(headers);
            if (paths.isEmpty()) return originalArgs;
            List<Terrain> terrains = new ArrayList<>();
            for (Path path : paths) terrains.add(Terrain.read(path));

            boolean preserve = vanilla(headers);
            int oldWidth = number(grid, "width"), oldHeight = number(grid, "height");
            int width = 2, height = 2;
            for (Terrain t : terrains) {
                width = Math.max(width, (int)(((long)t.x + t.width + GRID_STEP - 1) / GRID_STEP + 1));
                height = Math.max(height, (int)(((long)t.y + t.height + GRID_STEP - 1) / GRID_STEP + 1));
            }
            // A small map beside Kentucky may be tens of thousands of tiles
            // east of it. Keep world coordinates, but skip Kentucky fitting
            // when the combined rectangle would exhaust the game's heap.
            Runtime runtime = Runtime.getRuntime();
            long available = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
            long combined = (long)Math.max(width, oldWidth) * Math.max(height, oldHeight);
            if (preserve && combined > Math.min(MAX_NODES, available / 80)) {
                preserve = false;
                Set<Path> folders = new HashSet<>();
                for (Path path : paths) folders.add(path.getParent());
                headers = headers.stream().filter(item -> item instanceof File f
                        && folders.contains(f.toPath().toAbsolutePath().normalize().getParent())).toList();
                directory = paths.get(0).getParent().toString();
                log("Fitting only generated maps at their original coordinates; Kentucky relief omitted for memory");
            }
            if (preserve) {
                width = Math.max(width, oldWidth);
                height = Math.max(height, oldHeight);
            }
            long nodes = (long)width * height;
            if (nodes > MAX_NODES || width > 16384 || height > 16384) {
                throw new IOException("Viewpoint grid is too large; use a standalone map or an origin closer to the world edge");
            }
            // Fitting uses several full-grid float/boolean working arrays in
            // addition to the resulting relief field. Leave room for them and
            // the game rather than exhausting the Java heap on distant maps.
            if (nodes > available / 64) {
                throw new IOException("Not enough Java heap for Viewpoint terrain fitting at " + width + "x" + height
                        + "; use standalone placement or increase the game's Java heap");
            }
            float[] values = new float[width * height];
            if (preserve) {
                float[] original = (float[])grid.getClass().getMethod("metres").invoke(grid);
                for (int y = 0; y < oldHeight; y++) System.arraycopy(original, y * oldWidth, values, y * width, oldWidth);
            }
            for (Terrain t : terrains) {
                int firstX = t.x / GRID_STEP, firstY = t.y / GRID_STEP;
                int lastX = (t.x + t.width) / GRID_STEP, lastY = (t.y + t.height) / GRID_STEP;
                for (int y = firstY; y <= lastY; y++) {
                    for (int x = firstX; x <= lastX; x++) values[y * width + x] = t.at(x * GRID_STEP, y * GRID_STEP);
                }
                log("Loaded " + t.file + " (" + t.nx + "x" + t.ny + " DEM nodes)");
            }
            Object result = grid.getClass().getConstructor(int.class, int.class, float[].class).newInstance(width, height, values);
            FITTING.set(terrains);
            DECK_FILES.set(paths.stream().map(p -> p.resolveSibling(DECKS))
                    .filter(Files::isRegularFile).toList());
            log("Viewpoint fitting grid " + width + "x" + height + ", " + terrains.size() + " map(s)");
            return new Object[]{result, directory, headers};
        } catch (Exception ex) {
            FITTING.remove();
            log("Cannot load real elevation: " + ex);
            return originalArgs;
        }
    }

    public static void end() { FITTING.remove(); }

    /** Apply after Viewpoint smooths roads and lakes. Its separate water field
     * stays flat and the camera and vehicles use the same lift as the road. */
    public static void liftDecks(Object grid) throws ReflectiveOperationException, IOException {
        List<Path> paths = DECK_FILES.get();
        DECK_FILES.remove();
        if (paths == null || paths.isEmpty()) return;
        int width = number(grid, "width"), height = number(grid, "height");
        short[] ground = (short[])field(grid, "ground").get(grid);
        Method water = grid.getClass().getMethod("waterAt", double.class, double.class);
        Method terrain = grid.getClass().getMethod("metresAt", double.class, double.class);
        for (Path path : paths) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                if (in.readInt() != 0x4b4d4231) throw new IOException("Invalid KMB1 header");
                while (in.available() > 0) {
                    double x = in.readFloat(), y = in.readFloat();
                    float start = (float)terrain.invoke(grid, (double)in.readFloat(), (double)in.readFloat());
                    float end = (float)terrain.invoke(grid, (double)in.readFloat(), (double)in.readFloat());
                    float clearance = in.readFloat();
                    int count = in.readInt();
                    if (count < 0 || count > MAX_NODES || !(clearance > 0 && clearance <= 100))
                        throw new IOException("Invalid bridge profile");
                    float river = (float)water.invoke(grid, x, y);
                    int target = Math.min(65535, Math.round((river + clearance) * 100));
                    for (int i = 0; i < count; i++) {
                        int gx = in.readInt(), gy = in.readInt();
                        float weight = in.readFloat(), approach = in.readFloat();
                        if (gx < 0 || gy < 0 || gx >= width || gy >= height
                                || !(weight >= 0 && weight <= 1 && Math.abs(approach) <= 1))
                            throw new IOException("Invalid bridge node");
                        int node = gy * width + gx;
                        int old = Short.toUnsignedInt(ground[node]);
                        float bank = approach < 0 ? start : end;
                        float deck = target + Math.abs(approach) * (bank * 100 - target);
                        ground[node] = (short)Math.round(old + weight * (deck - old));
                    }
                    log("Bridge: " + count + " nodes, water " + river + " m, deck " + target / 100f + " m");
                }
            }
        }
    }

    /** The native ground classifier normally reads a vanilla colour pyramid. */
    public static void overlayGround(Object ground) {
        List<Terrain> terrains = FITTING.get();
        if (terrains == null || ground == null) return;
        try {
            int width = field(ground, "width").getInt(ground), height = field(ground, "height").getInt(ground);
            byte[] kind = (byte[])field(ground, "kind").get(ground);
            for (Terrain t : terrains) {
                int x = t.x / GRID_STEP, y = t.y / GRID_STEP;
                int count = Math.min(t.gx, width - x), rows = Math.min(t.gy, height - y);
                if (count <= 0 || rows <= 0) continue;
                for (int j = 0; j < rows; j++) System.arraycopy(t.ground, j * t.gx, kind, (y+j)*width+x, count);
            }
        } catch (Exception ex) {
            log("Cannot supply ground classes: " + ex);
        }
    }

    /** Read streets.xml from every active generated map for native road grading. */
    public static Object mergeRoads(Object roads, File originalDirectory) {
        List<Terrain> terrains = FITTING.get();
        if (roads == null || terrains == null || READING_ROADS.get() != null) return roads;
        READING_ROADS.set(Boolean.TRUE);
        try {
            Field streets = field(roads, "streets");
            List<float[]> all = new ArrayList<>(Arrays.asList((float[][])streets.get(roads)));
            Method read = roads.getClass().getDeclaredMethod("read", File.class);
            read.setAccessible(true);
            for (Terrain t : terrains) {
                Path directory = t.file.getParent();
                if (directory.equals(originalDirectory.toPath().toAbsolutePath().normalize())) continue;
                Object other = read.invoke(null, directory.toFile());
                if (other != null) all.addAll(Arrays.asList((float[][])streets.get(other)));
            }
            Constructor<?> constructor = roads.getClass().getDeclaredConstructor(float[][].class);
            constructor.setAccessible(true);
            return constructor.newInstance((Object)all.toArray(float[][]::new));
        } catch (Exception ex) {
            log("Cannot merge road data: " + ex);
            return roads;
        } finally {
            READING_ROADS.remove();
        }
    }

    /** Keep Rolling Hills in its Viewpoint terrain mode for surveyed worlds. */
    public static synchronized void selectNativeHills() {
        try {
            Class<?> main = Class.forName("wt.rollinghills.Main");
            Class<?> terrain = Class.forName("wt.rollinghills.ViewpointTerrain");
            // Rolling Hills may have cached an unsuccessful capability probe
            // before Viewpoint's JAR was loaded. Recheck once both are present.
            Method supported = terrain.getMethod("supported");
            if (!Boolean.TRUE.equals(supported.invoke(null))) {
                Field cached = terrain.getDeclaredField("supported");
                cached.setAccessible(true);
                cached.set(null, null);
            }
            if (!Boolean.TRUE.equals(supported.invoke(null))) {
                log("Rolling Hills native terrain mode unavailable; disable Rolling Hills to use surveyed relief");
                return;
            }
            Field mode = main.getField("terrainSource");
            if (originalHillsMode == null) originalHillsMode = mode.getInt(null);
            if (mode.getInt(null) != 1) {
                mode.setInt(null, 1);
                terrain.getMethod("selection", int.class).invoke(null, 1);
                log("Rolling Hills switched to Viewpoint terrain for this world");
            }
        } catch (ClassNotFoundException ignored) {
            // Rolling Hills is optional. Viewpoint supplies the rendering.
        } catch (Exception ex) {
            log("Could not select Rolling Hills terrain mode: " + ex);
        }
    }

    public static synchronized void restoreNativeHills() {
        if (originalHillsMode == null) return;
        try {
            Class<?> main = Class.forName("wt.rollinghills.Main");
            Class<?> terrain = Class.forName("wt.rollinghills.ViewpointTerrain");
            main.getField("terrainSource").setInt(null, originalHillsMode);
            terrain.getMethod("selection", int.class).invoke(null, originalHillsMode);
        } catch (Exception ex) {
            log("Could not restore Rolling Hills mode: " + ex);
        } finally {
            originalHillsMode = null;
        }
    }

    public static void prepareMode(List<?> headers) {
        heightSetting = null;
        if (files(headers).isEmpty()) {
            restoreNativeHills();
            return;
        }
        selectNativeHills();
        try {
            Class<?> settings = Class.forName("viewpoint.far.ReliefSettings");
            Field height = settings.getDeclaredField("HEIGHT");
            height.setAccessible(true);
            heightSetting = height.get(null);
            log("Relief height multiplier x2 enabled");
        } catch (ReflectiveOperationException ex) {
            log("Cannot apply height multiplier: " + ex);
        }
    }

    public static void log(String message) { System.out.println("[ViewpointTerrain] " + message); }
}
