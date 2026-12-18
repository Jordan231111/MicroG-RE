// SPDX-License-Identifier: Apache-2.0
import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** On-device protocol checks with synthetic input only. No account service, HTTP or game calls. */
public final class TestPlayerGameEvents {
    private static int checks;
    // SafeParcel uses a field ID plus a byte count. Extended sizes follow the header.
    private static int startField(Parcel p, int id) {
        p.writeInt(0xffff0000 | id);
        p.writeInt(0);
        return p.dataPosition();
    }
    private static void finishField(Parcel p, int start) {
        int end = p.dataPosition();
        p.setDataPosition(start - Integer.BYTES);
        p.writeInt(end - start);
        p.setDataPosition(end);
    }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Player event contract check " + (checks + 1));
        checks++;
    }

    private static void reject(Method method, Object... args) throws Exception {
        try {
            method.invoke(null, args);
            throw new AssertionError("Invalid input accepted");
        } catch (InvocationTargetException error) {
            check(error.getCause() instanceof IllegalArgumentException ||
                    error.getCause() instanceof org.json.JSONException);
        }
    }

    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            error.printStackTrace();
            System.exit(1);
        });
        Class<?> stub = Class.forName("com.google.android.gms.games.internal.IGamesService$Stub");
        String[] calls = {"recordPlayerGameEvent", "recordPlayerGameEvents", "requestPlayerGameEventsUpload"};
        for (int i = 0; i < calls.length; i++) {
            var id = stub.getDeclaredField("TRANSACTION_" + calls[i]);
            id.setAccessible(true);
            check(id.getInt(null) == 27014 + i);
        }
        Class<?> event = Class.forName("com.google.android.gms.games.playergameevent.PlayerGameEvent");
        Class<?> helper = Class.forName("org.microg.gms.games.PlayerGameEvents");
        Method encode = helper.getMethod("encode", event, long.class, long.class);
        Method request = helper.getMethod("request", String.class, List.class);
        Method failures = helper.getMethod("failures", JSONObject.class, int.class);

        Bundle properties = new Bundle();
        properties.putLong("counter", Long.MAX_VALUE);
        properties.putDouble("fraction", 1.5);
        properties.putBoolean("flag", true);
        properties.putString("label", "fixture");
        // Construct the three SafeParcel fields independently from the receiver's class.
        Parcel parcel = Parcel.obtain();
        Object input;
        try {
            int header = startField(parcel, 0x4f45);
            parcel.writeInt((Long.BYTES << 16) | 1);
            parcel.writeLong(1200L);
            int name = startField(parcel, 2);
            parcel.writeString("test_event");
            finishField(parcel, name);
            int bundle = startField(parcel, 3);
            parcel.writeBundle(properties);
            finishField(parcel, bundle);
            finishField(parcel, header);
            parcel.setDataPosition(0);
            input = ((Parcelable.Creator<?>)event.getField("CREATOR").get(null)).createFromParcel(parcel);
            check(parcel.dataAvail() == 0);
        } finally {
            parcel.recycle();
        }
        JSONObject encoded = (JSONObject)encode.invoke(null, input, 10000L, 2200L);
        check("test_event".equals(encoded.getString("eventName")));
        check("1970-01-01T00:00:09.000Z".equals(encoded.getString("eventTime")));
        check(UUID.fromString(encoded.getString("eventId")).version() == 4);
        check(!input.toString().contains("test_event"));
        JSONObject fields = encoded.getJSONObject("eventProperties");
        check(Long.toString(Long.MAX_VALUE).equals(fields.getJSONObject("counter").getString("intValue")));
        check(fields.getJSONObject("flag").getBoolean("boolValue"));
        check(fields.getJSONObject("fraction").getDouble("doubleValue") == 1.5);
        check("fixture".equals(fields.getJSONObject("label").getString("stringValue")));

        JSONObject batch = (JSONObject)request.invoke(null, "test.host", Collections.nCopies(30, encoded));
        check(batch.getJSONArray("events").length() == 30);
        check(batch.getString("packageName").equals("test.host"));
        check(batch.getJSONArray("events").getJSONObject(0).getString("eventId").equals(encoded.getString("eventId")));
        reject(request, "test.host", Collections.nCopies(31, encoded));
        reject(request, "test.host", List.of());
        check(((Map<?,?>)failures.invoke(null, new JSONObject(), 2)).isEmpty());
        JSONObject partial = new JSONObject().put("failedRequests",
                new JSONObject().put("1", new JSONObject().put("code", 14)));
        check(failures.invoke(null, partial, 2).equals(Map.of(1, 14)));
        reject(failures, partial, 1);
        reject(encode, input, 10000L, 1100L);
        queue(input);
        event.getField("eventName").set(input, "");
        reject(encode, input, 10000L, 2200L);
        event.getField("eventName").set(input, "test_event");
        event.getField("eventProperties").set(input, properties);
        properties.putDouble("invalid", Double.NaN);
        reject(encode, input, 10000L, 2200L);
        properties.remove("invalid");
        properties.putString("oversize", String.join("", Collections.nCopies(1025, "x")));
        reject(encode, input, 10000L, 2200L);
        properties.clear();
        for (int i = 0; i < 26; i++) properties.putLong("k"+i, i);
        reject(encode, input, 10000L, 2200L);
        System.out.println("PLAYER_GAME_EVENTS_CHECKS=" + checks + " PASS");
    }

    /** Run the release queue with a local sender. No payload leaves the test process. */
    private static void queue(Object input) throws Exception {
        Class<?> context = Class.forName("kotlin.coroutines.CoroutineContext");
        Object empty = Class.forName("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null);
        Class<?> scopeType = Class.forName("kotlinx.coroutines.CoroutineScope");
        Object scope = Class.forName("kotlinx.coroutines.CoroutineScopeKt")
                .getMethod("CoroutineScope", context).invoke(null, empty);
        Class<?> function = Class.forName("kotlin.jvm.functions.Function2");
        var submitted = new LinkedBlockingQueue<JSONArray>();
        var calls = new AtomicInteger();
        Object sender = Proxy.newProxyInstance(function.getClassLoader(), new Class<?>[]{function},
                (proxy, method, args) -> {
                    if (!method.getName().equals("invoke")) return null;
                    submitted.offer(((JSONObject)args[0]).getJSONArray("events"));
                    // One retryable event, one permanent error. Never resubmit a success.
                    if (calls.incrementAndGet() == 1) return new JSONObject().put("failedRequests",
                            new JSONObject().put("1", new JSONObject().put("code", 14))
                                    .put("2", new JSONObject().put("code", 3)));
                    return new JSONObject();
                });
        Class<?> events = Class.forName("org.microg.gms.games.PlayerGameEvents");
        Object queue = events.getConstructor(scopeType, String.class, function)
                .newInstance(scope, "test.host", sender);
        Method record = events.getMethod("record", List.class);
        Method flush = events.getMethod("requestUpload");
        flush.invoke(queue);
        check(submitted.isEmpty());
        record.invoke(queue, Collections.nCopies(31, input));
        flush.invoke(queue);
        JSONArray first = submitted.poll(5, TimeUnit.SECONDS);
        JSONArray retry = submitted.poll(5, TimeUnit.SECONDS);
        JSONArray last = submitted.poll(5, TimeUnit.SECONDS);
        check(first != null && first.length() == 30);
        check(retry != null && retry.length() == 1);
        check(last != null && last.length() == 1);
        String retryId = first.getJSONObject(1).getString("eventId");
        check(retryId.equals(retry.getJSONObject(0).getString("eventId")));
        check(!retryId.equals(last.getJSONObject(0).getString("eventId")));
        record.invoke(queue, List.of(input));
        flush.invoke(queue);
        JSONArray next = submitted.poll(5, TimeUnit.SECONDS);
        check(next != null && next.length() == 1);
        check(submitted.poll(350, TimeUnit.MILLISECONDS) == null && calls.get() == 4);
    }
}
