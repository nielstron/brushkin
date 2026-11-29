import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Base64;
import dalvik.system.PathClassLoader;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Functional Open probe against the installed Brushkin APK, without an Activity or editor autosave. */
public final class FullCorpus {
    private final ClassLoader loader;
    private final Object image, pages;
    private final Method rasterOpen, probe, defaults, openPages;
    private final ZipOutputStream archive;

    FullCorpus(String apk, ZipOutputStream archive) throws Exception {
        String abi = android.os.Build.SUPPORTED_ABIS[0];
        String libdir = abi.equals("arm64-v8a") ? "arm64" : abi.equals("armeabi-v7a") ? "arm" : abi;
        String libs = new File(apk).getParent() + "/lib/" + libdir + ":" + apk + "!/lib/" + abi;
        loader = new PathClassLoader(apk, libs, FullCorpus.class.getClassLoader());
        image = singleton("export.ImageImport");
        pages = singleton("export.PageImport");
        Class<?> src = type("export.PageImport$Source");
        Class<?> opt = type("export.PageImport$Options");
        rasterOpen = image.getClass().getMethod("open", byte[].class, String.class);
        probe = pages.getClass().getMethod("probe", byte[].class, String.class);
        defaults = pages.getClass().getMethod("defaults", src, boolean.class, int.class);
        openPages = image.getClass().getMethod("openPages", src, opt, String.class);
        this.archive = archive;
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return loader.loadClass("io.github.nielstron.brushkin." + name);
    }
    private Object singleton(String name) throws ReflectiveOperationException {
        return type(name).getField("INSTANCE").get(null);
    }
    private static Object get(Object target, String name) throws ReflectiveOperationException {
        return target.getClass().getMethod("get" + name).invoke(target);
    }
    private static int number(Object target, String name) throws ReflectiveOperationException {
        return ((Number)get(target, name)).intValue();
    }
    private static float decimal(Object target, String name) throws ReflectiveOperationException {
        return ((Number)get(target, name)).floatValue();
    }
    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) result.append("0123456789abcdef".charAt((b & 255) >> 4)).append("0123456789abcdef".charAt(b & 15));
        return result.toString();
    }
    static int center(int i, int extent) {
        return Math.min(extent - 1, ((2 * i + 1) * extent) / 34);
    }

    /** Export full pixels incrementally and retain a compact deterministic sample in JSON. */
    private JSONObject pixels(String entry, Object tiled, Bitmap bitmap, int width, int height) throws Exception {
        int storageWidth = tiled == null ? bitmap.getWidth() : number(tiled, "Width");
        int storageHeight = tiled == null ? bitmap.getHeight() : number(tiled, "Height");
        if (width > storageWidth || height > storageHeight) throw new IllegalStateException("output smaller than content bounds");
        boolean small = (long)width * height <= 4096;
        byte[] samples = new byte[4 * (small ? width * height : 289)];
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int visiblePadding = 0;
        Method read = tiled == null ? null : tiled.getClass().getMethod("readRows", int.class, int.class);
        int stripe = Math.max(1, Math.min(64, 65536 / Math.max(storageWidth, 1)));
        byte[] rgba = new byte[stripe * width * 4];
        archive.putNextEntry(new ZipEntry(entry));
        try {
            for (int y0 = 0; y0 < storageHeight; y0 += stripe) {
                int n = Math.min(stripe, storageHeight - y0);
                int[] row;
                if (tiled == null) {
                    row = new int[storageWidth * n];
                    bitmap.getPixels(row, 0, storageWidth, 0, y0, storageWidth, n);
                } else {
                    row = (int[])read.invoke(tiled, y0, y0 + n);
                }
                int crop = Math.min(n, Math.max(0, height - y0));
                for (int y = 0; y < n; y++) {
                    int limit = y < crop ? width : 0;
                    for (int x = 0; x < limit; x++) {
                        int value = row[y * storageWidth + x];
                        if ((value >>> 24) == 0) value = 0;
                        int p = (y * width + x) * 4;
                        rgba[p] = (byte)(value >>> 16);
                        rgba[p + 1] = (byte)(value >>> 8);
                        rgba[p + 2] = (byte)value;
                        rgba[p + 3] = (byte)(value >>> 24);
                    }
                    for (int x = limit; x < storageWidth; x++) if ((row[y * storageWidth + x] >>> 24) != 0) visiblePadding++;
                }
                int length = crop * width * 4;
                digest.update(rgba, 0, length);
                archive.write(rgba, 0, length);
                if (small) {
                    if (length != 0) System.arraycopy(rgba, 0, samples, y0 * width * 4, length);
                } else {
                    for (int j = 0; j < 17; j++) {
                        int y = center(j, height) - y0;
                        if (y < 0 || y >= crop) continue;
                        for (int i = 0; i < 17; i++) {
                            System.arraycopy(rgba, (y * width + center(i, width)) * 4, samples, (j * 17 + i) * 4, 4);
                        }
                    }
                }
            }
        } finally { archive.closeEntry(); }
        return new JSONObject().put("width", width).put("height", height)
            .put("storageWidth", storageWidth).put("storageHeight", storageHeight).put("nontransparentPadding", visiblePadding)
            .put("sha256RGBA", hex(digest.digest())).put("samples", Base64.encodeToString(samples, Base64.NO_WRAP));
    }

    private JSONArray tree(List<?> layers) throws Exception {
        JSONArray result = new JSONArray();
        for (Object layer : layers) {
            JSONObject info = new JSONObject().put("name", get(layer,"Name")).put("visible", get(layer,"Visible"))
                .put("mode", String.valueOf(get(layer,"Mode"))).put("opacity", get(layer,"Opacity"))
                .put("hasMask", get(layer,"Mask") != null);
            List<?> children = (List<?>)get(layer, "Children");
            if (children != null) info.put("children", tree(children));
            result.put(info);
        }
        return result;
    }

    private JSONObject open(String filename, String id, byte[] bytes) throws Exception {
        String ext = filename.toLowerCase(Locale.ROOT);
        boolean xcf = ext.endsWith(".xcf"), ora = ext.endsWith(".ora");
        Object src = null, options = null, doc = null, stack;
        if (xcf || ora) {
            Object reader = singleton(xcf ? "engine.Xcf" : "engine.Ora");
            stack = xcf ? reader.getClass().getMethod("read", byte[].class).invoke(reader, bytes)
                : reader.getClass().getMethod("read", InputStream.class).invoke(reader, new ByteArrayInputStream(bytes));
        } else {
            src = probe.invoke(pages, bytes, null);
            if (src != null) {
                options = defaults.invoke(pages, src, false, 1024);
                List<?> docs = (List<?>)openPages.invoke(image, src, options, filename);
                doc = docs.get(0);
            } else doc = rasterOpen.invoke(image, bytes, filename);
            stack = get(doc, "Stack");
        }
        int w = number(stack, "Width"), h = number(stack, "Height");
        Object metadata = get(stack, "ExportMetadata");
        Object loops = get(metadata, "AnimationLoops");
        JSONObject result = new JSONObject().put("id", id).put("filename", filename).put("status", "open")
            .put("width", w).put("height", h).put("loops", loops == null ? JSONObject.NULL : loops)
            .put("metadataWarning", doc != null && (Boolean)get(doc, "MetadataWarning"))
            .put("resolution", number(metadata, "Resolution"));
        if (doc != null) result.put("originalWidth",number(doc,"OriginalWidth")).put("originalHeight",number(doc,"OriginalHeight"));
        List<?> layers = (List<?>)get(stack,"Layers");
        result.put("layerTree", tree(layers));
        JSONArray frames = new JSONArray();
        if (xcf || ora) {
            Object compositor = singleton("engine.Compositor");
            Bitmap flat = (Bitmap)compositor.getClass().getMethod("flatten", type("engine.Stack"), Integer.class, Rect.class).invoke(compositor, stack, null, null);
            try {
                frames.put(pixels(id + "/0.rgba", null, flat, w, h).put("name", "Visible composite").put("visible", true));
            } finally { flat.recycle(); }
        } else {
            List<?> sourcePages = Collections.emptyList();
            List<?> selected = Collections.emptyList();
            float sx = 1, sy = 1, cap = 1;
            if (src != null) {
                sourcePages = (List<?>)get(src, "Pages");
                selected = (List<?>)get(options, "Pages");
                result.put("sourcePages", sourcePages.size()).put("pageKind", String.valueOf(get(src,"Kind")))
                    .put("selectedPages", new JSONArray(selected));
                sx = number(options, "Width") / decimal(src, "Width");
                sy = number(options, "Height") / decimal(src, "Height");
                long budget = 40_000_000L / selected.size();
                for (Object index : selected) {
                    Object page = sourcePages.get((Integer)index);
                    float pw = decimal(page, "Width") * sx, ph = decimal(page, "Height") * sy;
                    cap = Math.min(cap, Math.min(8192f / Math.max(pw,ph), (float)Math.sqrt(budget / ((double)pw * ph))));
                }
            }
            for (int i = 0; i < layers.size(); i++) {
                // File order for pages, chronological frame order for animations.
                int stackIndex = src == null ? i : layers.size() - i - 1;
                Object layer = layers.get(stackIndex);
                Object tiled = get(layer,"Pixels");
                int fw = number(tiled, "Width"), fh = number(tiled, "Height");
                if (src != null) {
                    Object page = sourcePages.get((Integer)selected.get(i));
                    fw = Math.max(1, Math.round(decimal(page,"Width") * sx * cap));
                    fh = Math.max(1, Math.round(decimal(page,"Height") * sy * cap));
                }
                int sw = number(tiled,"Width"), sh = number(tiled,"Height");
                // Native codecs sometimes return a different geometry than the requested page.
                // Keep the real output size; only crop transparent padding shared by multiple layers.
                int actualW = layers.size() > 1 && src != null ? Math.min(sw, fw) : sw;
                int actualH = layers.size() > 1 && src != null ? Math.min(sh, fh) : sh;
                frames.put(pixels(id + "/" + i + ".rgba", tiled, null, actualW, actualH)
                    .put("requestedWidth",fw).put("requestedHeight",fh).put("name", get(layer, "Name"))
                    .put("visible", get(layer, "Visible")).put("stackIndex", stackIndex));
            }
        }
        return result.put("frames", frames);
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[1]);
        System.setProperty("java.io.tmpdir", dir.getParent());
        try (BufferedReader input = Files.newBufferedReader(new File(args[2]).toPath(), StandardCharsets.UTF_8);
             BufferedWriter output = Files.newBufferedWriter(new File(args[3]).toPath(), StandardCharsets.UTF_8);
             ZipOutputStream archive = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(args[4])))) {
            archive.setLevel(1);
            FullCorpus run = new FullCorpus(args[0], archive);
            String line;
            while ((line = input.readLine()) != null) {
                JSONObject row = new JSONObject(line);
                String id = row.getString("id"), name = row.getString("filename");
                JSONObject result;
                System.out.println("Opening " + id + " " + name);
                try {
                    byte[] data = Files.readAllBytes(new File(dir, row.getString("file")).toPath());
                    result = run.open(name, id, data);
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof Error && !(cause instanceof OutOfMemoryError)) throw (Error)cause;
                    result = new JSONObject().put("id",id).put("filename",name).put("status", cause instanceof OutOfMemoryError ? "resource-limit" : "reject")
                        .put("exception", cause.getClass().getName()).put("message", String.valueOf(cause.getMessage()));
                }
                output.write(result.toString()); output.newLine(); output.flush();
            }
        }
    }
}
