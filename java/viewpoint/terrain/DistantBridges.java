package viewpoint.terrain;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bridge silhouettes in Viewpoint's distant terrain pages. A page is replaced
 * by the native chunk renderer as the player approaches the crossing. */
public final class DistantBridges {
    private DistantBridges() {}
    private static final String FILE = "viewpoint-bridge-lod.bin";
    private static final AtomicBoolean warned = new AtomicBoolean();
    private static volatile Map<Long,List<Beam>> pages = Map.of();
    private record Paint(String sprite, int u, int v) {}
    private record Beam(Paint paint, float x, float y, float z, float dx, float dy, float dz, float size) {}
    private static long key(int x, int y) { return ((long)x << 32) | (y & 0xffffffffL); }

    private static volatile Map<Long,List<Beam>> loadedChunks = Map.of();
    private static final AtomicBoolean firstPage = new AtomicBoolean();
    private static final AtomicBoolean firstChunk = new AtomicBoolean();

    // Loaded chunks mask the distant shell even outside the model pack ring.
    // The local recipe uses coordinates relative to the 8-square chunk.
    public static void loaded(Object recipe, Object chunk, boolean packs) throws ReflectiveOperationException {
        Map<Long,List<Beam>> chunks = loadedChunks;
        if (!Bridge.hasDecks() && (packs || chunks.isEmpty())) return;
        Class<?> type = chunk.getClass();
        int x = type.getField("wx").getInt(chunk), y = type.getField("wy").getInt(chunk);
        Bridge.underpass(recipe, x * 8, y * 8, 8, x * 8, y * 8);
        if (packs) return;
        List<Beam> beams = chunks.get(key(x,y));
        if (beams != null) emit(recipe, beams, x*8, y*8, firstChunk, "loaded");
    }

    static void load(List<Path> paths) {
        Map<Long,List<Beam>> index = new HashMap<>();
        for (Path path : paths) {
            Path file = path.resolveSibling(FILE);
            if (!Files.isRegularFile(file)) continue;
            try {
                long bytes = Files.size(file);
                if (bytes < 5 || bytes > 32_000_000) throw new IOException("invalid span file length");
                byte[] data = Files.readAllBytes(file);
                Map<Long,List<Beam>> local = read(data);
                local.forEach((k,v) -> index.computeIfAbsent(k, unused -> new ArrayList<>()).addAll(v));
                System.out.println("[ViewpointTerrain] Distant bridges: " + local.size() + " blocks in " + file);
            } catch (IOException e) {
                System.out.println("[ViewpointTerrain] Cannot load " + file + ": " + e);
            }
        }
        Map<Long,List<Beam>> chunks = new HashMap<>();
        for (List<Beam> page : index.values()) {
            for (Beam beam : page) {
                long id = key((int)beam.x >> 3, (int)beam.y >> 3);
                chunks.computeIfAbsent(id, unused -> new ArrayList<>()).add(beam);
            }
        }
        loadedChunks = chunks;
        pages = index;
        firstPage.set(false);
        firstChunk.set(false);
        warned.set(false);
        System.out.println("[ViewpointTerrain] Ready: " + chunks.size() + " bridge chunks, "
                + index.size() + " shell blocks");
    }

    private static Map<Long,List<Beam>> read(byte[] data) throws IOException {
        Map<Long,List<Beam>> result = new HashMap<>();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        if (in.readInt() != 0x4b424c31) throw new IOException("invalid KBL1");
        Map<Integer,Paint> paints = new HashMap<>();
        int count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) {
            String code = new String(in.readNBytes(4), java.nio.charset.StandardCharsets.US_ASCII);
            if (!code.matches("[rbgs]r[0-9a-e]{2}")) throw new IOException("invalid rail");
            paints.put((int)code.charAt(0), new Paint("knoxbridge_" + code + "_0",
                        in.readUnsignedShort(), in.readUnsignedShort()));
        }
        while (in.available() > 0) {
            Paint paint = paints.get(in.readUnsignedByte());
            float x = in.readFloat(), y = in.readFloat(), z = in.readFloat();
            float dx = in.readFloat()-x, dy = in.readFloat()-y, dz = in.readFloat()-z;
            float size = in.readFloat();
            float length = dx*dx + dy*dy + dz*dz;
            if (paint == null || !(x >= 0 && x < 65536 && y >= 0 && y < 65536
                    && z >= 0 && z < 128 && length > 0 && length < 1024 && size > 0 && size <= 1))
                throw new IOException("invalid steel member");
            long block = key((int)x >> 6, (int)y >> 6);
            result.computeIfAbsent(block, unused -> new ArrayList<>())
                  .add(new Beam(paint, x,y,z,dx,dy,dz,size));
        }
        return result;
    }

    // Two perpendicular, double-sided strips per beam. Heights in the map
    // are metres, while the scene uses sqrt(6) units per three-metre storey.
    static float[] geometry(Beam b) {
        float[] axis = {b.dx, b.dz * (float)Math.sqrt(6) / 3, b.dy};
        float[] side = {axis[2], 0, -axis[0]};
        if (axis[0] == 0 && axis[2] == 0) side[0] = 1;
        normalize(side);
        float[] up = cross(axis, side);
        normalize(up);
        float[] vertices = new float[24 * 8];
        int offset = 0;
        for (int plane = 0; plane < 2; plane++) {
            float[] across = plane == 0 ? side : up;
            float[] normal = cross(axis, across);
            normalize(normal);
            for (int face : new int[]{1,-1}) {
                for (int corner : new int[]{0,1,2,0,2,3}) {
                    int c = face == 1 ? corner : 3-corner;
                    float t = c == 1 || c == 2 ? 1 : 0;
                    float sign = c < 2 ? -.5f : .5f;
                    for (int j=0; j<3; j++) vertices[offset+j] = axis[j]*t + sign*b.size*across[j];
                    for (int j=0; j<3; j++) vertices[offset+5+j] = face*normal[j];
                    offset += 8;
                }
            }
        }
        return vertices;
    }

    private static float[] cross(float[] a, float[] b) {
        return new float[]{a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0]};
    }

    private static void normalize(float[] v) {
        float length = (float)Math.sqrt(v[0]*v[0]+v[1]*v[1]+v[2]*v[2]);
        for (int i=0; i<3; i++) v[i] /= length;
    }

    private record Finish(Object page, float[] uv) {}
    private static Finish finish(ClassLoader loader, Paint paint) throws ReflectiveOperationException {
        Class<?> manager = loader.loadClass("zombie.iso.sprite.IsoSpriteManager");
        Object sprite = manager.getMethod("getSprite", String.class).invoke(manager.getField("instance").get(null), paint.sprite);
        if (sprite == null) throw new IllegalStateException("Missing " + paint.sprite);
        Class<?> dir = loader.loadClass("zombie.iso.IsoDirections");
        Object tex = sprite.getClass().getMethod("getTextureForCurrentFrame", dir).invoke(sprite, dir.getField("N").get(null));
        Class<?> type = loader.loadClass("zombie.core.textures.Texture");
        // ShellArena quantizes the atlas rectangle to UNORM16, while UVs
        // stay floats. A point-sized rectangle fails sampleSprite's bounds test.
        float du = 1f / (int)type.getMethod("getWidthHW").invoke(tex);
        float dv = 1f / (int)type.getMethod("getHeightHW").invoke(tex);
        float left = (float)type.getMethod("getXStart").invoke(tex) + paint.u * du;
        float top = (float)type.getMethod("getYStart").invoke(tex) + paint.v * dv;
        float[] uv = {left, top, left + du, top + dv, left + du * .5f, top + dv * .5f, 0, 0, 1, 0, 0};
        return new Finish(type.getMethod("getTextureId").invoke(tex), uv);
    }

    private static final ThreadLocal<Long> cell = new ThreadLocal<>();

    public static void enterCell(int x, int y) {
        cell.set(key(x, y));
    }

    public static void leaveCell() { cell.remove(); }

    public static void shell(Object recipe, int localX, int localY) {
        Long origin = cell.get();
        if (origin == null) return;
        int cellX = (int)(origin >> 32), cellY = origin.intValue();
        int bx = cellX * 4 + localX, by = cellY * 4 + localY;
        draw(recipe, bx, by, cellX * 256, cellY * 256);
        Bridge.riverSurface(recipe, bx, by, cellX * 256, cellY * 256);
    }

    private static void draw(Object recipe, int bx, int by, int originX, int originY) {
        List<Beam> beams = pages.get(key(bx,by));
        if (beams != null) emit(recipe, beams, originX, originY, firstPage, "shell");
    }

    private static void emit(Object recipe, List<Beam> beams, int originX, int originY,
                              AtomicBoolean first, String pass) {
        try {
            Class<?> type = recipe.getClass();
            ClassLoader loader = type.getClassLoader();
            Class<?> mesh = loader.loadClass("viewpoint.world.TileMesh");
            Constructor<?> constructor = mesh.getDeclaredConstructor(float[].class);
            constructor.setAccessible(true);
            Method place = type.getMethod("place", type, loader.loadClass("zombie.core.textures.TextureID"),
                    mesh, float[].class, float.class, float.class, float.class, int.class);
            Map<Paint,Finish> materials = new HashMap<>();
            for (Beam b : beams) {
                Finish f = materials.get(b.paint);
                if (f == null) {
                    f = finish(loader,b.paint);
                    materials.put(b.paint,f);
                }
                Object shape = constructor.newInstance((Object)geometry(b));
                place.invoke(null, recipe, f.page, shape, f.uv, b.x - originX, b.y - originY, b.z * (float)Math.sqrt(6)/3, 0);
            }
            if (first.compareAndSet(false, true))
                System.out.println("[ViewpointTerrain] Bridge " + pass + " at " + originX + "," + originY + " emitted " + beams.size() + " beams");
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (warned.compareAndSet(false,true))
                System.out.println("[ViewpointTerrain] Distant bridge unavailable: " + e);
        }
    }
}
