import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

/** Exercises the same persistent import operation as the editor's resource picker, in a private directory. */
public final class ResourceProbe {
    static Object get(Object value, String property) throws Exception {
        return value.getClass().getMethod("get" + property).invoke(value);
    }

    static Object imported(Object store, String collection, String filename) throws Exception {
        Object flow = get(store, collection);
        Object values = Class.forName("kotlinx.coroutines.flow.StateFlow").getMethod("getValue").invoke(flow);
        for (Object entry : (List<?>) values)
            if (filename.equals(get(entry, "File"))) return entry;
        throw new IllegalStateException("No imported resource named " + filename);
    }

    static JSONObject describe(Object store, String kind, String filename) throws Exception {
        String collection = kind.equals("palette") ? "Palettes" : kind.equals("gradient") ? "Gradients" : "Brushes";
        Object item = imported(store, collection, filename);
        JSONObject result = new JSONObject().put("kind", kind).put("name", get(item, "Name"));
        if (kind.equals("palette")) {
            result.put("colors", new JSONArray((List<?>) get(item, "Colors")));
        } else if (kind.equals("gradient")) {
            JSONArray segments = new JSONArray();
            for (Object segment : (List<?>) get(item, "Segments")) {
                JSONArray fields = new JSONArray();
                for (String field : new String[]{"Left", "Middle", "Right", "C0", "C1", "Blend", "K0", "K1"})
                    fields.put(get(segment, field));
                segments.put(fields);
            }
            result.put("segments", segments);
        } else if (kind.equals("brush")) {
            List<?> frames = (List<?>) get(item, "Frames");
            JSONArray brushes = new JSONArray();
            for (Object frame : frames) {
                Bitmap tip = (Bitmap) frame;
                int w = tip.getWidth(), h = tip.getHeight();
                int[] pixels = new int[w * h];
                tip.getPixels(pixels, 0, w, 0, 0, w, h);
                byte[] alpha = new byte[pixels.length];
                for (int i = 0; i < pixels.length; i++) alpha[i] = (byte) (pixels[i] >>> 24);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(alpha);
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format("%02x", b & 255));
                brushes.put(new JSONObject().put("width", w).put("height", h).put("alphaSha256", hex.toString()));
            }
            result.put("frames", brushes).put("spacing", get(item, "Spacing"));
        } else throw new IllegalArgumentException(kind);
        return result;
    }

    /** Use the same stops and linear shader as the editor's Gradient tool. */
    static JSONArray renderGradient(Object store, String filename) throws Exception {
        Object gradient = imported(store, "Gradients", filename);
        Object stops = gradient.getClass().getMethod("stops", int.class, int.class, boolean.class)
                .invoke(gradient, 0xff000000, 0xffffffff, false);
        int[] colors = (int[]) get(stops, "First");
        float[] positions = (float[]) get(stops, "Second");
        Bitmap strip = Bitmap.createBitmap(128, 1, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint();
        paint.setShader(new LinearGradient(0, 0, 128, 0, colors, positions, Shader.TileMode.CLAMP));
        new Canvas(strip).drawRect(0, 0, 128, 1, paint);
        JSONArray samples = new JSONArray();
        for (int x : new int[]{0, 32, 64, 96, 127}) samples.put(strip.getPixel(x, 0));
        return samples;
    }

    public static void main(String[] args) throws Exception {
        Class<?> type = Class.forName("io.github.nielstron.brushkin.engine.ResourceStore");
        File input = new File(args[0]), destination = new File(args[1]);
        File[] fixtures = input.listFiles();
        Arrays.sort(fixtures);
        for (File fixture : fixtures) {
            File isolated = new File(destination, fixture.getName());
            Object store = type.getConstructor(File.class).newInstance(isolated);
            byte[] bytes = Files.readAllBytes(fixture.toPath());
            JSONObject result = new JSONObject().put("file", fixture.getName());
            String kind;
            try {
                kind = (String) type.getMethod("import", String.class, byte[].class)
                        .invoke(store, fixture.getName(), bytes);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (!(cause instanceof IllegalArgumentException)) throw e;
                result.put("rejected", cause.toString());
                result.put("saved", new File(isolated, fixture.getName()).exists());
                System.out.println(result);
                continue;
            }
            result.put("loaded", describe(store, kind, fixture.getName()));
            boolean preserved = Arrays.equals(bytes, Files.readAllBytes(new File(isolated, fixture.getName()).toPath()));
            result.put("preserved", preserved);
            Object restored = type.getConstructor(File.class).newInstance(isolated);
            type.getMethod("load").invoke(restored);
            result.put("reloaded", describe(restored, kind, fixture.getName()));
            if (kind.equals("gradient")) {
                result.put("rendered", renderGradient(store, fixture.getName()));
                result.put("renderedAfterReload", renderGradient(restored, fixture.getName()));
            }
            System.out.println(result);
        }
    }
}
