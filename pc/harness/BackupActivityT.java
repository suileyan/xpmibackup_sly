import com.suileyan.upload.BackupActivity;

/** Run with java -ea BackupActivityT. */
public class BackupActivityT {
    public static void main(String[] args) {
        if (!BackupActivityT.class.desiredAssertionStatus()) throw new IllegalStateException("use -ea");
        var session = new BackupActivity();
        session.queued("a", "one.bak", 0);
        session.queued("b", "two.bak", 0);
        session.progress("a", 1, 3, 10);
        session.progress("a", 1, 3, 59_999);
        session.progress("b", 2, 3, 59_999);
        var alert = session.poll(60_010);
        assert alert.size() == 1 && alert.get(0).details.contains("one.bak");
        assert session.poll(60_011).isEmpty();
        session.finish("b", true, 70_000);
        assert session.poll(180_010).get(0).minutes == 3;
        assert session.poll(300_010).get(0).minutes == 5;
        assert !session.done();
        session.progress("a", 3, 3, 310_000);
        assert session.poll(370_000).get(0).reason.contains("提交");
        session.finish("a", true, 380_000);
        assert session.poll(440_000).get(0).reason.contains("descript.xml");
        session.queued("desc", "descript.xml", 450_000);
        session.finish("desc", true, 451_000);
        assert session.poll(511_000).get(0).reason.contains("end");
        session.queued("end", "end", 512_000);
        session.finish("end", true, 513_000);
        assert session.done() && session.poll(800_000).isEmpty();
        session = new BackupActivity();
        session.queued("failure", "three.bak", 0);
        session.finish("failure", false, 10);
        assert session.done() && session.poll(800_000).isEmpty();
        session = new BackupActivity();
        session.queued("a", "one.bak", 0);
        session.queued("b", "two.bak", 0);
        session.finish("a", false, 10);
        session.queued("retry", "one.bak", 20);
        session.finish("retry", true, 30);
        session.finish("b", true, 40);
        assert !session.done() && session.poll(60040).size() == 1;
        System.out.println("BackupActivityT PASS");
    }
}
