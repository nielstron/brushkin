package test.brushkin.corpus;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.util.Log;
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Runs the functional import probe in the same initialized Android application process as Brushkin. */
public final class FullCorpusInstrumentation extends Instrumentation {
    private String batch;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        batch = args.getString("batch");
        start();
    }

    @Override public void onStart() {
        Bundle out = new Bundle();
        try {
            if (batch == null || !batch.matches("full-corpus-[A-Za-z0-9_-]+"))
                throw new IllegalArgumentException("Invalid batch name");
            File dir = new File(getTargetContext().getCacheDir(),batch);
            File fixtures = new File(dir, "fixtures");
            if (!fixtures.mkdir() && !fixtures.isDirectory()) throw new IOException("No fixture directory");
            try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(new FileInputStream(new File(dir,"inputs.zip"))))) {
                ZipEntry e;
                byte[] buffer = new byte[65536];
                while ((e = zip.getNextEntry()) != null) {
                    if (e.isDirectory()) continue;
                    String name = e.getName();
                    if (!(name.equals("inputs.jsonl") || name.matches("fixtures/[0-9a-f]{40}")))
                        throw new IOException("Unexpected bundle member");
                    try (OutputStream f = new BufferedOutputStream(new FileOutputStream(new File(dir, name)))) {
                        int n;
                        while ((n=zip.read(buffer)) >= 0) f.write(buffer,0,n);
                    }
                }
            }
            String[] argv = {getTargetContext().getApplicationInfo().sourceDir, fixtures.getCanonicalPath(),
                new File(dir, "inputs.jsonl").getPath(), new File(dir,"results.jsonl").getPath(), new File(dir,"rgba.zip").getPath()};
            Class.forName("FullCorpus").getMethod("main", String[].class).invoke(null, (Object)argv);
            out.putString("complete", "true");
            finish(Activity.RESULT_OK, out);
        } catch (Exception ex) {
            Throwable error = ex instanceof InvocationTargetException ? ex.getCause() : ex;
            out.putString("failure", Log.getStackTraceString(error));
            finish(Activity.RESULT_CANCELED, out);
        }
    }
}
