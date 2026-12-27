package viewpoint.terrain;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keep the coarse river mesh below the driving surface in Viewpoint. */
public final class BridgeWater {
    private BridgeWater() {}

    // Separate the two under-deck materials from the tagged road surface.
    static final int RIVER = 1 << 29;
    static final int BANK = 1 << 28;
    static final int WALL = 1 << 27;
    private static final String UNIFORM = "uKnoxRiver";
    private record Bounds(float minX, float minY, float maxX, float maxY) {}
    private static volatile Bounds bounds = new Bounds(0, 0, -1, -1);
    private record Uniforms(Method has, Method set) {}
    private static volatile Uniforms uniforms;
    private static final AtomicBoolean reported = new AtomicBoolean();
    private static final AtomicBoolean shore = new AtomicBoolean();
    private static final AtomicBoolean missing = new AtomicBoolean();

    static void reportSurface(int rivers, int banks) {
        if (rivers > 0 && reported.compareAndSet(false, true))
            Bridge.log("River beneath distant bridge: " + rivers + " tiles in first page");
        if (banks > 0 && shore.compareAndSet(false, true))
            Bridge.log("Bridge bank: " + banks + " grass tiles in first section");
    }

    private static final AtomicBoolean nearFace = new AtomicBoolean();
    private static final AtomicBoolean farFace = new AtomicBoolean();

    static void reportFace(int count, int x, int y, int size) {
        if (count > 0 && (size == 8 ? nearFace : farFace).compareAndSet(false, true))
            Bridge.log("Vertical grass face: " + count + " edges in " + size + "x" + size + " at " + x + "," + y);
    }

    static void reportMissing(String reason) {
        if (missing.compareAndSet(false, true)) Bridge.log(reason);
    }

    static void index(Set<Long> blocks) {
        nearFace.set(false);
        farFace.set(false);
        reported.set(false);
        shore.set(false);
        missing.set(false);
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = -1, maxY = -1;
        for (long block : blocks) {
            int x = (int)(block >> 32), y = (int)block;
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
        }
        // Include the neighbouring coarse samples used across a page seam.
        bounds = blocks.isEmpty() ? new Bounds(0, 0, -1, -1)
                : new Bounds(minX * 64 - 32, minY * 64 - 32, maxX * 64 + 96, maxY * 64 + 96);
    }

    public static void configure(Object program) throws ReflectiveOperationException {
        Uniforms methods = uniforms;
        Class<?> type = program.getClass();
        if (methods == null || methods.set.getDeclaringClass() != type) {
            methods = new Uniforms(type.getMethod("has", String.class),
                    type.getMethod("set", String.class, float.class, float.class, float.class, float.class));
            uniforms = methods;
        }
        if (!(boolean)methods.has.invoke(program, UNIFORM)) return;
        Bounds b = bounds;
        methods.set.invoke(program, UNIFORM, b.minX, b.minY, b.maxX, b.maxY);
    }

    private static final String REGION = """
        uniform vec4 uKnoxRiver;
        bool knoxCrossing(vec2 world) {
            return uReliefGrid.z > 0.0 && all(greaterThanEqual(world, uKnoxRiver.xy))
                && all(lessThanEqual(world, uKnoxRiver.zw));
        }
        """;

    // Coarse terrain samples every 32 tiles. A single elevated road sample
    // can pull a whole strip of river up to the deck. Use the water field at
    // submerged nodes. Keep the fine road profile for the separate shell.
    private static final String GROUND = REGION + """
        float knoxGround(vec2 world) {
            float land = reliefCoarse(world);
            if (!knoxCrossing(world)) return land;
            float river = reliefWater(world);
            if (land > river && reliefFlow(world).w >= 0.5) return river;
            return land;
        }
        """;

    // The fitted height field contains the road. Sample across it in both
    // directions and use the lower cross-section to reconstruct the bank.
    // Shared tile corners must sample identical world positions at every LOD.
    private static final String SHORE = """
        float knoxBank(vec2 world) {
            float river = reliefWater(world);
            float deck = relief(world);
            float land = deck;
            for (int i = 1; i <= 3; i++) {
                vec2 stepX = vec2(16.0 * float(i), 0.0);
                float ew = 0.5 * (relief(world + stepX) + relief(world - stepX));
                float ns = 0.5 * (relief(world + stepX.yx) + relief(world - stepX.yx));
                land = min(land, min(ew, ns));
            }
            return min(deck, max(river, land));
        }
        """;

    // TileMesh supplies a 0..-1 vertical coordinate. Remove that marker
    // from the scene position before lifting the face to its physical height.
    private static final String WALL_LIFT = """
        float knoxAbutment(vec2 world, float y, vec3 normal) {
            // Recover the crest before sampling relief. Sampling directly
            // along the slope would pick up the elevated road a second time.
            float t = clamp(-y, 0.0, 1.0);
             float run = 15.0 * abs(normal.y) / max(length(normal.xz), 0.001);
            vec2 inward = sign(normal.y) * normal.xz / max(length(normal.xz), 0.001);
            vec2 crest = world + inward * (run * t * (1.35 - 0.35 * t));
            return mix(knoxCrest(crest), reliefWater(crest) - 0.3 * uReliefGrid.z, t) - y / SQRT6;
        }
        """;

    private static final String SHELL = REGION + SHORE + """
        float knoxCrest(vec2 world) {
            return reliefFlow(world).w >= 0.5 ? relief(world) : reliefShell(world);
        }
        """ + WALL_LIFT + """
        float knoxShell(vec2 world, int flags, float y, vec3 normal) {
            if ((flags & %d) != 0) return reliefWater(world);
            if ((flags & %d) != 0) return knoxBank(world);
            if (!knoxCrossing(world)) return reliefShell(world);
            if ((flags & %d) != 0) return knoxAbutment(world, y, normal);
            return reliefFlow(world).w >= 0.5 ? relief(world) : reliefShell(world);
        }
        """.formatted(RIVER, BANK, WALL);

    // A baked floor mixes road and river in one triangle. Moving its vertices
    // alone leaves the water-coloured part hanging from the edge of the road.
    // Use the unfiltered square colour just as Viewpoint does for farWaterAt.
    private static final String CUT = REGION + """
        bool knoxRaisedWater(vec2 world, vec3 art, int flags) {
            if ((flags & FLAG_BAKED_FLOOR) == 0 || !knoxCrossing(world)) return false;
            if (art.b < art.g || art.b <= art.r + 12.0 / 255.0) return false;
            return relief(world) > reliefWater(world) + 0.25 * uReliefGrid.z
                && reliefFlow(world).w >= 0.5;
        }
        """;

    // Give Viewpoint's grass generator extra planting squares on the bank.
    // Reuse a real nearby grass tile (palette, kind and density), then let the
    // normal grass pass handle blade selection, wind, lighting and distance.
    private static String grassPass(String source) {
        String main = "void main() {";
        String start = "vec2 place = vec2(square) + h.xy;";
        String tile = "uint value = valueAt(square);";
        String root = "vec3 foot = reliefLifted(vec3(-place.x, 0.0, -place.y) - uSceneOrigin);";
        String edge = "edge = edgeOf(place, square, grass, ragged, value)";
        if (!source.contains(main) || !source.contains(start) || !source.contains(tile)
                || !source.contains(root) || !source.contains(edge)) return source;
        return source.replace(main, """
            uniform float uKnoxEdges;
            uniform vec4 uKnoxLips[288];

            // Match the triangles used by bankWall, including the diagonal.
            vec3 knoxRow(vec4 lip, float t) {
                vec2 xy = lip.xy + lip.zw * (t * (1.35 - 0.35 * t));
                float z = mix(relief(lip.xy), reliefWater(lip.xy) - 0.3 * uReliefGrid.z, t);
                return vec3(xy, z * SQRT6);
            }

            void knoxGrow(bool bank) {
            """)
            .replace(start, start + "\n" + """
                vec3 bankRoot = vec3(0.0);
                ivec2 donor = ivec2(0);
                if (bank) {
                    int strip = int(squareIndex) / 8;
                    int row = int(squareIndex) % 8;
                    if (strip >= int(uKnoxEdges)) return;
                    vec4 a = uKnoxLips[strip * 3], b = uKnoxLips[strip * 3 + 1];
                    square = ivec2(a.xy + b.xy) + ivec2(0, row * 7919);
                    h = grassHash(square, k);
                    float t = float(row) / 8.0;
                    vec3 p = knoxRow(a, t), q = knoxRow(b, t);
                    vec3 r = knoxRow(b, t + 0.125), s = knoxRow(a, t + 0.125);
                    bankRoot = h.x > h.y ? p + (q - p) * h.x + (r - q) * h.y
                                          : p + (r - s) * h.x + (s - p) * h.y;
                    place = bankRoot.xy;
                    donor = ivec2(uKnoxLips[strip * 3 + 2].xy);
                }
                """)
            .replace(tile, """
                uint value = valueAt(bank ? donor : square);
                 if (bank) {
                     // The slope has no baked ground sample. A mixed tile with
                     // unknown ground is treated as fully covered by Viewpoint.
                    value &= ~(1u << 19);
                     if ((value & 65535u) == 0u) return;
                 }
                 """)
            .replace(root, root + "\n  if (bank) foot = vec3(-place.x, bankRoot.z, -place.y) - uSceneOrigin;")
            .replace(edge, "edge = bank ? EDGE_FULL : edgeOf(place, square, grass, ragged, value)")
            .replace("tileColour, !grass,", "tileColour, bank || !grass,")
            + """
            void main() {
                knoxGrow(false);
                // The native store checks tier capacity. Each distance band
                // accepts only the roots inside its own inner/outer radii.
                if (uFinish == 0 && uKnoxEdges > 0.0 && uReliefGrid.z > 0.0) knoxGrow(true);
            }
            """;
    }

    public static String patch(String file, String source) {
        if (source == null || source.contains(UNIFORM) || source.contains("uKnoxEdges") || source.contains("float knoxBank(")) return source;
        return switch (file) {
            case "grass_blades.comp" -> grassPass(source);
            case "lib/mesh_vertex.glsl" -> {
                String lift = ": water ? reliefWaterLifted(scene) : reliefLifted(scene);";
                String bank = ": (v.flags & " + BANK + ") != 0 ? scene + vec3(0.0, "
                        + "knoxBank(reliefWorld(scene)) * SQRT6, 0.0)\n      " + lift;
                String include = "#include \"lib/far_relief.glsl\"";
                if (!source.contains(include) || !source.contains(lift)) yield source;
                String wall = ": (v.flags & " + WALL + ") != 0 ? scene + vec3(0.0, "
                        + "knoxAbutment(reliefWorld(scene), v.pos.y, v.normal) * SQRT6, 0.0)\n      ";
                yield source.replace(include, include + "\n" + SHORE + WALL_LIFT.replace("knoxCrest(crest)", "relief(crest)")).replace(lift, wall + bank);
            }
            case "far.frag" -> replace(source, "void main()", REGION + """
                    bool knoxRiverBed(vec2 world) {
                        return knoxCrossing(world) && reliefFlow(world).w >= 0.5
                            && relief(world) > reliefWater(world) + 0.25 * uReliefGrid.z;
                    }
                    """, "farWater(albedo, world)", "(farWater(albedo, world) || knoxRiverBed(world))");
            case "far.vert" -> replace(source, "void main()", GROUND,
                    "reliefCoarse(uCellWorld + aVertex.xy)", "knoxGround(uCellWorld + aVertex.xy)");
            case "iris/far_vertex.glsl" -> replace(source, "void fetchFarBox()", GROUND,
                    "reliefCoarse(uCellWorld + local)", "knoxGround(uCellWorld + local)");
            case "far_shell.vert" -> replace(source, "void main()", SHELL,
                    "reliefShell(cell.xy + vLocal.xz)", "knoxShell(cell.xy + vLocal.xz, aFlags, aPos.y, aNormal)");
            case "iris/far_shell_vertex.glsl" -> replace(source, "void fetchFarShell()", SHELL,
                    "reliefShell(vCellWorld + vLocal.xz)", "knoxShell(vCellWorld + vLocal.xz, aFlags, aPos.y, aNormal)");
            case "far_shell.frag", "gbuffer_shell.frag" -> {
                String normal = "vec3 normal = reliefNormalAt(vNormal, vCellWorld + vLocal.xz);";
                // The native water test compares the raised road against the
                // river and rejects it. Only explicit under-deck quads bypass it.
                String water = "shellWater(ground, vCellWorld + vLocal.xz)";
                source = source.replace(water, "((vFlags & " + RIVER + ") != 0 || " + water + ")");
                yield replace(source, "void main()", CUT, normal,
                        "if (knoxRaisedWater(vCellWorld + vLocal.xz, ground, vFlags)) discard;\n  " + normal);
            }
            default -> source;
        };
    }

    private static String replace(String source, String entry, String helper, String call, String replacement) {
        if (!source.contains(entry) || !source.contains(call)) return source;
        return source.replace(entry, helper + entry).replace(call, replacement);
    }
}
