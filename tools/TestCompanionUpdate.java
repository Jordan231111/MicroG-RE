import android.content.Context;
import android.content.ContextWrapper;
import java.lang.reflect.Method;

/** Exercise the real updater and migration guard without consulting the network or any account. */
public final class TestCompanionUpdate {
    public static void main(String[] args) throws Exception {
        String applicationId = (String) Class.forName("com.google.android.gms.BuildConfig")
                .getField("APPLICATION_ID").get(null);
        if (!"app.revanced.android.gms".equals(applicationId)) throw new AssertionError(applicationId);
        Context self = new ContextWrapper(null) {
            @Override public String getPackageName() { return applicationId; }
        };
        Class<?> migration = Class.forName("org.microg.gms.migration.LegacyMicroG");
        if ((boolean) migration.getMethod("isInstalled", Context.class)
                .invoke(migration.getField("INSTANCE").get(null), self)) {
            throw new AssertionError("This app must never be its own migration target");
        }

        Class<?> type = Class.forName("org.microg.gms.ui.updater.AppUpdater");
        Object updater = type.getField("INSTANCE").get(null);
        Method url = type.getDeclaredMethod("releaseAssetUrl", String.class, boolean.class, String.class);
        url.setAccessible(true);
        Class<?> json = Class.forName("com.google.gson.JsonObject");
        Object gson = Class.forName("com.google.gson.Gson").getConstructor().newInstance();
        Method read = gson.getClass().getMethod("fromJson", String.class, Class.class);
        Method parse = type.getDeclaredMethod("parseReleaseObject", json, boolean.class, String.class, boolean.class);
        parse.setAccessible(true);

        String base = "https://github.com/Jordan231111/MicroG-RE/releases/download/8.0.2/";
        String assets = "";
        for (String abi : new String[]{null, "arm64-v8a", "armeabi-v7a"}) {
            for (boolean hidden : new boolean[]{true, false}) {
                String suffix = abi == null ? (hidden ? "-noicon" : "") : (hidden ? "-noicon-" : "-icon-") + abi;
                String name = "microg-8.0.2" + suffix + ".apk";
                if (!(base + name).equals(url.invoke(updater, "8.0.2", hidden, abi))) throw new AssertionError(name);
                if (!assets.isEmpty()) assets += ",";
                assets += "{\"name\":\"" + name + "\",\"download_url\":\"" + base + name + "\"}";
            }
        }
        String feed = "{\"version\":\"8.0.2\",\"assets\":[" + assets + "]}";
        Object release = read.invoke(gson, feed, json);
        for (String abi : new String[]{null, "arm64-v8a", "armeabi-v7a"}) {
            for (boolean hidden : new boolean[]{true, false}) {
                Object selected = parse.invoke(updater, release, hidden, abi, true);
                if (selected == null || !url.invoke(updater, "8.0.2", hidden, abi)
                        .equals(selected.getClass().getMethod("getAssetUrl").invoke(selected))) {
                    throw new AssertionError("Wrong variant for " + abi + ", hidden=" + hidden);
                }
            }
        }
        Object foreign = read.invoke(gson, feed.replace(base, "https://example.invalid/"), json);
        if (parse.invoke(updater, foreign, false, "arm64-v8a", true) != null) throw new AssertionError("Foreign APK accepted");
        System.out.println("COMPANION_UPDATE=PASS; in-place upgrade, six variants, foreign URL rejected");
    }
}
