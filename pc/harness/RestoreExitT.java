import com.suileyan.upload.PartRestore;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** 真机 app_process 入口。仅使用调用方新建的空目录，异常返回后立刻退出。 */
public class RestoreExitT {
    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        if (!dir.isDirectory() || dir.list().length != 0) throw new IOException("need empty directory");
        CountDownLatch writing = new CountDownLatch(2);
        byte[] data = new byte[65536];
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        digest.update(data);
        var hashes = Collections.nCopies(3, com.suileyan.upload.PartHashes.hex(digest));
        try {
            PartRestore.merge(dir, new ByteArrayOutputStream(), 3, data.length * 3, data.length, hashes, (index, file) -> {
                try (var stream = new FileOutputStream(file)) {
                    if (index == 0) {
                        if (!writing.await(3, TimeUnit.SECONDS)) throw new IOException("prefetch timeout");
                        stream.write(1);
                        stream.write(data, 1, data.length - 1);
                    } else {
                        stream.write(data);
                        writing.countDown();
                        try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.sleep(80); }
                    }
                }
            });
            throw new AssertionError("corrupt part accepted");
        } catch (IOException e) {
            if (!"SHA-256 mismatch for part 0".equals(e.getMessage())) throw e;
            System.exit(0);
        }
    }
}
