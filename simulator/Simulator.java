import java.net.URI;
import java.net.http.*;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Run: java simulator/Simulator.java <baseUrl>   (100 moving riders, 200 orders) */
public class Simulator {
    static final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    static String base;
    static final Map<String, String> owner = new ConcurrentHashMap<>();
    static final AtomicInteger delivered = new AtomicInteger(), doubleAssigned = new AtomicInteger(),
        overCapacity = new AtomicInteger(), errors = new AtomicInteger(), netErrors = new AtomicInteger();
    static final Map<String, AtomicInteger> seen = new ConcurrentHashMap<>();

    static void netError(Exception e) {
        netErrors.incrementAndGet();
        String what = e.toString();
        if (seen.size() < 10 && seen.putIfAbsent(what, new AtomicInteger()) == null) System.out.println("network error: " + what);
    }

    record Actor(String id, String token) {}

    static HttpResponse<String> call(String method, String path, String token, String body, String... headers)
            throws Exception {
        var req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        if (token != null) req.header("Authorization", "Bearer " + token);
        for (int i = 0; i < headers.length; i += 2) req.header(headers[i], headers[i + 1]);
        var res = http.send(req.build(), BodyHandlers.ofString());
        if (res.statusCode() >= 500 && errors.incrementAndGet() <= 5)
            System.out.println(res.statusCode() + " " + method + " " + path + " " + res.body());
        return res;
    }

    static List<String> all(String json, String key) {
        var m = Pattern.compile("\"" + key + "\":\"([^\"]+)\"").matcher(json);
        var out = new ArrayList<String>();
        while (m.find()) out.add(m.group(1));
        return out;
    }

    static List<Actor> actors(String json, String group) {
        int start = json.indexOf("\"" + group + "\":[");
        String part = json.substring(start, json.indexOf(']', start));
        var ids = all(part, "id");
        var tokens = all(part, "token");
        var out = new ArrayList<Actor>();
        for (int i = 0; i < ids.size(); i++) out.add(new Actor(ids.get(i), tokens.get(i)));
        return out;
    }

    public static void main(String[] args) throws Exception {
        base = args.length > 0 ? args[0] : "http://localhost:8080";
        double lat = 10 + Math.random() * 20, lng = 77.45;
        String made = call("POST", "/api/eval/actors", null, "{\"riders\":100,\"restaurants\":10,\"customers\":20,"
            + "\"rider_capacity\":2,\"near\":{\"lat\":" + lat + ",\"lng\":" + lng + "}}").body();
        var riders = actors(made, "riders");
        var restaurants = actors(made, "restaurants");
        var customers = actors(made, "customers");
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        var running = new AtomicBoolean(true);
        for (var rider : riders) pool.submit(() -> ride(rider, lat, lng, running, pool));
        Thread.sleep(6000);

        System.out.println("Creating 200 orders...");
        var gate = new Semaphore(10);
        for (int i = 0; i < 200; i++) {
            var rest = restaurants.get(i % restaurants.size());
            var cust = customers.get(i % customers.size());
            gate.acquire();
            pool.submit(() -> {
                try { place(rest, cust, lat, lng); }
                catch (Exception e) { netError(e); }
                finally { gate.release(); }
            });
        }
        var end = Instant.now().plusSeconds(240);
        while (delivered.get() < 200 && Instant.now().isBefore(end)) {
            Thread.sleep(5000);
            System.out.println("delivered " + delivered.get() + "/200");
        }
        running.set(false);
        System.out.println("delivered=" + delivered + " doubleAssigned=" + doubleAssigned
            + " overCapacity=" + overCapacity + " serverErrors=" + errors + " networkErrors=" + netErrors);
        System.exit(doubleAssigned.get() + overCapacity.get() == 0 ? 0 : 1);
    }

    static void place(Actor rest, Actor cust, double lat, double lng) throws Exception {
        String order = call("POST", "/api/orders", cust.token(), "{\"restaurantId\":\"" + rest.id()
            + "\",\"items\":[{\"name\":\"Meal\",\"qty\":1,\"price\":200}],\"drop\":{\"lat\":" + (lat + 0.005)
            + ",\"lng\":" + lng + "}}", "Idempotency-Key", UUID.randomUUID().toString()).body();
        String id = all(order, "id").get(0);
        String body = "{\"id\":\"evt_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\","
            + "\"data\":{\"order_id\":\"" + id + "\",\"amount\":200}}";
        long t = Instant.now().getEpochSecond();
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_aiopen_r2_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        call("POST", "/api/payments/webhook", null, body, "X-Signature", "t=" + t + ",v1=" + sig);
        for (String s : new String[] {"ACCEPTED", "READY"})
            call("POST", "/api/orders/" + id + "/status", rest.token(), "{\"status\":\"" + s + "\"}");
    }

    static void ride(Actor me, double lat, double lng, AtomicBoolean running, ExecutorService pool) {
        var load = new AtomicInteger();
        long lastPing = 0;
        while (running.get()) {
            try {
                if (System.currentTimeMillis() - lastPing >= 5000) {
                    call("POST", "/api/riders/" + me.id() + "/location", me.token(), "{\"lat\":"
                        + (lat + Math.random() * 0.01) + ",\"lng\":" + (lng + Math.random() * 0.01) + "}");
                    lastPing = System.currentTimeMillis();
                }
                String offers = call("GET", "/api/riders/" + me.id() + "/offers", me.token(), null).body();
                var offerIds = all(offers, "offer_id");
                var orderIds = all(offers, "order_id");
                for (int i = 0; i < offerIds.size(); i++) {
                    var res = call("POST", "/api/riders/" + me.id() + "/offers/" + offerIds.get(i) + "/accept",
                        me.token(), null);
                    if (res.statusCode() != 200) continue;
                    String order = orderIds.get(i);
                    String previous = owner.putIfAbsent(order, me.id());
                    if (previous != null) {
                        if (!previous.equals(me.id())) doubleAssigned.incrementAndGet();
                        continue;
                    }
                    if (load.incrementAndGet() > 2) overCapacity.incrementAndGet();
                    pool.submit(() -> deliver(me, order, load));
                }
                Thread.sleep(2000);
            } catch (Exception e) {
                netError(e);
                try { Thread.sleep(2000); } catch (InterruptedException x) { return; }
            }
        }
    }

    static void deliver(Actor me, String order, AtomicInteger load) {
        try {
            Thread.sleep(3000);
            call("POST", "/api/orders/" + order + "/status", me.token(), "{\"status\":\"PICKED_UP\"}");
            Thread.sleep(3000);
            load.decrementAndGet();
            var res = call("POST", "/api/orders/" + order + "/status", me.token(), "{\"status\":\"DELIVERED\"}");
            if (res.statusCode() == 200) delivered.incrementAndGet();
        } catch (Exception e) {
            netError(e);
        }
    }
}
