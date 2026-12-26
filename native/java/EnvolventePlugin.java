package pt.luvio.visitatecnica;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import androidx.activity.result.ActivityResult;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Fotografias da envolvente (só na APK).
 *
 * capture({ dir, base, taken, ctx }) abre a câmara do telemóvel e guarda o ficheiro
 * TAL COMO a câmara o gravou (o plugin @capacitor/camera descodifica e volta a
 * comprimir) em <pasta externa da app>/<dir>/<base>.jpg. Nunca substitui um ficheiro:
 * se o nome existir (ou estiver em "taken") acrescenta _2, _3…
 *
 * Enquanto a câmara está aberta regista a bússola; no fim usa as leituras do
 * instante em que a fotografia foi tirada. Sem bússola, heading vem a null.
 *
 * "ctx" é devolvido sem alterações: se o Android fechar a app durante a captura, o
 * resultado chega em appRestoredResult e é o ctx que diz a que fachada pertence.
 */
@CapacitorPlugin(name = "Envolvente")
public class EnvolventePlugin extends Plugin implements SensorEventListener {

    private static final long SAMPLE_MS = 200;
    private static final long KEEP_MS = 15 * 60 * 1000L;

    private static final class Sample {
        final long time;
        final double heading;

        Sample(long time, double heading) {
            this.time = time;
            this.heading = heading;
        }
    }

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private SensorManager sensorManager;
    private long lastSample;
    private float[] lastGravity;
    private float[] lastMagnetic;

    @PluginMethod
    public void capture(PluginCall call) {
        if (isEmpty(call.getString("dir")) || isEmpty(call.getString("base"))) {
            call.reject("Falta a pasta ou o nome da fotografia.", "bad_args");
            return;
        }
        File temp = tempFile(call);
        if (temp == null) {
            call.reject("O armazenamento do telemóvel não está disponível.", "no_storage");
            return;
        }
        Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", temp);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startCompass();
        try {
            startActivityForResult(call, intent, "onCaptured");
        } catch (ActivityNotFoundException e) {
            stopCompass();
            call.reject("Não há nenhuma aplicação de câmara neste telemóvel.", "no_camera", e);
        }
    }

    @ActivityCallback
    private void onCaptured(PluginCall call, ActivityResult result) {
        stopCompass();
        if (call == null) {
            return;
        }
        File temp = tempFile(call);
        if (temp == null || result.getResultCode() != Activity.RESULT_OK || temp.length() == 0) {
            if (temp != null) {
                temp.delete();
            }
            call.reject("Captura cancelada.", "cancelled");
            return;
        }
        try {
            long takenAt = temp.lastModified();
            Double heading = null;
            try {
                ExifInterface exif = new ExifInterface(temp.getAbsolutePath());
                takenAt = exifTime(exif, takenAt);
                heading = headingAt(samples, takenAt);
                if (heading == null) {
                    heading = exifHeading(exif);
                }
            } catch (IOException e) {
                heading = headingAt(samples, takenAt);
            }

            String dir = call.getString("dir");
            File folder = new File(getContext().getExternalFilesDir(null), dir);
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("Não foi possível criar a pasta " + dir);
            }
            File dest = freeName(folder, call.getString("base"), takenNames(call));
            moveFile(temp, dest);

            JSObject ret = new JSObject();
            ret.put("path", dir + "/" + dest.getName());
            ret.put("name", dest.getName());
            ret.put("takenAt", takenAt);
            ret.put("heading", heading == null ? JSObject.NULL : (Object) (Math.round(heading) % 360));
            ret.put("ctx", call.getObject("ctx", new JSObject()));
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Não foi possível guardar a fotografia: " + e.getMessage(), "save_failed", e);
        }
    }

    /** O Capacitor só repõe a chamada depois de a app ser fechada se isto não for null. */
    @Override
    protected Bundle saveInstanceState() {
        Bundle b = super.saveInstanceState();
        return b != null ? b : new Bundle();
    }

    @Override
    protected void handleOnDestroy() {
        stopCompass();
    }

    // ── Ficheiros ───────────────────────────────────────────────

    /** Pasta externa da app: é a raiz dos caminhos usados nos outros métodos. */
    @PluginMethod
    public void root(PluginCall call) {
        File root = getContext().getExternalFilesDir(null);
        if (root == null) {
            call.reject("O armazenamento do telemóvel não está disponível.", "no_storage");
            return;
        }
        JSObject ret = new JSObject();
        ret.put("path", root.getAbsolutePath());
        call.resolve(ret);
    }

    @PluginMethod
    public void writeText(PluginCall call) {
        try {
            File f = resolve(call.getString("path"));
            File folder = f.getParentFile();
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("pasta indisponível");
            }
            try (OutputStream out = new FileOutputStream(f)) {
                out.write(call.getString("text", "").getBytes(StandardCharsets.UTF_8));
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("Não foi possível escrever o ficheiro: " + e.getMessage(), "write_failed", e);
        }
    }

    @PluginMethod
    public void rename(PluginCall call) {
        try {
            File from = resolve(call.getString("from"));
            File to = resolve(call.getString("to"));
            if (to.exists() || !from.renameTo(to)) {
                throw new IOException(to.exists() ? "já existe" : "sem acesso");
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("Não foi possível mudar o nome: " + e.getMessage(), "rename_failed", e);
        }
    }

    /** Apaga um ficheiro, ou uma pasta se já estiver vazia. */
    @PluginMethod
    public void remove(PluginCall call) {
        try {
            File f = resolve(call.getString("path"));
            if (f.exists() && !f.delete()) {
                throw new IOException("sem acesso ou pasta não vazia");
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("Não foi possível apagar: " + e.getMessage(), "remove_failed", e);
        }
    }

    private File resolve(String path) throws IOException {
        File root = getContext().getExternalFilesDir(null);
        if (root == null || isEmpty(path)) {
            throw new IOException("caminho inválido");
        }
        File f = new File(root, path);
        if (!f.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator)) {
            throw new IOException("caminho inválido");
        }
        return f;
    }

    /** Ficheiro onde a câmara escreve. Depende só da chamada, para se reencontrar se a app for fechada. */
    private File tempFile(PluginCall call) {
        File pictures = getContext().getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        String token = call.getString("token", "x").replaceAll("[^A-Za-z0-9]", "");
        return pictures == null ? null : new File(pictures, "envolvente_" + token + ".jpg");
    }

    private static Set<String> takenNames(PluginCall call) {
        Set<String> out = new HashSet<>();
        JSArray arr = call.getArray("taken");
        for (int i = 0; arr != null && i < arr.length(); i++) {
            out.add(arr.optString(i).toLowerCase(Locale.ROOT));
        }
        return out;
    }

    static File freeName(File folder, String base, Set<String> taken) {
        for (int n = 1; ; n++) {
            String name = base + (n == 1 ? "" : "_" + n) + ".jpg";
            File f = new File(folder, name);
            if (!f.exists() && !taken.contains(name.toLowerCase(Locale.ROOT))) {
                return f;
            }
        }
    }

    private static void moveFile(File from, File to) throws IOException {
        if (from.renameTo(to)) {
            return;
        }
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            to.delete();
            throw e;
        }
        from.delete();
    }

    private static long exifTime(ExifInterface exif, long fallback) {
        String s = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
        if (isEmpty(s)) {
            s = exif.getAttribute(ExifInterface.TAG_DATETIME);
        }
        if (isEmpty(s)) {
            return fallback;
        }
        try {
            Date d = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT).parse(s);
            // Data absurda (relógio da câmara): vale a do ficheiro
            return d != null && Math.abs(d.getTime() - fallback) < 24 * 3600 * 1000L ? d.getTime() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static Double exifHeading(ExifInterface exif) {
        double v = exif.getAttributeDouble(ExifInterface.TAG_GPS_IMG_DIRECTION, -1);
        return v >= 0 && v <= 360 ? v : null;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    // ── Bússola ─────────────────────────────────────────────────

    private void startCompass() {
        stopCompass();
        synchronized (samples) {
            samples.clear();
        }
        lastSample = 0;
        lastGravity = null;
        lastMagnetic = null;
        sensorManager = (SensorManager) getContext().getSystemService(Context.SENSOR_SERVICE);
        if (sensorManager == null) {
            return;
        }
        Sensor sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (sensor == null) {
            sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        }
        if (sensor != null) {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI);
            return;
        }
        // Telemóveis sem giroscópio nem sensor combinado: acelerómetro + magnetómetro
        Sensor gravity = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor magnetic = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        if (gravity != null && magnetic != null) {
            sensorManager.registerListener(this, gravity, SensorManager.SENSOR_DELAY_UI);
            sensorManager.registerListener(this, magnetic, SensorManager.SENSOR_DELAY_UI);
        }
    }

    private void stopCompass() {
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
            sensorManager = null;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_ACCELEROMETER) {
            lastGravity = event.values.clone();
        } else if (type == Sensor.TYPE_MAGNETIC_FIELD) {
            lastMagnetic = event.values.clone();
        }
        long now = System.currentTimeMillis();
        if (now - lastSample < SAMPLE_MS) {
            return;
        }
        float[] r = new float[9];
        if (type == Sensor.TYPE_ACCELEROMETER || type == Sensor.TYPE_MAGNETIC_FIELD) {
            if (lastGravity == null || lastMagnetic == null
                || !SensorManager.getRotationMatrix(r, null, lastGravity, lastMagnetic)) {
                return;
            }
        } else {
            SensorManager.getRotationMatrixFromVector(r, event.values);
        }
        lastSample = now;
        Double heading = cameraHeading(r);
        if (heading == null) {
            return;
        }
        synchronized (samples) {
            samples.addLast(new Sample(now, heading));
            while (now - samples.peekFirst().time > KEEP_MS) {
                samples.removeFirst();
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    /**
     * Rumo (0–360°, norte magnético) para onde aponta a câmara traseira, que olha no
     * sentido -Z do telemóvel. Não depende de o telemóvel estar ao alto ou na horizontal.
     * null se estiver apontada quase a direito para o chão ou para o céu.
     */
    static Double cameraHeading(float[] r) {
        double east = -r[2];
        double north = -r[5];
        if (Math.hypot(east, north) < 0.3) {
            return null;
        }
        double deg = Math.toDegrees(Math.atan2(east, north));
        return deg < 0 ? deg + 360 : deg;
    }

    /** Média circular das leituras à volta do disparo (a hora EXIF vem truncada ao segundo). */
    private static Double headingAt(ArrayDeque<Sample> all, long takenAt) {
        double x = 0;
        double y = 0;
        int n = 0;
        synchronized (all) {
            for (Sample s : all) {
                if (s.time >= takenAt - 500 && s.time <= takenAt + 1500) {
                    x += Math.cos(Math.toRadians(s.heading));
                    y += Math.sin(Math.toRadians(s.heading));
                    n++;
                }
            }
        }
        if (n == 0 || Math.hypot(x, y) / n < 0.5) {
            return null;
        }
        double deg = Math.toDegrees(Math.atan2(y, x));
        return deg < 0 ? deg + 360 : deg;
    }
}
