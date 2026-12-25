package viewpoint.terrain;

import java.io.File;
import java.lang.reflect.*;
import java.util.*;

/** Run in a separate JVM at packaging time with the user's own Viewpoint JAR. */
public final class Bake {
    private Bake() {}

    private static Object call(Class<?> type, String name, Object target, Object... args) throws Exception {
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.length) continue;
            Class<?>[] params = method.getParameterTypes();
            boolean matches = true;
            for (int i = 0; i < args.length; i++) {
                if (!params[i].isInstance(args[i]) && !(params[i] == long.class && args[i] instanceof Long)
                        && !(params[i] == boolean.class && args[i] instanceof Boolean)) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                method.setAccessible(true);
                return method.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    public static void main(String[] args) throws Exception {
        File map = new File(args[0]).getAbsoluteFile();
        File out = new File(args[1]);
        List<File> headers = Arrays.stream(Objects.requireNonNull(map.listFiles()))
                .filter(f -> f.getName().endsWith(".lotheader")).toList();
        if (headers.isEmpty() || !hasPayload(map)) throw new IllegalArgumentException("Incomplete terrain map");
        long key = Bridge.digest(0, headers);
        Class<?> file = Class.forName("viewpoint.far.ReliefFile");
        Class<?> data = Class.forName("viewpoint.far.ReliefData");
        Class<?> sources = Class.forName("viewpoint.far.ReliefData$Sources");
        Class<?> rules = Class.forName("viewpoint.far.ReliefRules");
        Field defaults = rules.getDeclaredField("DEFAULTS");
        defaults.setAccessible(true);
        Object base = call(data, "bakedGrid", null);
        Object[] inputs = Bridge.begin(base, map.getPath(), headers);
        if (inputs[0] == base) throw new IllegalStateException("Custom elevation unavailable");
        Object source;
        try {
            source = call(sources, "read", null, inputs);
            Bridge.overlayGround(call(sources, "ground", source));
        } finally {
            Bridge.end();
        }
        Object fitted = call(data, "fit", null, source, defaults.get(null), true);
        Object payload = call(data, "fitted", fitted, key);
        Bridge.liftDecks(call(payload.getClass(), "grid", payload));
        call(file, "write", null, payload, out);
        Object verified = call(file, "read", null, out);
        if (verified == null || (long)call(verified.getClass(), "digest", verified) != key)
            throw new IllegalStateException("Viewpoint could not reload the fitted terrain");
        Bridge.log("Baked " + out.length() + " bytes; digest " + Long.toHexString(key));
    }

    private static boolean hasPayload(File map) {
        return new File(map, Bridge.FILE).isFile();
    }
}
