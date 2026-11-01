import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

public class TestEvict {
    public static void main(String[] a) throws Exception {
        Class<?> c = Class.forName("sqlancer.edge.EdgeTracker");
        // enable obs with temp dir so eviction events can be written
        Class<?> obs = Class.forName("sqlancer.obs.ObsInstrumentation");
        Field outDir = obs.getDeclaredField("outputDir");
        outDir.setAccessible(true);
        outDir.set(null, Files.createTempDirectory("obs-evict"));
        Field en = obs.getDeclaredField("enabled");
        en.setAccessible(true);
        en.setBoolean(null, true);

        // dynamic class registered through the public API (F0 classes are never evicted)
        java.lang.reflect.Method reg = c.getDeclaredMethod("registerDynamicClass", String.class, String.class, List.class);
        reg.setAccessible(true);
        System.out.println("reg=" + reg.invoke(null, "cls_y", "STRING", List.of("a", "b")));
        Map<String, Double> active = get(c, "activeClasses");
        Map<String, long[]> win = get(c, "windowHits");
        Map<String, Integer> barren = get(c, "barrenWindows");
        Set<String> evicted = get(c, "evicted");
        active.put("cls_x", 1.0);
        active.put("cls_y", 1.0);
        Map<String, Long> prim = get(c, "windowPrimitiveTotals");
        prim.put("STRING", 50L); // >= O_MIN so barren counting is active
        win.put("cls_x", new long[] { 10, 5 }); // has new coverage
        win.put("cls_y", new long[] { 10, 0 }); // hits, no new coverage
        Method adv = c.getDeclaredMethod("advanceWindow", Map.class);
        adv.setAccessible(true);

        Field riw = c.getDeclaredField("roundsInWindow");
        riw.setAccessible(true);
        // window 1 (roundsInWindow preset to 4 so the call closes the window)
        riw.setInt(null, 4);
        adv.invoke(null, (Object) null);
        check("w1", evicted.isEmpty() && barren.get("cls_y") == 1 && barren.getOrDefault("cls_x", -1) == -1, active);
        // window 2: cls_y barren again
        win.put("cls_y", new long[] { 8, 0 });
        prim.put("STRING", 50L);
        riw.setInt(null, 4);
        adv.invoke(null, (Object) null);
        check("w2", evicted.isEmpty() && barren.get("cls_y") == 2, active);
        // window 3: cls_y barren third time -> evicted, weight zeroed
        win.put("cls_y", new long[] { 8, 0 });
        prim.put("STRING", 50L);
        riw.setInt(null, 4);
        adv.invoke(null, (Object) null);
        check("w3", evicted.contains("cls_y") && active.get("cls_y") == 0.0, active);
        // cls_x keeps coverage -> never evicted
        win.put("cls_x", new long[] { 5, 1 });
        prim.put("STRING", 50L);
        riw.setInt(null, 4);
        adv.invoke(null, (Object) null);
        check("w4", !evicted.contains("cls_x") && active.get("cls_x") == 1.0, active);
        System.out.println("EVICTION_SYNTH_TEST=PASS");
    }

    @SuppressWarnings("unchecked")
    static <T> T get(Class<?> c, String f) throws Exception {
        Field x = c.getDeclaredField(f);
        x.setAccessible(true);
        return (T) x.get(null);
    }

    static void check(String tag, boolean ok, Map<String, Double> active) {
        System.out.println(tag + ": " + (ok ? "ok" : "FAIL") + " active=" + active);
        if (!ok) {
            System.exit(1);
        }
    }
}
