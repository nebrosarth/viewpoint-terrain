package viewpoint.terrain;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.*;

/** Supplies map-local elevation and ground classes to Viewpoint's relief fitter. */
public final class Bridge {
    public static final String FILE = "viewpoint-heights.bin";
    public static final String BAKED = "viewpoint-relief.bin";
    private static final String DECKS = "viewpoint-bridges.bin";
    private static final ThreadLocal<List<Path>> DECK_FILES = new ThreadLocal<>();
    private static volatile Map<Long, BitSet> shoulders = Map.of();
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
            Map<Long, BitSet> banks = new HashMap<>();
             for (Path dir : directories) indexShoulders(dir, blocks, banks);
            banksByPage = new java.util.concurrent.ConcurrentHashMap<>();
            grassReported.set(false);
             shoulders = banks;
             crossings = blocks;
            BridgeWater.index(blocks.keySet());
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

    // Relief marks water in four-square blocks and deliberately extends it
     // under the road. Retain the one-square grass outline from the lotpack.
     private static void indexShoulders(Path dir, Map<Long, BitSet> blocks, Map<Long, BitSet> banks) {
         Set<String> visited = new HashSet<>();
         for (long key : blocks.keySet()) {
             int cellX = (int)(key >> 32) >> 2, cellY = (int)key >> 2;
             String cell = cellX + "_" + cellY;
             if (!visited.add(cell)) continue;
             Path pack = dir.resolve("world_" + cell + ".lotpack");
             Path header = dir.resolve(cell + ".lotheader");
             if (!Files.isRegularFile(pack) || !Files.isRegularFile(header)) continue;
             try (RandomAccessFile in = new RandomAccessFile(header.toFile(), "r")) {
                 if (in.readInt() != 0x4c4f5448 || Integer.reverseBytes(in.readInt()) != 1) continue;
                 int count = Integer.reverseBytes(in.readInt());
                 if (count < 0 || count > 1000000) continue;
                 BitSet grass = new BitSet(count);
                 for (int i = 0; i < count; i++) {
                     String name = in.readLine();
                     if (name == null) throw new EOFException();
                     if (name.startsWith("blends_natural_01_")) grass.set(i);
                 }
                 in.skipBytes(8);
                 int level = -Integer.reverseBytes(in.readInt());
                 if (level < 0 || level > 32 || grass.isEmpty()) continue;
                 ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(pack)).order(ByteOrder.LITTLE_ENDIAN);
                 if (data.getInt() != 0x50544f4c || data.getInt() != 1 || data.getInt() != 1024) continue;
                 for (int chunk = 0; chunk < 1024; chunk++) {
                     int x = cellX * 256 + chunk / 32 * 8, y = cellY * 256 + chunk % 32 * 8;
                     long block = blockKey(x >> 6, y >> 6);
                     BitSet cells = blocks.get(block);
                     if (cells == null) continue;
                     data.position(Math.toIntExact(data.getLong(12 + chunk * 8)));
                     for (int k = 0; k < (level + 1) * 64; ) {
                         int n = data.getInt();
                         if (n == -1) {
                             int skip = data.getInt();
                             if (skip <= 0 || skip > 4096) throw new IOException("Invalid empty lot run");
                             k += skip;
                             continue;
                         }
                         if (n < 1 || n > data.remaining() / 4) throw new IOException("Invalid lot stack");
                         int bit = ((y & 63) + k % 8) * 64 + (x & 63) + (k % 64) / 8;
                         if (k >= level * 64 && cells.get(bit) && n > 1 && grass.get(data.getInt(data.position() + 4)))
                             banks.computeIfAbsent(block, ignored -> new BitSet(4096)).set(bit);
                         data.position(data.position() + n * 4);
                         k++;
                     }
                 }
             } catch (IOException | RuntimeException ex) {
                 log("Cannot read bridge shoulder " + pack + ": " + ex);
             }
         }
     }

     private static boolean riverTile(Object grid, Method wet, double x, double y)
             throws ReflectiveOperationException {
         int tx = (int)Math.floor(x), ty = (int)Math.floor(y);
         BitSet grass = shoulders.get(blockKey(tx >> 6, ty >> 6));
         return (grass == null || !grass.get((ty & 63) * 64 + (tx & 63))) && (boolean)wet.invoke(grid, x, y);
     }

     static boolean hasDecks() { return !crossings.isEmpty(); }

    // Loaded chunks have native DeckWater. Shell pages need both surfaces.
    public static void riverSurface(Object recipe, int blockX, int blockY, int originX, int originY) {
        underpass(recipe, blockX * 64, blockY * 64, 64, originX, originY);
    }

    private record Floor(Object page, Object uv) {
        static Floor from(Map<?, ?> tiles, Method classify, String name) throws ReflectiveOperationException {
            // FarTiles.byName is a lazy cache. The loaded chunks may be built
            // before a distant page has encountered this particular grass.
            Object tile = tiles.get(name);
            if (tile == null) tile = classify.invoke(null, name);
            if (tile == null) throw new IllegalStateException("Missing tile " + name);
            Object page = field(tile, "page").get(tile), uv = field(tile, "map").get(tile);
            if (page == null || uv == null) throw new IllegalStateException("Missing atlas for " + name);
            return new Floor(page, uv);
        }
    }

    // One curved strip per dry tile edge facing the river. Each edge has
    // exactly one owner even if the facing tile is in a different mesh page.
    private static final int[][] SIDES = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};

    // Fit a smooth slope to the raster shoreline in world coordinates.
    // Neighbouring chunks share a corner even across page boundaries.
    private record Lip(int x, int y, float nx, float ny, float run) {}

    private static Lip bankCorner(Map<Long, Lip> corners, Object grid, Method wet,
                                   Method ground, Method surface, int x, int y)
            throws ReflectiveOperationException {
        long key = blockKey(x, y);
        Lip old = corners.get(key);
        if (old != null) return old;
        double balance = 0, nx = 0, ny = 0;
        final int radius = 18;
        for (int j = -radius; j < radius; j++) {
            for (int i = -radius; i < radius; i++) {
                double dx = i + .5, dy = j + .5;
                double d2 = dx * dx + dy * dy;
                if (d2 >= radius * radius) continue;
                double w = 1 - d2 / (radius * radius);
                double weight = w * w * w;
                double sign = riverTile(grid, wet, x + dx, y + dy) ? 1 : -1;
                // The gradient of the filtered mask points out to the river.
                nx += sign * dx * weight;
                ny += sign * dy * weight;
                balance += sign * weight * w;
            }
        }
        double length = Math.hypot(nx, ny);
        if (length < 1e-5) return new Lip(x, y, 0, 0, 0);
        // Project the corner onto the zero contour of the smoothed mask.
        double shift = Math.max(-2.5, Math.min(2.5, -balance * radius * radius / (8 * length)));
        double cx = x + shift * nx / length, cy = y + shift * ny / length;
        float drop = (float)ground.invoke(grid, cx, cy) - (float)surface.invoke(grid, cx, cy);
        float run = Math.min(7f, Math.max(0, drop * .48f));
        // A dry square across the channel limits the slope's reach.
        for (int step = 3; step <= Math.ceil(run * 2); step++) {
            if (!riverTile(grid, wet, cx + nx / length * step, cy + ny / length * step)) {
                run = Math.min(run, (step - 1) * .45f);
                break;
            }
        }
        // Apply the contour correction at the foot only. The crest must
         // follow the actual outer edge, including the grassy shoulders.
         Lip lip = new Lip(x, y, (float)(nx / length), (float)(ny / length),
                 Math.max(0f, run + .8f * (float)shift));
         corners.put(key, lip);
        return lip;
    }

    private static final int BANK_ROWS = 8;

    private static final java.util.concurrent.atomic.AtomicBoolean grassReported = new java.util.concurrent.atomic.AtomicBoolean();
    private record Edge(Lip first, Lip last, int grassX, int grassY) {}

    // Beneath the roadway the square above the slope is asphalt. Borrow
    // the closest actual grassy shoulder, even across a page boundary.
    private static Edge plantedEdge(Lip first, Lip last, int x, int y) {
        int best = 16 * 16 + 1;
        Edge edge = null;
        for (int dy = -16; dy <= 16; dy++) {
            for (int dx = -16; dx <= 16; dx++) {
                int distance = dx * dx + dy * dy;
                if (distance >= best) continue;
                int tx = x + dx, ty = y + dy;
                BitSet grass = shoulders.get(blockKey(tx >> 6, ty >> 6));
                if (grass != null && grass.get((ty & 63) * 64 + (tx & 63))) {
                    best = distance;
                    edge = new Edge(first, last, tx, ty);
                    if (best == 0) return edge;
                }
            }
        }
        return edge;
    }

    private static volatile Map<Long, Map<Long, Edge>> banksByPage = new java.util.concurrent.ConcurrentHashMap<>();

    // Send only the nearby slope edges to the native grass pass. A pair of
    // endpoints encodes the same crest and horizontal reach as the wall.
    public static void grassBanks(Object pass, int reach, double x, double y) throws ReflectiveOperationException {
        Object program = field(pass, "blades").get(pass);
        Class<?> type = program.getClass();
        Method location = type.getMethod("location", String.class);
        if (!(boolean)type.getMethod("has", String.class).invoke(program, "uKnoxEdges")) return;
        int start = (int)location.invoke(program, "uKnoxLips[0]");
        if (start < 0) return;
        float[] lips = new float[96 * 12];
        int used = 0;
        var pages = banksByPage;
        int range = reach + 10;
        for (int bx = (int)(x - range) >> 6; bx <= (int)(x + range) >> 6; bx++) {
            for (int by = (int)(y - range) >> 6; by <= (int)(y + range) >> 6; by++) {
                Map<Long, Edge> page = pages.get(blockKey(bx, by));
                if (page == null) continue;
                for (Edge edge : page.values()) {
                    if (Math.hypot(edge.first.x - x, edge.first.y - y) > range || used == lips.length) continue;
                    for (Lip lip : List.of(edge.first, edge.last)) {
                        lips[used++] = lip.x;
                        lips[used++] = lip.y;
                        lips[used++] = lip.nx * lip.run;
                        lips[used++] = lip.ny * lip.run;
                    }
                    lips[used++] = edge.grassX;
                    lips[used++] = edge.grassY;
                    lips[used++] = 0;
                    lips[used++] = 0;
                }
            }
        }
        if (used > 0) {
            Class<?> gl = type.getClassLoader().loadClass("org.lwjgl.opengl.GL20");
            gl.getMethod("glUniform4fv", int.class, float[].class).invoke(null, start, Arrays.copyOf(lips, used));
        }
         type.getMethod("set", String.class, float.class).invoke(program, "uKnoxEdges", used / 12f);
         if (used > 0 && grassReported.compareAndSet(false, true))
             log("Native bridge grass: " + used / 12 + " slope edges at " + (int)x + "," + (int)y);
    }

    private static Object bankWall(Object floor, Lip first, Lip last, float x, float y)
            throws ReflectiveOperationException {
        int panels = BANK_ROWS;
        Class<?> mesh = floor.getClass();
        float[] tile = (float[])mesh.getField("data").get(floor);
        // The shell cooker retains triangle vertices 0,1,2,5 as a quad.
        // Reverse the winding around corner 0 so both faces keep four corners.
        int[] triangles = {0, 1, 2, 0, 2, 3};
        float[] data = new float[panels * 2 * triangles.length * 8];
        int offset = 0;
        for (int row = 0; row < panels; row++) {
            for (int face = 1; face >= -1; face -= 2) {
                for (int index : triangles) {
                    int corner = (face * index) & 3;
                    int u = corner == 1 || corner == 2 ? 1 : 0;
                    int v = corner < 2 ? 0 : 1;
                    Lip lip = u == 0 ? first : last;
                    float t = (row + v) / (float)BANK_ROWS;
                    float reach = lip.run * t * (1.35f - .35f * t);
                    data[offset++] = lip.x - x + reach * lip.nx;
                    data[offset++] = -t;
                    data[offset++] = lip.y - y + reach * lip.ny;
                    int texel = (corner == 3 ? 5 : corner) * 8;
                     data[offset++] = tile[texel + 3];
                     data[offset++] = tile[texel + 4];
                     // Preserve the slope in the normal so the shader can
                     // recover the same crest for every row of this strip.
                    float slope = lip.run / 15f;
                    float scale = face / (float)Math.sqrt(1 + slope * slope);
                    data[offset++] = -scale * lip.nx;
                    data[offset++] = scale * slope;
                    data[offset++] = -scale * lip.ny;
                }
            }
        }
        var constructor = mesh.getDeclaredConstructor(float[].class);
        constructor.setAccessible(true);
        return constructor.newInstance((Object)data);
    }

    public static void underpass(Object recipe, int sx, int sy, int size, int originX, int originY) {
        BitSet cells = crossings.get(blockKey(sx >> 6, sy >> 6));
        if (cells == null) return;
        try {
            ClassLoader loader = recipe.getClass().getClassLoader();
            Object grid = loader.loadClass("viewpoint.render.FarRelief").getMethod("walls").invoke(null);
            if (grid == null) return;
            Method lookup = loader.loadClass("viewpoint.far.FarTiles").getDeclaredMethod("byName");
            lookup.setAccessible(true);
            Map<?, ?> tiles = (Map<?, ?>)lookup.invoke(null);
            Method classify = loader.loadClass("viewpoint.far.FarTiles").getDeclaredMethod("classify", String.class);
            classify.setAccessible(true);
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
            int rivers = 0, banks = 0, faces = 0;
            Map<Long, Lip> corners = new HashMap<>();
            Floor water = null, grass = null;
            Map<Long, Edge> edges = new HashMap<>();
            for (int row = 0; row < size; row++) {
                int start = ((sy + row) & 63) * 64 + (sx & 63);
                for (int i = cells.nextSetBit(start); i >= 0 && i < start + size; i = cells.nextSetBit(i + 1)) {
                    double x = sx + (i - start) + .5, y = sy + row + .5;
                    boolean submerged = riverTile(grid, wet, x, y);
                    if (submerged && size == 8) continue;
                    float deck = (float)ground.invoke(grid, x, y);
                    float river = (float)surface.invoke(grid, x, y);
                    if (deck - river < .25f) continue;
                    if (submerged) {
                        if (water == null) water = Floor.from(tiles, classify, "blends_natural_02_0");
                        place.invoke(null, recipe, water.page, mesh, water.uv, (float)x - originX,
                                (float)y - originY, 0f, 2052 | BridgeWater.RIVER);
                        rivers++;
                    } else {
                        if (grass == null) grass = Floor.from(tiles, classify, "blends_natural_01_16");
                        place.invoke(null, recipe, grass.page, mesh, grass.uv, (float)x - originX,
                                (float)y - originY, 0f, 4 | BridgeWater.BANK);
                        banks++;
                        for (int side = 0; side < SIDES.length; side++) {
                            int dx = SIDES[side][0], dy = SIDES[side][1];
                            if (!riverTile(grid, wet, x + dx, y + dy)) continue;
                            int cx = (int)(x + .5 * dx + .5 * dy);
                            int cy = (int)(y + .5 * dy - .5 * dx);
                            Lip first = bankCorner(corners, grid, wet, ground, surface, cx, cy);
                            Lip last = bankCorner(corners, grid, wet, ground, surface, cx - dy, cy + dx);
                            Object wall = bankWall(mesh, first, last, (float)x, (float)y);
                            place.invoke(null, recipe, grass.page, wall, grass.uv, (float)x - originX,
                                    (float)y - originY, 0f, BridgeWater.WALL);
                            faces++;
                            if (deck - river >= 3f) {
                                Edge edge = plantedEdge(first, last, (int)x, (int)y);
                                if (edge != null) edges.put(blockKey((int)x * 4 + side, (int)y), edge);
                            }
                        }
                    }
                }
            }
            if (!edges.isEmpty()) {
                banksByPage.computeIfAbsent(blockKey(sx >> 6, sy >> 6),
                        ignored -> new java.util.concurrent.ConcurrentHashMap<>()).putAll(edges);
            }
            BridgeWater.reportSurface(rivers, banks);
            BridgeWater.reportFace(faces, sx, sy, size);
        } catch (ReflectiveOperationException | IllegalStateException ex) {
            BridgeWater.reportMissing("Cannot draw surface under bridge: " + ex);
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
            crossings = Map.of();
            BridgeWater.index(Set.of());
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
