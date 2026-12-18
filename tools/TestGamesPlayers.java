import android.accounts.Account;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Account-free checks against the debug APK's real Binder, lifecycle and player parser. */
public final class TestGamesPlayers {
    private static int checks;
    private static final Handler MAIN;
    static {
        Looper.prepareMainLooper();
        MAIN = new Handler(Looper.getMainLooper());
    }

    public static void main(String[] args) {
        new Thread(() -> {
            try {
                run();
                System.out.println("GAMES_PLAYER_CHECKS=" + checks + " PASS");
                System.exit(0);
            } catch (Throwable error) {
                error.printStackTrace();
                System.exit(1);
            }
        }, "player-checks").start();
        Looper.loop();
    }

    private static void run() throws Exception {
        Class<?> extensions = Class.forName("org.microg.gms.games.ExtensionsKt");
        Method parse = extensions.getMethod("toPlayer", JSONObject.class);
        JSONObject minimal = new JSONObject().put("playerId", "synthetic-player").put("displayName", "Synthetic");
        Object player = parse.invoke(null, minimal);
        equal("synthetic-player", player.getClass().getMethod("getPlayerId").invoke(player));
        // These profile fields are optional in the REST response.
        equal(null, player.getClass().getMethod("getLevelInfo").invoke(player));
        for (String optional : new String[]{"title", "experienceInfo", "avatarImageUrl"}) {
            JSONObject value = new JSONObject(minimal.toString()).put(optional, JSONObject.NULL);
            Object parsed = parse.invoke(null, value);
            equal("synthetic-player", player.getClass().getMethod("getPlayerId").invoke(parsed));
            equal(null, player.getClass().getMethod("getIconImageUri").invoke(parsed));
            equal(null, player.getClass().getMethod("getIconImageUrl").invoke(parsed));
        }
        for (String field : new String[]{"playerId", "displayName"}) {
            for (Object invalid : new Object[]{JSONObject.NULL, " ", 42}) {
                try {
                    parse.invoke(null, new JSONObject(minimal.toString()).put(field, invalid));
                    throw new AssertionError("Accepted malformed " + field);
                } catch (java.lang.reflect.InvocationTargetException error) {
                    equal(true, error.getCause() instanceof IllegalArgumentException);
                }
            }
        }

        Object lifecycle = lifecycle("STARTED");
        IBinder service = service(lifecycle, player);
        for (String id : new String[]{null, "me", "synthetic-player"}) {
            Capture response = call(service, 13006, id, false);
            response.expect(0, 1);
        }
        call(service, 5014, "synthetic-player", null).expect(0, 1);
        // Force must reach the authorization path. The context prevents account
        // or network access, so this must fail rather than return fresh data.
        call(service, 13006, null, true).expect(1, 0);
        call(service, 13006, "different-player", false).expect(1, 0);

        call(service, 6001, null, true).expect(1, 0);
        call(service, 5016, "", null).expect(1, 3);
        call(service, 7002, "", null).expect(1, 3);
        setState(lifecycle, "CREATED");
        call(service, 13006, null, false).expect(0, 1);
        setState(lifecycle, "DESTROYED");
        call(service, 13006, null, false).expect(14, 0);
        call(service, 6001, null, false).expect(14, 0);
        call(service, 7002, "synthetic", null).expect(14, 3);
        call(service(lifecycle("DESTROYED"), player), 13006, null, true).expect(14, 0);
        Capture disconnected = new Capture();
        disconnected.disconnect = true;
        call(service(lifecycle("STARTED"), player), 13006, null, false, disconnected);
        equal(1, disconnected.calls);
        Class<?> pages = Class.forName("org.microg.gms.games.achievements.AchievementResponseKtKt");
        for (String method : new String[]{"toPlayerAchievementListResponse", "toAllAchievementListResponse"}) {
            JSONObject page = new JSONObject().put("nextPageToken", JSONObject.NULL);
            Object last = pages.getMethod(method, JSONObject.class).invoke(null, page);
            equal(null, last.getClass().getMethod("getNextPageToken").invoke(last));
        }
        scoreRows(service);
        fetchRequests();
        gamesSignInFailures();
        popupRequests();
    }

    private static void popupRequests() throws Exception {
        Method parse = Class.forName("org.microg.gms.games.utils.AccountPromptManagerKt")
                .getMethod("gamesPopup", Bundle.class, IBinder.class);
        Class<?> wrapper = Class.forName("com.google.android.gms.common.internal.BinderWrapper");
        IBinder parent = new Binder();
        Parcelable token = (Parcelable) wrapper.getConstructor(IBinder.class).newInstance(parent);
        String provider = (String) Class.forName("org.microg.gms.common.Constants").getField("GMS_PACKAGE_NAME").get(null);
        equal(null, parse.invoke(null, null, null));
        for (String prefix : new String[]{"com.google.android.gms.games.key.", provider + ".games.key."}) {
            Bundle options = new Bundle();
            options.putParcelable(prefix + "popupWindowToken", token);
            equal(null, parse.invoke(null, options, null));
            options.putBoolean(prefix + "showConnectingPopup", true);
            Object popup = parse.invoke(null, options, null);
            equal(parent, popup.getClass().getMethod("getToken").invoke(popup));
            equal(android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL,
                    popup.getClass().getMethod("getGravity").invoke(popup));
            options.putInt(prefix + "connectingPopupGravity", android.view.Gravity.NO_GRAVITY);
            popup = parse.invoke(null, options, null);
            equal(android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL,
                    popup.getClass().getMethod("getGravity").invoke(popup));
            options.putInt(prefix + "connectingPopupGravity", android.view.Gravity.BOTTOM);
            equal(android.view.Gravity.BOTTOM, parse.invoke(null, options, null).getClass()
                    .getMethod("getGravity").invoke(parse.invoke(null, options, null)));
            options.putBoolean(prefix + "skipWelcomePopup", true);
            equal(null, parse.invoke(null, options, parent));
            options.remove(prefix + "skipWelcomePopup");
            options.putBoolean(prefix + "isHeadless", true);
            equal(null, parse.invoke(null, options, parent));
            options.remove(prefix + "isHeadless");
            options.remove(prefix + "popupWindowToken");
            equal(null, parse.invoke(null, options, null));
            equal(parent, parse.invoke(null, options, parent).getClass()
                    .getMethod("getToken").invoke(parse.invoke(null, options, parent)));
        }
        Bundle conflict = new Bundle();
        conflict.putBoolean("com.google.android.gms.games.key.skipWelcomePopup", true);
        conflict.putBoolean(provider + ".games.key.skipWelcomePopup", false);
        equal(null, parse.invoke(null, conflict, parent));
    }

    private static void gamesSignInFailures() throws Exception {
        AtomicInteger binds = new AtomicInteger();
        Context context = new ContextWrapper(null) {
            @Override public String getPackageName() { return "synthetic.caller"; }
            @Override public boolean bindService(Intent intent, ServiceConnection connection, int flags) {
                binds.incrementAndGet();
                return false;
            }
            @Override public void unbindService(ServiceConnection connection) {}
        };
        Object lifecycle = lifecycle("STARTED");
        Object service = Class.forName("org.microg.gms.games.GamesConnectServiceImpl")
                .getConstructor(Context.class, Class.forName("androidx.lifecycle.Lifecycle"), String.class)
                .newInstance(context, lifecycle, context.getPackageName());
        String prefix = "com.google.android.gms.games.internal.connect.";
        Class<?> requestClass = Class.forName(prefix + "GamesSignInRequest");
        Class<?> choiceClass = Class.forName(prefix + "SignInResolutionResult");
        Class<?> callbackClass = Class.forName(prefix + "IGamesConnectCallbacks");
        Method signIn = service.getClass().getMethod("signIn", callbackClass, requestClass);
        String key = (String) Class.forName("org.microg.gms.games.ExtensionsKt").getField("EXTRA_ACCOUNT").get(null);
        Object request = requestClass.getConstructor().newInstance();
        Object choice = choiceClass.getConstructor().newInstance();
        requestClass.getField("previousStepResolutionResult").set(request, choice);
        var results = new java.util.ArrayList<Integer>();
        Object callback = Proxy.newProxyInstance(callbackClass.getClassLoader(), new Class<?>[]{callbackClass},
                (proxy, method, args) -> {
                    if (method.getName().equals("onSignIn")) {
                        results.add((Integer) args[0].getClass().getMethod("getStatusCode").invoke(args[0]));
                        if (args[1] != null) results.add(-1);
                    }
                    return null;
                });
        // Neither a canceled selection nor an account from another provider may start a default lookup.
        onMain(() -> signIn.invoke(service, callback, request));
        choiceClass.getField("resultData").set(choice, new Intent());
        onMain(() -> signIn.invoke(service, callback, request));
        choiceClass.getField("resultData").set(choice, new Intent().putExtra(key, new Account("test", "other")));
        onMain(() -> signIn.invoke(service, callback, request));
        equal(java.util.List.of(16, 16, 5), results);
        equal(0, binds.get());
        requestClass.getField("previousStepResolutionResult").set(request, null);
        onMain(() -> signIn.invoke(service, callback, request));
        equal(1, binds.get());
        equal(java.util.List.of(16, 16, 5, 8), results);
        setState(lifecycle, "DESTROYED");
    }

    private static void scoreRows(IBinder service) throws Exception {
        JSONObject json = new JSONObject().put("beatenScoreTimeSpans", new org.json.JSONArray().put("DAILY"))
                .put("unbeatenScores", new org.json.JSONArray().put(new JSONObject().put("timeSpan", "WEEKLY")
                        .put("score", "1234").put("formattedScore", "1,234").put("scoreTag", "previous")));
        Object response = Class.forName("org.microg.gms.games.leaderboards.LeaderboardResponseKtKt")
                .getMethod("toSubmitLeaderboardScoreResponse", JSONObject.class).invoke(null, json);
        Method build = service.getClass().getDeclaredMethod("scoreSubmissionData", String.class, long.class,
                String.class, response.getClass(), int.class);
        build.setAccessible(true);
        try (java.io.Closeable data = (java.io.Closeable) build.invoke(service, "board", 100L, "today", response, 0)) {
            Class<?> holder = data.getClass();
            equal(3, holder.getMethod("getCount").invoke(data));
            Method number = holder.getMethod("getLong", String.class, int.class, int.class);
            Method string = holder.getMethod("getString", String.class, int.class, int.class);
            for (int i = 0; i < 3; i++) {
                equal((long) i, number.invoke(data, "timeSpan", i, 0));
                equal(i == 2 ? 0L : 1L, number.invoke(data, "hasResult", i, 0));
                equal(i == 0 ? 1L : 0L, number.invoke(data, "newBest", i, 0));
            }
            equal(100L, number.invoke(data, "rawScore", 0, 0));
            equal("100", string.invoke(data, "formattedScore", 0, 0));
            equal("today", string.invoke(data, "scoreTag", 0, 0));
            equal(1234L, number.invoke(data, "rawScore", 1, 0));
            equal("previous", string.invoke(data, "scoreTag", 1, 0));
        }
    }

    private static void fetchRequests() throws Exception {
        Class<?> cache = Class.forName("com.android.volley.Cache");
        Class<?> network = Class.forName("com.android.volley.Network");
        Class<?> delivery = Class.forName("com.android.volley.ResponseDelivery");
        Class<?> queueClass = Class.forName("com.android.volley.RequestQueue");
        AtomicInteger requests = new AtomicInteger();
        String achievements = "https://games.googleapis.com/games/v1/players/me/achievements";
        Object noCache = Proxy.newProxyInstance(cache.getClassLoader(), new Class<?>[]{cache}, (p, method, args) -> {
            if (!method.getName().equals("initialize")) throw new AssertionError("Player request accessed the shared disk cache");
            return null;
        });
        Object fakeNetwork = Proxy.newProxyInstance(network.getClassLoader(), new Class<?>[]{network}, (p, method, args) -> {
            Object request = args[0];
            equal(false, request.getClass().getMethod("shouldCache").invoke(request));
            equal(requests.get() < 2 ? "https://www.googleapis.com/games/v1/players/synthetic%2Fplayer%3Fquery" : achievements,
                    request.getClass().getMethod("getUrl").invoke(request));
            Method headers = request.getClass().getMethod("getHeaders");
            headers.setAccessible(true);
            equal("OAuth token-" + requests.incrementAndGet(), ((java.util.Map<?, ?>) headers.invoke(request)).get("Authorization"));
            return Class.forName("com.android.volley.NetworkResponse")
                    .getConstructor(int.class, byte[].class, java.util.Map.class, boolean.class, long.class)
                    .newInstance(200, "{\"playerId\":\"synthetic\",\"displayName\":\"Synthetic\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            java.util.Map.of("Cache-Control", "max-age=3600"), false, 0L);
        });
        Object executorDelivery = Class.forName("com.android.volley.ExecutorDelivery").getConstructor(java.util.concurrent.Executor.class)
                .newInstance((java.util.concurrent.Executor) Runnable::run);
        Object queue = queueClass.getConstructor(cache, network, int.class, delivery).newInstance(noCache, fakeNetwork, 1, executorDelivery);
        Class<?> continuation = Class.forName("kotlin.coroutines.Continuation");
        Method fetch = Class.forName("org.microg.gms.games.ExtensionsKt")
                .getMethod("fetchPlayer", Context.class, String.class, String.class, queueClass, continuation);
        Method games = Class.forName("org.microg.gms.games.ExtensionsKt").getMethod("requestGamesInfo", Context.class,
                int.class, String.class, String.class, java.util.HashMap.class, JSONObject.class, queueClass, continuation);
        queueClass.getMethod("start").invoke(queue);
        try {
            for (int i = 1; i <= 4; i++) {
                CountDownLatch done = new CountDownLatch(1);
                Object[] result = new Object[1];
                Object completion = Proxy.newProxyInstance(continuation.getClassLoader(), new Class<?>[]{continuation}, (p, method, args) -> {
                    if (method.getName().equals("getContext")) return Class.forName("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null);
                    result[0] = args[0];
                    done.countDown();
                    return null;
                });
                Object immediate = i <= 2
                        ? fetch.invoke(null, new ContextWrapper(null), "token-" + i, "synthetic/player?query", queue, completion)
                        : games.invoke(null, new ContextWrapper(null), 0, "token-" + i, achievements, null, null, queue, completion);
                if (immediate instanceof JSONObject) result[0] = immediate;
                else equal(true, done.await(10, TimeUnit.SECONDS));
                equal("synthetic", ((JSONObject) result[0]).getString("playerId"));
            }
            equal(4, requests.get());
        } finally {
            queueClass.getMethod("stop").invoke(queue);
        }
    }

    private static Object lifecycle(String state) throws Exception {
        Class<?> owner = Class.forName("androidx.lifecycle.LifecycleOwner");
        Object[] lifecycle = new Object[1];
        Object proxy = Proxy.newProxyInstance(owner.getClassLoader(), new Class<?>[]{owner},
                (p, method, args) -> lifecycle[0]);
        lifecycle[0] = onMain(() -> Class.forName("androidx.lifecycle.LifecycleRegistry")
                .getConstructor(owner).newInstance(proxy));
        // Transition through CREATED so destruction is a valid lifecycle event.
        setState(lifecycle[0], "CREATED");
        setState(lifecycle[0], state);
        return lifecycle[0];
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void setState(Object lifecycle, String name) throws Exception {
        Class<?> state = Class.forName("androidx.lifecycle.Lifecycle$State");
        onMain(() -> lifecycle.getClass().getMethod("setCurrentState", state)
                .invoke(lifecycle, Enum.valueOf((Class) state, name)));
    }

    private static IBinder service(Object lifecycle, Object player) throws Exception {
        Context context = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public String getPackageName() { return "synthetic.caller"; }
            @Override public Object getSystemService(String name) {
                throw new UnsupportedOperationException("Account access disabled in this test");
            }
        };
        return (IBinder) Class.forName("org.microg.gms.games.GamesServiceImpl")
                .getConstructor(Context.class, Class.forName("androidx.lifecycle.Lifecycle"),
                        String.class, Account.class, Class.forName("com.google.android.gms.games.Player"))
                .newInstance(context, lifecycle, "synthetic.caller", new Account("synthetic", "synthetic"), player);
    }

    private static Capture call(IBinder service, int transaction, String id, Boolean force) throws Exception {
        return call(service, transaction, id, force, new Capture());
    }

    private static Capture call(IBinder service, int transaction, String id, Boolean force, Capture result) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("com.google.android.gms.games.internal.IGamesService");
            data.writeStrongBinder(result);
            if (transaction == 6001) {
                result.callbackCode = 5002;
            } else {
                data.writeString(id);
                if (transaction == 5016 || transaction == 7002) {
                    result.callbackCode = 5006;
                    data.writeLong(123L);
                    if (transaction == 7002) data.writeString(null);
                }
            }
            if (force != null) data.writeInt(force ? 1 : 0);
            equal(true, service.transact(transaction, data, reply, 0));
            reply.readException();
            equal(true, result.done.await(10, TimeUnit.SECONDS));
            return result;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static final class Capture extends Binder {
        final CountDownLatch done = new CountDownLatch(1);
        volatile int status = -1, rows = -1, calls, callbackCode = 5007;
        boolean disconnect;

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (disconnect) {
                calls++;
                done.countDown();
                throw new RemoteException("Synthetic disconnected client");
            }
            try {
                equal(callbackCode, code);
                data.enforceInterface("com.google.android.gms.games.internal.IGamesCallbacks");
                equal(1, data.readInt());
                Class<?> holder = Class.forName("com.google.android.gms.common.data.DataHolder");
                Object value = ((Parcelable.Creator<?>) holder.getField("CREATOR").get(null)).createFromParcel(data);
                try {
                    status = (int) holder.getMethod("getStatusCode").invoke(value);
                    rows = (int) holder.getMethod("getCount").invoke(value);
                    equal(0, data.dataAvail());
                    calls++;
                } finally {
                    holder.getMethod("close").invoke(value);
                }
                if (reply != null) reply.writeNoException();
                done.countDown();
                return true;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        void expect(int expectedStatus, int expectedRows) {
            equal(expectedStatus, status);
            equal(expectedRows, rows);
            equal(1, calls);
        }
    }

    private static <T> T onMain(java.util.concurrent.Callable<T> call) throws Exception {
        FutureTask<T> result = new FutureTask<>(call);
        MAIN.post(result);
        return result.get(10, TimeUnit.SECONDS);
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        checks++;
    }
}
