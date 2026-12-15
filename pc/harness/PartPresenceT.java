import com.suileyan.upload.PartPresence;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Future;
import java.util.ArrayList;

public class PartPresenceT {
    public static void main(String[] args) throws Exception {
        var cache = new PartPresence();
        var probes = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(8);
        var results = new ArrayList<Future<Boolean>>();
        try {
            for (int i = 0; i < 11200; i++) {
                int idx = i;
                results.add(pool.submit(() -> cache.needsDigest("new" + (idx / 256), idx % 256, () -> {
                    probes.incrementAndGet();
                    return "0".repeat(256);
                })));
            }
            for (var result : results) if (result.get()) throw new AssertionError("unexpected HEAD");
            if (probes.get() != 44) throw new AssertionError(probes.get());
            if (!cache.needsDigest("old", 0, () -> null)) throw new AssertionError("old client");
            if (!cache.needsDigest("retry", 1, () -> "01" + "0".repeat(254))) throw new AssertionError("reuse");
            if (!cache.needsDigest("fail", 0, () -> { throw new java.io.IOException(); })) throw new AssertionError("fallback");
            if (cache.state("previous", 0, () -> "2".repeat(256)) != '2') throw new AssertionError("previous");
            System.out.println("PASS 11200 new parts, 44 probes, fallback and retry");
        } finally {
            pool.shutdownNow();
        }
    }
}
