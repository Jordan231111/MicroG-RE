import android.accounts.Account;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.os.Parcelable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/** Exercise real request factories without launching consent or accessing accounts. */
public final class TestSignInRequests {
    public static void main(String[] args) throws Exception {
        // app_process has no app process record for Android's crash reporter.
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            error.printStackTrace();
            System.exit(1);
        });
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getDeclaredMethod("systemMain").invoke(null);
        Context system = (Context) activityThread.getDeclaredMethod("getSystemContext").invoke(thread);
        Context context = system.createPackageContext("com.android.shell", 0);
        Class<?> ownerClass = Class.forName("androidx.lifecycle.LifecycleOwner");
        Object owner = Proxy.newProxyInstance(ownerClass.getClassLoader(), new Class<?>[]{ownerClass},
                (proxy, method, values) -> null);
        Object lifecycle = Class.forName("androidx.lifecycle.LifecycleRegistry")
                .getConstructor(ownerClass).newInstance(owner);
        Class<?> service = Class.forName("org.microg.gms.auth.credentials.identity.IdentitySignInServiceImpl");
        Class<?> lifecycleClass = Class.forName("androidx.lifecycle.Lifecycle");
        Object firstClient = service.getConstructor(Context.class, String.class, lifecycleClass)
                .newInstance(context, "test.first", lifecycle);
        Object secondClient = service.getConstructor(Context.class, String.class, lifecycleClass)
                .newInstance(context, "test.second", lifecycle);
        List<PendingIntent> pending = new ArrayList<>();
        List<String> nonces = new ArrayList<>();
        try {
            for (String name : new String[]{"performGoogleSignIn", "performFidoSignIn"}) {
                Method factory = service.getDeclaredMethod(name, Bundle.class);
                factory.setAccessible(true);
                for (Object client : new Object[]{firstClient, secondClient}) {
                    for (int i = 0; i < 3; i++) {
                        Bundle request = new Bundle();
                        String nonce = "synthetic-nonce-" + pending.size();
                        request.putString("nonce", nonce);
                        PendingIntent created = (PendingIntent) factory.invoke(client, request);
                        boolean collides = pending.contains(created);
                        pending.add(created);
                        nonces.add(nonce);
                        if (collides) throw new AssertionError("Concurrent " + name + " requests share a pending intent");
                    }
                }
            }
            Method getIntent = PendingIntent.class.getDeclaredMethod("getIntent");
            getIntent.setAccessible(true);
            for (int i = 0; i < pending.size(); i++) {
                Intent request = (Intent) getIntent.invoke(pending.get(i));
                if (!nonces.get(i).equals(request.getStringExtra("nonce"))) {
                    throw new AssertionError("A pending request's nonce was replaced");
                }
            }
            verifyCallerValidation(context);
            verifyGamesSignIn(context, pending, getIntent);
            System.out.println("SIGN_IN_REQUESTS=PASS; " + pending.size() + " isolated pending intents");
        } finally {
            for (PendingIntent intent : pending) intent.cancel();
        }
    }

    private static void verifyGamesSignIn(Context context, List<PendingIntent> pending, Method getIntent) throws Exception {
        Class<?> activity = Class.forName("org.microg.gms.games.GamesSignInActivityKt");
        Class<?> games = Class.forName("org.microg.gms.games.ExtensionsKt");
        Class<?> auth = Class.forName("org.microg.gms.auth.AuthConstants");
        String accountType = (String) auth.getField("DEFAULT_ACCOUNT_TYPE").get(null);
        String accountKey = (String) games.getField("EXTRA_ACCOUNT").get(null);
        String scopesKey = (String) games.getField("EXTRA_SCOPES").get(null);
        Class<?> scope = Class.forName("com.google.android.gms.common.api.Scope");
        Class<?> scopes = Class.forName("com.google.android.gms.common.Scopes");
        String lite = (String) scopes.getField("GAMES_LITE").get(null);
        Parcelable[] requested = (Parcelable[]) java.lang.reflect.Array.newInstance(scope, 1);
        Method resolve = activity.getMethod("gamesSignInResolution", Context.class, String.class, Account.class, requested.getClass());
        Account selected = new Account("first@example.invalid", accountType);
        requested[0] = (Parcelable) scope.getConstructor(String.class).newInstance(lite);
        PendingIntent first = (PendingIntent) resolve.invoke(null, context, "test.game", selected, requested);
        pending.add(first);
        requested[0] = (Parcelable) scope.getConstructor(String.class).newInstance(scopes.getField("GAMES").get(null));
        PendingIntent other = (PendingIntent) resolve.invoke(null, context, "test.game", null, requested);
        pending.add(other);
        if (first.equals(other)) throw new AssertionError("Games resolutions share a pending intent");
        Intent original = (Intent) getIntent.invoke(first);
        original.setExtrasClassLoader(scope.getClassLoader());
        Parcelable[] originalScopes = original.getParcelableArrayExtra(scopesKey);
        if (!selected.equals(original.getParcelableExtra(accountKey)) || originalScopes.length != 1
                || !lite.equals(scope.getMethod("getScopeUri").invoke(originalScopes[0])))
            throw new AssertionError("New Games request replaced a pending account or scope");

        Class<?> options = Class.forName("com.google.android.gms.auth.api.signin.GoogleSignInOptions");
        Object manager = Class.forName("org.microg.gms.auth.signin.ExtensionsKt")
                .getMethod("getOAuthManager", Context.class, String.class, options, Account.class, String.class)
                .invoke(null, context, "test.game", options.getField("DEFAULT_GAMES_SIGN_IN").get(null), selected, null);
        if (!games.getField("SERVICE_GAMES_LITE").get(null).equals(manager.getClass().getMethod("getService").invoke(manager)))
            throw new AssertionError("Interactive and automatic Games sign-in request different grants");

        Method read = activity.getMethod("gamesSignInAccount", int.class, Intent.class);
        Class<?> status = Class.forName("com.google.android.gms.common.api.Status");
        String statusKey = (String) auth.getField("GOOGLE_SIGN_IN_STATUS").get(null);
        Intent data = new Intent().putExtra(statusKey, (Parcelable) status.getField("SUCCESS").get(null));
        if (read.invoke(null, Activity.RESULT_OK, data) != null) throw new AssertionError("Missing Games account accepted");
        Parcelable result = (Parcelable) Class.forName("com.google.android.gms.auth.api.signin.GoogleSignInAccount")
                .getMethod("fromAccount", Account.class).invoke(null, selected);
        data.putExtra((String) auth.getField("GOOGLE_SIGN_IN_ACCOUNT").get(null), result);
        if (!selected.equals(read.invoke(null, Activity.RESULT_OK, data))) throw new AssertionError("Games account lost");
        if (read.invoke(null, Activity.RESULT_CANCELED, data) != null) throw new AssertionError("Canceled choice accepted");
        data.putExtra(statusKey, (Parcelable) status.getField("INTERNAL_ERROR").get(null));
        if (read.invoke(null, Activity.RESULT_OK, data) != null) throw new AssertionError("Failed sign-in accepted");
    }

    private static void verifyCallerValidation(Context context) throws Exception {
        Class<?> requestClass = Class.forName("com.google.android.gms.common.internal.GetServiceRequest");
        Class<?> serviceKind = Class.forName("org.microg.gms.common.GmsService");
        Class<?> callbackClass = Class.forName("com.google.android.gms.common.internal.IGmsCallbacks");
        Object callback = Proxy.newProxyInstance(callbackClass.getClassLoader(), new Class<?>[]{callbackClass},
                (proxy, method, values) -> null);
        Method attach = android.content.ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        attach.setAccessible(true);
        String[][] services = {
            {"org.microg.gms.auth.credentials.identity.IdentitySignInService", "AUTH_API_IDENTITY_SIGNIN"},
            {"org.microg.gms.identitycredentials.IdentityCredentialApiService", "IDENTITY_CREDENTIALS"}
        };
        for (String[] entry : services) {
            Object kind = serviceKind.getField(entry[1]).get(null);
            Object request = requestClass.getConstructor(int.class)
                    .newInstance(serviceKind.getField("SERVICE_ID").getInt(kind));
            requestClass.getField("packageName").set(request, "android");
            Class<?> service = Class.forName(entry[0]);
            Object instance = service.getConstructor().newInstance();
            attach.invoke(instance, context);
            try {
                service.getMethod("handleServiceRequest", callbackClass, requestClass, serviceKind)
                        .invoke(instance, callback, request, kind);
                throw new AssertionError("Foreign caller package accepted by " + entry[0]);
            } catch (java.lang.reflect.InvocationTargetException error) {
                if (!(error.getCause() instanceof SecurityException)) throw error;
            }
        }
    }
}
