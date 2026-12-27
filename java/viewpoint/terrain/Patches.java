package viewpoint.terrain;

import java.io.File;
import java.util.List;
import me.zed_0xff.zombie_buddy.Patch;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

public final class Patches {
    private Patches() {}

    // Scale only the render-time height used to construct the lift and its
    // distance bands. The settings UI and cached terrain keep their own units.
    @Patch(className="viewpoint.far.Relief", methodName="frame")
    public static class FrameHeight {
        @Advice.OnMethodEnter
        public static void enter() { Bridge.enterFrame(); }

        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void exit() { Bridge.leaveFrame(); }
    }

    @Patch(className="viewpoint.platform.LiveSettings$Number", methodName="get")
    public static class Height {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object setting, @Advice.Return(readOnly=false) float value) {
            value = Bridge.displayHeight(setting, value);
        }
    }

    // Viewpoint 0.1.7 normally only starts relief for Muldraugh. A standalone
    // generated map carries its own source. Prefer the vanilla path when it
    // is also present so its own ground data still participates in fitting.
    @Patch(className="viewpoint.far.Relief", methodName="want")
    public static class MapSource {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.AllArguments Object[] args,
                                @Advice.FieldValue(value="map", readOnly=false) String active) {
            if (args.length != 1 || !(args[0] instanceof String path)) return;
            boolean custom = Bridge.hasTerrain(path);
            if (custom) {
                Bridge.selectNativeHills();
                if (active == null) active = path;
            } else if (active != null && Bridge.hasTerrain(active) && path != null
                    && new File(path).getName().equals("Muldraugh, KY")) active = path;
        }
    }

    @Patch(className="viewpoint.far.ReliefFile", methodName="digest")
    public static class Digest {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.AllArguments Object[] args, @Advice.Return(readOnly=false) long digest) {
            if (args.length == 2 && args[1] instanceof List<?> list) {
                Bridge.prepareMode(list);
                digest = Bridge.digest(digest, list);
            }
        }
    }

    @Patch(className="viewpoint.far.ReliefFile", methodName="shipped")
    public static class Packaged {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.AllArguments Object[] args, @Advice.Origin Class<?> type,
                                @Advice.Return(readOnly=false, typing=Assigner.Typing.DYNAMIC) Object result) {
            result = Bridge.packaged(result, type);
        }
    }

    @Patch(className="viewpoint.far.ReliefData$Sources", methodName="read")
    public static class SourceGrid {
        @Advice.OnMethodEnter(suppress=Exception.class)
        public static void enter(@Advice.AllArguments(readOnly=false, typing=Assigner.Typing.DYNAMIC) Object[] args) {
            if (args.length == 3 && args[2] instanceof List<?> list) {
                args = Bridge.begin(args[0], (String)args[1], list);
            }
        }

        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Exception.class)
        public static void exit(@Advice.AllArguments Object[] args) {
            if (args.length == 3) Bridge.end();
        }
    }

    // Live fitting is used when more than one terrain map is loaded.
    @Patch(className="viewpoint.render.FarRelief$Field", methodName="of")
    public static class Decks {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.AllArguments Object[] args, @Advice.Return Object result)
                throws Exception {
            if (args.length == 7) Bridge.liftDecks(result);
        }
    }

    @Patch(className="viewpoint.platform.Shaders", methodName="read")
    public static class RiverShaders {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.Argument(0) String file, @Advice.Return(readOnly=false) String source) {
            source = BridgeWater.patch(file, source);
        }
    }

    @Patch(className="viewpoint.render.FarRelief", methodName="apply")
    public static class RiverUniform {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.Argument(0) Object program) throws ReflectiveOperationException {
            BridgeWater.configure(program);
        }
    }

    // The grass compute program is active when Viewpoint starts its distance bands.
    @Patch(className="viewpoint.render.GrassPass", methodName="bands")
    public static class GrassBanks {
        @Advice.OnMethodEnter(suppress=Exception.class)
        public static void enter(@Advice.This(optional=true) Object pass, @Advice.AllArguments Object[] args)
                throws Exception {
            if (pass != null && args.length == 4)
                Bridge.grassBanks(pass, (int)args[0], (double)args[2], (double)args[3]);
        }
    }

    @Patch(className="viewpoint.world.WorldMesher", methodName="gather")
    public static class LoadedSpans {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.Argument(0) Object chunk, @Advice.Argument(1) int level,
                                @Advice.Argument(4) boolean packs, @Advice.Return Object recipe) throws ReflectiveOperationException {
            if (level == 0 && recipe != null)
                DistantBridges.loaded(recipe, chunk, packs);
        }
    }

    // ShellJobs passes the lot cell to mesh(), but ground() sees only
    // the 0..3 page indices within that cell. Workers build pages in parallel.
    @Patch(className="viewpoint.far.ShellMesher", methodName="mesh")
    public static class ShellCell {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(0) int cellX, @Advice.Argument(1) int cellY) {
            DistantBridges.enterCell(cellX, cellY);
        }

        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void exit() {
            DistantBridges.leaveCell();
        }
    }

    @Patch(className="viewpoint.far.ShellMesher", methodName="ground")
    public static class RiverSurface {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.Argument(0) Object recipe, @Advice.Argument(2) int blockX,
                                @Advice.Argument(3) int blockY) {
            DistantBridges.shell(recipe, blockX, blockY);
        }
    }


    @Patch(className="viewpoint.far.ReliefGround", methodName="read")
    public static class Ground {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.Return Object result) { Bridge.overlayGround(result); }
    }

    @Patch(className="viewpoint.far.ReliefRoads", methodName="read")
    public static class Roads {
        @Advice.OnMethodExit(suppress=Exception.class)
        public static void exit(@Advice.Argument(0) File directory,
                                @Advice.Return(readOnly=false, typing=Assigner.Typing.DYNAMIC) Object result) {
            result = Bridge.mergeRoads(result, directory);
        }
    }
}
