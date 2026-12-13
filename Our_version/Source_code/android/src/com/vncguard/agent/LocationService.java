package com.vncguard.agent;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Last-known location plus one single update request. */
public final class LocationService {
    private LocationService() {}

    public static JSONObject get(Context c, int timeoutSec) {
        JSONObject o = new JSONObject();
        try {
            if (!DeviceInfo.hasLocation(c)) throw new Exception("location permission not granted");
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) throw new Exception("location service unavailable");
            Location best = null;
            // "fused" (present on most OEMs, incl. Xiaomi) often has the
            // freshest last-known fix; include it when the device has it.
            java.util.List<String> providerList = new java.util.ArrayList<>(java.util.Arrays.asList(
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER));
            try {
                if (lm.getProvider("fused") != null) providerList.add(1, "fused");
            } catch (Exception ignored) {}
            String[] providers = providerList.toArray(new String[0]);
            for (String p : providers) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (Exception ignored) {}
            }
            long now = System.currentTimeMillis();
            if (best == null || now - best.getTime() > 120000) {
                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicReference<Location> got = new AtomicReference<>();
                LocationListener listener = new LocationListener() {
                    @Override public void onLocationChanged(Location location) {
                        got.set(location);
                        latch.countDown();
                    }
                    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
                    @Override public void onProviderEnabled(String provider) {}
                    @Override public void onProviderDisabled(String provider) {}
                };
                boolean requested = false;
                for (String p : providers) {
                    if (LocationManager.PASSIVE_PROVIDER.equals(p)) continue;
                    try {
                        if (lm.isProviderEnabled(p)) {
                            lm.requestSingleUpdate(p, listener, Looper.getMainLooper());
                            requested = true;
                        }
                    } catch (Exception ignored) {}
                }
                if (requested) {
                    latch.await(Math.max(2, Math.min(timeoutSec, 60)), TimeUnit.SECONDS);
                    try { lm.removeUpdates(listener); } catch (Exception ignored) {}
                    if (got.get() != null) best = got.get();
                }
            }
            if (best == null) throw new Exception("no location fix (is GPS/location enabled?)");
            o.put("ok", true);
            o.put("lat", best.getLatitude());
            o.put("lon", best.getLongitude());
            o.put("accuracy", best.getAccuracy());
            o.put("provider", best.getProvider() == null ? "" : best.getProvider());
            o.put("time", best.getTime());
            o.put("age_ms", Math.max(0, now - best.getTime()));
            if (best.hasSpeed()) o.put("speed", best.getSpeed());
            if (best.hasAltitude()) o.put("altitude", best.getAltitude());
            if (best.hasBearing()) o.put("bearing", best.getBearing());
            o.put("providers", providers(lm));
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private static JSONArray providers(LocationManager lm) {
        JSONArray a = new JSONArray();
        try {
            for (String p : lm.getProviders(true)) a.put(p);
        } catch (Exception ignored) {}
        return a;
    }

    public static JSONObject status(Context c) {
        JSONObject o = new JSONObject();
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            o.put("permission", DeviceInfo.hasLocation(c));
            o.put("enabled", DeviceInfo.locationEnabled(c));
            o.put("gps", lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER));
            o.put("network", lm != null && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        } catch (Exception ignored) {}
        return o;
    }
}
