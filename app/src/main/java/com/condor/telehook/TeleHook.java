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
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Quando GCam apre il tele (ID 4), apre invece la camera logica (ID 2)
 * e lega tutti gli stream al sensore fisico 4.
 */
public class TeleHook implements IXposedHookLoadPackage {
    private static final String LOGICAL_ID = "2";
    private static final String TELE_ID = "4";
    private static final float TELE_ZOOM = 1.0f;

    /** Gli agganci si installano una sola volta per processo. */
    private static boolean installed = false;

    /** true mentre GCam sta usando il pulsante tele. */
    private static volatile boolean teleActive = false;
    private static final Set<Object> redirected =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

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

    // 1. openCamera("4") diventa openCamera("2")
    private void hookOpen() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String id = (String) param.args[0];
                teleActive = TELE_ID.equals(id);
                log("openCamera " + id + (teleActive ? " -> " + LOGICAL_ID : ""));
                if (!teleActive) return;

                param.args[0] = LOGICAL_ID;
                for (int i = 1; i < param.args.length; i++) {
                    if (param.args[i] instanceof CameraDevice.StateCallback) {
                        param.args[i] = wrap((CameraDevice.StateCallback) param.args[i]);
                    }
                }
            }
        };
        XposedHelpers.findAndHookMethod(CameraManager.class, "openCamera",
                String.class, CameraDevice.StateCallback.class, Handler.class, hook);
        XposedHelpers.findAndHookMethod(CameraManager.class, "openCamera",
                String.class, Executor.class, CameraDevice.StateCallback.class, hook);
    }

    private static CameraDevice.StateCallback wrap(CameraDevice.StateCallback original) {
        return new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                redirected.add(camera);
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
                original.onClosed(camera);
            }
        };
    }

    private void hookDevice(ClassLoader loader) {
        Class<?> impl = XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraDeviceImpl", loader);

        // GCam deve credere di avere aperto l'ID 4...
        XposedBridge.hookAllMethods(impl, "getId", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (inFramework.get()[0] == 0 && redirected.contains(param.thisObject)) {
                    param.setResult(TELE_ID);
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

        // 2. Tutte le varianti di createCaptureSession passano da qui
        Set<?> hooks = XposedBridge.hookAllMethods(impl, "createCaptureSessionInternal",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!redirected.contains(param.thisObject)) return;
                        if (param.args[0] != null) {
                            log("ATTENZIONE: sessione con reprocessing " + param.args[0]);
                        }
                        for (Object arg : param.args) {
                            if (!(arg instanceof List)) continue;
                            for (Object item : (List<?>) arg) {
                                if (!(item instanceof OutputConfiguration)) continue;
                                OutputConfiguration out = (OutputConfiguration) item;
                                out.setPhysicalCameraId(TELE_ID);
                                log("stream sul fisico " + TELE_ID + ": " + out.getSurface());
                            }
                        }
                    }
                });
        log("hook sessione installati: " + hooks.size());
    }

    // 3. Nessuno zoom aggiuntivo e OIS su ogni richiesta
    private void hookRequests() {
        XposedHelpers.findAndHookMethod(CaptureRequest.Builder.class, "build", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!teleActive) return;
                CaptureRequest.Builder b = (CaptureRequest.Builder) param.thisObject;
                // il ritaglio di GCam usa le coordinate del tele, non quelle della logica
                b.set(CaptureRequest.SCALER_CROP_REGION, null);
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, TELE_ZOOM);
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            }
        });
    }

    // 4. I metadati di scatto devono essere quelli del sensore tele
    private void hookResults() {
        XposedHelpers.findAndHookMethod(CaptureResult.class, "get", CaptureResult.Key.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!teleActive || !(param.thisObject instanceof TotalCaptureResult)) return;
                        TotalCaptureResult total = (TotalCaptureResult) param.thisObject;
                        TotalCaptureResult tele = total.getPhysicalCameraTotalResults().get(TELE_ID);
                        if (tele == null || tele == total) return;
                        Object value = tele.get((CaptureResult.Key<?>) param.args[0]);
                        if (value != null) param.setResult(value);
                    }
                });
    }
}