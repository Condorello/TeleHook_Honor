package com.condor.telehook;

import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.os.Handler;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Quando GCam apre il sensore principale (ID 0), l'ultrawide (ID 3) o il tele (ID 4),
 * apre invece la camera logica (ID 2) e lega tutti gli stream al sensore fisico richiesto.
 * Ogni dispositivo ricorda il proprio sensore, cosi' una camera che si chiude
 * non vede quello della camera che si apre.
 */
public class TeleHook implements IXposedHookLoadPackage {
    private static final String LOGICAL_ID = "2";
    private static final String MAIN_ID = "0";
    private static final String ULTRA_ID = "3";
    private static final String TELE_ID = "4";
    private static final float ZOOM = 1.0f;

    /** Interruttore di prova: false = modulo caricato ma nessun aggancio installato. */
    private static final boolean ENABLED = true;

    /** Gli agganci si installano una sola volta per processo. */
    private static boolean installed = false;

    /** Ultimo sensore fisico reindirizzato: serve ai risultati, che non sanno da quale dispositivo arrivano. */
    private static volatile String lastPhysical = null;

    /** Sensore fisico di ogni dispositivo reindirizzato (chiave: CameraDevice). */
    private static final Map<Object, String> devicePhysical =
            Collections.synchronizedMap(new WeakHashMap<Object, String>());

    /** Sensore fisico di ogni builder di richiesta creato da un dispositivo reindirizzato. */
    private static final Map<Object, String> builderPhysical =
            Collections.synchronizedMap(new WeakHashMap<Object, String>());

    /** > 0 mentre il framework lavora: li getId() deve restituire l'ID vero. */
    private static final ThreadLocal<int[]> inFramework = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    private static void log(String msg) {
        android.util.Log.i("TeleHook", msg);
        XposedBridge.log("TeleHook: " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // Nessun filtro sul nome: l'app e' quella patchata (LSPatch) o scelta nell'ambito (Vector)
        if (!ENABLED) {
            log("caricato in " + lpparam.packageName + " (disattivato per la prova)");
            return;
        }
        synchronized (TeleHook.class) {
            if (installed) return;
            installed = true;
        }
        log("caricato in " + lpparam.packageName);

        hookOpen();
        hookDevice(lpparam.classLoader);
        hookRequests();
        hookResults();
    }

    // 1. openCamera("0"), ("3") e ("4") diventano openCamera("2")
    private void hookOpen() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String id = (String) param.args[0];
                boolean redirect = MAIN_ID.equals(id) || ULTRA_ID.equals(id) || TELE_ID.equals(id);
                log("openCamera " + id + (redirect ? " -> " + LOGICAL_ID : ""));
                if (!redirect) return;

                lastPhysical = id;
                param.args[0] = LOGICAL_ID;
                for (int i = 1; i < param.args.length; i++) {
                    if (param.args[i] instanceof CameraDevice.StateCallback) {
                        param.args[i] = wrap((CameraDevice.StateCallback) param.args[i], id);
                    }
                }
            }
        };
        XposedHelpers.findAndHookMethod(CameraManager.class, "openCamera",
                String.class, CameraDevice.StateCallback.class, Handler.class, hook);
        XposedHelpers.findAndHookMethod(CameraManager.class, "openCamera",
                String.class, Executor.class, CameraDevice.StateCallback.class, hook);
    }

    private static CameraDevice.StateCallback wrap(CameraDevice.StateCallback original,
                                                   String physical) {
        return new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                devicePhysical.put(camera, physical);
                original.onOpened(camera);
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                original.onDisconnected(camera);
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                log("errore camera " + error);
                original.onError(camera, error);
            }

            @Override
            public void onClosed(CameraDevice camera) {
                // non rimuovo il sensore: il port puo' ancora chiedere getId() qui
                original.onClosed(camera);
            }
        };
    }

    private void hookDevice(ClassLoader loader) {
        Class<?> impl = XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraDeviceImpl", loader);

        // GCam deve credere di avere aperto l'ID richiesto (0, 3 o 4)...
        XposedBridge.hookAllMethods(impl, "getId", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                String physical = devicePhysical.get(param.thisObject);
                if (physical != null && inFramework.get()[0] == 0) {
                    param.setResult(physical);
                }
            }
        });

        // ...ma il framework, quando crea richieste e sessioni, deve vedere l'ID 2
        XC_MethodHook internal = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                inFramework.get()[0]++;
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                inFramework.get()[0]--;
                if (param.hasThrowable()) {
                    log("errore in " + param.method.getName() + ": " + param.getThrowable());
                }
            }
        };
        for (String name : new String[]{"createCaptureRequest", "createReprocessCaptureRequest",
                "createCaptureSessionInternal", "submitCaptureRequest"}) {
            XposedBridge.hookAllMethods(impl, name, internal);
        }

        // Ogni builder ricorda il sensore del dispositivo che l'ha creato
        XposedBridge.hookAllMethods(impl, "createCaptureRequest", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                String physical = devicePhysical.get(param.thisObject);
                if (physical != null && param.getResult() != null) {
                    builderPhysical.put(param.getResult(), physical);
                }
            }
        });

        // 2. Tutte le varianti di createCaptureSession passano da qui
        Set<?> hooks = XposedBridge.hookAllMethods(impl, "createCaptureSessionInternal",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String physical = devicePhysical.get(param.thisObject);
                        if (physical == null) return;
                        if (param.args[0] != null) {
                            log("ATTENZIONE: sessione con reprocessing " + param.args[0]);
                        }
                        for (Object arg : param.args) {
                            if (!(arg instanceof List)) continue;
                            int n = 0;
                            for (Object item : (List<?>) arg) {
                                if (!(item instanceof OutputConfiguration)) continue;
                                OutputConfiguration out = (OutputConfiguration) item;
                                n++;
                                // diagnostica: il video usa spesso una superficie dell'encoder
                                log("output " + n + " surface=" + out.getSurface());
                                out.setPhysicalCameraId(physical);
                                log("stream sul fisico " + physical + ": " + out.getSurface());
                            }
                            log("sessione con " + n + " output");
                        }
                    }
                });
        log("hook sessione installati: " + hooks.size());
    }

    // 3. Zoom neutro, nessun ritaglio e OIS sulle richieste dei dispositivi reindirizzati
    private void hookRequests() {
        XposedHelpers.findAndHookMethod(CaptureRequest.Builder.class, "build", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                CaptureRequest.Builder b = (CaptureRequest.Builder) param.thisObject;
                if (builderPhysical.get(b) == null) return;
                // il ritaglio di GCam usa le coordinate del sensore fisico, non quelle della logica
                b.set(CaptureRequest.SCALER_CROP_REGION, null);
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ZOOM);
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            }
        });
    }

    // 4. I metadati di scatto devono essere quelli del sensore fisico richiesto
    private void hookResults() {
        XposedHelpers.findAndHookMethod(CaptureResult.class, "get", CaptureResult.Key.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String physical = lastPhysical;
                        if (physical == null || !(param.thisObject instanceof TotalCaptureResult)) return;
                        TotalCaptureResult total = (TotalCaptureResult) param.thisObject;
                        TotalCaptureResult phys = total.getPhysicalCameraTotalResults().get(physical);
                        if (phys == null || phys == total) return;
                        Object value = phys.get((CaptureResult.Key<?>) param.args[0]);
                        if (value != null) param.setResult(value);
                    }
                });
    }
}