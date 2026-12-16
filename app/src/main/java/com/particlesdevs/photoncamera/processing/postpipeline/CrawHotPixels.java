package com.particlesdevs.photoncamera.processing.postpipeline;

import androidx.annotation.Keep;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Arrays;

/** Optional CRAW §2.2 lists. The native reader checks against the decoded dimensions. */
final class CrawHotPixels {
    private CrawHotPixels() {}

    static int[] coordinates(JSONObject object) {
        JSONArray list = object.optJSONArray("hot_pixels");
        if (list == null || list.length() == 0 || list.length() > 65536) return null;
        int[] xy = new int[2 * list.length()];
        int n = 0;
        for (int i = 0; i < list.length(); ++i) {
            JSONArray pair = list.optJSONArray(i);
            if (pair == null || pair.length() != 2) continue;
            if (!(pair.opt(0) instanceof Number x) || !(pair.opt(1) instanceof Number y)) continue;
            if (x.doubleValue() != x.intValue() || y.doubleValue() != y.intValue()
                    || x.intValue() < 0 || y.intValue() < 0) continue;
            xy[n++] = x.intValue();
            xy[n++] = y.intValue();
        }
        return n == 0 ? null : n == xy.length ? xy : Arrays.copyOf(xy, n);
    }

    static void read(long handle, JSONObject object, boolean shared) {
        int[] xy = coordinates(object);
        if (xy != null) setMap(handle, xy, shared);
    }

    @Keep private static native void setMap(long handle, int[] xy, boolean shared);
}
