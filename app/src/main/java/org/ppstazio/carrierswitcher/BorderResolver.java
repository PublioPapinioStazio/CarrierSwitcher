package org.ppstazio.carrierswitcher;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

public class BorderResolver {

    private static final String TAG = "BorderResolver";
    private static final String ASSET = "borders.geojson";

    // Bbox di sicurezza: fuori da quest'area restituiamo null (non agiamo).
    // Coprire IT nord + CH centro-sud abbondantemente.
    private static final double BBOX_MIN_LAT = 44.0, BBOX_MAX_LAT = 48.0;
    private static final double BBOX_MIN_LON =  6.0, BBOX_MAX_LON = 12.5;

    // Override hand-crafted per il panhandle del Mendrisiotto (CH).
    // Natural Earth 10m semplifica la zona di Chiasso classificandola come IT.
    // Poligono in [lat, lon], any winding.
    private static final double[][] MENDRISIOTTO_CH_OVERRIDE = {
            {45.965, 8.920},
            {45.965, 9.105},
            {45.890, 9.080},
            {45.850, 9.050},
            {45.835, 9.043},
            {45.831, 9.025},
            {45.825, 9.012},
            {45.820, 9.000},
            {45.825, 8.980},
            {45.838, 8.960},
            {45.857, 8.940},
            {45.890, 8.930},
    };

    private static final class Polygon {
        final double[][] outer;       // [[lon, lat], ...]
        final double[][][] holes;
        Polygon(double[][] outer, double[][][] holes) { this.outer = outer; this.holes = holes; }
    }

    private static final class CountryShape {
        final String iso;
        final List<Polygon> polygons;
        CountryShape(String iso, List<Polygon> polygons) { this.iso = iso; this.polygons = polygons; }
    }

    private final List<CountryShape> shapes = new ArrayList<>();

    public BorderResolver(Context ctx) {
        try {
            String json = readAsset(ctx, ASSET);
            JSONObject root = new JSONObject(json);
            JSONArray features = root.getJSONArray("features");
            Log.i(TAG, "feature totali nel GeoJSON: " + features.length());

            int logged = 0;
            for (int i = 0; i < features.length(); i++) {
                JSONObject f = features.getJSONObject(i);
                JSONObject props = f.optJSONObject("properties");

                if (logged < 3 && props != null) {
                    Log.i(TAG, "esempio props feature " + i + ": " + props.toString());
                    logged++;
                }

                String iso = isoOf(props);
                if (!"IT".equals(iso) && !"CH".equals(iso)) continue;

                JSONObject geom = f.getJSONObject("geometry");
                String type = geom.getString("type");
                JSONArray coords = geom.getJSONArray("coordinates");

                List<Polygon> polys = new ArrayList<>();
                if ("Polygon".equals(type)) {
                    polys.add(parsePolygon(coords));
                } else if ("MultiPolygon".equals(type)) {
                    for (int j = 0; j < coords.length(); j++) {
                        polys.add(parsePolygon(coords.getJSONArray(j)));
                    }
                }
                shapes.add(new CountryShape(iso, polys));
                Log.i(TAG, "Caricato " + iso + " con " + polys.size() + " poligono/i");
            }
        } catch (Exception e) {
            Log.e(TAG, "Errore caricamento " + ASSET, e);
        }
    }

    public String resolve(double lat, double lon) {
        if (lat < BBOX_MIN_LAT || lat > BBOX_MAX_LAT || lon < BBOX_MIN_LON || lon > BBOX_MAX_LON) {
            Log.w(TAG, "fuori bbox: lat=" + lat + " lon=" + lon);
            return null;
        }
        if (pointInOverride(lat, lon, MENDRISIOTTO_CH_OVERRIDE)) {
            Log.i(TAG, "override Mendrisiotto → CH");
            return "CH";
        }
        //Log.i(TAG, "shapes caricati: " + shapes.size());
        for (String iso : new String[]{"CH", "IT"}) {
            for (CountryShape s : shapes) {
                if (!iso.equals(s.iso)) continue;
                boolean hit = containsPoint(s, lat, lon);
                //Log.i(TAG, "  test " + s.iso + " (" + s.polygons.size() + " poly) → " + hit);
                if (hit) return s.iso;
            }
        }
        return null;
    }

    // Ray-casting su array [[lat, lon], ...] (formato diverso dal GeoJSON [lon, lat])
    private static boolean pointInOverride(double lat, double lon, double[][] poly) {
        boolean inside = false;
        int n = poly.length;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double xi = poly[i][1], yi = poly[i][0];
            double xj = poly[j][1], yj = poly[j][0];
            boolean cross = ((yi > lat) != (yj > lat))
                    && (lon < (xj - xi) * (lat - yi) / (yj - yi) + xi);
            if (cross) inside = !inside;
        }
        return inside;
    }

    private static boolean containsPoint(CountryShape s, double lat, double lon) {
        for (Polygon p : s.polygons) {
            if (pointInRing(lat, lon, p.outer)) {
                for (double[][] hole : p.holes) {
                    if (pointInRing(lat, lon, hole)) return false;
                }
                return true;
            }
        }
        return false;
    }

    // Ray-casting verso est. ring in formato [[lon, lat], ...]
    private static boolean pointInRing(double lat, double lon, double[][] ring) {
        boolean inside = false;
        int n = ring.length;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double xi = ring[i][0], yi = ring[i][1];
            double xj = ring[j][0], yj = ring[j][1];
            boolean intersect = ((yi > lat) != (yj > lat))
                    && (lon < (xj - xi) * (lat - yi) / (yj - yi) + xi);
            if (intersect) inside = !inside;
        }
        return inside;
    }

    private static Polygon parsePolygon(JSONArray rings) throws Exception {
        double[][] outer = ringToArray(rings.getJSONArray(0));
        double[][][] holes = new double[rings.length() - 1][][];
        for (int i = 1; i < rings.length(); i++) {
            holes[i - 1] = ringToArray(rings.getJSONArray(i));
        }
        return new Polygon(outer, holes);
    }

    private static double[][] ringToArray(JSONArray ring) throws Exception {
        double[][] out = new double[ring.length()][2];
        for (int i = 0; i < ring.length(); i++) {
            JSONArray pt = ring.getJSONArray(i);
            out[i][0] = pt.getDouble(0); // lon
            out[i][1] = pt.getDouble(1); // lat
        }
        return out;
    }

    private static String isoOf(JSONObject props) {
        if (props == null) return null;
        String[] keys = {
                "ISO_A2", "iso_a2", "ISO_A2_EH",
                "ISO3166-1-Alpha-2", "ISO3166_1_Alpha_2",
                "ADM0_A3", "adm0_a3", "ISO_A3", "iso_a3"
        };
        for (String k : keys) {
            String v = props.optString(k, "");
            if (v.isEmpty() || "null".equalsIgnoreCase(v) || "-99".equals(v)) continue;
            if ("IT".equalsIgnoreCase(v) || "ITA".equalsIgnoreCase(v)) return "IT";
            if ("CH".equalsIgnoreCase(v) || "CHE".equalsIgnoreCase(v)) return "CH";
        }
        // Fallback per name
        String name = props.optString("name", props.optString("NAME", ""));
        if ("Italy".equalsIgnoreCase(name) || "Italia".equalsIgnoreCase(name)) return "IT";
        if ("Switzerland".equalsIgnoreCase(name) || "Svizzera".equalsIgnoreCase(name)) return "CH";
        return null;
    }

    private static String readAsset(Context ctx, String name) throws Exception {
        try (InputStream is = ctx.getAssets().open(name);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"))) {
            StringBuilder sb = new StringBuilder(1 << 20);
            char[] buf = new char[8192];
            int n;
            while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
            return sb.toString();
        }
    }
}
