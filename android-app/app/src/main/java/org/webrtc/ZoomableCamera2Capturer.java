package org.webrtc;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Build;
import android.os.Handler;
import android.util.Range;
import android.view.Surface;

import java.lang.reflect.Field;

/**
 * Cámara de WebRTC con ZOOM ÓPTICO de verdad (QuickStream).
 *
 * La librería abre la cámara con su propia petición de captura y no deja tocarla.
 * Esta clase vive en el paquete org.webrtc para poder envolver la sesión que crea
 * {@link Camera2Capturer}: en cuanto la cámara está abierta (y cada vez que cambia
 * el zoom) se vuelve a mandar la MISMA petición que usa WebRTC (fps, exposición,
 * estabilización y enfoque) pero añadiendo el zoom de la cámara:
 *
 * - Android 11+: CONTROL_ZOOM_RATIO. Es el zoom "de la app de cámara": en móviles
 *   con varias lentes, el propio sistema salta al teleobjetivo (o al gran angular
 *   si el zoom es menor que 1×) cuando toca. Lo que no cubre una lente lo amplía el
 *   procesador de imagen desde el sensor completo, no desde el vídeo ya reducido.
 * - Android 8–10: SCALER_CROP_REGION, recorte en el propio sensor.
 *
 * Los campos privados de Camera2Session se leen por reflexión (la app no usa
 * minify, así que los nombres se mantienen). Si algo fallara, la cámara sigue
 * emitiendo con normalidad, solo que sin zoom.
 */
public class ZoomableCamera2Capturer extends Camera2Capturer {
    private static final String TAG = "ZoomableCamera2";

    private final Range<Float> zoomRange;
    private final Object lock = new Object();
    private CameraSession session;
    private volatile float zoom = 1f;
    // Modo macro con la cámara normal (cuando el móvil no deja usar su lente macro):
    // enfoque de cerca (AF_MODE_MACRO), que enfoca al activarse y al pedir [triggerFocus].
    private volatile boolean macroFocus = false;
    // Enfoque manual del modo macro: 0 = lo más cerca posible, 1 = lejos (unas 5 veces
    // más lejos que el mínimo). Con el enfoque automático, el móvil a menudo no
    // llegaba a enfocar de cerca; así siempre se puede afinar a mano.
    private volatile float macroFocusPosition = 0f;
    private final float minFocusDiopters;
    // Flash encendido de continuo, como una linterna.
    private volatile boolean torch = false;
    private final boolean hasFlash;

    public ZoomableCamera2Capturer(Context context, String cameraName, CameraEventsHandler eventsHandler) {
        super(context, cameraName, eventsHandler);
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        zoomRange = readZoomRange(manager, cameraName);
        boolean flash = false;
        try {
            flash = Boolean.TRUE.equals(manager.getCameraCharacteristics(cameraName)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        } catch (Exception e) { /* sin dato: como si no tuviera */ }
        hasFlash = flash;
        float minFocus = 0f;
        try {
            Float f = manager.getCameraCharacteristics(cameraName)
                    .get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (f != null) minFocus = f;
        } catch (Exception e) { /* sin dato: enfoque fijo */ }
        minFocusDiopters = minFocus;
    }

    /** true si esta cámara tiene flash. */
    public boolean supportsTorch() {
        return hasFlash;
    }

    /** Enciende o apaga el flash en caliente (se puede llamar desde cualquier hilo). */
    public void setTorch(boolean on) {
        torch = on;
        applyZoom();
    }

    /** true si el objetivo se puede enfocar a mano (no es de enfoque fijo). */
    public boolean supportsManualFocus() {
        return minFocusDiopters > 0f;
    }

    /** Enfoque del modo macro: 0 = lo más cerca posible, 1 = más lejos. */
    public void setMacroFocusPosition(float position) {
        macroFocusPosition = Math.max(0f, Math.min(1f, position));
        applyZoom();
    }

    /** Zoom que admite la cámara indicada (p. ej. 0,5×–10×). [1, 1] si no admite zoom. */
    public static Range<Float> readZoomRange(CameraManager manager, String cameraId) {
        try {
            CameraCharacteristics c = manager.getCameraCharacteristics(cameraId);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Range<Float> r = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (r != null) return r;
            }
            Float max = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            return new Range<>(1f, max != null && max > 1f ? max : 1f);
        } catch (Exception e) {
            return new Range<>(1f, 1f);
        }
    }

    public Range<Float> getZoomRange() {
        return zoomRange;
    }

    public float getZoom() {
        return zoom;
    }

    /** Cambia el zoom en caliente (se puede llamar desde cualquier hilo). */
    public void setZoom(float value) {
        zoom = zoomRange.clamp(value);
        applyZoom();
    }

    public void setMacroFocus(boolean on) {
        macroFocus = on;
        applyZoom();
    }

    /** Vuelve a enfocar (modo macro). Se puede llamar desde cualquier hilo. */
    public void triggerFocus() {
        final CameraSession current;
        synchronized (lock) {
            current = session;
        }
        if (!(current instanceof Camera2Session)) return;
        final Handler handler = field(current, "cameraThreadHandler");
        if (handler == null) return;
        handler.post(() -> {
            CaptureRequest.Builder builder = buildRequest((Camera2Session) current);
            if (builder == null || !usesMacroAf((Camera2Session) current)) return;
            sendFocusTrigger((Camera2Session) current, builder, handler);
        });
    }

    @Override
    protected void createCameraSession(CameraSession.CreateSessionCallback callback, CameraSession.Events events,
            Context applicationContext, SurfaceTextureHelper surfaceTextureHelper, String cameraName,
            int width, int height, int framerate) {
        CameraSession.CreateSessionCallback wrapped = new CameraSession.CreateSessionCallback() {
            @Override
            public void onDone(CameraSession created) {
                synchronized (lock) {
                    session = created;
                }
                callback.onDone(created);
                // La sesión arranca siempre a 1× y sin flash: se aplica lo elegido nada más abrirse.
                applyZoom();
            }

            @Override
            public void onFailure(CameraSession.FailureType failureType, String error) {
                callback.onFailure(failureType, error);
            }
        };
        super.createCameraSession(wrapped, events, applicationContext, surfaceTextureHelper, cameraName,
                width, height, framerate);
    }

    @Override
    public void stopCapture() {
        synchronized (lock) {
            session = null;
        }
        super.stopCapture();
    }

    private void applyZoom() {
        final CameraSession current;
        synchronized (lock) {
            current = session;
        }
        if (!(current instanceof Camera2Session)) return;
        final Handler handler = field(current, "cameraThreadHandler");
        if (handler == null) return;
        handler.post(() -> applyZoomOnCameraThread((Camera2Session) current, handler));
    }

    private void applyZoomOnCameraThread(Camera2Session s, Handler handler) {
        synchronized (lock) {
            if (session != s) return; // ya se cerró o se abrió otra
        }
        try {
            CaptureRequest.Builder builder = buildRequest(s);
            CameraCaptureSession captureSession = field(s, "captureSession");
            if (builder == null || captureSession == null) return;
            captureSession.setRepeatingRequest(builder.build(), null, handler);
            if (usesMacroAf(s)) sendFocusTrigger(s, builder, handler);
        } catch (Exception e) {
            // Sesión cerrándose o cámara ocupada: se deja como estaba.
            Logging.w(TAG, "No se pudo aplicar el zoom: " + e);
        }
    }

    /** Misma petición que monta Camera2Session al abrir la cámara, más zoom, modo macro y flash. */
    private CaptureRequest.Builder buildRequest(Camera2Session s) {
        try {
            CameraDevice device = field(s, "cameraDevice");
            Surface surface = field(s, "surface");
            CameraEnumerationAndroid.CaptureFormat format = field(s, "captureFormat");
            Integer fpsUnitFactor = field(s, "fpsUnitFactor");
            CameraCharacteristics characteristics = field(s, "cameraCharacteristics");
            if (device == null || surface == null || format == null
                    || fpsUnitFactor == null || characteristics == null) {
                return null;
            }
            CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(
                    format.framerate.min / fpsUnitFactor, format.framerate.max / fpsUnitFactor));
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false);
            chooseStabilizationMode(builder, characteristics);
            if (macroFocus && supportsManualFocus()) {
                // Distancia en dioptrías (1/metros): minFocusDiopters es lo más cerca
                // posible; la quinta parte, unas 5 veces más lejos.
                float diopters = minFocusDiopters * (1f - 0.8f * macroFocusPosition);
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters);
            } else if (macroFocus && supportsMacroAf(characteristics)) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO);
            } else {
                chooseFocusMode(builder, characteristics);
            }
            setZoomOnRequest(builder, characteristics, zoom);
            if (torch && hasFlash) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
            builder.addTarget(surface);
            return builder;
        } catch (Exception e) {
            Logging.w(TAG, "No se pudo preparar la petición de cámara: " + e);
            return null;
        }
    }

    private boolean usesMacroAf(Camera2Session s) {
        CameraCharacteristics c = field(s, "cameraCharacteristics");
        return macroFocus && !supportsManualFocus() && c != null && supportsMacroAf(c);
    }

    private static boolean supportsMacroAf(CameraCharacteristics c) {
        return contains(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES), CaptureRequest.CONTROL_AF_MODE_MACRO);
    }

    /** En modo macro el objetivo no se mueve solo: hay que pedirle que enfoque. */
    private static void sendFocusTrigger(Camera2Session s, CaptureRequest.Builder builder, Handler handler) {
        try {
            CameraCaptureSession captureSession = field(s, "captureSession");
            if (captureSession == null) return;
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            captureSession.capture(builder.build(), null, handler);
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            captureSession.capture(builder.build(), null, handler);
        } catch (Exception e) {
            Logging.w(TAG, "No se pudo enfocar: " + e);
        }
    }

    private static void setZoomOnRequest(CaptureRequest.Builder builder, CameraCharacteristics c, float value) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, value);
            return;
        }
        Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (active == null || value <= 1f) return;
        int w = (int) (active.width() / value);
        int h = (int) (active.height() / value);
        int left = (active.width() - w) / 2;
        int top = (active.height() - h) / 2;
        builder.set(CaptureRequest.SCALER_CROP_REGION, new Rect(left, top, left + w, top + h));
    }

    private static void chooseStabilizationMode(CaptureRequest.Builder builder, CameraCharacteristics c) {
        int[] ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (contains(ois, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            return;
        }
        int[] eis = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (contains(eis, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        }
    }

    private static void chooseFocusMode(CaptureRequest.Builder builder, CameraCharacteristics c) {
        int[] modes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (contains(modes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
    }

    private static boolean contains(int[] values, int wanted) {
        if (values == null) return false;
        for (int v : values) if (v == wanted) return true;
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, String name) {
        try {
            Field f = Camera2Session.class.getDeclaredField(name);
            f.setAccessible(true);
            return (T) f.get(target);
        } catch (Exception e) {
            Logging.w(TAG, "Campo no disponible: " + name);
            return null;
        }
    }
}
