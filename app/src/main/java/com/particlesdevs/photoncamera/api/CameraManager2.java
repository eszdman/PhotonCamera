package com.particlesdevs.photoncamera.api;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;

import com.particlesdevs.photoncamera.util.Log;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.pro.SensorSpecifics;
import com.particlesdevs.photoncamera.pro.SpecificSetting;
import com.particlesdevs.photoncamera.processing.render.SpecificSettingSensor;
import com.particlesdevs.photoncamera.settings.SettingsManager;
import com.particlesdevs.photoncamera.ui.camera.data.CameraLensData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.particlesdevs.photoncamera.settings.PreferenceKeys.Key.ALL_CAMERA_IDS_KEY;
import static com.particlesdevs.photoncamera.settings.PreferenceKeys.Key.ALL_CAMERA_LENS_KEY;
import static com.particlesdevs.photoncamera.settings.PreferenceKeys.Key.CAMERAS_PREFERENCE_FILE_NAME;
import static com.particlesdevs.photoncamera.settings.PreferenceKeys.Key.CAMERA_CACHE_VERSION_KEY;
import static com.particlesdevs.photoncamera.settings.PreferenceKeys.Key.CAMERA_COUNT_KEY;
import static com.particlesdevs.photoncamera.settings.PreferenceKeys.Key.CAMERA_ID;

/**
 * Responsible for Scanning all Camera IDs on a Device and Storing them in SharedPreferences as a {@link Set<String>}
 */
public final class CameraManager2 {
    private static final String _CAMERAS = CAMERAS_PREFERENCE_FILE_NAME.mValue;
    private static final String TAG = "CameraManager2";
    // Bump when camera discovery, routing or persisted lens metadata changes.
    static final String CAMERA_CACHE_VERSION = "1";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private final Map<String, CameraLensData> mCameraLensDataMap = new LinkedHashMap<>();
    private final SettingsManager mSettingsManager;
    /**
     * This Set stores the set of all valid camera IDs as String,
     * to be saved in SharedPreferences
     */
    private final Set<String> mAllCameraIDsSet = new LinkedHashSet<>();

    /**
     * Initialise this class.
     *
     * @param cameraManager   {@link CameraManager} instance from {@link android.content.Context#CAMERA_SERVICE}
     * @param settingsManager {@link SettingsManager}
     */
    public CameraManager2(CameraManager cameraManager, SettingsManager settingsManager) {
        this.mSettingsManager = settingsManager;

        //Spinlock waiting for specific manager
        for(int i =0; i<100; i++){
            if(PhotonCamera.getSpecific().isLoaded) break;
            try {
                Thread.sleep(1);
            } catch (InterruptedException ignored) {}
        }
        SpecificSetting sp = PhotonCamera.getSpecific().specificSetting;
        String[] ids = sp.cameraIDS;
        Log.d("CameraManager2", "Loaded ids:"+ Arrays.toString(ids));
        boolean cached = loadIfCurrent(cameraManager, ids);
        if (!cached && ids == null) {
            scanAllCameras(cameraManager);
        } else if (!cached) {
            for (String id : ids) {
                try {
                    String physicalID = id.contains("-") ? id.split("-")[1] : id;
                    CameraCharacteristics characteristics = cameraManager.getCameraCharacteristics(physicalID);
                    CameraLensData lens = createNewCameraLensData(id, characteristics);
                    mAllCameraIDsSet.add(id);
                    mCameraLensDataMap.put(id, lens);
                } catch (Exception ignored) {
                }
            }
            findLensZoomFactor(mCameraLensDataMap);
        }
        // Explicit device profiles own their routes. Repair automatic scans, including
        // installations that already cached a front sensor under the rear device.
        boolean repaired = ids == null && usesCompositeIds() && resolveFrontCameras(cameraManager);
        if (!cached || repaired) save();
        injectIszVirtualLenses();
    }
    private void initExt(CameraManager cameraManager, String[] ids) {
        for (String id : ids) {
            try {
                int num = Integer.parseInt(id);
                CameraCharacteristics cameraCharacteristics = cameraManager.getCameraCharacteristics(String.valueOf(num));
                log("BitAnalyser:" + num + ":" + intToReverseBinary(num));
                CameraLensData cameraLensData = createNewCameraLensData(String.valueOf(num), cameraCharacteristics);
                mAllCameraIDsSet.add(String.valueOf(num));
                mCameraLensDataMap.put(String.valueOf(num), cameraLensData);
                findLensZoomFactor(mCameraLensDataMap);
            } catch (Exception ignored) {
            }
        }
    }

    private boolean loadIfCurrent(CameraManager cameraManager, String[] ids) {
        String version = mSettingsManager.getString(_CAMERAS, CAMERA_CACHE_VERSION_KEY, null);
        if (!CAMERA_CACHE_VERSION.equals(version)) {
            log("Rescanning cameras: cache version " + version + " -> " + CAMERA_CACHE_VERSION);
            return false;
        }
        Set<String> cachedIds = mSettingsManager.getStringSet(_CAMERAS, ALL_CAMERA_IDS_KEY, null);
        Set<String> lensJson = mSettingsManager.getStringSet(_CAMERAS, ALL_CAMERA_LENS_KEY, null);
        if (cachedIds == null || cachedIds.isEmpty() || lensJson == null
                || lensJson.size() != cachedIds.size()) return false;

        mAllCameraIDsSet.addAll(cachedIds);
        lensJson.forEach(jsonString -> {
            CameraLensData cameraLensData = GSON.fromJson(jsonString, CameraLensData.class);
            mCameraLensDataMap.put(cameraLensData.getCameraId(), cameraLensData);
        });
        if (ids != null && lensJson.size() < ids.length) {
            initExt(cameraManager, ids);
            save();
        }
        return true;
    }

    private static boolean usesCompositeIds() {
        return "samsung".equalsIgnoreCase(Build.BRAND) || "google".equalsIgnoreCase(Build.BRAND);
    }

    private boolean resolveFrontCameras(CameraManager manager) {
        if (!FrontCameraResolver.needsResolution(mCameraLensDataMap)) {
            // SharedPreferences sets are unordered. Keep the rear camera first for addIds().
            for (CameraLensData lens : mCameraLensDataMap.values()) {
                if (lens.getFacing() == CameraCharacteristics.LENS_FACING_FRONT) {
                    mAllCameraIDsSet.remove(lens.getCameraId());
                    mAllCameraIDsSet.add(lens.getCameraId());
                }
            }
            return false;
        }

        // Unlike the numeric scan, this list contains independently openable devices.
        // A logical front camera is valid here even when it has physical members.
        List<CameraLensData> publicLenses = new ArrayList<>();
        try {
            for (String id : manager.getCameraIdList()) {
                try {
                    CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                    if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                        publicLenses.add(createNewCameraLensData(id, chars));
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Cannot inspect camera " + id, e);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Cannot enumerate public cameras", e);
            return false;
        }
        if (publicLenses.isEmpty()) return false;

        String selected = mSettingsManager.getString(_CAMERAS, CAMERA_ID, null);
        String replacement = FrontCameraResolver.replaceFrontRoutes(mCameraLensDataMap, publicLenses, selected);
        mAllCameraIDsSet.retainAll(mCameraLensDataMap.keySet());
        mAllCameraIDsSet.addAll(mCameraLensDataMap.keySet());
        if (replacement != null) mSettingsManager.set(_CAMERAS, CAMERA_ID, replacement);
        log("Public front cameras: " + publicLenses);
        return true;
    }

    private void scanAllCameras(CameraManager cameraManager) {
        boolean composite = usesCompositeIds();
            CameraLensData mainLensData = null;
            try {
                mainLensData = createNewCameraLensData("0", cameraManager.getCameraCharacteristics("0"));
                for (int num = 0; num < 121; num++) {
                    try {
                        String formatID = String.valueOf(num);
                        if (composite) {
                            formatID = "0-" + formatID;
                        }
                        CameraCharacteristics cameraCharacteristics = cameraManager.getCameraCharacteristics(String.valueOf(num));
                        log("BitAnalyser:" + num + ":" + intToReverseBinary(num));
                        CameraLensData cameraLensData = createNewCameraLensData(formatID, cameraCharacteristics);
                        if (mainLensData.getCameraFocalLength() == cameraLensData.getCameraFocalLength()) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                boolean isLogical = !cameraCharacteristics.getPhysicalCameraIds().isEmpty();
                                if (!getBit(6, num) && !mCameraLensDataMap.containsValue(cameraLensData) && !isLogical) {
                                    mAllCameraIDsSet.add(formatID);
                                    mCameraLensDataMap.put(formatID, cameraLensData);
                                    break;
                                }
                            } else {
                                if (!getBit(6, num) && !mCameraLensDataMap.containsValue(cameraLensData)) {
                                    mAllCameraIDsSet.add(formatID);
                                    mCameraLensDataMap.put(formatID, cameraLensData);
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {

            }
            for (int num = 0; num < 121; num++) {
                try {
                    String formatID = String.valueOf(num);
                    if (composite) {
                        formatID = "0-" + formatID;
                    }
                    CameraCharacteristics cameraCharacteristics = cameraManager.getCameraCharacteristics(String.valueOf(num));
                    log("BitAnalyser:" + num + ":" + intToReverseBinary(num));
                    CameraLensData cameraLensData = createNewCameraLensData(formatID, cameraCharacteristics);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        boolean isLogical = !cameraCharacteristics.getPhysicalCameraIds().isEmpty();
                        if (!getBit(6, num) && !mCameraLensDataMap.containsValue(cameraLensData) && !isLogical) {
                            mAllCameraIDsSet.add(formatID);
                            mCameraLensDataMap.put(formatID, cameraLensData);
                        }
                    } else {
                        if (!getBit(6, num) && !mCameraLensDataMap.containsValue(cameraLensData)) {
                            mAllCameraIDsSet.add(formatID);
                            mCameraLensDataMap.put(formatID, cameraLensData);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            if(mAllCameraIDsSet.size() == 0) {
                for(int i = 0; i<2;i++){
                    try {
                        String formatID = String.valueOf(i);
                        if (composite) {
                            formatID = "0-" + formatID;
                        }
                        CameraCharacteristics cameraCharacteristics = cameraManager.getCameraCharacteristics(String.valueOf(i));
                        CameraLensData cameraLensData = createNewCameraLensData(formatID, cameraCharacteristics);
                        mAllCameraIDsSet.add(formatID);
                        mCameraLensDataMap.put(formatID, cameraLensData);
                        } catch (Exception ignored) {
                        }
                }
            }

        findLensZoomFactor(mCameraLensDataMap);
    }

    private CameraLensData createNewCameraLensData(String cameraId, CameraCharacteristics characteristics) {
        CameraLensData cameraLensData = new CameraLensData(cameraId);
        cameraLensData.setFacing(characteristics.get(CameraCharacteristics.LENS_FACING));
        cameraLensData.setCameraFocalLength(characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)[0]);
        cameraLensData.setCameraAperture(characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)[0]);
        cameraLensData.setCamera35mmFocalLength((36.0f / characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE).getWidth() * cameraLensData.getCameraFocalLength()));
        cameraLensData.setFlashSupported(characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        return cameraLensData;
    }

    /**
     * This method finds the optical zoom factor of multiple camera lenses with respect to the Main Camera for each facing(ie. Front and Back)
     * <p>
     * Note: Here, it is assumed that the first camera in the list for each facing is the Main Camera for that facing.
     *
     * @param mCameraLensData Map of all valid CameraLensData objects
     */
    private void findLensZoomFactor(Map<String, CameraLensData> mCameraLensData) {
        CameraLensData mainBack = null;
        CameraLensData mainFront = null;
        for (Map.Entry<String, CameraLensData> entry : mCameraLensData.entrySet()) {
            CameraLensData cameraLensData = entry.getValue();
            if (cameraLensData.getFacing() == CameraCharacteristics.LENS_FACING_FRONT) {
                if (mainFront == null) {
                    mainFront = cameraLensData;
                }
                cameraLensData.setZoomFactor(cameraLensData.getCamera35mmFocalLength() / mainFront.getCamera35mmFocalLength());
            } else if (cameraLensData.getFacing() == CameraCharacteristics.LENS_FACING_BACK) {
                if (mainBack == null) {
                    mainBack = cameraLensData;
                }
                cameraLensData.setZoomFactor(cameraLensData.getCamera35mmFocalLength() / mainBack.getCamera35mmFocalLength());
            }
        }
    }

    private void log(String msg) {
        Log.d(TAG, msg);
    }

    private void save() {
        if (mAllCameraIDsSet.isEmpty()) return;
        mSettingsManager.set(_CAMERAS, CAMERA_COUNT_KEY, mAllCameraIDsSet.size());
        mSettingsManager.set(_CAMERAS, ALL_CAMERA_IDS_KEY, mAllCameraIDsSet);

        // Rebuild rather than appending to the cached set: replaced routes must stay gone.
        Set<String> lensJson = new LinkedHashSet<>();
        mCameraLensDataMap.forEach((id, lensData) -> lensJson.add(GSON.toJson(lensData)));
        mSettingsManager.set(_CAMERAS, ALL_CAMERA_LENS_KEY, lensJson);
        // Publish the version last so an interrupted upgrade is retried.
        mSettingsManager.set(_CAMERAS, CAMERA_CACHE_VERSION_KEY, CAMERA_CACHE_VERSION);
    }

    //Getters===========================================================================================================

    /**
     * @return the list of scanned Camera IDs
     */
    public String[] getCameraIdList() {
        log("CameraCount:" + mAllCameraIDsSet.size()
                + ", CameraIDs:" + Arrays.toString(mAllCameraIDsSet.toArray(new String[0])));
        return mAllCameraIDsSet.toArray(new String[0]);
    }

    /**
     * @return the map of CameraLensData
     */
    public Map<String, CameraLensData> getCameraLensDataMap() {
        Log.d(TAG,"LensData : \n" + mCameraLensDataMap);
        return mCameraLensDataMap;
    }

    //Bit analyzer for AUX number=======================================================================================

    private boolean getBit(int pos, int val) {
        return ((val >> (pos - 1)) & 1) == 1;
    }

    private String intToReverseBinary(int num) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 8; i++) {
            sb.append(getBit(i, num) ? "1" : "0");
        }
        return sb.toString();
    }

    /** True when a camera id identifies an In-Sensor Zoom (ISZ) virtual lens. */
    public static boolean isIszVirtual(String cameraId) {
        return IszLensUtil.isIszVirtual(cameraId);
    }

    /**
     * Builds a 3-segment ISZ id that routes to the same logical/physical sensor as
     * the base id while remaining distinct from it. Works for both plain ("3") and
     * composite ("0-3") base ids; every composite-id consumer only reads segments
     * [0] and [1], so the trailing virtual marker is ignored for routing.
     */
    public static String composeIszVirtualId(String baseCameraId) {
        return IszLensUtil.composeIszVirtualId(baseCameraId);
    }

    /** Physical id (after the last {@code -}) of a (possibly composite) camera id. */
    public static int physicalIdFrom(String cameraId) {
        return IszLensUtil.physicalIdFrom(cameraId);
    }

    /**
     * Appends an ISZ virtual-lens overlay to every physical sensor that carries an
     * {@code ISZ} config in SensorSpecifics. The virtual lens clones the real lens
     * (so it routes to the same sensor) but inflates {@code zoomFactor} by the ISZ
     * zoom ratio, producing a distinct lens-switcher entry (e.g. 3.1x x 2.0 = 6.2x).
     *
     * <p>The overlay is regenerated on every construction so it stays in sync with
     * any edited/fetched SensorSpecifics config; it is not persisted.</p>
     */
    private void injectIszVirtualLenses() {
        try {
            SensorSpecifics specifics = PhotonCamera.getSpecificSensor();
            if (specifics == null) return;
            // Snapshot to avoid ConcurrentModification on the backing map.
            List<CameraLensData> real = new ArrayList<>(mCameraLensDataMap.values());
            for (CameraLensData base : real) {
                int physicalId = physicalIdFrom(base.getCameraId());
                SpecificSettingSensor isz = specifics.getIszForSensor(physicalId);
                if (isz == null || isz.iszKey == null || isz.iszZoomRatio <= 0f) continue;
                String virtualId = composeIszVirtualId(base.getCameraId());
                if (mCameraLensDataMap.containsKey(virtualId)) continue;

                CameraLensData virtual = new CameraLensData(virtualId);
                virtual.setFacing(base.getFacing());
                virtual.setCameraFocalLength(base.getCameraFocalLength());
                virtual.setCameraAperture(base.getCameraAperture());
                virtual.setCamera35mmFocalLength(base.getCamera35mmFocalLength());
                virtual.setZoomFactor(base.getZoomFactor() * isz.iszZoomRatio);
                virtual.setFlashSupported(base.getFlashSupported());
                mCameraLensDataMap.put(virtualId, virtual);
                log("Injected ISZ virtual lens: " + virtualId + " @ " + virtual.getZoomFactor() + "x");
            }
        } catch (Exception e) {
            log("Failed to inject ISZ virtual lenses: " + Log.getStackTraceString(e));
        }
    }
}
